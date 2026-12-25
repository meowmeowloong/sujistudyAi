package com.sujistudy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sujistudy.auth.LoginRateLimiter;
import com.sujistudy.cache.InMemoryExpiringCache;
import com.sujistudy.entity.Pack;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.PackService.PackView;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class PackCacheInMemoryTest {

    @Test
    void packCacheRoundTripsAndInvalidatesWithoutRedis() {
        ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
        PackCache cache = new PackCache(null, json);
        Pack pack = new Pack();
        pack.setRunId("run-1");
        pack.setTitle("复习笔记");
        pack.setCreatedAt(LocalDateTime.of(2026, 12, 2, 10, 15, 0));
        PackView view = new PackView(pack, List.of(), List.of(), List.of(), List.of());

        cache.put(view);
        assertThat(cache.get("run-1")).isNotNull();
        assertThat(cache.get("run-1").pack().getCreatedAt()).isEqualTo(LocalDateTime.of(2026, 12, 2, 10, 15, 0));

        cache.invalidateAfterCommit("run-1");
        assertThat(cache.get("run-1")).isNull();
    }

    @Test
    void inMemoryCacheExpiresEntriesAndEvictsOldestBeyondCapacity() throws Exception {
        InMemoryExpiringCache cache = new InMemoryExpiringCache(2);
        cache.set("a", "1", Duration.ofMinutes(1));
        cache.set("b", "2", Duration.ofMinutes(1));
        cache.set("c", "3", Duration.ofMinutes(1));

        assertThat(cache.get("a")).isNull();
        assertThat(cache.get("b")).isEqualTo("2");
        assertThat(cache.get("c")).isEqualTo("3");
        assertThat(cache.size()).isEqualTo(2);

        cache.set("short", "value", Duration.ofMillis(30));
        assertThat(cache.get("short")).isEqualTo("value");
        Thread.sleep(80);
        assertThat(cache.get("short")).isNull();

        assertThat(cache.setIfAbsent("lock", "token-1", Duration.ofMinutes(1))).isTrue();
        assertThat(cache.setIfAbsent("lock", "token-2", Duration.ofMinutes(1))).isFalse();
        assertThat(cache.release("lock", "wrong-token")).isFalse();
        assertThat(cache.release("lock", "token-1")).isTrue();
        assertThat(cache.setIfAbsent("lock", "token-3", Duration.ofMinutes(1))).isTrue();
    }

    @Test
    void redisLockFallsBackToProcessLocalExclusiveLease() throws Exception {
        RedisLock locks = new RedisLock(null);
        Optional<RedisLock.Lease> first = locks.tryAcquire("run-1");
        assertThat(first).isPresent();
        assertThat(locks.tryAcquire("run-1")).isEmpty();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch attempt = new CountDownLatch(1);
            Future<Boolean> concurrent = pool.submit(() -> {
                attempt.countDown();
                return locks.tryAcquire("run-1").isEmpty();
            });
            assertThat(attempt.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(concurrent.get(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        first.orElseThrow().close();
        try (RedisLock.Lease next = locks.tryAcquire("run-1").orElseThrow()) {
            assertThat(next).isNotNull();
            assertThat(locks.tryAcquire("run-1")).isEmpty();
        }
        assertThat(locks.tryAcquire("run-1")).isPresent();
    }

    @Test
    void loginRateLimiterFallsBackToProcessLocalFixedWindow() {
        LoginRateLimiter limiter = new LoginRateLimiter(null);

        for (int attempt = 1; attempt <= 10; attempt++) {
            assertThat(limiter.allow("203.0.113.14")).isTrue();
        }
        assertThat(limiter.allow("203.0.113.14")).isFalse();
        assertThat(limiter.allow("203.0.113.15")).isTrue();
    }
}
