package com.sujistudy.llm;

import java.util.Locale;

public enum ModelCapability {
    CHAT, ASR, OCR, EMBEDDING;

    public static ModelCapability from(String raw) {
        try {
            return valueOf(raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("不支持的模型能力类型");
        }
    }
}
