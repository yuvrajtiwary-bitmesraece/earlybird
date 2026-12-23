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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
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

    /**
     * Issue #222: an unchanged list is still compared with the database in full this often, which also refreshes the
     * listed jobs' {@code last_seen_at} (kept to within a day, see PostingRepository.SEEN_REFRESH).
     */
    static final Duration FULL_COMPARE_EVERY = Duration.ofHours(6);

    private final JobSources sources;
    private final BoardRepository boards;
    private final PostingRepository postings;
    private final EventBus bus;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final MeterRegistry meters;
    /**
     * Each board's last list as this process applied it (issue #222). Lost on restart, which costs one compare. About
     * 80,000 ids in all, ~4 MB.
     */
    private final Map<Long, LastList> lastLists = new ConcurrentHashMap<>();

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
     * What a board's last applied check left in the database (issue #222). When the next list is the same, the board
     * row still shows that check, and no open job of the board is counting misses, comparing again would change
     * nothing: every listed job is stored and open, and none is left out. So only the board's times are written.
     *
     * @param ids        the listed external ids, sorted, or null when unknown (a 304 after a restart). Every one of
     *                   them is stored (issue #243): a list whose new jobs weren't all stored isn't kept
     * @param complete   whether that list was the board's whole list (a partial one closes nothing)
     * @param settled    no open job of the board is counting misses
     * @param checkedAt  the check written to the board's last_checked_at and last_success_at
     * @param comparedAt when the list was last compared with the database in full
     */
    record LastList(String[] ids, boolean complete, boolean settled, Instant checkedAt, Instant comparedAt) {

        /**
         * The board row shows this check and no other since: no failure, no other process's check. Check times are
         * whole microseconds, as the database stores them, so the row's times equal ours exactly.
         */
        boolean isLatestOf(Board board) {
            return board.consecutiveFailures() == 0 && checkedAt.equals(board.lastCheckedAt())
                    && checkedAt.equals(board.lastSuccessAt());
        }

        LastList checkedAgain(Instant now) {
            return new LastList(ids, complete, settled, now, comparedAt);
        }
    }

    /**
     * Board writes of one tick that need no transaction of their own (issue #222): unchanged lists, 304s with nothing
     * to close, and deferrals. {@link #flush} writes them in two statements instead of one per board. If it fails,
     * those boards are simply due again next tick, and their last lists no longer match, so they're compared in full.
     */
    public final class Batch {

        private final Queue<BoardRepository.Answered> answered = new ConcurrentLinkedQueue<>();
        private final Map<Long, Instant> deferred = new ConcurrentHashMap<>();

        private Batch() {}

        void answered(BoardRepository.Answered check) {
            answered.add(check);
        }

        void deferred(long boardId, Instant until) {
            deferred.put(boardId, until);
        }

        /** Writes what the checks so far recorded. Never throws: a failure is logged and the boards stay due. */
        public void flush() {
            List<BoardRepository.Answered> checks = new ArrayList<>();
            for (BoardRepository.Answered check; (check = answered.poll()) != null; ) {
                checks.add(check);
            }
            Map<Long, Instant> until = new LinkedHashMap<>();
            for (Long id : List.copyOf(deferred.keySet())) {
                Instant at = deferred.remove(id);
                if (at != null) {
                    until.put(id, at);
                }
            }
            try {
                boards.recordAnswered(checks);
                boards.recordDeferred(until);
            } catch (RuntimeException e) {
                log.error("Couldn't write {} checked and {} deferred boards; they're due again next tick", checks.size(),
                        until.size(), e);
            }
        }
    }

    /** A batch for one tick's checks; {@link Batch#flush()} it when they're done. */
    public Batch batch() {
        return new Batch();
    }

    static String[] sorted(List<String> externalIds) {
        String[] sorted = externalIds.toArray(String[]::new);
        Arrays.sort(sorted);
        return sorted;
    }

    /** The ids of {@code ids} that aren't in {@code sorted}, which is sorted. */
    static List<String> notIn(String[] ids, String[] sorted) {
        return Arrays.stream(ids).filter(id -> !in(sorted, id)).toList();
    }

    /** Whether {@code id} is one of {@code sorted}, which is sorted. */
    private static boolean in(String[] sorted, String id) {
        return Arrays.binarySearch(sorted, id) >= 0;
    }

    /**
     * Records a source's failure; true if it turned the board off. Issue #226: a 429 never does. It backs the board
     * off like any failure, but the limit it met covers every site of the source, not this board.
     */
    private boolean recordFailure(Board board, Instant now, String error, SourceException e) {
        if (e.kind() == SourceException.Kind.RATE_LIMITED) {
            boards.recordRateLimited(board.id(), now, error);
            return false;
        }
        return boards.recordFailure(board.id(), now, error);
    }

    /**
     * After recording a failure: if it was the 20th in a row, the board is now off. Issue #114: that goes to the log
     * only. One company's board going quiet is routine, and a Telegram message about it read like EarlyBird failing.
     */
    private void failed(Board board, boolean disabled, String error) {
        lastLists.remove(board.id()); // the next answer is compared in full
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
    private BoardCheckResult deferred(Board board, Instant now, SourceException e, Batch batch) {
        Instant pauseEnds = now.plus(e.retryAfter() == null ? Duration.ZERO : e.retryAfter());
        batch.deferred(board.id(), deferredUntil(board.id(), pauseEnds));
        return BoardCheckResult.deferred(board, e.getMessage());
    }

    /** Checks one board and writes everything at once. A tick uses {@link #check(Board, Batch)} instead. */
    public BoardCheckResult check(Board board) {
        Batch batch = batch();
        try {
            return check(board, batch);
        } finally {
            batch.flush();
        }
    }

    /**
     * Checks one board. Writes that need no transaction of their own go to {@code batch}, which the caller flushes
     * once its checks are done (issue #222).
     */
    public BoardCheckResult check(Board board, Batch batch) {
        BoardCheckResult result;
        try {
            result = doCheck(board, batch);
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

    private BoardCheckResult doCheck(Board board, Batch batch) {
        // Whole microseconds, as the database stores them, so a board row can be matched to the check that wrote it.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        boolean baseline = BoardDiffer.isBaselineCheck(board);
        JobSource source = sources.get(board.source());
        LastList last = lastLists.get(board.id());
        if (last != null && !last.isLatestOf(board)) {
            last = null; // the row changed since (a failure, a re-enable, another process): compare in full
        }

        // 1. Fetch. The baseline check asks for descriptions up front (one call), because every job is new.
        FetchResult fetched;
        try {
            fetched = source.fetch(board.token(), baseline ? null : board.etag(), baseline);
        } catch (SourceException e) {
            if (e.kind() == SourceException.Kind.DEFERRED) {
                return deferred(board, now, e, batch);
            }
            failed(board, recordFailure(board, now, e.getMessage(), e), e.getMessage());
            return BoardCheckResult.failed(board, e.getMessage());
        }
        if (fetched instanceof FetchResult.NotModified) {
            if (last != null && last.settled()) {
                // Issue #222: the list we applied last time, with nothing left out of it. Nothing to mark.
                batch.answered(BoardRepository.Answered.notModified(board.id(), now));
                lastLists.put(board.id(), last.checkedAgain(now));
                return BoardCheckResult.notModified(board, 0);
            }
            // Issue #201: the unchanged list still leaves out the jobs it left out last time; count that miss too.
            PostingRepository.Misses misses = transaction.execute(status -> {
                PostingRepository.Misses m = postings.markStillMissing(board.id(), now, BoardDiffer.CLOSE_AFTER_MISSES);
                boards.recordNotModified(board.id(), now);
                return m;
            });
            lastLists.put(board.id(), new LastList(last == null ? null : last.ids(), last == null || last.complete(),
                    misses.settled(), now, last == null ? now : last.comparedAt()));
            publishClosed(misses.closed(), now);
            return BoardCheckResult.notModified(board, misses.closed().size());
        }
        var listed = (FetchResult.Jobs) fetched;
        List<SourceJob> jobs = BoardDiffer.dedupe(listed.jobs());
        List<String> currentIds = jobs.stream().map(SourceJob::externalId).toList();
        String[] ids = sorted(currentIds);

        // Issue #222: the same list as last time, every job of it stored and open, none left out. Nothing to write
        // but the board's times. Most checks of boards without ETags (Keka, Workday, Oracle...) are like this. An empty
        // list too: the last one applied was empty as well, so the board's job count is 0 and the guard on a sudden
        // empty list can't apply, and jobs still counting misses keep it compared in full (settled).
        if (!baseline && unchanged(last, ids, listed.complete(), now)) {
            batch.answered(BoardRepository.Answered.listed(board.id(), now, jobs.size(), listed.etag()));
            lastLists.put(board.id(), last.checkedAgain(now));
            return BoardCheckResult.unchanged(board, jobs.size());
        }

        // 2. Don't trust a sudden "0 jobs".
        if (BoardDiffer.isSuspiciousEmpty(board, jobs.size())) {
            String error = "listed 0 jobs after " + board.lastJobCount() + "; ignored ("
                    + (board.consecutiveEmptyChecks() + 1) + " of " + BoardDiffer.EMPTY_CHECKS_BEFORE_BELIEVED + ")";
            failed(board, boards.recordSuspiciousEmpty(board.id(), now, error), error);
            return BoardCheckResult.suspiciousEmpty(board, error);
        }

        // 3. Which jobs are new? Issue #243: the jobs of the last list applied are all stored, so only the others are
        //    looked up; sending every id made a changed list cost kilobytes of Render's monthly bandwidth. Fill in
        //    descriptions only for the new ones (Greenhouse lists don't carry them). Issue #253: with no last list (the
        //    first check after a restart), the board's open jobs are read instead; they're stored too, and the
        //    database's answer doesn't count against the bandwidth, the ids sent to it do.
        String[] before = last != null && last.ids() != null ? last.ids()
                : baseline ? null : sorted(postings.findOpenExternalIds(board.id()));
        // Issue #255: the board's open jobs, when known exactly: the ones just read, or the last list if it was the
        // board's whole list and left no job counting misses (only this board's checks open or close its jobs, and
        // closing them all drops the last list). Then the compare below sends only what changed.
        String[] open = last != null && last.ids() != null ? (last.complete() && last.settled() ? last.ids() : null)
                : before;
        Set<String> back = postings.findExternalIds(board.id(),
                before == null ? currentIds : currentIds.stream().filter(id -> !in(before, id)).toList());
        Set<String> knownIds = new HashSet<>(back);
        if (before != null) {
            currentIds.stream().filter(id -> in(before, id)).forEach(knownIds::add);
        }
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
        // Issue #226: describing can leave jobs out (gone, or Workday asked us to slow down); those stay new.
        boolean leftOut = false;
        if (!asBaseline && fresh.stream().anyMatch(j -> j.description() == null)) {
            try {
                int asked = fresh.size();
                fresh = source.describe(board.token(), fresh);
                leftOut = fresh.size() < asked;
            } catch (SourceException e) {
                // Nothing written yet, so next tick sees these jobs as new again and retries.
                if (e.kind() == SourceException.Kind.DEFERRED) {
                    lastLists.remove(board.id()); // its new jobs aren't stored: compare in full next time
                    return deferred(board, now, e, batch);
                }
                failed(board, recordFailure(board, now, "describing new jobs: " + e.getMessage(), e), e.getMessage());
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
        record Applied(List<Posting> inserted, PostingRepository.Misses misses) {}
        Applied applied = transaction.execute(status -> {
            List<Posting> inserted = postings.insertAll(rows);
            PostingRepository.Misses misses = open != null && listed.complete()
                    ? postings.markListedChanges(board.id(), notIn(open, ids), back, now,
                            BoardDiffer.CLOSE_AFTER_MISSES)
                    : postings.markListed(board.id(), currentIds, listed.complete(), now,
                            BoardDiffer.CLOSE_AFTER_MISSES);
            boards.recordSuccess(board.id(), now, jobs.size(), listed.etag());
            return new Applied(inserted, misses);
        });
        // A partial list counts no misses, so it can't tell whether a job it left out is counting them.
        boolean settled = listed.complete() ? applied.misses().settled() : last != null && last.settled();
        if (leftOut) {
            lastLists.remove(board.id()); // the jobs describing left out aren't stored: compare in full next time
        } else {
            lastLists.put(board.id(), new LastList(ids, listed.complete(), settled, now, now));
        }

        // 5. After commit: announce.
        publishDiscovered(board, applied.inserted());
        publishClosed(applied.misses().closed(), now);

        long discovered = applied.inserted().stream().filter(p -> !p.baseline()).count();
        if (discovered > 0) {
            meters.counter("earlybird.postings.discovered", "source", board.source().name().toLowerCase(Locale.ROOT))
                    .increment(discovered);
        }
        if (baseline) {
            log.info("Baseline for board {} ({} {}): {} existing jobs stored", board.id(), board.source(),
                    board.token(), applied.inserted().size());
        }
        return BoardCheckResult.updated(board, jobs.size(), applied.inserted().size(), applied.misses().closed().size());
    }

    /**
     * Whether a list can skip the full compare (issue #222): the same ids as the last list applied, as complete, with
     * no job left out still counting misses, compared in full within {@link #FULL_COMPARE_EVERY}.
     */
    private static boolean unchanged(LastList last, String[] ids, boolean complete, Instant now) {
        return last != null && last.ids() != null && Arrays.equals(last.ids(), ids) && last.complete() == complete
                && (last.settled() || !complete) && now.isBefore(last.comparedAt().plus(FULL_COMPARE_EVERY));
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
