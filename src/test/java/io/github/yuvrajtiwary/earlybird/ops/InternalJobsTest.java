package io.github.yuvrajtiwary.earlybird.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.alerts.DigestService;
import io.github.yuvrajtiwary.earlybird.poller.TickService;
import io.github.yuvrajtiwary.earlybird.support.LogCapture;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/**
 * Issues #137 and #228: a run cut short by a shutdown gives its lock back, so the next instance can tick at once, and
 * a run renews its short lease while it lasts.
 */
class InternalJobsTest {

    /** A lock without a lease: held until released, counting releases and renewals. */
    private static final class FakeLock implements DistributedLock {
        final Map<String, Integer> owners = new HashMap<>();
        final AtomicInteger releases = new AtomicInteger();
        final AtomicInteger renewals = new AtomicInteger();
        private int next;

        @Override
        public synchronized Optional<Handle> tryAcquire(String name, Duration ttl) {
            if (owners.containsKey(name)) {
                return Optional.empty();
            }
            int owner = ++next;
            owners.put(name, owner);
            FakeLock lock = this;
            return Optional.of(new Handle() {
                @Override
                public void close() {
                    synchronized (lock) {
                        releases.incrementAndGet();
                        owners.remove(name, owner); // only its owner can release it
                    }
                }

                @Override
                public void extend(Duration lease) {
                    renewals.incrementAndGet();
                }
            });
        }
    }

    /** A tick that runs until {@code finish} opens. */
    private static TickService tickUntil(CountDownLatch started, CountDownLatch finish) {
        TickService ticks = mock(TickService.class);
        doAnswer(call -> {
            started.countDown();
            finish.await(5, TimeUnit.SECONDS);
            return null;
        }).when(ticks).runTick();
        return ticks;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    void aShutdownGivesBackTheLockOfATickStillRunning() throws Exception {
        FakeLock lock = new FakeLock();
        TickService ticks = mock(TickService.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            finish.await(5, TimeUnit.SECONDS);
            finished.countDown();
            return null;
        }).when(ticks).runTick();
        InternalJobs jobs = new InternalJobs(lock, provider(ticks), provider((DigestService) null), provider(null));

        assertThat(jobs.start(InternalJobs.Job.TICK)).isEqualTo(InternalJobs.Start.STARTED);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(jobs.start(InternalJobs.Job.TICK)).as("while it runs").isEqualTo(InternalJobs.Start.SKIPPED);

        jobs.stop(); // the app shuts down mid-tick (issue #207: the lifecycle stop, while Redis is still up)

        assertThat(lock.owners).doesNotContainKey("tick");
        assertThat(lock.releases).hasValue(1);

        // The cut-short run, if it does end, doesn't release again: the lock may be someone else's by then.
        finish.countDown();
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(100);
        assertThat(lock.releases).hasValue(1);
    }

    /**
     * Issue #207: the locks are released after the web server stops taking requests and before Lettuce's connection
     * factory (phase 0) stops; released in destroy(), Redis was already gone and the lock stayed for its lease.
     */
    @Test
    void locksAreReleasedBetweenTheWebServerStoppingAndRedisStopping() {
        assertThat(InternalJobs.PHASE).isGreaterThan(0)
                .isLessThan(org.springframework.context.SmartLifecycle.DEFAULT_PHASE - 2048);
        InternalJobs jobs = new InternalJobs(new FakeLock(), provider(null), provider(null), provider(null));
        assertThat(jobs.getPhase()).isEqualTo(InternalJobs.PHASE);
        assertThat(jobs.isAutoStartup()).isTrue();
    }

    @Test
    void aRunThatEndsReleasesItsLockOnceAndShutdownHasNothingLeft() {
        FakeLock lock = new FakeLock();
        InternalJobs jobs = new InternalJobs(lock, provider(mock(TickService.class)), provider(null), provider(null));

        assertThat(jobs.runNow(InternalJobs.Job.TICK)).isEqualTo(InternalJobs.Start.STARTED);
        jobs.destroy();

        assertThat(lock.releases).hasValue(1);
        assertThat(jobs.runNow(InternalJobs.Job.TICK)).isEqualTo(InternalJobs.Start.STARTED);
    }

    /**
     * Issue #228: a deploy killed an instance 28 s into a tick before shutdown got past the Kafka consumers, so the
     * lifecycle stop never ran and the next instance skipped ticks for 10 minutes. The lock now comes back when the
     * context starts closing, before the first lifecycle bean (Kafka's consumers, here a stand-in) is stopped.
     */
    @Test
    void theLocksComeBackWhenTheContextStartsClosingBeforeAnythingIsStopped() throws Exception {
        FakeLock lock = new FakeLock();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        InternalJobs jobs = new InternalJobs(lock, provider(tickUntil(started, finish)), provider(null),
                provider(null));
        AtomicReference<Boolean> heldWhenTheFirstStopRan = new AtomicReference<>();
        SmartLifecycle stoppedFirst = new SmartLifecycle() { // the default phase, the highest: stopped first
            private volatile boolean running;

            @Override
            public void start() {
                running = true;
            }

            @Override
            public void stop() {
                synchronized (lock) {
                    heldWhenTheFirstStopRan.set(lock.owners.containsKey("tick"));
                }
                running = false;
            }

            @Override
            public boolean isRunning() {
                return running;
            }
        };
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(InternalJobs.class, () -> jobs);
        context.registerBean("consumers", SmartLifecycle.class, () -> stoppedFirst);
        context.refresh();
        try {
            assertThat(jobs.start(InternalJobs.Job.TICK)).isEqualTo(InternalJobs.Start.STARTED);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            context.close();
            finish.countDown();
        }

        assertThat(heldWhenTheFirstStopRan).as("the tick lock when the first lifecycle bean stopped").hasValue(false);
        assertThat(lock.releases).as("the later backstops find nothing left").hasValue(1);
    }

    /**
     * Issue #228: the web server takes requests for a while after shutdown begins. A tick started then would hold the
     * lock the next instance needs, so none starts.
     */
    @Test
    void onceShutdownBeginsNoNewRunStartsOrTakesTheLock() {
        FakeLock lock = new FakeLock();
        TickService ticks = mock(TickService.class);
        InternalJobs jobs = new InternalJobs(lock, provider(ticks), provider(null), provider(null));

        jobs.onClose();

        assertThat(jobs.start(InternalJobs.Job.TICK)).isEqualTo(InternalJobs.Start.SKIPPED);
        assertThat(jobs.runNow(InternalJobs.Job.TICK)).isEqualTo(InternalJobs.Start.SKIPPED);
        assertThat(lock.owners).isEmpty();
        verify(ticks, never()).runTick();
    }

    /** Issue #228: a run renews its lock while it lasts, and stops once it ends or its lock is given back. */
    @Test
    void aRunRenewsItsLockWhileItLastsAndNeverAfterItsLockIsGivenBack() throws Exception {
        FakeLock lock = new FakeLock();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        InternalJobs jobs = new InternalJobs(lock, provider(tickUntil(started, finish)), provider(null),
                provider(null), Duration.ofMillis(10));

        assertThat(jobs.start(InternalJobs.Job.TICK)).isEqualTo(InternalJobs.Start.STARTED);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (lock.renewals.get() < 2 && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        assertThat(lock.renewals.get()).as("renewed while it runs").isGreaterThanOrEqualTo(2);

        jobs.onClose(); // shutdown gives the lock back while the tick still runs
        Thread.sleep(30); // a renewal already past its check may still land
        int renewed = lock.renewals.get();
        Thread.sleep(100);
        assertThat(lock.renewals).as("never renewed after it's given back: it may be someone else's").hasValue(renewed);
        finish.countDown();
    }

    @Test
    void renewingStopsWhenTheRunEnds() throws Exception {
        FakeLock lock = new FakeLock();
        TickService ticks = mock(TickService.class);
        doAnswer(call -> {
            Thread.sleep(60);
            return null;
        }).when(ticks).runTick();
        InternalJobs jobs = new InternalJobs(lock, provider(ticks), provider(null), provider(null),
                Duration.ofMillis(10));

        assertThat(jobs.runNow(InternalJobs.Job.TICK)).isEqualTo(InternalJobs.Start.STARTED);
        int renewed = lock.renewals.get();
        Thread.sleep(100);

        assertThat(renewed).isPositive();
        assertThat(lock.renewals).hasValue(renewed);
        assertThat(lock.releases).hasValue(1);
    }

    /** /admin_tick's claim follows the same rule as QStash's ticks: none on an instance that's shutting down. */
    @Test
    void noClaimIsGivenOnceShutdownBegins() {
        FakeLock lock = new FakeLock();
        InternalJobs jobs = new InternalJobs(lock, provider(null), provider(null), provider(null));

        jobs.onClose();

        assertThat(jobs.claim(InternalJobs.Job.TICK)).isEmpty();
        assertThat(lock.owners).isEmpty();
    }

    /**
     * A manual tick still running when shutdown begins gives its lock back, so the next instance needn't wait out the
     * lease; the tick ending later doesn't release again, as the lock may be someone else's by then.
     */
    @Test
    void aClaimHeldWhenShutdownBeginsIsGivenBackOnce() {
        FakeLock lock = new FakeLock();
        InternalJobs jobs = new InternalJobs(lock, provider(null), provider(null), provider(null));
        InternalJobs.Claim claim = jobs.claim(InternalJobs.Job.TICK).orElseThrow();
        assertThat(jobs.claim(InternalJobs.Job.TICK)).as("while it's held").isEmpty();

        jobs.onClose();

        assertThat(lock.owners).doesNotContainKey("tick");
        assertThat(lock.releases).hasValue(1);
        claim.close();
        assertThat(lock.releases).hasValue(1);
    }

    @Test
    void aClaimRenewsItsLeaseUntilClosedThenGivesTheLockBack() throws Exception {
        FakeLock lock = new FakeLock();
        InternalJobs jobs = new InternalJobs(lock, provider(null), provider(null), provider(null),
                Duration.ofMillis(10));

        InternalJobs.Claim claim = jobs.claim(InternalJobs.Job.TICK).orElseThrow();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (lock.renewals.get() < 2 && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        assertThat(lock.renewals.get()).as("renewed while held").isGreaterThanOrEqualTo(2);

        claim.close();
        int renewed = lock.renewals.get();
        Thread.sleep(100);
        assertThat(lock.renewals).as("not renewed once closed").hasValue(renewed);
        assertThat(lock.owners).doesNotContainKey("tick");
        assertThat(lock.releases).hasValue(1);

        try (LogCapture logs = LogCapture.of(InternalJobs.class)) {
            jobs.onClose();
            assertThat(logs.lines()).as("shutdown finds nothing left to release").isEmpty();
        }
        assertThat(lock.releases).hasValue(1);
    }

    /**
     * Issue #228: a holder that dies without releasing blocks ticks for one lease. Renewed every minute, the lease
     * can be 3 minutes, and a tick still lasts as long as it needs.
     */
    @Test
    void theTickLeaseIsThreeMinutesRenewedEveryMinute() {
        assertThat(InternalJobs.Job.TICK.lease()).isEqualTo(Duration.ofMinutes(3));
        assertThat(LeaseKeeper.renewalOf(InternalJobs.Job.TICK.lease())).isEqualTo(Duration.ofMinutes(1));
        assertThat(InternalJobs.Job.DIGEST.lease()).isEqualTo(Duration.ofMinutes(30));
        assertThat(InternalJobs.Job.MAINTENANCE.lease()).isEqualTo(Duration.ofMinutes(30));
    }
}
