package com.sujistudy.service;

import com.sujistudy.entity.Material;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.model.MaterialType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EvidenceValidatorTest {

    @Mock private MaterialMapper materialMapper;
    @Mock private MaterialBlockMapper materialBlockMapper;
    @Mock private QuestionMapper questionMapper;
    @InjectMocks private EvidenceValidator evidenceValidator;

    @Test
    void pageOutOfRange() {
        Material material = stubMaterial(1L, MaterialType.LECTURE_PDF);
        material.setPageCount(80);

        var validation = evidenceValidator.validate("LECTURE_PAGE", "{\"materialId\":1,\"page\":120}");

        assertFalse(validation.valid());
        assertTrue(validation.reason().contains("页码越界"), validation.reason());
    }

    @Test
    void questionNotFound() {
        stubMaterial(11L, MaterialType.QUIZ);
        when(questionMapper.selectCount(any())).thenReturn(0L);

        var validation = evidenceValidator.validate("QUIZ", "{\"materialId\":11,\"question\":\"99\"}");

        assertFalse(validation.valid());
        assertTrue(validation.reason().contains("题号不存在"), validation.reason());
    }

    @Test
    void timestampBeyondDuration() {
        Material material = stubMaterial(1L, MaterialType.VIDEO);
        material.setDurationSec(2280);

        var validation = evidenceValidator.validate(
                "VIDEO_ASR", "{\"materialId\":1,\"startMs\":2490000,\"endMs\":2493000}");

        assertFalse(validation.valid());
        assertTrue(validation.reason().contains("时间戳超出"), validation.reason());
    }

    @Test
    void validLecturePage() {
        Material material = stubMaterial(14L, MaterialType.LECTURE_PDF);
        material.setPageCount(68);

        var validation = evidenceValidator.validate("LECTURE_PAGE", "{\"materialId\":14,\"page\":7}");

        assertTrue(validation.valid(), validation.reason());
    }

    @Test
    void validQuizQuestion() {
        stubMaterial(12L, MaterialType.PAST_EXAM);
        when(questionMapper.selectCount(any())).thenReturn(1L);

        var validation = evidenceValidator.validate("PAST_EXAM", "{\"materialId\":12,\"question\":\"①\"}");

        assertTrue(validation.valid(), validation.reason());
    }

    private Material stubMaterial(long id, MaterialType type) {
        Material material = new Material();
        material.setId(id);
        material.setMaterialType(type);
        when(materialMapper.selectById(id)).thenReturn(material);
        return material;
    }
}
