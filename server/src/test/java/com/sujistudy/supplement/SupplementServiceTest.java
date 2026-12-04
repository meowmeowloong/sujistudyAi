package com.sujistudy.supplement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PointSupplement;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PointSupplementMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.PackCache;
import com.sujistudy.service.QuotaService;
import com.sujistudy.supplement.SearchProvider.SearchResult;
import com.sujistudy.supplement.SearchProvider.SearchSource;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SupplementServiceTest {

    private static final String RUN_ID = "run-1";
    private static final long USER_ID = 7L;
    private static final long POINT_ID = 12L;
    private static final String TOPIC = "TCP 三次握手";
    private static final String MATERIAL_CONCLUSION = "材料中的私有结论";
    private static final String CACHE_KEY =
            "sujistudy:search:cd3c41b0bbacd3f3e035681dfa7ceb49593a1e88b62685d951a13834d1c4e3ab";

    private final HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
    private final PackMapper packs = mock(PackMapper.class);
    private final PackPointMapper points = mock(PackPointMapper.class);
    private final PointSupplementMapper supplements = mock(PointSupplementMapper.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final ChatModel model = mock(ChatModel.class);
    private final SearchProvider search = mock(SearchProvider.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final PackCache packCache = mock(PackCache.class);
    private final ObjectMapper json = new ObjectMapper();
    private final SupplementService service = new SupplementService(orchestrator, packs, points, supplements,
            quota, models, new LlmSupport(models), search, redis, json, packCache);
    private final PackPoint point = new PackPoint();

    @BeforeEach
    void setUp() {
        Pack pack = new Pack();
        pack.setId(10L);
        pack.setRunId(RUN_ID);
        when(packs.selectOne(any())).thenReturn(pack);
        point.setId(POINT_ID);
        point.setPackId(10L);
        point.setPointName(TOPIC);
        point.setConclusion(MATERIAL_CONCLUSION);
        point.setStatus("PENDING_CONFIRM");
        when(points.selectById(POINT_ID)).thenReturn(point);
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(19, false));
        when(models.withCurrent(anyBoolean(), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        when(models.current()).thenReturn(model);
        when(model.defaultRequestParameters()).thenReturn(ChatRequestParameters.builder().modelName("fixture-model").build());
        when(supplements.insert(any(PointSupplement.class))).thenAnswer(call -> {
            PointSupplement row = call.getArgument(0);
            row.setId(31L);
            return 1;
        });
    }

    @Test
    void modelKnowledgeUsesAdmittedOwnKeyAndPersistsWithoutSources() {
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(0, true));
        givenReply("{\"content\":\"补充握手步骤\"}");

        var view = service.create("RUN-1", POINT_ID, USER_ID, SupplementMode.MODEL_KNOWLEDGE);

        assertThat(view.id()).isEqualTo(31L);
        assertThat(view.pointId()).isEqualTo(POINT_ID);
        assertThat(view.mode()).isEqualTo(SupplementMode.MODEL_KNOWLEDGE);
        assertThat(view.content()).isEqualTo("补充握手步骤");
        assertThat(view.sources()).isEmpty();
        assertThat(view.model()).isEqualTo("fixture-model");
        assertThat(view.createdAt()).isNotNull();
        ArgumentCaptor<PointSupplement> saved = ArgumentCaptor.forClass(PointSupplement.class);
        var order = inOrder(supplements, packCache);
        order.verify(supplements).insert(saved.capture());
        order.verify(packCache).invalidateAfterCommit(RUN_ID);
        assertThat(saved.getValue().getRunId()).isEqualTo("RUN-1");
        assertThat(saved.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(saved.getValue().getSourcesJson()).isEqualTo("[]");
        verify(quota).admit(USER_ID);
        verify(models).withCurrent(eq(true), any());
        verifyNoInteractions(search, redis);
    }

    @Test
    void doesNotInvalidatePackCacheIfSupplementWasNotSaved() {
        givenReply("{\"content\":\"补充握手步骤\"}");
        when(supplements.insert(any(PointSupplement.class))).thenReturn(0);

        assertThatThrownBy(() -> service.create(RUN_ID, POINT_ID, USER_ID, SupplementMode.MODEL_KNOWLEDGE))
                .isInstanceOf(SupplementException.class)
                .hasMessage("保存 AI 补充失败，请重试。");

        verifyNoInteractions(packCache);
    }

    @Test
    void rejectsPointFromAnotherPackBeforeAdmission() {
        point.setPackId(13L);

        assertThatThrownBy(() -> service.create(RUN_ID, POINT_ID, USER_ID, SupplementMode.WEB_SEARCH))
                .isInstanceOf(MaterialNotFoundException.class);

        verifyNoInteractions(quota, models, search, redis, supplements);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "3", "1.5", "1.0", "\"1\"", "2147483648"})
    void rejectsInvalidCitationBeforeInsert(String citation) {
        givenSearchResults();
        givenReply("{\"content\":\"补充内容\",\"cited\":[1," + citation + "]}");

        assertThatThrownBy(() -> service.create(RUN_ID, POINT_ID, USER_ID, SupplementMode.WEB_SEARCH))
                .isInstanceOf(SupplementException.class)
                .hasMessageContaining("来源序号");

        verifyNoInteractions(supplements);
    }

    @Test
    void rejectsWebSupplementWithoutAnyCitedSource() {
        givenSearchResults();
        givenReply("{\"content\":\"补充内容\",\"cited\":[]}");

        assertThatThrownBy(() -> service.create(RUN_ID, POINT_ID, USER_ID, SupplementMode.WEB_SEARCH))
                .isInstanceOf(SupplementException.class)
                .hasMessageContaining("未引用任何来源");

        verifyNoInteractions(supplements);
    }

    @Test
    void cachesOnlyPublicSearchResultsAndReusesThemForTheSameQuery() throws Exception {
        givenSearchResults();
        givenReply("{\"content\":\"补充内容\",\"cited\":[2]}");
        var values = valueOperations();
        AtomicReference<String> cached = new AtomicReference<>();
        when(values.get(CACHE_KEY)).thenAnswer(call -> cached.get());
        doAnswer(call -> {
            cached.set(call.getArgument(1));
            return null;
        }).when(values).set(eq(CACHE_KEY), anyString(), eq(Duration.ofHours(24)));

        var first = service.create(RUN_ID, POINT_ID, USER_ID, SupplementMode.WEB_SEARCH);
        var second = service.create(RUN_ID, POINT_ID, USER_ID, SupplementMode.WEB_SEARCH);

        assertThat(first.sources()).containsExactly(
                new SupplementView.Source(1, "来源一", "https://example.org/first", false),
                new SupplementView.Source(2, "来源二", "https://example.org/second", true));
        assertThat(second.sources()).isEqualTo(first.sources());
        assertThat(json.readTree(cached.get()).path("summary").textValue()).isEqualTo("公开搜索摘要");
        assertThat(cached.get()).doesNotContain(MATERIAL_CONCLUSION, first.content());
        verify(search).search(TOPIC);
        verify(values, times(2)).get(CACHE_KEY);
        verify(values).set(eq(CACHE_KEY), anyString(), eq(Duration.ofHours(24)));
        verify(quota, times(2)).admit(USER_ID);
        verify(supplements, times(2)).insert(any(PointSupplement.class));
        ArgumentCaptor<UserMessage> prompts = ArgumentCaptor.forClass(UserMessage.class);
        verify(model, times(2)).chat(prompts.capture());
        assertThat(prompts.getValue().singleText()).contains(MATERIAL_CONCLUSION, "公开搜索摘要",
                "https://example.org/first", "https://example.org/second");
    }

    @Test
    void canSearchWhenRedisIsUnavailable() {
        givenSearchResults();
        givenReply("{\"content\":\"补充内容\",\"cited\":[1]}");
        var values = valueOperations();
        when(values.get(CACHE_KEY)).thenThrow(new RedisConnectionFailureException("fixture connection error"));

        var result = service.create(RUN_ID, POINT_ID, USER_ID, SupplementMode.WEB_SEARCH);

        assertThat(result.content()).isEqualTo("补充内容");
        verify(search).search(TOPIC);
    }

    private void givenSearchResults() {
        valueOperations();
        when(search.search(TOPIC)).thenReturn(new SearchResult("公开搜索摘要", List.of(
                new SearchSource("来源一", "https://example.org/first"),
                new SearchSource("来源二", "https://example.org/second"))));
    }

    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> valueOperations() {
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        return values;
    }

    private void givenReply(String text) {
        when(model.chat(any(UserMessage.class))).thenReturn(ChatResponse.builder()
                .aiMessage(AiMessage.from(text)).modelName("fixture-model").build());
    }
}
