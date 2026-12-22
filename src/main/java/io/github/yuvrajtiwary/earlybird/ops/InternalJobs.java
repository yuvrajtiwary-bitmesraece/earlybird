package io.github.yuvrajtiwary.earlybird.ops;

import io.github.yuvrajtiwary.earlybird.alerts.DigestService;
import io.github.yuvrajtiwary.earlybird.poller.TickService;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/**
 * The three timed jobs (spec 3.3), each behind its own lock so a run that's still going makes the next one skip
 * rather than overlap. Started either by QStash through {@code /internal/*} (production) or by the internal
 * scheduler (local development), through the same code. The bot's {@code /admin_tick} runs the tick itself, under a
 * {@link #claim} that follows the same lock rules.
 *
 * <p>Issue #137: when the app shuts down, it releases the locks its runs hold. A run cut short by a deploy or a
 * restart used to keep its lock for the whole lease, 10 minutes for a tick, so the next instance skipped every tick
 * until then. A partial run is harmless: each board check is its own transaction, and the interrupted tick's row is
 * marked failed by the next tick.
 *
 * <p>Issue #207: the release happens in {@link #stop()}, a lifecycle phase that comes after the web server stops
 * and before Redis's connection factory does. Releasing in {@code destroy()} came too late: Lettuce is a lifecycle
 * bean, already stopped by then, so the Redis release failed quietly and the lock stayed for its lease.
 *
 * <p>Issue #228: even {@link #stop()} came too late once. A deploy stopped an instance 28 s into a tick, and the
 * process was killed before shutdown got past the Kafka consumers, so the next instance skipped ticks for 10 minutes.
 * The locks are now given back when the context starts closing ({@link #onClose()}), first of all listeners, while
 * everything is still connected; {@link #stop()} and {@link #destroy()} stay as backstops. And each run renews its
 * lease while it lasts ({@link LeaseKeeper}), so the tick's lease is 3 minutes, and a holder that dies without
 * releasing blocks ticks for at most that long.
 */
public class InternalJobs implements SmartLifecycle, DisposableBean {

    /** Below the web server's graceful shutdown (stopped first), above Lettuce's phase 0 (stopped after us). */
    static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 4096;

    private static final Logger log = LoggerFactory.getLogger(InternalJobs.class);

    public enum Job {
        /**
         * Renewed every minute while a tick runs (issue #228), so a holder that dies without releasing blocks ticks
         * for 3 minutes at most: the next QStash call after that runs. Was 10, which cost 3 ticks after such a death.
         */
        TICK(Duration.ofMinutes(3)),
        DIGEST(Duration.ofMinutes(30)),
        MAINTENANCE(Duration.ofMinutes(30));

        private final Duration lease;

        Job(Duration lease) {
            this.lease = lease;
        }

        public String lockName() {
            return name().toLowerCase(Locale.ROOT);
        }

        public Duration lease() {
            return lease;
        }

        public static Optional<Job> fromPath(String path) {
            for (Job job : values()) {
                if (job.lockName().equals(path)) {
                    return Optional.of(job);
                }
            }
            return Optional.empty();
        }
    }

    public enum Start {
        /** Lock taken; running in the background. */
        STARTED,
        /** The previous run still holds the lock. */
        SKIPPED,
        /** This process doesn't run the module the job needs (roles). */
        NOT_HERE
    }

    private final DistributedLock lock;
    private final ObjectProvider<TickService> ticks;
    private final ObjectProvider<DigestService> digests;
    private final ObjectProvider<MaintenanceService> maintenance;
    /** The locks held by runs still going, released at shutdown. */
    private final Set<DistributedLock.Handle> held = ConcurrentHashMap.newKeySet();
    /** How often a run renews its lease: a third of it, or sooner in tests. */
    private final Duration renewEvery;
    private volatile boolean running;
    /** Set when shutdown begins: no new runs from then on. */
    private volatile boolean closing;

    public InternalJobs(DistributedLock lock, ObjectProvider<TickService> ticks, ObjectProvider<DigestService> digests,
            ObjectProvider<MaintenanceService> maintenance) {
        this(lock, ticks, digests, maintenance, null);
    }

    InternalJobs(DistributedLock lock, ObjectProvider<TickService> ticks, ObjectProvider<DigestService> digests,
            ObjectProvider<MaintenanceService> maintenance, Duration renewEvery) {
        this.lock = lock;
        this.ticks = ticks;
        this.digests = digests;
        this.maintenance = maintenance;
        this.renewEvery = renewEvery;
    }

    /** Takes the lock and runs the job on a background thread, so the HTTP caller gets its 202 at once. */
    public Start start(Job job) {
        Runnable work = work(job);
        if (work == null) {
            return Start.NOT_HERE;
        }
        Optional<DistributedLock.Handle> handle = take(job);
        if (handle.isEmpty()) {
            return Start.SKIPPED;
        }
        Thread.ofVirtual().name("job-" + job.lockName()).start(() -> run(job, work, handle.get()));
        return Start.STARTED;
    }

    /** Takes the lock and runs the job on this thread (the internal scheduler's own thread). */
    public Start runNow(Job job) {
        Runnable work = work(job);
        if (work == null) {
            return Start.NOT_HERE;
        }
        Optional<DistributedLock.Handle> handle = take(job);
        if (handle.isEmpty()) {
            return Start.SKIPPED;
        }
        run(job, work, handle.get());
        return Start.STARTED;
    }

    /**
     * A job's lock, held by a caller that runs the job itself: the bot's {@code /admin_tick}, which reports the tick's
     * summary. Released at most once, by {@link #close()} or by shutdown, whichever comes first.
     */
    public interface Claim extends AutoCloseable {
        /** Stops renewing the lease and gives the lock back. */
        @Override
        void close();
    }

    /**
     * Takes the job's lock for a caller that runs the job itself, under the same rules as {@link #start}: none once
     * shutdown has begun, the lock given back at shutdown, and its lease renewed until the claim is closed. Empty if
     * another run holds the lock, or the app is shutting down.
     */
    public Optional<Claim> claim(Job job) {
        Optional<DistributedLock.Handle> taken = take(job);
        if (taken.isEmpty()) {
            return Optional.empty();
        }
        DistributedLock.Handle handle = taken.get();
        LeaseKeeper lease = LeaseKeeper.keep(job.lockName(), handle, job.lease(), renewalFor(job));
        return Optional.of(() -> {
            // Renewing stops before the lock is given back, as in run().
            try {
                lease.close();
            } finally {
                try {
                    handle.close();
                } finally {
                    held.remove(handle);
                }
            }
        });
    }

    /**
     * Takes the job's lock and registers it for release at shutdown before any run starts, so a shutdown can't miss
     * it. Empty if another run holds it, or once shutdown has begun (issue #228): a run started on a closing instance
     * would hold the lock the next instance needs.
     */
    private Optional<DistributedLock.Handle> take(Job job) {
        if (closing) {
            log.info("{} skipped: shutting down", job.lockName());
            return Optional.empty();
        }
        Optional<DistributedLock.Handle> taken = lock.tryAcquire(job.lockName(), job.lease());
        if (taken.isEmpty()) {
            log.info("{} skipped: the previous run is still going", job.lockName());
            return Optional.empty();
        }
        DistributedLock.Handle handle = onceOnly(taken.get());
        held.add(handle);
        if (closing) { // shutdown began meanwhile; its release may have missed this one
            held.remove(handle);
            handle.close();
            log.info("{} skipped: shutting down", job.lockName());
            return Optional.empty();
        }
        return Optional.of(handle);
    }

    private void run(Job job, Runnable work, DistributedLock.Handle handle) {
        // Closed in reverse order: renewing stops before the lock is given back.
        try (handle; var lease = LeaseKeeper.keep(job.lockName(), handle, job.lease(), renewalFor(job))) {
            work.run();
        } catch (RuntimeException e) {
            log.error("{} failed", job.lockName(), e);
        } finally {
            held.remove(handle);
        }
    }

    private Duration renewalFor(Job job) {
        return renewEvery != null ? renewEvery : LeaseKeeper.renewalOf(job.lease());
    }

    /**
     * A handle released at most once, whether the run ends first or the app shuts down first, and never renewed after
     * that: the lock may be someone else's by then.
     */
    private static DistributedLock.Handle onceOnly(DistributedLock.Handle handle) {
        AtomicBoolean released = new AtomicBoolean();
        return new DistributedLock.Handle() {
            @Override
            public void close() {
                if (released.compareAndSet(false, true)) {
                    handle.close();
                }
            }

            @Override
            public void extend(Duration ttl) {
                if (!released.get()) {
                    handle.extend(ttl);
                }
            }
        };
    }

    @Override
    public void start() {
        running = true;
    }

    /**
     * Issue #228: the first thing shutdown does, before any lifecycle stops: starts no new runs (the web server still
     * takes requests for a while) and gives back the locks of runs still going. A run cut short this way may go on for
     * the seconds the process has left; the next instance's run overlapping it only re-checks boards. Later backstops
     * find nothing left to release.
     */
    @EventListener(ContextClosedEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void onClose() {
        closing = true;
        releaseHeld();
    }

    /**
     * A backstop for {@link #onClose()}: releases the locks of runs still going, so the next instance doesn't wait out
     * their lease. Runs while Redis and the database are still connected (see {@link #PHASE}).
     */
    @Override
    public void stop() {
        releaseHeld();
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    /** A backstop for contexts closed without the lifecycle stop; normally nothing is left by now. */
    @Override
    public void destroy() {
        releaseHeld();
    }

    private void releaseHeld() {
        int released = 0;
        for (DistributedLock.Handle handle : held) {
            held.remove(handle);
            try {
                handle.close();
                released++;
            } catch (RuntimeException e) {
                log.warn("Could not release a job lock at shutdown: {}", e.toString());
            }
        }
        if (released > 0) {
            log.info("Released {} job lock(s) at shutdown, so the next instance needn't wait out the lease", released);
        }
    }

    private Runnable work(Job job) {
        return switch (job) {
            case TICK -> {
                TickService t = ticks.getIfAvailable();
                yield t == null ? null : t::runTick;
            }
            case DIGEST -> {
                DigestService d = digests.getIfAvailable();
                yield d == null ? null : d::sendAll;
            }
            case MAINTENANCE -> {
                MaintenanceService m = maintenance.getIfAvailable();
                yield m == null ? null : m::run;
            }
        };
    }
}
