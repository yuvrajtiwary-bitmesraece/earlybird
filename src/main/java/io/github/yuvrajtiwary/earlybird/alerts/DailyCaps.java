package io.github.yuvrajtiwary.earlybird.alerts;

import io.github.yuvrajtiwary.earlybird.common.redis.RedisGuard;
import io.github.yuvrajtiwary.earlybird.persistence.AlertRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Each user's instant alerts per day ({@code daily_cap}, default 10; the rest wait for the digest). The day is
 * the user's day in India. Redis {@code INCR cap:{userId}:{yyyymmdd}} + {@code EXPIRE} is the fast path (spec
 * 3.5); without Redis, today's sent instant alerts are counted in Postgres, which is exact because one user's
 * alerts are delivered one at a time.
 */
public class DailyCaps {

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private final StringRedisTemplate redis; // null without Redis
    private final RedisGuard guard;          // null without Redis
    private final AlertRepository alerts;
    private final Clock clock;

    public DailyCaps(StringRedisTemplate redis, RedisGuard guard, AlertRepository alerts, Clock clock) {
        this.redis = redis;
        this.guard = guard;
        this.alerts = alerts;
        this.clock = clock;
    }

    /** Counts one instant alert for today; false if that would go over {@code cap}. */
    public boolean tryReserve(long userId, int cap) {
        LocalDate today = LocalDate.now(clock.withZone(INDIA));
        if (redis != null) {
            String key = guard.key("cap:" + userId + ":" + DAY.format(today));
            Long count = guard.call(2, () -> {
                Long n = redis.opsForValue().increment(key);
                redis.expire(key, Duration.ofDays(2));
                return n;
            }).orElse(null);
            if (count != null) {
                return count <= cap;
            }
        }
        // The notifier claims an alert ("sending") before it asks, so the count already holds this one: at most cap
        // (issue #188; "< cap" let one fewer through whenever Redis was away).
        var startOfDay = today.atStartOfDay(INDIA).toInstant();
        return alerts.countInstantSentSince(userId, startOfDay) <= cap;
    }

    /**
     * Gives back a reservation for an alert that wasn't sent after all (issue #203), so it doesn't push the user's
     * later alerts into the digest. The Postgres count needs nothing: it only counts alerts sending or sent.
     */
    public void release(long userId) {
        if (redis == null) {
            return;
        }
        String key = guard.key("cap:" + userId + ":" + DAY.format(LocalDate.now(clock.withZone(INDIA))));
        guard.call(2, () -> redis.execute(RELEASE, List.of(key)));
    }

    /** Never below zero: after midnight the key is a new day's, and a negative count would let an extra alert through. */
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if tonumber(redis.call('get', KEYS[1]) or '0') > 0 then return redis.call('decr', KEYS[1]) else return 0 end
            """, Long.class);
}
