package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.rag.MaterialIndexService;
import com.sujistudy.storage.StorageProvider;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MaterialAssetOcrServiceTest {

    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final ImageTextRecognizer recognizer = mock(ImageTextRecognizer.class);
    private final MaterialIndexService indexService = mock(MaterialIndexService.class);
    private final MaterialAssetOcrService service = new MaterialAssetOcrService(
            materialMapper, blockMapper, storageProvider, recognizer, indexService);
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, Material.class);
        TableInfoHelper.initTableInfo(assistant, MaterialBlock.class);
    }

    @Test
    void recognizesPendingAssetsBackfillsPositionAndReindexes() throws Exception {
        Material material = new Material();
        material.setId(110L);
        material.setMaterialType(MaterialType.LECTURE_PDF);
        material.setObjectKey("materials/110/content.md");

        MaterialBlock first = new MaterialBlock();
        first.setId(1L);
        first.setMaterialId(110L);
        first.setBlockType("IMAGE");
        first.setBlockIndex(0);
        first.setText("{\"objectKey\":\"materials/110/assets/q1.png\",\"filename\":\"q1.png\"}");

        MaterialBlock second = new MaterialBlock();
        second.setId(2L);
        second.setMaterialId(110L);
        second.setBlockType("IMAGE");
        second.setBlockIndex(1);
        second.setText("{\"objectKey\":\"materials/110/assets/q2.png\",\"filename\":\"q2.png\",\"ocrText\":\"已识别\"}");

        String md = "## CRC 校验\n20计学\n![图1](materials/110/assets/q1.png)\n![图2](materials/110/assets/q2.png)";
        when(materialMapper.selectById(110L)).thenReturn(material);
        when(blockMapper.selectList(any())).thenReturn(List.of(first, second));
        when(storageProvider.getObject("materials/110/content.md"))
                .thenReturn(new ByteArrayInputStream(md.getBytes(StandardCharsets.UTF_8)));
        when(storageProvider.getObject("materials/110/assets/q1.png"))
                .thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3}));
        when(recognizer.recognize(any(), eq("image/png"), anyString()))
                .thenReturn(Optional.of("1. 求 CRC 校验码"));

        var result = service.recognizeAssets(110L, 10, null, false);

        assertThat(result.total()).isEqualTo(2);
        assertThat(result.recognized()).isEqualTo(1);
        assertThat(result.skipped()).isEqualTo(1);
        assertThat(result.failed()).isZero();
        assertThat(result.remaining()).isZero();

        var meta1 = json.readTree(first.getText());
        assertThat(meta1.path("ocrText").asText()).isEqualTo("1. 求 CRC 校验码");
        assertThat(meta1.path("ocrStatus").asText()).isEqualTo("DONE");
        assertThat(meta1.path("section").asText()).isEqualTo("CRC 校验");
        assertThat(meta1.path("anchorText").asText()).isEqualTo("20计学");
        assertThat(meta1.path("lineNo").asInt()).isEqualTo(3);

        var meta2 = json.readTree(second.getText());
        assertThat(meta2.path("section").asText()).isEqualTo("CRC 校验");
        assertThat(meta2.path("lineNo").asInt()).isEqualTo(4);

        verify(indexService).indexMaterial(110L);
    }

    @Test
    void skipsFailedImagesUnlessRetryFailedIsTrue() {
        Material material = new Material();
        material.setId(111L);
        material.setMaterialType(MaterialType.LECTURE_PDF);
        material.setObjectKey("materials/111/content.md");

        MaterialBlock failedBlock = new MaterialBlock();
        failedBlock.setId(1L);
        failedBlock.setMaterialId(111L);
        failedBlock.setBlockType("IMAGE");
        failedBlock.setBlockIndex(0);
        failedBlock.setText("{\"objectKey\":\"materials/111/assets/logo.png\",\"filename\":\"logo.png\",\"ocrStatus\":\"FAILED\"}");

        when(materialMapper.selectById(111L)).thenReturn(material);
        when(blockMapper.selectList(any())).thenReturn(List.of(failedBlock));

        var skipped = service.recognizeAssets(111L, 4, null, false, false);
        assertThat(skipped.skipped()).isEqualTo(1);
        assertThat(skipped.remaining()).isZero();
        assertThat(skipped.recognized()).isZero();
    }
}
