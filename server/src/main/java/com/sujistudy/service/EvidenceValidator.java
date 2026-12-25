package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

@Component
public class EvidenceValidator {

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final QuestionMapper questionMapper;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public EvidenceValidator(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                             QuestionMapper questionMapper) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.questionMapper = questionMapper;
    }

    public record Validation(boolean valid, String reason) {}

    public Validation validate(String evType, String locatorJson) {
        if (locatorJson == null || locatorJson.isBlank()) {
            return invalid("定位信息为空");
        }
        JsonNode locator;
        try {
            locator = objectMapper.readTree(locatorJson);
        } catch (JsonProcessingException exception) {
            return invalid("定位信息无法解析");
        }
        long materialId = locator.path("materialId").asLong(0);
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            return invalid("材料不存在：" + materialId);
        }
        if (evType == null) {
            return invalid("未知证据类型");
        }

        switch (evType.toUpperCase(Locale.ROOT)) {
            case "LECTURE_PAGE", "SLIDE" -> {
                int page = locator.path("page").asInt(locator.path("slide").asInt(0));
                if (page < 1) {
                    return invalid("页码缺失");
                }
                Integer limit = material.getPageCount();
                if (limit == null) {
                    limit = maxPageNo(materialId, "page");
                }
                if (limit == null) {
                    limit = maxPageNo(materialId, "slide");
                }
                if (limit == null) {
                    return invalid("缺少页数信息");
                }
                if (page > limit) {
                    return invalid("页码越界：" + page + "/" + limit);
                }
            }
            case "VIDEO_ASR", "VIDEO_OCR" -> {
                long start = locator.path("startMs").asLong(-1);
                long end = locator.path("endMs").asLong(-1);
                if (start < 0 || end <= start) {
                    return invalid("时间戳范围非法");
                }
                Integer durationSec = material.getDurationSec();
                if (durationSec == null) {
                    return invalid("缺少视频时长");
                }
                long durationMs = durationSec * 1000L;
                if (end > durationMs) {
                    return invalid("时间戳超出视频时长：" + end + "/" + durationMs);
                }
            }
            case "QUIZ", "PAST_EXAM", "ASSIGNMENT" -> {
                String questionNo = locator.path("question").asText("");
                if (questionNo.isBlank()) {
                    return invalid("题号缺失");
                }
                Long count = questionMapper.selectCount(Wrappers.<Question>lambdaQuery()
                        .eq(Question::getMaterialId, materialId)
                        .eq(Question::getQuestionNo, questionNo));
                if (count == null || count == 0) {
                    return invalid("题号不存在：" + questionNo);
                }
            }
            default -> {
                return invalid("未知证据类型");
            }
        }
        return new Validation(true, null);
    }

    private Integer maxPageNo(long materialId, String field) {
        boolean slide = "slide".equals(field);
        List<MaterialBlock> blocks = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .orderByDesc(slide ? MaterialBlock::getSlideNo : MaterialBlock::getPageNo)
                .last("limit 1"));
        if (blocks.isEmpty()) {
            return null;
        }
        MaterialBlock block = blocks.get(0);
        return slide ? block.getSlideNo() : block.getPageNo();
    }

    private Validation invalid(String reason) {
        return new Validation(false, reason);
    }
}
