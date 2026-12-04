package com.sujistudy.redis;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisLockTest {
    private static final String KEY = "sujistudy:lock:paper:run-1";

    @Mock private StringRedisTemplate redis;
    @Mock private ValueOperations<String, String> values;
    private RedisLock locks;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
        locks = new RedisLock(redis);
    }

    @Test
    void usesDistinctTokensAndReleasesOnlyItsOwnLease() {
        when(values.setIfAbsent(eq(KEY), anyString(), eq(180_000L), eq(MILLISECONDS)))
                .thenReturn(true, false, true);

        var first = locks.tryAcquire("run-1").orElseThrow();
        assertThat(locks.tryAcquire("run-1")).isEmpty();
        first.close();
        locks.tryAcquire("run-1").orElseThrow().close();

        var tokens = ArgumentCaptor.forClass(String.class);
        verify(values, times(3)).setIfAbsent(eq(KEY), tokens.capture(), eq(180_000L), eq(MILLISECONDS));
        assertThat(tokens.getAllValues()).doesNotHaveDuplicates();
        var released = ArgumentCaptor.forClass(String.class);
        verify(redis, times(2)).execute(argThat(script -> script.getScriptAsString().equals(
                        "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end")),
                eq(List.of(KEY)), released.capture());
        assertThat(released.getAllValues()).containsExactly(tokens.getAllValues().get(0), tokens.getAllValues().get(2));
    }

    @Test
    void failuresDuringAcquireAndReleaseDoNotBlockGeneration() {
        var failure = new RedisConnectionFailureException("fixture connection error");
        when(values.setIfAbsent(eq(KEY), anyString(), eq(180_000L), eq(MILLISECONDS))).thenThrow(failure);
        when(redis.execute(any(), eq(List.of(KEY)), anyString())).thenThrow(failure);

        locks.tryAcquire("run-1").orElseThrow().close();

        var token = ArgumentCaptor.forClass(String.class);
        verify(values).setIfAbsent(eq(KEY), token.capture(), eq(180_000L), eq(MILLISECONDS));
        verify(redis).execute(any(), eq(List.of(KEY)), eq(token.getValue()));
    }
}
