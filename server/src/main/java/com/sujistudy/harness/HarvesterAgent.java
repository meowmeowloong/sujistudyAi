package com.sujistudy.harness;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.extract.MaterialOcrText;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class HarvesterAgent implements HarnessAgent {
    private static final Pattern STEM_WHITESPACE = Pattern.compile("[\\s\\p{javaWhitespace}]+",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final int MAX_PAGE_SNIPPET_LENGTH = 800;
    private static final int MAX_SNIPPET_LENGTH = 800;
    private static final int DIRECT_VIDEO_SEGMENT_THRESHOLD = 60;
    private static final long MAX_MERGED_SEGMENT_GAP_MS = 15_000L;
    private static final long MAX_MERGED_SEGMENT_WINDOW_MS = 60_000L;
    private static final int MAX_MERGED_SEGMENT_CHARS = 500;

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
        List<Long> materialIds = ctx.materialIds() == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(
                ctx.materialIds().stream().filter(Objects::nonNull).toList()));
        try {
            for (Long id : materialIds) {
                Material material = materialMapper.selectById(id);
                if (material == null) {
                    continue;
                }

                MaterialType type = material.getMaterialType();
                if (type == MaterialType.LECTURE_PDF || type == MaterialType.SLIDE) {
                    harvestLectureOrSlide(id, type, evidence);
                } else if (type == MaterialType.VIDEO) {
                    harvestVideo(id, material, evidence);
                } else if (type == MaterialType.QUIZ || type == MaterialType.PAST_EXAM
                        || type == MaterialType.ASSIGNMENT) {
                    harvestQuestions(id, type, seenStems, evidence);
                }
            }
            ctx.putState("evidence", evidence);
            return objectMapper.writeValueAsString(evidence);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize evidence", e);
        }
    }

    private void harvestLectureOrSlide(Long id, MaterialType type, List<Map<String, String>> evidence)
            throws JsonProcessingException {
        Map<Integer, StringBuilder> pageText = new LinkedHashMap<>();
        List<MaterialBlock> blocks = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, id)
                .in(MaterialBlock::getBlockType, "PARAGRAPH", "TITLE", "TABLE", "LIST", "IMAGE")
                .orderByAsc(MaterialBlock::getBlockIndex));
        if (blocks == null) {
            return;
        }
        for (MaterialBlock block : blocks) {
            if (block == null) {
                continue;
            }
            boolean isImage = "IMAGE".equals(block.getBlockType());
            String rawText = isImage ? MaterialOcrText.formattedOcrText(block) : block.getText();
            if (rawText == null || rawText.isBlank()) {
                continue;
            }
            Integer page = block.getPageNo() != null ? block.getPageNo()
                    : (block.getSlideNo() != null ? block.getSlideNo() : (isImage ? 1 : null));
            String text = TextNormalizer.normalize(rawText);
            if (page != null && text != null && !text.isBlank()) {
                StringBuilder snippet = pageText.computeIfAbsent(page, key -> new StringBuilder());
                if (snippet.length() >= MAX_PAGE_SNIPPET_LENGTH) {
                    continue;
                }
                if (snippet.length() > 0) {
                    snippet.append(' ');
                }
                snippet.append(text, 0, Math.min(text.length(), MAX_PAGE_SNIPPET_LENGTH - snippet.length()));
            }
        }
        for (Map.Entry<Integer, StringBuilder> entry : pageText.entrySet()) {
            evidence.add(evidenceRow("LECTURE_PAGE", id, Map.of("materialId", id, "page", entry.getKey()),
                    entry.getValue().toString()));
        }
    }

    private void harvestVideo(Long id, Material material, List<Map<String, String>> evidence)
            throws JsonProcessingException {
        Long durationMs = material.getDurationSec() == null ? null : material.getDurationSec() * 1000L;
        List<VideoSegment> rawSegments = videoSegmentMapper.selectList(Wrappers.<VideoSegment>lambdaQuery()
                .eq(VideoSegment::getMaterialId, id)
                .orderByAsc(VideoSegment::getStartMs)
                .orderByAsc(VideoSegment::getId));
        List<VideoSegment> segments = new ArrayList<>();
        if (rawSegments != null) {
            for (VideoSegment segment : rawSegments) {
                if (segment == null || segment.getStartMs() == null || segment.getEndMs() == null) {
                    continue;
                }
                String normalized = TextNormalizer.normalize(segment.getText());
                if (normalized == null || normalized.isBlank()) {
                    continue;
                }
                segments.add(segment);
            }
        }
        if (segments.size() <= DIRECT_VIDEO_SEGMENT_THRESHOLD) {
            for (VideoSegment segment : segments) {
                long startMs = segment.getStartMs();
                long endMs = durationMs == null ? segment.getEndMs() : Math.min(segment.getEndMs(), durationMs);
                if (endMs <= startMs) {
                    continue;
                }
                addVideoAsrRow(id, startMs, endMs, segment.getSpeaker(), segment.getText(), evidence);
            }
        } else {
            harvestMergedVideoSegments(id, durationMs, segments, evidence);
        }

        if (durationMs != null) {
            List<VideoFrame> frames = videoFrameMapper.selectList(Wrappers.<VideoFrame>lambdaQuery()
                    .eq(VideoFrame::getMaterialId, id)
                    .orderByAsc(VideoFrame::getTsMs)
                    .orderByAsc(VideoFrame::getId));
            String lastNormalized = null;
            if (frames != null) {
                for (VideoFrame frame : frames) {
                    if (frame == null || frame.getTsMs() == null) {
                        continue;
                    }
                    String normalized = TextNormalizer.normalize(frame.getText());
                    if (normalized == null || normalized.isBlank()) {
                        continue;
                    }
                    if (normalized.equals(lastNormalized)) {
                        continue;
                    }
                    long startMs = frame.getTsMs();
                    long endMs = Math.min(startMs + 3000L, durationMs);
                    if (endMs > startMs) {
                        lastNormalized = normalized;
                        evidence.add(evidenceRow("VIDEO_OCR", id, Map.of("materialId", id,
                                "startMs", startMs, "endMs", endMs), frame.getText()));
                    }
                }
            }
        }
    }

    private void harvestMergedVideoSegments(Long id, Long durationMs, List<VideoSegment> segments,
                                            List<Map<String, String>> evidence) throws JsonProcessingException {
        long windowStart = -1L;
        long windowEnd = -1L;
        String windowSpeaker = null;
        StringBuilder windowText = new StringBuilder();

        for (VideoSegment segment : segments) {
            long segStart = segment.getStartMs();
            long segEnd = durationMs == null ? segment.getEndMs() : Math.min(segment.getEndMs(), durationMs);
            if (segEnd <= segStart) {
                continue;
            }
            String text = segment.getText().strip();
            String speaker = segment.getSpeaker();
            boolean canMerge = windowStart >= 0
                    && Objects.equals(windowSpeaker, speaker)
                    && segStart >= windowEnd
                    && (segStart - windowEnd) <= MAX_MERGED_SEGMENT_GAP_MS
                    && (segEnd - windowStart) <= MAX_MERGED_SEGMENT_WINDOW_MS
                    && (windowText.length() + 1 + text.length()) <= MAX_MERGED_SEGMENT_CHARS;
            if (!canMerge) {
                if (windowStart >= 0 && windowEnd > windowStart && !windowText.isEmpty()) {
                    addVideoAsrRow(id, windowStart, windowEnd, windowSpeaker, windowText.toString(), evidence);
                }
                windowStart = segStart;
                windowEnd = segEnd;
                windowSpeaker = speaker;
                windowText.setLength(0);
                windowText.append(text);
            } else {
                windowEnd = segEnd;
                windowText.append(' ').append(text);
            }
        }
        if (windowStart >= 0 && windowEnd > windowStart && !windowText.isEmpty()) {
            addVideoAsrRow(id, windowStart, windowEnd, windowSpeaker, windowText.toString(), evidence);
        }
    }

    private void addVideoAsrRow(Long id, long startMs, long endMs, String speaker, String text,
                                List<Map<String, String>> evidence) throws JsonProcessingException {
        Map<String, Object> locator = new LinkedHashMap<>();
        locator.put("materialId", id);
        locator.put("startMs", startMs);
        locator.put("endMs", endMs);
        if (speaker != null) {
            locator.put("speaker", speaker);
        }
        evidence.add(evidenceRow("VIDEO_ASR", id, locator, text));
    }

    private void harvestQuestions(Long id, MaterialType type, Set<String> seenStems,
                                  List<Map<String, String>> evidence) throws JsonProcessingException {
        List<Question> questions = questionMapper.selectList(Wrappers.<Question>lambdaQuery()
                .eq(Question::getMaterialId, id).orderByAsc(Question::getBlockIndex));
        if (questions == null) {
            return;
        }
        String evType = type.name();
        for (Question question : questions) {
            if (question == null) {
                continue;
            }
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

    private Map<String, String> evidenceRow(String evType, Long id, Map<String, Object> locator, String text)
            throws JsonProcessingException {
        return Map.of("evType", evType, "materialId", String.valueOf(id),
                "locatorJson", objectMapper.writeValueAsString(locator),
                "snippet", text == null ? "" : truncate(text, MAX_SNIPPET_LENGTH));
    }

    private static String truncate(String s, int n) {
        return s != null && s.length() > n ? s.substring(0, n) : s;
    }
}
