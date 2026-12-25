package com.sujistudy.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.llm.LlmSupport;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AlignerAgentTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final LlmSupport llmSupport = mock(LlmSupport.class);

    @Test
    void filtersModelSelectionsAndFallsBackForMissingPoints() throws Exception {
        when(llmSupport.completeJson(anyString())).thenReturn(objectMapper.readTree("""
                {"alignments":[
                    {"index":99,"evidenceIndexes":[0]},
                    {"index":0,"evidenceIndexes":[-1,99,5,2,2,0,1]},
                    {"index":2,"evidenceIndexes":[]}
                ]}
                """));
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);
        ctx.putState("outline", List.of(point("拥塞窗口"), point("滑动窗口"), point("慢启动")));
        ctx.putState("evidence", List.of(
                evidence("LECTURE_PAGE", "拥塞窗口由发送方维护"),
                evidence("LECTURE_PAGE", "拥塞窗口限制在途数据"),
                evidence("LECTURE_PAGE", "拥塞窗口随确认报文增长"),
                evidence("LECTURE_PAGE", "拥塞窗口在丢包后缩小"),
                evidence("LECTURE_PAGE", "拥塞窗口与接收窗口共同限制发送速率"),
                evidence("LECTURE_PAGE", "滑动窗口允许连续发送多个分组")));

        JsonNode result = objectMapper.readTree(new AlignerAgent(llmSupport).execute(ctx));

        assertEquals(3, result.size());
        assertEquals(List.of("拥塞窗口随确认报文增长", "拥塞窗口由发送方维护"),
                result.get(0).path("evidence").findValuesAsText("snippet"));
        assertEquals(List.of("滑动窗口允许连续发送多个分组"),
                result.get(1).path("evidence").findValuesAsText("snippet"));
        assertTrue(result.get(2).path("evidence").isEmpty());
        assertEquals(result, objectMapper.valueToTree(ctx.getState("aligned")));
    }

    @Test
    void ranksEqualBigramHitsByFullSnippetLengthThenIndex() {
        String excerpt = "拥塞窗口限制在途数据。";
        String longSnippet = excerpt + "📘".repeat(150);
        List<Map<String, String>> evidence = List.of(
                evidence("LECTURE_PAGE", longSnippet),
                evidence("LECTURE_PAGE", excerpt),
                evidence("LECTURE_PAGE", excerpt));

        List<AlignerAgent.Candidate> candidates =
                AlignerAgent.retrieve("拥塞窗口", evidence, AlignerAgent.questionIndexes(evidence));

        assertEquals(List.of(1, 2, 0), candidates.stream().map(AlignerAgent.Candidate::index).toList());
        assertEquals(List.of(3, 3, 3), candidates.stream().map(AlignerAgent.Candidate::score).toList());
        assertEquals(List.of(excerpt, excerpt, excerpt),
                candidates.stream().map(AlignerAgent.Candidate::snippet).toList());
        assertEquals(3.0 / Math.log1p(longSnippet.length()), candidates.get(2).rankScore());
    }

    @Test
    void appendsAvailableQuestionCandidatesOnlyWhenTopFiveHasNone() {
        String point = "拥塞窗口";
        List<Map<String, String>> evidence = new ArrayList<>(Collections.nCopies(5,
                evidence("LECTURE_PAGE", "拥塞窗口由发送方维护。")));
        assertEquals(List.of(0, 1, 2, 3, 4), candidateIndexes(point, evidence));

        evidence.add(evidence("PAST_EXAM", ""));
        evidence.add(evidence("QUIZ", "检测到丢包后应如何调整拥塞窗口？"));
        assertEquals(List.of(0, 1, 2, 3, 4, 6), candidateIndexes(point, evidence));

        evidence.set(0, evidence("ASSIGNMENT", "拥塞窗口如何调整？"));
        assertEquals(List.of(0, 1, 2, 3, 4), candidateIndexes(point, evidence));
    }

    @Test
    void usesPointSpecificExcerptsAndRejectsPointsOutsideEachBatch() throws Exception {
        String congestionWindow = "拥塞窗口由发送方维护。";
        String slowStartWindow = "慢启动在收到确认后增大拥塞窗口。";
        String lecture = "略".repeat(150) + "。 、" + congestionWindow + "略".repeat(270) + "；"
                + slowStartWindow + "末".repeat(270);
        String questionSentence = "题".repeat(250) + "？";
        String question = questionSentence + "省略".repeat(40) + "。";
        List<Map<String, String>> evidence = new ArrayList<>();
        evidence.add(evidence("LECTURE_PAGE", lecture));
        for (int i = 0; i < 5; i++) {
            evidence.add(evidence("LECTURE_PAGE", "滑动窗口由接收方维护"));
        }
        evidence.add(evidence("ASSIGNMENT", question));
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);
        List<Map<String, String>> outline = new ArrayList<>(Collections.nCopies(11, point("拥塞窗口")));
        outline.set(1, point("慢启动"));
        ctx.putState("outline", outline);
        ctx.putState("evidence", evidence);
        List<String> prompts = new ArrayList<>();
        when(llmSupport.completeJson(anyString())).thenAnswer(call -> {
            prompts.add(call.getArgument(0));
            return objectMapper.readTree(prompts.size() == 1
                    ? """
                        {"alignments":[{"index":0,"evidenceIndexes":[6]},{"index":1,"evidenceIndexes":[0]},
                                       {"index":10,"evidenceIndexes":[6]}]}
                        """
                    : """
                        {"alignments":[{"index":0,"evidenceIndexes":[1]}]}
                        """);
        });

        JsonNode result = objectMapper.readTree(new AlignerAgent(llmSupport).execute(ctx));

        assertEquals(2, prompts.size());
        assertTrue(prompts.get(0).contains("P9: 拥塞窗口"));
        assertFalse(prompts.get(0).contains("P10:"));
        assertTrue(prompts.get(1).contains("P10: 拥塞窗口"));
        assertTrue(prompts.get(0).contains("E0: " + congestionWindow + "\n"));
        assertTrue(prompts.get(0).contains("P1: 慢启动\nE0: " + slowStartWindow + "\n"));
        assertTrue(prompts.get(0).contains("E6: " + questionSentence + "\n"));
        assertFalse(prompts.get(0).contains("E5:"));
        assertEquals(List.of(questionSentence), result.get(0).path("evidence").findValuesAsText("snippet"));
        assertEquals(List.of(slowStartWindow), result.get(1).path("evidence").findValuesAsText("snippet"));
        JsonNode storedEvidence = objectMapper.valueToTree(ctx.getState("aligned"));
        JsonNode storedLecture = storedEvidence.get(10).path("evidence").get(0);
        String storedSnippet = storedLecture.path("snippet").asText();
        assertEquals(congestionWindow, storedSnippet);
        assertTrue(storedSnippet.length() <= 260);
        assertFalse(lecture.startsWith(storedSnippet));
        assertEquals("LECTURE_PAGE", storedLecture.path("evType").asText());
        assertEquals("1", storedLecture.path("materialId").asText());
        assertEquals(evidence.get(0).get("locatorJson"), storedLecture.path("locatorJson").asText());
        assertEquals(lecture, evidence.get(0).get("snippet"));
        assertEquals(result, storedEvidence);
    }

    @Test
    void cutsIncompleteParentheticalWhenNoSentenceEndFits() throws Exception {
        String relevant = "前".repeat(40) + "拥塞窗口由发送方维护";
        String lecture = "略".repeat(80) + relevant + "（" + "补充".repeat(130) + "）";
        when(llmSupport.completeJson(anyString())).thenReturn(objectMapper.createObjectNode());
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);
        ctx.putState("outline", List.of(point("拥塞窗口")));
        ctx.putState("evidence", List.of(evidence("LECTURE_PAGE", " "), evidence("LECTURE_PAGE", lecture)));

        JsonNode result = objectMapper.readTree(new AlignerAgent(llmSupport).execute(ctx));

        assertEquals(List.of(relevant), result.get(0).path("evidence").findValuesAsText("snippet"));
    }

    @Test
    void alignsEvidenceBeyondLegacy120CapAndMoreThan40Questions() throws Exception {
        List<Map<String, String>> evidence = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            evidence.add(Map.of("evType", "VIDEO_ASR", "snippet", "前置视频一号片段内容编号" + i,
                    "materialId", "1", "locatorJson", "{\"materialId\":1,\"startMs\":" + (i * 1000) + ",\"endMs\":" + (i * 1000 + 500) + "}"));
        }
        evidence.add(Map.of("evType", "VIDEO_ASR", "snippet", "第五视频后半段讲解了红黑树旋转平衡调整原则。",
                "materialId", "5", "locatorJson", "{\"materialId\":5,\"startMs\":3000000,\"endMs\":3020000}"));
        for (int q = 1; q <= 45; q++) {
            evidence.add(Map.of("evType", "PAST_EXAM",
                    "snippet", "历年真题第" + q + "题考查常规概念定义。",
                    "materialId", "9", "locatorJson", "{\"materialId\":9,\"question\":\"" + q + "\"}"));
        }
        evidence.add(Map.of("evType", "PAST_EXAM",
                "snippet", "真题第四十六题专门考查迪杰斯特拉最短路径松弛条件。",
                "materialId", "9", "locatorJson", "{\"materialId\":9,\"question\":\"46\"}"));

        when(llmSupport.completeJson(anyString())).thenReturn(objectMapper.readTree("""
                {"alignments":[
                    {"index":0,"evidenceIndexes":[150]},
                    {"index":1,"evidenceIndexes":[196]}
                ]}
                """));
        HarnessContext ctx = new HarnessContext("run-large", List.of(1L, 5L, 9L), false);
        ctx.putState("outline", List.of(point("红黑树旋转平衡"), point("迪杰斯特拉最短路径")));
        ctx.putState("evidence", evidence);

        JsonNode result = objectMapper.readTree(new AlignerAgent(llmSupport).execute(ctx));

        assertEquals(2, result.size());
        assertEquals("5", result.get(0).path("evidence").get(0).path("materialId").asText());
        assertEquals("9", result.get(1).path("evidence").get(0).path("materialId").asText());
        assertTrue(result.get(0).path("evidence").get(0).path("snippet").asText().contains("红黑树旋转平衡"));
        assertTrue(result.get(1).path("evidence").get(0).path("snippet").asText().contains("迪杰斯特拉最短路径"));
    }

    private static List<Integer> candidateIndexes(String point, List<Map<String, String>> evidence) {
        return AlignerAgent.retrieve(point, evidence, AlignerAgent.questionIndexes(evidence)).stream()
                .map(AlignerAgent.Candidate::index).toList();
    }

    private static Map<String, String> point(String name) {
        return Map.of("section", "传输层", "point", name);
    }

    private static Map<String, String> evidence(String type, String snippet) {
        return Map.of("evType", type, "snippet", snippet, "materialId", "1",
                "locatorJson", "{\"materialId\":1}");
    }
}
