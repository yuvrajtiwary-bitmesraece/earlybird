package io.github.yuvrajtiwary.earlybird.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.common.redis.RedisGuard;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

/** The lock's Postgres fallback when Redis doesn't answer (issue #207). */
class RedisLockTest {

    /**
     * A SET whose reply timed out may still have landed in Redis. Releasing the fallback lock also deletes our token
     * there, so later ticks aren't skipped until the key's lease runs out.
     */
    @Test
    @SuppressWarnings("unchecked")
    void releasingTheFallbackLockAlsoClearsASetThatMayHaveLanded() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        RedisGuard guard = mock(RedisGuard.class);
        when(guard.key(anyString())).thenAnswer(call -> "prod:" + call.getArgument(0));
        AtomicInteger calls = new AtomicInteger();
        when(guard.call(anyInt(), any())).thenAnswer(call -> {
            if (calls.getAndIncrement() == 0) {
                call.<Supplier<Object>>getArgument(1).get(); // the SET reaches Redis...
                return Optional.empty(); // ...but its reply times out
            }
            return Optional.ofNullable(call.<Supplier<Object>>getArgument(1).get());
        });
        DistributedLock fallback = mock(DistributedLock.class);
        DistributedLock.Handle postgres = mock(DistributedLock.Handle.class);
        when(fallback.tryAcquire("tick", Duration.ofMinutes(10))).thenReturn(Optional.of(postgres));

        Optional<DistributedLock.Handle> handle = new RedisLock(redis, guard, fallback)
                .tryAcquire("tick", Duration.ofMinutes(10));
        assertThat(handle).isPresent();
        handle.get().close();

        verify(postgres).close();
        ArgumentCaptor<String> token = ArgumentCaptor.forClass(String.class);
        verify(values).setIfAbsent(eq("prod:lock:tick"), token.capture(), eq(Duration.ofMinutes(10)));
        verify(redis).execute(any(RedisScript.class), eq(List.of("prod:lock:tick")), eq(token.getValue()));
    }
}
