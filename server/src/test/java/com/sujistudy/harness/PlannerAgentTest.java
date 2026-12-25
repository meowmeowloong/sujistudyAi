package com.sujistudy.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PlannerAgentTest {
    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final MaterialBlockMapper materialBlockMapper = mock(MaterialBlockMapper.class);
    private final QuestionMapper questionMapper = mock(QuestionMapper.class);
    private final VideoSegmentMapper videoSegmentMapper = mock(VideoSegmentMapper.class);
    private final VideoFrameMapper videoFrameMapper = mock(VideoFrameMapper.class);
    private final LlmSupport llmSupport = mock(LlmSupport.class);
    private final PlannerAgent planner = new PlannerAgent(materialMapper, materialBlockMapper,
            questionMapper, videoSegmentMapper, videoFrameMapper, llmSupport);

    @BeforeEach
    void stubOutline() throws Exception {
        when(llmSupport.completeJson(anyString())).thenReturn(new ObjectMapper().readTree("""
                {"sections":[{"title":"传输层","points":["滑动窗口机制"]}]}
                """));
    }

    @Test
    void includesAssignmentQuestionsInPrompt() {
        stubMaterial(1L, MaterialType.ASSIGNMENT);
        when(questionMapper.selectList(any())).thenReturn(List.of(
                question("1", "滑动窗口如何限制在途数据？"),
                question("2", "重传计时器何时启动？")));

        String prompt = capturePrompt(1L);

        assertTrue(prompt.contains("[题库 materialId=1]"));
        assertTrue(prompt.contains("题号:1 题干:滑动窗口如何限制在途数据？"));
        assertTrue(prompt.contains("题号:2 题干:重传计时器何时启动？"));
    }

    @Test
    void includesTimestampedSpeechAndFrameTextInPrompt() {
        stubMaterial(2L, MaterialType.VIDEO);
        when(videoSegmentMapper.selectList(any())).thenReturn(List.of(
                segment(0, 1_000, " "), segment(12_500, 25_900, "介绍滑动窗口")));
        when(videoFrameMapper.selectList(any())).thenReturn(List.of(
                frame(30_000, "窗口变化示意图"), frame(31_000, null)));

        String prompt = capturePrompt(2L);

        assertTrue(prompt.endsWith("[视频 materialId=2]\n语音 00:12-00:25 介绍滑动窗口\n画面 00:30 窗口变化示意图"));
    }

    @Test
    void includesVideoAndLectureInSamePrompt() {
        stubMaterial(2L, MaterialType.VIDEO);
        stubMaterial(3L, MaterialType.LECTURE_PDF);
        when(videoSegmentMapper.selectList(any())).thenReturn(List.of(segment(0, 5_000, "滑动窗口讲解")));
        MaterialBlock block = new MaterialBlock();
        block.setText("滑动窗口定义");
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(block));

        String prompt = capturePrompt(2L, 3L);

        assertTrue(prompt.contains("[视频 materialId=2]\n语音 00:00-00:05 滑动窗口讲解"));
        assertTrue(prompt.contains("[讲义 materialId=3]\n滑动窗口定义"));
    }

    @Test
    void keepsSpeechAndLateFramesWithinBoundedContextWithoutDroppingTailFrames() {
        stubMaterial(2L, MaterialType.VIDEO);
        when(videoSegmentMapper.selectList(any())).thenReturn(List.of(segment(0, 5_000, "语".repeat(6_000))));
        when(videoFrameMapper.selectList(any())).thenReturn(List.of(
                frame(30_000, "图".repeat(6_000)), frame(40_000, "后续画面")));

        String prompt = capturePrompt(2L);

        assertTrue(prompt.contains("语音 00:00-00:05 语"));
        assertTrue(prompt.contains("画面 00:30 图"));
        assertTrue(prompt.contains("画面 00:40 后续画面"));
        assertTrue(prompt.length() <= PlannerAgent.MAX_BATCH_CONTEXT_CHARS + 2_000);
    }

    @Test
    void plansAllFiveLongVideosAndThreeMultiPageLecturesWithoutDroppingLateMaterialsOrVideoTails() throws Exception {
        java.util.List<Long> allIds = java.util.List.of(101L, 102L, 103L, 104L, 105L, 201L, 202L, 203L, 301L);
        for (long id = 101L; id <= 105L; id++) {
            stubMaterial(id, MaterialType.VIDEO);
        }
        for (long id = 201L; id <= 203L; id++) {
            stubMaterial(id, MaterialType.LECTURE_PDF);
        }
        stubMaterial(301L, MaterialType.PAST_EXAM);

        java.util.concurrent.atomic.AtomicInteger videoSegCalls = new java.util.concurrent.atomic.AtomicInteger();
        when(videoSegmentMapper.selectList(any())).thenAnswer(call -> {
            long videoId = 101L + videoSegCalls.getAndIncrement();
            java.util.List<VideoSegment> segs = new java.util.ArrayList<>();
            for (int i = 0; i < 120; i++) {
                long start = i * 30_000L;
                segs.add(segment(start, start + 25_000L,
                        "视频" + videoId + "第" + i + "段语音核心机制讲解" + "内".repeat(120)));
            }
            return segs;
        });
        java.util.concurrent.atomic.AtomicInteger videoFrameCalls = new java.util.concurrent.atomic.AtomicInteger();
        when(videoFrameMapper.selectList(any())).thenAnswer(call -> {
            long videoId = 101L + videoFrameCalls.getAndIncrement();
            java.util.List<VideoFrame> frames = new java.util.ArrayList<>();
            for (int i = 0; i < 60; i++) {
                long ts = i * 60_000L;
                frames.add(frame(ts, "视频" + videoId + "第" + i + "帧板书要点" + "板".repeat(80)));
            }
            return frames;
        });
        java.util.concurrent.atomic.AtomicInteger lectureCalls = new java.util.concurrent.atomic.AtomicInteger();
        when(materialBlockMapper.selectList(any())).thenAnswer(call -> {
            long lecId = 201L + lectureCalls.getAndIncrement();
            java.util.List<MaterialBlock> blocks = new java.util.ArrayList<>();
            for (int p = 1; p <= 60; p++) {
                MaterialBlock b = new MaterialBlock();
                b.setMaterialId(lecId);
                b.setPageNo(p);
                b.setBlockIndex(p);
                b.setText("讲义" + lecId + "第" + p + "页核心原理阐述" + "讲".repeat(260));
                blocks.add(b);
            }
            return blocks;
        });
        when(questionMapper.selectList(any())).thenAnswer(call -> {
            java.util.List<Question> questions = new java.util.ArrayList<>();
            for (int q = 1; q <= 80; q++) {
                questions.add(question(String.valueOf(q), "真题第" + q + "题关于协议核心机制的分析" + "题".repeat(60)));
            }
            return questions;
        });

        ObjectMapper mapper = new ObjectMapper();
        java.util.List<String> capturedPrompts = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        when(llmSupport.completeJson(anyString())).thenAnswer(call -> {
            String prompt = call.getArgument(0);
            capturedPrompts.add(prompt);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("materialId=(\\d+)").matcher(prompt);
            java.util.Set<String> seen = new java.util.LinkedHashSet<>();
            while (m.find()) {
                seen.add(m.group(1));
            }
            var root = mapper.createObjectNode();
            var sections = root.putArray("sections");
            var section = sections.addObject();
            section.put("title", "综合章节");
            var points = section.putArray("points");
            for (String mid : seen) {
                points.add("材料" + mid + "核心考点");
            }
            return root;
        });

        HarnessContext ctx = new HarnessContext("run-multi", allIds, false);
        planner.execute(ctx);

        assertTrue(capturedPrompts.size() >= 2, "多材料大上下文应分批规划");
        String combined = String.join("\n", capturedPrompts);
        for (String prompt : capturedPrompts) {
            assertTrue(prompt.length() <= PlannerAgent.MAX_BATCH_CONTEXT_CHARS + 2_000,
                    "单批 prompt 不应超预算: " + prompt.length());
        }
        for (Long id : allIds) {
            assertTrue(combined.contains("materialId=" + id), "缺少 materialId=" + id);
        }
        for (long id = 101L; id <= 105L; id++) {
            assertTrue(combined.contains("视频" + id + "第119段语音"), "缺少长视频后段语音 materialId=" + id);
            assertTrue(combined.contains("视频" + id + "第59帧板书"), "缺少长视频后段画面 materialId=" + id);
        }
        for (long id = 201L; id <= 203L; id++) {
            assertTrue(combined.contains("讲义" + id + "第60页核心原理"), "缺少讲义末页 materialId=" + id);
        }
        assertTrue(combined.contains("题号:80"), "缺少第 80 题（超过旧 60 题截断线）");

        @SuppressWarnings("unchecked")
        java.util.List<java.util.Map<String, String>> outline =
                (java.util.List<java.util.Map<String, String>>) ctx.getState("outline");
        for (Long id : allIds) {
            assertTrue(outline.stream().anyMatch(entry -> ("材料" + id + "核心考点").equals(entry.get("point"))),
                    "最终大纲缺少 materialId=" + id);
        }
    }

    private void stubMaterial(long id, MaterialType type) {
        Material material = new Material();
        material.setId(id);
        material.setMaterialType(type);
        when(materialMapper.selectById(id)).thenReturn(material);
    }

    private String capturePrompt(Long... ids) {
        planner.execute(new HarnessContext("run-test", List.of(ids), false));
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llmSupport).completeJson(prompt.capture());
        return prompt.getValue();
    }

    private static Question question(String number, String stem) {
        Question question = new Question();
        question.setQuestionNo(number);
        question.setStem(stem);
        return question;
    }

    @Test
    void cleanPointNameStripsColonExplanationAndKeepsDetail() {
        var cleaned = PlannerAgent.cleanPointName("光纤传输介质特性：光纤以全反射传输光信号，抗电磁干扰强且传输距离远。");
        assertEquals("光纤传输介质特性", cleaned.title());
        assertEquals("光纤以全反射传输光信号，抗电磁干扰强且传输距离远。", cleaned.detail());

        var shortTitle = PlannerAgent.cleanPointName("停止等待协议机制");
        assertEquals("停止等待协议机制", shortTitle.title());
        assertEquals(null, shortTitle.detail());
    }

    @Test
    void reorganizeOutlineMergesSectionsAndPreservesOmittedPoints() throws Exception {
        LlmSupport llm = mock(LlmSupport.class);
        when(llm.completeJson(anyString())).thenReturn(new ObjectMapper().readTree("""
                {"sections":[{"title":"第4章 数据链路层","ids":[1]}]}
                """));
        PlannerAgent planner = new PlannerAgent(
                mock(MaterialMapper.class), mock(MaterialBlockMapper.class), mock(QuestionMapper.class),
                mock(VideoSegmentMapper.class), mock(VideoFrameMapper.class), llm);

        var result = planner.reorganizeOutline(List.of(
                Map.of("section", "传输层", "point", "TCP拥塞控制"),
                Map.of("section", "数据链路层流量控制", "point", "停止等待协议：每发一帧等待确认")));

        assertEquals(2, result.size());
        assertEquals("第4章 数据链路层", result.get(0).get("section"));
        assertEquals("停止等待协议", result.get(0).get("point"));
        assertEquals("TCP拥塞控制", result.get(1).get("point"));
    }

    private static VideoSegment segment(long startMs, long endMs, String text) {
        VideoSegment segment = new VideoSegment();
        segment.setStartMs(startMs);
        segment.setEndMs(endMs);
        segment.setText(text);
        return segment;
    }

    private static VideoFrame frame(long tsMs, String text) {
        VideoFrame frame = new VideoFrame();
        frame.setTsMs(tsMs);
        frame.setText(text);
        return frame;
    }
}
