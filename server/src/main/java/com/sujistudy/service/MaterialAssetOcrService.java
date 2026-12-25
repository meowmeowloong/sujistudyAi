package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.rag.MaterialIndexService;
import com.sujistudy.storage.StorageProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@Service
public class MaterialAssetOcrService {

    private static final Logger LOGGER = LoggerFactory.getLogger(MaterialAssetOcrService.class);
    static final int DEFAULT_MAX_IMAGES = 20;
    static final int MAX_BATCH_IMAGES = 200;
    private static final String OCR_PROMPT = "你是课程资料图片文字转写助手。请按阅读顺序完整转写图片中的题干、选项、公式关键内容、表格或知识点文字；"
            + "忽略网站水印、头像与装饰性图标。只输出文字，不要解释或总结。如果图片中没有可读文字，只输出：无法识别";

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper blockMapper;
    private final StorageProvider storageProvider;
    private final ImageTextRecognizer imageTextRecognizer;
    private final MaterialIndexService materialIndexService;
    private QuestionExtractionService questionExtractionService;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired(required = false)
    public void setQuestionExtractionService(QuestionExtractionService questionExtractionService) {
        this.questionExtractionService = questionExtractionService;
    }

    @Autowired
    public MaterialAssetOcrService(MaterialMapper materialMapper, MaterialBlockMapper blockMapper,
                                   StorageProvider storageProvider,
                                   @Nullable ImageTextRecognizer imageTextRecognizer,
                                   @Nullable MaterialIndexService materialIndexService) {
        this.materialMapper = materialMapper;
        this.blockMapper = blockMapper;
        this.storageProvider = storageProvider;
        this.imageTextRecognizer = imageTextRecognizer;
        this.materialIndexService = materialIndexService;
    }

    /**
     * 批量或单张识别 Markdown 压缩包解压出的材料资产图片。
     * 所有外部 OCR 调用均在数据库事务外执行，每识别完一张立即更新对应 IMAGE 块元数据，避免 SQLite 单连接阻塞与中断丢进度。
     */
    public AssetOcrResult recognizeAssets(Long materialId, @Nullable Integer maxImages,
                                          @Nullable String targetFilename, boolean force) {
        return recognizeAssets(materialId, maxImages, targetFilename, force, false);
    }

    public AssetOcrResult recognizeAssets(Long materialId, @Nullable Integer maxImages,
                                          @Nullable String targetFilename, boolean force, boolean retryFailed) {
        if (materialId == null || materialId <= 0) {
            throw new IllegalArgumentException("材料 ID 必须大于 0");
        }
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            throw new ExtractionService.MaterialNotFoundException("材料不存在");
        }
        if (imageTextRecognizer == null) {
            throw new IllegalStateException("视觉识别能力未启用，请检查视觉模型配置");
        }
        int limit = clampLimit(maxImages);
        String prefix = "materials/" + materialId + "/assets/";
        List<MaterialBlock> blocks = blockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .eq(MaterialBlock::getBlockType, "IMAGE")
                .orderByAsc(MaterialBlock::getBlockIndex));
        if (blocks == null || blocks.isEmpty()) {
            return new AssetOcrResult(materialId, 0, 0, 0, 0, 0);
        }

        Map<String, ArchiveImportService.ImageAnchor> anchors = loadMarkdownAnchors(material.getObjectKey());
        int total = 0;
        int recognized = 0;
        int skipped = 0;
        int failed = 0;
        int attempted = 0;
        int remaining = 0;
        boolean targetMatched = false;

        for (MaterialBlock block : blocks) {
            ObjectNode meta = parseAssetMeta(block.getText(), prefix);
            if (meta == null) {
                continue;
            }
            String objectKey = meta.path("objectKey").asText("");
            String filename = meta.path("filename").asText(objectKey.substring(prefix.length()));
            if (targetFilename != null && !targetFilename.isBlank()) {
                if (!targetFilename.equals(filename)) {
                    continue;
                }
                targetMatched = true;
            }
            total++;

            boolean metaChanged = enrichAnchor(meta, anchors.get(objectKey));
            String existingOcr = meta.path("ocrText").asText("");
            String existingStatus = meta.path("ocrStatus").asText("");
            boolean alreadyProcessed = !existingOcr.isBlank()
                    || "EMPTY".equals(existingStatus)
                    || (!retryFailed && "FAILED".equals(existingStatus));
            if (!force && alreadyProcessed) {
                if (metaChanged) {
                    persistMeta(block, meta);
                }
                skipped++;
                continue;
            }
            if (attempted >= limit) {
                if (metaChanged) {
                    persistMeta(block, meta);
                }
                remaining++;
                continue;
            }
            attempted++;
            try {
                byte[] bytes;
                try (InputStream in = storageProvider.getObject(objectKey)) {
                    bytes = in.readAllBytes();
                }
                Optional<String> result = imageTextRecognizer.recognize(bytes, contentTypeFor(objectKey), OCR_PROMPT);
                String text = result == null ? "" : result.orElse("").strip();
                if (!text.isBlank()) {
                    meta.put("ocrText", text);
                    meta.put("ocrStatus", "DONE");
                    recognized++;
                } else {
                    meta.put("ocrStatus", "EMPTY");
                    skipped++;
                }
                meta.put("ocrUpdatedAt", Instant.now().toString());
                persistMeta(block, meta);
            } catch (RuntimeException | IOException exception) {
                LOGGER.warn("材料 {} 图片 {} OCR 失败", materialId, filename, exception);
                meta.put("ocrStatus", "FAILED");
                meta.put("ocrUpdatedAt", Instant.now().toString());
                persistMeta(block, meta);
                failed++;
            }
        }

        if (targetFilename != null && !targetFilename.isBlank() && !targetMatched) {
            throw new ExtractionService.MaterialNotFoundException("未找到指定图片：" + targetFilename);
        }

        if (recognized > 0 && questionExtractionService != null) {
            MaterialType type = material.getMaterialType();
            if (type == MaterialType.PAST_EXAM || type == MaterialType.QUIZ || type == MaterialType.ASSIGNMENT) {
                try {
                    questionExtractionService.extract(materialId);
                } catch (RuntimeException exception) {
                    LOGGER.warn("材料 {} 图片 OCR 后重新抽取题目失败", materialId, exception);
                }
            }
        }
        if (recognized > 0 && materialIndexService != null) {
            try {
                materialIndexService.indexMaterial(materialId);
            } catch (RuntimeException exception) {
                LOGGER.warn("材料 {} 图片 OCR 后重建索引失败", materialId, exception);
            }
        }
        return new AssetOcrResult(materialId, recognized, skipped, failed, remaining, total);
    }

    private Map<String, ArchiveImportService.ImageAnchor> loadMarkdownAnchors(String objectKey) {
        if (objectKey == null || !objectKey.endsWith(".md")) {
            return Map.of();
        }
        try (InputStream in = storageProvider.getObject(objectKey)) {
            if (in == null) {
                return Map.of();
            }
            String markdown = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return ArchiveImportService.locateImageAnchors(markdown);
        } catch (RuntimeException | IOException exception) {
            LOGGER.warn("读取 {} 定位图片位置失败", objectKey, exception);
            return Map.of();
        }
    }

    private ObjectNode parseAssetMeta(String raw, String prefix) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode parsed = json.readTree(raw);
            if (!(parsed instanceof ObjectNode node)) {
                return null;
            }
            String objectKey = node.path("objectKey").asText("");
            if (!objectKey.startsWith(prefix)) {
                return null;
            }
            return node;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static boolean enrichAnchor(ObjectNode meta, ArchiveImportService.ImageAnchor anchor) {
        if (anchor == null) {
            return false;
        }
        boolean changed = false;
        if (!meta.has("lineNo")) {
            meta.put("lineNo", anchor.lineNo());
            changed = true;
        }
        if ((!meta.has("section") || meta.path("section").asText("").isBlank())
                && anchor.section() != null && !anchor.section().isBlank()) {
            meta.put("section", anchor.section());
            changed = true;
        }
        if ((!meta.has("anchorText") || meta.path("anchorText").asText("").isBlank())
                && anchor.anchorText() != null && !anchor.anchorText().isBlank()) {
            meta.put("anchorText", anchor.anchorText());
            changed = true;
        }
        return changed;
    }

    private void persistMeta(MaterialBlock block, ObjectNode meta) {
        try {
            block.setText(json.writeValueAsString(meta));
            blockMapper.updateById(block);
        } catch (IOException exception) {
            throw new IllegalStateException("图片元数据序列化失败", exception);
        }
    }

    private static int clampLimit(Integer maxImages) {
        if (maxImages == null) {
            return DEFAULT_MAX_IMAGES;
        }
        return Math.max(1, Math.min(MAX_BATCH_IMAGES, maxImages));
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

    public record AssetOcrResult(Long materialId, int recognized, int skipped, int failed, int remaining, int total) {
    }
}
