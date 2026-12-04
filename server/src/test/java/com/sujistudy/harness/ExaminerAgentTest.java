package com.sujistudy.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.service.EvidenceValidator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExaminerAgentTest {

    @Test
    void dropsOutOfRangePairsAndPairsWithoutEvidenceAndLimitsEachSide() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        LlmSupport llmSupport = mock(LlmSupport.class);
        EvidenceValidator validator = mock(EvidenceValidator.class);
        QuickRefBuilder quickRefBuilder = mock(QuickRefBuilder.class);
        QuickRefBuilder.Candidate candidate = new QuickRefBuilder.Candidate(
                "这是一条来自讲义的定义。", "LECTURE_PAGE", locator(1));
        when(quickRefBuilder.candidates(List.of(1L))).thenReturn(List.of(candidate));
        JsonNode initialContrasts = objectMapper.readTree("""
                {"contrasts":[
                    {"title":"越界","leftName":"甲","leftDistinction":"说明","rightName":"未知","rightDistinction":"说明","leftIndex":0,"rightIndex":10},
                    {"title":"无有效出处","leftName":"甲","leftDistinction":"说明","rightName":"丁","rightDistinction":"说明","leftIndex":0,"rightIndex":3},
                    {"title":"同一考点","leftName":"甲","leftDistinction":"说明","rightName":"甲","rightDistinction":"说明","leftIndex":0,"rightIndex":0},
                    {"title":"左侧说明为空","leftName":"甲","leftDistinction":"","rightName":"乙","rightDistinction":"说明","leftIndex":0,"rightIndex":1},
                    {"title":"右侧说明只有空格","leftName":"甲","leftDistinction":"说明","rightName":"乙","rightDistinction":"   ","leftIndex":0,"rightIndex":1},
                    {"title":"甲乙","leftName":"甲","leftDistinction":"说明","rightName":"乙","rightDistinction":"说明","leftIndex":0,"rightIndex":1}
                ]}
                """);
        JsonNode extraContrasts = objectMapper.readTree("""
                {"contrasts":[
                    {"title":"重复配对","leftName":"乙","leftDistinction":"说明","rightName":"甲","rightDistinction":"说明","leftIndex":1,"rightIndex":0},
                    {"title":"甲丙","leftName":"甲","leftDistinction":"说明","rightName":"丙","rightDistinction":"说明","leftIndex":0,"rightIndex":2}
                ]}
                """);
        JsonNode picks = objectMapper.readTree("""
                {"picks":[99,-1,4294967296,0.0,true,"C0","0",0]}
                """);
        when(llmSupport.completeJson(anyString())).thenAnswer(call -> {
            String prompt = call.getArgument(0);
            if (prompt.contains("\"picks\"")) {
                return picks;
            }
            return prompt.contains("补足到 8 组") ? extraContrasts : initialContrasts;
        });
        when(validator.validate(eq("LECTURE_PAGE"), anyString()))
                .thenAnswer(call -> new EvidenceValidator.Validation(!call.getArgument(1, String.class)
                        .equals(locator(99)), null));
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);
        ctx.putState("aligned", List.of(point("甲", 99, 1, 2, 3), point("乙", 4, 5, 6),
                point("丙", 7), point("丁", 99), point("戊", 8), point("己", 9),
                point("庚", 10), point("辛", 11), point("壬", 12)));
        String longConclusion = "甲".repeat(120);
        ctx.putState("batches", List.of(new ClaimBatch("b1", List.of(
                new NoteClaim("第一章", "甲", longConclusion + "截断部分", List.of()),
                new NoteClaim("第一章", "乙", "乙的结论", List.of())), "VALID")));

        JsonNode result = objectMapper.readTree(new ExaminerAgent(llmSupport, validator, quickRefBuilder).execute(ctx));

        assertFalse(result.findValuesAsText("title").contains("左侧说明为空"));
        assertFalse(result.findValuesAsText("title").contains("右侧说明只有空格"));
        assertEquals(2, result.size());
        assertEquals("甲乙", result.get(0).path("title").asText());
        assertEquals(locator(1), result.get(0).path("leftEvidence").get(0).path("locatorJson").asText());
        assertEquals(2, result.get(0).path("leftEvidence").size());
        assertEquals(2, result.get(0).path("rightEvidence").size());
        assertEquals("甲丙", result.get(1).path("title").asText());
        assertEquals(2, result.get(1).path("leftEvidence").size());
        assertEquals(1, result.get(1).path("rightEvidence").size());
        assertEquals(result, objectMapper.valueToTree(ctx.getState("contrasts")));
        assertEquals(List.of(candidate), ctx.getState("quickRefs"));
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llmSupport, times(3)).completeJson(prompts.capture());
        List<String> calls = prompts.getAllValues();
        assertTrue(calls.get(0).contains("输出 8 到 10 组。"));
        assertTrue(calls.get(1).contains("补足到 8 组，排除已有编号对"));
        assertTrue(calls.get(1).contains("0:1"));
        assertTrue(calls.get(1).contains("已有标题：甲乙"));
        for (String prompt : calls.subList(0, 2)) {
            assertTrue(prompt.contains("各自的笔记结论"));
            assertTrue(prompt.contains("编号 0 | 第一章 | 甲 | " + longConclusion + "\n"));
            assertTrue(prompt.contains("编号 1 | 第一章 | 乙 | 乙的结论\n"));
            assertTrue(prompt.contains("编号 8 | 第一章 | 壬 | 无\n"));
            assertTrue(prompt.contains("编号范围 0 到 8"));
            assertFalse(prompt.contains("证据摘录"));
            assertFalse(prompt.contains("甲的出处"));
        }
        assertTrue(calls.get(2).contains("C0: " + candidate.content()));
        assertTrue(calls.get(2).contains("以数字序号开头的操作步骤"));
        assertTrue(calls.get(2).contains("cwnd"));
        assertTrue(calls.get(2).contains("ssthresh"));
        assertTrue(calls.get(2).contains("只有计算过程的句子"));
    }

    @Test
    void fillsEightPairsFromNotesWhenBothModelRoundsReturnOnePair() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        LlmSupport llmSupport = mock(LlmSupport.class);
        EvidenceValidator validator = mock(EvidenceValidator.class);
        QuickRefBuilder quickRefBuilder = mock(QuickRefBuilder.class);
        when(quickRefBuilder.candidates(List.of(1L))).thenReturn(List.of());
        var response = objectMapper.createObjectNode();
        response.putArray("contrasts").addObject().put("title", "模型配对")
                .put("leftName", "考点 1").put("leftDistinction", "说明")
                .put("rightName", "考点 2").put("rightDistinction", "说明")
                .put("leftIndex", 0).put("rightIndex", 1);
        when(llmSupport.completeJson(anyString())).thenReturn(response, response.deepCopy());
        when(validator.validate(eq("LECTURE_PAGE"), anyString()))
                .thenReturn(new EvidenceValidator.Validation(true, null));
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);
        List<String> names = List.of("考点 1", "考点 2", "考点 3", "考点 4", "考点 5",
                "考点 6", "考点 7", "考点 8", "拥塞控制算法甲", "拥塞控制算法乙");
        ctx.putState("aligned", IntStream.range(0, names.size())
                .mapToObj(i -> point(names.get(i), i + 1)).toList());
        ctx.putState("batches", List.of(new ClaimBatch("b1", names.stream()
                .map(name -> new NoteClaim("第一章", name, name + "的结论。后续说明！", List.of()))
                .toList(), "VALID")));

        JsonNode result = objectMapper.readTree(new ExaminerAgent(llmSupport, validator, quickRefBuilder).execute(ctx));

        assertEquals(8, result.size());
        assertEquals("模型配对", result.get(0).path("title").asText());
        assertEquals("拥塞控制算法甲与拥塞控制算法乙的区别", result.get(1).path("title").asText());
        assertEquals(8, result.findValuesAsText("title").stream().distinct().count());
        assertFalse(result.findValuesAsText("title").contains("考点 1与考点 2的区别"));
        for (JsonNode pair : result) {
            for (String side : List.of("left", "right")) {
                assertFalse(pair.path(side + "Desc").asText().isBlank());
                assertFalse(pair.path(side + "Evidence").isEmpty());
            }
        }
        assertEquals("拥塞控制算法甲的结论", result.get(1).path("leftDesc").asText());
        assertEquals("拥塞控制算法乙的结论", result.get(1).path("rightDesc").asText());
        verify(llmSupport, times(2)).completeJson(anyString());
    }

    @Test
    void skipsCrossSectionFallbackPairEvenWhenNamesShareBigrams() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        LlmSupport llmSupport = mock(LlmSupport.class);
        EvidenceValidator validator = mock(EvidenceValidator.class);
        QuickRefBuilder quickRefBuilder = mock(QuickRefBuilder.class);
        when(quickRefBuilder.candidates(List.of(1L))).thenReturn(List.of());
        when(llmSupport.completeJson(anyString())).thenReturn(objectMapper.readTree("{\"contrasts\":[]}"));
        when(validator.validate(eq("LECTURE_PAGE"), anyString()))
                .thenReturn(new EvidenceValidator.Validation(true, null));
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);
        ctx.putState("aligned", List.of(pointInSection("第一章", "滑动窗口流量控制", 1),
                pointInSection("第二章", "传输层端口的流量统计", 2)));
        ctx.putState("batches", List.of(new ClaimBatch("b1", List.of(
                new NoteClaim("第一章", "滑动窗口流量控制", "限制未确认的数据量。", List.of()),
                new NoteClaim("第二章", "传输层端口的流量统计", "按端口汇总流量。", List.of())), "VALID")));

        JsonNode result = objectMapper.readTree(new ExaminerAgent(llmSupport, validator, quickRefBuilder).execute(ctx));

        assertEquals(objectMapper.createArrayNode(), result);
    }

    @Test
    void fillsFromSameSectionPairs() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        LlmSupport llmSupport = mock(LlmSupport.class);
        EvidenceValidator validator = mock(EvidenceValidator.class);
        QuickRefBuilder quickRefBuilder = mock(QuickRefBuilder.class);
        when(quickRefBuilder.candidates(List.of(1L))).thenReturn(List.of());
        when(llmSupport.completeJson(anyString())).thenReturn(objectMapper.readTree("{\"contrasts\":[]}"));
        when(validator.validate(eq("LECTURE_PAGE"), anyString()))
                .thenReturn(new EvidenceValidator.Validation(true, null));
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);
        List<String> names = List.of("甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸");
        ctx.putState("aligned", IntStream.range(0, names.size())
                .mapToObj(i -> point(names.get(i), i + 1)).toList());
        ctx.putState("batches", List.of(new ClaimBatch("b1", names.stream()
                .map(name -> new NoteClaim("第一章", name, name + "的结论。", List.of()))
                .toList(), "VALID")));

        JsonNode result = objectMapper.readTree(new ExaminerAgent(llmSupport, validator, quickRefBuilder).execute(ctx));

        assertTrue(result.isArray());
        assertEquals(8, result.size());
        for (JsonNode pair : result) {
            for (String side : List.of("left", "right")) {
                assertFalse(pair.path(side + "Desc").asText().isBlank());
                assertFalse(pair.path(side + "Evidence").isEmpty());
            }
        }
        verify(llmSupport, times(2)).completeJson(anyString());
    }

    @Test
    void sendsAtMostThirtyPointsInOneRoundWhenEightPairsAreValid() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        LlmSupport llmSupport = mock(LlmSupport.class);
        EvidenceValidator validator = mock(EvidenceValidator.class);
        QuickRefBuilder quickRefBuilder = mock(QuickRefBuilder.class);
        var response = objectMapper.createObjectNode();
        var pairs = response.putArray("contrasts");
        for (int i = 14; i < 30; i += 2) {
            pairs.addObject().put("title", "配对 " + i)
                    .put("leftName", "甲").put("leftDistinction", "说明")
                    .put("rightName", "乙").put("rightDistinction", "说明")
                    .put("leftIndex", i).put("rightIndex", i + 1);
        }
        when(llmSupport.completeJson(anyString())).thenReturn(response);
        when(quickRefBuilder.candidates(List.of(1L))).thenReturn(List.of());
        when(validator.validate(eq("LECTURE_PAGE"), anyString()))
                .thenReturn(new EvidenceValidator.Validation(true, null));
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);
        ctx.putState("aligned", IntStream.rangeClosed(1, 31)
                .mapToObj(i -> point("考点 " + i, i)).toList());

        JsonNode result = objectMapper.readTree(new ExaminerAgent(llmSupport, validator, quickRefBuilder).execute(ctx));

        assertEquals(8, result.size());
        assertEquals(locator(30), result.get(7).path("rightEvidence").get(0).path("locatorJson").asText());
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llmSupport).completeJson(prompt.capture());
        assertTrue(prompt.getValue().contains("编号 29 | 第一章 | 考点 30 | 无\n"));
        assertFalse(prompt.getValue().contains("考点 31"));
    }

    @Test
    void acceptsStringIndices() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        LlmSupport llmSupport = mock(LlmSupport.class);
        EvidenceValidator validator = mock(EvidenceValidator.class);
        QuickRefBuilder quickRefBuilder = mock(QuickRefBuilder.class);
        when(quickRefBuilder.candidates(List.of(1L))).thenReturn(List.of());
        when(llmSupport.completeJson(anyString())).thenReturn(objectMapper.readTree("""
                {"contrasts":[{"title":"甲乙","leftName":"甲","leftDistinction":"说明","rightName":"乙","rightDistinction":"说明","leftIndex":"0","rightIndex":"1"}]}
                """));
        when(validator.validate(eq("LECTURE_PAGE"), anyString()))
                .thenReturn(new EvidenceValidator.Validation(true, null));
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);
        ctx.putState("aligned", List.of(point("甲", 1), point("乙", 2)));

        JsonNode result = objectMapper.readTree(new ExaminerAgent(llmSupport, validator, quickRefBuilder).execute(ctx));

        assertEquals(1, result.size());
        assertEquals("甲乙", result.get(0).path("title").asText());
        assertEquals(List.of(), ctx.getState("quickRefs"));
        verify(llmSupport, times(2)).completeJson(anyString());
    }

    @Test
    void keepsFirstTwoQuickRefsPerLocatorAcrossBatches() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        LlmSupport llmSupport = mock(LlmSupport.class);
        QuickRefBuilder quickRefBuilder = mock(QuickRefBuilder.class);
        List<QuickRefBuilder.Candidate> candidates = new ArrayList<>(IntStream.range(0, 41)
                .mapToObj(i -> new QuickRefBuilder.Candidate("候选 " + i, "LECTURE_PAGE", locator(1)))
                .toList());
        candidates.add(new QuickRefBuilder.Candidate("另一页", "LECTURE_PAGE", locator(2)));
        when(quickRefBuilder.candidates(List.of(1L))).thenReturn(candidates);
        when(llmSupport.completeJson(anyString())).thenReturn(
                objectMapper.readTree("{\"picks\":[2,0,1]}"),
                objectMapper.readTree("{\"picks\":[40,41]}"));
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), false);

        new ExaminerAgent(llmSupport, mock(EvidenceValidator.class), quickRefBuilder).execute(ctx);

        assertEquals(List.of(candidates.get(2), candidates.get(0), candidates.get(41)), ctx.getState("quickRefs"));
        verify(llmSupport, times(2)).completeJson(anyString());
    }

    private static Map<String, Object> point(String name, Integer... pages) {
        return pointInSection("第一章", name, pages);
    }

    private static Map<String, Object> pointInSection(String section, String name, Integer... pages) {
        return Map.of("section", section, "point", name, "evidence", List.of(pages).stream()
                .map(page -> Map.of("evType", "LECTURE_PAGE", "locatorJson", locator(page),
                        "snippet", name + "的出处", "materialId", "1"))
                .toList());
    }

    private static String locator(int page) {
        return "{\"materialId\":1,\"page\":" + page + "}";
    }
}
