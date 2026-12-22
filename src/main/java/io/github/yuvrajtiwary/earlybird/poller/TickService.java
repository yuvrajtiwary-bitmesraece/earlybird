package io.github.yuvrajtiwary.earlybird.poller;

import io.github.yuvrajtiwary.earlybird.common.AdminAlerts;
import io.github.yuvrajtiwary.earlybird.config.EarlyBirdProperties;
import io.github.yuvrajtiwary.earlybird.config.ConditionalOnRole;
import io.github.yuvrajtiwary.earlybird.config.Role;
import io.github.yuvrajtiwary.earlybird.events.OutboxRelay;
import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.persistence.TickRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * One poller tick: plan how often each board is checked ({@link CheckPlanner}), check the boards that are due
 * (failing boards back off; at most {@value #MAX_BOARDS_PER_TICK}, longest-waiting first, plus a few never-checked
 * boards, see {@link BoardRepository#findDue(Instant, int, int)}), record the outcome, tell
 * the admin if ticks keep failing (and log it if many boards do), then run the outbox relay, which publishes events
 * that didn't reach the bus earlier.
 * Boards are checked in parallel on virtual threads, at most {@value #MAX_CONCURRENT_BOARDS} at a time. Each check
 * needs a database connection, and the pool has 5 (spec section 10) shared with tagging, matching, delivery and
 * the website, so the tick leaves 2 for them. With 8 at a time, the first production ticks on 0.1 CPU ran the pool
 * dry and board checks crashed waiting for a connection (issue #5). One board failing, even with an unexpected
 * exception, never stops the others.
 */
@Service
@ConditionalOnRole(Role.POLLER)
public class TickService {

    private static final Logger log = LoggerFactory.getLogger(TickService.class);

    static final int MAX_CONCURRENT_BOARDS = 3;
    /** A safety valve (issue #18): a normal tick checks ~120 boards; a backlog is spread over the next ticks. */
    public static final int MAX_BOARDS_PER_TICK = 300;
    /** A tick still running this long after it started is an orphan of a process that died (issue #7). */
    static final Duration ORPHANED_AFTER = Duration.ofMinutes(10);
    /**
     * Issue #149: after this long a tick starts no new board checks; those it didn't reach stay due and go first next
     * tick. Normal ticks take about 35 s, but new boards' first checks (a whole list plus a call per recent job, at
     * Workday's one call a second) could otherwise run a tick past its 10-minute lock and overlap the next.
     */
    static final Duration TIME_BUDGET = Duration.ofSeconds(150);
    /**
     * Spec 3.11: the admin hears about 3 failed ticks in a row. More than 20% of boards failing is only logged (issue
     * #114): companies' boards fail for their own reasons, and /admin lists them on request.
     */
    static final int FAILED_TICKS_ALERT = 3;
    static final double FAILING_BOARDS_WARNING = 0.20;

    public record TickSummary(
            long tickId,
            int boardsChecked,
            int boardsFailed,
            int boardsUnchanged,
            int newPostings,
            int closedPostings,
            Duration took,
            TickRepository.Status status) {}

    private final BoardRepository boards;
    private final CheckPlanner planner;
    private final TickRepository ticks;
    private final BoardChecker checker;
    private final OutboxRelay relay;
    private final AdminAlerts admin;
    private final Clock clock;
    private final MeterRegistry meters;
    private final int firstChecksPerTick;

    public TickService(BoardRepository boards, CheckPlanner planner, TickRepository ticks, BoardChecker checker,
            OutboxRelay relay, AdminAlerts admin, Clock clock, MeterRegistry meters, EarlyBirdProperties props) {
        this.firstChecksPerTick = props.scheduler().firstChecksPerTick();
        this.boards = boards;
        this.planner = planner;
        this.ticks = ticks;
        this.checker = checker;
        this.relay = relay;
        this.admin = admin;
        this.clock = clock;
        this.meters = meters;
    }

    public TickSummary runTick() {
        Instant started = clock.instant();
        Timer.Sample timer = Timer.start(meters);
        long tickId = ticks.start(started);
        // A tick takes under a minute and the tick lock lasts 10, so one still running after that is an orphan.
        int orphans = ticks.failOrphans(started.minus(ORPHANED_AFTER), started);
        if (orphans > 0) {
            log.warn("Marked {} tick(s) that never finished as failed: the process stopped mid-tick", orphans);
        }
        try {
            planner.rebalanceIfDue(started); // every third tick (issue #176)
        } catch (RuntimeException e) {
            log.error("Check planning failed; boards keep their current intervals", e);
        }
        List<BoardCheckResult> results = checkAll(boards.findDue(started, MAX_BOARDS_PER_TICK, firstChecksPerTick));

        int failed = (int) results.stream().filter(BoardCheckResult::failed).count();
        int unchanged = (int) results.stream().filter(r -> r.outcome() == BoardCheckResult.Outcome.NOT_MODIFIED
                || r.outcome() == BoardCheckResult.Outcome.UNCHANGED).count();
        int deferred = (int) results.stream()
                .filter(r -> r.outcome() == BoardCheckResult.Outcome.DEFERRED).count();
        int newPostings = results.stream().mapToInt(BoardCheckResult::newPostings).sum();
        int closed = results.stream().mapToInt(BoardCheckResult::closedPostings).sum();
        TickRepository.Status status = failed == 0 ? TickRepository.Status.OK
                : failed == results.size() ? TickRepository.Status.FAILED
                : TickRepository.Status.PARTIAL;

        Instant finished = clock.instant();
        ticks.finish(tickId, finished, results.size(), failed, newPostings, closed, status);
        timer.stop(meters.timer("earlybird.tick"));

        var summary = new TickSummary(tickId, results.size(), failed, unchanged, newPostings, closed,
                Duration.between(started, finished), status);
        log.info("Tick {}: {} boards ({} unchanged, {} failed, {} deferred to a later tick), {} new postings, "
                + "{} closed, {} ms", tickId, summary.boardsChecked(), unchanged, failed, deferred, newPostings, closed,
                summary.took().toMillis());
        alertIfUnhealthy();
        try {
            relay.run();
        } catch (RuntimeException e) {
            log.error("Outbox relay failed; it runs again next tick", e); // the tick itself succeeded
        }
        return summary;
    }

    private void alertIfUnhealthy() {
        List<TickRepository.Status> recent = ticks.latestStatuses(FAILED_TICKS_ALERT);
        if (recent.size() == FAILED_TICKS_ALERT && recent.stream().allMatch(s -> s == TickRepository.Status.FAILED)) {
            admin.notifyOncePerDay("ticks-failing", "The last " + FAILED_TICKS_ALERT
                    + " ticks all failed: no board answered. Is the network or the database down?");
        }
        BoardRepository.Health health = boards.health(); // counts only (issue #176)
        if (health.enabled() > 0 && health.failing() > FAILING_BOARDS_WARNING * health.enabled()) {
            log.warn("{} of {} boards are failing (over 20%); /admin has details", health.failing(), health.enabled());
        }
    }

    /** Board writes that need no transaction of their own go out once, after all checks (issue #222). */
    private List<BoardCheckResult> checkAll(List<Board> enabled) {
        BoardChecker.Batch batch = checker.batch();
        try {
            return checkWithin(enabled, board -> checker.check(board, batch), System::nanoTime,
                    System.nanoTime() + TIME_BUDGET.toNanos());
        } finally {
            batch.flush();
        }
    }

    /**
     * Issue #226: sources whose boards are checked one at a time. Every Workday call waits its turn at one shared pace
     * (a second or more apart, longer after a 429), so a second or third Workday board would only sit in a slot
     * waiting, while other platforms' boards queued behind it.
     */
    static final Set<Source> ONE_AT_A_TIME = EnumSet.of(Source.WORKDAY);

    /**
     * Checks the boards, {@value #MAX_CONCURRENT_BOARDS} at a time, and those of {@link #ONE_AT_A_TIME} sources one
     * at a time each. A board whose turn comes after {@code deadlineNanos} isn't checked: it's deferred, still due,
     * for the next tick.
     */
    static List<BoardCheckResult> checkWithin(List<Board> enabled, Function<Board, BoardCheckResult> check,
            LongSupplier nanoTime, long deadlineNanos) {
        Semaphore slots = new Semaphore(MAX_CONCURRENT_BOARDS);
        Map<Source, Semaphore> lanes = new EnumMap<>(Source.class);
        ONE_AT_A_TIME.forEach(source -> lanes.put(source, new Semaphore(1)));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<BoardCheckResult>> futures = enabled.stream()
                    .map(board -> executor.submit(() -> {
                        // The lane first, so a board waiting for its source's turn holds no slot meanwhile.
                        Semaphore lane = lanes.get(board.source());
                        if (lane != null) {
                            lane.acquire();
                        }
                        try {
                            slots.acquire();
                            try {
                                if (nanoTime.getAsLong() - deadlineNanos > 0) {
                                    return BoardCheckResult.deferred(board, "the tick ran out of time");
                                }
                                return check.apply(board);
                            } catch (RuntimeException e) {
                                log.error("Board {} ({} {}) crashed the check", board.id(), board.source(),
                                        board.token(), e);
                                return BoardCheckResult.failed(board, e.toString());
                            } finally {
                                slots.release();
                            }
                        } finally {
                            if (lane != null) {
                                lane.release();
                            }
                        }
                    }))
                    .toList();
            return futures.stream().map(TickService::join).toList();
        }
    }

    private static BoardCheckResult join(Future<BoardCheckResult> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("tick interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }
}
