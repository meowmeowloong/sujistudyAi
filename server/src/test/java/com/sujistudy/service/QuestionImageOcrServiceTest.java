package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.storage.StorageProvider;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QuestionImageOcrServiceTest {

    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
    private final QuestionMapper questionMapper = mock(QuestionMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final ImageTextRecognizer recognizer = mock(ImageTextRecognizer.class);
    private final QuestionImageOcrService service = new QuestionImageOcrService(
            materialMapper, blockMapper, questionMapper, storageProvider, recognizer);

    @BeforeEach
    void setUp() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, Material.class);
        TableInfoHelper.initTableInfo(assistant, MaterialBlock.class);
        TableInfoHelper.initTableInfo(assistant, Question.class);
        Material material = new Material();
        material.setId(5L);
        when(materialMapper.selectById(5L)).thenReturn(material);
        when(blockMapper.selectList(any())).thenReturn(List.of(
                imageBlock("assets/a.png", "materials/5/assets/a.png"),
                imageBlock("assets/b.png", "materials/5/assets/b.png")));
    }

    @Test
    void reusesCachedRecognitionWhenAnotherQuestionLinksTheSameImage() throws IOException {
        Question first = question(11L, "assets/a.png");
        Question second = question(12L, "assets/b.png");
        when(questionMapper.selectById(11L)).thenReturn(first);
        when(questionMapper.selectById(12L)).thenReturn(second);
        MaterialBlock shared = imageBlock("assets/a.png", "materials/5/assets/a.png");
        shared.setText("{\"originalRef\":\"assets/a.png\",\"aliases\":[\"assets/b.png\"],\"objectKey\":\"materials/5/assets/a.png\"}");
        when(blockMapper.selectList(any())).thenReturn(List.of(shared));
        when(storageProvider.getObject("materials/5/assets/a.png"))
                .thenReturn(new ByteArrayInputStream(new byte[]{1}), new ByteArrayInputStream(new byte[]{1}));
        when(recognizer.recognize(any(), eq("image/png"))).thenReturn(Optional.of("共享题干"));

        service.recognizeQuestionImages(5L, 11L);
        service.recognizeQuestionImages(5L, 12L);

        verify(recognizer, times(1)).recognize(any(), eq("image/png"));
        verify(blockMapper, times(1)).updateById(any(MaterialBlock.class));
    }

    @Test
    void recognizesOnlyImagesLinkedToTheSelectedQuestion() throws IOException {
        Question question = question(11L, "assets/a.png", "assets/b.png");
        when(questionMapper.selectById(11L)).thenReturn(question);
        when(storageProvider.getObject("materials/5/assets/a.png"))
                .thenReturn(new ByteArrayInputStream(new byte[]{1}));
        when(storageProvider.getObject("materials/5/assets/b.png"))
                .thenReturn(new ByteArrayInputStream(new byte[]{2}));
        when(recognizer.recognize(any(), eq("image/png")))
                .thenReturn(Optional.of("R3 需要运行 OSPF 与 BGP。"));

        QuestionImageOcrService.OcrResult result = service.recognizeQuestionImages(5L, 11L);

        assertThat(result.recognizedImages()).isEqualTo(1);
        assertThat(result.skippedImages()).isEqualTo(1);
        ArgumentCaptor<Question> update = ArgumentCaptor.forClass(Question.class);
        verify(questionMapper).updateById(update.capture());
        assertThat(update.getValue().getStem()).isEqualTo("题目\n\nR3 需要运行 OSPF 与 BGP。");
        verify(storageProvider, never()).getObject("materials/6/assets/a.png");
    }

    @Test
    void rejectsQuestionsFromAnotherMaterial() {
        when(questionMapper.selectById(11L)).thenAnswer(call -> {
            Question question = question(11L, "assets/a.png");
            question.setMaterialId(6L);
            return question;
        });

        assertThatThrownBy(() -> service.recognizeQuestionImages(5L, 11L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("题目不存在");
        verify(recognizer, never()).recognize(any(), any());
    }

    private static Question question(Long id, String... refs) {
        Question question = new Question();
        question.setId(id);
        question.setMaterialId(5L);
        question.setStem("题目");
        question.setImageRefsJson("[\"" + String.join("\",\"", refs) + "\"]");
        return question;
    }

    private static MaterialBlock imageBlock(String ref, String objectKey) {
        MaterialBlock block = new MaterialBlock();
        block.setMaterialId(5L);
        block.setBlockType("IMAGE");
        block.setText("{\"originalRef\":\"" + ref + "\",\"objectKey\":\"" + objectKey + "\"}");
        return block;
    }
}
