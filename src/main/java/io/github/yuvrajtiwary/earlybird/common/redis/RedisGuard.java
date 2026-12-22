package io.github.yuvrajtiwary.earlybird.common.redis;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wraps every Redis command (spec 3.5: Redis is optional, with fallbacks):
 * <ul>
 *   <li>prefixes keys with {@code EARLYBIRD_ENV}, so dev and prod can share one Upstash database;
 *   <li>counts commands ({@code earlybird_redis_commands_total}) against Upstash's 500K/month;
 *   <li>after a failure, skips Redis for {@value #COOL_DOWN_SECONDS} s (a tiny circuit breaker), so an
 *       outage costs one timeout, not one per message, and callers use their fallback meanwhile;
 *   <li>stops at {@value #DAILY_BUDGET} commands a UTC day (issue #141), about 500K a month over 31 days, and skips
 *       Redis until the next day. Every caller has a fallback (the in-memory limiter, the Postgres lock and Gemini
 *       counter), so a flood of sends can't use up Upstash's month and nothing stops working.
 * </ul>
 */
public class RedisGuard {

    private static final Logger log = LoggerFactory.getLogger(RedisGuard.class);
    static final long COOL_DOWN_SECONDS = 30;
    static final long DAILY_BUDGET = 15_000;

    private final String prefix;
    private final Clock clock;
    private final Counter commands;
    private final long dailyBudget;
    private volatile Instant skipUntil = Instant.EPOCH;
    /** Commands counted on {@link #day}, a UTC date. */
    private LocalDate day = LocalDate.MIN;
    private long usedToday;
    private boolean warnedToday;

    public RedisGuard(String env, Clock clock, MeterRegistry meters) {
        this(env, clock, meters, DAILY_BUDGET);
    }

    RedisGuard(String env, Clock clock, MeterRegistry meters, long dailyBudget) {
        this.prefix = env + ":";
        this.clock = clock;
        this.commands = meters.counter("earlybird.redis.commands");
        this.dailyBudget = dailyBudget;
    }

    public String key(String name) {
        return prefix + name;
    }

    /** Runs a command; empty if Redis is cooling down or the command failed (the caller falls back). */
    public <T> Optional<T> call(int commandCount, Supplier<T> command) {
        if (clock.instant().isBefore(skipUntil)) {
            return Optional.empty();
        }
        return callEvenIfCoolingDown(commandCount, command);
    }

    /**
     * Like {@link #call}, but tries even during the cool-down after a failure. For a command whose loss costs more
     * than a timeout: giving back a lock (issue #228). A skipped release kept the tick lock for its whole lease, so
     * the next instance skipped every tick until then. Still counted against the day's budget.
     */
    public <T> Optional<T> callEvenIfCoolingDown(int commandCount, Supplier<T> command) {
        if (!withinBudget(commandCount)) {
            return Optional.empty();
        }
        try {
            commands.increment(commandCount);
            return Optional.ofNullable(command.get());
        } catch (RuntimeException e) {
            skipUntil = clock.instant().plus(Duration.ofSeconds(COOL_DOWN_SECONDS));
            log.warn("Redis unavailable, using fallbacks for {} s: {}", COOL_DOWN_SECONDS, e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** Takes {@code count} commands from today's budget; false, and logged once a day, when it's spent. */
    private synchronized boolean withinBudget(int count) {
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (!today.equals(day)) {
            day = today;
            usedToday = 0;
            warnedToday = false;
        }
        if (usedToday + count > dailyBudget) {
            if (!warnedToday) {
                log.warn("Redis used its {} commands for today; using the fallbacks until 00:00 UTC", dailyBudget);
                warnedToday = true;
            }
            return false;
        }
        usedToday += count;
        return true;
    }

    public boolean coolingDown() {
        return clock.instant().isBefore(skipUntil);
    }
}
