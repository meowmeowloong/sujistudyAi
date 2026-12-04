package com.sujistudy.a2a;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.sujistudy.entity.Pack;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.PackMapper;

import java.util.ArrayList;
import java.util.List;

public final class A2aMessages {
    static final String EXAM_PREP_PACK = "exam-prep-pack";
    static final String MOCK_PAPER = "mock-paper";

    private A2aMessages() {
    }

    static String skill(JsonNode message) {
        validateEnvelope(message);
        JsonNode metadata = message.path("metadata");
        String skill = optionalText(metadata, "skill", "message.metadata.skill");
        if (skill == null) {
            if (metadata.has("materialIds")) {
                return EXAM_PREP_PACK;
            }
            if (metadata.has("runId")) {
                return MOCK_PAPER;
            }
        }
        if (!EXAM_PREP_PACK.equals(skill) && !MOCK_PAPER.equals(skill)) {
            throw A2aException.invalidParams("message.metadata.skill", "需要指定有效技能");
        }
        return skill;
    }

    static ParsedMessage parse(JsonNode message, String skill, MaterialMapper materials, PackMapper packs) {
        if (!skill(message).equals(skill)) {
            throw A2aException.invalidParams("message.metadata.skill", "技能不匹配");
        }
        ParsedMessage parsed = readInputs(message, skill);
        for (Long id : parsed.materialIds()) {
            if (materials.selectById(id) == null) {
                throw A2aException.invalidParams("message.metadata.materialIds", "材料不存在：" + id);
            }
        }
        if (MOCK_PAPER.equals(skill) && packs.selectOne(Wrappers.<Pack>lambdaQuery()
                .eq(Pack::getRunId, parsed.runId())) == null) {
            throw A2aException.invalidParams("message.metadata.runId", "尚未生成复习笔记");
        }
        return parsed;
    }

    static ParsedMessage readInputs(JsonNode message, String skill) {
        JsonNode metadata = message.path("metadata");
        String description = optionalText(metadata, "mockPaperDescription", "message.metadata.mockPaperDescription");
        if (MOCK_PAPER.equals(skill)) {
            String runId = optionalText(metadata, "runId", "message.metadata.runId");
            if (runId == null || runId.isBlank()) {
                throw A2aException.invalidParams("message.metadata.runId", "需要提供 runId");
            }
            return new ParsedMessage(message, skill, List.of(), runId, description);
        }

        JsonNode ids = metadata.path("materialIds");
        String field = "message.metadata.materialIds";
        if (!ids.isArray() || ids.isEmpty()) {
            throw A2aException.invalidParams(field, "需要提供非空材料编号数组");
        }
        List<Long> materialIds = new ArrayList<>();
        for (JsonNode id : ids) {
            if (!id.isIntegralNumber() || !id.canConvertToLong()) {
                throw A2aException.invalidParams(field, "材料编号必须是整数");
            }
            materialIds.add(id.longValue());
        }
        return new ParsedMessage(message, skill, List.copyOf(materialIds), null, description);
    }

    private static void validateEnvelope(JsonNode message) {
        if (message == null || !message.isObject()) {
            throw A2aException.invalidParams("message", "需要提供消息对象");
        }
        if (!"ROLE_USER".equals(message.path("role").textValue())) {
            throw A2aException.invalidParams("message.role", "必须为 ROLE_USER");
        }
        JsonNode parts = message.path("parts");
        if (!parts.isArray() || parts.isEmpty()) {
            throw A2aException.invalidParams("message.parts", "需要提供非空 parts 数组");
        }
        for (JsonNode part : parts) {
            if (part.has("raw") || part.has("url")) {
                throw A2aException.contentTypeNotSupported("不支持文件类型入参");
            }
            boolean text = part.has("text");
            boolean data = part.has("data");
            if (!part.isObject() || text == data || (text && !part.path("text").isTextual()) || part.has("kind")) {
                throw A2aException.invalidParams("message.parts", "每个 part 必须包含 text 或 data");
            }
        }
        if (message.has("metadata") && !message.path("metadata").isObject()) {
            throw A2aException.invalidParams("message.metadata", "必须为对象");
        }
        String contextId = optionalText(message, "contextId", "message.contextId");
        if (contextId != null && contextId.length() > 64) {
            throw A2aException.invalidParams("message.contextId", "长度不能超过 64");
        }
        if (message.has("kind")) {
            throw A2aException.invalidParams("message.kind", "A2A 1.0 消息不支持 kind");
        }
    }

    private static String optionalText(JsonNode node, String name, String field) {
        JsonNode value = node.path(name);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw A2aException.invalidParams(field, "必须为字符串");
        }
        return value.textValue();
    }

    public record ParsedMessage(JsonNode messageJson, String skill, List<Long> materialIds, String runId,
                                String mockPaperDescription) {
    }
}
