package io.github.yuvrajtiwary.earlybird.poller;

import io.github.yuvrajtiwary.earlybird.config.ConditionalOnRole;
import io.github.yuvrajtiwary.earlybird.config.EarlyBirdProperties;
import io.github.yuvrajtiwary.earlybird.config.Role;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository.Heat;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * How often each board is checked (issue #18, spec 3.6 "adaptive intervals").
 *
 * <p>Render's free plan allows 5 GB of outbound traffic a month, and every check costs about 1.3 KB of it (the API
 * request plus the database writes). Checking all 342 boards every 3 minutes came to ~5.2 GB a month, while finding
 * about one new job an hour. So checks follow the jobs users want, tech jobs in India or remote (issue #100: only
 * tech postings count, since half the hot boards were hot for sales and operations jobs):
 * <ul>
 *   <li><b>Fresher</b> boards (issue #100), with a fresher-friendly, junior, new-grad or intern tech job open now or
 *       first seen in the last {@link #FRESHER_WINDOW}, keep their source's fastest interval
 *       ({@link Source#checkIntervalSeconds()}: 3 minutes; Keka's 10 is 12 in whole ticks) within
 *       {@link #FRESHER_SHARE} of the budget. Most users are freshers, and these are the boards that post for them.
 *       </li>
 *   <li><b>Hot</b> boards, with a live tech job first seen in the last {@link #HOT_WINDOW}, come next: the fastest
 *       interval too, while the fresher and hot boards together stay within {@link #HOT_SHARE} of the budget.</li>
 *   <li><b>Quiet</b> boards are checked every {@link #QUIET_MIN_INTERVAL_S} seconds, or less often when the hourly
 *       budget needs it, up to every {@link #MAX_INTERVAL_S}.</li>
 *   <li>Planned intervals are whole ticks ({@link #TICK_S}). A board is due at most 30 s early, so a 600 s interval
 *       would really be 720 s: the 9-minute tick is too early and the 12-minute one picks it up. Whole ticks keep
 *       the plan's checks per hour equal to what actually happens.</li>
 *   <li>Past their shares, fresher and hot boards slow down too, so the budget holds and quiet boards always keep at
 *       least {@code 1 - HOT_SHARE} of it.</li>
 * </ul>
 * With {@code ADAPTIVE_SCHEDULING=false} every board gets its source's fastest interval (the spec's v1 behaviour).
 * Runs at the start of every tick, so a board turns hot within one tick of a live India job.
 */
@Service
@ConditionalOnRole(Role.POLLER)
public class CheckPlanner {

    private static final Logger log = LoggerFactory.getLogger(CheckPlanner.class);

    static final Duration HOT_WINDOW = Duration.ofDays(7);
    static final Duration FRESHER_WINDOW = Duration.ofDays(30);
    /** QStash calls {@code /internal/tick} every 3 minutes (the internal scheduler does the same locally). */
    static final int TICK_S = 180;
    static final int QUIET_MIN_INTERVAL_S = 3 * TICK_S;
    /**
     * The slowest a quiet board is checked. Spec 3.6 said 30 minutes; issue #149 made it 45, so ~1,160 boards fit the
     * hourly budget instead of overrunning it. The planner still picks the shortest interval that fits, so quiet boards
     * are checked as often as the budget allows (about every 33 minutes with today's boards), and hot ones keep theirs.
     */
    static final int MAX_INTERVAL_S = 2700;
    static final double HOT_SHARE = 0.6;
    static final double FRESHER_SHARE = 0.3;
    /** A location some user could pick: India or remote. A Postgres regex, matched case-insensitively. */
    static final String HOT_LOCATION = "(" + CatchUp.INDIA_LOCATION + "|remote|anywhere|worldwide)";

    /**
     * @param intervals     seconds between checks, per board id
     * @param hotBoards     hot boards that aren't fresher boards
     * @param checksPerHour what the plan costs: the sum of 3600 / interval
     */
    public record Plan(Map<Long, Integer> intervals, int fresherBoards, int hotBoards, int quietBoards,
            double checksPerHour) {}

    private final BoardRepository boards;
    private final boolean adaptive;
    private final int budget;
    private final int maxIntervalS;
    private final AtomicLong planned = new AtomicLong();
    private volatile String lastSummary = "";

    @Autowired // the other constructor is for unit tests
    public CheckPlanner(BoardRepository boards, EarlyBirdProperties props, MeterRegistry meters) {
        this(boards, props.scheduler().adaptive(), props.scheduler().checksPerHour(),
                props.scheduler().maxIntervalMinutes() * 60, meters);
    }

    CheckPlanner(BoardRepository boards, boolean adaptive, int checksPerHour, MeterRegistry meters) {
        this(boards, adaptive, checksPerHour, MAX_INTERVAL_S, meters);
    }

    CheckPlanner(BoardRepository boards, boolean adaptive, int checksPerHour, int maxIntervalS, MeterRegistry meters) {
        this.boards = boards;
        this.adaptive = adaptive;
        this.budget = checksPerHour;
        this.maxIntervalS = maxIntervalS;
        meters.gauge("earlybird.poller.planned.checks.per.hour", planned);
    }

    /**
     * Issue #176: how often a tick re-plans. The heat query reads every board (~1,160 rows, ~0.7 GB a month of
     * Supabase egress when run every tick), and intervals change slowly: a board turning hot waits at most two more
     * ticks for its shorter interval, when quiet boards wait up to {@value #MAX_INTERVAL_S} s anyway.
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
        List<Heat> heat = boards.heat(now.minus(HOT_WINDOW), now.minus(FRESHER_WINDOW), HOT_LOCATION);
        Plan plan = adaptive ? plan(heat, budget, maxIntervalS) : fixed(heat);
        Map<Long, Integer> changed = new LinkedHashMap<>();
        for (Heat board : heat) {
            int interval = plan.intervals().get(board.id());
            if (interval != board.checkIntervalS()) {
                changed.put(board.id(), interval);
            }
        }
        int updated = changed.isEmpty() ? 0 : boards.setIntervals(changed, now);
        planned.set(Math.round(plan.checksPerHour()));

        String summary = "%d fresher, %d hot, %d quiet boards, ~%d checks/hour".formatted(
                plan.fresherBoards(), plan.hotBoards(), plan.quietBoards(), Math.round(plan.checksPerHour()));
        if (updated > 0 || !summary.equals(lastSummary)) {
            log.info("Check plan: {} (budget {}{}); {} intervals changed", summary, budget,
                    adaptive ? "" : ", adaptive scheduling off", updated);
            if (adaptive && plan.checksPerHour() > budget) {
                log.warn("{} boards don't fit {} checks/hour even at {} min; raise POLLER_CHECKS_PER_HOUR or remove "
                        + "boards", heat.size(), budget, maxIntervalS / 60);
            }
            lastSummary = summary;
        }
        return plan;
    }

    private enum Tier { FRESHER, HOT, QUIET }

    private static Tier tier(Heat board) {
        return board.fresher() ? Tier.FRESHER : board.hot() ? Tier.HOT : Tier.QUIET;
    }

    static Plan plan(List<Heat> boards, int budgetPerHour) {
        return plan(boards, budgetPerHour, MAX_INTERVAL_S);
    }

    /**
     * The budgeted plan: pure, so the arithmetic is unit-tested on its own. No board waits longer than
     * {@code maxIntervalS} ({@value #MAX_INTERVAL_S} s unless POLLER_MAX_INTERVAL_MINUTES says otherwise), even when
     * that overruns the budget.
     */
    static Plan plan(List<Heat> boards, int budgetPerHour, int maxIntervalS) {
        Map<Tier, Double> demand = new java.util.EnumMap<>(Tier.class);
        Map<Tier, Integer> count = new java.util.EnumMap<>(Tier.class);
        for (Heat b : boards) {
            Tier tier = tier(b);
            demand.merge(tier, 3600.0 / base(tier, b.source()), Double::sum);
            count.merge(tier, 1, Integer::sum);
        }
        double fresherDemand = demand.getOrDefault(Tier.FRESHER, 0.0);
        double hotDemand = demand.getOrDefault(Tier.HOT, 0.0);
        double quietDemand = demand.getOrDefault(Tier.QUIET, 0.0);

        // Fresher boards first, within their share; hot boards in what's left of the hot share; quiet the rest.
        double fresherScale = Math.max(1, fresherDemand / (FRESHER_SHARE * budgetPerHour));
        double fresherUse = fresherDemand / fresherScale;
        double hotScale = Math.max(1, hotDemand / (HOT_SHARE * budgetPerHour - fresherUse));
        double room = budgetPerHour - fresherUse - hotDemand / hotScale; // at least (1 - HOT_SHARE) of the budget
        double quietScale = Math.max(1, quietDemand / room);
        Map<Tier, Double> scale = Map.of(Tier.FRESHER, fresherScale, Tier.HOT, hotScale, Tier.QUIET, quietScale);

        Map<Long, Integer> intervals = new LinkedHashMap<>();
        double checks = 0;
        for (Heat b : boards) {
            Tier tier = tier(b);
            int interval = Math.min(maxIntervalS, roundUpToTicks(base(tier, b.source()) * scale.get(tier)));
            intervals.put(b.id(), interval);
            checks += 3600.0 / interval;
        }
        return new Plan(intervals, count.getOrDefault(Tier.FRESHER, 0), count.getOrDefault(Tier.HOT, 0),
                count.getOrDefault(Tier.QUIET, 0), checks);
    }

    /** Adaptive scheduling off: every board at its source's fastest interval. */
    static Plan fixed(List<Heat> boards) {
        Map<Long, Integer> intervals = new LinkedHashMap<>();
        double checks = 0;
        int fresher = 0;
        int hot = 0;
        for (Heat b : boards) {
            intervals.put(b.id(), fastest(b.source()));
            checks += 3600.0 / fastest(b.source());
            fresher += b.fresher() ? 1 : 0;
            hot += b.hot() && !b.fresher() ? 1 : 0;
        }
        return new Plan(intervals, fresher, hot, boards.size() - fresher - hot, checks);
    }

    /** A tier's interval before any budget scaling: the source's fastest for fresher and hot boards. */
    private static int base(Tier tier, Source source) {
        return tier == Tier.QUIET ? quietBase(source) : roundUpToTicks(fastest(source));
    }

    private static int fastest(Source source) {
        return source.checkIntervalSeconds();
    }

    private static int quietBase(Source source) {
        return roundUpToTicks(Math.max(QUIET_MIN_INTERVAL_S, fastest(source)));
    }

    private static int roundUpToTicks(double seconds) {
        return (int) Math.ceil(seconds / TICK_S - 1e-9) * TICK_S;
    }
}
