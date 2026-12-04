package io.github.yuvrajtiwary.earlybird.common;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory token buckets. Each bucket is updated inside {@link ConcurrentHashMap#compute}, which runs
 * atomically per key, so concurrent callers can never take more tokens than the bucket holds.
 *
 * <p>Buckets are refilled lazily: nothing runs in the background; the refill since the last call is
 * computed from the elapsed time. Safe as the only limiter while there is one process; with several
 * processes the global Telegram limit needs the shared Redis version.
 *
 * <p>Issue #141: a bucket is dropped once it would be full again, which is exactly what a missing bucket means, so no
 * limit changes. Without that, every Telegram account that ever messaged the bot kept a bucket forever, and a flood of
 * throwaway accounts grew memory without bound. The sweep runs at most every {@link #SWEEP_EVERY}.
 */
public final class TokenBucketRateLimiter implements RateLimiter {

    /** {@code fullAtMillis}: when it will have refilled to capacity, after which it can be dropped. */
    private record Bucket(double tokens, long updatedAtMillis, long fullAtMillis) {}

    static final Duration SWEEP_EVERY = Duration.ofMinutes(10);

    private final Clock clock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private volatile long nextSweepMillis = Long.MIN_VALUE;

    public TokenBucketRateLimiter(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Duration tryAcquire(String key, Bandwidth bandwidth) {
        long now = clock.millis();
        Duration[] wait = new Duration[1];
        buckets.compute(key, (k, bucket) -> {
            double tokens = bucket == null ? bandwidth.capacity() : refilled(bucket, now, bandwidth);
            if (tokens >= 1.0) {
                wait[0] = Duration.ZERO;
                return bucket(tokens - 1.0, now, bandwidth);
            }
            double exactMillis = (1.0 - tokens) * 1000.0 / bandwidth.refillPerSecond();
            // Subtract a nanosecond before rounding up: floating-point noise (1 - 0.999 = 0.0010000000000000009)
            // would otherwise turn an exact 1 ms into 2 ms.
            long millis = (long) Math.ceil(exactMillis - 1e-6);
            wait[0] = Duration.ofMillis(Math.max(1, millis));
            return bucket(tokens, now, bandwidth);
        });
        if (now >= nextSweepMillis) {
            sweep(now);
        }
        return wait[0];
    }

    @Override
    public void giveBack(String key, Bandwidth bandwidth) {
        long now = clock.millis();
        // A missing bucket is a full one (it was swept), so there is nothing to put back.
        buckets.computeIfPresent(key, (k, bucket) ->
                bucket(Math.min(bandwidth.capacity(), refilled(bucket, now, bandwidth) + 1.0), now, bandwidth));
    }

    private static double refilled(Bucket bucket, long now, Bandwidth bandwidth) {
        long elapsed = Math.max(0, now - bucket.updatedAtMillis()); // ignore clock steps backwards
        return Math.min(bandwidth.capacity(), bucket.tokens() + elapsed * bandwidth.refillPerSecond() / 1000.0);
    }

    private static Bucket bucket(double tokens, long now, Bandwidth bandwidth) {
        long untilFull = (long) Math.ceil((bandwidth.capacity() - tokens) * 1000.0 / bandwidth.refillPerSecond());
        return new Bucket(tokens, now, now + Math.max(0, untilFull));
    }

    /**
     * Drops the buckets that are full again. {@code removeIf} removes an entry only if it is still the one it saw, so a
     * bucket that was just used survives.
     */
    private void sweep(long now) {
        nextSweepMillis = now + SWEEP_EVERY.toMillis();
        buckets.entrySet().removeIf(e -> e.getValue().fullAtMillis() <= now);
    }

    /** Buckets held: for tests. */
    int size() {
        return buckets.size();
    }
}
