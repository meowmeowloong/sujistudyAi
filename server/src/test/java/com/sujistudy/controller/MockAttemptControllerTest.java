package com.sujistudy.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.MockAttempt;
import com.sujistudy.entity.MockPaper;
import com.sujistudy.entity.MockQuestion;
import com.sujistudy.entity.UserLlmConfig;
import com.sujistudy.knowledge.KnowledgeStateService;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.MockAttemptAnswerMapper;
import com.sujistudy.mapper.MockAttemptMapper;
import com.sujistudy.mapper.MockPaperMapper;
import com.sujistudy.mapper.MockQuestionMapper;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sujistudy.mapper.UserQuotaMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.MockAttemptService;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.PaperService;
import com.sujistudy.service.QuotaService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MockAttemptControllerTest {
    private static final String RUN_ID = "run-1";
    private static final String RUN_URL = "/api/harness/runs/run-1";
    private static final long USER_ID = 7L;
    private static final String ATTEMPT_RATE_KEY = "sujistudy:guard:mock-attempt:7:rate";
    private final MockAttemptService service = mock(MockAttemptService.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final UserQuotaMapper usage = mock(UserQuotaMapper.class);
    private final UserLlmConfigMapper modelConfigs = mock(UserLlmConfigMapper.class);
    private final LlmSupport llm = mock(LlmSupport.class);
    private final MockAttemptMapper attempts = mock(MockAttemptMapper.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new MockAttemptController(service)).build();

    @BeforeEach
    void setUser() {
        UserContext.set(USER_ID);
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void submitReturns201WithDiagnosis() throws Exception {
        when(service.submit("run-1", USER_ID, 123L, List.of(new MockAttemptService.SubmittedAnswer(1, "B"))))
                .thenReturn(new MockAttemptService.Diagnosis(1L, LocalDateTime.of(2026, 11, 28, 12, 0),
                        1, 1, 1.0, List.of(new MockAttemptService.QuestionDiagnosis(1, "TCP", true, "选项正确")),
                        List.of(new MockAttemptService.PointDiagnosis("TCP", 1, 0, 1.0, false, false))));

        mvc.perform(post(RUN_URL + "/attempts").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"paperId":123,"answers":[{"questionNo":1,"answer":"B"}]}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.attemptId").value(1))
                .andExpect(jsonPath("$.createdAt").value("2026-11-28T12:00:00"))
                .andExpect(jsonPath("$.accuracy").value(1.0))
                .andExpect(jsonPath("$.questions[0].correct").value(true))
                .andExpect(jsonPath("$.points[0].frequent").value(false))
                .andExpect(jsonPath("$.windowDays").doesNotExist());
    }

    @Test
    @SuppressWarnings("unchecked")
    void repeatedSubmissionsReturn429BeforeGrading() throws Exception {
        when(redis.execute(any(RedisScript.class), eq(List.of(ATTEMPT_RATE_KEY)), eq("60"))).thenReturn(16L);

        guardedMvc().perform(post(RUN_URL + "/attempts").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paperId\":123,\"answers\":[]}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("模拟卷提交过于频繁，请稍后再试。"));

        verifyNoInteractions(service);
    }

    @Test
    @SuppressWarnings("unchecked")
    void acceptsSubmissionsWhenRedisIsUnavailable() throws Exception {
        when(redis.execute(any(RedisScript.class), eq(List.of(ATTEMPT_RATE_KEY)), eq("60")))
                .thenThrow(new RedisConnectionFailureException("fixture Redis unavailable"));

        guardedMvc().perform(post(RUN_URL + "/attempts").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paperId\":123,\"answers\":[]}"))
                .andExpect(status().isCreated());

        verify(service).submit("run-1", USER_ID, 123L, List.of());
    }

    @Test
    void exhaustedSharedQuotaRejectsSubjectiveGradingWithoutUpdatingUsage() throws Exception {
        LocalDate today = LocalDate.of(2026, 12, 16);
        when(usage.today()).thenReturn(today);
        when(usage.increment(USER_ID, today, 20)).thenReturn(0);

        gradingMvc(false).perform(post(RUN_URL + "/attempts").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paperId\":123,\"answers\":[{\"questionNo\":1,\"answer\":\"回答\"}]}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("QUOTA_EXHAUSTED"));

        verify(usage).today();
        verify(usage).ensureDate(USER_ID, today);
        verify(usage).increment(USER_ID, today, 20);
        verifyNoMoreInteractions(usage);
        verifyNoInteractions(llm, attempts);
    }

    @Test
    void gradesObjectiveAnswersWithoutCheckingModelQuota() throws Exception {
        gradingMvc(true).perform(post(RUN_URL + "/attempts").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paperId\":123,\"answers\":[{\"questionNo\":1,\"answer\":\"B\"}]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.questions[0].correct").value(true));

        verifyNoInteractions(usage, modelConfigs, llm);
    }

    @Test
    void personalChatKeyExemptsSubjectiveGradingAndKeepsModelSelectionOnThatKey() throws Exception {
        when(modelConfigs.findByUserAndCapability(USER_ID, "CHAT")).thenReturn(new UserLlmConfig());
        when(usage.usedToday(USER_ID)).thenReturn(4);
        when(llm.complete(any())).thenAnswer(call -> {
            assertTrue(UserContext.requiresOwnKey());
            return "{\"results\":[{\"questionNo\":1,\"correct\":true,\"reason\":\"结论一致\"}]}";
        });

        gradingMvc(false).perform(post(RUN_URL + "/attempts").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paperId\":123,\"answers\":[{\"questionNo\":1,\"answer\":\"回答\"}]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.questions[0].correct").value(true));

        assertFalse(UserContext.requiresOwnKey());
        verify(usage).usedToday(USER_ID);
        verify(usage, never()).increment(eq(USER_ID), any(), anyInt());
        verifyNoMoreInteractions(usage);
    }

    private MockMvc guardedMvc() {
        var guard = new OperationGuardService(Optional.of(redis), 20, 2, 720, 15, 12, 15);
        return MockMvcBuilders.standaloneSetup(new MockAttemptController(service, guard)).build();
    }

    private MockMvc gradingMvc(boolean objective) {
        var mapper = new MapperBuilderAssistant(new MybatisConfiguration(), "grading-test");
        TableInfoHelper.initTableInfo(mapper, MockPaper.class);
        TableInfoHelper.initTableInfo(mapper, MockQuestion.class);
        var papers = mock(MockPaperMapper.class);
        var questions = mock(MockQuestionMapper.class);
        when(papers.selectById(123L)).thenReturn(paper(123L, "BLANK"));
        when(papers.selectList(any())).thenReturn(List.of(paper(122L, "ANSWER")));
        when(questions.selectList(any())).thenReturn(List.of(question(objective, null)),
                List.of(question(objective, objective ? "B" : "参考答案")));
        var paperService = new PaperService(null, null, null, null, null, papers, questions, llm);
        var config = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on", 20);
        var quota = new QuotaService(usage, modelConfigs, config, 20);
        var grading = new MockAttemptService(mock(HarnessOrchestrator.class), paperService,
                attempts, mock(MockAttemptAnswerMapper.class), llm, mock(KnowledgeStateService.class), quota);
        when(attempts.insert(any(MockAttempt.class))).thenAnswer(call -> {
            call.getArgument(0, MockAttempt.class).setId(31L);
            return 1;
        });
        return MockMvcBuilders.standaloneSetup(new MockAttemptController(grading))
                .setControllerAdvice(new QuotaExceptionHandler()).build();
    }

    private static MockPaper paper(long id, String variant) {
        var paper = new MockPaper();
        paper.setId(id);
        paper.setRunId(RUN_ID);
        paper.setVariant(variant);
        return paper;
    }

    private static MockQuestion question(boolean objective, String answer) {
        var question = new MockQuestion();
        question.setQuestionNo(1);
        question.setStem("判分题");
        question.setOptionsJson(objective ? "[\"A\",\"B\"]" : null);
        question.setAnswer(answer);
        return question;
    }

    @Test
    void diagnosisWithoutSubmissionReturns404() throws Exception {
        when(service.latest("run-1", USER_ID)).thenThrow(new MaterialNotFoundException("尚未提交作答"));

        mvc.perform(get(RUN_URL + "/diagnosis"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("尚未提交作答"));
    }

    @Test
    void readsTheRequestedAttemptForTheCurrentUser() throws Exception {
        when(service.get(RUN_ID, USER_ID, 15L)).thenReturn(new MockAttemptService.Diagnosis(
                15L, LocalDateTime.of(2026, 11, 28, 12, 0), 1, 1, 1.0, List.of(), List.of()));

        mvc.perform(get(RUN_URL + "/attempts/15"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attemptId").value(15));

        verify(service).get(RUN_ID, USER_ID, 15L);
        verifyNoMoreInteractions(service);
    }

    @Test
    void otherUsersRunReturns404ForAttemptRoutes() throws Exception {
        when(service.latest("run-1", USER_ID)).thenThrow(new MaterialNotFoundException("运行不存在"));
        when(service.submit("run-1", USER_ID, 123L, List.of()))
                .thenThrow(new MaterialNotFoundException("运行不存在"));
        when(service.get(RUN_ID, USER_ID, 15L)).thenThrow(new MaterialNotFoundException("运行不存在"));

        mvc.perform(get(RUN_URL + "/diagnosis"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("运行不存在"));
        mvc.perform(get(RUN_URL + "/attempts/15"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("运行不存在"));
        mvc.perform(post(RUN_URL + "/attempts").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paperId\":123,\"answers\":[]}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("运行不存在"));
    }
}
