package com.sujistudy.knowledge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.cache.InMemoryExpiringCache;
import com.sujistudy.knowledge.KnowledgeView.WeakPoint;
import com.sujistudy.lock.LocalRowLockManager;
import com.sujistudy.mapper.KnowledgeMapper;
import com.sujistudy.mapper.KnowledgeMapper.KnowledgeRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.IntStream;

import static com.sujistudy.knowledge.KnowledgeView.WINDOW_DAYS;

@Service
public class KnowledgeStateService {
    private static final Logger LOGGER = LoggerFactory.getLogger(KnowledgeStateService.class);
    private static final Duration CACHE_TTL = Duration.ofMinutes(10);

    private final KnowledgeMapper mapper;
    @Nullable
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final InMemoryExpiringCache memory = new InMemoryExpiringCache(512);
    private LocalRowLockManager localRowLockManager = LocalRowLockManager.withoutLocking();
    private final CacheStripe[] cacheStripes = IntStream.range(0, 64)
            .mapToObj(index -> new CacheStripe()).toArray(CacheStripe[]::new);

    public KnowledgeStateService(KnowledgeMapper mapper, @Nullable StringRedisTemplate redis, ObjectMapper json) {
        this.mapper = mapper;
        this.redis = redis;
        this.json = json;
    }

    @Autowired(required = false)
    public void setLocalRowLockManager(LocalRowLockManager localRowLockManager) {
        if (localRowLockManager != null) {
            this.localRowLockManager = localRowLockManager;
        }
    }

    public KnowledgeView getKnowledge(Long userId) {
        String key = cacheKey(userId);
        try {
            String cached = redis == null ? memory.get(key) : redis.opsForValue().get(key);
            if (cached != null) {
                KnowledgeView profile = json.readValue(cached, KnowledgeView.class);
                if (profile != null && profile.windowDays() == WINDOW_DAYS) {
                    return profile;
                }
            }
        } catch (DataAccessException exception) {
            LOGGER.debug("读取知识进度缓存失败");
            return load(userId);
        } catch (JsonProcessingException exception) {
            LOGGER.debug("解析知识进度缓存失败");
        }

        CacheStripe stripe = stripeFor(userId);
        long revision = stripe.revision;
        KnowledgeView profile = load(userId);
        synchronized (stripe) {
            // 有新提交时，提交前开始的查询结果跳过缓存回填。
            if (stripe.revision == revision) {
                try {
                    String data = json.writeValueAsString(profile);
                    if (redis == null) {
                        memory.set(key, data, CACHE_TTL);
                    } else {
                        redis.opsForValue().set(key, data, CACHE_TTL);
                    }
                } catch (DataAccessException | JsonProcessingException exception) {
                    LOGGER.debug("写入知识进度缓存失败");
                }
            }
        }
        return profile;
    }

    public KnowledgeView getKnowledge(Long userId, String runId) {
        if (runId == null || runId.isBlank()) {
            return getKnowledge(userId);
        }
        if (localRowLockManager.supportsSelectForUpdate()) {
            return toView(mapper.selectKnowledgeByRun(userId, runId.strip()));
        }
        return toView(mapper.selectKnowledgeByRunSince(userId, runId.strip(), cutoff()));
    }

    public void invalidate(Long userId) {
        CacheStripe stripe = stripeFor(userId);
        synchronized (stripe) {
            stripe.revision++;
            try {
                String key = cacheKey(userId);
                if (redis == null) {
                    memory.delete(key);
                } else {
                    redis.delete(key);
                }
            } catch (RuntimeException exception) {
                LOGGER.warn("清除用户 {} 的知识进度缓存失败", userId);
            }
        }
    }

    private KnowledgeView load(Long userId) {
        List<KnowledgeRow> rows = localRowLockManager.supportsSelectForUpdate()
                ? mapper.selectKnowledge(userId)
                : mapper.selectKnowledgeSince(userId, cutoff());
        return toView(rows);
    }

    private static LocalDateTime cutoff() {
        return LocalDateTime.now().minusDays(WINDOW_DAYS);
    }

    private static KnowledgeView toView(List<KnowledgeRow> rows) {
        KnowledgeRow totals = rows.get(0);
        List<WeakPoint> weakPoints = rows.stream()
                .filter(row -> row.pointName() != null)
                .map(row -> new WeakPoint(row.pointName(), row.pointTotal(), row.pointWrong(),
                        accuracy(row.pointTotal() - row.pointWrong(), row.pointTotal()), row.lastAt()))
                .toList();
        return new KnowledgeView(WINDOW_DAYS, totals.totalAnswers(), totals.correctAnswers(),
                accuracy(totals.correctAnswers(), totals.totalAnswers()), weakPoints);
    }

    private static double accuracy(long correct, long total) {
        return total == 0 ? 0.0 : correct / (double) total;
    }

    private static String cacheKey(Long userId) {
        return "sujistudy:weak:" + userId;
    }

    private CacheStripe stripeFor(Long userId) {
        return cacheStripes[Math.floorMod(Long.hashCode(userId), cacheStripes.length)];
    }

    private static final class CacheStripe {
        private volatile long revision;
    }
}
