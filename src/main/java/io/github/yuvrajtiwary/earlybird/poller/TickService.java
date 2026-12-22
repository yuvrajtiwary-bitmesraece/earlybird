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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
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
     * Workday's one call a second) could otherwise run a tick on into the next ones' turns.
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
        // A tick stops starting board checks after TIME_BUDGET, so one still running after 10 minutes is an orphan.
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
     * The order a one-at-a-time source's boards take their turns in: those without a good check for longest first,
     * boards never checked before all. A deferral after a 429 moves a board's next check, so the order of
     * {@code next_check_at} alone loses how long it has waited; a lane that ran out of time used to leave whichever
     * boards lost the race, and Workday's stalest boards went hours without a check (2026-12-22: p90 almost 5 hours).
     */
    static final Comparator<Board> STALEST_FIRST = Comparator
            .comparing(Board::lastSuccessAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
            .thenComparingLong(Board::id);

    /**
     * Checks the boards, {@value #MAX_CONCURRENT_BOARDS} at a time. Each {@link #ONE_AT_A_TIME} source's boards go one
     * after another in a lane of their own, {@link #STALEST_FIRST}. A board whose turn comes after {@code
     * deadlineNanos} isn't checked: it's deferred, still due, for the next tick. Results come in {@code enabled}'s
     * order.
     */
    static List<BoardCheckResult> checkWithin(List<Board> enabled, Function<Board, BoardCheckResult> check,
            LongSupplier nanoTime, long deadlineNanos) {
        Semaphore slots = new Semaphore(MAX_CONCURRENT_BOARDS);
        BoardCheckResult[] results = new BoardCheckResult[enabled.size()];
        Map<Source, List<Integer>> lanes = new EnumMap<>(Source.class);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < enabled.size(); i++) {
                Board board = enabled.get(i);
                if (ONE_AT_A_TIME.contains(board.source())) {
                    lanes.computeIfAbsent(board.source(), s -> new ArrayList<>()).add(i);
                    continue;
                }
                int at = i;
                futures.add(executor.submit(() -> {
                    results[at] = checkOne(board, check, slots, nanoTime, deadlineNanos);
                    return null;
                }));
            }
            for (List<Integer> lane : lanes.values()) {
                lane.sort(Comparator.comparing(enabled::get, STALEST_FIRST));
                // A lane takes a slot only while one of its boards is being checked, never while it waits its turn.
                futures.add(executor.submit(() -> {
                    for (int at : lane) {
                        results[at] = checkOne(enabled.get(at), check, slots, nanoTime, deadlineNanos);
                    }
                    return null;
                }));
            }
            futures.forEach(TickService::join);
        }
        return Arrays.asList(results);
    }

    private static BoardCheckResult checkOne(Board board, Function<Board, BoardCheckResult> check, Semaphore slots,
            LongSupplier nanoTime, long deadlineNanos) throws InterruptedException {
        slots.acquire();
        try {
            if (nanoTime.getAsLong() - deadlineNanos > 0) {
                return BoardCheckResult.deferred(board, "the tick ran out of time");
            }
            return check.apply(board);
        } catch (RuntimeException e) {
            log.error("Board {} ({} {}) crashed the check", board.id(), board.source(), board.token(), e);
            return BoardCheckResult.failed(board, e.toString());
        } finally {
            slots.release();
        }
    }

    private static void join(Future<?> future) {
        try {
            future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("tick interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }
}
