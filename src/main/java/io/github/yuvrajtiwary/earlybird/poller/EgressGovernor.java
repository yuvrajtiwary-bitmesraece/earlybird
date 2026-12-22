package io.github.yuvrajtiwary.earlybird.poller;

import io.github.yuvrajtiwary.earlybird.common.NetworkTraffic;
import io.github.yuvrajtiwary.earlybird.common.ProbeTraffic;
import io.github.yuvrajtiwary.earlybird.config.ConditionalOnRole;
import io.github.yuvrajtiwary.earlybird.config.EarlyBirdProperties;
import io.github.yuvrajtiwary.earlybird.config.Role;
import io.github.yuvrajtiwary.earlybird.persistence.EgressRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Keeps the month's outbound traffic inside Render's allowance (issue #243). Render's free plan includes 5 GB a month
 * and, with no payment method, stops the service until the next month once they're used: no alerts for days, which
 * is worse than any slower check.
 *
 * <p>At every planning round ({@link CheckPlanner}, every 9 minutes) it
 * <ol>
 *   <li>adds what the container sent since the last round to the month's total in Postgres, so restarts lose nothing
 *       but the last few minutes of a stopping instance. Issue #245: counted as Render bills it, the data and not the
 *       packets' headers ({@link NetworkTraffic#sent}, from the kernel's own count), less the answers to
 *       Render's own health checks ({@link ProbeTraffic}), which never reach the internet. The whole count was
 *       ~1.8 times Render's figure;</li>
 *   <li>works out the rate the rest of the month allows: {@link #TARGET_SHARE} of the allowance, less what's used,
 *       spread over the hours left (UTC months);</li>
 *   <li>moves the board checks' byte budget toward it, by the gap between that rate and the rate measured over the last
 *       hour, closing it over {@link #RESPONSE_TIME}, and never far above what the last plan spent. Everything else
 *       the app sends (Kafka, the database, the website) is in the measurement, so the checks get what's left.</li>
 * </ol>
 * The budget is in the planner's estimated kilobytes ({@link CheckPlanner#CHECK_COST_KB}); the loop corrects for how
 * far those estimates are from the real bytes. A new month starts from what the last one ended on, and the budget
 * grows back as the measured rate falls under the new month's allowance. Within {@link #RESERVE_SHARE} of the
 * allowance it drops to its minimum at once: every board about once a day, never a suspended service.
 *
 * <p>Off when {@code EGRESS_MONTHLY_MB} is 0: the planner then plans by check count alone. Where the container's
 * counter can't be read (not Linux), the month's bytes are estimated from the plan, so a host without one still
 * stays inside the allowance.
 */
@Service
@ConditionalOnRole(Role.POLLER)
public class EgressGovernor {

    private static final Logger log = LoggerFactory.getLogger(EgressGovernor.class);

    /**
     * The share of the allowance the month is planned to use. The rest (100 MB of 5 GB) covers the minutes a stopping
     * instance doesn't record and any gap between the count and Render's.
     */
    static final double TARGET_SHARE = 0.98;
    /** Past this share of the allowance, checks drop to the minimum at once. */
    static final double RESERVE_SHARE = 0.99;
    static final Duration RATE_WINDOW = Duration.ofHours(1);
    /** Too short a window after a restart measures startup, not the steady rate. */
    static final Duration MIN_RATE_WINDOW = Duration.ofMinutes(20);
    /**
     * How quickly the budget closes the gap between the measured and the allowed rate. Two hours rather than one: the
     * rate is an hour's average and longer intervals take effect a check later, and a faster loop overshot in a
     * simulation of the nightly catch-up and digest.
     */
    static final Duration RESPONSE_TIME = Duration.ofHours(2);
    /** Rounds further apart than this (ticks stopped) count as this long, so one round can't swing the budget. */
    static final Duration MAX_STEP = Duration.ofMinutes(30);
    /** Before any measurement: what everything but the checks was sending on 2026-12-22, about 1.5 MB an hour. */
    static final double OTHER_TRAFFIC_GUESS_KB = 1500;
    /**
     * About every board once a day ({@link CheckPlanner#EMERGENCY_INTERVAL_S}). Every six hours costs ~300; the budget
     * goes lower only when the rest of the month can't afford that.
     */
    static final double MIN_BUDGET_KB = 50;
    /** About what the board checks cost before issue #243 (estimated KB an hour): a budget this big is a full one. */
    static final double FULL_BUDGET_KB = 2600;
    static final double MAX_BUDGET_KB = 50_000;
    /**
     * The budget stays within this much of what the last plan spent, plus {@link #PLAN_HEADROOM_KB}. When the boards
     * need less than the month allows (January, with the allowance new), an unbounded budget would keep growing, and
     * take days to come back down when it mattered.
     */
    static final double PLAN_HEADROOM = 1.25;
    static final double PLAN_HEADROOM_KB = 100;
    /**
     * Real bytes sent per estimated kilobyte of checks, about 1.6 on 2026-12-22. Used only without a counter, to
     * estimate the month's bytes from the plan.
     */
    static final double REAL_BYTES_PER_ESTIMATED = 1.6;

    private final NetworkTraffic network;
    private final ProbeTraffic probes;
    private final EgressRepository months;
    private final long monthlyBytes;
    private final AtomicLong monthBytes = new AtomicLong(-1);
    private final AtomicLong allowance;
    private final AtomicLong allowedPerHour = new AtomicLong(-1);
    private final AtomicLong measuredPerHour = new AtomicLong(-1);
    private final AtomicLong budgetGauge = new AtomicLong(-1);
    private final AtomicLong estimatedGauge = new AtomicLong();
    /** No counter on this system: the month's bytes are estimated from the plan instead (see {@link #estimate}). */
    private final boolean estimating;

    private record Sample(Instant at, long total) {}

    private final Deque<Sample> samples = new ArrayDeque<>();
    /**
     * The kernel's byte count at the last round, or when this process started, so a restarted container counts
     * nothing twice (or the estimate's, without a counter).
     */
    private Long lastSent;
    /** The data in it ({@link NetworkTraffic.Sent#dataBytes}). */
    private long lastData;
    /** {@link ProbeTraffic#bytes} at the last round. */
    private long lastProbes;
    /** What this process has added to the month's total: the measured rate is taken from it. */
    private long counted;
    private double estimatedSent;
    private Instant lastStep;
    private Double budgetKb;
    private Double plannedKb;
    private boolean reserve;
    private boolean warnedOff;
    private boolean warnedUnread;

    @Autowired // the other constructor is for unit tests
    public EgressGovernor(NetworkTraffic network, ProbeTraffic probes, EgressRepository months,
            EarlyBirdProperties props, MeterRegistry meters) {
        this(network, probes, months, props.scheduler().egressMonthlyMb() * 1_000_000L, meters);
    }

    EgressGovernor(NetworkTraffic network, ProbeTraffic probes, EgressRepository months, long monthlyBytes,
            MeterRegistry meters) {
        this.network = network;
        this.probes = probes;
        this.months = months;
        this.monthlyBytes = monthlyBytes;
        this.allowance = new AtomicLong(monthlyBytes);
        // On Kubernetes a crashed container restarts in the same network namespace, so the counter goes on from
        // what the last process already recorded.
        Optional<NetworkTraffic.Sent> atStart = network.sent();
        this.lastSent = atStart.map(NetworkTraffic.Sent::bytes).orElse(null);
        this.lastData = atStart.map(NetworkTraffic.Sent::dataBytes).orElse(0L);
        this.lastProbes = probes.bytes();
        this.estimating = monthlyBytes > 0 && atStart.isEmpty();
        estimatedGauge.set(estimating ? 1 : 0);
        meters.gauge("earlybird.egress.estimated", estimatedGauge);
        meters.gauge("earlybird.egress.month.bytes", monthBytes);
        meters.gauge("earlybird.egress.allowance.bytes", allowance);
        meters.gauge("earlybird.egress.allowed.bytes.per.hour", allowedPerHour);
        meters.gauge("earlybird.egress.measured.bytes.per.hour", measuredPerHour);
        meters.gauge("earlybird.poller.check.budget.kb.per.hour", budgetGauge);
    }

    /**
     * Records what was sent since the last call and returns the board checks' byte budget for the next plan, in the
     * planner's estimated KB an hour; infinite when the governor is off.
     */
    public synchronized double checkBudgetKb(Instant now) {
        if (monthlyBytes <= 0) {
            if (!warnedOff) {
                log.info("Bandwidth governor off: EGRESS_MONTHLY_MB is 0");
                warnedOff = true;
            }
            return Double.POSITIVE_INFINITY;
        }
        long added;
        if (estimating) {
            if (!warnedUnread) {
                log.warn("Bandwidth governor estimating: this system has no /proc/self/net/dev, so the month's bytes "
                        + "are estimated from the check plan");
                warnedUnread = true;
            }
            long estimated = estimate(now);
            added = lastSent == null ? estimated : estimated - lastSent;
            lastSent = estimated;
        } else {
            Optional<NetworkTraffic.Sent> read = network.sent();
            if (read.isEmpty()) { // it was readable at the start: skip this round rather than guess
                return budgetKb == null ? MIN_BUDGET_KB : budgetKb;
            }
            NetworkTraffic.Sent sent = read.get();
            // A byte count lower than last time belongs to a new network namespace: count it from zero. The data can
            // dip a little on its own (see NetworkTraffic.Sent), which adds nothing rather than restarting the count.
            boolean restarted = lastSent == null || sent.bytes() < lastSent;
            added = restarted ? sent.dataBytes() : Math.max(0, sent.dataBytes() - lastData);
            lastSent = sent.bytes();
            lastData = sent.dataBytes();
            long probed = probes.bytes(); // the estimate never included the health checks
            added = Math.max(0, added - Math.max(0, probed - lastProbes));
            lastProbes = probed;
        }
        counted += added;
        LocalDate month = LocalDate.ofInstant(now, ZoneOffset.UTC).withDayOfMonth(1);
        if (budgetKb == null) {
            budgetKb = months.lastCheckBudgetKb().orElse(null);
        }
        EgressRepository.Month total = months.add(month, added, budgetKb, now);

        double hoursLeft = Math.max(1, Duration.between(now, month.plusMonths(1).atStartOfDay(ZoneOffset.UTC)
                .toInstant()).toSeconds() / 3600.0);
        double allowed = Math.max(0, monthlyBytes * TARGET_SHARE - total.sentBytes()) / hoursLeft;
        Double measured = measure(now, counted);
        if (budgetKb == null) {
            budgetKb = clamp(allowed / 1000 - OTHER_TRAFFIC_GUESS_KB);
        }
        reserve = total.sentBytes() >= monthlyBytes * RESERVE_SHARE;
        if (reserve) {
            budgetKb = MIN_BUDGET_KB;
        } else if (measured != null && lastStep != null) {
            double step = Math.min(Duration.between(lastStep, now).toSeconds(), MAX_STEP.toSeconds())
                    / (double) RESPONSE_TIME.toSeconds();
            budgetKb = clamp(budgetKb + step * (allowed - measured) / 1000);
        }
        if (plannedKb != null && !reserve) {
            budgetKb = Math.min(budgetKb, Math.max(MIN_BUDGET_KB, plannedKb * PLAN_HEADROOM + PLAN_HEADROOM_KB));
        }
        lastStep = now;

        monthBytes.set(total.sentBytes());
        allowedPerHour.set(Math.round(allowed));
        measuredPerHour.set(measured == null ? -1 : Math.round(measured));
        budgetGauge.set(Math.round(budgetKb));
        log.debug("Bandwidth: {} MB used this month, {} KB/h allowed, {} KB/h measured, checks get {} KB/h",
                total.sentBytes() / 1_000_000, Math.round(allowed / 1000),
                measured == null ? "?" : Math.round(measured / 1000), Math.round(budgetKb));
        return budgetKb;
    }

    /** What the plan made from the last budget spends, in the same estimated KB an hour. */
    public synchronized void planned(double costKb) {
        plannedKb = Double.isFinite(costKb) ? costKb : null;
    }

    /**
     * The check budget as a share of {@link #FULL_BUDGET_KB}, 0 to 1: 1 before the first round or with the governor
     * off, 0 within {@link #RESERVE_SHARE} of the allowance. Work that can wait, such as the nightly catch-up, scales
     * itself by it.
     */
    public synchronized double share() {
        if (reserve) {
            return 0;
        }
        return budgetKb == null ? 1 : Math.min(1, budgetKb / FULL_BUDGET_KB);
    }

    /**
     * Without a counter: the bytes the plan's checks and everything else were likely to send since the last round,
     * added up, at {@link #REAL_BYTES_PER_ESTIMATED} real bytes per estimated one and {@link #OTHER_TRAFFIC_GUESS_KB}
     * for the rest. Cautious rather than exact: the budget follows it as it would the real count.
     */
    private long estimate(Instant now) {
        if (lastStep != null) {
            double hours = Duration.between(lastStep, now).toSeconds() / 3600.0;
            double checksKb = plannedKb != null ? plannedKb : budgetKb != null ? budgetKb : 0;
            estimatedSent += hours * (OTHER_TRAFFIC_GUESS_KB + REAL_BYTES_PER_ESTIMATED * checksKb) * 1000;
        }
        return Math.round(estimatedSent);
    }

    /**
     * Bytes an hour over the last {@link #RATE_WINDOW}, or null until {@link #MIN_RATE_WINDOW} has passed, from
     * {@code total}, what this process has counted so far.
     */
    private Double measure(Instant now, long total) {
        samples.addLast(new Sample(now, total));
        // Drop the oldest sample while the next one still reaches back a whole window.
        while (samples.size() > 2) {
            Iterator<Sample> oldest = samples.iterator();
            oldest.next();
            if (oldest.next().at().isAfter(now.minus(RATE_WINDOW))) {
                break;
            }
            samples.removeFirst();
        }
        Sample first = samples.peekFirst();
        long seconds = Duration.between(first.at(), now).toSeconds();
        if (seconds < MIN_RATE_WINDOW.toSeconds()) {
            return null;
        }
        return (total - first.total()) * 3600.0 / seconds;
    }

    private static double clamp(double kb) {
        return Math.max(MIN_BUDGET_KB, Math.min(MAX_BUDGET_KB, kb));
    }
}
