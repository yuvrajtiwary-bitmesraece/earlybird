package io.github.yuvrajtiwary.earlybird.poller;

import io.github.yuvrajtiwary.earlybird.common.Ids;
import io.github.yuvrajtiwary.earlybird.config.ConditionalOnRole;
import io.github.yuvrajtiwary.earlybird.config.Role;
import io.github.yuvrajtiwary.earlybird.events.EventBus;
import io.github.yuvrajtiwary.earlybird.events.EventEnvelope;
import io.github.yuvrajtiwary.earlybird.events.PostingClosed;
import io.github.yuvrajtiwary.earlybird.events.PostingDiscovered;
import io.github.yuvrajtiwary.earlybird.events.Topic;
import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository;
import io.github.yuvrajtiwary.earlybird.sources.ContentHash;
import io.github.yuvrajtiwary.earlybird.sources.JobSource;
import io.github.yuvrajtiwary.earlybird.sources.JobSource.FetchResult;
import io.github.yuvrajtiwary.earlybird.sources.JobSources;
import io.github.yuvrajtiwary.earlybird.sources.SourceException;
import io.github.yuvrajtiwary.earlybird.sources.SourceJob;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Checks one board: fetch, diff against the database, write, then publish events (spec section 3.6).
 *
 * <p>Order matters. Database writes happen in one transaction; events are published only after it commits,
 * and {@code event_published_at} is set only after the bus accepted each event. If the process dies in
 * between, the posting is in the database with {@code event_published_at = null}, and the outbox relay
 * (Block 5) publishes it later. A posting is never announced before it exists, and never lost.
 */
@Service
@ConditionalOnRole(Role.POLLER)
public class BoardChecker {

    private static final Logger log = LoggerFactory.getLogger(BoardChecker.class);

    /** How long a job's fingerprint marks a new posting of it as a repost after the job closes. */
    public static final Duration REPOST_WINDOW = Duration.ofDays(30);
    /** Recent jobs a baseline check describes, newest first (issue #112); the catch-up takes any others. */
    static final int BASELINE_DESCRIBE_CAP = 50;
    private static final long PUBLISH_TIMEOUT_SECONDS = 15;
    private static final String PRODUCER = "poller";

    private final JobSources sources;
    private final BoardRepository boards;
    private final PostingRepository postings;
    private final EventBus bus;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final MeterRegistry meters;

    public BoardChecker(JobSources sources, BoardRepository boards, PostingRepository postings, EventBus bus,
            TransactionTemplate transaction, Clock clock, MeterRegistry meters) {
        this.sources = sources;
        this.boards = boards;
        this.postings = postings;
        this.bus = bus;
        this.transaction = transaction;
        this.clock = clock;
        this.meters = meters;
    }

    /**
     * After recording a failure: if it was the 20th in a row, the board is now off. Issue #114: that goes to the log
     * only. One company's board going quiet is routine, and a Telegram message about it read like EarlyBird failing.
     */
    private void failed(Board board, boolean disabled, String error) {
        if (disabled) {
            log.warn(disabledMessage(board, error));
            closeJobsOf(board);
        }
    }

    /**
     * Issue #193: a board that stopped can't say when its jobs close, and most stop because the company removed the
     * board, so its jobs close now: they leave /live and /jobs, and their queued alerts are cancelled. They used to
     * stay open for good. If the board answers again, its next check reopens the ones still listed.
     */
    private void closeJobsOf(Board board) {
        Instant now = clock.instant();
        List<UUID> closed = postings.closeAllOpen(board.id(), now);
        log.info("Board {} stopped: closed its {} open jobs", board.id(), closed.size());
        publishClosed(closed, now);
    }

    /**
     * Which board stopped and why (issue #108). A 404 almost always means the company moved or closed its board, so
     * the fix is to drop it from the seed list.
     */
    static String disabledMessage(Board board, String error) {
        String why = String.valueOf(error);
        return "Stopped checking " + board.company() + "'s job board (board " + board.id() + ", "
                + board.source().name().toLowerCase(Locale.ROOT) + " " + board.token() + ") after "
                + BoardRepository.DISABLE_AFTER_FAILURES + " failed checks in a row: " + why + ". "
                + (why.startsWith("404") ? "A 404 usually means the company moved or closed the board. " : "")
                + "Maintenance retries it every night and turns it back on if it answers with jobs.";
    }

    /**
     * Issue #167: how many ticks the boards a pause deferred are spread over after it ends. With all of them due in
     * the same second (about 90 Workday boards on 2026-12-03), the first tick after the pause called them back to back,
     * Workday answered 429 within a few calls, and every board was deferred to the same new instant again.
     */
    static final int DEFERRED_SPREAD_TICKS = 5;

    /** When a deferred board is due again: the pause's end plus 0 to 4 ticks, by its id, so a fifth come back at a time. */
    static Instant deferredUntil(long boardId, Instant pauseEnds) {
        return pauseEnds.plusSeconds((long) CheckPlanner.TICK_S * Math.floorMod(boardId, DEFERRED_SPREAD_TICKS));
    }

    /**
     * Issue #124: the source paused its calls after a 429 (on any of its sites), so this board wasn't asked. It is
     * due again after the pause ends (spread, see {@link #deferredUntil}), with no failure counted: one 429 used to put
     * every board that came due during the pause into backoff, though none of them had done anything wrong.
     */
    private BoardCheckResult deferred(Board board, Instant now, SourceException e) {
        Instant pauseEnds = now.plus(e.retryAfter() == null ? Duration.ZERO : e.retryAfter());
        boards.recordDeferred(board.id(), deferredUntil(board.id(), pauseEnds));
        return BoardCheckResult.deferred(board, e.getMessage());
    }

    public BoardCheckResult check(Board board) {
        BoardCheckResult result;
        try {
            result = doCheck(board);
        } catch (RuntimeException e) {
            result = crashed(board, e);
        }
        meters.counter("earlybird.boards.checked",
                "source", board.source().name().toLowerCase(Locale.ROOT), "result", result.outcome().tag()).increment();
        return result;
    }

    /**
     * Issue #190: a check that throws (a bug, or a value the database refuses) counts as a failed check, so the board
     * backs off and stops after {@value BoardRepository#DISABLE_AFTER_FAILURES} in a row like any other. It used to
     * stay due, and crashed again with a stack trace on every tick, taking a check from the hourly budget each time.
     */
    private BoardCheckResult crashed(Board board, RuntimeException e) {
        log.error("Board {} ({} {}) crashed the check", board.id(), board.source(), board.token(), e);
        String error = "the check crashed: " + e.getClass().getSimpleName();
        failed(board, boards.recordFailure(board.id(), clock.instant(), error), error);
        return BoardCheckResult.failed(board, error);
    }

    private BoardCheckResult doCheck(Board board) {
        Instant now = clock.instant();
        boolean baseline = BoardDiffer.isBaselineCheck(board);
        JobSource source = sources.get(board.source());

        // 1. Fetch. The baseline check asks for descriptions up front (one call), because every job is new.
        FetchResult fetched;
        try {
            fetched = source.fetch(board.token(), baseline ? null : board.etag(), baseline);
        } catch (SourceException e) {
            if (e.kind() == SourceException.Kind.DEFERRED) {
                return deferred(board, now, e);
            }
            failed(board, boards.recordFailure(board.id(), now, e.getMessage()), e.getMessage());
            return BoardCheckResult.failed(board, e.getMessage());
        }
        if (fetched instanceof FetchResult.NotModified) {
            // Issue #201: the unchanged list still leaves out the jobs it left out last time; count that miss too.
            List<UUID> closed = transaction.execute(status -> {
                List<UUID> c = postings.markStillMissing(board.id(), now, BoardDiffer.CLOSE_AFTER_MISSES);
                boards.recordNotModified(board.id(), now);
                return c;
            });
            publishClosed(closed, now);
            return BoardCheckResult.notModified(board, closed.size());
        }
        var listed = (FetchResult.Jobs) fetched;
        List<SourceJob> jobs = BoardDiffer.dedupe(listed.jobs());

        // 2. Don't trust a sudden "0 jobs".
        if (BoardDiffer.isSuspiciousEmpty(board, jobs.size())) {
            String error = "listed 0 jobs after " + board.lastJobCount() + "; ignored ("
                    + (board.consecutiveEmptyChecks() + 1) + " of " + BoardDiffer.EMPTY_CHECKS_BEFORE_BELIEVED + ")";
            failed(board, boards.recordSuspiciousEmpty(board.id(), now, error), error);
            return BoardCheckResult.suspiciousEmpty(board, error);
        }

        // 3. Which jobs are new? Fill in descriptions only for those (Greenhouse lists don't carry them).
        List<String> currentIds = jobs.stream().map(SourceJob::externalId).toList();
        Set<String> knownIds = postings.findExternalIds(board.id(), currentIds);
        List<SourceJob> fresh = BoardDiffer.newJobs(jobs, knownIds);
        // Issue #145: hundreds of "new" jobs at once means the site changed its ids. Store them like a baseline.
        boolean flood = !baseline && BoardDiffer.isFlood(fresh.size(), jobs.size());
        if (flood) {
            log.warn("Board {} ({} {}) listed {} new jobs out of {} at once; stored like a baseline, announcing only "
                    + "the recent ones", board.id(), board.source(), board.token(), fresh.size(), jobs.size());
            meters.counter("earlybird.boards.flood", "source", board.source().name().toLowerCase(Locale.ROOT))
                    .increment();
        }
        boolean asBaseline = baseline || flood;
        if (!asBaseline && fresh.stream().anyMatch(j -> j.description() == null)) {
            try {
                fresh = source.describe(board.token(), fresh);
            } catch (SourceException e) {
                // Nothing written yet, so next tick sees these jobs as new again and retries.
                if (e.kind() == SourceException.Kind.DEFERRED) {
                    return deferred(board, now, e);
                }
                failed(board, boards.recordFailure(board.id(), now, "describing new jobs: " + e.getMessage()), e.getMessage());
                return BoardCheckResult.failed(board, e.getMessage());
            }
        }
        // A baseline announces its recent jobs, and tagging needs their descriptions. Lists that carry none
        // (Workday, issue #112) get them for those jobs only; if that fails, the nightly catch-up covers them.
        List<SourceJob> recent = asBaseline
                ? BoardDiffer.recentWithoutDescription(fresh, now, BASELINE_DESCRIBE_CAP) : List.of();
        if (!recent.isEmpty()) {
            try {
                fresh = BoardDiffer.withDescriptions(fresh, source.describe(board.token(), recent));
            } catch (SourceException e) {
                log.warn("Board {} ({} {}): couldn't describe {} recent baseline jobs ({}); the catch-up will",
                        board.id(), board.source(), board.token(), recent.size(), e.getMessage());
            }
        }
        List<Posting> rows = toPostings(board, fresh, asBaseline, now);

        // 4. One transaction: insert new, refresh seen, count misses / close, update the board. A partial list
        //    (Workday's newest jobs, issue #110) says nothing about the jobs it left out, so it closes none.
        record Applied(List<Posting> inserted, List<UUID> closed) {}
        Applied applied = transaction.execute(status -> {
            List<Posting> inserted = postings.insertAll(rows);
            postings.markSeen(board.id(), knownIds, now);
            List<UUID> closed = listed.complete()
                    ? postings.markMissing(board.id(), currentIds, now, BoardDiffer.CLOSE_AFTER_MISSES)
                    : List.of();
            boards.recordSuccess(board.id(), now, jobs.size(), listed.etag());
            return new Applied(inserted, closed);
        });

        // 5. After commit: announce.
        publishDiscovered(board, applied.inserted());
        publishClosed(applied.closed(), now);

        long discovered = applied.inserted().stream().filter(p -> !p.baseline()).count();
        if (discovered > 0) {
            meters.counter("earlybird.postings.discovered", "source", board.source().name().toLowerCase(Locale.ROOT))
                    .increment(discovered);
        }
        if (baseline) {
            log.info("Baseline for board {} ({} {}): {} existing jobs stored", board.id(), board.source(),
                    board.token(), applied.inserted().size());
        }
        return BoardCheckResult.updated(board, jobs.size(), applied.inserted().size(), applied.closed().size());
    }

    private List<Posting> toPostings(Board board, List<SourceJob> fresh, boolean baseline, Instant now) {
        Map<SourceJob, String> hashes = new LinkedHashMap<>();
        for (SourceJob job : fresh) {
            hashes.put(job, ContentHash.of(board.company(), job.title(), job.locationRaw(), job.description()));
        }
        Set<String> seenRecently = postings.findHashesSeenSince(new HashSet<>(hashes.values()), now.minus(REPOST_WINDOW));
        Set<String> inThisBatch = new HashSet<>();
        List<Posting> rows = new ArrayList<>(fresh.size());
        hashes.forEach((job, hash) -> {
            // Same fingerprint seen before under another id (or twice in this response) = a repost.
            boolean repost = seenRecently.contains(hash) || !inThisBatch.add(hash);
            boolean publish = BoardDiffer.shouldPublish(baseline, repost, job.publishedAt(), now);
            rows.add(new Posting(Ids.newId(), board.id(), board.source(), job.externalId(), job.url(), job.title(),
                    board.company(), job.locationRaw(), job.departments(), job.publishedAt(), now, now, 0, null, hash,
                    publish ? job.description() : null, // descriptions are kept only until tagged, and only if needed
                    repost, null, baseline));
        });
        return rows;
    }

    private void publishDiscovered(Board board, List<Posting> inserted) {
        Map<UUID, CompletableFuture<Void>> sends = new LinkedHashMap<>();
        for (Posting p : inserted) {
            if (!BoardDiffer.shouldPublish(p.baseline(), p.repost(), p.sourcePublishedAt(), p.firstSeenAt())) {
                continue;
            }
            sends.put(p.id(), bus.publish(Topic.JOBS_DISCOVERED, p.id().toString(),
                    EventEnvelope.of(PostingDiscovered.of(p, board.token()), PRODUCER, clock)));
        }
        List<UUID> accepted = new ArrayList<>();
        sends.forEach((id, send) -> {
            if (await(send, "PostingDiscovered " + id)) {
                accepted.add(id);
            }
        });
        postings.markPublished(accepted, clock.instant());
    }

    private void publishClosed(List<UUID> closed, Instant closedAt) {
        for (UUID id : closed) {
            await(bus.publish(Topic.JOBS_CLOSED, id.toString(),
                    EventEnvelope.of(new PostingClosed(id, closedAt), PRODUCER, clock)), "PostingClosed " + id);
        }
    }

    private static boolean await(CompletableFuture<Void> send, String what) {
        try {
            send.get(PUBLISH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("Could not publish {} (will be retried by the outbox relay): {}", what, e.toString());
            return false;
        }
    }
}
