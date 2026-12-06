package io.github.yuvrajtiwary.earlybird.enrich;

import io.github.yuvrajtiwary.earlybird.events.EventBus;
import io.github.yuvrajtiwary.earlybird.events.EventEnvelope;
import io.github.yuvrajtiwary.earlybird.events.PostingDiscovered;
import io.github.yuvrajtiwary.earlybird.events.PostingEnriched;
import io.github.yuvrajtiwary.earlybird.events.Topic;
import io.github.yuvrajtiwary.earlybird.ops.AdminNotifier;
import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTagsRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The enricher (spec 3.7): tags new postings as they arrive, waiting up to 10 seconds for more to join a batch.
 *
 * <p>The postings table is the work queue: a posting needs tagging while it still has a description. A
 * PostingDiscovered event is only a doorbell that starts a batch early, and a sweep every 30 s finds anything
 * whose event never arrived (a restart, a lost message, the backlog from before this existed). So no event
 * can lose work, and tagging twice is impossible: tagging clears the description.
 *
 * <p>Per claim of up to {@value #CLAIM} postings (issue #116): only postings that could reach a user go to Gemini
 * ({@link TagTriage}), in calls of up to {@value #BATCH}. Postings first seen over an hour ago, such as the nightly
 * catch-up's, go only while more than {@value TagTriage#BACKLOG_RESERVE} calls are left today, so new jobs keep
 * theirs, and no posting takes the day's last {@value #RESUME_RESERVE}, which are for resumes (issue #129). Postings
 * Gemini didn't answer for are retried once in a half-size call; whatever is still missing, the
 * screened-out postings, and everything once Gemini is down or the budget is spent, go to the keyword tagger. Tags
 * and the cleared description are written in one transaction, then PostingEnriched is published (and marked
 * published once the bus has it; if not, the outbox relay publishes it later).
 */
public class TaggingWorker implements InitializingBean, SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(TaggingWorker.class);

    /** Postings per Gemini call. */
    static final int BATCH = JobTagger.MAX_BATCH;
    /** Postings claimed at once. Most need no call, so a claim of three calls' worth keeps the calls full. */
    static final int CLAIM = 3 * BATCH;
    /**
     * After the first new posting, how long to wait for the rest of its tick (issue #129). A tick's board checks
     * take 30-45 s and find new jobs throughout; 10 s split a third of the ticks over two or three calls.
     */
    static final Duration BATCH_WINDOW = Duration.ofSeconds(45);
    /**
     * The day's last calls, left for resumes (issue #129): resume parsing shares the budget, and a new user whose
     * resume can't be read has a poor first day. Tagging falls back to keywords instead.
     */
    static final int RESUME_RESERVE = 20;
    static final Duration SWEEP_INTERVAL = Duration.ofSeconds(30);
    static final Duration LEASE = Duration.ofMinutes(5);
    /** Older untagged postings aren't worth a Gemini call; retention clears them. */
    static final Duration MAX_AGE = Duration.ofDays(7);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final PostingRepository postings;
    private final PostingTagsRepository tags;
    private final TransactionTemplate transaction;
    private final JobTagger gemini;
    private final FallbackTagger fallback;
    private final GeminiBudget budget;
    private final EventBus bus;
    private final HiringRanking hiring;
    private final AdminNotifier admin;
    private final Clock clock;
    private final MeterRegistry meters;
    private final boolean autoStart;
    private final Semaphore doorbell = new Semaphore(0);
    private volatile boolean running;
    private Thread thread;

    public TaggingWorker(PostingRepository postings, PostingTagsRepository tags, TransactionTemplate transaction,
            JobTagger gemini, FallbackTagger fallback, GeminiBudget budget, EventBus bus, HiringRanking hiring,
            AdminNotifier admin, Clock clock, MeterRegistry meters, boolean autoStart) {
        this.postings = postings;
        this.tags = tags;
        this.transaction = transaction;
        this.gemini = gemini;
        this.fallback = fallback;
        this.budget = budget;
        this.bus = bus;
        this.hiring = hiring;
        this.admin = admin;
        this.clock = clock;
        this.meters = meters;
        this.autoStart = autoStart;
    }

    /** Integration tests turn the background thread off and call {@link #drain()} themselves. */
    @Override
    public boolean isAutoStartup() {
        return autoStart;
    }

    /**
     * Subscribed while the context starts, like every consumer, so the Kafka bus starts one consumer per group
     * with all its topics. The event is only a doorbell: the database is the queue (see the class comment).
     */
    @Override
    public void afterPropertiesSet() {
        bus.subscribe(Topic.JOBS_DISCOVERED, "eb-enricher", PostingDiscovered.class, event -> doorbell.release());
    }

    @Override
    public void start() {
        running = true;
        thread = Thread.ofVirtual().name("tagging-worker").start(this::loop);
    }

    private void loop() {
        while (running) {
            try {
                drain();
                // Wait for a doorbell (or the next sweep); then give the rest of the tick up to 45 s to arrive, so
                // its postings share one claim and as few calls as possible.
                if (doorbell.tryAcquire(SWEEP_INTERVAL.toMillis(), TimeUnit.MILLISECONDS)) {
                    long deadline = System.nanoTime() + BATCH_WINDOW.toNanos();
                    int rung = 1;
                    while (rung < CLAIM && doorbell.tryAcquire(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                        rung++;
                    }
                    doorbell.drainPermits();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.error("Tagging sweep failed", e);
                sleepQuietly(SWEEP_INTERVAL);
            }
        }
    }

    /** Tags batches until nothing is waiting. Public so tests can run it without the background thread. */
    public int drain() {
        int total = 0;
        while (true) {
            Instant now = clock.instant();
            List<Posting> claimed = postings.claimUntagged(CLAIM, now, LEASE, now.minus(MAX_AGE));
            if (claimed.isEmpty()) {
                break;
            }
            tagBatch(claimed);
            total += claimed.size();
            if (claimed.size() < CLAIM) {
                break;
            }
        }
        return total;
    }

    void tagBatch(List<Posting> batch) {
        Instant now = clock.instant();
        List<Posting> ask = new ArrayList<>();
        int screened = 0;
        int spared = 0;
        int forResumes = 0;
        int left = -1; // calls left today: looked up once, and only if a posting is worth asking about
        for (Posting p : batch) {
            if (!TagTriage.worthAsking(p)) {
                screened++;
                continue;
            }
            if (left < 0) {
                left = budget.remainingToday();
            }
            if (left <= RESUME_RESERVE) {
                forResumes++;
                continue;
            }
            if (!TagTriage.isFresh(p, now) && left <= TagTriage.BACKLOG_RESERVE) {
                spared++;
                continue;
            }
            ask.add(p);
        }
        Map<UUID, PostingTags> result = new HashMap<>();
        for (int from = 0; from < ask.size(); from += BATCH) {
            // Issue #205: the reserve was checked once for the whole claim, which can take several calls (and their
            // retries). Check again before each further call, so the claim stops at the resumes' reserve.
            if (from > 0 && budget.remainingToday() <= RESUME_RESERVE) {
                forResumes += ask.size() - from;
                break;
            }
            if (!askGemini(ask.subList(from, Math.min(from + BATCH, ask.size())), result)) {
                break; // Gemini is down or the budget is spent: the rest get keyword tags
            }
        }
        meters.counter("earlybird.gemini.skipped", "reason", "screened").increment(screened);
        meters.counter("earlybird.gemini.skipped", "reason", "reserve").increment(spared);
        meters.counter("earlybird.gemini.skipped", "reason", "resumes").increment(forResumes);
        for (Posting p : batch) {
            PostingTags t = result.containsKey(p.id()) ? result.get(p.id()) : fallback.tag(p, now);
            transaction.executeWithoutResult(status -> {
                tags.upsert(t);
                postings.finishTagging(p.id());
            });
            meters.counter("earlybird.postings.tagged", "tagger", t.tagger().name().toLowerCase(Locale.ROOT)).increment();
            if (t.fresherFriendly()) {
                hiring.recordFresherPosting(p.company());
            }
            publish(t);
        }
        log.info("Tagged {} postings ({} by Gemini; {} couldn't reach a user, {} older ones left the calls to new jobs, "
                + "{} left the day's last calls to resumes)", batch.size(), result.size(), screened, spared, forResumes);
    }

    /** One call for up to {@value #BATCH} postings, plus one retry for any it left out; false if Gemini failed. */
    private boolean askGemini(List<Posting> chunk, Map<UUID, PostingTags> result) {
        try {
            result.putAll(gemini.tag(chunk));
            List<Posting> missing = chunk.stream().filter(p -> !result.containsKey(p.id())).toList();
            if (!missing.isEmpty()) {
                List<Posting> retry = missing.subList(0, Math.min(missing.size(), Math.max(1, BATCH / 2)));
                result.putAll(gemini.tag(retry));
            }
            return true;
        } catch (GeminiException e) {
            if (e.kind() == GeminiException.Kind.BUDGET_EXHAUSTED) {
                String resets = DateTimeFormatter.ofPattern("HH:mm").format(budget.nextReset().atZone(IST));
                admin.notifyOncePerDay("gemini-budget", "Gemini's daily budget is used up. New jobs are tagged by "
                        + "keywords until it resets at " + resets + " IST, and alerts carry on.");
            } else {
                log.warn("Gemini tagging failed ({}), using the fallback for {} postings", e.getMessage(), chunk.size());
            }
            return false;
        }
    }

    /** Outbox-lite: marked published only once the bus has the event; otherwise the relay publishes it later. */
    private void publish(PostingTags t) {
        try {
            bus.publish(Topic.JOBS_ENRICHED, t.postingId().toString(),
                    EventEnvelope.of(PostingEnriched.of(t), "enricher", clock)).get(15, TimeUnit.SECONDS);
            tags.markPublished(List.of(t.postingId()), clock.instant());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Could not publish PostingEnriched for {} (the outbox relay will): {}", t.postingId(), e.toString());
        }
    }

    private static void sleepQuietly(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Postings waiting for tags right now, for /admin. */
    public int backlog() {
        Instant now = clock.instant();
        return postings.countUntagged(now.minus(MAX_AGE));
    }
}
