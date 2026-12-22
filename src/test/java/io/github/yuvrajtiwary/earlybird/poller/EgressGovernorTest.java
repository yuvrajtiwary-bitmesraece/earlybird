package io.github.yuvrajtiwary.earlybird.poller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.common.NetworkTraffic;
import io.github.yuvrajtiwary.earlybird.persistence.EgressRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Issue #243: Render stops the service for the rest of the month once its 5 GB are used, so the board checks get what
 * the month has left, measured, not guessed.
 */
class EgressGovernorTest {

    private static final long MONTHLY = 5_000_000_000L;
    private static final Instant NOW = Instant.parse("2026-12-22T15:00:00Z"); // 225 hours to January
    private static final LocalDate DECEMBER = LocalDate.parse("2026-12-01");
    private static final LocalDate JANUARY = LocalDate.parse("2027-01-01");

    private final NetworkTraffic network = mock(NetworkTraffic.class);
    private final EgressRepository months = mock(EgressRepository.class);
    private final Map<LocalDate, Long> stored = new HashMap<>();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private EgressGovernor governor;

    @BeforeEach
    void setUp() {
        when(months.add(any(), anyLong(), any(), any())).thenAnswer(call -> {
            LocalDate month = call.getArgument(0);
            long total = stored.merge(month, Math.max(0, call.<Long>getArgument(1)), Long::sum);
            return new EgressRepository.Month(month, total, call.getArgument(2));
        });
        when(months.lastCheckBudgetKb()).thenReturn(Optional.empty());
        stored.put(DECEMBER, 4_500_000_000L);
        when(network.sentBytes()).thenReturn(OptionalLong.of(0)); // a container that just started
        governor = new EgressGovernor(network, months, MONTHLY, meters);
    }

    private double round(Instant at, long sent) {
        when(network.sentBytes()).thenReturn(OptionalLong.of(sent));
        return governor.checkBudgetKb(at);
    }

    /** What the rest of December allows an hour, in bytes, after {@code used}. */
    private static double allowed(long used, Instant at) {
        double hours = Duration.between(at, Instant.parse("2027-01-01T00:00:00Z")).toSeconds() / 3600.0;
        return (MONTHLY * EgressGovernor.TARGET_SHARE - used) / hours;
    }

    @Test
    void offWithNoAllowance() {
        var off = new EgressGovernor(network, months, 0, new SimpleMeterRegistry());
        when(network.sentBytes()).thenReturn(OptionalLong.of(1));

        assertThat(off.checkBudgetKb(NOW)).isInfinite();
        assertThat(off.share()).isEqualTo(1);
        verifyNoInteractions(months);
    }

    /**
     * Without a counter (not Linux) the month's bytes are estimated from the plan, so a host without one still stays
     * inside the allowance instead of checking without limit.
     */
    @Test
    void withoutACounterTheBytesAreEstimatedFromThePlan() {
        when(network.sentBytes()).thenReturn(OptionalLong.empty());
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var estimating = new EgressGovernor(network, months, MONTHLY, registry);

        double first = estimating.checkBudgetKb(NOW);
        estimating.planned(100);
        estimating.checkBudgetKb(NOW.plus(Duration.ofMinutes(30)));

        assertThat(first).isFinite();
        verify(months).add(DECEMBER, 0, null, NOW);
        long expected = Math.round(0.5 * (EgressGovernor.OTHER_TRAFFIC_GUESS_KB
                + EgressGovernor.REAL_BYTES_PER_ESTIMATED * 100) * 1000);
        verify(months).add(eq(DECEMBER), eq(expected), any(), eq(NOW.plus(Duration.ofMinutes(30))));
        assertThat(registry.get("earlybird.egress.estimated").gauge().value()).isEqualTo(1);
    }

    /** On Kubernetes a crashed container restarts with its counter: what the last process recorded isn't added again. */
    @Test
    void bytesSentBeforeThisProcessStartedAreNotCountedAgain() {
        when(network.sentBytes()).thenReturn(OptionalLong.of(7_000_000));
        var restarted = new EgressGovernor(network, months, MONTHLY, new SimpleMeterRegistry());
        when(network.sentBytes()).thenReturn(OptionalLong.of(7_500_000));

        restarted.checkBudgetKb(NOW);

        verify(months).add(DECEMBER, 500_000, null, NOW);
    }

    /** A counter that could be read at the start and can't now: the round is skipped, not guessed. */
    @Test
    void aRoundWhoseCounterCantBeReadIsSkipped() {
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(900.0));
        round(NOW, 1_000);
        when(network.sentBytes()).thenReturn(OptionalLong.empty());

        assertThat(governor.checkBudgetKb(NOW.plus(Duration.ofMinutes(9)))).isEqualTo(900.0);
        verify(months, never()).add(any(), anyLong(), any(), eq(NOW.plus(Duration.ofMinutes(9))));
    }

    /** The first round counts everything since the container started, and starts from what the month allows. */
    @Test
    void theFirstRoundRecordsTheBytesSinceStartAndStartsFromTheMonthsAllowance() {
        double budget = round(NOW, 1_000_000);

        verify(months).add(DECEMBER, 1_000_000, null, NOW);
        assertThat(budget).isCloseTo(allowed(4_501_000_000L, NOW) / 1000 - EgressGovernor.OTHER_TRAFFIC_GUESS_KB,
                within(0.01));
        assertThat(meters.get("earlybird.egress.month.bytes").gauge().value()).isEqualTo(4_501_000_000.0);
        assertThat(meters.get("earlybird.egress.allowance.bytes").gauge().value()).isEqualTo(MONTHLY);
        assertThat(meters.get("earlybird.egress.measured.bytes.per.hour").gauge().value()).as("not yet").isEqualTo(-1);
    }

    /** A restart keeps the budget the last instance reached instead of guessing again. */
    @Test
    void aRestartGoesOnFromTheStoredBudget() {
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(640.0));

        assertThat(round(NOW, 1_000_000)).isEqualTo(640.0);
        verify(months).add(DECEMBER, 1_000_000, 640.0, NOW);
    }

    @Test
    void theBudgetFallsWhileMoreIsSentThanTheMonthAllowsAndRisesWhileLess() {
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(2000.0));
        round(NOW, 0);
        // 2 MB in 20 minutes is 6 MB an hour; the rest of December allows ~1.8.
        double fell = round(NOW.plus(Duration.ofMinutes(20)), 2_000_000);
        assertThat(fell).isCloseTo(2000 + (allowed(4_502_000_000L, NOW.plus(Duration.ofMinutes(20))) - 6_000_000)
                / 1000 / 6, within(0.01)); // 20 minutes of a 2-hour response

        var other = new EgressGovernor(network, months, MONTHLY, new SimpleMeterRegistry());
        when(network.sentBytes()).thenReturn(OptionalLong.of(10_000_000));
        other.checkBudgetKb(NOW);
        when(network.sentBytes()).thenReturn(OptionalLong.of(10_100_000)); // 0.3 MB an hour
        assertThat(other.checkBudgetKb(NOW.plus(Duration.ofMinutes(20)))).isGreaterThan(2000);
    }

    /** Minutes after a start measure the start, not the steady rate, so the budget waits for 20 of them. */
    @Test
    void aRateIsMeasuredOnlyOverTwentyMinutesOrMore() {
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(2000.0));
        round(NOW, 0);

        assertThat(round(NOW.plus(Duration.ofMinutes(9)), 5_000_000)).isEqualTo(2000.0);
        assertThat(round(NOW.plus(Duration.ofMinutes(20)), 5_000_000)).isLessThan(2000.0);
    }

    /** The rate is the last hour's: what was sent before it no longer counts. */
    @Test
    void theRateIsTheLastHours() {
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(2000.0));
        round(NOW, 0);
        round(NOW.plus(Duration.ofMinutes(30)), 50_000_000); // a burst
        for (int minutes = 40; minutes <= 120; minutes += 10) {
            round(NOW.plus(Duration.ofMinutes(minutes)), 50_000_000 + (minutes - 30) * 10_000L);
        }

        assertThat(meters.get("earlybird.egress.measured.bytes.per.hour").gauge().value())
                .isCloseTo(600_000, within(1.0)); // 10 KB a minute
    }

    /**
     * When the boards need less than the month allows, the budget stays near what the plan spends, so it can come
     * down quickly when it has to.
     */
    @Test
    void theBudgetStaysNearWhatThePlanSpends() {
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(2000.0));
        round(NOW, 0);
        governor.planned(400);

        assertThat(round(NOW.plus(Duration.ofMinutes(20)), 1)).isEqualTo(400 * EgressGovernor.PLAN_HEADROOM
                + EgressGovernor.PLAN_HEADROOM_KB);

        governor.planned(Double.POSITIVE_INFINITY); // nothing to go by
        assertThat(round(NOW.plus(Duration.ofMinutes(40)), 2)).isGreaterThan(600);
    }

    @Test
    void theBudgetStaysWithinItsBounds() {
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(60.0));
        round(NOW, 0);
        assertThat(round(NOW.plus(Duration.ofMinutes(30)), 100_000_000)).isEqualTo(EgressGovernor.MIN_BUDGET_KB);

        stored.put(DECEMBER, 0L);
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(49_900.0));
        var roomy = new EgressGovernor(network, months, MONTHLY, new SimpleMeterRegistry());
        when(network.sentBytes()).thenReturn(OptionalLong.of(0));
        roomy.checkBudgetKb(NOW);
        when(network.sentBytes()).thenReturn(OptionalLong.of(1));
        assertThat(roomy.checkBudgetKb(NOW.plus(Duration.ofMinutes(30)))).isEqualTo(EgressGovernor.MAX_BUDGET_KB);
    }

    /** Within the last 1% the checks drop to about once a day at once, and the nightly catch-up stops. */
    @Test
    void nearTheAllowanceTheChecksDropToTheMinimumAndWorkThatCanWaitStops() {
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(2000.0));
        stored.put(DECEMBER, 4_960_000_000L);

        assertThat(round(NOW, 1)).isEqualTo(EgressGovernor.MIN_BUDGET_KB);
        assertThat(governor.share()).isZero();
    }

    @Test
    void theShareIsTheBudgetAgainstAFullOne() {
        when(months.lastCheckBudgetKb()).thenReturn(Optional.of(EgressGovernor.FULL_BUDGET_KB / 2));
        assertThat(governor.share()).as("before the first round").isEqualTo(1);

        round(NOW, 1);
        assertThat(governor.share()).isEqualTo(0.5);
    }

    /** A new UTC month is a new row; its allowance starts over. */
    @Test
    void aNewMonthIsCountedOnItsOwn() {
        round(Instant.parse("2026-12-31T23:55:00Z"), 1_000);
        round(Instant.parse("2027-01-01T00:04:00Z"), 3_000);

        verify(months).add(eq(JANUARY), eq(2_000L), any(), eq(Instant.parse("2027-01-01T00:04:00Z")));
        assertThat(stored.get(JANUARY)).isEqualTo(2_000);
    }

    /** A counter lower than the last round's is a new one (a new network namespace): counted from zero. */
    @Test
    void aCounterThatStartsOverIsCountedFromZero() {
        round(NOW, 5_000_000);
        round(NOW.plus(Duration.ofMinutes(9)), 1_000_000);

        verify(months).add(eq(DECEMBER), eq(1_000_000L), any(), eq(NOW.plus(Duration.ofMinutes(9))));
        verify(months, never()).add(any(), longThat(n -> n < 0), any(), any());
    }
}
