package com.sujistudy.assistant;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PointSupplement;
import com.sujistudy.harness.PlannerAgent;
import com.sujistudy.harness.PlannerAgent.ReorganizedItem;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PointSupplementMapper;
import com.sujistudy.service.PackService;
import com.sujistudy.supplement.SupplementMode;
import com.sujistudy.supplement.SupplementService;
import com.sujistudy.supplement.SupplementView;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.sujistudy.knowledge.KnowledgeStateService;
import com.sujistudy.knowledge.KnowledgeView;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.rag.Chunk;
import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import com.sujistudy.rag.ChunkRetriever;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.MockAttemptService;
import com.sujistudy.service.MockAttemptService.Diagnosis;
import com.sujistudy.service.MockAttemptService.QuestionDiagnosis;
import com.sujistudy.service.MockAttemptService.SubmittedAnswer;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.PaperService;
import com.sujistudy.service.PaperService.PaperPair;
import com.sujistudy.service.PaperService.PaperView;
import com.sujistudy.service.QuotaExhaustedException;
import com.sujistudy.service.QuotaService;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class AssistantToolsTest {
    private static final String GENERATE = "generate_mock_paper";
    private static final String GRADE = "grade_mock_attempt";
    private static final String SEARCH = "search_material_evidence";
    private static final String WEAK = "get_weak_points";
    private static final String REORGANIZE = "reorganize_note_outline";
    private static final String SUPPLEMENT = "supplement_uncertain_points";
    private static final String RUN_ID = "run-1";
    private static final long USER_ID = 7L;
    private static final String VALID_SUBMISSION = """
            {"paperId":12,"answers":[{"questionNo":1,"answer":"学生作答"}]}
            """;

    private final HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
    private final PaperService papers = mock(PaperService.class);
    private final MockAttemptService attempts = mock(MockAttemptService.class);
    private final OperationGuardService guard = mock(OperationGuardService.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final RedisLock lock = mock(RedisLock.class);
    private final RedisLock.Lease lease = mock(RedisLock.Lease.class);
    private final ChunkRetriever retriever = mock(ChunkRetriever.class);
    private final KnowledgeStateService knowledge = mock(KnowledgeStateService.class);
    private final AssistantTools tools = new AssistantTools(orchestrator, papers, attempts, guard, quota, models, lock,
            retriever, knowledge);

    @BeforeEach
    void setUser() {
        UserContext.set(USER_ID);
    }

    @AfterEach
    void clearUser() {
        UserContext.clear();
    }

    @Test
    void registersGuardedWritesAndReadOnlyEvidenceTools() {
        assertThat(tools.specifications()).extracting(ToolSpecification::name)
                .containsExactly(GENERATE, GRADE, SEARCH, WEAK, REORGANIZE, SUPPLEMENT);
        assertThat(tools.specifications().get(1).parameters().required()).containsExactly("paperId", "answers");
        assertThat(tools.permission(GENERATE)).isEqualTo(AssistantTools.ToolPermission.GUARDED_WRITE);
        assertThat(tools.permission(GRADE)).isEqualTo(AssistantTools.ToolPermission.GUARDED_WRITE);
        assertThat(tools.permission(SEARCH)).isEqualTo(AssistantTools.ToolPermission.READ_ONLY);
        assertThat(tools.permission(WEAK)).isEqualTo(AssistantTools.ToolPermission.READ_ONLY);
        assertThat(tools.permission(REORGANIZE)).isEqualTo(AssistantTools.ToolPermission.GUARDED_WRITE);
        assertThat(tools.permission(SUPPLEMENT)).isEqualTo(AssistantTools.ToolPermission.GUARDED_WRITE);
        assertThat(tools.readOnlyTools()).extracting(tool -> tool.specification().name())
                .containsExactly(SEARCH, WEAK);
        assertThat(tools.isReadOnly(GENERATE)).isFalse();
        assertThat(tools.isReadOnly(REORGANIZE)).isFalse();
        assertThat(tools.isReadOnly(SUPPLEMENT)).isFalse();
        assertThat(tools.isReadOnly(SEARCH)).isTrue();
    }

    @Test
    void reorganizesOwnedNoteOutlineUsingExistingServices() {
        PackService packService = mock(PackService.class);
        PlannerAgent plannerAgent = mock(PlannerAgent.class);
        SupplementService supplementService = mock(SupplementService.class);
        PointSupplementMapper supplementMapper = mock(PointSupplementMapper.class);
        tools.setNoteEditDependencies(packService, plannerAgent, supplementService, supplementMapper);

        HarnessRun run = new HarnessRun();
        run.setRunId(RUN_ID);
        run.setStatus("DONE");
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenReturn(run);
        var items = List.of(new ReorganizedItem(1L, "第一章", "TCP", "细节"));
        when(packService.listReorganizeItems(RUN_ID)).thenReturn(items);
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(10, false));
        when(models.withCurrent(eq(false), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(plannerAgent.reorganizeIndexedPoints(items)).thenReturn(items);

        var event = tools.execute("call-reorg", REORGANIZE, "{}", RUN_ID);
        assertThat(event.status()).isEqualTo("completed");
        assertThat(event.runId()).isEqualTo(RUN_ID);
        assertThat(event.summary()).contains("1 个考点");
        verify(packService).applyReorganizedPoints(RUN_ID, items);
    }

    @Test
    void supplementsPendingConfirmPointsSkippingExistingAndReportingRemaining() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Pack.class);
        TableInfoHelper.initTableInfo(assistant, PackPoint.class);
        TableInfoHelper.initTableInfo(assistant, PointSupplement.class);
        PackMapper packMapper = mock(PackMapper.class);
        PackPointMapper packPointMapper = mock(PackPointMapper.class);
        PackService packService = mock(PackService.class);
        PlannerAgent plannerAgent = mock(PlannerAgent.class);
        SupplementService supplementService = mock(SupplementService.class);
        PointSupplementMapper supplementMapper = mock(PointSupplementMapper.class);
        tools.setPackMappers(packMapper, packPointMapper);
        tools.setNoteEditDependencies(packService, plannerAgent, supplementService, supplementMapper);

        HarnessRun run = new HarnessRun();
        run.setRunId(RUN_ID);
        run.setStatus("DONE");
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenReturn(run);

        Pack pack = new Pack();
        pack.setId(9L);
        pack.setRunId(RUN_ID);
        when(packMapper.selectOne(any())).thenReturn(pack);

        PackPoint p1 = new PackPoint();
        p1.setId(101L);
        p1.setPointName("已补考点");
        p1.setStatus("PENDING_CONFIRM");
        PackPoint p2 = new PackPoint();
        p2.setId(102L);
        p2.setPointName("停止等待协议");
        p2.setStatus("PENDING_CONFIRM");
        PackPoint p3 = new PackPoint();
        p3.setId(103L);
        p3.setPointName("选择拒绝重传");
        p3.setStatus("PENDING_CONFIRM");
        when(packPointMapper.selectList(any())).thenReturn(List.of(p1, p2, p3));

        PointSupplement existing = new PointSupplement();
        existing.setPointId(101L);
        when(supplementMapper.selectList(any())).thenReturn(List.of(existing));
        when(supplementService.create(RUN_ID, 102L, USER_ID, SupplementMode.MODEL_KNOWLEDGE))
                .thenReturn(mock(SupplementView.class));

        var event = tools.execute("call-sup", SUPPLEMENT, "{\"limit\":1}", RUN_ID);
        assertThat(event.status()).isEqualTo("completed");
        assertThat(event.runId()).isEqualTo(RUN_ID);
        assertThat(event.summary())
                .contains("1 个待确定考点新增 AI 补充卡片")
                .contains("跳过 1 个已有补充卡片")
                .contains("尚余 1 个")
                .contains("停止等待协议");
        verify(supplementService).create(RUN_ID, 102L, USER_ID, SupplementMode.MODEL_KNOWLEDGE);
        verifyNoMoreInteractions(supplementService);
    }

    @Test
    void rejectsArbitraryToolsAndMissingUserBeforeAnyAccess() {
        var unknown = tools.execute("unknown", "other_tool", "{}", RUN_ID);
        UserContext.clear();
        var anonymous = tools.execute("anonymous", GENERATE, "{}", RUN_ID);

        assertThat(unknown.status()).isEqualTo("failed");
        assertThat(anonymous.status()).isEqualTo("failed");
        verifyNoInteractions(orchestrator, papers, attempts, guard, quota, models, lock, retriever, knowledge);
    }

    @Test
    void rejectsAnonymousReadOnlyToolsBeforeAnyAccess() {
        UserContext.clear();

        var search = tools.execute("search", SEARCH, "{\"query\":\"TCP\"}", RUN_ID);
        var weak = tools.execute("weak", WEAK, "{}", null);

        assertThat(search.status()).isEqualTo("failed");
        assertThat(weak.status()).isEqualTo("failed");
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @Test
    void searchesOwnedMaterialEvidenceWithoutWriteSideEffects() {
        var run = new HarnessRun();
        run.setRunId(RUN_ID);
        run.setUserId(USER_ID);
        run.setMaterialIds("31,32");
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenReturn(run);
        when(retriever.retrieve("三次握手", List.of(31L, 32L))).thenReturn(List.of(
                new Chunk(UUID.randomUUID(), 31L, ChunkType.BLOCK, 1L, "发送方先发送 SYN。",
                        new Locator(4, null, 1, null, null)),
                new Chunk(UUID.randomUUID(), 99L, ChunkType.BLOCK, 2L, "越界材料内容", null),
                new Chunk(UUID.randomUUID(), 32L, ChunkType.SEGMENT, 3L, "三次握手开始。",
                        new Locator(null, null, null, 0L, 1200L))));

        var result = tools.execute("call", SEARCH, "{\"runId\":\"run-1\",\"query\":\"三次握手\"}", null);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.runId()).isEqualTo(RUN_ID);
        assertThat(result.summary())
                .contains("检索到 2 条材料证据", "材料 31", "page=4", "block=1", "发送方先发送 SYN",
                        "材料 32", "startMs=0", "endMs=1200", "三次握手开始")
                .doesNotContain("越界材料内容");
        verify(orchestrator).requireOwnedRun(RUN_ID, USER_ID);
        verify(retriever).retrieve("三次握手", List.of(31L, 32L));
        verifyNoMoreInteractions(orchestrator);
        verifyNoInteractions(papers, attempts, guard, quota, models, lock, knowledge);
    }

    @Test
    void usesTheBoundRunAndOwnershipCheckForEvidenceSearch() {
        var run = new HarnessRun();
        run.setRunId(RUN_ID);
        run.setUserId(USER_ID);
        run.setMaterialIds("31");
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenReturn(run);
        when(retriever.retrieve("三次握手", List.of(31L))).thenReturn(List.of());

        var result = tools.execute("call", SEARCH, "{\"query\":\"三次握手\"}", RUN_ID);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.summary()).isEqualTo("未在关联材料或复习笔记考点中检索到相关证据。");
        verify(orchestrator).requireOwnedRun(RUN_ID, USER_ID);
        verify(retriever).retrieve("三次握手", List.of(31L));
        verifyNoInteractions(papers, attempts, guard, quota, models, lock, knowledge);
    }

    @Test
    void rejectsForeignRunsAndInvalidArgumentsForReadOnlyTools() {
        when(orchestrator.requireOwnedRun("foreign", USER_ID))
                .thenThrow(new MaterialNotFoundException("fixture restricted run details"));

        var evidence = tools.execute("call", SEARCH, "{\"runId\":\"foreign\",\"query\":\"TCP\"}", null);
        var weak = tools.execute("call", WEAK, "{\"runId\":\"foreign\"}", null);
        var invalidQuery = tools.execute("call", SEARCH, "{\"query\":\"  \"}", RUN_ID);
        var invalidLimit = tools.execute("call", SEARCH, "{\"query\":\"TCP\",\"limit\":9}", RUN_ID);
        var weakLimit = tools.execute("call", WEAK, "{\"limit\":11}", null);
        var mismatchedWeakRun = tools.execute("call", WEAK, "{\"runId\":\"run-2\",\"limit\":2}", RUN_ID);

        assertThat(evidence.status()).isEqualTo("failed");
        assertThat(weak.status()).isEqualTo("failed");
        assertThat(evidence.summary()).doesNotContain("fixture restricted run details");
        assertThat(weak.summary()).doesNotContain("fixture restricted run details");
        assertThat(invalidQuery.status()).isEqualTo("failed");
        assertThat(invalidLimit.status()).isEqualTo("failed");
        assertThat(weakLimit.status()).isEqualTo("failed");
        assertThat(mismatchedWeakRun.status()).isEqualTo("failed");
        verifyNoInteractions(retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @Test
    void returnsOwnedWeakPointsOverallWithoutWriteSideEffects() {
        when(knowledge.getKnowledge(USER_ID, null)).thenReturn(new KnowledgeView(30, 10, 6, 0.6, List.of(
                new KnowledgeView.WeakPoint("TCP 三次握手", 4, 3, 0.25,
                        java.time.LocalDateTime.of(2026, 12, 1, 12, 0)),
                new KnowledgeView.WeakPoint("滑动窗口", 2, 1, 0.5,
                        java.time.LocalDateTime.of(2026, 12, 1, 13, 0)))));

        var result = tools.execute("call", WEAK, "{\"limit\":1}", null);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.summary())
                .contains("最近 30 天共作答 10 题", "整体正确率 60%", "TCP 三次握手", "错 3/4")
                .doesNotContain("滑动窗口");
        verify(knowledge).getKnowledge(USER_ID, null);
        verifyNoInteractions(orchestrator, retriever, papers, attempts, guard, quota, models, lock);
    }

    @Test
    void filtersWeakPointsByTheOwnedRun() {
        var run = new HarnessRun();
        run.setRunId(RUN_ID);
        run.setUserId(USER_ID);
        when(orchestrator.requireOwnedRun("RUN-1", USER_ID)).thenReturn(run);
        when(knowledge.getKnowledge(USER_ID, RUN_ID)).thenReturn(new KnowledgeView(30, 2, 1, 0.5, List.of(
                new KnowledgeView.WeakPoint("TCP 三次握手", 1, 1, 0.0,
                        java.time.LocalDateTime.of(2026, 12, 1, 12, 0)))));

        var result = tools.execute("call", WEAK, "{\"runId\":\"RUN-1\"}", null);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.runId()).isEqualTo(RUN_ID);
        assertThat(result.summary()).contains("TCP 三次握手", "错 1/1");
        verify(orchestrator).requireOwnedRun("RUN-1", USER_ID);
        verify(knowledge).getKnowledge(USER_ID, RUN_ID);
        verifyNoInteractions(retriever, papers, attempts, guard, quota, models, lock);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]", "{} {}", "{\"questionCount\":1,\"questionCount\":2}",
            "{\"questionCount\":0}", "{\"questionCount\":21}", "{\"questionCount\":1.0}",
            "{\"questionCount\":\"2\"}", "{\"description\":null}", "{\"description\":\"  \"}",
            "{\"runId\":\"../run-2\"}", "{\"runId\":\"run-2\"}", "{\"userId\":8}"
    })
    void rejectsMalformedOrUnscopedGenerationArguments(String arguments) {
        assertThat(tools.execute("call", GENERATE, arguments, RUN_ID).status()).isEqualTo("failed");

        verifyNoInteractions(orchestrator, papers, quota, models, lock);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"answers\":[{\"questionNo\":1,\"answer\":\"A\"}]}",
            "{\"paperId\":\"12\",\"answers\":[{\"questionNo\":1,\"answer\":\"A\"}]}",
            "{\"paperId\":9223372036854775808,\"answers\":[{\"questionNo\":1,\"answer\":\"A\"}]}",
            "{\"paperId\":12,\"answers\":[]}",
            "{\"paperId\":12,\"answers\":[null]}",
            "{\"paperId\":12,\"answers\":[{\"questionNo\":0,\"answer\":\"A\"}]}",
            "{\"paperId\":12,\"answers\":[{\"questionNo\":1,\"answer\":\" \"}]}",
            "{\"paperId\":12,\"answers\":[{\"questionNo\":1,\"answer\":true}]}",
            "{\"paperId\":12,\"answers\":[{\"questionNo\":1,\"answer\":\"A\",\"correct\":true}]}",
            "{\"paperId\":12,\"answers\":[{\"questionNo\":1,\"answer\":\"A\",\"answer\":\"B\"}]}",
            "{\"paperId\":12,\"answers\":[{\"questionNo\":1,\"answer\":\"A\"},{\"questionNo\":1,\"answer\":\"B\"}]}"
    })
    void rejectsMalformedSubmissionsBeforeRateLimitOrWrites(String arguments) {
        assertThat(tools.execute("call", GRADE, arguments, RUN_ID).status()).isEqualTo("failed");

        verifyNoInteractions(orchestrator, guard, attempts);
    }

    @Test
    void requiresAnExplicitRunInAnUnboundConversation() {
        assertThat(tools.execute("generate", GENERATE, "{}", null).status()).isEqualTo("failed");
        assertThat(tools.execute("grade", GRADE, VALID_SUBMISSION, null).status()).isEqualTo("failed");

        verifyNoInteractions(orchestrator, papers, quota, models, lock, guard, attempts);
    }

    @Test
    void rejectsAnotherUsersRunWithoutChargingOrGrading() {
        when(orchestrator.requireOwnedRun("foreign", USER_ID))
                .thenThrow(new MaterialNotFoundException("fixture restricted run details"));
        var generation = tools.execute("generate", GENERATE, "{\"runId\":\"foreign\"}", null);
        var grading = tools.execute("grade", GRADE, VALID_SUBMISSION, "foreign");

        assertThat(generation.status()).isEqualTo("failed");
        assertThat(grading.status()).isEqualTo("failed");
        assertThat(grading.runId()).isNull();
        assertThat(grading.summary()).doesNotContain("fixture restricted run details");
        verifyNoInteractions(papers, quota, models, lock, guard, attempts);
    }

    @Test
    void generatesRequestedQuestionCountWithOwnershipLockAndOwnKeyAdmission() {
        givenRun("RUN-1", "DONE");
        when(lock.tryAcquire(RUN_ID)).thenReturn(Optional.of(lease));
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(0, true));
        when(models.withCurrent(eq(true), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        when(papers.generate(RUN_ID, "只考 TCP", 2)).thenReturn(paperPair());

        var result = tools.execute("paper", GENERATE,
                "{\"runId\":\"RUN-1\",\"description\":\"只考 TCP\",\"questionCount\":2}", null);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.runId()).isEqualTo(RUN_ID);
        assertThat(result.paperId()).isEqualTo(12L);
        assertThat(result.summary()).contains("2 道");
        var calls = inOrder(orchestrator, lock, quota, models, papers, lease);
        calls.verify(orchestrator).requireOwnedRun("RUN-1", USER_ID);
        calls.verify(lock).tryAcquire(RUN_ID);
        calls.verify(quota).admit(USER_ID);
        calls.verify(models).withCurrent(eq(true), any());
        calls.verify(papers).generate(RUN_ID, "只考 TCP", 2);
        calls.verify(lease).close();
    }

    @Test
    void rejectsGenerationForPendingOrLockedRunBeforeChargingQuota() {
        var run = givenRun(RUN_ID, "PENDING");
        assertThat(tools.execute("pending", GENERATE, "{}", RUN_ID).summary()).contains("尚未生成");
        verifyNoInteractions(lock);

        run.setStatus("DONE");
        when(lock.tryAcquire(RUN_ID)).thenReturn(Optional.empty());
        assertThat(tools.execute("locked", GENERATE, "{}", RUN_ID).summary()).contains("正在生成");
        verifyNoInteractions(quota, papers, models);
    }

    @Test
    void reportsQuotaExhaustionAndReleasesGenerationLock() {
        givenRun(RUN_ID, "DONE");
        when(lock.tryAcquire(RUN_ID)).thenReturn(Optional.of(lease));
        when(quota.admit(USER_ID)).thenThrow(new QuotaExhaustedException());

        var result = tools.execute("quota", GENERATE, "{}", RUN_ID);

        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.summary()).contains("额度已用完");
        assertThat(result.paperId()).isNull();
        verify(lease).close();
        verifyNoInteractions(models, papers);
    }

    @Test
    void hidesRawModelFailureAndReleasesGenerationLock() {
        givenRun(RUN_ID, "DONE");
        when(lock.tryAcquire(RUN_ID)).thenReturn(Optional.of(lease));
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(5, false));
        when(models.withCurrent(eq(false), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        when(papers.generate(RUN_ID, null, PaperService.DEFAULT_QUESTION_COUNT))
                .thenThrow(new IllegalStateException("fixture private provider output"));

        var result = tools.execute("paper", GENERATE, "{}", RUN_ID);

        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.summary()).isEqualTo("模拟卷生成失败，请稍后重试。");
        verify(lease).close();
    }

    @Test
    void gradesSubmittedAnswersWithCurrentUserAndReturnsTheExactResultLink() {
        givenRun(RUN_ID, "DONE");
        List<SubmittedAnswer> submitted = List.of(new SubmittedAnswer(1, "学生作答"), new SubmittedAnswer(2, "B"));
        when(attempts.submit(RUN_ID, USER_ID, 12L, submitted)).thenReturn(new Diagnosis(
                35L, null, 3, 1, 1.0 / 3,
                List.of(new QuestionDiagnosis(1, "考点一", true, "正确"),
                        new QuestionDiagnosis(2, "考点二", false, "不应回传的标准答案"),
                        new QuestionDiagnosis(3, "考点三", false, "未作答")), List.of()));

        var result = tools.execute("grade", GRADE, """
                {"paperId":12,"answers":[{"questionNo":1,"answer":"学生作答"},{"questionNo":2,"answer":"B"}]}
                """, RUN_ID);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.runId()).isEqualTo(RUN_ID);
        assertThat(result.paperId()).isEqualTo(12L);
        assertThat(result.attemptId()).isEqualTo(35L);
        assertThat(result.summary()).contains("1/3", "答错 1 题", "未作答 1 题", "第 2、3 题的解析")
                .doesNotContain("标准答案");
        var calls = inOrder(orchestrator, guard, attempts);
        calls.verify(orchestrator).requireOwnedRun(RUN_ID, USER_ID);
        calls.verify(guard).requireMockAttempt(USER_ID);
        calls.verify(attempts).submit(RUN_ID, USER_ID, 12L, submitted);
        verifyNoInteractions(quota, lock, models, papers);
    }

    @Test
    void enforcesGradingRateLimitBeforeSubmission() {
        givenRun(RUN_ID, "DONE");
        doThrow(mock(OperationGuardService.LimitExceededException.class)).when(guard).requireMockAttempt(USER_ID);

        var result = tools.execute("grade", GRADE, VALID_SUBMISSION, RUN_ID);

        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.summary()).contains("过于频繁");
        verifyNoInteractions(attempts);
    }

    @Test
    void searchEvidenceReturnsMatchingPackPointsEvenWhenMaterialChunksAreEmpty() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, Pack.class);
        TableInfoHelper.initTableInfo(assistant, PackPoint.class);
        var packMapper = mock(com.sujistudy.mapper.PackMapper.class);
        var pointMapper = mock(com.sujistudy.mapper.PackPointMapper.class);
        var pack = new com.sujistudy.entity.Pack();
        pack.setId(3L);
        pack.setRunId(RUN_ID);
        var point = new com.sujistudy.entity.PackPoint();
        point.setId(36L);
        point.setPackId(3L);
        point.setSection("数据链路层流量控制协议");
        point.setPointName("停止等待协议机制");
        point.setConclusion("每发送一帧就等待确认。");
        point.setOrderIndex(1);
        when(packMapper.selectOne(any())).thenReturn(pack);
        when(pointMapper.selectList(any())).thenReturn(List.of(point));
        var run = givenRun(RUN_ID, "DONE");
        run.setMaterialIds("94");
        when(retriever.retrieve("数据链路层 考点", List.of(94L))).thenReturn(List.of());
        tools.setPackMappers(packMapper, pointMapper);

        var result = tools.execute("search-pack", SEARCH, "{\"query\":\"数据链路层 考点\"}", RUN_ID);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.summary())
                .contains("pointId=36")
                .contains("数据链路层流量控制协议")
                .contains("停止等待协议机制");
    }

    @Test
    void searchEvidenceDefaultsToLatestNoteWhenRunIdOmittedInGeneralSession() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, Pack.class);
        TableInfoHelper.initTableInfo(assistant, PackPoint.class);
        var packMapper = mock(com.sujistudy.mapper.PackMapper.class);
        var pointMapper = mock(com.sujistudy.mapper.PackPointMapper.class);
        var pack = new Pack();
        pack.setId(3L);
        pack.setRunId(RUN_ID);
        var point = new PackPoint();
        point.setId(36L);
        point.setPackId(3L);
        point.setSection("数据链路层");
        point.setPointName("停止等待协议机制");
        point.setConclusion("每发送一帧等待确认。");
        point.setOrderIndex(1);
        when(packMapper.selectList(any())).thenReturn(List.of(pack));
        when(packMapper.selectOne(any())).thenReturn(pack);
        when(pointMapper.selectList(any())).thenReturn(List.of(point));
        var run = givenRun(RUN_ID, "DONE");
        run.setMaterialIds("94");
        when(retriever.retrieve("数据链路层", List.of(94L))).thenReturn(List.of());
        tools.setPackMappers(packMapper, pointMapper);

        var result = tools.execute("auto-latest", SEARCH, "{\"query\":\"数据链路层\",\"limit\":20}", null);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.runId()).isEqualTo(RUN_ID);
        assertThat(result.summary()).contains("停止等待协议机制");
    }

    @Test
    void rejectsForeignPapersAndSubjectiveGradingOverQuota() {
        givenRun(RUN_ID, "DONE");
        when(attempts.submit(RUN_ID, USER_ID, 12L, List.of(new SubmittedAnswer(1, "学生作答"))))
                .thenThrow(new MaterialNotFoundException("fixture restricted paper details"),
                        new QuotaExhaustedException());

        var foreign = tools.execute("foreign", GRADE, VALID_SUBMISSION, RUN_ID);
        var overQuota = tools.execute("quota", GRADE, VALID_SUBMISSION, RUN_ID);

        assertThat(foreign.status()).isEqualTo("failed");
        assertThat(foreign.paperId()).isNull();
        assertThat(foreign.summary()).doesNotContain("fixture restricted paper details");
        assertThat(overQuota.status()).isEqualTo("failed");
        assertThat(overQuota.summary()).contains("额度已用完");
    }

    private HarnessRun givenRun(String requestId, String status) {
        var run = new HarnessRun();
        run.setRunId(RUN_ID);
        run.setUserId(USER_ID);
        run.setStatus(status);
        when(orchestrator.requireOwnedRun(requestId, USER_ID)).thenReturn(run);
        return run;
    }

    private static PaperPair paperPair() {
        return new PaperPair(new PaperView(11L, null, "ANSWER", List.of()),
                new PaperView(12L, null, "BLANK", List.of()));
    }
}
