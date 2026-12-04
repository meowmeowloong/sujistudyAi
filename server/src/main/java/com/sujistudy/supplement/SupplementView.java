package com.sujistudy.supplement;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.PointSupplement;

import java.time.LocalDateTime;
import java.util.List;

public record SupplementView(Long id, Long pointId, SupplementMode mode, String content,
                             List<Source> sources, String model, LocalDateTime createdAt) {

    private static final TypeReference<List<Source>> SOURCE_LIST = new TypeReference<>() {};

    public static SupplementView from(PointSupplement row, ObjectMapper json) {
        try {
            return new SupplementView(row.getId(), row.getPointId(), row.getMode(), row.getContent(),
                    json.readValue(row.getSourcesJson(), SOURCE_LIST), row.getModel(), row.getCreatedAt());
        } catch (JsonProcessingException exception) {
            throw new SupplementException("读取 AI 补充来源失败，请重试。", exception);
        }
    }

    public record Source(int index, String title, String url, boolean cited) {
    }
}
