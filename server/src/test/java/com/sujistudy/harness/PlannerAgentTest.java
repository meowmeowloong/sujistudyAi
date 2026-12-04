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
    void sharesVideoLengthLimitAcrossSpeechAndFrames() {
        stubMaterial(2L, MaterialType.VIDEO);
        when(videoSegmentMapper.selectList(any())).thenReturn(List.of(segment(0, 5_000, "语".repeat(6_000))));
        when(videoFrameMapper.selectList(any())).thenReturn(List.of(
                frame(30_000, "图".repeat(6_000)), frame(40_000, "后续画面")));

        String prompt = capturePrompt(2L);

        String header = "[视频 materialId=2]\n";
        String video = prompt.substring(prompt.indexOf(header) + header.length());
        assertEquals(12_000, video.length());
        assertTrue(video.contains("画面 00:30 图"));
        assertFalse(video.contains("后续画面"));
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
