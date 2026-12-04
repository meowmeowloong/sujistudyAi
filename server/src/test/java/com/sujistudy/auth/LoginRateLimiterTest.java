package com.sujistudy.auth;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LoginRateLimiterTest {
    private static final String IP = "203.0.113.14";
    private static final String IP_KEY = "sujistudy:rate:login:ip:" + IP;

    @Mock private StringRedisTemplate redis;

    @Test
    void limitsEachAddressToTenAttemptsInAnAtomicFixedWindow() {
        String anotherIp = "2001:db8::1";
        String anotherKey = "sujistudy:rate:login:ip:" + anotherIp;
        when(redis.execute(any(), eq(List.of(IP_KEY)), eq("60"))).thenReturn(10L, 11L, 12L);
        when(redis.execute(any(), eq(List.of(anotherKey)), eq("60"))).thenReturn(1L);
        var limiter = new LoginRateLimiter(redis);

        assertThat(limiter.allow(IP)).isTrue();
        assertThat(limiter.allow(IP)).isFalse();
        assertThat(limiter.allow(IP)).isFalse();
        assertThat(limiter.allow(anotherIp)).isTrue();

        verify(redis).execute(argThat(script -> script.getScriptAsString().equals(
                        "local current = redis.call('incr', KEYS[1]); if current == 1 then redis.call('expire', KEYS[1], ARGV[1]) end; return current")),
                eq(List.of(anotherKey)), eq("60"));
    }

    @Test
    void limitsNormalizedAccountAcrossAddressesAndIsolatesOtherAccounts() {
        String accountKey = "sujistudy:rate:login:acct:alice@jlu.edu.cn";
        String otherAccountKey = "sujistudy:rate:login:acct:bob@jlu.edu.cn";
        when(redis.execute(any(), eq(List.of("sujistudy:rate:login:ip:198.51.100.1")), eq("60"))).thenReturn(1L);
        when(redis.execute(any(), eq(List.of("sujistudy:rate:login:ip:198.51.100.2")), eq("60"))).thenReturn(1L);
        when(redis.execute(any(), eq(List.of("sujistudy:rate:login:ip:198.51.100.3")), eq("60"))).thenReturn(1L);
        when(redis.execute(any(), eq(List.of(accountKey)), eq("60"))).thenReturn(10L, 11L);
        when(redis.execute(any(), eq(List.of(otherAccountKey)), eq("60"))).thenReturn(1L);
        var limiter = new LoginRateLimiter(redis);

        assertThat(limiter.allow("198.51.100.1", " Alice@JLU.EDU.CN ")).isTrue();
        assertThat(limiter.allow("198.51.100.2", "alice@jlu.edu.cn")).isFalse();
        assertThat(limiter.allow("198.51.100.3", "bob@jlu.edu.cn")).isTrue();
    }

    @Test
    void hashesLongAccountIdentifierToBoundRedisKeyLength() {
        String longAccount = "a".repeat(140) + "@jlu.edu.cn";
        String expectedDigestKey = "sujistudy:rate:login:acct:" + LoginRateLimiter.accountKeySegment(longAccount);
        assertThat(LoginRateLimiter.accountKeySegment(longAccount)).startsWith("sha256:");
        assertThat(expectedDigestKey.length()).isLessThan(128);

        when(redis.execute(any(), eq(List.of(IP_KEY)), eq("60"))).thenReturn(1L);
        when(redis.execute(any(), eq(List.of(expectedDigestKey)), eq("60"))).thenReturn(11L);
        var limiter = new LoginRateLimiter(redis);

        assertThat(limiter.allow(IP, longAccount)).isFalse();
        verify(redis).execute(any(), eq(List.of(expectedDigestKey)), eq("60"));
    }

    @Test
    void allowsLoginWhenRedisCannotProvideCount() {
        when(redis.execute(any(), eq(List.of(IP_KEY)), eq("60")))
                .thenThrow(new RedisConnectionFailureException("fixture connection error"))
                .thenReturn(null);
        var limiter = new LoginRateLimiter(redis);

        assertThat(limiter.allow(IP)).isTrue();
        assertThat(limiter.allow(IP)).isTrue();
    }
}
