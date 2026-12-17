package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.MockAttempt;
import com.sujistudy.entity.MockAttemptAnswer;
import com.sujistudy.knowledge.KnowledgeStateService;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.MockAttemptAnswerMapper;
import com.sujistudy.mapper.MockAttemptMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MockAttemptService.SubmittedAnswer;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MockAttemptServiceTest {
    private static final String RUN_ID = "run-1";
    private static final long USER_ID = 7L;
    private static final long BLANK_ID = 123L;
    private static final long ANSWER_ID = 121L;
    private final HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
    private final PaperService papers = mock(PaperService.class);
    private final MockAttemptMapper attempts = mock(MockAttemptMapper.class);
    private final MockAttemptAnswerMapper answers = mock(MockAttemptAnswerMapper.class);
    private final LlmSupport llm = mock(LlmSupport.class);
    private final KnowledgeStateService knowledge = mock(KnowledgeStateService.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final MockAttemptService service = new MockAttemptService(orchestrator, papers, attempts, answers, llm,
            knowledge);
    private final MockAttemptService quotaService = new MockAttemptService(orchestrator, papers, attempts, answers, llm,
            knowledge, quota);

    @BeforeEach
    void initQueryMetadata() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, MockAttempt.class);
        TableInfoHelper.initTableInfo(assistant, MockAttemptAnswer.class);
    }

    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.clear();
    }

    @Test
    void gradesObjectiveAnswersAndCountsOmissionsAsWrongWithoutUsingModel() {
        givenPaper(question(1, List.of("A", "B"), "B. 传输层"),
                question(2, List.of("A", "B"), "AB"),
                question(3, List.of("A", "B"), "A"),
                question(4, List.of("A", "B"), "A"));
        stubSavedId();

        var result = service.submit(RUN_ID, USER_ID, BLANK_ID, List.of(
                new SubmittedAnswer(1, "b"), new SubmittedAnswer(2, "bAa"),
                new SubmittedAnswer(3, "B")));

        assertThat(result.attemptId()).isEqualTo(20L);
        assertThat(result.total()).isEqualTo(4);
        assertThat(result.correct()).isEqualTo(2);
        assertThat(result.accuracy()).isEqualTo(0.5);
        assertThat(result.questions()).extracting(MockAttemptService.QuestionDiagnosis::correct)
                .containsExactly(true, true, false, false);
        assertThat(result.questions().get(3).reasoning()).contains("未作答");
        verifyNoInteractions(llm);

        var attempt = ArgumentCaptor.forClass(MockAttempt.class);
        verify(attempts).insert(attempt.capture());
        assertThat(attempt.getValue().getRunId()).isEqualTo(RUN_ID);
        assertThat(attempt.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(attempt.getValue().getPaperId()).isEqualTo(BLANK_ID);
        assertThat(attempt.getValue().getAnswerPaperId()).isEqualTo(ANSWER_ID);
        assertThat(attempt.getValue().getCreatedAt()).isEqualTo(result.createdAt());
        var rows = ArgumentCaptor.forClass(MockAttemptAnswer.class);
        verify(answers, times(4)).insert(rows.capture());
        assertThat(rows.getAllValues()).extracting(MockAttemptAnswer::getAnswerText)
                .containsExactly("b", "bAa", "B", null);
        assertThat(rows.getAllValues()).extracting(MockAttemptAnswer::getAttemptId).containsOnly(20L);
    }

    @Test
    void gradesAllSubjectiveAnswersTogetherAndUsesModelResultsByQuestionNumber() {
        givenPaper(question(1, List.of("A", "B"), "B"), question(2, null, "参考结论二"),
                question(3, List.of("A", "B"), "参考结论三"), question(4, null, "参考结论四"));
        stubSavedId();
        when(llm.complete(any())).thenReturn("""
                {"results":[
                  {"questionNo":3,"correct":false,"reason":"结论相反"},
                  {"questionNo":2,"correct":true,"reason":"结论一致"}
                ]}
                """);

        var result = service.submit(RUN_ID, USER_ID, BLANK_ID, List.of(
                new SubmittedAnswer(1, "B"), new SubmittedAnswer(2, "学生答案二"),
                new SubmittedAnswer(3, "学生答案三")));

        assertThat(result.correct()).isEqualTo(2);
        assertThat(result.questions().get(1).reasoning()).isEqualTo("结论一致");
        assertThat(result.questions().get(2).reasoning()).isEqualTo("结论相反");
        assertThat(result.questions().get(3).reasoning()).isEqualTo("未作答");
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).complete(prompt.capture());
        assertThat(prompt.getValue()).contains("题干二", "题干三", "参考结论二", "参考结论三",
                "步骤二", "步骤三", "学生答案二", "学生答案三", "[\"A\",\"B\"]").doesNotContain("题干一", "题干四");
    }

    @Test
    void rejectsOutOfPaperAnswersBeforeModelGradingAndWrites() {
        givenPaper(question(1, null, "参考结论"));

        assertThatThrownBy(() -> service.submit(RUN_ID, USER_ID, BLANK_ID, List.of(
                new SubmittedAnswer(1, "学生作答"), new SubmittedAnswer(2, "卷外作答"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("作答包含卷外题号");

        verifyNoInteractions(llm, attempts, answers, knowledge);
    }

    @Test
    void subjectiveGradingAdmitsDailyQuotaAndPropagatesOwnKeyContext() {
        givenPaper(question(2, null, "参考结论二"));
        stubSavedId();
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(4, true));
        when(llm.complete(any())).thenAnswer(invocation -> {
            assertThat(UserContext.current()).isEqualTo(USER_ID);
            assertThat(UserContext.requiresOwnKey()).isTrue();
            return """
                    {"results":[{"questionNo":2,"correct":true,"reason":"结论一致"}]}
                    """;
        });
        UserContext.set(USER_ID);
        try {
            var result = quotaService.submit(RUN_ID, USER_ID, BLANK_ID,
                    List.of(new SubmittedAnswer(2, "学生答案二")));
            assertThat(result.correct()).isEqualTo(1);
            assertThat(UserContext.current()).isEqualTo(USER_ID);
            assertThat(UserContext.requiresOwnKey()).isFalse();
        } finally {
            UserContext.clear();
        }

        verify(quota).admit(USER_ID);
    }

    @Test
    void subjectiveGradingUsesSharedModelWhenAdmissionDoesNotRequireOwnKey() {
        givenPaper(question(2, null, "参考结论二"));
        stubSavedId();
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(19, false));
        when(llm.complete(any())).thenAnswer(invocation -> {
            assertThat(UserContext.current()).isEqualTo(USER_ID);
            assertThat(UserContext.requiresOwnKey()).isFalse();
            return """
                    {"results":[{"questionNo":2,"correct":false,"reason":"结论相反"}]}
                    """;
        });
        UserContext.set(USER_ID);
        try {
            quotaService.submit(RUN_ID, USER_ID, BLANK_ID, List.of(new SubmittedAnswer(2, "学生答案二")));
        } finally {
            UserContext.clear();
        }

        verify(quota).admit(USER_ID);
    }

    @Test
    void rejectsSubjectiveGradingBeforeModelCallWhenDailyQuotaIsExhausted() {
        givenPaper(question(1, List.of("A", "B"), "B"), question(2, null, "参考结论二"));
        var rejection = new QuotaExhaustedException();
        when(quota.admit(USER_ID)).thenThrow(rejection);

        assertThatThrownBy(() -> quotaService.submit(RUN_ID, USER_ID, BLANK_ID,
                List.of(new SubmittedAnswer(1, "B"), new SubmittedAnswer(2, "学生答案二"))))
                .isSameAs(rejection);

        verify(quota).admit(USER_ID);
        verifyNoInteractions(llm, attempts, answers, knowledge);
    }

    @Test
    void objectiveOnlyGradingDoesNotConsumeDailyQuota() {
        givenPaper(question(1, List.of("A", "B"), "B"));
        stubSavedId();

        quotaService.submit(RUN_ID, USER_ID, BLANK_ID, List.of(new SubmittedAnswer(1, "B")));

        verifyNoInteractions(quota, llm);
    }

    @Test
    void invalidatesKnowledgeAfterTheAnswersHaveBeenCommitted() {
        givenPaper(question(1, List.of("A", "B"), "A"));
        stubSavedId();
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        service.submit(RUN_ID, USER_ID, BLANK_ID, List.of(new SubmittedAnswer(1, "B")));

        verifyNoInteractions(knowledge);
        var synchronizations = TransactionSynchronizationManager.getSynchronizations();
        assertThat(synchronizations).hasSize(1);
        synchronizations.forEach(TransactionSynchronization::afterCommit);
        var order = inOrder(attempts, answers, knowledge);
        order.verify(attempts).insert(any(MockAttempt.class));
        order.verify(answers).insert(any(MockAttemptAnswer.class));
        order.verify(knowledge).invalidate(USER_ID);
    }

    @Test
    void leavesKnowledgeCachedWhenAnOuterTransactionRollsBack() {
        givenPaper(question(1, List.of("A", "B"), "A"));
        stubSavedId();
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        service.submit(RUN_ID, USER_ID, BLANK_ID, List.of(new SubmittedAnswer(1, "B")));

        TransactionSynchronizationManager.getSynchronizations().forEach(synchronization ->
                synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        verifyNoInteractions(knowledge);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"results\":[{\"questionNo\":2,\"correct\":true,\"reason\":\"正确\"}]}",
            "{\"results\":[{\"correct\":true,\"reason\":\"正确\"}]}",
            "{\"results\":[{\"questionNo\":2,\"correct\":\"true\",\"reason\":\"正确\"}]}",
            "{\"results\":[{\"questionNo\":2,\"correct\":true,\"reason\":1}]}",
            "{\"results\":[{\"questionNo\":\"2\",\"correct\":true,\"reason\":\"正确\"}]}"
    })
    void rejectsIncompleteOrMistypedModelResponsesBeforeSaving(String response) {
        givenPaper(question(1, List.of("A", "B"), "A"), question(2, null, "参考结论二"),
                question(3, null, "参考结论三"));
        when(llm.complete(any())).thenReturn(response);

        assertThatThrownBy(() -> service.submit(RUN_ID, USER_ID, BLANK_ID, List.of(
                new SubmittedAnswer(1, "A"), new SubmittedAnswer(2, "学生答案二"), new SubmittedAnswer(3, "学生答案三"))))
                .isInstanceOf(IllegalStateException.class).hasMessage("自动判分失败，请重试");
        verifyNoInteractions(attempts, answers, knowledge);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "invalid JSON",
            "{\"results\":[{\"questionNo\":2,\"correct\":true,\"reason\":\"正确\"}]} {}",
            "{\"results\":[{\"questionNo\":2,\"correct\":true,\"correct\":false,\"reason\":\"正确\"}]}",
            "{\"results\":[{\"questionNo\":2,\"correct\":true,\"reason\":\"  \"}]}"
    })
    void rejectsMalformedModelResponsesWithoutRetryOrWrites(String response) {
        givenPaper(question(2, null, "参考结论二"));
        when(llm.complete(any())).thenReturn(response);

        assertThatThrownBy(() -> service.submit(RUN_ID, USER_ID, BLANK_ID,
                List.of(new SubmittedAnswer(2, "学生答案二"))))
                .isInstanceOf(IllegalStateException.class).hasMessage("自动判分失败，请重试");
        verify(llm).complete(any());
        verifyNoInteractions(attempts, answers, knowledge);
    }

    @Test
    void aggregatesWeakAndFrequentPointsInAccuracyAndWrongCountOrder() {
        MockAttempt attempt = attempt(20L);
        var result = MockAttemptService.diagnose(attempt, List.of(
                answer(1, "DNS", false), answer(2, "TCP", false), answer(3, "TCP", false),
                answer(4, "HTTP", true), answer(5, "HTTP", false), answer(6, "TLS", true),
                answer(7, null, true)));

        assertThat(result.accuracy()).isEqualTo(3.0 / 7);
        assertThat(result.points()).containsExactly(
                new MockAttemptService.PointDiagnosis("TCP", 2, 2, 0.0, true, true),
                new MockAttemptService.PointDiagnosis("DNS", 1, 1, 0.0, true, false),
                new MockAttemptService.PointDiagnosis("HTTP", 2, 1, 0.5, true, true),
                new MockAttemptService.PointDiagnosis("TLS", 1, 0, 1.0, false, false));
        assertThat(result.questions().get(6).pointName()).isNull();
    }

    @Test
    void latestQueriesForHighestAttemptIdInRunAndUsesOnlyItsAnswers() {
        when(attempts.selectOne(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<MockAttempt> query = invocation.getArgument(0);
            assertThat(query.getSqlSegment()).contains("run_id =", "user_id =", "ORDER BY id DESC", "LIMIT 1");
            assertThat(query.getParamNameValuePairs().values()).containsExactlyInAnyOrder(RUN_ID, USER_ID);
            return attempt(20L);
        });
        when(answers.selectList(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<MockAttemptAnswer> query = invocation.getArgument(0);
            assertThat(query.getSqlSegment()).contains("attempt_id =", "ORDER BY question_no ASC");
            assertThat(query.getParamNameValuePairs().values()).containsExactly(20L);
            return List.of(answer(1, "TCP", true));
        });

        var result = service.latest(RUN_ID, USER_ID);

        assertThat(result.attemptId()).isEqualTo(20L);
        assertThat(result.createdAt()).isEqualTo(LocalDateTime.of(2026, 11, 28, 12, 0));
        assertThat(result.total()).isEqualTo(1);
        assertThat(result.correct()).isEqualTo(1);
        verify(orchestrator).requireOwnedRun(RUN_ID, USER_ID);
    }

    @Test
    void findsAnExactHistoricalAttemptInTheOwnedRun() {
        givenOwnedRun();
        when(attempts.selectOne(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<MockAttempt> query = invocation.getArgument(0);
            assertThat(query.getSqlSegment()).contains("id =", "run_id =", "user_id =").doesNotContain("ORDER BY");
            assertThat(query.getParamNameValuePairs().values()).containsExactlyInAnyOrder(15L, RUN_ID, USER_ID);
            return attempt(15L);
        });
        when(answers.selectList(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<MockAttemptAnswer> query = invocation.getArgument(0);
            assertThat(query.getSqlSegment()).contains("attempt_id =");
            assertThat(query.getParamNameValuePairs().values()).containsExactly(15L);
            return List.of(answer(1, "TCP", false));
        });

        var result = service.get("RUN-1", USER_ID, 15L);

        assertThat(result.attemptId()).isEqualTo(15L);
        assertThat(result.correct()).isZero();
    }

    @Test
    void returnsNotFoundWhenExactAttemptIsOutsideTheRunOrUser() {
        givenOwnedRun();

        assertThatThrownBy(() -> service.get("RUN-1", USER_ID, 15L))
                .isInstanceOf(MaterialNotFoundException.class).hasMessage("作答记录不存在");

        verifyNoInteractions(answers);
    }

    @Test
    void checksOwnershipBeforeReadingPapersOrAttempts() {
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenThrow(new MaterialNotFoundException("运行不存在"));

        assertThatThrownBy(() -> service.submit(RUN_ID, USER_ID, BLANK_ID, List.of()))
                .isInstanceOf(MaterialNotFoundException.class);
        assertThatThrownBy(() -> service.latest(RUN_ID, USER_ID)).isInstanceOf(MaterialNotFoundException.class);
        assertThatThrownBy(() -> service.get(RUN_ID, USER_ID, 20L)).isInstanceOf(MaterialNotFoundException.class);
        verifyNoInteractions(papers, attempts, answers, llm, knowledge);
    }

    private void givenOwnedRun() {
        HarnessRun run = new HarnessRun();
        run.setRunId(RUN_ID);
        when(orchestrator.requireOwnedRun("RUN-1", USER_ID)).thenReturn(run);
    }

    private void givenPaper(PaperService.QuestionView... questions) {
        when(papers.answerForBlank(RUN_ID, BLANK_ID))
                .thenReturn(new PaperService.PaperView(ANSWER_ID, null, "ANSWER", List.of(questions)));
    }

    private void stubSavedId() {
        when(attempts.insert(any(MockAttempt.class))).thenAnswer(invocation -> {
            invocation.<MockAttempt>getArgument(0).setId(20L);
            return 1;
        });
    }

    private static PaperService.QuestionView question(int number, List<String> options, String reference) {
        String label = List.of("一", "二", "三", "四").get(number - 1);
        return new PaperService.QuestionView(number, "模拟题", "题干" + label, options, reference, "步骤" + label,
                Map.of("pointName", "TCP"));
    }

    private static MockAttempt attempt(long id) {
        MockAttempt attempt = new MockAttempt();
        attempt.setId(id);
        attempt.setCreatedAt(LocalDateTime.of(2026, 11, 28, 12, 0));
        return attempt;
    }

    private static MockAttemptAnswer answer(int no, String point, boolean correct) {
        MockAttemptAnswer answer = new MockAttemptAnswer();
        answer.setQuestionNo(no);
        answer.setPointName(point);
        answer.setCorrect(correct);
        return answer;
    }
}
