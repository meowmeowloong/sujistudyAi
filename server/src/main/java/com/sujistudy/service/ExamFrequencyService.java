package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackPointQuestion;
import com.sujistudy.entity.Question;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackPointQuestionMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.model.MaterialType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ExamFrequencyService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ExamFrequencyService.class);

    public static final double PAST_EXAM_WEIGHT = 3.0;
    public static final double QUIZ_WEIGHT = 1.5;
    public static final double ASSIGNMENT_WEIGHT = 0.5;
    static final int MAX_BATCH_SIZE = 15;
    static final int TOP_CANDIDATES = 5;
    static final int MAX_POINTS_PER_QUESTION = 2;
    static final int MAX_MATCH_REASON_LENGTH = 200;
    static final int MAX_SHORT_TITLE_LENGTH = 32;
    static final int MAX_YEAR_TAG_LENGTH = 64;
    static final int MAX_YEARS_JSON_LENGTH = 512;
    static final String EMPTY_YEARS_JSON = "[]";

    private static final Set<MaterialType> QUESTION_MATERIAL_TYPES =
            EnumSet.of(MaterialType.PAST_EXAM, MaterialType.QUIZ, MaterialType.ASSIGNMENT);

    private static final Pattern YEAR_TAG_PATTERN = Pattern.compile(
            "((?:19|20)\\d{2}(?:\\s*[-~至–—]\\s*(?:19|20)?\\d{2})?(?:\\s*学?年)?"
                    + "(?:\\s*第?[一二12]学期)?(?:\\s*(?:春|夏|秋|冬)(?:季)?(?:学期)?)?"
                    + "(?:\\s*(?:期末|期中|月考|小测|测验|模拟|真题|竞赛|复习|预习))?)");

    private final PackMapper packMapper;
    private final PackPointMapper packPointMapper;
    private final PackPointQuestionMapper packPointQuestionMapper;
    private final MaterialMapper materialMapper;
    private final QuestionMapper questionMapper;
    private final LlmSupport llmSupport;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ExamFrequencyService(PackMapper packMapper, PackPointMapper packPointMapper,
                                PackPointQuestionMapper packPointQuestionMapper,
                                MaterialMapper materialMapper, QuestionMapper questionMapper,
                                LlmSupport llmSupport) {
        this.packMapper = packMapper;
        this.packPointMapper = packPointMapper;
        this.packPointQuestionMapper = packPointQuestionMapper;
        this.materialMapper = materialMapper;
        this.questionMapper = questionMapper;
        this.llmSupport = llmSupport;
    }

    public void recalculate(String runId, List<Long> materialIds) {
        Pack pack = packMapper.selectOne(Wrappers.<Pack>lambdaQuery().eq(Pack::getRunId, runId));
        if (pack == null || pack.getId() == null) {
            throw new IllegalArgumentException("尚未生成复习笔记");
        }
        recalculate(pack.getId(), materialIds);
    }

    public void recalculate(Long packId, List<Long> materialIds) {
        if (packId == null) {
            return;
        }
        List<PackPoint> points = safeList(packPointMapper.selectList(Wrappers.<PackPoint>lambdaQuery()
                .eq(PackPoint::getPackId, packId)
                .orderByAsc(PackPoint::getOrderIndex)
                .orderByAsc(PackPoint::getId)));
        List<Long> requestedIds = materialIds == null ? List.of() : materialIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();

        List<Material> materials = loadQuestionMaterials(requestedIds);
        if (materials.isEmpty()) {
            clearFrequency(packId, points);
            return;
        }

        List<Long> materialIdsInScope = materials.stream().map(Material::getId).toList();
        List<Question> questions = safeList(questionMapper.selectList(Wrappers.<Question>lambdaQuery()
                .in(Question::getMaterialId, materialIdsInScope)
                .orderByAsc(Question::getMaterialId)
                .orderByAsc(Question::getId))).stream()
                .filter(question -> question != null && question.getId() != null
                        && question.getMaterialId() != null
                        && materialIdsInScope.contains(question.getMaterialId()))
                .sorted(Comparator.comparing(Question::getMaterialId)
                        .thenComparing(Question::getId))
                .toList();
        if (questions.isEmpty()) {
            clearFrequency(packId, points);
            return;
        }

        Map<Long, Question> uniqueQuestions = new LinkedHashMap<>();
        for (Question question : questions) {
            uniqueQuestions.putIfAbsent(question.getId(), question);
        }
        List<Question> allQuestions = new ArrayList<>(uniqueQuestions.values());

        Map<String, Set<Long>> materialsByNormalizedStem = new HashMap<>();
        for (Question question : allQuestions) {
            String normalized = normalizeStem(question.getStem());
            if (normalized.isEmpty()) {
                continue;
            }
            materialsByNormalizedStem.computeIfAbsent(normalized, key -> new LinkedHashSet<>())
                    .add(question.getMaterialId());
        }

        Map<Long, Material> materialById = new HashMap<>();
        Map<Long, String> sourceTypeByMaterial = new HashMap<>();
        Map<Long, String> yearTagByMaterial = new HashMap<>();
        for (Material material : materials) {
            materialById.put(material.getId(), material);
            sourceTypeByMaterial.put(material.getId(), material.getMaterialType().name());
            yearTagByMaterial.put(material.getId(), extractYearTag(material.getTitle(), material.getId()));
        }

        List<WorkQuestion> workQuestions = new ArrayList<>();
        for (Question question : allQuestions) {
            String normalized = normalizeStem(question.getStem());
            if (normalized.isEmpty()) {
                continue;
            }
            boolean repeatStem = materialsByNormalizedStem.getOrDefault(normalized, Set.of()).size() >= 2;
            List<PackPoint> candidates = selectCandidates(question.getStem(), points);
            workQuestions.add(new WorkQuestion(question, repeatStem,
                    sourceTypeByMaterial.get(question.getMaterialId()),
                    yearTagByMaterial.get(question.getMaterialId()), candidates));
        }
        if (workQuestions.isEmpty()) {
            clearFrequency(packId, points);
            return;
        }

        Map<Long, PackPoint> pointsById = new LinkedHashMap<>();
        for (PackPoint point : points) {
            if (point != null && point.getId() != null) {
                pointsById.put(point.getId(), point);
            }
        }

        Map<String, PackPointQuestion> mappings = new LinkedHashMap<>();
        int totalBatches = 0;
        int succeededBatches = 0;
        for (int start = 0; start < workQuestions.size(); start += MAX_BATCH_SIZE) {
            totalBatches++;
            int end = Math.min(start + MAX_BATCH_SIZE, workQuestions.size());
            List<WorkQuestion> batch = workQuestions.subList(start, end);
            if (classifyBatch(packId, batch, pointsById, mappings)) {
                succeededBatches++;
            }
        }
        if (totalBatches > 0 && succeededBatches == 0) {
            throw new IllegalStateException("考频映射模型调用全部失败，保留原有考频数据");
        }

        replaceMappingsAndSummaries(packId, points, sourceTypeByMaterial, yearTagByMaterial,
                new ArrayList<>(mappings.values()));
    }

    private List<Material> loadQuestionMaterials(List<Long> requestedIds) {
        if (requestedIds.isEmpty()) {
            return List.of();
        }
        List<Material> loaded = safeList(materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .in(Material::getId, requestedIds)
                .orderByAsc(Material::getId)));
        Map<Long, Material> byId = new LinkedHashMap<>();
        for (Material material : loaded) {
            if (material != null && material.getId() != null && requestedIds.contains(material.getId())
                    && material.getMaterialType() != null
                    && QUESTION_MATERIAL_TYPES.contains(material.getMaterialType())) {
                byId.putIfAbsent(material.getId(), material);
            }
        }
        return byId.values().stream()
                .sorted(Comparator.comparing(Material::getId))
                .toList();
    }

    private void clearFrequency(Long packId, List<PackPoint> points) {
        packPointQuestionMapper.delete(Wrappers.<PackPointQuestion>lambdaQuery()
                .eq(PackPointQuestion::getPackId, packId));
        for (PackPoint point : points) {
            if (point == null || point.getId() == null) {
                continue;
            }
            point.setExamPaperHits(0);
            point.setPastExamHits(0);
            point.setTotalQuestionHits(0);
            point.setExamHeatScore(0.0);
            point.setExamYearsJson(EMPTY_YEARS_JSON);
            packPointMapper.updateById(point);
        }
    }

    private List<PackPoint> selectCandidates(String stem, List<PackPoint> points) {
        Set<String> stemBigrams = PackService.bigrams(stem);
        List<ScoredPoint> scored = new ArrayList<>();
        for (int index = 0; index < points.size(); index++) {
            PackPoint point = points.get(index);
            if (point == null || point.getId() == null) {
                continue;
            }
            Set<String> pointBigrams = PackService.bigrams(
                    (point.getPointName() == null ? "" : point.getPointName()) + " "
                            + (point.getConclusion() == null ? "" : point.getConclusion()));
            int score = 0;
            for (String bigram : stemBigrams) {
                if (pointBigrams.contains(bigram)) {
                    score++;
                }
            }
            scored.add(new ScoredPoint(point, score, index));
        }
        scored.sort(Comparator.comparingInt(ScoredPoint::score).reversed()
                .thenComparingInt(ScoredPoint::index));
        return scored.stream()
                .limit(TOP_CANDIDATES)
                .map(ScoredPoint::point)
                .toList();
    }

    private boolean classifyBatch(Long packId, List<WorkQuestion> batch, Map<Long, PackPoint> pointsById,
                                  Map<String, PackPointQuestion> mappings) {
        if (llmSupport == null) {
            return false;
        }
        String prompt = buildPrompt(batch);
        JsonNode response;
        try {
            response = llmSupport.completeJson(prompt);
        } catch (RuntimeException exception) {
            LOGGER.warn("考频映射模型调用失败，跳过本批 {} 道题", batch.size(), exception);
            return false;
        }
        if (response == null || !response.isObject()) {
            LOGGER.warn("考频映射模型返回非对象结果，跳过本批 {} 道题", batch.size());
            return false;
        }
        JsonNode matches = response.path("matches");
        if (!matches.isArray()) {
            LOGGER.warn("考频映射模型缺少 matches 数组，跳过本批 {} 道题", batch.size());
            return false;
        }
        Map<Long, WorkQuestion> batchByQuestionId = new LinkedHashMap<>();
        for (WorkQuestion work : batch) {
            batchByQuestionId.putIfAbsent(work.question().getId(), work);
        }
        for (JsonNode match : matches) {
            if (match == null || !match.isObject()) {
                continue;
            }
            Long questionId = longValue(match, "questionId");
            WorkQuestion work = questionId == null ? null : batchByQuestionId.get(questionId);
            if (work == null) {
                continue;
            }
            String reason = clampText(textValue(match.get("reason")), MAX_MATCH_REASON_LENGTH);
            List<Long> pointIds = readPointIds(match);
            int assigned = 0;
            Set<Long> seenPointIds = new HashSet<>();
            for (Long pointId : pointIds) {
                if (pointId == null || !seenPointIds.add(pointId)) {
                    continue;
                }
                if (!pointsById.containsKey(pointId)) {
                    continue;
                }
                if (assigned >= MAX_POINTS_PER_QUESTION) {
                    break;
                }
                String key = pointId + ":" + questionId;
                if (mappings.containsKey(key)) {
                    continue;
                }
                Question question = work.question();
                PackPointQuestion row = new PackPointQuestion();
                row.setPackId(packId);
                row.setPointId(pointId);
                row.setMaterialId(question.getMaterialId());
                row.setQuestionId(questionId);
                row.setSourceType(work.sourceType() == null ? "UNKNOWN" : work.sourceType());
                row.setYearTag(clampText(work.yearTag(), MAX_YEAR_TAG_LENGTH));
                row.setIsRepeatStem(work.repeatStem());
                row.setMatchReason(reason);
                mappings.put(key, row);
                assigned++;
            }
        }
        return true;
    }

    private List<Long> readPointIds(JsonNode match) {
        List<Long> pointIds = new ArrayList<>();
        JsonNode array = match.get("pointIds");
        if (array != null && array.isArray()) {
            for (JsonNode entry : array) {
                pointIds.add(nodeLong(entry));
            }
        } else {
            JsonNode single = match.get("pointId");
            if (single != null) {
                pointIds.add(nodeLong(single));
            }
        }
        return pointIds;
    }

    private String buildPrompt(List<WorkQuestion> batch) {
        List<Map<String, Object>> payload = new ArrayList<>();
        for (WorkQuestion work : batch) {
            Question question = work.question();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("questionId", question.getId());
            item.put("stem", question.getStem());
            item.put("sourceType", work.sourceType());
            item.put("yearTag", work.yearTag());
            item.put("repeatStem", work.repeatStem());
            List<Map<String, Object>> candidates = new ArrayList<>();
            for (PackPoint point : work.candidates()) {
                Map<String, Object> candidate = new LinkedHashMap<>();
                candidate.put("pointId", point.getId());
                candidate.put("pointName", point.getPointName());
                candidate.put("section", point.getSection());
                candidate.put("conclusion", point.getConclusion());
                candidates.add(candidate);
            }
            item.put("candidates", candidates);
            payload.add(item);
        }
        String data;
        try {
            data = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            data = "[]";
        }
        return """
                请阅读下列题库题目，确认每题归属于考生复习考点清单中的哪些考点，用于统计考点考频。
                规则：
                1. 每题归属 0 到 2 个考点；与候选考点无关时 pointIds 返回空数组。
                2. 只能从该题 candidates 中选择考点，pointIds 使用候选中的 pointId 数值，禁止编造。
                3. 按 questionId 对应，每题最多返回一条记录。
                4. reason 简要说明考点归属依据，不超过 200 字。
                题目与候选考点数据：
                %s
                仅返回 JSON 对象：{"matches":[{"questionId":1,"pointIds":[10],"reason":"..."}]}
                """.formatted(data);
    }

    private void replaceMappingsAndSummaries(Long packId, List<PackPoint> points,
                                             Map<Long, String> sourceTypeByMaterial,
                                             Map<Long, String> yearTagByMaterial,
                                             List<PackPointQuestion> rows) {
        packPointQuestionMapper.delete(Wrappers.<PackPointQuestion>lambdaQuery()
                .eq(PackPointQuestion::getPackId, packId));
        rows.sort(Comparator
                .comparing(PackPointQuestion::getMaterialId, Comparator.nullsLast(Long::compareTo))
                .thenComparing(PackPointQuestion::getQuestionId, Comparator.nullsLast(Long::compareTo))
                .thenComparing(PackPointQuestion::getPointId, Comparator.nullsLast(Long::compareTo)));
        for (PackPointQuestion row : rows) {
            packPointQuestionMapper.insert(row);
        }

        Map<Long, PointStats> statsByPointId = new LinkedHashMap<>();
        for (PackPoint point : points) {
            if (point != null && point.getId() != null) {
                statsByPointId.putIfAbsent(point.getId(), new PointStats());
            }
        }
        for (PackPointQuestion row : rows) {
            PointStats stats = statsByPointId.get(row.getPointId());
            if (stats == null) {
                continue;
            }
            stats.totalQuestionHits++;
            stats.paperMaterialIds.add(row.getMaterialId());
            if (MaterialType.PAST_EXAM.name().equals(row.getSourceType())) {
                stats.pastExamMaterialIds.add(row.getMaterialId());
            }
            stats.hitsByMaterial.merge(row.getMaterialId(), 1, Integer::sum);
            if (row.getYearTag() != null && !row.getYearTag().isBlank()) {
                stats.yearTags.add(row.getYearTag());
            }
        }

        for (PackPoint point : points) {
            if (point == null || point.getId() == null) {
                continue;
            }
            PointStats stats = statsByPointId.getOrDefault(point.getId(), new PointStats());
            double heat = 0.0;
            for (Map.Entry<Long, Integer> entry : stats.hitsByMaterial.entrySet()) {
                String sourceType = sourceTypeByMaterial.get(entry.getKey());
                double baseWeight = weightOf(sourceType);
                if (baseWeight <= 0 || entry.getValue() == null || entry.getValue() <= 0) {
                    continue;
                }
                heat += baseWeight * (1.0 + Math.min(0.5, 0.25 * (entry.getValue() - 1)));
            }
            heat = Math.round(heat * 100.0) / 100.0;
            point.setExamPaperHits(stats.paperMaterialIds.size());
            point.setPastExamHits(stats.pastExamMaterialIds.size());
            point.setTotalQuestionHits(stats.totalQuestionHits);
            point.setExamHeatScore(heat);
            point.setExamYearsJson(writeYearsJson(stats.yearTags));
            packPointMapper.updateById(point);
        }
    }

    private String writeYearsJson(Set<String> yearTags) {
        List<String> ordered = new ArrayList<>(new java.util.TreeSet<>(yearTags));
        try {
            String json = objectMapper.writeValueAsString(ordered);
            if (json.length() <= MAX_YEARS_JSON_LENGTH) {
                return json;
            }
            List<String> limited = new ArrayList<>();
            for (String tag : ordered) {
                limited.add(tag);
                if (objectMapper.writeValueAsString(limited).length() > MAX_YEARS_JSON_LENGTH) {
                    limited.remove(limited.size() - 1);
                    break;
                }
            }
            return objectMapper.writeValueAsString(limited);
        } catch (JsonProcessingException exception) {
            return EMPTY_YEARS_JSON;
        }
    }

    static double weightOf(String sourceType) {
        if (MaterialType.PAST_EXAM.name().equals(sourceType)) {
            return PAST_EXAM_WEIGHT;
        }
        if (MaterialType.QUIZ.name().equals(sourceType)) {
            return QUIZ_WEIGHT;
        }
        if (MaterialType.ASSIGNMENT.name().equals(sourceType)) {
            return ASSIGNMENT_WEIGHT;
        }
        return 0.0;
    }

    static String normalizeStem(String stem) {
        if (stem == null) {
            return "";
        }
        StringBuilder result = new StringBuilder();
        stem.codePoints().forEach(codePoint -> {
            if (Character.isLetterOrDigit(codePoint)) {
                result.appendCodePoint(Character.toLowerCase(codePoint));
            }
        });
        return result.toString();
    }

    static String extractYearTag(String title, Long materialId) {
        if (title != null) {
            Matcher matcher = YEAR_TAG_PATTERN.matcher(title);
            if (matcher.find()) {
                String tag = matcher.group(1).replaceAll("\\s+", "");
                if (!tag.isEmpty()) {
                    return clampText(tag, MAX_YEAR_TAG_LENGTH);
                }
            }
        }
        String shortTitle = title == null ? "" : title.strip();
        if (shortTitle.isEmpty()) {
            shortTitle = "材料" + (materialId == null ? "" : materialId);
        }
        return truncateCodePoints(shortTitle, MAX_SHORT_TITLE_LENGTH);
    }

    private static String truncateCodePoints(String value, int maxCodePoints) {
        if (value == null || maxCodePoints <= 0) {
            return value == null ? null : "";
        }
        int count = value.codePointCount(0, value.length());
        if (count <= maxCodePoints) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, maxCodePoints));
    }

    static String clampText(String value, int maxCodePoints) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        if (stripped.isEmpty()) {
            return null;
        }
        return truncateCodePoints(stripped, maxCodePoints);
    }

    private static Long longValue(JsonNode node, String field) {
        return node == null ? null : nodeLong(node.get(field));
    }

    private static Long nodeLong(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isNumber()) {
            return value.longValue();
        }
        if (value.isTextual()) {
            String text = value.textValue();
            if (text == null || text.isBlank()) {
                return null;
            }
            try {
                return Long.valueOf(text.strip());
            } catch (NumberFormatException exception) {
                return null;
            }
        }
        return null;
    }

    private static String textValue(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return value.isTextual() ? value.textValue() : value.toString();
    }

    private static <T> List<T> safeList(List<T> rows) {
        return rows == null ? List.of() : rows;
    }

    private record ScoredPoint(PackPoint point, int score, int index) {}

    private record WorkQuestion(Question question, boolean repeatStem, String sourceType,
                                String yearTag, List<PackPoint> candidates) {}

    private static final class PointStats {
        private int totalQuestionHits;
        private final Set<Long> paperMaterialIds = new LinkedHashSet<>();
        private final Set<Long> pastExamMaterialIds = new LinkedHashSet<>();
        private final Map<Long, Integer> hitsByMaterial = new LinkedHashMap<>();
        private final Set<String> yearTags = new LinkedHashSet<>();
    }
}
