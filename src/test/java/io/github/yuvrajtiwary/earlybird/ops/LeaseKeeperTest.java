package io.github.yuvrajtiwary.earlybird.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Issue #228: a run's lease is renewed until the run ends, and a failed renewal is tried again. */
class LeaseKeeperTest {

    @Test
    void aRenewalThatFailsIsTriedAgainAtTheNextOne() throws Exception {
        AtomicInteger tries = new AtomicInteger();
        DistributedLock.Handle handle = new DistributedLock.Handle() {
            @Override
            public void close() {
            }

            @Override
            public void extend(Duration lease) {
                assertThat(lease).isEqualTo(Duration.ofMinutes(3));
                if (tries.incrementAndGet() == 1) {
                    throw new IllegalStateException("Redis blip");
                }
            }
        };

        try (var lease = LeaseKeeper.keep("tick", handle, Duration.ofMinutes(3), Duration.ofMillis(10))) {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (tries.get() < 3 && System.nanoTime() < until) {
                Thread.sleep(5);
            }
        }
        assertThat(tries.get()).isGreaterThanOrEqualTo(3);

        Thread.sleep(30); // a renewal already under way may still land
        int tried = tries.get();
        Thread.sleep(100);
        assertThat(tries).as("closed: no more renewals").hasValue(tried);
    }
}
