package com.sujistudy.redis;

import com.sujistudy.cache.InMemoryExpiringCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
public class RedisLock {
    private static final Logger LOGGER = LoggerFactory.getLogger(RedisLock.class);
    private static final String PREFIX = "sujistudy:lock:paper:";
    private static final long TTL_MILLIS = 180_000L;
    private static final RedisScript<Long> RELEASE = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    @Nullable
    private final StringRedisTemplate redis;
    private final InMemoryExpiringCache memory = new InMemoryExpiringCache(1024);

    public RedisLock(@Nullable StringRedisTemplate redis) {
        this.redis = redis;
    }

    public Optional<Lease> tryAcquire(String runId) {
        String key = PREFIX + runId;
        String token = UUID.randomUUID().toString();
        if (redis == null) {
            if (!memory.setIfAbsent(key, token, Duration.ofMillis(TTL_MILLIS))) {
                return Optional.empty();
            }
            return Optional.of(() -> memory.release(key, token));
        }
        try {
            Boolean acquired = redis.opsForValue().setIfAbsent(key, token, TTL_MILLIS, TimeUnit.MILLISECONDS);
            if (Boolean.FALSE.equals(acquired)) {
                return Optional.empty();
            }
        } catch (DataAccessException exception) {
            LOGGER.debug("获取模拟卷生成锁失败，继续生成");
        }
        // Redis 响应可能丢失，结束时仍尝试按本次令牌释放。
        return Optional.of(() -> release(key, token));
    }

    private void release(String key, String token) {
        if (redis == null) {
            memory.release(key, token);
            return;
        }
        try {
            redis.execute(RELEASE, List.of(key), token);
        } catch (DataAccessException exception) {
            LOGGER.debug("释放模拟卷生成锁失败");
        }
    }

    public interface Lease extends AutoCloseable {
        @Override
        void close();
    }
}
