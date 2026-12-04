package com.sujistudy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class OperationGuardService {
    public static final Duration ASSISTANT_STREAM_TIMEOUT = Duration.ofMinutes(10);

    private static final Logger LOGGER = LoggerFactory.getLogger(OperationGuardService.class);
    private static final String PREFIX = "sujistudy:guard:";
    private static final String WINDOW_SECONDS = "60";
    private static final Duration MIN_STREAM_TTL = ASSISTANT_STREAM_TIMEOUT.plusMinutes(1);
    private static final int DEFAULT_STREAM_TTL_SECONDS = 720;
    private static final OperationGuardService WITHOUT_REDIS =
            new OperationGuardService(Optional.empty(), 20, 2, DEFAULT_STREAM_TTL_SECONDS, 15, 12, 15);
    private static final RedisScript<Long> COUNT_REQUEST = RedisScript.of("""
            local count = redis.call('incr', KEYS[1])
            if count == 1 then redis.call('expire', KEYS[1], ARGV[1]) end
            return count
            """, Long.class);

    private static final RedisScript<Long> CHECK_MATERIAL = RedisScript.of("""
            if redis.call('exists', KEYS[2]) == 1 then return 1 end
            local count = tonumber(redis.call('get', KEYS[1]) or '0')
            if count >= tonumber(ARGV[3]) then return 2 end
            count = redis.call('incr', KEYS[1])
            if count == 1 then redis.call('expire', KEYS[1], ARGV[1]) end
            redis.call('set', KEYS[2], '1', 'EX', ARGV[2])
            return 0
            """, Long.class);

    private static final RedisScript<Long> ACQUIRE_STREAM = RedisScript.of("""
            local now = redis.call('time')
            local millis = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            local ttl = tonumber(ARGV[3])
            redis.call('zremrangebyscore', KEYS[1], '-inf', millis)
            if redis.call('zcard', KEYS[1]) >= tonumber(ARGV[2]) then return 0 end
            redis.call('zadd', KEYS[1], millis + ttl, ARGV[1])
            if redis.call('pttl', KEYS[1]) < ttl then redis.call('pexpire', KEYS[1], ttl) end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final int assistantRate;
    private final String maxStreams;
    private final String streamTtlMillis;
    private final String materialCooldown;
    private final String materialRate;
    private final int mockAttemptRate;

    public OperationGuardService(Optional<StringRedisTemplate> redis,
                                 @Value("${SUJISTUDY_ASSISTANT_RATE_PER_MINUTE:20}") int assistantRate,
                                 @Value("${SUJISTUDY_ASSISTANT_MAX_CONCURRENT_STREAMS:2}") int maxStreams,
                                 @Value("${SUJISTUDY_ASSISTANT_STREAM_TTL_SECONDS:" + DEFAULT_STREAM_TTL_SECONDS + "}")
                                 int streamTtlSeconds,
                                 @Value("${SUJISTUDY_MATERIAL_ACTION_COOLDOWN_SECONDS:15}") int materialCooldown,
                                 @Value("${SUJISTUDY_MATERIAL_ACTION_RATE_PER_MINUTE:12}") int materialRate,
                                 @Value("${SUJISTUDY_MOCK_ATTEMPT_RATE_PER_MINUTE:15}") int mockAttemptRate) {
        this.redis = redis.orElse(null);
        this.assistantRate = Math.max(1, assistantRate);
        this.maxStreams = String.valueOf(Math.max(1, maxStreams));
        this.streamTtlMillis = Long.toString(Math.max(MIN_STREAM_TTL.toMillis(),
                Duration.ofSeconds(streamTtlSeconds).toMillis()));
        this.materialCooldown = String.valueOf(Math.max(1, materialCooldown));
        this.materialRate = String.valueOf(Math.max(1, materialRate));
        this.mockAttemptRate = Math.max(1, mockAttemptRate);
    }

    public static OperationGuardService withoutRedis() {
        return WITHOUT_REDIS;
    }

    public void requireAssistantRequest(Long userId) {
        requireRate(PREFIX + "assistant:" + userId + ":rate", assistantRate,
                "问答请求过于频繁，请稍后再试。");
    }

    public StreamLease acquireAssistantStream(Long userId) {
        if (redis == null) {
            return () -> {};
        }
        String key = PREFIX + "assistant:" + userId + ":streams";
        String leaseId = UUID.randomUUID().toString();
        Long acquired = execute(ACQUIRE_STREAM, List.of(key), leaseId, maxStreams, streamTtlMillis);
        if (Long.valueOf(0).equals(acquired)) {
            throw new LimitExceededException("同时进行的问答过多，请结束一条对话后再试。");
        }
        // Redis 响应可能丢失，结束时仍按本次名额标识尝试释放。
        return () -> releaseStream(key, leaseId);
    }

    public void requireMaterialAction(Long userId, Long materialId, String action) {
        String key = PREFIX + "material:{" + userId + "}:";
        Long result = execute(CHECK_MATERIAL, List.of(key + "rate", key + materialId + ":" + action),
                WINDOW_SECONDS, materialCooldown, materialRate);
        if (Long.valueOf(1).equals(result)) {
            throw new LimitExceededException("同一材料的该操作刚刚提交，请稍后再试。");
        }
        if (Long.valueOf(2).equals(result)) {
            throw new LimitExceededException("材料处理请求过于频繁，请稍后再试。");
        }
    }

    public void requireMockAttempt(Long userId) {
        requireRate(PREFIX + "mock-attempt:" + userId + ":rate", mockAttemptRate,
                "模拟卷提交过于频繁，请稍后再试。");
    }

    private void requireRate(String key, int limit, String message) {
        Long count = execute(COUNT_REQUEST, List.of(key), WINDOW_SECONDS);
        if (count != null && count > limit) {
            throw new LimitExceededException(message);
        }
    }

    private Long execute(RedisScript<Long> script, List<String> keys, String... arguments) {
        if (redis == null) {
            return null;
        }
        try {
            return redis.execute(script, keys, (Object[]) arguments);
        } catch (DataAccessException exception) {
            LOGGER.debug("防刷状态暂不可用，继续处理请求");
            return null;
        }
    }

    private void releaseStream(String key, String leaseId) {
        try {
            redis.opsForZSet().remove(key, leaseId);
        } catch (DataAccessException exception) {
            LOGGER.debug("释放流式问答名额失败，等待自动过期");
        }
    }

    public interface StreamLease extends AutoCloseable {
        @Override
        void close();
    }

    public static final class LimitExceededException extends RuntimeException {
        private LimitExceededException(String message) {
            super(message);
        }
    }
}
