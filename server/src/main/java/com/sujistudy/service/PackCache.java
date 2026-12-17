package com.sujistudy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.service.PackService.PackView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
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

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public PackCache(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    public PackView get(String runId) {
        try {
            String value = redis.opsForValue().get(PREFIX + runId);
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
            redis.opsForValue().set(PREFIX + view.pack().getRunId(), json.writeValueAsString(view), ttl);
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
            redis.delete(PREFIX + runId);
        } catch (DataAccessException exception) {
            LOGGER.debug("删除复习包缓存失败");
        }
    }
}
