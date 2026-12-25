package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.controller.HarnessController;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.MockPaper;
import com.sujistudy.entity.MockQuestion;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackFlashcardProgress;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.Question;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MockPaperMapper;
import com.sujistudy.mapper.MockQuestionMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackFlashcardProgressMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.FlashcardProgressService.FlashcardProgressItem;
import com.sujistudy.service.FlashcardProgressService.FlashcardProgressList;
import com.sujistudy.service.FlashcardProgressService.FlashcardSaveResult;
import com.sujistudy.service.PaperService.VariantQuestionView;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.mapping.BoundSql;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FlashcardAndVariantTest {

    private static final long USER_ID = 7L;
    private static final String RUN_ID = "run-1";

    private final ObjectMapper json = new ObjectMapper();

    private PackFlashcardProgressMapper flashcardMapper;
    private PackMapper packMapper;
    private FlashcardProgressService flashcardService;

    private PackMapper paperPackMapper;
    private PackPointMapper packPointMapper;
    private PackEvidenceMapper packEvidenceMapper;
    private HarnessRunMapper harnessRunMapper;
    private QuestionMapper questionMapper;
    private MockPaperMapper mockPaperMapper;
    private MockQuestionMapper mockQuestionMapper;
    private LlmSupport llmSupport;
    private PaperService paperService;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(
                new MybatisConfiguration(), "flashcard-variant-test");
        for (Class<?> entity : List.of(Pack.class, PackPoint.class, PackEvidence.class, MockPaper.class,
                MockQuestion.class, HarnessRun.class, Question.class)) {
            TableInfoHelper.initTableInfo(assistant, entity);
        }
    }

    @BeforeEach
    void setUp() {
        flashcardMapper = mock(PackFlashcardProgressMapper.class);
        packMapper = mock(PackMapper.class);
        flashcardService = new FlashcardProgressService(flashcardMapper, packMapper);

        paperPackMapper = mock(PackMapper.class);
        packPointMapper = mock(PackPointMapper.class);
        packEvidenceMapper = mock(PackEvidenceMapper.class);
        harnessRunMapper = mock(HarnessRunMapper.class);
        questionMapper = mock(QuestionMapper.class);
        mockPaperMapper = mock(MockPaperMapper.class);
        mockQuestionMapper = mock(MockQuestionMapper.class);
        llmSupport = mock(LlmSupport.class);
        paperService = new PaperService(paperPackMapper, packPointMapper, packEvidenceMapper, harnessRunMapper,
                questionMapper, mockPaperMapper, mockQuestionMapper, llmSupport);
    }

    @AfterEach
    void clearUserContext() {
        UserContext.clear();
    }

    @Test
    void generatesSqliteAndMysqlUpsertSqlForFlashcardProgress() {
        assertUpsertSql("sqlite", """
                INSERT INTO pack_flashcard_progress (user_id, run_id, card_key, interval_tag, next_review_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(user_id, run_id, card_key) DO UPDATE SET
                    interval_tag = excluded.interval_tag,
                    next_review_at = excluded.next_review_at,
                    updated_at = CURRENT_TIMESTAMP
                """);
        assertUpsertSql("mysql", """
                INSERT INTO pack_flashcard_progress (user_id, run_id, card_key, interval_tag, next_review_at)
                VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    interval_tag = VALUES(interval_tag),
                    next_review_at = VALUES(next_review_at),
                    updated_at = CURRENT_TIMESTAMP
                """);
    }

    @Test
    void rejectsInvalidCardKeyAndIntervalTag() {
        assertThatThrownBy(() -> flashcardService.save(RUN_ID, USER_ID, " ", "TODAY"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flashcardService.save(RUN_ID, USER_ID, "k".repeat(97), "TODAY"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flashcardService.save(RUN_ID, USER_ID, "card-1", "TOMORROW"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flashcardService.save(RUN_ID, USER_ID, "card-1", null))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(packMapper, flashcardMapper);
    }

    @Test
    void rejectsSavingFlashcardProgressWithoutPack() {
        when(packMapper.selectOne(any())).thenReturn(null);

        assertThatThrownBy(() -> flashcardService.save(RUN_ID, USER_ID, "card-1", "TODAY"))
                .isInstanceOf(MaterialNotFoundException.class)
                .hasMessage("复习笔记不存在");
        verifyNoInteractions(flashcardMapper);
    }

    @Test
    void mapsIntervalTagsToTruncatedReviewDates() {
        for (String intervalTag : List.of("TODAY", "THREE_DAYS", "SEVEN_DAYS")) {
            PackFlashcardProgressMapper mapper = mock(PackFlashcardProgressMapper.class);
            PackMapper packs = mock(PackMapper.class);
            when(packs.selectOne(any())).thenReturn(pack(100L));
            FlashcardProgressService service = new FlashcardProgressService(mapper, packs);
            LocalDateTime before = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);

            service.save(RUN_ID, USER_ID, "card-1", intervalTag);

            LocalDateTime after = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
            ArgumentCaptor<LocalDateTime> nextCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
            verify(mapper).upsert(eq(USER_ID), eq(RUN_ID), eq("card-1"), eq(intervalTag), nextCaptor.capture());
            LocalDateTime nextReviewAt = nextCaptor.getValue();
            assertThat(nextReviewAt.getNano()).isZero();
            int days = switch (intervalTag) {
                case "TODAY" -> 0;
                case "THREE_DAYS" -> 3;
                default -> 7;
            };
            assertThat(nextReviewAt).isBetween(before.plusDays(days), after.plusDays(days));
        }
    }

    @Test
    void savesFlashcardProgressAndReturnsOrderedItems() {
        when(packMapper.selectOne(any())).thenReturn(pack(100L));
        PackFlashcardProgress saved = progressRow("card-1", "THREE_DAYS",
                LocalDateTime.of(2026, 12, 4, 10, 0, 0), LocalDateTime.of(2026, 12, 1, 10, 0, 0));
        PackFlashcardProgress other = progressRow("card-2", "TODAY",
                LocalDateTime.of(2026, 12, 1, 11, 0, 0), LocalDateTime.of(2026, 12, 1, 9, 0, 0));
        when(flashcardMapper.listByRun(USER_ID, RUN_ID)).thenReturn(List.of(saved, other));

        FlashcardSaveResult result = flashcardService.save(RUN_ID, USER_ID, "card-1", "THREE_DAYS");

        assertThat(result.runId()).isEqualTo(RUN_ID);
        assertThat(result.item()).isEqualTo(new FlashcardProgressItem("card-1", "THREE_DAYS",
                "2026-12-04T10:00:00", "2026-12-01T10:00:00"));
        assertThat(result.items()).containsExactly(
                new FlashcardProgressItem("card-1", "THREE_DAYS", "2026-12-04T10:00:00", "2026-12-01T10:00:00"),
                new FlashcardProgressItem("card-2", "TODAY", "2026-12-01T11:00:00", "2026-12-01T09:00:00"));
        verify(flashcardMapper).upsert(eq(USER_ID), eq(RUN_ID), eq("card-1"), eq("THREE_DAYS"),
                any(LocalDateTime.class));
    }

    @Test
    void listsFormattedFlashcardProgress() {
        when(flashcardMapper.listByRun(USER_ID, RUN_ID)).thenReturn(List.of(progressRow(
                "card-1", "TODAY", LocalDateTime.of(2026, 12, 1, 10, 2, 3),
                LocalDateTime.of(2026, 12, 1, 9, 0, 0))));
        when(flashcardMapper.listByRun(USER_ID, "run-2")).thenReturn(null);

        FlashcardProgressList list = flashcardService.list(RUN_ID, USER_ID);

        assertThat(list.runId()).isEqualTo(RUN_ID);
        assertThat(list.items()).containsExactly(new FlashcardProgressItem("card-1", "TODAY",
                "2026-12-01T10:02:03", "2026-12-01T09:00:00"));
        assertThat(flashcardService.list("run-2", USER_ID).items()).isEmpty();
    }

    @Test
    void generatesVariantFromAnswerPaperWithGroundingAndAvoidedStems() throws Exception {
        MockPaper answerPaper = paper(500L, RUN_ID, "ANSWER");
        when(mockPaperMapper.selectById(500L)).thenReturn(answerPaper);
        when(mockQuestionMapper.selectList(any())).thenReturn(List.of(questionRow(500L, 2, "单选",
                "原题干：以下哪个协议可靠？", List.of("TCP", "UDP"), "TCP", "先分析选项。",
                Map.of("pointName", "TCP 握手"))));
        when(paperPackMapper.selectOne(any())).thenReturn(pack(100L));
        when(packPointMapper.selectList(any())).thenReturn(List.of(
                point(200L, 100L, "TCP 握手", "先发 SYN 再发 ACK")));
        when(packEvidenceMapper.selectList(any())).thenReturn(List.of(
                evidence(1L, 200L, "讲义第 3 页原文"),
                evidence(2L, 200L, "讲义第 4 页原文"),
                evidence(3L, 200L, "不应进入提示词")));
        when(llmSupport.completeJson(anyString())).thenReturn(json.readTree("""
                {"questionType":"单选","stem":"变式题干：不可靠网络下哪个协议仍保证可靠传输？",
                 "options":["TCP","UDP","IP","ARP"],"answer":"TCP","steps":"确认与重传保证可靠性。"}
                """));

        VariantQuestionView view = paperService.generateVariant(RUN_ID, 500L, 2,
                List.of("旧题一", "旧题二", "旧题三", "旧题四", "旧题五", "旧题六"));

        assertThat(view.variantOfQuestionNo()).isEqualTo(2);
        assertThat(view.questionType()).isEqualTo("单选");
        assertThat(view.stem()).isEqualTo("变式题干：不可靠网络下哪个协议仍保证可靠传输？");
        assertThat(view.options()).containsExactly("TCP", "UDP", "IP", "ARP");
        assertThat(view.answer()).isEqualTo("TCP");
        assertThat(view.steps()).isEqualTo("确认与重传保证可靠性。");
        assertThat(view.source()).containsEntry("pointName", "TCP 握手");

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmSupport).completeJson(promptCaptor.capture());
        String prompt = promptCaptor.getValue();
        assertThat(prompt).contains("原题干：以下哪个协议可靠？", "TCP 握手", "先发 SYN 再发 ACK",
                "讲义第 3 页原文", "讲义第 4 页原文", "旧题一", "旧题五");
        assertThat(prompt).doesNotContain("不应进入提示词", "旧题六");
    }

    @Test
    void generatesVariantFromBlankPaperUsingMatchedAnswerPaper() throws Exception {
        MockPaper blankPaper = paper(600L, RUN_ID, "BLANK");
        MockPaper answerPaper = paper(500L, RUN_ID, "ANSWER");
        when(mockPaperMapper.selectById(600L)).thenReturn(blankPaper);
        when(mockPaperMapper.selectList(any())).thenReturn(List.of(answerPaper));
        when(mockQuestionMapper.selectList(any())).thenReturn(
                List.of(questionRow(600L, 1, "简答", "原题干：说明三次握手。", null,
                        null, null, Map.of("pointName", "TCP 握手"))),
                List.of(questionRow(500L, 1, "简答", "原题干：说明三次握手。", null,
                        "先 SYN 再 SYN+ACK。", "分三步描述。", Map.of("pointName", "TCP 握手"))));
        when(llmSupport.completeJson(anyString())).thenReturn(json.readTree("""
                {"questionType":"简答","stem":"新题干：简述 TCP 建立连接的过程。",
                 "options":null,"answer":"三次握手。","steps":"SYN、SYN+ACK、ACK。"}
                """));

        VariantQuestionView view = paperService.generateVariant(RUN_ID, 600L, 1, List.of());

        assertThat(view.variantOfQuestionNo()).isEqualTo(1);
        assertThat(view.questionType()).isEqualTo("简答");
        assertThat(view.stem()).isEqualTo("新题干：简述 TCP 建立连接的过程。");
        assertThat(view.options()).isNull();
        assertThat(view.answer()).isEqualTo("三次握手。");
        assertThat(view.steps()).isEqualTo("SYN、SYN+ACK、ACK。");
        assertThat(view.source()).containsEntry("pointName", "TCP 握手");
        verify(mockPaperMapper).selectList(any());
        verify(mockQuestionMapper, times(2)).selectList(any());
    }

    @Test
    void rejectsMissingQuestionWhenGeneratingVariant() throws Exception {
        MockPaper answerPaper = paper(500L, RUN_ID, "ANSWER");
        when(mockPaperMapper.selectById(500L)).thenReturn(answerPaper);
        when(mockQuestionMapper.selectList(any())).thenReturn(List.of(questionRow(500L, 1, "简答",
                "原题干：说明三次握手。", null, "答案", "步骤", Map.of("pointName", "TCP 握手"))));

        assertThatThrownBy(() -> paperService.generateVariant(RUN_ID, 500L, 9, List.of()))
                .isInstanceOf(MaterialNotFoundException.class)
                .hasMessage("题目不存在");
        verifyNoInteractions(llmSupport);
    }

    @Test
    void rejectsIncompleteVariantOutput() throws Exception {
        MockPaper answerPaper = paper(500L, RUN_ID, "ANSWER");
        when(mockPaperMapper.selectById(500L)).thenReturn(answerPaper);
        when(mockQuestionMapper.selectList(any())).thenReturn(List.of(questionRow(500L, 1, "简答",
                "原题干：说明三次握手。", null, "答案", "步骤", Map.of("pointName", "TCP 握手"))));
        when(llmSupport.completeJson(anyString())).thenReturn(
                json.readTree("{\"questionType\":\"简答\",\"stem\":\"\",\"answer\":\"\"}"),
                json.readTree("{\"questionType\":\"单选\",\"stem\":\"新题干内容\",\"options\":[\"A\"],"
                        + "\"answer\":\"A\"}"));

        assertThatThrownBy(() -> paperService.generateVariant(RUN_ID, 500L, 1, List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("变式题生成结果不完整，请重试");
        assertThatThrownBy(() -> paperService.generateVariant(RUN_ID, 500L, 1, List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("变式题生成结果不完整，请重试");
    }

    @Test
    void servesFlashcardProgressGetAndPutForOwnedRun() throws Exception {
        UserContext.set(USER_ID);
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.requireOwnedRun("RUN-1", USER_ID)).thenReturn(run(RUN_ID, "DONE"));
        FlashcardProgressService progress = mock(FlashcardProgressService.class);
        FlashcardProgressItem item = new FlashcardProgressItem("card-1", "THREE_DAYS",
                "2026-12-04T10:00:00", "2026-12-01T10:00:00");
        when(progress.list(RUN_ID, USER_ID)).thenReturn(new FlashcardProgressList(RUN_ID, List.of(item)));
        when(progress.save(RUN_ID, USER_ID, "card-1", "THREE_DAYS"))
                .thenReturn(new FlashcardSaveResult(RUN_ID, item, List.of(item)));
        MockMvc mvc = mvcFor(orchestrator, mock(PaperService.class), mock(QuotaService.class),
                mock(ChatModelFactory.class), progress);

        mvc.perform(get("/api/harness/runs/RUN-1/flashcards/progress"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value(RUN_ID))
                .andExpect(jsonPath("$.items[0].cardKey").value("card-1"))
                .andExpect(jsonPath("$.items[0].intervalTag").value("THREE_DAYS"))
                .andExpect(jsonPath("$.items[0].nextReviewAt").value("2026-12-04T10:00:00"))
                .andExpect(jsonPath("$.items[0].updatedAt").value("2026-12-01T10:00:00"));

        mvc.perform(put("/api/harness/runs/RUN-1/flashcards/progress")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cardKey\":\"card-1\",\"intervalTag\":\"THREE_DAYS\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value(RUN_ID))
                .andExpect(jsonPath("$.item.cardKey").value("card-1"))
                .andExpect(jsonPath("$.items[0].cardKey").value("card-1"));

        verify(progress).list(RUN_ID, USER_ID);
        verify(progress).save(RUN_ID, USER_ID, "card-1", "THREE_DAYS");
        verify(orchestrator, times(2)).requireOwnedRun("RUN-1", USER_ID);
    }

    @Test
    void rejectsInvalidFlashcardProgressWithBadRequest() throws Exception {
        UserContext.set(USER_ID);
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.requireOwnedRun("RUN-1", USER_ID)).thenReturn(run(RUN_ID, "DONE"));
        PackMapper packs = mock(PackMapper.class);
        PackFlashcardProgressMapper mapper = mock(PackFlashcardProgressMapper.class);
        MockMvc mvc = mvcFor(orchestrator, mock(PaperService.class), mock(QuotaService.class),
                mock(ChatModelFactory.class), new FlashcardProgressService(mapper, packs));

        mvc.perform(put("/api/harness/runs/RUN-1/flashcards/progress")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cardKey\":\"card-1\",\"intervalTag\":\"NEXT_YEAR\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("复习间隔无效"));
        mvc.perform(put("/api/harness/runs/RUN-1/flashcards/progress")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cardKey\":\"   \",\"intervalTag\":\"TODAY\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("闪卡标识不能为空"));

        verifyNoInteractions(packs, mapper);
    }

    @Test
    void variantEndpointForwardsOwnKeyRequiredAndReturnsJson() throws Exception {
        UserContext.set(USER_ID);
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.requireOwnedRun("RUN-1", USER_ID)).thenReturn(run(RUN_ID, "DONE"));
        QuotaService quota = mock(QuotaService.class);
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(10, true));
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.withCurrent(eq(true), ArgumentMatchers.<Supplier<VariantQuestionView>>any()))
                .thenAnswer(invocation -> {
                    Supplier<VariantQuestionView> operation = invocation.getArgument(1);
                    return operation.get();
                });
        PaperService papers = mock(PaperService.class);
        VariantQuestionView response = new VariantQuestionView(2, "单选", "新题干",
                List.of("A", "B", "C", "D"), "A", "步骤一", Map.of("pointName", "TCP 握手"));
        when(papers.generateVariant(RUN_ID, 500L, 2, List.of("旧题一", "旧题二"))).thenReturn(response);
        MockMvc mvc = mvcFor(orchestrator, papers, quota, models, mock(FlashcardProgressService.class));

        mvc.perform(post("/api/harness/runs/RUN-1/papers/500/questions/2/variant")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"previousStems\":[\"旧题一\",\"旧题二\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.variantOfQuestionNo").value(2))
                .andExpect(jsonPath("$.questionType").value("单选"))
                .andExpect(jsonPath("$.stem").value("新题干"))
                .andExpect(jsonPath("$.options[0]").value("A"))
                .andExpect(jsonPath("$.answer").value("A"))
                .andExpect(jsonPath("$.steps").value("步骤一"))
                .andExpect(jsonPath("$.source.pointName").value("TCP 握手"));

        verify(quota).admit(USER_ID);
        verify(models).withCurrent(eq(true), ArgumentMatchers.<Supplier<VariantQuestionView>>any());
        verify(papers).generateVariant(RUN_ID, 500L, 2, List.of("旧题一", "旧题二"));
    }

    @Test
    void variantEndpointWithoutBodyPassesEmptyPreviousStems() throws Exception {
        UserContext.set(USER_ID);
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.requireOwnedRun("RUN-1", USER_ID)).thenReturn(run(RUN_ID, "DONE"));
        QuotaService quota = mock(QuotaService.class);
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(10, false));
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.withCurrent(eq(false), ArgumentMatchers.<Supplier<VariantQuestionView>>any()))
                .thenAnswer(invocation -> {
                    Supplier<VariantQuestionView> operation = invocation.getArgument(1);
                    return operation.get();
                });
        PaperService papers = mock(PaperService.class);
        when(papers.generateVariant(RUN_ID, 500L, 2, List.of())).thenReturn(new VariantQuestionView(
                2, "简答", "新题干", null, "答案", null, Map.of("pointName", "TCP 握手")));
        MockMvc mvc = mvcFor(orchestrator, papers, quota, models, mock(FlashcardProgressService.class));

        mvc.perform(post("/api/harness/runs/RUN-1/papers/500/questions/2/variant"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.variantOfQuestionNo").value(2));

        verify(quota).admit(USER_ID);
        verify(models).withCurrent(eq(false), ArgumentMatchers.<Supplier<VariantQuestionView>>any());
        verify(papers).generateVariant(RUN_ID, 500L, 2, List.of());
    }

    @Test
    void variantEndpointReturnsNotFoundForMissingQuestion() throws Exception {
        UserContext.set(USER_ID);
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.requireOwnedRun("RUN-1", USER_ID)).thenReturn(run(RUN_ID, "DONE"));
        QuotaService quota = mock(QuotaService.class);
        when(quota.admit(USER_ID)).thenReturn(new QuotaService.Admission(10, false));
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.withCurrent(eq(false), ArgumentMatchers.<Supplier<VariantQuestionView>>any()))
                .thenAnswer(invocation -> {
                    Supplier<VariantQuestionView> operation = invocation.getArgument(1);
                    return operation.get();
                });
        PaperService papers = mock(PaperService.class);
        when(papers.generateVariant(RUN_ID, 500L, 9, List.of()))
                .thenThrow(new MaterialNotFoundException("题目不存在"));
        MockMvc mvc = mvcFor(orchestrator, papers, quota, models, mock(FlashcardProgressService.class));

        mvc.perform(post("/api/harness/runs/RUN-1/papers/500/questions/9/variant"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("题目不存在"));
    }

    @Test
    void variantEndpointRequiresCompletedNotes() throws Exception {
        UserContext.set(USER_ID);
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.requireOwnedRun("RUN-1", USER_ID)).thenReturn(run(RUN_ID, "RUNNING"));
        QuotaService quota = mock(QuotaService.class);
        ChatModelFactory models = mock(ChatModelFactory.class);
        PaperService papers = mock(PaperService.class);
        MockMvc mvc = mvcFor(orchestrator, papers, quota, models, mock(FlashcardProgressService.class));

        mvc.perform(post("/api/harness/runs/RUN-1/papers/500/questions/2/variant"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("尚未生成复习笔记"));
        verifyNoInteractions(quota, models, papers);
    }

    private MockMvc mvcFor(HarnessOrchestrator orchestrator, PaperService papers, QuotaService quota,
                           ChatModelFactory models, FlashcardProgressService progressService) {
        HarnessController controller = new HarnessController(orchestrator, mock(PackService.class), papers,
                quota, models, mock(RedisLock.class), mock(PaperGenerationJobService.class));
        controller.setFlashcardProgressService(progressService);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private static void assertUpsertSql(String databaseId, String expected) {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setDatabaseId(databaseId);
        configuration.addMapper(PackFlashcardProgressMapper.class);
        BoundSql boundSql = configuration.getMappedStatement(
                        PackFlashcardProgressMapper.class.getName() + ".upsert")
                .getBoundSql(Map.of("userId", USER_ID, "runId", RUN_ID, "cardKey", "card-1",
                        "intervalTag", "TODAY", "nextReviewAt", LocalDateTime.of(2026, 12, 1, 10, 0, 0)));
        assertThat(normalizeSql(boundSql.getSql())).isEqualTo(normalizeSql(expected));
    }

    private static String normalizeSql(String sql) {
        return sql.replaceAll("\\s+", " ").replaceAll("\\s*,\\s*", ", ").trim();
    }

    private static Pack pack(Long id) {
        Pack pack = new Pack();
        pack.setId(id);
        pack.setRunId(RUN_ID);
        return pack;
    }

    private static PackPoint point(Long id, Long packId, String pointName, String conclusion) {
        PackPoint point = new PackPoint();
        point.setId(id);
        point.setPackId(packId);
        point.setPointName(pointName);
        point.setConclusion(conclusion);
        point.setOrderIndex(0);
        return point;
    }

    private static PackEvidence evidence(Long id, Long pointId, String snippet) {
        PackEvidence evidence = new PackEvidence();
        evidence.setId(id);
        evidence.setPointId(pointId);
        evidence.setSnippet(snippet);
        return evidence;
    }

    private static MockPaper paper(Long id, String runId, String variant) {
        MockPaper paper = new MockPaper();
        paper.setId(id);
        paper.setRunId(runId);
        paper.setVariant(variant);
        return paper;
    }

    private MockQuestion questionRow(Long paperId, int questionNo, String type, String stem,
                                     List<String> options, String answer, String steps,
                                     Map<String, String> source) throws Exception {
        MockQuestion row = new MockQuestion();
        row.setPaperId(paperId);
        row.setQuestionNo(questionNo);
        row.setQuestionType(type);
        row.setStem(stem);
        row.setOptionsJson(options == null ? null : json.writeValueAsString(options));
        row.setAnswer(answer);
        row.setSteps(steps);
        row.setSourceJson(json.writeValueAsString(source));
        return row;
    }

    private static PackFlashcardProgress progressRow(String cardKey, String intervalTag,
                                                     LocalDateTime nextReviewAt, LocalDateTime updatedAt) {
        PackFlashcardProgress row = new PackFlashcardProgress();
        row.setUserId(USER_ID);
        row.setRunId(RUN_ID);
        row.setCardKey(cardKey);
        row.setIntervalTag(intervalTag);
        row.setNextReviewAt(nextReviewAt);
        row.setUpdatedAt(updatedAt);
        return row;
    }

    private static HarnessRun run(String runId, String status) {
        HarnessRun run = new HarnessRun();
        run.setRunId(runId);
        run.setUserId(USER_ID);
        run.setStatus(status);
        return run;
    }
}
