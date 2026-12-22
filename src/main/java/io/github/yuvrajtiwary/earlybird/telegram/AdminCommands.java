package io.github.yuvrajtiwary.earlybird.telegram;

import io.github.yuvrajtiwary.earlybird.common.RateLimiter;
import io.github.yuvrajtiwary.earlybird.common.RateLimiter.Bandwidth;
import io.github.yuvrajtiwary.earlybird.common.redis.RedisGuard;
import io.github.yuvrajtiwary.earlybird.enrich.GeminiBudget;
import io.github.yuvrajtiwary.earlybird.events.KafkaMonitor;
import io.github.yuvrajtiwary.earlybird.ops.InternalJobs;
import io.github.yuvrajtiwary.earlybird.persistence.OpsStatsRepository;
import io.github.yuvrajtiwary.earlybird.persistence.TickRepository;
import io.github.yuvrajtiwary.earlybird.poller.TickService;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramApi;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

/** Commands only {@code ADMIN_TELEGRAM_CHAT_ID} can use (spec 3.11). */
class AdminCommands {

    private static final Logger log = LoggerFactory.getLogger(AdminCommands.class);
    private static final DateTimeFormatter IST = DateTimeFormatter.ofPattern("dd MMM HH:mm").withZone(ZoneId.of("Asia/Kolkata"));

    private final TelegramApi api;
    private final OpsStatsRepository stats;
    private final ObjectProvider<GeminiBudget> budget;
    private final ObjectProvider<TickService> ticks;
    private final ObjectProvider<KafkaMonitor> kafka;
    private final ObjectProvider<RedisGuard> redis;
    private final ObjectProvider<MeterRegistry> metrics;
    private final InternalJobs jobs;
    private final RateLimiter rateLimiter;
    private final Clock clock;

    AdminCommands(TelegramApi api, OpsStatsRepository stats, ObjectProvider<GeminiBudget> budget,
            ObjectProvider<TickService> ticks, ObjectProvider<KafkaMonitor> kafka, ObjectProvider<RedisGuard> redis,
            ObjectProvider<MeterRegistry> metrics, InternalJobs jobs, RateLimiter rateLimiter, Clock clock) {
        this.api = api;
        this.stats = stats;
        this.budget = budget;
        this.ticks = ticks;
        this.kafka = kafka;
        this.redis = redis;
        this.metrics = metrics;
        this.jobs = jobs;
        this.rateLimiter = rateLimiter;
        this.clock = clock;
    }

    /** /admin */
    void status(long chatId) {
        Instant dayAgo = clock.instant().minus(Duration.ofHours(24));
        StringBuilder text = new StringBuilder("🛠 <b>EarlyBird status</b>\n");
        stats.latestTick().ifPresentOrElse(t -> text.append("<b>Last tick:</b> #").append(t.id()).append(" at ")
                .append(IST.format(t.startedAt())).append(" IST · ").append(t.status().name().toLowerCase())
                .append(" · ").append(t.boardsChecked()).append(" boards, ").append(t.boardsFailed())
                .append(" failed, ").append(t.newPostings()).append(" new").append(took(t)).append("\n"),
                () -> text.append("<b>Last tick:</b> none yet\n"));
        var boards = stats.boardHealth();
        text.append("<b>Boards:</b> ").append(boards.enabled() - boards.failing()).append(" OK, ")
                .append(boards.failing()).append(" failing\n")
                .append("<b>Last 24 h:</b> ").append(stats.newPostingsSince(dayAgo)).append(" new postings, ")
                .append(stats.alertsSince(dayAgo)).append(" alerts\n")
                .append("<b>Active users:</b> ").append(stats.activeUsers()).append("\n");
        GeminiBudget gemini = budget.getIfAvailable();
        if (gemini != null) {
            text.append("<b>Gemini calls left today:</b> ").append(gemini.remainingToday()).append(" of ")
                    .append(gemini.maxPerDay()).append("\n");
        }
        KafkaMonitor monitor = kafka.getIfAvailable();
        if (monitor == null) {
            text.append("<b>Kafka:</b> not used (in-process event bus)\n");
        } else {
            text.append("<b>Kafka:</b> ").append(monitor.summary());
            monitor.deadLetters().ifPresent(n -> text.append(" · ").append(n).append(n == 1 ? " dead letter" : " dead letters"));
            text.append("\n");
        }
        RedisGuard guard = redis.getIfAvailable();
        text.append("<b>Redis:</b> ").append(guard == null ? "not configured (in-memory fallbacks)"
                : guard.coolingDown() ? "unreachable, using fallbacks" : "OK").append("\n");
        metrics.ifAvailable(registry -> {
            appendProcessHealth(text, registry);
            appendBandwidth(text, registry);
        });
        api.sendMessage(chatId, text.toString(), null);
    }

    /**
     * Issue #243: the month's outbound traffic against Render's allowance, the rate the governor measures, and how long
     * a wanted job waits under the current check plan. Nothing until the governor has run once.
     */
    static void appendBandwidth(StringBuilder text, MeterRegistry registry) {
        double used = gauge(registry, "earlybird.egress.month.bytes");
        double allowance = gauge(registry, "earlybird.egress.allowance.bytes");
        if (!(used >= 0) || !(allowance > 0)) {
            return;
        }
        text.append("<b>Bandwidth:</b> ")
                .append(String.format(Locale.ROOT, "%.2f of %.2f GB this month", used / 1e9, allowance / 1e9));
        if (gauge(registry, "earlybird.egress.estimated") == 1) {
            text.append(" (estimated: no network counter)");
        }
        double measured = gauge(registry, "earlybird.egress.measured.bytes.per.hour");
        double allowed = gauge(registry, "earlybird.egress.allowed.bytes.per.hour");
        if (measured >= 0 && allowed >= 0) {
            text.append(String.format(Locale.ROOT, " · %.1f MB/h now, %.1f MB/h allowed", measured / 1e6,
                    allowed / 1e6));
        }
        double delay = gauge(registry, "earlybird.poller.expected.delay.seconds");
        if (delay > 0) {
            text.append(" · a wanted job waits ~").append(Math.round(delay / 60)).append(" min");
        }
        text.append("\n");
    }

    private static double gauge(MeterRegistry registry, String name) {
        var gauge = registry.find(name).gauge();
        return gauge == null ? Double.NaN : gauge.value();
    }

    private static void appendProcessHealth(StringBuilder text, MeterRegistry registry) {
        var rss = registry.find("process.memory.rss").gauge();
        var uptime = registry.find("process.uptime").timeGauge();
        double bytes = rss == null ? Double.NaN : rss.value();
        double minutes = uptime == null ? Double.NaN : uptime.value(TimeUnit.MINUTES);
        if (Double.isFinite(bytes)) {
            text.append("<b>Memory:</b> ").append((long) (bytes / (1024 * 1024))).append(" MB resident");
            if (Double.isFinite(minutes)) {
                text.append(" · up ").append(formatUptime((long) minutes));
            }
            text.append("\n");
        } else if (Double.isFinite(minutes)) {
            text.append("<b>Uptime:</b> ").append(formatUptime((long) minutes)).append("\n");
        }
    }

    private static String formatUptime(long minutes) {
        Duration uptime = Duration.ofMinutes(minutes);
        if (uptime.toDays() > 0) {
            return uptime.toDays() + " d " + uptime.toHoursPart() + " h";
        }
        if (uptime.toHours() > 0) {
            return uptime.toHours() + " h " + uptime.toMinutesPart() + " min";
        }
        return minutes + " min";
    }

    /**
     * /admin_tick: run a tick now (handy in demos). At most once a minute, and never alongside another tick. The lock
     * comes from {@link InternalJobs#claim}, as for QStash's ticks: none once shutdown begins, given back at shutdown,
     * and its short lease renewed while the tick runs (issue #228).
     */
    void tick(long chatId) {
        TickService tickService = ticks.getIfAvailable();
        if (tickService == null) {
            api.sendMessage(chatId, "This process doesn't run the poller role.", null);
            return;
        }
        if (!rateLimiter.tryAcquire("admin:tick", new Bandwidth(1, 1.0 / 60)).isZero()) {
            api.sendMessage(chatId, "At most one manual tick a minute.", null);
            return;
        }
        var claim = jobs.claim(InternalJobs.Job.TICK);
        if (claim.isEmpty()) {
            api.sendMessage(chatId, "A tick is already running, or the app is shutting down.", null);
            return;
        }
        try {
            api.sendMessage(chatId, "⏱ Tick started…", null);
        } catch (RuntimeException e) {
            claim.get().close(); // issue #207: the tick won't run, so it mustn't keep the lock for its lease
            throw e;
        }
        Thread.ofVirtual().name("admin-tick").start(() -> {
            try (var held = claim.get()) {
                TickService.TickSummary s = tickService.runTick();
                api.sendMessage(chatId, "✅ Tick #" + s.tickId() + ": " + s.boardsChecked() + " boards ("
                        + s.boardsUnchanged() + " unchanged, " + s.boardsFailed() + " failed), " + s.newPostings()
                        + " new, " + s.closedPostings() + " closed, " + s.took().toMillis() / 1000 + " s", null);
            } catch (RuntimeException e) {
                log.error("Manual tick failed", e);
                api.sendMessage(chatId, "❌ Tick failed: " + e.getClass().getSimpleName(), null);
            }
        });
    }

    private static String took(TickRepository.Tick t) {
        return t.finishedAt() == null ? ""
                : " · " + Duration.between(t.startedAt(), t.finishedAt()).toSeconds() + " s";
    }
}
