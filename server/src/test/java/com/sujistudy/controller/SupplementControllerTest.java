package com.sujistudy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PointSupplement;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.PackContrastEvidenceMapper;
import com.sujistudy.mapper.PackContrastMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackQuickRefMapper;
import com.sujistudy.mapper.PointSupplementMapper;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sujistudy.mapper.UserQuotaMapper;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.EvidenceValidator;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.PackCache;
import com.sujistudy.service.PackService;
import com.sujistudy.service.PaperGenerationJobService;
import com.sujistudy.service.PaperService;
import com.sujistudy.service.QuotaService;
import com.sujistudy.supplement.SearchProvider;
import com.sujistudy.supplement.SearchProvider.SearchResult;
import com.sujistudy.supplement.SearchProvider.SearchSource;
import com.sujistudy.supplement.SupplementService;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SupplementControllerTest {
    private static final String RUN_ID = "run-1";
    private static final long USER_ID = 7L;
    private static final long POINT_ID = 12L;
    private static final String MATERIAL_CONCLUSION = "材料原结论";
    private static final LocalDate DATE = LocalDate.of(2026, 11, 30);
    private static final String SUPPLEMENT_PATH = "/api/harness/runs/run-1/points/12/supplement";
    private static final String PACK_PATH = "/api/harness/runs/run-1/pack";

    private final HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
    private final PackMapper packs = mock(PackMapper.class);
    private final PackPointMapper points = mock(PackPointMapper.class);
    private final PointSupplementMapper supplements = mock(PointSupplementMapper.class);
    private final UserQuotaMapper quotaRows = mock(UserQuotaMapper.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final LlmSupport llm = mock(LlmSupport.class);
    private final SearchProvider search = mock(SearchProvider.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ObjectMapper json = new ObjectMapper();
    private final PackPoint point = new PackPoint();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        UserContext.set(USER_ID);
        HarnessRun run = new HarnessRun();
        run.setRunId(RUN_ID);
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenReturn(run);
        Pack pack = new Pack();
        pack.setId(10L);
        pack.setRunId(RUN_ID);
        when(packs.selectOne(any())).thenReturn(pack);
        point.setId(POINT_ID);
        point.setPackId(10L);
        point.setPointName("TCP 三次握手");
        point.setConclusion(MATERIAL_CONCLUSION);
        point.setStatus("PENDING_CONFIRM");
        when(points.selectById(POINT_ID)).thenReturn(point);
        when(points.selectList(any())).thenReturn(List.of(point));

        List<PointSupplement> inserted = new ArrayList<>();
        when(supplements.insert(any(PointSupplement.class))).thenAnswer(call -> {
            PointSupplement row = call.getArgument(0);
            row.setId(inserted.size() + 1L);
            inserted.add(row);
            return 1;
        });
        when(supplements.selectList(any())).thenAnswer(call -> List.copyOf(inserted));

        AtomicInteger used = new AtomicInteger();
        when(quotaRows.today()).thenReturn(DATE);
        when(quotaRows.increment(USER_ID, DATE, 20)).thenAnswer(call -> {
            if (used.get() >= 20) {
                return 0;
            }
            used.incrementAndGet();
            return 1;
        });
        when(quotaRows.usedOn(USER_ID, DATE)).thenAnswer(call -> used.get());
        var quota = new QuotaService(quotaRows, mock(UserLlmConfigMapper.class), 20);
        when(models.withCurrent(anyBoolean(), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        ChatModel model = mock(ChatModel.class);
        when(model.defaultRequestParameters()).thenReturn(ChatRequestParameters.builder().modelName("fixture-model").build());
        when(models.current()).thenReturn(model);

        var cache = mock(PackCache.class);
        var service = new SupplementService(orchestrator, packs, points, supplements, quota, models, llm,
                search, redis, json, cache);
        var packService = new PackService(packs, points, mock(PackEvidenceMapper.class), mock(EvidenceValidator.class),
                mock(PackQuickRefMapper.class), mock(PackContrastMapper.class), mock(PackContrastEvidenceMapper.class),
                supplements, cache);
        mvc = MockMvcBuilders.standaloneSetup(new SupplementController(service),
                        new HarnessController(orchestrator, packService, mock(PaperService.class), quota, models,
                                mock(RedisLock.class), mock(PaperGenerationJobService.class)))
                .setControllerAdvice(new QuotaExceptionHandler())
                .build();
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void persistsSupplementAndReadsItFromThePack() throws Exception {
        givenWebSources();
        when(llm.completeJson(anyString()))
                .thenReturn(json.readTree("""
                        {"content":"握手交换初始序列号。","cited":[1]}
                        """));

        postMode("WEB_SEARCH").andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.pointId").value(POINT_ID))
                .andExpect(jsonPath("$.mode").value("WEB_SEARCH"))
                .andExpect(jsonPath("$.content").value("握手交换初始序列号。"))
                .andExpect(jsonPath("$.sources[0].url").value("https://example.org/one"))
                .andExpect(jsonPath("$.sources[0].cited").value(true))
                .andExpect(jsonPath("$.sources[1].cited").value(false))
                .andExpect(jsonPath("$.model").value("fixture-model"))
                .andExpect(jsonPath("$.createdAt").exists());

        mvc.perform(get(PACK_PATH)).andExpect(status().isOk())
                .andExpect(jsonPath("$.points[0].point.conclusion").value(MATERIAL_CONCLUSION))
                .andExpect(jsonPath("$.points[0].point.status").value("PENDING_CONFIRM"))
                .andExpect(jsonPath("$.supplements[0].id").value(1))
                .andExpect(jsonPath("$.supplements[0].content").value("握手交换初始序列号。"))
                .andExpect(jsonPath("$.supplements[0].sources[0].url").value("https://example.org/one"))
                .andExpect(jsonPath("$.supplements[0].sources[0].index").value(1))
                .andExpect(jsonPath("$.supplements[0].sources[0].title").value("来源一"))
                .andExpect(jsonPath("$.supplements[0].sources[0].cited").value(true))
                .andExpect(jsonPath("$.supplements[0].sources[1].cited").value(false));
    }

    @Test
    void rejectsNonPendingPointBeforeChargingQuota() throws Exception {
        point.setStatus("DONE");

        postMode("MODEL_KNOWLEDGE").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("仅待确认的考点可以使用 AI 补充"));

        verifyNoInteractions(quotaRows, llm, supplements);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"mode\":\"OTHER\"}", "{\"mode\":0}", "{\"mode\":1}"})
    void rejectsModesOutsideTheApiContract(String body) throws Exception {
        mvc.perform(post(SUPPLEMENT_PATH).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").isNotEmpty());

        verifyNoInteractions(quotaRows, llm, supplements);
    }

    @Test
    void hidesAnotherUsersRunBeforeReadingOrGeneratingSupplements() throws Exception {
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenThrow(new MaterialNotFoundException("运行不存在"));

        postMode("MODEL_KNOWLEDGE").andExpect(status().isNotFound());
        mvc.perform(get(PACK_PATH)).andExpect(status().isNotFound());
        verifyNoInteractions(packs, points, quotaRows, llm, supplements);
    }

    @Test
    void returnsReadable500AndDoesNotSaveOutOfRangeCitation() throws Exception {
        givenWebSources();
        when(llm.completeJson(anyString()))
                .thenReturn(json.readTree("""
                        {"content":"补充内容","cited":[1,3]}
                        """));

        postMode("WEB_SEARCH").andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("模型返回了无效的来源序号，请重试。"));

        verifyNoInteractions(supplements);
    }

    @Test
    void modelProviderErrorIsExcludedFromResponse() throws Exception {
        when(llm.completeJson(anyString())).thenThrow(new IllegalStateException("private provider reply"));

        postMode("MODEL_KNOWLEDGE").andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("AI 补充生成失败，请重试。"));

        verifyNoInteractions(supplements);
    }

    @Test
    void twentyFirstSupplementForTheSamePointReturns429() throws Exception {
        when(llm.completeJson(anyString())).thenReturn(json.readTree("""
                {"content":"握手流程"}
                """));

        for (int i = 0; i < 20; i++) {
            postMode("MODEL_KNOWLEDGE").andExpect(status().isOk())
                    .andExpect(jsonPath("$.sources").isEmpty());
        }
        postMode("MODEL_KNOWLEDGE").andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("QUOTA_EXHAUSTED"))
                .andExpect(jsonPath("$.error").value("今日免费额度已用完，请在设置中填写自己的 API Key"));

        verify(quotaRows, times(21)).increment(USER_ID, DATE, 20);
        verify(llm, times(20)).completeJson(anyString());
        verify(supplements, times(20)).insert(any(PointSupplement.class));
    }

    private ResultActions postMode(String mode) throws Exception {
        return mvc.perform(post(SUPPLEMENT_PATH).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"mode":"%s"}
                        """.formatted(mode)));
    }

    @SuppressWarnings("unchecked")
    private void givenWebSources() {
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        when(search.search("TCP 三次握手")).thenReturn(new SearchResult("公开摘要", List.of(
                new SearchSource("来源一", "https://example.org/one"),
                new SearchSource("来源二", "https://example.org/two"))));
    }
}
