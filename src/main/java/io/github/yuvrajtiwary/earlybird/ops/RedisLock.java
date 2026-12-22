package io.github.yuvrajtiwary.earlybird.ops;

import io.github.yuvrajtiwary.earlybird.common.redis.RedisGuard;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * The spec's lock (3.3): Redis {@code SET key token NX PX ttl}, released only by its owner (a script compares the
 * token before deleting, so a holder whose lease expired can't release someone else's lock). When Redis is
 * unreachable, the Postgres advisory lock takes over, so jobs never stop because of Redis.
 *
 * <p>Trade-off: if Redis fails <em>while</em> one instance holds the Redis lock, a second instance could take the
 * Postgres one. Production runs one instance, and a doubled tick only re-checks boards (inserts are idempotent).
 */
public final class RedisLock implements DistributedLock {

    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end
            """, Long.class);
    /** Issue #228: a new lease, also only for the owner, so a holder whose lease ran out can't take the lock back. */
    private static final RedisScript<Long> EXTEND = RedisScript.of("""
            if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('pexpire', KEYS[1], ARGV[2]) else return 0 end
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RedisGuard guard;
    private final DistributedLock fallback;

    public RedisLock(StringRedisTemplate redis, RedisGuard guard, DistributedLock fallback) {
        this.redis = redis;
        this.guard = guard;
        this.fallback = fallback;
    }

    @Override
    public Optional<Handle> tryAcquire(String name, Duration ttl) {
        String key = guard.key("lock:" + name);
        String token = UUID.randomUUID().toString();
        Optional<Boolean> taken = guard.call(1, () -> redis.opsForValue().setIfAbsent(key, token, ttl));
        if (taken.isEmpty()) {
            // Redis is down: the database decides. The SET may still have landed (a reply that timed out, issue
            // #207), so releasing also deletes our token from Redis; that does nothing if it never got there.
            return fallback.tryAcquire(name, ttl).map(held -> () -> {
                try {
                    held.close();
                } finally {
                    release(key, token);
                }
            });
        }
        if (!taken.get()) {
            return Optional.empty();
        }
        // If Redis is down at release time, the lease simply expires.
        return Optional.of(new Handle() {
            @Override
            public void close() {
                release(key, token);
            }

            @Override
            public void extend(Duration lease) {
                guard.call(1, () -> redis.execute(EXTEND, List.of(key), token, String.valueOf(lease.toMillis())));
            }
        });
    }

    /** Tried even while the guard cools down after a blip (issue #228): a lost release blocks every run for a lease. */
    private void release(String key, String token) {
        guard.callEvenIfCoolingDown(1, () -> redis.execute(RELEASE, List.of(key), token));
    }
}
