package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.storage.StorageProvider;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class QuestionImageOcrService {

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper blockMapper;
    private final QuestionMapper questionMapper;
    private final StorageProvider storageProvider;
    private final ImageTextRecognizer imageTextRecognizer;
    private final ObjectMapper json = new ObjectMapper();

    public QuestionImageOcrService(MaterialMapper materialMapper, MaterialBlockMapper blockMapper,
                                   QuestionMapper questionMapper, StorageProvider storageProvider,
                                   ImageTextRecognizer imageTextRecognizer) {
        this.materialMapper = materialMapper;
        this.blockMapper = blockMapper;
        this.questionMapper = questionMapper;
        this.storageProvider = storageProvider;
        this.imageTextRecognizer = imageTextRecognizer;
    }

    public OcrResult recognizeQuestionImages(Long materialId, Long questionId) {
        Material material = materialMapper.selectById(materialId);
        Question question = questionMapper.selectById(questionId);
        if (material == null || question == null || !materialId.equals(question.getMaterialId())) {
            throw new IllegalArgumentException("题目不存在");
        }
        List<String> refs = imageRefs(question);
        if (refs.isEmpty()) {
            throw new IllegalArgumentException("该题没有关联图片");
        }
        Map<String, MaterialBlock> blocks = imageBlocks(materialId);
        List<String> recognized = new ArrayList<>();
        Set<String> seenText = new HashSet<>();
        Exception lastFailure = null;
        boolean cachedAvailable = false;
        int skipped = 0;
        for (String ref : refs) {
            MaterialBlock block = blocks.get(ref);
            if (block == null) {
                skipped++;
                continue;
            }
            try {
                String text = cachedText(block);
                if (text != null && !text.isBlank()) {
                    cachedAvailable = true;
                }
                if (text == null) {
                    String objectKey = objectKey(block);
                    byte[] bytes;
                    try (InputStream in = storageProvider.getObject(objectKey)) {
                        bytes = in.readAllBytes();
                    }
                    text = imageTextRecognizer.recognize(bytes, contentType(objectKey)).orElse("");
                    if (!text.isBlank()) {
                        cacheText(block, text);
                    }
                }
                if (text.isBlank() || !seenText.add(text)
                        || question.getStem() != null && question.getStem().contains(text)) {
                    skipped++;
                    continue;
                }
                recognized.add(text);
            } catch (RuntimeException | IOException exception) {
                skipped++;
                lastFailure = exception;
            }
        }
        if (recognized.isEmpty()) {
            if (cachedAvailable) {
                return new OcrResult(questionId, 0, skipped);
            }
            throw new IllegalStateException("题目图片识别失败，请检查视觉模型配置后重试", lastFailure);
        }
        String stem = question.getStem() == null || question.getStem().isBlank()
                ? String.join("\n\n", recognized)
                : question.getStem().strip() + "\n\n" + String.join("\n\n", recognized);
        Question update = new Question();
        update.setId(questionId);
        update.setStem(stem);
        questionMapper.updateById(update);
        return new OcrResult(questionId, recognized.size(), skipped);
    }

    private static List<String> imageRefs(Question question) {
        if (question.getImageRefsJson() == null || question.getImageRefsJson().isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = new ObjectMapper().readTree(question.getImageRefsJson());
            List<String> refs = new ArrayList<>();
            if (root.isArray()) {
                for (JsonNode ref : root) {
                    if (ref.isTextual() && !ref.asText().isBlank() && !refs.contains(ref.asText())) {
                        refs.add(ref.asText());
                    }
                }
            }
            return refs;
        } catch (IOException exception) {
            throw new IllegalStateException("题目图片关联信息无效", exception);
        }
    }

    private Map<String, MaterialBlock> imageBlocks(Long materialId) {
        List<MaterialBlock> blocks = blockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .eq(MaterialBlock::getBlockType, "IMAGE"));
        Map<String, MaterialBlock> result = new LinkedHashMap<>();
        for (MaterialBlock block : blocks) {
            try {
                JsonNode meta = json.readTree(block.getText());
                String objectKey = meta.path("objectKey").asText(null);
                if (objectKey == null || objectKey.isBlank()) {
                    continue;
                }
                result.put(objectKey, block);
                String originalRef = meta.path("originalRef").asText(null);
                if (originalRef != null && !originalRef.isBlank()) {
                    result.put(originalRef, block);
                }
                for (JsonNode alias : meta.path("aliases")) {
                    if (alias.isTextual() && !alias.asText().isBlank()) {
                        result.put(alias.asText(), block);
                    }
                }
            } catch (IOException ignored) {
                // 无法解析的图片块不参与识别。
            }
        }
        return result;
    }

    private String cachedText(MaterialBlock block) throws IOException {
        return json.readTree(block.getText()).path("ocrText").asText(null);
    }

    private void cacheText(MaterialBlock block, String text) throws IOException {
        ObjectNode meta = (ObjectNode) json.readTree(block.getText());
        meta.put("ocrText", text);
        block.setText(json.writeValueAsString(meta));
        blockMapper.updateById(block);
    }

    private static String objectKey(MaterialBlock block) {
        try {
            return new ObjectMapper().readTree(block.getText()).path("objectKey").asText("");
        } catch (IOException exception) {
            return "";
        }
    }

    private static String contentType(String objectKey) {
        int dot = objectKey.lastIndexOf('.');
        String extension = dot < 0 ? "" : objectKey.substring(dot + 1).toLowerCase(Locale.ROOT);
        return switch (extension) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            default -> "image/png";
        };
    }

    public record OcrResult(Long questionId, int recognizedImages, int skippedImages) {
    }
}
