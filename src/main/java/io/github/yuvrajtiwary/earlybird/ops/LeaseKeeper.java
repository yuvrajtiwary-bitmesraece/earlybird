package io.github.yuvrajtiwary.earlybird.ops;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Issue #228: renews a run's lock every third of its lease until closed. A live run keeps its lock however long it
 * takes; a holder that dies without releasing (killed mid-deploy, crashed, out of memory) loses it within one lease,
 * so the next run waits minutes at most. A renewal that fails (Redis blip) is retried at the next one.
 */
public final class LeaseKeeper implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LeaseKeeper.class);

    private final Thread thread;

    private LeaseKeeper(Thread thread) {
        this.thread = thread;
    }

    /** Starts renewing {@code handle}'s lease to {@code lease} every {@code lease / 3}, on a virtual thread. */
    public static LeaseKeeper keep(String name, DistributedLock.Handle handle, Duration lease) {
        return keep(name, handle, lease, renewalOf(lease));
    }

    /** How often a lease is renewed: every third of it, so two renewals in a row can fail before it lapses. */
    static Duration renewalOf(Duration lease) {
        return lease.dividedBy(3);
    }

    static LeaseKeeper keep(String name, DistributedLock.Handle handle, Duration lease, Duration every) {
        Thread thread = Thread.ofVirtual().name("lease-" + name).start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(every);
                } catch (InterruptedException e) {
                    return; // the run ended
                }
                try {
                    handle.extend(lease);
                } catch (RuntimeException e) {
                    if (Thread.currentThread().isInterrupted()) {
                        return; // closed mid-renewal: the run ended, nothing to report
                    }
                    log.warn("Could not renew the {} lock: {}", name, e.toString());
                }
            }
        });
        return new LeaseKeeper(thread);
    }

    /** Stops renewing. The lock itself is released by its handle. */
    @Override
    public void close() {
        thread.interrupt();
    }
}
