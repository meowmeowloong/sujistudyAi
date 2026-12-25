package com.sujistudy.service;

import com.sujistudy.entity.Pack;
import com.sujistudy.service.PackService.PackView;
import com.sujistudy.supplement.SupplementMode;
import com.sujistudy.supplement.SupplementView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PackCacheTest {
    private static final String RUN_ID = "run-1";
    private static final String KEY = "sujistudy:pack:run-1";

    @Mock private StringRedisTemplate redis;
    @Mock private ValueOperations<String, String> values;
    private PackCache cache;

    @BeforeEach
    void setUp() {
        cache = new PackCache(redis, Jackson2ObjectMapperBuilder.json().build());
    }

    @Test
    void serializesPackAndSupplementTimestampsWithJitteredFifteenMinuteTtl() {
        when(redis.opsForValue()).thenReturn(values);
        LocalDateTime created = LocalDateTime.of(2026, 11, 30, 9, 30, 45);
        Pack pack = new Pack();
        pack.setRunId(RUN_ID);
        pack.setCreatedAt(created);
        var supplement = new SupplementView(1L, 2L, SupplementMode.MODEL_KNOWLEDGE, "补充内容",
                List.of(), "fixture-model", created.plusMinutes(2));
        var view = new PackView(pack, List.of(), List.of(), List.of(), List.of(supplement));

        cache.put(view);

        var data = ArgumentCaptor.forClass(String.class);
        var ttl = ArgumentCaptor.forClass(Duration.class);
        verify(values).set(eq(KEY), data.capture(), ttl.capture());
        assertThat(ttl.getValue())
                .isGreaterThanOrEqualTo(Duration.ofMinutes(15))
                .isLessThanOrEqualTo(Duration.ofMinutes(18));
        when(values.get(KEY)).thenReturn(data.getValue());
        var cached = cache.get(RUN_ID);

        assertThat(cached.pack().getCreatedAt()).isEqualTo(created);
        assertThat(cached.supplements()).containsExactly(supplement);
    }

    @Test
    void keepsEveryWrittenTtlInsideTheJitterRange() {
        when(redis.opsForValue()).thenReturn(values);
        Pack pack = new Pack();
        pack.setRunId(RUN_ID);
        var view = new PackView(pack, List.of(), List.of(), List.of(), List.of());

        for (int i = 0; i < 30; i++) {
            cache.put(view);
        }

        var ttl = ArgumentCaptor.forClass(Duration.class);
        verify(values, org.mockito.Mockito.times(30)).set(eq(KEY), anyString(), ttl.capture());
        assertThat(ttl.getAllValues()).allSatisfy(duration -> assertThat(duration)
                .isGreaterThanOrEqualTo(Duration.ofMinutes(15))
                .isLessThanOrEqualTo(Duration.ofMinutes(18)));
    }

    @Test
    void treatsInvalidOrMismatchedPayloadsAsCacheMisses() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KEY)).thenReturn("{", "{}", """
                {"pack":{"runId":"another-run"},"points":[],"quickRefs":[],"contrasts":[],"supplements":[]}
                """);

        assertThat(cache.get(RUN_ID)).isNull();
        assertThat(cache.get(RUN_ID)).isNull();
        assertThat(cache.get(RUN_ID)).isNull();
    }

    @Test
    void deserializesLegacyCachedPackViewWithoutEmphasesField() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KEY)).thenReturn("""
                {"pack":{"id":100,"runId":"run-1"},"points":[],"quickRefs":[],"contrasts":[],"supplements":[]}
                """);

        var cached = cache.get(RUN_ID);

        assertThat(cached).isNotNull();
        assertThat(cached.pack().getRunId()).isEqualTo("run-1");
        assertThat(cached.emphases()).isEmpty();
        assertThat(cached.pointQuestions()).isEmpty();
    }

    @Test
    void deserializesLegacyCachedPackViewWithoutPointQuestionsField() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KEY)).thenReturn("""
                {"pack":{"id":100,"runId":"run-1"},"points":[],"quickRefs":[],"contrasts":[],
                 "supplements":[],"emphases":[]}
                """);

        var cached = cache.get(RUN_ID);

        assertThat(cached).isNotNull();
        assertThat(cached.pack().getRunId()).isEqualTo("run-1");
        assertThat(cached.emphases()).isEmpty();
        assertThat(cached.pointQuestions()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void invalidatesOnlyAfterSuccessfulCommit(boolean committed) {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
        try {
            cache.invalidateAfterCommit(RUN_ID);

            var callbacks = TransactionSynchronizationManager.getSynchronizations();
            assertThat(callbacks).hasSize(1);
            verifyNoInteractions(redis);
            if (committed) {
                callbacks.get(0).afterCommit();
                verify(redis).delete(KEY);
            } else {
                callbacks.get(0).afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
                verifyNoInteractions(redis);
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void invalidationToleratesRedisFailureOutsideTransaction() {
        when(redis.delete(KEY)).thenThrow(new RedisConnectionFailureException("fixture connection error"));

        cache.invalidateAfterCommit(RUN_ID);

        verify(redis).delete(KEY);
    }
}
