package com.sujistudy.harness;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.extract.TextNormalizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class HarvesterAgent implements HarnessAgent {
    private static final Pattern STEM_WHITESPACE = Pattern.compile("[\\s\\p{javaWhitespace}]+",
            Pattern.UNICODE_CHARACTER_CLASS);

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final QuestionMapper questionMapper;
    private final VideoSegmentMapper videoSegmentMapper;
    private final VideoFrameMapper videoFrameMapper;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public HarvesterAgent(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                          QuestionMapper questionMapper, VideoSegmentMapper videoSegmentMapper,
                          VideoFrameMapper videoFrameMapper) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.questionMapper = questionMapper;
        this.videoSegmentMapper = videoSegmentMapper;
        this.videoFrameMapper = videoFrameMapper;
    }

    @Override
    public AgentRole role() {
        return AgentRole.HARVESTER;
    }

    @Override
    public String execute(HarnessContext ctx) {
        List<Map<String, String>> evidence = new ArrayList<>();
        Set<String> seenStems = new HashSet<>();
        try {
            for (Long id : ctx.materialIds()) {
                Material material = materialMapper.selectById(id);
                if (material == null) {
                    continue;
                }

                MaterialType type = material.getMaterialType();
                if (type == MaterialType.LECTURE_PDF || type == MaterialType.SLIDE) {
                    Map<Integer, StringBuilder> pageText = new LinkedHashMap<>();
                    for (MaterialBlock block : materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                            .eq(MaterialBlock::getMaterialId, id)
                            .in(MaterialBlock::getBlockType, "PARAGRAPH", "TITLE", "TABLE")
                            .orderByAsc(MaterialBlock::getBlockIndex))) {
                        Integer page = block.getPageNo();
                        if (page == null && type == MaterialType.SLIDE) {
                            page = block.getSlideNo();
                        }
                        String text = TextNormalizer.normalize(block.getText());
                        if (page != null && text != null && !text.isBlank()) {
                            if (pageText.size() == 40 && !pageText.containsKey(page)) {
                                continue;
                            }
                            StringBuilder snippet = pageText.computeIfAbsent(page, key -> new StringBuilder());
                            if (snippet.length() >= 600) {
                                continue;
                            }
                            if (snippet.length() > 0) {
                                snippet.append(' ');
                            }
                            snippet.append(text, 0, Math.min(text.length(), 600 - snippet.length()));
                        }
                    }
                    for (Map.Entry<Integer, StringBuilder> entry : pageText.entrySet()) {
                        evidence.add(evidenceRow("LECTURE_PAGE", id, Map.of("materialId", id, "page", entry.getKey()),
                                entry.getValue().toString()));
                    }
                } else if (type == MaterialType.VIDEO) {
                    for (VideoSegment segment : videoSegmentMapper.selectList(Wrappers.<VideoSegment>lambdaQuery()
                            .eq(VideoSegment::getMaterialId, id)
                            .orderByAsc(VideoSegment::getStartMs)
                            .last("LIMIT 60"))) {
                        Map<String, Object> locator = new LinkedHashMap<>();
                        locator.put("materialId", id);
                        locator.put("startMs", segment.getStartMs());
                        locator.put("endMs", segment.getEndMs());
                        if (segment.getSpeaker() != null) {
                            locator.put("speaker", segment.getSpeaker());
                        }
                        evidence.add(evidenceRow("VIDEO_ASR", id, locator, segment.getText()));
                    }
                    if (material.getDurationSec() != null) {
                        long durationMs = material.getDurationSec() * 1000L;
                        for (VideoFrame frame : videoFrameMapper.selectList(Wrappers.<VideoFrame>lambdaQuery()
                                .eq(VideoFrame::getMaterialId, id)
                                .orderByAsc(VideoFrame::getTsMs)
                                .last("LIMIT 60"))) {
                            long startMs = frame.getTsMs();
                            long endMs = Math.min(startMs + 3000, durationMs);
                            if (endMs > startMs) {
                                evidence.add(evidenceRow("VIDEO_OCR", id, Map.of("materialId", id,
                                        "startMs", startMs, "endMs", endMs), frame.getText()));
                            }
                        }
                    }
                } else if (type == MaterialType.QUIZ || type == MaterialType.PAST_EXAM
                        || type == MaterialType.ASSIGNMENT) {
                    List<Question> questions = questionMapper.selectList(Wrappers.<Question>lambdaQuery()
                            .eq(Question::getMaterialId, id).orderByAsc(Question::getBlockIndex));
                    String evType = type.name();
                    for (Question question : questions.subList(0, Math.min(40, questions.size()))) {
                        String stem = TextNormalizer.normalize(question.getStem());
                        if (stem == null || stem.strip().length() < 6
                                || !seenStems.add(STEM_WHITESPACE.matcher(stem).replaceAll(""))) {
                            continue;
                        }
                        Map<String, Object> locator = new LinkedHashMap<>();
                        locator.put("materialId", id);
                        locator.put("question", question.getQuestionNo());
                        evidence.add(evidenceRow(evType, id, locator, stem));
                    }
                }
            }
            ctx.putState("evidence", evidence);
            return objectMapper.writeValueAsString(evidence);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize evidence", e);
        }
    }

    private Map<String, String> evidenceRow(String evType, Long id, Map<String, Object> locator, String text)
            throws JsonProcessingException {
        return Map.of("evType", evType, "materialId", String.valueOf(id),
                "locatorJson", objectMapper.writeValueAsString(locator),
                "snippet", text == null ? "" : truncate(text, 600));
    }

    private static String truncate(String s, int n) {
        return s != null && s.length() > n ? s.substring(0, n) : s;
    }
}
