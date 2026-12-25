package com.sujistudy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackPointQuestion;
import com.sujistudy.entity.Question;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackPointQuestionMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.model.MaterialType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ExamFrequencyServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Mock private PackMapper packMapper;
    @Mock private PackPointMapper packPointMapper;
    @Mock private PackPointQuestionMapper packPointQuestionMapper;
    @Mock private MaterialMapper materialMapper;
    @Mock private QuestionMapper questionMapper;
    @Mock private LlmSupport llmSupport;

    private ExamFrequencyService service;

    @BeforeEach
    void setUp() {
        service = new ExamFrequencyService(packMapper, packPointMapper, packPointQuestionMapper,
                materialMapper, questionMapper, llmSupport);
        lenient().when(packPointQuestionMapper.delete(any())).thenReturn(1);
        lenient().when(packPointQuestionMapper.insert(any(PackPointQuestion.class))).thenReturn(1);
        lenient().when(packPointMapper.updateById(any(PackPoint.class))).thenReturn(1);
    }

    @Test
    void recalculatesMoreThan45QuestionsWithoutTruncationAndBatchesAtMost15() {
        PackPoint point = point(1L, "极限与连续", 0);
        List<Question> questions = new ArrayList<>();
        for (long id = 1; id <= 46; id++) {
            questions.add(question(id, 10L, "计算第 " + id + " 题极限"));
        }
        givenPack(List.of(point));
        givenMaterials(List.of(material(10L, MaterialType.PAST_EXAM, "2023期末高等数学")));
        givenQuestions(questions);
        answerWithFirstCandidate();

        service.recalculate(100L, List.of(10L));

        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llmSupport, times(4)).completeJson(prompts.capture());
        List<Integer> batchSizes = prompts.getAllValues().stream()
                .map(this::questionIdsInPrompt)
                .map(List::size)
                .toList();
        assertThat(batchSizes).containsExactly(15, 15, 15, 1);

        ArgumentCaptor<PackPointQuestion> rowCaptor = ArgumentCaptor.forClass(PackPointQuestion.class);
        verify(packPointQuestionMapper, times(46)).insert(rowCaptor.capture());
        assertThat(rowCaptor.getAllValues().stream()
                .map(PackPointQuestion::getQuestionId)
                .toList())
                .containsExactlyElementsOf(LongStream.rangeClosed(1, 46).boxed().toList());

        ArgumentCaptor<PackPoint> pointCaptor = ArgumentCaptor.forClass(PackPoint.class);
        verify(packPointMapper).updateById(pointCaptor.capture());
        PackPoint updated = pointCaptor.getValue();
        assertEquals(46, updated.getTotalQuestionHits());
        assertEquals(1, updated.getExamPaperHits());
        assertEquals(1, updated.getPastExamHits());
        assertEquals(4.5, updated.getExamHeatScore());
        assertEquals("[\"2023期末\"]", updated.getExamYearsJson());
    }

    @Test
    void marksCrossMaterialRepeatedStemsAndExtractsYearOrShortTitleFallback() {
        PackPoint point = point(1L, "重要极限", 0);
        givenPack(List.of(point));
        givenMaterials(List.of(
                material(10L, MaterialType.PAST_EXAM, "2023期末高等数学"),
                material(20L, MaterialType.PAST_EXAM, "2024秋期中数学"),
                material(30L, MaterialType.QUIZ, "第三章小测")));
        givenQuestions(List.of(
                question(1L, 10L, "求极限：lim x→0 sin x / x"),
                question(2L, 20L, "求极限 lim x→0，sinx/x"),
                question(3L, 10L, "证明牛顿第二定律"),
                question(4L, 30L, "计算第三章小测题")));
        answerWithFirstCandidate();

        service.recalculate(100L, List.of(10L, 20L, 30L));

        ArgumentCaptor<PackPointQuestion> rowCaptor = ArgumentCaptor.forClass(PackPointQuestion.class);
        verify(packPointQuestionMapper, times(4)).insert(rowCaptor.capture());
        List<PackPointQuestion> rows = rowCaptor.getAllValues();
        assertTrue(rows.stream().filter(row -> row.getQuestionId().equals(1L)).allMatch(PackPointQuestion::getIsRepeatStem));
        assertTrue(rows.stream().filter(row -> row.getQuestionId().equals(2L)).allMatch(PackPointQuestion::getIsRepeatStem));
        assertTrue(rows.stream().filter(row -> row.getQuestionId().equals(3L)).noneMatch(PackPointQuestion::getIsRepeatStem));
        assertTrue(rows.stream().filter(row -> row.getQuestionId().equals(4L)).noneMatch(PackPointQuestion::getIsRepeatStem));
        assertThat(rows.stream().map(PackPointQuestion::getYearTag).toList())
                .containsExactly("2023期末", "2023期末", "2024秋期中", "第三章小测");

        ArgumentCaptor<PackPoint> pointCaptor = ArgumentCaptor.forClass(PackPoint.class);
        verify(packPointMapper).updateById(pointCaptor.capture());
        PackPoint updated = pointCaptor.getValue();
        assertEquals(3, updated.getExamPaperHits());
        assertEquals(2, updated.getPastExamHits());
        assertEquals(4, updated.getTotalQuestionHits());
        assertEquals(8.25, updated.getExamHeatScore());
        assertEquals("[\"2023期末\",\"2024秋期中\",\"第三章小测\"]", updated.getExamYearsJson());
    }

    @Test
    void appliesLayerWeightsAndCapsSinglePaperContributionAtHalfBaseWeight() {
        PackPoint point = point(1L, "线性代数", 0);
        givenPack(List.of(point));
        givenMaterials(List.of(
                material(10L, MaterialType.PAST_EXAM, "2023期末"),
                material(20L, MaterialType.PAST_EXAM, "2024秋期中"),
                material(30L, MaterialType.QUIZ, "第五章小测"),
                material(40L, MaterialType.ASSIGNMENT, "2022作业")));
        givenQuestions(List.of(
                question(1L, 10L, "矩阵秩一"),
                question(2L, 10L, "矩阵秩二"),
                question(3L, 20L, "特征值一"),
                question(4L, 20L, "特征值二"),
                question(5L, 20L, "特征值三"),
                question(6L, 20L, "特征值四"),
                question(7L, 30L, "小测题"),
                question(8L, 40L, "作业题")));
        answerWithFirstCandidate();

        service.recalculate(100L, List.of(10L, 20L, 30L, 40L));

        ArgumentCaptor<PackPoint> pointCaptor = ArgumentCaptor.forClass(PackPoint.class);
        verify(packPointMapper).updateById(pointCaptor.capture());
        PackPoint updated = pointCaptor.getValue();
        // PAST_EXAM: 2 hits -> 3.75, 4 hits -> capped at 4.5; QUIZ: 1.5; ASSIGNMENT: 0.5.
        assertEquals(10.25, updated.getExamHeatScore());
        assertEquals(4, updated.getExamPaperHits());
        assertEquals(2, updated.getPastExamHits());
        assertEquals(8, updated.getTotalQuestionHits());
        assertEquals("[\"2022\",\"2023期末\",\"2024秋期中\",\"第五章小测\"]", updated.getExamYearsJson());
        verify(packPointQuestionMapper, times(8)).insert(any(PackPointQuestion.class));
    }

    @Test
    void clearsFrequencyWithoutCallingModelWhenNoQuestionBankMaterialExists() {
        PackPoint first = point(1L, "考点一", 0);
        PackPoint second = point(2L, "考点二", 1);
        givenPack(List.of(first, second));
        givenMaterials(List.of(material(10L, MaterialType.LECTURE_PDF, "讲义")));

        service.recalculate(100L, List.of(10L));

        verify(packPointQuestionMapper).delete(any());
        verify(packPointQuestionMapper, never()).insert(any(PackPointQuestion.class));
        verifyNoInteractions(questionMapper, llmSupport);
        ArgumentCaptor<PackPoint> pointCaptor = ArgumentCaptor.forClass(PackPoint.class);
        verify(packPointMapper, times(2)).updateById(pointCaptor.capture());
        for (PackPoint updated : pointCaptor.getAllValues()) {
            assertEquals(0, updated.getExamPaperHits());
            assertEquals(0, updated.getPastExamHits());
            assertEquals(0, updated.getTotalQuestionHits());
            assertEquals(0.0, updated.getExamHeatScore());
            assertEquals("[]", updated.getExamYearsJson());
        }
    }

    @Test
    void clearsFrequencyWithoutCallingModelWhenQuestionBankMaterialHasNoQuestions() {
        PackPoint point = point(1L, "考点一", 0);
        givenPack(List.of(point));
        givenMaterials(List.of(material(10L, MaterialType.PAST_EXAM, "2023期末")));
        when(questionMapper.selectList(any())).thenReturn(List.of());

        service.recalculate(100L, List.of(10L));

        verify(packPointQuestionMapper).delete(any());
        verify(packPointQuestionMapper, never()).insert(any(PackPointQuestion.class));
        verifyNoInteractions(llmSupport);
        ArgumentCaptor<PackPoint> pointCaptor = ArgumentCaptor.forClass(PackPoint.class);
        verify(packPointMapper).updateById(pointCaptor.capture());
        assertEquals(0, pointCaptor.getValue().getTotalQuestionHits());
        assertEquals("[]", pointCaptor.getValue().getExamYearsJson());
    }

    @Test
    void toleratesModelFailureAndFiltersForeignOrExcessPointIdsWithClampedReason() {
        PackPoint point1 = point(1L, "极限", 0);
        PackPoint point2 = point(2L, "导数", 1);
        PackPoint point3 = point(3L, "积分", 2);
        List<Question> questions = new ArrayList<>();
        for (long id = 1; id <= 16; id++) {
            questions.add(question(id, 10L, "题目 " + id + " 的题干"));
        }
        givenPack(List.of(point1, point2, point3));
        givenMaterials(List.of(material(10L, MaterialType.PAST_EXAM, "2023期末")));
        givenQuestions(questions);
        String longReason = "依据".repeat(180);
        when(llmSupport.completeJson(anyString()))
                .thenThrow(new IllegalStateException("fixture model timeout"))
                .thenAnswer(invocation -> {
                    ObjectNode root = MAPPER.createObjectNode();
                    ArrayNode matches = root.putArray("matches");
                    ObjectNode match = matches.addObject();
                    match.put("questionId", 16L);
                    ArrayNode ids = match.putArray("pointIds");
                    ids.add(999L);
                    ids.add(2L);
                    ids.add(1L);
                    ids.add(3L);
                    match.put("reason", longReason);
                    ObjectNode foreignQuestion = matches.addObject();
                    foreignQuestion.put("questionId", 9999L);
                    foreignQuestion.putArray("pointIds").add(1L);
                    foreignQuestion.put("reason", "不在本批");
                    return root;
                });

        assertDoesNotThrow(() -> service.recalculate(100L, List.of(10L)));

        ArgumentCaptor<PackPointQuestion> rowCaptor = ArgumentCaptor.forClass(PackPointQuestion.class);
        verify(packPointQuestionMapper, times(2)).insert(rowCaptor.capture());
        List<PackPointQuestion> rows = rowCaptor.getAllValues();
        assertThat(rows).allMatch(row -> row.getQuestionId().equals(16L));
        assertThat(rows.stream().map(PackPointQuestion::getPointId).toList()).containsExactlyInAnyOrder(1L, 2L);
        assertThat(rows).allMatch(row -> row.getMatchReason().codePointCount(0, row.getMatchReason().length()) <= 200);
        assertThat(rows.get(0).getMatchReason()).startsWith("依据");
        assertThat(pointsUpdated().stream().map(PackPoint::getTotalQuestionHits).toList())
                .containsExactly(1, 1, 0);
    }

    @Test
    void throwsAndPreservesExistingFrequencyWhenAllModelBatchesFail() {
        PackPoint point = point(1L, "极限", 0);
        List<Question> questions = new ArrayList<>();
        for (long id = 1; id <= 16; id++) {
            questions.add(question(id, 10L, "求极限第 " + id + " 题"));
        }
        givenPack(List.of(point));
        givenMaterials(List.of(material(10L, MaterialType.PAST_EXAM, "2023期末")));
        givenQuestions(questions);
        when(llmSupport.completeJson(anyString()))
                .thenThrow(new IllegalStateException("fixture model timeout"));

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> service.recalculate(100L, List.of(10L)));

        assertEquals("考频映射模型调用全部失败，保留原有考频数据", exception.getMessage());
        verify(llmSupport, times(2)).completeJson(anyString());
        verify(packPointQuestionMapper, never()).delete(any());
        verify(packPointQuestionMapper, never()).insert(any(PackPointQuestion.class));
        verify(packPointMapper, never()).updateById(any(PackPoint.class));
    }

    @Test
    void limitsCandidatesToTopFiveByCharacterBigrams() {
        List<PackPoint> points = new ArrayList<>();
        for (long id = 1; id <= 6; id++) {
            points.add(point(id, "考点" + id, (int) id - 1));
        }
        points.get(4).setPointName("极限计算");
        points.get(4).setConclusion("使用等价无穷小求极限");
        givenPack(points);
        givenMaterials(List.of(material(10L, MaterialType.PAST_EXAM, "2023期末")));
        givenQuestions(List.of(question(1L, 10L, "求极限计算")));
        answerWithFirstCandidate();

        service.recalculate(100L, List.of(10L));

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmSupport).completeJson(promptCaptor.capture());
        String prompt = promptCaptor.getValue();
        String marker = "题目与候选考点数据：";
        String data = prompt.substring(prompt.indexOf(marker) + marker.length(),
                prompt.indexOf("\n仅返回 JSON"));
        try {
            JsonNode candidates = MAPPER.readTree(data.strip()).path(0).path("candidates");
            assertThat(candidates.size()).isEqualTo(5);
            assertThat(candidates.get(0).path("pointId").asLong()).isEqualTo(5L);
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }

    @Test
    void incrementalRefreshReplacesPreviousMappingsAndUpdatesSummaries() {
        PackPoint point = point(1L, "极限", 0);
        Material past = material(10L, MaterialType.PAST_EXAM, "2023期末");
        Material quiz = material(20L, MaterialType.QUIZ, "第四章小测");
        Question first = question(1L, 10L, "求极限一");
        Question second = question(2L, 20L, "求极限二");
        givenPack(List.of(point));
        when(materialMapper.selectList(any())).thenReturn(List.of(past), List.of(past, quiz));
        when(questionMapper.selectList(any())).thenReturn(List.of(first), List.of(first, second));
        answerWithFirstCandidate();

        service.recalculate(100L, List.of(10L));
        service.recalculate(100L, List.of(10L, 20L));

        verify(packPointQuestionMapper, times(2)).delete(any());
        verify(packPointQuestionMapper, times(3)).insert(any(PackPointQuestion.class));
        List<PackPoint> updatedPoints = pointsUpdated();
        assertThat(updatedPoints).hasSize(2);
        PackPoint last = updatedPoints.get(updatedPoints.size() - 1);
        assertEquals(2, last.getTotalQuestionHits());
        assertEquals(2, last.getExamPaperHits());
        assertEquals(1, last.getPastExamHits());
        assertEquals(4.5, last.getExamHeatScore());
    }

    @Test
    void resolvesPackIdFromRunIdBeforeRecalculating() {
        Pack pack = new Pack();
        pack.setId(100L);
        PackPoint point = point(1L, "极限", 0);
        when(packMapper.selectOne(any())).thenReturn(pack);
        givenPack(List.of(point));
        givenMaterials(List.of(material(10L, MaterialType.PAST_EXAM, "2023期末")));
        givenQuestions(List.of(question(1L, 10L, "求极限")));
        answerWithFirstCandidate();

        service.recalculate("run-1", List.of(10L));

        verify(packPointQuestionMapper).insert(any(PackPointQuestion.class));
        verify(packPointMapper).updateById(any(PackPoint.class));
    }

    @Test
    void extractsYearSemesterTagsAndFallsBackToTruncatedShortTitle() {
        assertEquals("2023期末", ExamFrequencyService.extractYearTag("2023期末高等数学", 1L));
        assertEquals("2024秋期中", ExamFrequencyService.extractYearTag("2024秋期中试卷", 1L));
        assertEquals("2024-2025学年第一学期期末",
                ExamFrequencyService.extractYearTag("2024-2025学年第一学期期末复习", 1L));
        assertEquals("概率论课堂讲义", ExamFrequencyService.extractYearTag("概率论课堂讲义", 1L));
        String longTitle = "这是一份没有年份标记但标题非常非常长的课程复习资料汇总文档名称补充说明";
        String fallback = ExamFrequencyService.extractYearTag(longTitle, 1L);
        assertEquals(32, fallback.codePointCount(0, fallback.length()));
        assertTrue(longTitle.startsWith(fallback));
        assertEquals("材料7", ExamFrequencyService.extractYearTag("   ", 7L));
    }

    private void givenPack(List<PackPoint> points) {
        when(packPointMapper.selectList(any())).thenReturn(points);
    }

    private void givenMaterials(List<Material> materials) {
        when(materialMapper.selectList(any())).thenReturn(materials);
    }

    private void givenQuestions(List<Question> questions) {
        when(questionMapper.selectList(any())).thenReturn(questions);
    }

    private void answerWithFirstCandidate() {
        when(llmSupport.completeJson(anyString())).thenAnswer(invocation -> {
            String prompt = invocation.getArgument(0);
            String marker = "题目与候选考点数据：";
            int start = prompt.indexOf(marker) + marker.length();
            int end = prompt.indexOf("\n仅返回 JSON", start);
            JsonNode items = MAPPER.readTree(prompt.substring(start, end).strip());
            ObjectNode root = MAPPER.createObjectNode();
            ArrayNode matches = root.putArray("matches");
            for (JsonNode item : items) {
                ObjectNode match = matches.addObject();
                match.put("questionId", item.path("questionId").asLong());
                match.putArray("pointIds")
                        .add(item.path("candidates").path(0).path("pointId").asLong());
                match.put("reason", "二元组候选匹配");
            }
            return root;
        });
    }

    private List<Long> questionIdsInPrompt(String prompt) {
        try {
            String marker = "题目与候选考点数据：";
            String data = prompt.substring(prompt.indexOf(marker) + marker.length(),
                    prompt.indexOf("\n仅返回 JSON"));
            JsonNode array = MAPPER.readTree(data.strip());
            List<Long> ids = new ArrayList<>();
            for (JsonNode item : array) {
                ids.add(item.path("questionId").asLong());
            }
            return ids;
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }

    private List<PackPoint> pointsUpdated() {
        ArgumentCaptor<PackPoint> captor = ArgumentCaptor.forClass(PackPoint.class);
        verify(packPointMapper, org.mockito.Mockito.atLeastOnce()).updateById(captor.capture());
        return captor.getAllValues();
    }

    private static PackPoint point(long id, String name, int order) {
        PackPoint point = new PackPoint();
        point.setId(id);
        point.setPackId(100L);
        point.setSection("第一章");
        point.setPointName(name);
        point.setConclusion(name + "的结论");
        point.setOrderIndex(order);
        return point;
    }

    private static Material material(long id, MaterialType type, String title) {
        Material material = new Material();
        material.setId(id);
        material.setMaterialType(type);
        material.setTitle(title);
        material.setStatus("READY");
        return material;
    }

    private static Question question(long id, long materialId, String stem) {
        Question question = new Question();
        question.setId(id);
        question.setMaterialId(materialId);
        question.setStem(stem);
        question.setQuestionType("简答");
        return question;
    }
}
