package io.github.yuvrajtiwary.earlybird.poller;

import static io.github.yuvrajtiwary.earlybird.persistence.Source.ASHBY;
import static io.github.yuvrajtiwary.earlybird.persistence.Source.GREENHOUSE;
import static io.github.yuvrajtiwary.earlybird.persistence.Source.KEKA;
import static io.github.yuvrajtiwary.earlybird.persistence.Source.LEVER;
import static io.github.yuvrajtiwary.earlybird.persistence.Source.WORKDAY;
import static io.github.yuvrajtiwary.earlybird.persistence.Source.ZOHO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository.BoardValue;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Issues #18, #100 and #243: boards are checked as often as the wanted jobs they post are worth for the bytes a check
 * costs, within an hourly cap on checks and the bandwidth governor's byte budget.
 */
class CheckPlannerTest {

    private static final Instant NOW = Instant.parse("2026-12-22T15:00:00Z");
    private static final Instant OLD = NOW.minus(Duration.ofDays(90));
    private static final double NO_BYTE_LIMIT = Double.POSITIVE_INFINITY;

    private final List<BoardValue> boards = new ArrayList<>();

    /** Adds {@code count} boards that each posted {@code relevant} wanted jobs (none for freshers) in the window. */
    private List<BoardValue> add(Source source, int count, int relevant) {
        List<BoardValue> added = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            BoardValue b = new BoardValue(boards.size() + 1, source, source.checkIntervalSeconds(), OLD, relevant, 0,
                    false);
            boards.add(b);
            added.add(b);
        }
        return added;
    }

    private BoardValue addOne(BoardValue board) {
        boards.add(board);
        return board;
    }

    private BoardValue board(Source source, int relevant, int fresher, boolean openFresher, Instant created) {
        return new BoardValue(boards.size() + 1, source, source.checkIntervalSeconds(), created, relevant, fresher,
                openFresher);
    }

    private static CheckPlanner.Plan plan(List<BoardValue> boards, double checksPerHour, double costKb) {
        return CheckPlanner.plan(boards, new CheckPlanner.Budget(checksPerHour, costKb), CheckPlanner.MAX_INTERVAL_S,
                NOW);
    }

    private static int interval(CheckPlanner.Plan plan, BoardValue board) {
        return plan.intervals().get(board.id());
    }

    /** A plan's intervals are ladder steps, hence whole ticks. */
    private static void assertOnTheLadder(CheckPlanner.Plan plan) {
        assertThat(plan.intervals().values()).allSatisfy(s -> {
            assertThat(s % CheckPlanner.TICK_S).isZero();
            assertThat(CheckPlanner.LADDER_S).contains(s);
        });
    }

    /** The money shot of issue #243: a board that posts the jobs users want is checked far more often. */
    @Test
    void boardsThatPostWantedJobsAreCheckedMoreOftenThanQuietOnes() {
        BoardValue busy = add(GREENHOUSE, 1, 40).getFirst();
        BoardValue some = add(GREENHOUSE, 1, 4).getFirst();
        add(GREENHOUSE, 300, 0);
        BoardValue quiet = boards.getLast();

        CheckPlanner.Plan plan = plan(boards, 3000, 300);

        assertThat(interval(plan, busy)).isLessThan(interval(plan, some));
        assertThat(interval(plan, some)).isLessThan(interval(plan, quiet));
        assertThat(plan.costKb()).isLessThanOrEqualTo(300 * 1.2); // the ladder rounds to the nearest step
        assertOnTheLadder(plan);
    }

    /**
     * For the same value, a platform whose check costs more is checked less often, by the square root of the cost
     * ratio: a Keka check (~2.6 KB) costs 7.4 times a Greenhouse 304, so about 2.7 times longer between checks.
     */
    @Test
    void anExpensiveCheckIsMadeLessOftenBySquareRootOfItsCost() {
        BoardValue greenhouse = add(GREENHOUSE, 1, 10).getFirst();
        BoardValue keka = add(KEKA, 1, 10).getFirst();
        add(LEVER, 400, 0);

        CheckPlanner.Plan plan = plan(boards, 3000, 250);

        double ratio = (double) interval(plan, keka) / interval(plan, greenhouse);
        double expected = Math.sqrt(CheckPlanner.CHECK_COST_KB.get(KEKA) / CheckPlanner.CHECK_COST_KB.get(GREENHOUSE));
        assertThat(ratio).isBetween(expected / 1.5, expected * 1.5);
    }

    @Test
    void thePlanFitsTheByteBudgetAndTheCheckCap() {
        add(GREENHOUSE, 200, 2);
        add(ASHBY, 100, 1);
        add(KEKA, 150, 0);
        add(ZOHO, 20, 0);
        add(GREENHOUSE, 40, 30);

        CheckPlanner.Plan small = plan(boards, 3000, 800);
        CheckPlanner.Plan capped = plan(boards, 500, NO_BYTE_LIMIT);

        assertThat(small.costKb()).isLessThanOrEqualTo(800 * 1.2);
        assertThat(capped.checksPerHour()).isLessThanOrEqualTo(500 * 1.2);
        assertOnTheLadder(small);
        assertOnTheLadder(capped);
    }

    /** More bytes buy shorter waits: the planner's own measure of quality. */
    @Test
    void aBiggerBudgetShortensTheWaitOfAWantedJob() {
        add(GREENHOUSE, 50, 12);
        add(GREENHOUSE, 300, 0);
        add(KEKA, 100, 1);

        double tight = plan(boards, 3000, 500).expectedDelayMinutes();
        double roomy = plan(boards, 3000, 2000).expectedDelayMinutes();

        assertThat(roomy).isLessThan(tight);
    }

    /** No board is checked faster than its source allows: Keka's 10 minutes are 12 in whole ticks. */
    @Test
    void noBoardIsCheckedFasterThanItsSourceAllows() {
        BoardValue greenhouse = add(GREENHOUSE, 1, 500).getFirst();
        BoardValue keka = add(KEKA, 1, 500).getFirst();
        BoardValue zoho = add(ZOHO, 1, 500).getFirst();

        CheckPlanner.Plan plan = plan(boards, 3000, NO_BYTE_LIMIT);

        assertThat(interval(plan, greenhouse)).isEqualTo(180);
        assertThat(interval(plan, keka)).isEqualTo(720);
        assertThat(interval(plan, zoho)).isEqualTo(900);
    }

    /**
     * Issue #233: while the budget allows, no board waits more than POLLER_MAX_INTERVAL_MINUTES (45 by default). When
     * checking every board that often would take over half the budget, the quiet ones wait longer, up to 6 hours.
     */
    @Test
    void quietBoardsWaitAtMostTheMaxIntervalWhileTheBudgetAllowsAndUpToSixHoursWhenItDoesnt() {
        add(GREENHOUSE, 20, 10);
        add(GREENHOUSE, 500, 0);
        add(KEKA, 200, 0);

        CheckPlanner.Plan roomy = plan(boards, 3000, NO_BYTE_LIMIT);
        CheckPlanner.Plan tight = plan(boards, 3000, 200);

        assertThat(roomy.intervals().values()).allSatisfy(s -> assertThat(s).isLessThanOrEqualTo(2700));
        assertThat(roomy.floorIntervalS()).isLessThanOrEqualTo(2700);
        assertThat(tight.intervals().values()).anySatisfy(s -> assertThat(s).isGreaterThan(2700))
                .allSatisfy(s -> assertThat(s).isLessThanOrEqualTo(CheckPlanner.LONGEST_INTERVAL_S));
    }

    /**
     * In a month that can't afford every board every 6 hours, the quiet ones wait longer first, so the boards that
     * post wanted jobs stay quick.
     */
    @Test
    void inAShortMonthQuietBoardsWaitPastSixHoursBeforeBusyOnesSlow() {
        List<BoardValue> quiet = add(KEKA, 300, 0); // every 6 hours: 130 KB an hour
        BoardValue busy = add(GREENHOUSE, 10, 50).getFirst();

        CheckPlanner.Plan plan = plan(boards, 3000, 100);

        assertThat(interval(plan, busy)).isLessThan(CheckPlanner.LONGEST_INTERVAL_S);
        assertThat(quiet).allSatisfy(b -> assertThat(interval(plan, b)).isGreaterThan(CheckPlanner.LONGEST_INTERVAL_S)
                .isLessThanOrEqualTo(CheckPlanner.EMERGENCY_INTERVAL_S));
        assertThat(plan.costKb()).isLessThanOrEqualTo(100 * 1.2);
    }

    /**
     * A month that can't afford a check of every board in 6 hours slows them all alike rather than run out: Render
     * would suspend the service until the next month. Never slower than a check a day.
     */
    @Test
    void aBudgetTooSmallForTheFloorSlowsEveryBoardAlikeUpToOnceADay() {
        add(KEKA, 300, 0); // every 6 hours: 300 × 2.6 KB ÷ 6 = 130 KB an hour

        CheckPlanner.Plan half = plan(boards, 3000, 65);
        CheckPlanner.Plan none = plan(boards, 3000, 1);

        assertThat(half.intervals().values()).containsOnly(12 * 3600);
        assertThat(half.costKb()).isCloseTo(65, within(1.0));
        assertThat(none.intervals().values()).containsOnly(CheckPlanner.EMERGENCY_INTERVAL_S);
    }

    /**
     * Workday's lane manages ~200 checks an hour behind its 429s; planning more only defers them. So Workday is scaled
     * to the lane, its most valuable boards first, and the bytes it frees go to other platforms.
     */
    @Test
    void workdayIsPlannedWithinWhatItsLaneManagesMostValuableBoardsFirst() {
        BoardValue big = add(WORKDAY, 1, 120).getFirst();
        add(WORKDAY, 348, 3);
        BoardValue small = boards.getLast();
        add(GREENHOUSE, 100, 2);

        CheckPlanner.Plan plan = plan(boards, 3000, NO_BYTE_LIMIT);

        double workday = boards.stream().filter(b -> b.source() == WORKDAY)
                .mapToDouble(b -> 3600.0 / interval(plan, b)).sum();
        assertThat(workday).isLessThanOrEqualTo(CheckPlanner.WORKDAY_CHECKS_PER_HOUR * 1.25);
        assertThat(interval(plan, big)).isLessThan(interval(plan, small));
    }

    /** Most users are freshers: a fresher job counts three times, and an open one adds to a board's value. */
    @Test
    void fresherJobsCountThreeTimesAndAnOpenOneAddsToTheValue() {
        BoardValue plain = board(GREENHOUSE, 3, 0, false, OLD);
        BoardValue fresher = board(GREENHOUSE, 3, 3, false, OLD);
        BoardValue open = board(GREENHOUSE, 3, 0, true, OLD);

        assertThat(CheckPlanner.value(plain, NOW)).isEqualTo(3 + CheckPlanner.PRIOR);
        assertThat(CheckPlanner.value(fresher, NOW)).isEqualTo(3 + 3 * CheckPlanner.FRESHER_WEIGHT + CheckPlanner.PRIOR);
        assertThat(CheckPlanner.value(open, NOW))
                .isEqualTo(3 + CheckPlanner.OPEN_FRESHER_BONUS + CheckPlanner.PRIOR);
    }

    /**
     * A board younger than the 30-day window is judged by its rate so far (at least a week), so one added a week ago
     * with 2 wanted jobs counts like an old board with 8 or more, not like one with 2.
     */
    @Test
    void aNewBoardIsJudgedByItsRateSoFar() {
        BoardValue week = board(GREENHOUSE, 2, 0, false, NOW.minus(Duration.ofDays(7)));
        BoardValue day = board(GREENHOUSE, 2, 0, false, NOW.minus(Duration.ofDays(1)));
        BoardValue unknown = board(GREENHOUSE, 2, 0, false, null);

        assertThat(CheckPlanner.value(week, NOW)).isCloseTo(2 * 30.0 / 7 + CheckPlanner.PRIOR, within(1e-9));
        assertThat(CheckPlanner.value(day, NOW)).as("at least a week").isEqualTo(CheckPlanner.value(week, NOW));
        assertThat(CheckPlanner.value(unknown, NOW)).isEqualTo(2 + CheckPlanner.PRIOR);
    }

    /** Every board keeps a prior, so one with no wanted job in a month is still checked now and then. */
    @Test
    void aBoardWithNoWantedJobIsStillChecked() {
        BoardValue quiet = add(KEKA, 1, 0).getFirst();
        add(GREENHOUSE, 50, 20);

        CheckPlanner.Plan plan = plan(boards, 3000, 300);

        assertThat(CheckPlanner.value(quiet, NOW)).isPositive();
        assertThat(interval(plan, quiet)).isLessThanOrEqualTo(CheckPlanner.LONGEST_INTERVAL_S);
    }

    /** The wait is half a board's interval, weighted by its value. */
    @Test
    void theExpectedWaitIsHalfTheIntervalWeightedByValue() {
        BoardValue a = addOne(board(GREENHOUSE, 9, 0, false, OLD)); // value 9.5
        BoardValue b = addOne(board(GREENHOUSE, 0, 0, false, OLD)); // value 0.5

        double minutes = CheckPlanner.delayMinutes(List.of(a, b), Map.of(a.id(), 600, b.id(), 6000), NOW);

        assertThat(minutes).isCloseTo((9.5 * 300 + 0.5 * 3000) / 10 / 60, within(1e-9));
    }

    @Test
    void intervalsSnapToTheNearestLadderStep() {
        assertThat(CheckPlanner.onLadder(100)).isEqualTo(180);
        assertThat(CheckPlanner.onLadder(2650)).isEqualTo(2700);
        assertThat(CheckPlanner.onLadder(2600)).as("nearer by ratio").isEqualTo(2520);
        assertThat(CheckPlanner.onLadder(5000)).isEqualTo(5400);
        assertThat(CheckPlanner.onLadder(30_000)).isEqualTo(28_800);
        assertThat(CheckPlanner.onLadder(999_999)).isEqualTo(CheckPlanner.EMERGENCY_INTERVAL_S);
    }

    @Test
    void withAdaptiveSchedulingOffEveryBoardIsCheckedAtItsFastestInterval() {
        BoardValue greenhouse = add(GREENHOUSE, 1, 0).getFirst();
        BoardValue keka = add(KEKA, 1, 0).getFirst();

        CheckPlanner.Plan plan = CheckPlanner.fixed(boards, NOW);

        assertThat(interval(plan, greenhouse)).isEqualTo(180);
        assertThat(interval(plan, keka)).isEqualTo(600);
        assertThat(plan.checksPerHour()).isCloseTo(26, within(0.5));
    }

    @Test
    void anEmptyBoardListIsAnEmptyPlan() {
        assertThat(plan(List.of(), 3000, 500).intervals()).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<EgressGovernor> governor(EgressGovernor governor) {
        ObjectProvider<EgressGovernor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(governor);
        return provider;
    }

    @Test
    void rebalanceStoresOnlyTheIntervalsThatChanged() {
        BoardRepository repository = mock(BoardRepository.class);
        BoardValue busy = board(GREENHOUSE, 400, 0, false, OLD);
        when(repository.values(NOW.minus(CheckPlanner.VALUE_WINDOW), CheckPlanner.RELEVANT_LOCATION))
                .thenReturn(List.of(busy));
        when(repository.setIntervals(anyMap(), any())).thenReturn(1);
        var planner = new CheckPlanner(repository, governor(null), true, 3000, 2700, new SimpleMeterRegistry());

        planner.rebalance(NOW); // a lone busy board: its fastest interval, which it already has

        verify(repository, never()).setIntervals(anyMap(), any());

        BoardValue slowed = new BoardValue(busy.id(), GREENHOUSE, 900, OLD, 400, 0, false);
        when(repository.values(any(), any())).thenReturn(List.of(slowed));
        planner.rebalance(NOW);

        verify(repository).setIntervals(Map.of(busy.id(), 180), NOW);
    }

    /** With the governor on, the plan spends its byte budget; off (or not Linux), only the check cap limits it. */
    @Test
    void rebalanceTakesTheByteBudgetFromTheGovernor() {
        BoardRepository repository = mock(BoardRepository.class);
        for (int i = 0; i < 200; i++) {
            boards.add(new BoardValue(i + 1, KEKA, 720, OLD, 0, 0, false));
        }
        when(repository.values(any(), any())).thenReturn(boards);
        EgressGovernor governor = mock(EgressGovernor.class);
        when(governor.checkBudgetKb(NOW)).thenReturn(100.0);

        CheckPlanner.Plan governed = new CheckPlanner(repository, governor(governor), true, 3000, 2700,
                new SimpleMeterRegistry()).rebalance(NOW);
        CheckPlanner.Plan ungoverned = new CheckPlanner(repository, governor(null), true, 3000, 2700,
                new SimpleMeterRegistry()).rebalance(NOW);

        assertThat(governed.intervals().values()).allSatisfy(s -> assertThat(s).isGreaterThan(2700));
        assertThat(ungoverned.intervals().values()).allSatisfy(s -> assertThat(s).isLessThanOrEqualTo(2700));
        verify(governor).planned(governed.costKb()); // so the budget can't grow far past what the boards use
    }

    /**
     * Issue #176: a tick re-plans every third tick, since the value query reads a month of postings. A tick a few
     * seconds early still counts.
     */
    @Test
    void aTickReplansEveryNineMinutes() {
        Instant start = Instant.parse("2026-12-03T15:00:00Z");
        BoardRepository repository = mock(BoardRepository.class);
        when(repository.values(any(), any())).thenReturn(List.of(board(GREENHOUSE, 0, 0, false, OLD)));
        var planner = new CheckPlanner(repository, governor(null), true, 3000, 2700, new SimpleMeterRegistry());

        for (int tick = 0; tick < 7; tick++) {
            planner.rebalanceIfDue(start.plusSeconds(180L * tick - (tick == 3 ? 20 : 0)));
        }

        // Ticks 0, 3 (20 s early) and 6.
        verify(repository, times(3)).values(any(), any());
    }

    @Test
    void rebalanceWithAdaptiveSchedulingOffWritesNothingWhenNothingChanged() {
        BoardRepository repository = mock(BoardRepository.class);
        when(repository.values(any(), any())).thenReturn(List.of(new BoardValue(1, GREENHOUSE, 180, OLD, 0, 0, false)));
        EgressGovernor governor = mock(EgressGovernor.class);

        new CheckPlanner(repository, governor(governor), false, 3000, 2700, new SimpleMeterRegistry()).rebalance(NOW);

        verify(repository, never()).setIntervals(anyMap(), any());
        verify(governor, never()).checkBudgetKb(any()); // a fixed plan has no budget to ask for
    }

    @Test
    void indianAndRemoteLocationsAreWanted() {
        Pattern wanted = Pattern.compile(CheckPlanner.RELEVANT_LOCATION, Pattern.CASE_INSENSITIVE);

        assertThat(List.of("Bengaluru, India", "Gurugram", "Remote - India", "Remote", "Anywhere", "Hyderabad / Pune",
                "Lucknow, Uttar Pradesh")) // issue #33: a city only the tagger used to know
                .allSatisfy(l -> assertThat(wanted.matcher(l).find()).as(l).isTrue());
        assertThat(List.of("San Francisco, CA", "London, UK", "Berlin", "Singapore", "Indianapolis, IN",
                "Indiana, United States"))
                .allSatisfy(l -> assertThat(wanted.matcher(l).find()).as(l).isFalse());
    }

    /** Every platform has a check cost, or planning would fail on its boards. */
    @Test
    void everySourceHasACheckCost() {
        assertThat(CheckPlanner.CHECK_COST_KB.keySet()).containsExactlyInAnyOrder(Source.values());
        assertThat(CheckPlanner.CHECK_COST_KB.values()).allSatisfy(kb -> assertThat(kb).isPositive());
    }
}
