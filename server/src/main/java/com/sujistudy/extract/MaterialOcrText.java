package com.sujistudy.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.MaterialBlock;

import java.io.IOException;

/**
 * 统一读取 IMAGE 类型材料块 JSON 元数据中的 OCR 识别文字，供检索、采集与抽题复用。
 */
public final class MaterialOcrText {

    private static final ObjectMapper JSON = new ObjectMapper();

    private MaterialOcrText() {
    }

    public static String rawOcrText(MaterialBlock block) {
        if (block == null || !"IMAGE".equals(block.getBlockType())) {
            return null;
        }
        String raw = block.getText();
        if (raw == null || raw.isBlank() || !raw.contains("ocrText")) {
            return null;
        }
        try {
            JsonNode meta = JSON.readTree(raw);
            String ocrText = meta.path("ocrText").asText("").strip();
            return ocrText.isEmpty() ? null : ocrText;
        } catch (IOException ignored) {
            return null;
        }
    }

    public static String formattedOcrText(MaterialBlock block) {
        if (block == null || !"IMAGE".equals(block.getBlockType())) {
            return null;
        }
        String raw = block.getText();
        if (raw == null || raw.isBlank() || !raw.contains("ocrText")) {
            return null;
        }
        try {
            JsonNode meta = JSON.readTree(raw);
            String ocrText = meta.path("ocrText").asText("").strip();
            if (ocrText.isEmpty()) {
                return null;
            }
            String section = meta.path("section").asText("").strip();
            String prefix = section.isEmpty() ? "[图片识别文字]\n" : "[图片识别 · " + section + "]\n";
            return prefix + ocrText;
        } catch (IOException ignored) {
            return null;
        }
    }

    public static MaterialBlock toIndexBlock(MaterialBlock block) {
        String formatted = formattedOcrText(block);
        if (formatted == null) {
            return null;
        }
        MaterialBlock copy = new MaterialBlock();
        copy.setId(block.getId());
        copy.setMaterialId(block.getMaterialId());
        copy.setBlockType("PARAGRAPH");
        copy.setPageNo(block.getPageNo());
        copy.setSlideNo(block.getSlideNo());
        copy.setBlockIndex(block.getBlockIndex());
        copy.setText(formatted);
        return copy;
    }
}
