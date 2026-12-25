package com.sujistudy.harness;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HarvesterAgentTest {
    @Test
    void includesTableBlocksInLectureEvidence() throws Exception {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"),
                MaterialBlock.class);
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
        HarvesterAgent harvester = new HarvesterAgent(materialMapper, blockMapper, mock(QuestionMapper.class),
                mock(VideoSegmentMapper.class), mock(VideoFrameMapper.class));
        Material material = new Material();
        material.setMaterialType(MaterialType.LECTURE_PDF);
        when(materialMapper.selectById(42L)).thenReturn(material);
        MaterialBlock table = new MaterialBlock();
        table.setBlockType("TABLE");
        table.setPageNo(1);
        table.setText("协议\t用途");
        when(blockMapper.selectList(any())).thenReturn(List.of(table));

        JsonNode evidence = new ObjectMapper().readTree(
                harvester.execute(new HarnessContext("run-test", List.of(42L), false)));

        assertEquals("协议\t用途", evidence.get(0).path("snippet").asText());
        var query = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(blockMapper).selectList(query.capture());
        query.getValue().getSqlSegment();
        assertTrue(query.getValue().getParamNameValuePairs().containsValue("TABLE"));
    }

    @Test
    void addsOptionalSpeakerToVideoLocatorAndKeepsTheOriginalSnippet() throws Exception {
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        VideoSegmentMapper segmentMapper = mock(VideoSegmentMapper.class);
        HarvesterAgent harvester = new HarvesterAgent(materialMapper, mock(MaterialBlockMapper.class),
                mock(QuestionMapper.class), segmentMapper, mock(VideoFrameMapper.class));

        long materialId = 42L;
        Material material = new Material();
        material.setMaterialType(MaterialType.VIDEO);
        when(materialMapper.selectById(materialId)).thenReturn(material);

        VideoSegment withSpeaker = new VideoSegment();
        withSpeaker.setStartMs(100L);
        withSpeaker.setEndMs(300L);
        withSpeaker.setText("原始转写文本");
        withSpeaker.setSpeaker("1");
        VideoSegment legacySegment = new VideoSegment();
        legacySegment.setStartMs(300L);
        legacySegment.setEndMs(500L);
        legacySegment.setText("早期转写文本");
        when(segmentMapper.selectList(any())).thenReturn(List.of(withSpeaker, legacySegment));

        ObjectMapper json = new ObjectMapper();
        JsonNode evidence = json.readTree(harvester.execute(new HarnessContext("run-test", List.of(materialId), false)));
        assertEquals("VIDEO_ASR", evidence.get(0).path("evType").asText());
        assertEquals("原始转写文本", evidence.get(0).path("snippet").asText());
        assertEquals(json.readTree("""
                {"materialId":42,"startMs":100,"endMs":300,"speaker":"1"}
                """), json.readTree(evidence.get(0).path("locatorJson").asText()));
        assertFalse(json.readTree(evidence.get(1).path("locatorJson").asText()).has("speaker"));
    }

    @ParameterizedTest
    @CsvSource({"ASSIGNMENT, ASSIGNMENT", "QUIZ, QUIZ", "PAST_EXAM, PAST_EXAM"})
    void harvestsQuestionWithItsMaterialType(MaterialType materialType, String expectedEvType) {
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        QuestionMapper questionMapper = mock(QuestionMapper.class);
        HarvesterAgent harvester = new HarvesterAgent(materialMapper, mock(MaterialBlockMapper.class),
                questionMapper, mock(VideoSegmentMapper.class), mock(VideoFrameMapper.class));

        long materialId = 42L;
        Material material = new Material();
        material.setId(materialId);
        material.setMaterialType(materialType);
        when(materialMapper.selectById(materialId)).thenReturn(material);

        Question question = new Question();
        question.setMaterialId(materialId);
        question.setQuestionNo("1");
        question.setStem("How does a sliding window work?");
        when(questionMapper.selectList(any())).thenReturn(List.of(question));

        HarnessContext ctx = new HarnessContext("run-test", List.of(materialId), false);
        harvester.execute(ctx);

        JsonNode evidence = new ObjectMapper().valueToTree(ctx.getState("evidence"));
        assertEquals(1, evidence.size());
        assertEquals(expectedEvType, evidence.get(0).path("evType").asText());
        assertEquals(Long.toString(materialId), evidence.get(0).path("materialId").asText());
    }

    @Test
    void harvestsFullLongVideoTimelineAllLecturePagesAndAllQuestionsWithoutLegacyCaps() throws Exception {
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
        QuestionMapper questionMapper = mock(QuestionMapper.class);
        VideoSegmentMapper segmentMapper = mock(VideoSegmentMapper.class);
        VideoFrameMapper frameMapper = mock(VideoFrameMapper.class);
        HarvesterAgent harvester = new HarvesterAgent(materialMapper, blockMapper, questionMapper,
                segmentMapper, frameMapper);

        Material video = new Material();
        video.setId(10L);
        video.setMaterialType(MaterialType.VIDEO);
        video.setDurationSec(3600);
        when(materialMapper.selectById(10L)).thenReturn(video);

        Material lecture = new Material();
        lecture.setId(20L);
        lecture.setMaterialType(MaterialType.LECTURE_PDF);
        when(materialMapper.selectById(20L)).thenReturn(lecture);

        Material exam = new Material();
        exam.setId(30L);
        exam.setMaterialType(MaterialType.PAST_EXAM);
        when(materialMapper.selectById(30L)).thenReturn(exam);

        java.util.List<VideoSegment> segments = new java.util.ArrayList<>();
        for (int i = 0; i < 150; i++) {
            VideoSegment s = new VideoSegment();
            s.setId((long) i + 1);
            s.setStartMs(i * 20_000L);
            s.setEndMs(i * 20_000L + 15_000L);
            s.setText("第" + i + "段语音知识点讲解内容");
            segments.add(s);
        }
        when(segmentMapper.selectList(any())).thenReturn(segments);

        java.util.List<com.sujistudy.entity.VideoFrame> frames = new java.util.ArrayList<>();
        for (int i = 0; i < 90; i++) {
            com.sujistudy.entity.VideoFrame f = new com.sujistudy.entity.VideoFrame();
            f.setId((long) i + 1);
            f.setTsMs(i * 35_000L);
            f.setText("第" + i + "帧核心公式板书");
            frames.add(f);
        }
        when(frameMapper.selectList(any())).thenReturn(frames);

        java.util.List<MaterialBlock> blocks = new java.util.ArrayList<>();
        for (int p = 1; p <= 65; p++) {
            MaterialBlock b = new MaterialBlock();
            b.setBlockType(p == 65 ? "LIST" : "PARAGRAPH");
            b.setPageNo(p);
            b.setBlockIndex(p);
            b.setText("讲义第" + p + "页的重要定义与性质");
            blocks.add(b);
        }
        when(blockMapper.selectList(any())).thenReturn(blocks);

        java.util.List<Question> questions = new java.util.ArrayList<>();
        for (int q = 1; q <= 75; q++) {
            Question question = new Question();
            question.setMaterialId(30L);
            question.setQuestionNo(String.valueOf(q));
            question.setBlockIndex(q);
            question.setStem("历年真题第" + q + "题详细题干描述");
            questions.add(question);
        }
        when(questionMapper.selectList(any())).thenReturn(questions);

        ObjectMapper json = new ObjectMapper();
        JsonNode evidence = json.readTree(harvester.execute(new HarnessContext("run-full", List.of(10L, 20L, 30L), false)));

        boolean hasLateAsr = false;
        boolean hasLateOcr = false;
        boolean hasPage65 = false;
        boolean hasQuestion75 = false;
        for (JsonNode row : evidence) {
            String evType = row.path("evType").asText();
            String snippet = row.path("snippet").asText();
            JsonNode locator = json.readTree(row.path("locatorJson").asText());
            if ("VIDEO_ASR".equals(evType) && snippet.contains("第149段语音")) {
                hasLateAsr = locator.path("endMs").asLong() > 2_900_000L;
            }
            if ("VIDEO_OCR".equals(evType) && snippet.contains("第89帧核心公式")) {
                hasLateOcr = locator.path("startMs").asLong() > 3_000_000L;
            }
            if ("LECTURE_PAGE".equals(evType) && locator.path("page").asInt() == 65) {
                hasPage65 = snippet.contains("讲义第65页");
            }
            if ("PAST_EXAM".equals(evType) && "75".equals(locator.path("question").asText())) {
                hasQuestion75 = snippet.contains("历年真题第75题");
            }
        }
        assertTrue(hasLateAsr, "长视频后段语音不应被 LIMIT 60 截断");
        assertTrue(hasLateOcr, "长视频后段画面不应被 LIMIT 60 截断");
        assertTrue(hasPage65, "讲义第 65 页（含 LIST 块）不应被 40 页上限截断");
        assertTrue(hasQuestion75, "题库第 75 题不应被 40 题上限截断");
    }
}
