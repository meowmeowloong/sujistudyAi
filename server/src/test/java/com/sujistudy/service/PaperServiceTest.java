package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.MockPaper;
import com.sujistudy.entity.MockQuestion;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.Question;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MockPaperMapper;
import com.sujistudy.mapper.MockQuestionMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaperServiceTest {

    private static final String RUN_ID = "run-test";

    @Mock private PackMapper packMapper;
    @Mock private PackPointMapper packPointMapper;
    @Mock private PackEvidenceMapper packEvidenceMapper;
    @Mock private HarnessRunMapper harnessRunMapper;
    @Mock private QuestionMapper questionMapper;
    @Mock private MockPaperMapper mockPaperMapper;
    @Mock private MockQuestionMapper mockQuestionMapper;
    @Mock private LlmSupport llmSupport;

    private PaperService service;

    @BeforeEach
    void setUp() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, HarnessRun.class);
        TableInfoHelper.initTableInfo(assistant, MockPaper.class);
        TableInfoHelper.initTableInfo(assistant, Question.class);
        service = new PaperService(packMapper, packPointMapper, packEvidenceMapper, harnessRunMapper, questionMapper,
                mockPaperMapper, mockQuestionMapper, llmSupport);
    }

    @Test
    void skipsUnmatchedPointsAndInvalidStemsAndRenumbersValidQuestions() throws Exception {
        stubGeneration("""
                {"questions":[
                  {"stem":"说明 TCP 的握手过程。","pointName":" TCP 握手 ","questionNo":"2024-3"},
                  {"stem":"解释 DNS 的解析过程。","pointName":"DNS"},
                  {"stem":"说明 TCP 的握手过程。"},
                  {"stem":"   ","pointName":"TCP 握手"},
                  {"stem":"太短","pointName":"TCP 握手"},
                  {"type":"简答","stem":"解释 HTTP 缓存的作用。","pointName":"HTTP 缓存"}
                ]}
                """);

        var pair = service.generate(RUN_ID, null);

        assertEquals(List.of(1, 2), pair.answer().questions().stream()
                .map(PaperService.QuestionView::questionNo).toList());
        assertEquals("TCP 握手", pair.answer().questions().get(0).source().get("pointName"));
        assertEquals(Map.of("pointName", "HTTP 缓存"), pair.answer().questions().get(1).source());
    }

    @Test
    void savesMatchingQuestionsWithoutAnswersOrStepsInBlankPaper() throws Exception {
        stubGeneration("""
                {"questions":[
                  {"type":"选择","stem":"以下哪个协议提供可靠传输？","options":["TCP","UDP"],
                   "answer":"TCP","steps":"","pointName":"TCP 握手","materialId":999,"evType":"FAKE","source":"编造"},
                  {"type":"简答","stem":"解释 HTTP 缓存的作用。","pointName":"HTTP 缓存",
                   "options":[" "],"answer":"  ","steps":"1. 检查缓存。"}
                ]}
                """);

        var pair = service.generate(RUN_ID, null);
        assertEquals("ANSWER", pair.answer().variant());
        assertEquals("BLANK", pair.blank().variant());
        var writes = inOrder(harnessRunMapper, mockPaperMapper);
        writes.verify(harnessRunMapper).selectOne(argThat(query -> query.getSqlSegment().endsWith("FOR UPDATE")));
        writes.verify(mockPaperMapper, times(2)).insert(any(MockPaper.class));

        ArgumentCaptor<MockQuestion> captor = ArgumentCaptor.forClass(MockQuestion.class);
        verify(mockQuestionMapper, times(4)).insert(captor.capture());
        List<MockQuestion> inserted = captor.getAllValues();
        var answers = inserted.stream().filter(row -> pair.answer().id().equals(row.getPaperId())).toList();
        var blanks = inserted.stream().filter(row -> pair.blank().id().equals(row.getPaperId())).toList();
        assertEquals(2, answers.size());
        assertEquals(2, blanks.size());
        for (int index = 0; index < answers.size(); index++) {
            var answer = answers.get(index);
            var blank = blanks.get(index);
            assertEquals(answer.getQuestionNo(), blank.getQuestionNo());
            assertEquals(answer.getQuestionType(), blank.getQuestionType());
            assertEquals(answer.getStem(), blank.getStem());
            assertEquals(answer.getOptionsJson(), blank.getOptionsJson());
            assertEquals(answer.getSourceJson(), blank.getSourceJson());
            assertNull(blank.getAnswer());
            assertNull(blank.getSteps());
            assertNull(pair.blank().questions().get(index).answer());
            assertNull(pair.blank().questions().get(index).steps());
        }
        assertEquals("TCP", answers.get(0).getAnswer());
        assertNull(answers.get(0).getSteps());
        assertNull(answers.get(1).getAnswer());
        assertEquals("[null]", answers.get(1).getOptionsJson());
        assertEquals("1. 检查缓存。", answers.get(1).getSteps());
        assertEquals(List.of("TCP", "UDP"), pair.blank().questions().get(0).options());
        var source = Map.of("pointName", "TCP 握手", "materialId", "10", "page", "3", "evType", "LECTURE_PAGE");
        assertEquals(source, pair.answer().questions().get(0).source());
        assertEquals(source, pair.blank().questions().get(0).source());
    }

    @Test
    void includesDescriptionInPrompt() throws Exception {
        stubGeneration(oneQuestion(), """
                {"points":["TCP 握手","HTTP 缓存"]}
                """);
        String description = "只考 TCP 与 HTTP，难度接近期末";

        var pair = service.generate(RUN_ID, description);

        assertEquals(description, pair.answer().description());
        String prompt = prompts(2).get(1);
        assertTrue(prompt.contains(description));
        assertTrue(prompt.contains("只从与该描述相关的考点"));
        assertTrue(prompt.contains("题量可以少于 10 题"));
        assertFalse(prompt.contains("默认模板"));
    }

    @Test
    void restrictsPromptAndQuestionsToSelectedPackPoints() throws Exception {
        stubGeneration("""
                {"questions":[
                  {"stem":"解释 HTTP 缓存的作用。","pointName":"HTTP 缓存"},
                  {"stem":"说明 TCP 的握手过程。","pointName":"TCP 握手"}
                ]}
                """, """
                {"points":[" TCP 握手 ","HTTP","DNS"]}
                """);
        String description = "  只考传输层  ";

        var pair = service.generate(RUN_ID, description);

        var prompts = prompts(2);
        assertTrue(prompts.get(0).contains(description));
        assertTrue(prompts.get(0).contains("TCP 握手"));
        assertTrue(prompts.get(0).contains("HTTP 缓存"));
        assertTrue(prompts.get(0).contains("只返回与描述直接相关的考点，宁少勿多"));
        assertTrue(prompts.get(1).contains("TCP 握手"));
        assertFalse(prompts.get(1).contains("HTTP 缓存"));
        assertFalse(prompts.get(1).contains("DNS"));
        assertEquals(List.of("TCP 握手"), pair.answer().questions().stream()
                .map(question -> question.source().get("pointName")).toList());
        assertEquals(List.of("TCP 握手"), pair.blank().questions().stream()
                .map(question -> question.source().get("pointName")).toList());
    }

    @Test
    void savesTheExplicitQuestionCountFromTheSelectedScope() throws Exception {
        stubGeneration("""
                {"questions":[
                  {"stem":"解释 HTTP 缓存的作用。","pointName":"HTTP 缓存"},
                  {"stem":"说明 TCP 的握手过程。","pointName":"TCP 握手","answer":"握手三次"},
                  {"stem":"解释 TCP 建连时的初始序号。","pointName":"TCP 握手","answer":"双方分别选取"}
                ]}
                """, """
                {"points":["TCP 握手"]}
                """);

        var pair = service.generate(RUN_ID, "只考 TCP", 1);

        assertTrue(prompts(2).get(1).contains("恰好生成 1 道题"));
        assertEquals(1, pair.blank().questions().size());
        assertEquals(1, pair.answer().questions().size());
        assertEquals("TCP 握手", pair.blank().questions().get(0).source().get("pointName"));
        verify(mockQuestionMapper, times(2)).insert(any(MockQuestion.class));
    }

    @Test
    void refusesToSavePapersWithFewerValidQuestionsThanRequested() throws Exception {
        stubGenerationInputs(oneQuestion(), null);

        assertThrows(PaperService.PaperScopeException.class, () -> service.generate(RUN_ID, null, 2));

        verifyNoInteractions(mockPaperMapper, mockQuestionMapper);
    }

    @Test
    void usesDefaultTemplateForEmptyDescription() throws Exception {
        stubGeneration(oneQuestion());

        var pair = service.generate(RUN_ID, "  ");

        assertNull(pair.answer().description());
        assertNull(pair.blank().description());
        assertTrue(prompt().contains("默认模板"));
    }

    @Test
    void includesQuestionTypeFrequenciesFromSelectedLectureAndPackPointsInPrompt() throws Exception {
        stubGeneration(oneQuestion());

        service.generate(RUN_ID, null);

        String prompt = prompt();
        assertTrue(prompt.contains("\"选择\":2"));
        assertTrue(prompt.contains("\"CHOICE\":1"));
        assertTrue(prompt.contains("\"简答\":1"));
        assertTrue(prompt.contains("\"未分类\":2"));
        assertTrue(prompt.contains("TCP 握手"));
        assertTrue(prompt.contains("HTTP 缓存"));
        assertTrue(prompt.contains("pointName"));
    }

    @Test
    void ordersHotPointsFirstAndAnnotatesExamFrequencyWithoutAlteringPointNames() throws Exception {
        PackPoint tcp = new PackPoint();
        tcp.setId(1L);
        tcp.setPointName("TCP 握手");
        tcp.setExamHeatScore(3.0);
        tcp.setPastExamHits(1);
        tcp.setExamPaperHits(2);
        tcp.setTotalQuestionHits(5);
        tcp.setExamYearsJson("[\"2023期末\"]");
        PackPoint http = new PackPoint();
        http.setId(2L);
        http.setPointName("HTTP 缓存");
        http.setExamHeatScore(4.5);
        http.setPastExamHits(2);
        http.setExamPaperHits(2);
        http.setTotalQuestionHits(3);
        http.setExamYearsJson("[\"2023期末\",\"2024秋期中\"]");
        stubGenerationWithPoints(oneQuestion(), tcp, http);

        var pair = service.generate(RUN_ID, null);

        String prompt = prompt();
        int httpIndex = prompt.indexOf("HTTP 缓存");
        int tcpIndex = prompt.indexOf("TCP 握手");
        assertTrue(httpIndex >= 0);
        assertTrue(tcpIndex > httpIndex);
        assertTrue(prompt.contains("- HTTP 缓存 [考频：真题 2 份，题库 2 份，命中 3 题，热度 4.5，年份 2023期末、2024秋期中]"));
        assertTrue(prompt.contains("- TCP 握手 [考频：真题 1 份，题库 2 份，命中 5 题，热度 3，年份 2023期末]"));
        assertTrue(prompt.contains("高热度考点已排在前面"));
        assertEquals("TCP 握手", pair.answer().questions().get(0).source().get("pointName"));
    }

    @Test
    void latestRequiresBothVariants() {
        when(mockPaperMapper.selectOne(any())).thenReturn(new MockPaper(), (MockPaper) null);

        var exception = assertThrows(IllegalArgumentException.class, () -> service.latest(RUN_ID));

        assertEquals("尚未生成模拟卷", exception.getMessage());
    }

    @Test
    void readsTheHistoricalPairForTheRequestedBlankPaper() {
        when(mockPaperMapper.selectById(123L)).thenReturn(paper(123L, RUN_ID, "BLANK"));
        when(mockPaperMapper.selectList(any())).thenReturn(List.of(paper(122L, RUN_ID, "ANSWER")));
        when(mockQuestionMapper.selectList(any()))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", null)))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", "握手三次")));

        var pair = service.get(RUN_ID, 123L);

        assertEquals(123L, pair.blank().id());
        assertEquals(122L, pair.answer().id());
        assertNull(pair.blank().questions().get(0).answer());
        assertEquals("握手三次", pair.answer().questions().get(0).answer());
    }

    @Test
    void findsMatchingAnswerPaperBeforeTheSubmittedBlankPaper() {
        when(mockPaperMapper.selectById(123L)).thenReturn(paper(123L, RUN_ID, "BLANK"));
        when(mockPaperMapper.selectList(any())).thenAnswer(invocation -> {
            Wrapper<MockPaper> query = invocation.getArgument(0);
            String sql = query.getSqlSegment();
            assertTrue(sql.contains("run_id ="));
            assertTrue(sql.contains("variant IN"));
            assertTrue(sql.contains("id <"));
            assertTrue(sql.contains("ORDER BY id ASC"));
            return List.of(paper(114L, RUN_ID, "ANSWER"), paper(115L, RUN_ID, "BLANK"),
                    paper(119L, RUN_ID, "ANSWER"), paper(122L, RUN_ID, "ANSWER"));
        });
        when(mockQuestionMapper.selectList(any()))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", null)))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", "握手三次")))
                .thenReturn(List.of(paperQuestion("解释 DNS 的解析过程。", "参考答案")));

        var answer = service.answerForBlank(RUN_ID, 123L);

        assertEquals(119L, answer.id());
        assertEquals("握手三次", answer.questions().get(0).answer());
    }

    @Test
    void rejectsLegacyPairWhenMatchingAnswerPapersHaveDifferentKeys() {
        when(mockPaperMapper.selectById(124L)).thenReturn(paper(124L, RUN_ID, "BLANK"));
        when(mockPaperMapper.selectList(any())).thenReturn(List.of(
                paper(121L, RUN_ID, "ANSWER"), paper(122L, RUN_ID, "ANSWER"), paper(123L, RUN_ID, "BLANK")));
        when(mockQuestionMapper.selectList(any()))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", null)))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", "握手三次")))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", "握手两次")))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", null)));

        var error = assertThrows(IllegalStateException.class, () -> service.answerForBlank(RUN_ID, 124L));
        assertEquals("无法确定对应的答案卷", error.getMessage());
    }

    @Test
    void matchesRepeatedContentIndependentlyOfOtherInterleavedPapers() {
        when(mockPaperMapper.selectById(125L)).thenReturn(paper(125L, RUN_ID, "BLANK"));
        when(mockPaperMapper.selectList(any())).thenReturn(List.of(
                paper(121L, RUN_ID, "ANSWER"), paper(122L, RUN_ID, "ANSWER"),
                paper(123L, RUN_ID, "BLANK"), paper(124L, RUN_ID, "ANSWER")));
        when(mockQuestionMapper.selectList(any()))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", null)))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", "早期参考答案")))
                .thenReturn(List.of(paperQuestion("解释 DNS 的解析过程。", "DNS 参考答案")))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", null)))
                .thenReturn(List.of(paperQuestion("说明 TCP 的握手过程。", "握手三次")));

        var answer = service.answerForBlank(RUN_ID, 125L);

        assertEquals(124L, answer.id());
        assertEquals("握手三次", answer.questions().get(0).answer());
    }

    @Test
    void rejectsMissingForeignAndNonBlankPapers() {
        when(mockPaperMapper.selectById(1L)).thenReturn(null);
        when(mockPaperMapper.selectById(2L)).thenReturn(paper(2L, "other-run", "BLANK"));
        when(mockPaperMapper.selectById(3L)).thenReturn(paper(3L, RUN_ID, "ANSWER"));

        assertThrows(MaterialNotFoundException.class, () -> service.answerForBlank(RUN_ID, 1L));
        assertThrows(MaterialNotFoundException.class, () -> service.answerForBlank(RUN_ID, 2L));
        assertThrowsExactly(IllegalArgumentException.class, () -> service.answerForBlank(RUN_ID, 3L));
        assertThrows(MaterialNotFoundException.class, () -> service.get(RUN_ID, 2L));
        verifyNoInteractions(mockQuestionMapper);
    }

    private static MockPaper paper(long id, String runId, String variant) {
        MockPaper paper = new MockPaper();
        paper.setId(id);
        paper.setRunId(runId);
        paper.setVariant(variant);
        return paper;
    }

    private static MockQuestion paperQuestion(String stem, String answer) {
        MockQuestion question = new MockQuestion();
        question.setQuestionNo(1);
        question.setQuestionType("简答");
        question.setStem(stem);
        question.setAnswer(answer);
        question.setSourceJson("{\"pointName\":\"TCP\"}");
        return question;
    }

    private void stubGeneration(String json) throws Exception {
        stubGeneration(json, null);
    }

    private void stubGeneration(String json, String selectionJson) throws Exception {
        stubGenerationInputs(json, selectionJson);
        AtomicLong sequence = new AtomicLong();
        doAnswer(invocation -> {
            MockPaper paper = invocation.getArgument(0);
            paper.setId(sequence.incrementAndGet());
            return 1;
        }).when(mockPaperMapper).insert(any(MockPaper.class));
    }

    private void stubGenerationInputs(String json, String selectionJson) throws Exception {
        PackPoint point = new PackPoint();
        point.setId(1L);
        point.setPointName("TCP 握手");
        PackPoint http = new PackPoint();
        http.setId(2L);
        http.setPointName("HTTP 缓存");
        stubGenerationInputs(json, selectionJson, point, http);
    }

    private void stubGenerationWithPoints(String json, PackPoint tcp, PackPoint http) throws Exception {
        stubGenerationInputs(json, null, tcp, http);
        AtomicLong sequence = new AtomicLong();
        doAnswer(invocation -> {
            MockPaper paper = invocation.getArgument(0);
            paper.setId(sequence.incrementAndGet());
            return 1;
        }).when(mockPaperMapper).insert(any(MockPaper.class));
    }

    private void stubGenerationInputs(String json, String selectionJson, PackPoint point, PackPoint http)
            throws Exception {
        Pack pack = new Pack();
        pack.setId(100L);
        when(packMapper.selectOne(any())).thenReturn(pack);

        when(packPointMapper.selectList(any())).thenReturn(List.of(point, http));

        PackEvidence evidence = new PackEvidence();
        evidence.setPointId(point.getId());
        evidence.setEvType("LECTURE_PAGE");
        evidence.setLocatorJson("{\"materialId\":10,\"page\":3}");
        PackEvidence laterEvidence = new PackEvidence();
        laterEvidence.setPointId(point.getId());
        laterEvidence.setEvType("LECTURE_PAGE");
        laterEvidence.setLocatorJson("{\"materialId\":20,\"page\":4}");
        when(packEvidenceMapper.selectList(any())).thenReturn(List.of(evidence, laterEvidence));

        HarnessRun run = new HarnessRun();
        run.setMaterialIds("10,20");
        when(harnessRunMapper.selectOne(any())).thenReturn(run);
        Question lectureExample = bankQuestion("CHOICE");
        lectureExample.setMaterialId(20L);
        lectureExample.setSourceType(MaterialType.LECTURE_PDF);
        List<Question> bank = List.of(
                bankQuestion("选择"), bankQuestion("选择"), bankQuestion("简答"),
                bankQuestion(null), bankQuestion(" "), lectureExample);
        when(questionMapper.selectList(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<Question> query = invocation.getArgument(0);
            assertTrue(query.getSqlSegment().contains("material_id IN"));
            var selected = query.getParamNameValuePairs().values();
            return bank.stream().filter(question -> selected.contains(question.getMaterialId())).toList();
        });
        ObjectMapper objectMapper = new ObjectMapper();
        if (selectionJson == null) {
            when(llmSupport.completeJson(any())).thenReturn(objectMapper.readTree(json));
        } else {
            when(llmSupport.completeJson(any())).thenReturn(
                    objectMapper.readTree(selectionJson), objectMapper.readTree(json));
        }
    }

    private Question bankQuestion(String type) {
        Question question = new Question();
        question.setMaterialId(10L);
        question.setQuestionNo("3");
        question.setQuestionType(type);
        question.setStem("TCP 如何建立连接？");
        return question;
    }

    private String oneQuestion() {
        return """
                {"questions":[{"type":"简答","stem":"说明 TCP 的握手过程。","pointName":"TCP 握手"}]}
                """;
    }

    private String prompt() {
        return prompts(1).get(0);
    }

    private List<String> prompts(int count) {
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(llmSupport, times(count)).completeJson(captor.capture());
        return captor.getAllValues();
    }
}
