package com.sujistudy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.cache.InMemoryExpiringCache;
import com.sujistudy.service.PackService.PackView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class PackCache {
    private static final Logger LOGGER = LoggerFactory.getLogger(PackCache.class);
    private static final String PREFIX = "sujistudy:pack:";
    private static final Duration BASE_TTL = Duration.ofMinutes(15);
    private static final int MAX_JITTER_SECONDS = 180;

    @Nullable
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final InMemoryExpiringCache memory = new InMemoryExpiringCache(256);

    public PackCache(@Nullable StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    public PackView get(String runId) {
        String key = PREFIX + runId;
        try {
            String value = redis == null ? memory.get(key) : redis.opsForValue().get(key);
            if (value == null) {
                return null;
            }
            PackView view = json.readValue(value, PackView.class);
            if (view == null || view.pack() == null || !runId.equals(view.pack().getRunId())
                    || view.points() == null || view.quickRefs() == null || view.contrasts() == null
                    || view.supplements() == null) {
                LOGGER.debug("复习包缓存内容无效");
                return null;
            }
            return view;
        } catch (DataAccessException | JsonProcessingException exception) {
            LOGGER.debug("读取复习包缓存失败");
            return null;
        }
    }

    public void put(PackView view) {
        try {
            Duration ttl = BASE_TTL.plusSeconds(ThreadLocalRandom.current().nextLong(0, MAX_JITTER_SECONDS + 1));
            String key = PREFIX + view.pack().getRunId();
            String data = json.writeValueAsString(view);
            if (redis == null) {
                memory.set(key, data, ttl);
            } else {
                redis.opsForValue().set(key, data, ttl);
            }
        } catch (DataAccessException | JsonProcessingException exception) {
            LOGGER.debug("写入复习包缓存失败");
        }
    }

    public void invalidateAfterCommit(String runId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidate(runId);
                }
            });
        } else {
            invalidate(runId);
        }
    }

    private void invalidate(String runId) {
        try {
            String key = PREFIX + runId;
            if (redis == null) {
                memory.delete(key);
            } else {
                redis.delete(key);
            }
        } catch (DataAccessException exception) {
            LOGGER.debug("删除复习包缓存失败");
        }
    }
}
