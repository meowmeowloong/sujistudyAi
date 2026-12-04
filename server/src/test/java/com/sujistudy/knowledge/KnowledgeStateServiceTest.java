package com.sujistudy.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sujistudy.knowledge.KnowledgeView.WeakPoint;
import com.sujistudy.mapper.KnowledgeMapper;
import com.sujistudy.mapper.KnowledgeMapper.KnowledgeRow;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KnowledgeStateServiceTest {
    private static final long USER_ID = 7L;
    private static final String KEY = "sujistudy:weak:7";
    private static final Duration TTL = Duration.ofMinutes(10);
    private static final LocalDateTime LAST_AT = LocalDateTime.of(2026, 11, 28, 12, 0);
    private static final KnowledgeView PROFILE = new KnowledgeView(30, 6, 3, 0.5, List.of(
            new WeakPoint("DNS", 2, 2, 0.0, LAST_AT), new WeakPoint("TCP", 3, 1, 2.0 / 3, LAST_AT)));
    private static final List<KnowledgeRow> ROWS = List.of(
            new KnowledgeRow(6, 3, "DNS", 2L, 2L, LAST_AT), new KnowledgeRow(6, 3, "TCP", 3L, 1L, LAST_AT));

    private final KnowledgeMapper mapper = mock(KnowledgeMapper.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final KnowledgeStateService service = new KnowledgeStateService(mapper, redis, json);

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void returnsCachedProfileWithoutQueryingTheDatabase() throws Exception {
        when(values.get(KEY)).thenReturn(json.writeValueAsString(PROFILE));

        assertThat(service.getKnowledge(USER_ID)).isEqualTo(PROFILE);

        verifyNoInteractions(mapper);
        verify(values, never()).set(eq(KEY), anyString(), eq(TTL));
    }

    @Test
    void usesAllAnswerTotalsAndCachesOrderedWeakPointsAsJson() throws Exception {
        when(mapper.selectKnowledge(USER_ID)).thenReturn(ROWS);

        assertThat(service.getKnowledge(USER_ID)).isEqualTo(PROFILE);

        var cached = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(KEY), cached.capture(), eq(TTL));
        assertThat(json.readValue(cached.getValue(), KnowledgeView.class)).isEqualTo(PROFILE);
        assertThat(json.readTree(cached.getValue()).path("weakPoints").get(0).path("lastAt").textValue())
                .isEqualTo("2026-11-28T12:00:00");
    }

    @Test
    void readsTheDatabaseWhenRedisIsUnavailable() {
        when(values.get(KEY)).thenThrow(new RedisConnectionFailureException("Redis unavailable"));
        when(mapper.selectKnowledge(USER_ID)).thenReturn(ROWS);

        assertThat(service.getKnowledge(USER_ID)).isEqualTo(PROFILE);

        verify(values, never()).set(eq(KEY), anyString(), eq(TTL));
    }

    @Test
    void returnsTheDatabaseProfileWhenWritingToRedisFails() {
        when(mapper.selectKnowledge(USER_ID)).thenReturn(ROWS);
        doThrow(new RedisConnectionFailureException("Redis unavailable"))
                .when(values).set(eq(KEY), anyString(), eq(TTL));

        assertThat(service.getKnowledge(USER_ID)).isEqualTo(PROFILE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid JSON", "null", "{}"})
    void replacesUnreadableCacheEntries(String cached) {
        when(values.get(KEY)).thenReturn(cached);
        when(mapper.selectKnowledge(USER_ID)).thenReturn(ROWS);

        assertThat(service.getKnowledge(USER_ID)).isEqualTo(PROFILE);

        verify(values).set(eq(KEY), anyString(), eq(TTL));
    }

    @Test
    void cachesAnEmptyWindowWithZeroAccuracyAndAnEmptyList() throws Exception {
        when(mapper.selectKnowledge(USER_ID)).thenReturn(List.of(new KnowledgeRow(0, 0, null, null, null, null)));

        assertThat(service.getKnowledge(USER_ID)).isEqualTo(KnowledgeView.empty());

        verify(values).set(KEY, json.writeValueAsString(KnowledgeView.empty()), TTL);
    }

    @Test
    void keepsAnswerTotalsWhenThereAreNoWeakPoints() {
        when(mapper.selectKnowledge(USER_ID)).thenReturn(List.of(new KnowledgeRow(3, 3, null, null, null, null)));

        assertThat(service.getKnowledge(USER_ID)).isEqualTo(new KnowledgeView(30, 3, 3, 1.0, List.of()));
    }

    @Test
    void doesNotRefillTheCacheWithRowsReadBeforeInvalidation() throws Exception {
        var updated = new KnowledgeView(30, 7, 4, 4.0 / 7, PROFILE.weakPoints());
        when(mapper.selectKnowledge(USER_ID)).thenAnswer(invocation -> {
            service.invalidate(USER_ID);
            return ROWS;
        }).thenReturn(List.of(new KnowledgeRow(7, 4, "DNS", 2L, 2L, LAST_AT),
                new KnowledgeRow(7, 4, "TCP", 3L, 1L, LAST_AT)));

        assertThat(service.getKnowledge(USER_ID)).isEqualTo(PROFILE);
        verify(redis).delete(KEY);
        verify(values, never()).set(eq(KEY), anyString(), eq(TTL));

        assertThat(service.getKnowledge(USER_ID)).isEqualTo(updated);
        verify(values).set(KEY, json.writeValueAsString(updated), TTL);
    }

    @Test
    void invalidatesOnlyTheSubmittedUsersCache() {
        service.invalidate(USER_ID);

        verify(redis).delete(KEY);
        verifyNoInteractions(mapper);
    }

    @Test
    void treatsCacheDeletionFailureAsNonFatal() {
        when(redis.delete(KEY)).thenThrow(new RedisConnectionFailureException("Redis unavailable"));

        assertThatCode(() -> service.invalidate(USER_ID)).doesNotThrowAnyException();
    }

    @Test
    void mapperBindsTheUserAndLimitsAggregationToTheThirtyDayWindow() {
        var configuration = new Configuration();
        configuration.addMapper(KnowledgeMapper.class);
        var query = configuration.getMappedStatement(KnowledgeMapper.class.getName() + ".selectKnowledge")
                .getBoundSql(Map.of("userId", USER_ID));

        assertThat(query.getParameterMappings()).extracting(ParameterMapping::getProperty).containsExactly("userId");
        assertThat(query.getSql().replaceAll("\\s+", " "))
                .contains("JOIN mock_attempt_answer answer ON answer.attempt_id = attempt.id",
                        "WHERE attempt.user_id = ? AND attempt.created_at >= DATE_SUB(NOW(), INTERVAL 30 DAY)",
                        "HAVING wrong > 0", "ORDER BY accuracy ASC, wrong DESC, point_key ASC LIMIT 10");
    }
}
