package io.github.yuvrajtiwary.earlybird.telegram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.common.RateLimiter;
import io.github.yuvrajtiwary.earlybird.common.RateLimiter.Bandwidth;
import io.github.yuvrajtiwary.earlybird.common.redis.RedisGuard;
import io.github.yuvrajtiwary.earlybird.enrich.GeminiBudget;
import io.github.yuvrajtiwary.earlybird.events.KafkaMonitor;
import io.github.yuvrajtiwary.earlybird.ops.DistributedLock;
import io.github.yuvrajtiwary.earlybird.ops.InternalJobs;
import io.github.yuvrajtiwary.earlybird.persistence.OpsStatsRepository;
import io.github.yuvrajtiwary.earlybird.persistence.TickRepository;
import io.github.yuvrajtiwary.earlybird.poller.TickService;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramApi;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** Coverage for /admin and /admin_tick (issue #71) plus process metrics lines (issue #74). */
class AdminCommandsTest {

    private static final Instant NOW = Instant.parse("2026-11-24T08:30:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private final TelegramApi api = mock(TelegramApi.class);
    private final OpsStatsRepository stats = mock(OpsStatsRepository.class);
    private final InternalJobs jobs = mock(InternalJobs.class);
    private final RateLimiter rateLimiter = mock(RateLimiter.class);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private double uptimeMinutes;

    @BeforeEach
    void commonStats() {
        when(stats.boardHealth()).thenReturn(new OpsStatsRepository.BoardHealth(10, 1));
        when(stats.newPostingsSince(any())).thenReturn(5);
        when(stats.alertsSince(any())).thenReturn(2);
        when(stats.activeUsers()).thenReturn(3);
    }

    @Test
    void statusSaysNoneYetWhenThereIsNoTick() {
        when(stats.latestTick()).thenReturn(Optional.empty());
        AdminCommands commands = commands(null, null, null, null);

        commands.status(42);

        assertThat(textSent()).contains("<b>Last tick:</b> none yet")
                .contains("<b>Kafka:</b> not used (in-process event bus)")
                .contains("<b>Redis:</b> not configured (in-memory fallbacks)")
                .doesNotContain("Gemini calls left today");
    }

    @Test
    void statusShowsAFinishedTickInIst() {
        Instant started = Instant.parse("2026-11-24T08:00:00Z");
        Instant finished = Instant.parse("2026-11-24T08:00:45Z");
        when(stats.latestTick()).thenReturn(Optional.of(new TickRepository.Tick(
                17, started, finished, 40, 2, 9, 1, TickRepository.Status.OK)));
        AdminCommands commands = commands(null, null, null, null);

        commands.status(42);

        assertThat(textSent())
                .contains("<b>Last tick:</b> #17 at ")
                .contains("13:30 IST · ok · 40 boards, 2 failed, 9 new · 45 s");
    }

    @Test
    void statusFormatsKafkaDeadLetters() {
        when(stats.latestTick()).thenReturn(Optional.empty());
        KafkaMonitor kafka = mock(KafkaMonitor.class);
        when(kafka.summary()).thenReturn("connected");
        when(kafka.deadLetters()).thenReturn(OptionalLong.of(1));
        assertThat(textForKafka(kafka)).contains("<b>Kafka:</b> connected · 1 dead letter\n");

        when(kafka.deadLetters()).thenReturn(OptionalLong.of(2));
        assertThat(textForKafka(kafka)).contains("<b>Kafka:</b> connected · 2 dead letters\n");
    }

    @Test
    void statusShowsRedisAndGeminiWhenPresent() {
        when(stats.latestTick()).thenReturn(Optional.empty());
        RedisGuard redis = mock(RedisGuard.class);
        when(redis.coolingDown()).thenReturn(true);
        GeminiBudget gemini = mock(GeminiBudget.class);
        when(gemini.remainingToday()).thenReturn(12);
        when(gemini.maxPerDay()).thenReturn(100);

        AdminCommands cooling = commands(gemini, null, null, redis);
        cooling.status(42);
        assertThat(textSent()).contains("<b>Gemini calls left today:</b> 12 of 100")
                .contains("<b>Redis:</b> unreachable, using fallbacks");

        clearInvocations(api);
        when(redis.coolingDown()).thenReturn(false);
        AdminCommands ok = commands(gemini, null, null, redis);
        ok.status(7);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(api).sendMessage(eq(7L), text.capture(), isNull());
        assertThat(text.getValue()).contains("<b>Redis:</b> OK");
    }

    @Test
    void tickRefusesWhenThisProcessIsNotThePoller() {
        AdminCommands commands = commands(null, null, null, null);

        commands.tick(42);

        assertThat(textSent()).isEqualTo("This process doesn't run the poller role.");
    }

    @Test
    void tickRefusesWhenRateLimited() {
        TickService ticks = mock(TickService.class);
        when(rateLimiter.tryAcquire(eq("admin:tick"), any(Bandwidth.class))).thenReturn(Duration.ofSeconds(30));
        AdminCommands commands = commands(null, ticks, null, null);

        commands.tick(42);

        assertThat(textSent()).isEqualTo("At most one manual tick a minute.");
    }

    @Test
    void tickRefusesWhenATickIsAlreadyRunning() {
        TickService ticks = mock(TickService.class);
        when(rateLimiter.tryAcquire(eq("admin:tick"), any(Bandwidth.class))).thenReturn(Duration.ZERO);
        when(jobs.claim(InternalJobs.Job.TICK)).thenReturn(Optional.empty());
        AdminCommands commands = commands(null, ticks, null, null);

        commands.tick(42);

        assertThat(textSent()).isEqualTo("A tick is already running, or the app is shutting down.");
        verify(ticks, never()).runTick();
    }

    /** Issue #207: if the "started" message fails, the tick never runs, so its lock is released at once. */
    @Test
    void aTickThatCannotSayItStartedGivesBackTheLock() {
        TickService ticks = mock(TickService.class);
        when(rateLimiter.tryAcquire(eq("admin:tick"), any(Bandwidth.class))).thenReturn(Duration.ZERO);
        InternalJobs.Claim claim = mock(InternalJobs.Claim.class);
        when(jobs.claim(InternalJobs.Job.TICK)).thenReturn(Optional.of(claim));
        when(api.sendMessage(eq(42L), anyString(), isNull())).thenThrow(new TelegramException(502, "Bad Gateway", null));
        AdminCommands commands = commands(null, ticks, null, null);

        assertThatThrownBy(() -> commands.tick(42)).isInstanceOf(TelegramException.class);
        verify(claim).close();
        verify(ticks, never()).runTick();
    }

    @Test
    void aTickReportsItsSummaryThenGivesBackItsClaim() {
        TickService ticks = mock(TickService.class);
        when(ticks.runTick()).thenReturn(new TickService.TickSummary(17, 40, 2, 30, 9, 1, Duration.ofSeconds(45),
                TickRepository.Status.OK));
        when(rateLimiter.tryAcquire(eq("admin:tick"), any(Bandwidth.class))).thenReturn(Duration.ZERO);
        InternalJobs.Claim claim = mock(InternalJobs.Claim.class);
        when(jobs.claim(InternalJobs.Job.TICK)).thenReturn(Optional.of(claim));

        commands(null, ticks, null, null).tick(42);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(claim).close());
        verify(api).sendMessage(42L, "⏱ Tick started…", null);
        verify(api).sendMessage(42L, "✅ Tick #17: 40 boards (30 unchanged, 2 failed), 9 new, 1 closed, 45 s", null);
    }

    /**
     * The manual tick takes its lock through {@link InternalJobs}, so it follows the shutdown rules of QStash's ticks
     * (issue #228): none starts on an instance that's shutting down, where it would hold the lock the next one needs.
     */
    @Test
    void noManualTickStartsOnceShutdownBegins() {
        TickService ticks = mock(TickService.class);
        when(rateLimiter.tryAcquire(eq("admin:tick"), any(Bandwidth.class))).thenReturn(Duration.ZERO);
        DistributedLock lock = mock(DistributedLock.class);
        InternalJobs realJobs = new InternalJobs(lock, provider(ticks), provider(null), provider(null));
        realJobs.onClose();

        commands(null, ticks, null, null, realJobs).tick(42);

        assertThat(textSent()).isEqualTo("A tick is already running, or the app is shutting down.");
        verify(lock, never()).tryAcquire(anyString(), any());
        verify(ticks, never()).runTick();
    }

    /**
     * A manual tick still running when shutdown begins gives its lock back then, as QStash's ticks do, so the next
     * instance needn't wait out the lease (issue #228). The tick ending later doesn't release it again.
     */
    @Test
    void aManualTickStillRunningGivesBackItsLockWhenShutdownBegins() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        TickService ticks = mock(TickService.class);
        doAnswer(call -> {
            started.countDown();
            finish.await(5, TimeUnit.SECONDS);
            return new TickService.TickSummary(1, 0, 0, 0, 0, 0, Duration.ZERO, TickRepository.Status.OK);
        }).when(ticks).runTick();
        when(rateLimiter.tryAcquire(eq("admin:tick"), any(Bandwidth.class))).thenReturn(Duration.ZERO);
        DistributedLock lock = mock(DistributedLock.class);
        DistributedLock.Handle handle = mock(DistributedLock.Handle.class);
        when(lock.tryAcquire(eq("tick"), any())).thenReturn(Optional.of(handle));
        InternalJobs realJobs = new InternalJobs(lock, provider(ticks), provider(null), provider(null));

        commands(null, ticks, null, null, realJobs).tick(42);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            realJobs.onClose();
            verify(handle).close();
        } finally {
            finish.countDown();
        }

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                verify(api).sendMessage(eq(42L), org.mockito.ArgumentMatchers.startsWith("✅ Tick #1"), isNull()));
        verify(handle).close(); // once only
    }

    @Test
    void showsResidentMegabytesAndHoursAfterRedis() {
        Gauge.builder("process.memory.rss", () -> 242.0 * 1024 * 1024).register(registry);
        uptime(192);
        assertThat(statusWithMetrics()).endsWith("<b>Redis:</b> not configured (in-memory fallbacks)\n"
                + "<b>Memory:</b> 242 MB resident · up 3 h 12 min\n");
    }

    @Test
    void showsOnlyUptimeWhenResidentMemoryIsUnknown() {
        Gauge.builder("process.memory.rss", () -> Double.NaN).register(registry);
        uptime(26 * 60);
        assertThat(statusWithMetrics()).endsWith("<b>Uptime:</b> 1 d 2 h\n").doesNotContain("Memory:");
    }

    @Test
    void showsMinutesForAShortUptime() {
        uptime(7);
        assertThat(statusWithMetrics()).endsWith("<b>Uptime:</b> 7 min\n");
    }

    @Test
    void showsOnlyMemoryWhenUptimeIsUnknown() {
        Gauge.builder("process.memory.rss", () -> 1024 * 1024).register(registry);
        uptime(Double.NaN);
        assertThat(statusWithMetrics()).endsWith("<b>Memory:</b> 1 MB resident\n");
    }

    @Test
    void omitsProcessLineWhenBothGaugesAreMissing() {
        assertThat(statusWithMetrics()).endsWith("<b>Redis:</b> not configured (in-memory fallbacks)\n");
    }

    private String textForKafka(KafkaMonitor kafka) {
        clearInvocations(api);
        commands(null, null, kafka, null).status(42);
        return textSent();
    }

    private String textSent() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(api).sendMessage(anyLong(), text.capture(), isNull());
        return text.getValue();
    }

    private AdminCommands commands(GeminiBudget gemini, TickService ticks, KafkaMonitor kafka, RedisGuard redis) {
        return commands(gemini, ticks, kafka, redis, jobs);
    }

    private AdminCommands commands(GeminiBudget gemini, TickService ticks, KafkaMonitor kafka, RedisGuard redis,
            InternalJobs internalJobs) {
        return new AdminCommands(api, stats, provider(gemini), provider(ticks), provider(kafka), provider(redis),
                provider(null), internalJobs, rateLimiter, CLOCK);
    }

    private void uptime(double minutes) {
        uptimeMinutes = minutes;
        TimeGauge.builder("process.uptime", this, TimeUnit.MINUTES, test -> test.uptimeMinutes)
                .register(registry);
    }

    private String statusWithMetrics() {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("metrics", registry);
        TelegramApi metricsApi = mock();
        OpsStatsRepository metricsStats = mock();
        when(metricsStats.boardHealth()).thenReturn(new OpsStatsRepository.BoardHealth(1, 0));
        var commands = new AdminCommands(metricsApi, metricsStats, mock(), mock(), mock(), mock(),
                beans.getBeanProvider(MeterRegistry.class), mock(), mock(), Clock.systemUTC());
        commands.status(42L);
        var message = ArgumentCaptor.forClass(String.class);
        verify(metricsApi).sendMessage(eq(42L), message.capture(), isNull());
        return message.getValue();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    /** Issue #243: /status shows the month's bandwidth against Render's allowance, and what it does to the wait. */
    @Test
    void statusShowsTheMonthsBandwidth() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StringBuilder none = new StringBuilder();
        AdminCommands.appendBandwidth(none, registry);
        assertThat(none).as("no governor, no line").isEmpty();

        Gauge.builder("earlybird.egress.month.bytes", () -> 4_612_000_000L).register(registry);
        Gauge.builder("earlybird.egress.allowance.bytes", () -> 5_000_000_000L).register(registry);
        Gauge.builder("earlybird.egress.measured.bytes.per.hour", () -> 1_640_000).register(registry);
        Gauge.builder("earlybird.egress.allowed.bytes.per.hour", () -> 1_580_000).register(registry);
        Gauge.builder("earlybird.poller.expected.delay.seconds", () -> 5_400).register(registry);
        StringBuilder text = new StringBuilder();
        AdminCommands.appendBandwidth(text, registry);

        assertThat(text).hasToString("<b>Bandwidth:</b> 4.61 of 5.00 GB this month · 1.6 MB/h now, 1.6 MB/h allowed"
                + " · a wanted job waits ~90 min\n");
    }
}
