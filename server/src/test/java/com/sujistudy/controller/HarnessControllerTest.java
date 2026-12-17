package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Pack;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.mapper.AgentRunMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class HarnessControllerTest {
    private static final String PAPER_LOCK_KEY = "sujistudy:lock:paper:run-1";

    private final HarnessRunMapper runs = mock(HarnessRunMapper.class);
    private final PackService packs = mock(PackService.class);
    private final PaperService papers = mock(PaperService.class);
    private final MaterialService materials = mock(MaterialService.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        UserContext.set(7L);
        var orchestrator = new HarnessOrchestrator(runs, mock(AgentRunMapper.class), List.of(),
                mock(HarnessProducer.class), packs, materials, quota, TransactionOperations.withoutTransaction());
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(eq(PAPER_LOCK_KEY), anyString(), eq(180_000L), eq(MILLISECONDS))).thenReturn(true);
        mvc = MockMvcBuilders.standaloneSetup(new HarnessController(orchestrator, packs, papers, quota, models,
                        new RedisLock(redis), mock(PaperGenerationJobService.class)))
                .setControllerAdvice(new QuotaExceptionHandler()).build();
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void runSubmissionOverQuotaReturns429() throws Exception {
        when(quota.admit(7L)).thenThrow(new QuotaExhaustedException());

        mvc.perform(post("/api/harness/runs")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("QUOTA_EXHAUSTED"));
        verify(runs, never()).insert(any(HarnessRun.class));
    }

    @Test
    void paperSubmissionOverQuotaReturns429() throws Exception {
        givenRunOwnedBy(7L);
        when(quota.admit(7L)).thenThrow(new QuotaExhaustedException());

        requestPaper("run-1")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("QUOTA_EXHAUSTED"));
        verifyNoInteractions(papers, models);
        verify(redis).execute(any(), eq(List.of(PAPER_LOCK_KEY)), anyString());
    }

    @Test
    void readsPackUsingOwnedRunIdFromDatabase() throws Exception {
        givenRunOwnedBy(7L);
        Pack pack = new Pack();
        pack.setRunId("run-1");
        when(packs.getPack("run-1")).thenReturn(new PackService.PackView(pack, List.of(), List.of(), List.of(), List.of()));

        mvc.perform(get("/api/harness/runs/RUN-1/pack"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pack.runId").value("run-1"));
        verify(packs).getPack("run-1");
    }

    @Test
    void readsExactPaperPairUsingTheOwnedRunId() throws Exception {
        givenRunOwnedBy(7L);
        when(papers.get("run-1", 12L)).thenReturn(new PaperService.PaperPair(
                new PaperService.PaperView(11L, null, "ANSWER", List.of()),
                new PaperService.PaperView(12L, null, "BLANK", List.of())));

        mvc.perform(get("/api/harness/runs/RUN-1/papers/12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blank.id").value(12))
                .andExpect(jsonPath("$.answer.id").value(11));
        verify(papers).get("run-1", 12L);
    }

    @Test
    void existingPaperLockReturns409BeforeChargingQuota() throws Exception {
        givenRunOwnedBy(7L);
        when(values.setIfAbsent(eq(PAPER_LOCK_KEY), anyString(), eq(180_000L), eq(MILLISECONDS))).thenReturn(false);

        requestPaper("RUN-1")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("正在生成模拟卷，请稍候"));

        verifyNoInteractions(quota, papers, models);
        verify(redis, never()).execute(any(), anyList(), anyString());
    }

    @Test
    void generationReleasesPaperLockWithAcquiredToken() throws Exception {
        givenRunOwnedBy(7L);
        givenPaperGenerationAdmitted();
        when(papers.generate("run-1", null)).thenReturn(new PaperService.PaperPair(
                new PaperService.PaperView(1L, null, "ANSWER", List.of()),
                new PaperService.PaperView(2L, null, "BLANK", List.of())));

        requestPaper("RUN-1").andExpect(status().isOk()).andExpect(jsonPath("$.answer.id").value(1));

        var token = ArgumentCaptor.forClass(String.class);
        var order = inOrder(values, quota, papers, redis);
        order.verify(values).setIfAbsent(eq(PAPER_LOCK_KEY), token.capture(), eq(180_000L), eq(MILLISECONDS));
        order.verify(quota).admit(7L);
        order.verify(papers).generate("run-1", null);
        order.verify(redis).execute(any(), eq(List.of(PAPER_LOCK_KEY)), eq(token.getValue()));
    }

    @Test
    void releasesPaperLockWhenGenerationThrows() throws Exception {
        givenRunOwnedBy(7L);
        givenPaperGenerationAdmitted();
        when(papers.generate("run-1", null)).thenThrow(new IllegalStateException("生成失败"));

        requestPaper("run-1")
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("生成失败"));

        verify(redis).execute(any(), eq(List.of(PAPER_LOCK_KEY)), anyString());
    }

    @Test
    void redisFailureStillAllowsPaperGeneration() throws Exception {
        givenRunOwnedBy(7L);
        givenPaperGenerationAdmitted();
        var failure = new RedisConnectionFailureException("fixture connection error");
        when(values.setIfAbsent(eq(PAPER_LOCK_KEY), anyString(), eq(180_000L), eq(MILLISECONDS))).thenThrow(failure);
        when(redis.execute(any(), eq(List.of(PAPER_LOCK_KEY)), anyString())).thenThrow(failure);

        requestPaper("run-1").andExpect(status().isOk());

        verify(papers).generate("run-1", null);
    }

    @Test
    void anotherUsersRunAndItsOutputsReturn404() throws Exception {
        givenRunOwnedBy(8L);

        mvc.perform(get("/api/harness/runs/run-1")).andExpect(status().isNotFound());
        mvc.perform(get("/api/harness/runs/run-1/pack")).andExpect(status().isNotFound());
        mvc.perform(get("/api/harness/runs/run-1/papers")).andExpect(status().isNotFound());
        mvc.perform(get("/api/harness/runs/run-1/papers/12")).andExpect(status().isNotFound());
        mvc.perform(post("/api/harness/runs/run-1/papers")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());

        verifyNoInteractions(quota, packs, papers, redis);
    }

    @Test
    void submittingAnotherUsersMaterialDoesNotChargeQuota() throws Exception {
        when(materials.requireOwned(1L, 7L))
                .thenThrow(new ExtractionService.MaterialNotFoundException("材料不存在"));

        mvc.perform(post("/api/harness/runs")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"materialIds\":[1]}"))
                .andExpect(status().isNotFound());

        verifyNoInteractions(quota);
        verify(runs, never()).insert(any(HarnessRun.class));
    }

    private void givenRunOwnedBy(long userId) {
        HarnessRun run = new HarnessRun();
        run.setRunId("run-1");
        run.setUserId(userId);
        run.setStatus("DONE");
        when(runs.selectOne(any())).thenReturn(run);
    }

    private void givenPaperGenerationAdmitted() {
        when(quota.admit(7L)).thenReturn(new QuotaService.Admission(19, false));
        when(models.withCurrent(eq(false), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
    }

    private ResultActions requestPaper(String runId) throws Exception {
        return mvc.perform(post("/api/harness/runs/{runId}/papers", runId)
                .contentType(MediaType.APPLICATION_JSON).content("{}"));
    }
}
