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
        when(guard.callEvenIfCoolingDown(anyInt(), any()))
                .thenAnswer(call -> Optional.ofNullable(call.<Supplier<Object>>getArgument(1).get()));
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

    /**
     * Issue #228: the release is sent even while the guard cools down after a blip, and a renewal resets the lease
     * through a script that checks the token, so only the owner can renew.
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void theOwnerRenewsThroughATokenCheckAndItsReleaseIgnoresTheCoolDown() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        RedisGuard guard = mock(RedisGuard.class);
        when(guard.key(anyString())).thenAnswer(call -> "prod:" + call.getArgument(0));
        when(guard.call(anyInt(), any()))
                .thenAnswer(call -> Optional.ofNullable(call.<Supplier<Object>>getArgument(1).get()));
        when(guard.callEvenIfCoolingDown(anyInt(), any()))
                .thenAnswer(call -> Optional.ofNullable(call.<Supplier<Object>>getArgument(1).get()));

        DistributedLock.Handle handle = new RedisLock(redis, guard, mock(DistributedLock.class))
                .tryAcquire("tick", Duration.ofMinutes(3)).orElseThrow();
        ArgumentCaptor<String> token = ArgumentCaptor.forClass(String.class);
        verify(values).setIfAbsent(eq("prod:lock:tick"), token.capture(), eq(Duration.ofMinutes(3)));

        handle.extend(Duration.ofMinutes(3));
        ArgumentCaptor<RedisScript> renew = ArgumentCaptor.forClass(RedisScript.class);
        verify(redis).execute(renew.capture(), eq(List.of("prod:lock:tick")), eq(token.getValue()), eq("180000"));
        assertThat(renew.getValue().getScriptAsString()).contains("get").contains("pexpire");

        handle.close();
        verify(guard).callEvenIfCoolingDown(eq(1), any());
        ArgumentCaptor<RedisScript> release = ArgumentCaptor.forClass(RedisScript.class);
        verify(redis).execute(release.capture(), eq(List.of("prod:lock:tick")), eq(token.getValue()));
        assertThat(release.getValue().getScriptAsString()).contains("get").contains("del");
    }
}
