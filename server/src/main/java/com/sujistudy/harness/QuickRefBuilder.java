package com.sujistudy.harness;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.extract.MaterialOcrText;
import com.sujistudy.extract.TextNormalizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class QuickRefBuilder {

    private static final int LIMIT = 400;
    private static final int MAX_POOL_LIMIT = 600;
    private static final int PER_MATERIAL_POOL_TARGET = 40;
    private static final Pattern SENTENCE_BOUNDARY = Pattern.compile("(?<=[。！？；])");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern HEADING = Pattern.compile("^(?:第.+?[章节]|目录|题型)");
    private static final Pattern DOT_LEADER = Pattern.compile("\\.{121,}");
    private static final Pattern LABEL = Pattern.compile("[^。！？；.!?;：:]{1,15}[：:]");
    private static final Pattern DEFINITION_PREFIX = Pattern.compile("^定义(?:\\s*[：:]\\s*|\\s+)");
    private static final Pattern EXPLICIT_SUBJECT = Pattern.compile("^[^，、；。！？：:]+?(?:是|称为|叫做|又叫|[：:])");
    private static final List<String> SUBJECTLESS_PREFIXES = List.of("定义", "是指", "称为", "叫做", "又叫");
    private static final List<String> PREDICATE_PREFIXES = List.of("描述", "用于", "表示", "规定", "是", "指", "称为", "叫做", "又叫");
    private static final List<String> BLOCK_NOISE = List.of("复习即可", "仅供参考", "考试题型", "对照PPT");
    private static final List<String> KEYWORDS = List.of("定义", "是指", "称为", "叫做", "又叫",
            "定理", "公式", "性质", "推论", "条件", "表示");

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final VideoSegmentMapper videoSegmentMapper;
    private final VideoFrameMapper videoFrameMapper;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public QuickRefBuilder(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper) {
        this(materialMapper, materialBlockMapper, null, null);
    }

    @Autowired
    public QuickRefBuilder(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                           @Nullable VideoSegmentMapper videoSegmentMapper,
                           @Nullable VideoFrameMapper videoFrameMapper) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.videoSegmentMapper = videoSegmentMapper;
        this.videoFrameMapper = videoFrameMapper;
    }

    public record Candidate(String content, String evType, String locatorJson) {}

    public List<Candidate> candidates(List<Long> materialIds) {
        if (materialIds == null || materialIds.isEmpty()) {
            return List.of();
        }
        List<Long> uniqueIds = new ArrayList<>(new LinkedHashSet<>(
                materialIds.stream().filter(Objects::nonNull).toList()));
        Set<String> seen = new HashSet<>();
        List<List<Candidate>> perMaterial = new ArrayList<>();
        for (Long materialId : uniqueIds) {
            Material material = materialMapper.selectById(materialId);
            if (material == null) {
                continue;
            }
            List<Candidate> collected = collectMaterialCandidates(materialId, material, seen);
            if (!collected.isEmpty()) {
                perMaterial.add(collected);
            }
        }
        if (perMaterial.isEmpty()) {
            return List.of();
        }
        return mergeFairly(perMaterial);
    }

    private List<Candidate> collectMaterialCandidates(Long materialId, Material material, Set<String> seen) {
        MaterialType type = material.getMaterialType();
        if (type == MaterialType.SLIDE || type == MaterialType.LECTURE_PDF) {
            return collectDocumentCandidates(materialId, type == MaterialType.SLIDE, seen);
        }
        if (type == MaterialType.VIDEO) {
            return collectVideoCandidates(materialId, material, seen);
        }
        return List.of();
    }

    private List<Candidate> collectDocumentCandidates(Long materialId, boolean slide, Set<String> seen) {
        List<MaterialBlock> blocks = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .in(MaterialBlock::getBlockType, "PARAGRAPH", "TITLE", "TABLE", "LIST", "IMAGE")
                .orderByAsc(slide ? MaterialBlock::getSlideNo : MaterialBlock::getPageNo)
                .orderByAsc(MaterialBlock::getBlockIndex));
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }
        String evType = slide ? "SLIDE" : "LECTURE_PAGE";
        String locatorKey = slide ? "slide" : "page";
        List<Candidate> result = new ArrayList<>();
        for (MaterialBlock block : blocks) {
            if (block == null) {
                continue;
            }
            boolean isImage = "IMAGE".equals(block.getBlockType());
            String rawText = isImage ? MaterialOcrText.formattedOcrText(block) : block.getText();
            if (rawText == null || rawText.isBlank()) {
                continue;
            }
            Integer pageNo = slide
                    ? (block.getSlideNo() != null ? block.getSlideNo() : block.getPageNo())
                    : (block.getPageNo() != null ? block.getPageNo() : block.getSlideNo());
            if (pageNo == null && isImage) {
                pageNo = 1;
            }
            if (pageNo == null) {
                continue;
            }
            String locator = "{\"materialId\":" + materialId + ",\"" + locatorKey + "\":" + pageNo + "}";
            for (String sentence : candidateSentences(TextNormalizer.normalize(rawText))) {
                if (seen.add(WHITESPACE.matcher(sentence).replaceAll(""))) {
                    result.add(new Candidate(sentence, evType, locator));
                }
            }
        }
        return result;
    }

    private List<Candidate> collectVideoCandidates(Long materialId, Material material, Set<String> seen) {
        if (videoSegmentMapper == null && videoFrameMapper == null) {
            return List.of();
        }
        Long durationMs = material.getDurationSec() == null ? null : material.getDurationSec() * 1000L;
        List<Candidate> result = new ArrayList<>();
        if (videoSegmentMapper != null) {
            List<VideoSegment> segments = videoSegmentMapper.selectList(Wrappers.<VideoSegment>lambdaQuery()
                    .eq(VideoSegment::getMaterialId, materialId)
                    .orderByAsc(VideoSegment::getStartMs)
                    .orderByAsc(VideoSegment::getId));
            if (segments != null) {
                for (VideoSegment segment : segments) {
                    if (segment == null || segment.getStartMs() == null || segment.getEndMs() == null) {
                        continue;
                    }
                    long startMs = segment.getStartMs();
                    long endMs = durationMs == null ? segment.getEndMs() : Math.min(segment.getEndMs(), durationMs);
                    if (endMs <= startMs) {
                        continue;
                    }
                    List<String> sentences = candidateSentences(TextNormalizer.normalize(segment.getText()));
                    if (sentences.isEmpty()) {
                        continue;
                    }
                    Map<String, Object> locator = new LinkedHashMap<>();
                    locator.put("materialId", materialId);
                    locator.put("startMs", startMs);
                    locator.put("endMs", endMs);
                    if (segment.getSpeaker() != null) {
                        locator.put("speaker", segment.getSpeaker());
                    }
                    String locatorJson = toJson(locator);
                    for (String sentence : sentences) {
                        if (seen.add(WHITESPACE.matcher(sentence).replaceAll(""))) {
                            result.add(new Candidate(sentence, "VIDEO_ASR", locatorJson));
                        }
                    }
                }
            }
        }
        if (videoFrameMapper != null && durationMs != null) {
            List<VideoFrame> frames = videoFrameMapper.selectList(Wrappers.<VideoFrame>lambdaQuery()
                    .eq(VideoFrame::getMaterialId, materialId)
                    .orderByAsc(VideoFrame::getTsMs)
                    .orderByAsc(VideoFrame::getId));
            if (frames != null) {
                for (VideoFrame frame : frames) {
                    if (frame == null || frame.getTsMs() == null) {
                        continue;
                    }
                    long startMs = frame.getTsMs();
                    long endMs = Math.min(startMs + 3000L, durationMs);
                    if (endMs <= startMs) {
                        continue;
                    }
                    List<String> sentences = candidateSentences(TextNormalizer.normalize(frame.getText()));
                    if (sentences.isEmpty()) {
                        continue;
                    }
                    String locatorJson = "{\"materialId\":" + materialId
                            + ",\"startMs\":" + startMs + ",\"endMs\":" + endMs + "}";
                    for (String sentence : sentences) {
                        if (seen.add(WHITESPACE.matcher(sentence).replaceAll(""))) {
                            result.add(new Candidate(sentence, "VIDEO_OCR", locatorJson));
                        }
                    }
                }
            }
        }
        return result;
    }

    private List<Candidate> mergeFairly(List<List<Candidate>> perMaterial) {
        int m = perMaterial.size();
        int poolLimit = Math.min(MAX_POOL_LIMIT, Math.max(LIMIT, m * PER_MATERIAL_POOL_TARGET));
        int total = 0;
        for (List<Candidate> list : perMaterial) {
            total += list.size();
        }
        if (m == 1) {
            List<Candidate> single = perMaterial.get(0);
            return single.size() <= poolLimit ? single : sampleUniformly(single, poolLimit);
        }

        List<List<Candidate>> sampled = new ArrayList<>(m);
        if (total <= poolLimit) {
            sampled.addAll(perMaterial);
        } else {
            int[] quotas = allocateQuotas(perMaterial, poolLimit);
            for (int i = 0; i < m; i++) {
                sampled.add(sampleUniformly(perMaterial.get(i), quotas[i]));
            }
        }

        List<Candidate> interleaved = new ArrayList<>(Math.min(total, poolLimit));
        int[] cursors = new int[m];
        while (interleaved.size() < poolLimit) {
            boolean progressed = false;
            for (int i = 0; i < m && interleaved.size() < poolLimit; i++) {
                List<Candidate> list = sampled.get(i);
                if (cursors[i] < list.size()) {
                    interleaved.add(list.get(cursors[i]++));
                    progressed = true;
                }
            }
            if (!progressed) {
                break;
            }
        }
        return interleaved;
    }

    private static int[] allocateQuotas(List<List<Candidate>> perMaterial, int poolLimit) {
        int m = perMaterial.size();
        int[] quotas = new int[m];
        List<Integer> order = new ArrayList<>(m);
        for (int i = 0; i < m; i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingInt(i -> perMaterial.get(i).size()));

        int remainingQuota = poolLimit;
        int remainingMaterials = m;
        for (int idx : order) {
            int fairShare = remainingQuota / remainingMaterials;
            int assigned = Math.min(perMaterial.get(idx).size(), Math.max(1, fairShare));
            quotas[idx] = assigned;
            remainingQuota -= assigned;
            remainingMaterials--;
        }
        while (remainingQuota > 0) {
            boolean progressed = false;
            for (int i = 0; i < m && remainingQuota > 0; i++) {
                if (quotas[i] < perMaterial.get(i).size()) {
                    quotas[i]++;
                    remainingQuota--;
                    progressed = true;
                }
            }
            if (!progressed) {
                break;
            }
        }
        return quotas;
    }

    private static List<Candidate> sampleUniformly(List<Candidate> items, int count) {
        if (count >= items.size()) {
            return items;
        }
        if (count <= 0) {
            return List.of();
        }
        if (count == 1) {
            return List.of(items.get(0));
        }
        List<Candidate> sampled = new ArrayList<>(count);
        int n = items.size();
        for (int i = 0; i < count; i++) {
            int index = (int) Math.round((double) i * (n - 1) / (count - 1));
            sampled.add(items.get(index));
        }
        return sampled;
    }

    private String toJson(Map<String, Object> locator) {
        try {
            return objectMapper.writeValueAsString(locator);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize quickRef locator", exception);
        }
    }

    private static List<String> candidateSentences(String text) {
        if (text == null) {
            return List.of();
        }
        String compact = WHITESPACE.matcher(text).replaceAll("");
        int length = compact.codePointCount(0, compact.length());
        if (length < 12 || (length < 40 && HEADING.matcher(compact).find())
                || BLOCK_NOISE.stream().anyMatch(compact::contains)) {
            return List.of();
        }
        List<String> sentences = new ArrayList<>(2);
        String label = "";
        for (String line : text.lines().toList()) {
            if (DOT_LEADER.matcher(line).find()) {
                continue;
            }
            String stripped = line.strip();
            if (LABEL.matcher(stripped).matches()) {
                label = stripped;
                continue;
            }
            for (String part : SENTENCE_BOUNDARY.split(stripped)) {
                String sentence = part.strip();
                if (!label.isEmpty() && needsSubject(sentence)) {
                    sentence = label + sentence;
                }
                if (isCandidateSentence(sentence)) {
                    sentences.add(sentence);
                    if (sentences.size() == 2) {
                        return sentences;
                    }
                }
            }
        }
        return sentences;
    }

    private static boolean needsSubject(String sentence) {
        if (SUBJECTLESS_PREFIXES.stream().noneMatch(sentence::startsWith)) {
            return false;
        }
        String definition = DEFINITION_PREFIX.matcher(sentence).replaceFirst("");
        return definition.equals(sentence) || PREDICATE_PREFIXES.stream().anyMatch(definition::startsWith)
                || !EXPLICIT_SUBJECT.matcher(definition).find();
    }

    private static boolean isCandidateSentence(String sentence) {
        int length = sentence.codePointCount(0, sentence.length());
        return length >= 10 && length <= 160 && "：:、）)，,；".indexOf(sentence.charAt(0)) < 0
                && sentence.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)
                && (KEYWORDS.stream().anyMatch(sentence::contains)
                || (length <= 120 && (sentence.contains("=") || sentence.contains("＝"))));
    }
}
