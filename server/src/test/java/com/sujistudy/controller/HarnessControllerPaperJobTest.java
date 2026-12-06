package com.sujistudy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.TokenService;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.PackService;
import com.sujistudy.service.PaperGenerationJobService;
import com.sujistudy.service.PaperService;
import com.sujistudy.service.QuotaService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HarnessControllerPaperJobTest {
    private static final Long USER_ID = 7L;
    private static final String JOBS_PATH = "/api/harness/runs/{runId}/papers/jobs";
    private static final String AUTH = "Bearer fixture-token";

    private final HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final RedisLock lock = mock(RedisLock.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final PaperService papers = mock(PaperService.class);
    private final PaperGenerationJobService jobs = new PaperGenerationJobService(papers, models, lock);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TokenService tokens = mock(TokenService.class);
        when(tokens.verify("fixture-token")).thenReturn(new TokenService.Claims(USER_ID, "fixture-user", "USER", 0, 1));
        mvc = MockMvcBuilders.standaloneSetup(new HarnessController(
                        orchestrator, mock(PackService.class), papers, quota, models, lock, jobs))
                .addFilters(new AuthFilter(tokens))
                .setControllerAdvice(new QuotaExceptionHandler())
                .build();
    }

    @AfterEach
    void tearDown() {
        jobs.shutdown();
    }

    @Test
    void bothEndpointsRequireLogin() throws Exception {
        mvc.perform(post(JOBS_PATH, "run-1").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(JOBS_PATH + "/{jobId}", "run-1", "job-1"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(orchestrator, quota, lock);
    }

    @Test
    void rejectsAJobFromAnotherRunEvenWhenTheRequestedRunIsOwned() throws Exception {
        when(orchestrator.requireOwnedRun("run-2", USER_ID)).thenReturn(run("run-2", "DONE"));
        String jobId = jobs.start("run-1", USER_ID, false, null).jobId();

        mvc.perform(get(JOBS_PATH + "/{jobId}", "run-2", jobId).header("Authorization", AUTH))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("生成任务不存在"));
        verify(orchestrator).requireOwnedRun("run-2", USER_ID);
        verifyNoInteractions(quota);
    }

    @Test
    void checksOwnershipBeforeReadingTheJob() throws Exception {
        when(orchestrator.requireOwnedRun("run-1", USER_ID))
                .thenThrow(new MaterialNotFoundException("运行不存在"));

        mvc.perform(get(JOBS_PATH + "/{jobId}", "run-1", "job-1").header("Authorization", AUTH))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("运行不存在"));
        verifyNoInteractions(quota);
    }

    @Test
    void requiresCompletedNotesBeforeChargingQuota() throws Exception {
        when(orchestrator.requireOwnedRun("run-1", USER_ID)).thenReturn(run("run-1", "RUNNING"));

        mvc.perform(post(JOBS_PATH, "run-1").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("尚未生成复习笔记"));
        verifyNoInteractions(quota, lock);
    }

    @Test
    void acceptsAJobAndReturnsItsViewUsingTheOwnedRunId() throws Exception {
        when(orchestrator.requireOwnedRun("RUN-1", USER_ID)).thenReturn(run("run-1", "DONE"));
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(19, true));

        String body = mvc.perform(post(JOBS_PATH, "RUN-1").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"description\":\"TCP\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").isNotEmpty())
                .andExpect(jsonPath("$.estimatedMs").value(75_000))
                .andReturn().getResponse().getContentAsString();

        var order = inOrder(orchestrator, quota);
        order.verify(orchestrator).requireOwnedRun("RUN-1", USER_ID);
        order.verify(quota).admit(USER_ID);

        String jobId = new ObjectMapper().readTree(body).path("jobId").asText();
        mvc.perform(get(JOBS_PATH + "/{jobId}", "RUN-1", jobId).header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").isString())
                .andExpect(jsonPath("$.stage").value("PREPARING"))
                .andExpect(jsonPath("$.percent").value(5))
                .andExpect(jsonPath("$.elapsedMs").isNumber())
                .andExpect(jsonPath("$.estimatedMs").value(75_000))
                .andExpect(jsonPath("$.error").hasJsonPath())
                .andExpect(jsonPath("$.papers").value(nullValue()));
        verifyNoMoreInteractions(quota);
    }

    private static HarnessRun run(String runId, String status) {
        HarnessRun run = new HarnessRun();
        run.setRunId(runId);
        run.setUserId(USER_ID);
        run.setStatus(status);
        return run;
    }
}
