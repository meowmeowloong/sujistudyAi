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
}
