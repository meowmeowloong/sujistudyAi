package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.image.ImageDescription;
import com.sujistudy.image.ImageUnderstandingProvider;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.storage.StorageProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.util.List;
import java.util.Locale;

@Service
public class ImageUnderstandingService {

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final StorageProvider storageProvider;
    private final ImageUnderstandingProvider imageUnderstandingProvider;

    public ImageUnderstandingService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                                     StorageProvider storageProvider, ImageUnderstandingProvider imageUnderstandingProvider) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.storageProvider = storageProvider;
        this.imageUnderstandingProvider = imageUnderstandingProvider;
    }

    @Transactional
    public DescribeResult describeImages(Long materialId, Integer limit) {
        if (materialId == null || materialId <= 0) {
            throw new IllegalArgumentException("材料 ID 必须大于 0");
        }
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            throw new MaterialNotFoundException("材料不存在");
        }

        List<MaterialBlock> images = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .eq(MaterialBlock::getBlockType, "IMAGE")
                .orderByAsc(MaterialBlock::getBlockIndex));
        ObjectMapper objectMapper = new ObjectMapper();
        int max = (limit == null || limit <= 0) ? images.size() : Math.min(limit, images.size());
        int described = 0;
        int skipped = 0;
        for (int i = 0; i < max; i++) {
            MaterialBlock block = images.get(i);
            try {
                ObjectNode meta = (ObjectNode) objectMapper.readTree(block.getText());
                String objectKey = meta.path("objectKey").asText(null);
                if (objectKey == null || objectKey.isBlank() || meta.hasNonNull("description")) {
                    skipped++;
                    continue;
                }
                String contentType = contentTypeFor(objectKey);
                byte[] bytes;
                try (InputStream in = storageProvider.getObject(objectKey)) {
                    bytes = in.readAllBytes();
                }
                ImageDescription description = imageUnderstandingProvider.describe(bytes, contentType);
                meta.set("description", objectMapper.valueToTree(description));
                block.setText(objectMapper.writeValueAsString(meta));
                materialBlockMapper.updateById(block);
                described++;
            } catch (Exception exception) {
                skipped++;
            }
        }
        return new DescribeResult(materialId, described, skipped);
    }

    private static String contentTypeFor(String objectKey) {
        int dot = objectKey.lastIndexOf('.');
        String extension = dot < 0 ? "" : objectKey.substring(dot + 1).toLowerCase(Locale.ROOT);
        return switch (extension) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            default -> "image/png";
        };
    }

    public record DescribeResult(Long materialId, int described, int skipped) {
    }
}
