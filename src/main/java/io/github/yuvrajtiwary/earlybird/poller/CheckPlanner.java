package io.github.yuvrajtiwary.earlybird.poller;

import io.github.yuvrajtiwary.earlybird.config.ConditionalOnRole;
import io.github.yuvrajtiwary.earlybird.config.EarlyBirdProperties;
import io.github.yuvrajtiwary.earlybird.config.Role;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository.BoardValue;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * How often each board is checked (spec 3.6 "adaptive intervals"; issues #18, #100 and #243).
 *
 * <p>Render's free plan includes 5 GB of outbound traffic a month, and every check spends some of it. A check is worth
 * the jobs users want that it finds early: tech jobs in India or remote, fresher ones most of all. So each board is
 * checked at a rate proportional to √(value ÷ cost), the rate that makes the average wait of a wanted job shortest
 * for the bytes spent (with a job appearing at random within an interval, a board's jobs wait half its interval on
 * average; minimising that sum within a byte budget gives this square root).
 * <ul>
 *   <li><b>Value</b>: the India or remote tech jobs the board posted in the last {@link #VALUE_WINDOW}, each
 *       fresher, junior, new-grad or intern job counting {@code 1 + }{@link #FRESHER_WEIGHT} times, plus
 *       {@link #OPEN_FRESHER_BONUS} while such a job is open there and a {@link #PRIOR} every board keeps. A board
 *       younger than the window is scaled up to its age (at least {@link #MIN_HISTORY}).</li>
 *   <li><b>Cost</b>: the bytes one check sends, by platform ({@link #CHECK_COST_KB}). A 304 on Greenhouse, Lever or
 *       Ashby's shared connection is a fraction of a kilobyte; Keka, Workday, Oracle, Eightfold and Zoho have a host
 *       per company, so every check opens a new TLS connection and acknowledges a whole download.</li>
 *   <li><b>Budget</b>: at most {@code POLLER_CHECKS_PER_HOUR} checks, and the byte budget the {@link EgressGovernor}
 *       sets from what the month has left. No board is checked faster than its source allows, nor slower than every
 *       {@code POLLER_MAX_INTERVAL_MINUTES} while that costs at most {@link #FLOOR_SHARE} of the budget; when it would
 *       cost more, the slowest boards wait longer, up to {@link #LONGEST_INTERVAL_S}, and in a month with no bytes
 *       to spare up to {@link #EMERGENCY_INTERVAL_S}.</li>
 *   <li><b>Workday</b>: Workday rate-limits production's shared address, so one lane checks one Workday board at a
 *       time and manages about {@link #WORKDAY_CHECKS_PER_HOUR} an hour. Planning more only defers them, so Workday's
 *       checks are scaled to the lane, the most valuable boards first.</li>
 *   <li>Intervals snap to a short ladder of whole ticks ({@link #LADDER_S}), so a re-plan changes few boards.</li>
 * </ul>
 * With {@code ADAPTIVE_SCHEDULING=false} every board gets its source's fastest interval (the spec's v1 behaviour).
 */
@Service
@ConditionalOnRole(Role.POLLER)
public class CheckPlanner {

    private static final Logger log = LoggerFactory.getLogger(CheckPlanner.class);

    /** QStash calls {@code /internal/tick} every 3 minutes (the internal scheduler does the same locally). */
    static final int TICK_S = 180;
    static final Duration VALUE_WINDOW = Duration.ofDays(30);
    static final Duration MIN_HISTORY = Duration.ofDays(7);
    /** A fresher job counts three times: most users are freshers, and these jobs are the rarest. */
    static final double FRESHER_WEIGHT = 2;
    static final double OPEN_FRESHER_BONUS = 1;
    /** What a board with no wanted job in the window is still credited with, so it's still checked now and then. */
    static final double PRIOR = 0.5;
    /** The longest wait the default {@code POLLER_MAX_INTERVAL_MINUTES} allows (issue #233). */
    static final int MAX_INTERVAL_S = 2700;
    /** The longest a board waits when the month's bytes are short. */
    static final int LONGEST_INTERVAL_S = 6 * 3600;
    /**
     * The longest a board waits when the month's bytes can't afford even {@link #LONGEST_INTERVAL_S} for every board.
     * Render suspends the service for the rest of the month once its 5 GB are used, which stops alerts, the website
     * and the bot; a check a day is the better of the two.
     */
    static final int EMERGENCY_INTERVAL_S = 24 * 3600;
    /** The most of the budget that checking every board at {@code POLLER_MAX_INTERVAL_MINUTES} may take. */
    static final double FLOOR_SHARE = 0.5;
    /** Checks an hour Workday's lane manages; issue #243 measured ~220 behind Workday's 429s. */
    static final double WORKDAY_CHECKS_PER_HOUR = 200;

    /**
     * Kilobytes sent per check, by platform. Measured on 2026-12-22 (issue #243) with Java's HTTP client, set up as in
     * production, against the laptop's network counter: a Greenhouse 304 on a shared connection ~0.25 KB, a Keka check
     * (new TLS connection, ~50 KB gzipped list) ~2.5 KB. The rest are estimated from the same parts: a host per
     * company and the size of what they send back (Zoho's ~400 KB page is acknowledged packet by packet). Only the
     * ratios matter to the plan; the governor measures the real total.
     */
    static final Map<Source, Double> CHECK_COST_KB = costs();

    /** Intervals a plan uses, in seconds: whole ticks, closer together where they're short. */
    static final int[] LADDER_S = {180, 360, 540, 720, 900, 1080, 1260, 1440, 1620, 1800, 2160, 2520, 2700, 3240,
            3600, 4500, 5400, 6300, 7200, 9000, 10800, 12600, 14400, 18000, 21600, 28800, 36000, 43200, 57600, 72000,
            86400};

    /** A location some user could pick: India or remote. A Postgres regex, matched case-insensitively. */
    static final String RELEVANT_LOCATION = "(" + CatchUp.INDIA_LOCATION + "|remote|anywhere|worldwide)";

    /**
     * What a re-plan may spend in an hour.
     *
     * @param checksPerHour board checks
     * @param costKb        estimated kilobytes of checks ({@link #CHECK_COST_KB}); infinite when nothing limits bytes
     */
    public record Budget(double checksPerHour, double costKb) {}

    /**
     * @param intervals            seconds between checks, per board id
     * @param checksPerHour        checks an hour the plan makes (Workday's within its lane)
     * @param costKb               estimated kilobytes an hour those checks send
     * @param expectedDelayMinutes the average wait of a wanted job before a check finds it, weighted by value
     * @param floorIntervalS       the longest interval the plan allows
     */
    public record Plan(Map<Long, Integer> intervals, double checksPerHour, double costKb, double expectedDelayMinutes,
            int floorIntervalS) {}

    private final BoardRepository boards;
    private final ObjectProvider<EgressGovernor> governor;
    private final boolean adaptive;
    private final int checksPerHour;
    private final int maxIntervalS;
    private final AtomicLong plannedChecks = new AtomicLong();
    private final AtomicLong plannedKb = new AtomicLong();
    private final AtomicLong expectedDelaySeconds = new AtomicLong();
    private volatile String lastSummary = "";

    @Autowired // the other constructor is for unit tests
    public CheckPlanner(BoardRepository boards, ObjectProvider<EgressGovernor> governor, EarlyBirdProperties props,
            MeterRegistry meters) {
        this(boards, governor, props.scheduler().adaptive(), props.scheduler().checksPerHour(),
                props.scheduler().maxIntervalMinutes() * 60, meters);
    }

    CheckPlanner(BoardRepository boards, ObjectProvider<EgressGovernor> governor, boolean adaptive, int checksPerHour,
            int maxIntervalS, MeterRegistry meters) {
        this.boards = boards;
        this.governor = governor;
        this.adaptive = adaptive;
        this.checksPerHour = checksPerHour;
        this.maxIntervalS = maxIntervalS;
        meters.gauge("earlybird.poller.planned.checks.per.hour", plannedChecks);
        meters.gauge("earlybird.poller.planned.kb.per.hour", plannedKb);
        meters.gauge("earlybird.poller.expected.delay.seconds", expectedDelaySeconds);
    }

    /**
     * Issue #176: how often a tick re-plans. The value query reads the last month's postings, and intervals change
     * slowly: a board that posts a wanted job waits at most two more ticks for its shorter interval.
     */
    static final Duration REPLAN_EVERY = Duration.ofSeconds(3L * TICK_S);

    private Instant lastPlanned;

    /**
     * A tick's planning: {@link #rebalance} if the last plan is {@link #REPLAN_EVERY} old (30 s early counts, as a
     * tick starts a little before or after its minute), else nothing.
     */
    public synchronized void rebalanceIfDue(Instant now) {
        if (lastPlanned != null && now.isBefore(lastPlanned.plus(REPLAN_EVERY).minusSeconds(30))) {
            return;
        }
        rebalance(now);
        lastPlanned = now;
    }

    /** Works out every enabled board's interval and stores the ones that changed. */
    public Plan rebalance(Instant now) {
        List<BoardValue> values = boards.values(now.minus(VALUE_WINDOW), RELEVANT_LOCATION);
        Plan plan;
        if (adaptive) {
            EgressGovernor bytes = governor.getIfAvailable();
            double costKb = bytes == null ? Double.POSITIVE_INFINITY : bytes.checkBudgetKb(now);
            plan = plan(values, new Budget(checksPerHour, costKb), maxIntervalS, now);
            if (bytes != null) {
                bytes.planned(plan.costKb());
            }
        } else {
            plan = fixed(values, now);
        }
        Map<Long, Integer> changed = new LinkedHashMap<>();
        for (BoardValue board : values) {
            int interval = plan.intervals().get(board.id());
            if (interval != board.checkIntervalS()) {
                changed.put(board.id(), interval);
            }
        }
        int updated = changed.isEmpty() ? 0 : boards.setIntervals(changed, now);
        plannedChecks.set(Math.round(plan.checksPerHour()));
        plannedKb.set(Math.round(plan.costKb()));
        expectedDelaySeconds.set(Math.round(plan.expectedDelayMinutes() * 60));

        String summary = "%d boards, ~%d checks/hour, ~%d KB/hour, a wanted job waits ~%d min, slowest every %d min"
                .formatted(values.size(), Math.round(plan.checksPerHour()), Math.round(plan.costKb()),
                        Math.round(plan.expectedDelayMinutes()), plan.floorIntervalS() / 60);
        if (updated > 0 || !summary.equals(lastSummary)) {
            log.info("Check plan: {}{}; {} intervals changed", summary, adaptive ? "" : " (adaptive scheduling off)",
                    updated);
            lastSummary = summary;
        }
        return plan;
    }

    /**
     * Each board's slowest rate: {@code floorRate}, but no slower than {@code lowest} and no faster than its source
     * allows. Workday's lane has a floor of its own, as ~350 boards can't all be checked every 45 minutes in ~200 checks
     * an hour.
     */
    private static double[] floors(List<BoardValue> boards, double[] fastest, double floorRate, double lowest,
            long workdayBoards) {
        double floor = Math.max(lowest, floorRate);
        double workdayFloor = workdayBoards == 0 ? floor
                : Math.min(floor, Math.max(lowest, FLOOR_SHARE * WORKDAY_CHECKS_PER_HOUR / workdayBoards));
        double[] floors = new double[boards.size()];
        for (int i = 0; i < floors.length; i++) {
            floors[i] = Math.min(fastest[i], boards.get(i).source() == Source.WORKDAY ? workdayFloor : floor);
        }
        return floors;
    }

    /** How many times over the budget checking every board at its floor would be. */
    private static double over(List<BoardValue> boards, double[] floors, Budget budget) {
        Totals atFloor = totals(boards, i -> floors[i]);
        return Math.max(atFloor.cost() / budget.costKb(), atFloor.checks() / budget.checksPerHour());
    }

    /** Adaptive scheduling off: every board at its source's fastest interval. */
    static Plan fixed(List<BoardValue> boards, Instant now) {
        Map<Long, Integer> intervals = new LinkedHashMap<>();
        double checks = 0;
        double cost = 0;
        for (BoardValue b : boards) {
            int interval = b.source().checkIntervalSeconds();
            intervals.put(b.id(), interval);
            checks += 3600.0 / interval;
            cost += CHECK_COST_KB.get(b.source()) * 3600.0 / interval;
        }
        return new Plan(intervals, checks, cost, delayMinutes(boards, intervals, now),
                boards.stream().mapToInt(b -> b.source().checkIntervalSeconds()).max().orElse(TICK_S));
    }

    /**
     * The budgeted plan: pure, so the arithmetic is unit-tested on its own.
     *
     * @param preferredLongestS the longest interval while it fits ({@code POLLER_MAX_INTERVAL_MINUTES})
     */
    static Plan plan(List<BoardValue> boards, Budget budget, int preferredLongestS, Instant now) {
        int n = boards.size();
        if (n == 0) {
            return new Plan(Map.of(), 0, 0, 0, preferredLongestS);
        }
        double[] weight = new double[n]; // √(value ÷ cost)
        double[] fastest = new double[n];
        for (int i = 0; i < n; i++) {
            BoardValue b = boards.get(i);
            weight[i] = Math.sqrt(value(b, now) / CHECK_COST_KB.get(b.source()));
            fastest[i] = 3600.0 / roundUpToTicks(b.source().checkIntervalSeconds());
        }

        // The floor: every board at the preferred longest interval, unless that alone takes over FLOOR_SHARE of the
        // budget; then as slow as it must be, up to LONGEST_INTERVAL_S.
        double longest = 3600.0 / LONGEST_INTERVAL_S;
        double preferred = 3600.0 / preferredLongestS;
        Totals atPreferred = totals(boards, i -> Math.min(preferred, fastest[i]));
        double fit = Math.min(FLOOR_SHARE * budget.costKb() / atPreferred.cost(),
                FLOOR_SHARE * budget.checksPerHour() / atPreferred.checks());
        double floorRate = fit >= 1 ? preferred : preferred * fit;
        long workdayBoards = boards.stream().filter(b -> b.source() == Source.WORKDAY).count();
        double[] floors = floors(boards, fastest, floorRate, longest, workdayBoards);
        // Issue #243: a month that can't afford every board every LONGEST_INTERVAL_S lets the quiet ones wait longer,
        // the floor still taking at most FLOOR_SHARE, up to EMERGENCY_INTERVAL_S; if even that doesn't fit, every
        // board slows alike. On production's boards (2026-12-22), a budget of 300 KB an hour gave a wanted job a wait
        // of ~2.2 hours this way, against ~4 with every board slowed alike.
        if (over(boards, floors, budget) > 1) {
            floors = floors(boards, fastest, floorRate, 3600.0 / EMERGENCY_INTERVAL_S, workdayBoards);
            double over = over(boards, floors, budget);
            if (over > 1) {
                for (int i = 0; i < n; i++) {
                    floors[i] = Math.max(3600.0 / EMERGENCY_INTERVAL_S, floors[i] / over);
                }
            }
        }
        double[] floor = floors; // effectively final, for the lambdas below

        // The largest k whose rates k·√(value ÷ cost), between floor and fastest, fit the budget.
        double k = largest(Double.MAX_VALUE, x -> fits(totals(boards, rates(weight, fastest, floor, x)), budget));
        Rate chosen = rates(weight, fastest, floor, k);
        double[] rate = new double[n];
        for (int i = 0; i < n; i++) {
            rate[i] = chosen.at(i);
        }
        // Workday beyond its lane would only be deferred, so its boards get the largest k (up to the others') whose
        // rates fit the lane: the most valuable still first. If even its floor doesn't fit, all of them slow alike.
        if (workdaySum(boards, chosen) > WORKDAY_CHECKS_PER_HOUR) {
            double kw = largest(k,
                    x -> workdaySum(boards, rates(weight, fastest, floor, x)) <= WORKDAY_CHECKS_PER_HOUR);
            Rate lane = rates(weight, fastest, floor, kw);
            double sum = workdaySum(boards, lane);
            double scale = sum > WORKDAY_CHECKS_PER_HOUR ? WORKDAY_CHECKS_PER_HOUR / sum : 1;
            for (int i = 0; i < n; i++) {
                if (boards.get(i).source() == Source.WORKDAY) {
                    rate[i] = Math.max(Math.min(longest, floor[i]), lane.at(i) * scale);
                }
            }
        }

        Map<Long, Integer> intervals = new LinkedHashMap<>();
        double checks = 0;
        double cost = 0;
        int slowest = 0;
        for (int i = 0; i < n; i++) {
            BoardValue b = boards.get(i);
            int interval = Math.max(roundUpToTicks(b.source().checkIntervalSeconds()), onLadder(3600.0 / rate[i]));
            intervals.put(b.id(), interval);
            checks += 3600.0 / interval;
            cost += CHECK_COST_KB.get(b.source()) * 3600.0 / interval;
            slowest = Math.max(slowest, interval);
        }
        return new Plan(intervals, checks, cost, delayMinutes(boards, intervals, now), slowest);
    }

    /** A board's value: see the class comment. */
    static double value(BoardValue board, Instant now) {
        double wanted = board.relevant() + FRESHER_WEIGHT * board.fresher();
        if (board.createdAt() != null) {
            Duration age = Duration.between(board.createdAt(), now);
            if (age.compareTo(VALUE_WINDOW) < 0) {
                wanted *= (double) VALUE_WINDOW.toSeconds() / Math.max(MIN_HISTORY.toSeconds(), age.toSeconds());
            }
        }
        return wanted + (board.openFresher() ? OPEN_FRESHER_BONUS : 0) + PRIOR;
    }

    /** Average wait of a wanted job in minutes: half a board's interval, weighted by the board's value. */
    static double delayMinutes(List<BoardValue> boards, Map<Long, Integer> intervals, Instant now) {
        double weighted = 0;
        double total = 0;
        for (BoardValue b : boards) {
            double v = value(b, now);
            weighted += v * intervals.get(b.id()) / 2.0;
            total += v;
        }
        return total == 0 ? 0 : weighted / total / 60;
    }

    @FunctionalInterface
    private interface Rate {
        double at(int board);
    }

    private record Totals(double checks, double cost) {}

    private static Rate rates(double[] weight, double[] fastest, double[] floors, double k) {
        return i -> Math.min(fastest[i], Math.max(floors[i], k * weight[i]));
    }

    /** Checks and cost an hour at these rates, Workday's counted only up to what its lane manages. */
    private static Totals totals(List<BoardValue> boards, Rate rate) {
        double checks = 0;
        double cost = 0;
        double workday = 0;
        for (int i = 0; i < boards.size(); i++) {
            Source source = boards.get(i).source();
            double r = rate.at(i);
            if (source == Source.WORKDAY) {
                workday += r;
            } else {
                checks += r;
                cost += CHECK_COST_KB.get(source) * r;
            }
        }
        workday = Math.min(workday, WORKDAY_CHECKS_PER_HOUR);
        return new Totals(checks + workday, cost + CHECK_COST_KB.get(Source.WORKDAY) * workday);
    }

    /**
     * The largest k in [0, {@code upTo}] that {@code fits} (it holds for every smaller k too), or 0 if none does.
     * Doubles from 1 while it fits, then halves the gap 60 times.
     */
    private static double largest(double upTo, java.util.function.DoublePredicate fits) {
        double lo = 0;
        double hi = Math.min(1, upTo);
        while (hi < upTo && hi < 1e9 && fits.test(hi)) {
            lo = hi;
            hi = Math.min(upTo, hi * 2);
        }
        if (fits.test(hi)) {
            return hi;
        }
        for (int step = 0; step < 60; step++) {
            double mid = (lo + hi) / 2;
            if (fits.test(mid)) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static double workdaySum(List<BoardValue> boards, Rate rate) {
        double sum = 0;
        for (int i = 0; i < boards.size(); i++) {
            sum += boards.get(i).source() == Source.WORKDAY ? rate.at(i) : 0;
        }
        return sum;
    }

    private static boolean fits(Totals totals, Budget budget) {
        return totals.checks() <= budget.checksPerHour() && totals.cost() <= budget.costKb();
    }

    /** The ladder interval nearest {@code seconds} (by ratio), within the ladder's ends. */
    static int onLadder(double seconds) {
        int best = LADDER_S[0];
        for (int step : LADDER_S) {
            if (Math.abs(Math.log(step / seconds)) < Math.abs(Math.log(best / seconds))) {
                best = step;
            }
        }
        return best;
    }

    private static int roundUpToTicks(double seconds) {
        return (int) Math.ceil(seconds / TICK_S - 1e-9) * TICK_S;
    }

    private static Map<Source, Double> costs() {
        Map<Source, Double> kb = new EnumMap<>(Source.class);
        for (Source source : Source.values()) {
            kb.put(source, switch (source) {
                case GREENHOUSE, LEVER, ASHBY -> 0.35;
                case KEKA -> 2.6;
                case WORKDAY, ORACLE -> 3.0;
                case EIGHTFOLD -> 3.5;
                case ZOHO -> 10.0;
            });
        }
        return Map.copyOf(kb);
    }
}
