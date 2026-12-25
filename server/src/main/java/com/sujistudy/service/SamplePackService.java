package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.assistant.AssistantView;
import com.sujistudy.entity.AssistantMessage;
import com.sujistudy.entity.AssistantSession;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.MockPaper;
import com.sujistudy.entity.MockQuestion;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackContrast;
import com.sujistudy.entity.PackContrastEvidence;
import com.sujistudy.entity.PackEmphasis;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackPointQuestion;
import com.sujistudy.entity.PackQuickRef;
import com.sujistudy.entity.Question;
import com.sujistudy.mapper.AssistantMessageMapper;
import com.sujistudy.mapper.AssistantSessionMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.MockPaperMapper;
import com.sujistudy.mapper.MockQuestionMapper;
import com.sujistudy.mapper.PackContrastEvidenceMapper;
import com.sujistudy.mapper.PackContrastMapper;
import com.sujistudy.mapper.PackEmphasisMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackPointQuestionMapper;
import com.sujistudy.mapper.PackQuickRefMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
public class SamplePackService {

    private static final Logger LOGGER = LoggerFactory.getLogger(SamplePackService.class);
    private static final String RESOURCE_PATH = "sample/sample-course-pack.json";
    private static final String DEFAULT_TITLE = "计算机网络核心考点速成（脱敏示例课）";
    private static final Set<String> EMPHASIS_CATEGORIES = Set.of("MUST_TEST", "TRAP", "SCOPE", "HOMEWORK");

    public static final String SAMPLE_RUN_PREFIX = "sample-";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JsonNode config;
    private final Map<Integer, List<VariantSpec>> variantsByQuestionNo = new LinkedHashMap<>();
    private final Map<Integer, JsonNode> mockQuestionsByNo = new LinkedHashMap<>();
    private final ConcurrentHashMap<Long, Object> userLocks = new ConcurrentHashMap<>();

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final QuestionMapper questionMapper;
    private final HarnessRunMapper harnessRunMapper;
    private final PackMapper packMapper;
    private final PackPointMapper packPointMapper;
    private final PackEvidenceMapper packEvidenceMapper;
    private final PackPointQuestionMapper packPointQuestionMapper;
    private final PackEmphasisMapper packEmphasisMapper;
    private final PackQuickRefMapper packQuickRefMapper;
    private final PackContrastMapper packContrastMapper;
    private final PackContrastEvidenceMapper packContrastEvidenceMapper;
    private final MockPaperMapper mockPaperMapper;
    private final MockQuestionMapper mockQuestionMapper;
    private AssistantSessionMapper assistantSessionMapper;
    private AssistantMessageMapper assistantMessageMapper;

    public SamplePackService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                             QuestionMapper questionMapper, HarnessRunMapper harnessRunMapper,
                             PackMapper packMapper, PackPointMapper packPointMapper,
                             PackEvidenceMapper packEvidenceMapper, PackPointQuestionMapper packPointQuestionMapper,
                             PackEmphasisMapper packEmphasisMapper, PackQuickRefMapper packQuickRefMapper,
                             PackContrastMapper packContrastMapper,
                             PackContrastEvidenceMapper packContrastEvidenceMapper,
                             MockPaperMapper mockPaperMapper, MockQuestionMapper mockQuestionMapper) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.questionMapper = questionMapper;
        this.harnessRunMapper = harnessRunMapper;
        this.packMapper = packMapper;
        this.packPointMapper = packPointMapper;
        this.packEvidenceMapper = packEvidenceMapper;
        this.packPointQuestionMapper = packPointQuestionMapper;
        this.packEmphasisMapper = packEmphasisMapper;
        this.packQuickRefMapper = packQuickRefMapper;
        this.packContrastMapper = packContrastMapper;
        this.packContrastEvidenceMapper = packContrastEvidenceMapper;
        this.mockPaperMapper = mockPaperMapper;
        this.mockQuestionMapper = mockQuestionMapper;
        this.config = loadConfig(objectMapper);
        loadMockPaperCatalog();
    }

    @Autowired(required = false)
    public void setAssistantSessionMapper(AssistantSessionMapper assistantSessionMapper) {
        this.assistantSessionMapper = assistantSessionMapper;
    }

    @Autowired(required = false)
    public void setAssistantMessageMapper(AssistantMessageMapper assistantMessageMapper) {
        this.assistantMessageMapper = assistantMessageMapper;
    }

    public static String runIdForUser(Long userId) {
        return SAMPLE_RUN_PREFIX + userId;
    }

    public static boolean isSampleRun(String runId) {
        return runId != null && runId.startsWith(SAMPLE_RUN_PREFIX);
    }

    @Transactional
    public PackService.NoteSummary ensureSamplePack(Long userId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("用户未登录或账号无效");
        }
        Object lock = userLocks.computeIfAbsent(userId, key -> new Object());
        synchronized (lock) {
            String runId = runIdForUser(userId);
            HarnessRun existingRun = findRun(runId);
            Pack existingPack = findPack(runId);
            if (existingPack != null && "DONE".equals(existingPack.getStatus())) {
                if (existingRun != null && existingRun.getUserId() != null
                        && !existingRun.getUserId().equals(userId)) {
                    throw new IllegalStateException("示例课程包归属异常");
                }
                return summaryFor(existingPack);
            }
            try {
                seedSample(userId, runId, existingRun, existingPack);
            } catch (DuplicateKeyException exception) {
                Pack reloaded = findPack(runId);
                if (reloaded != null && "DONE".equals(reloaded.getStatus())) {
                    return summaryFor(reloaded);
                }
                LOGGER.warn("示例课程包并发写入冲突且未能重新读取 runId={}", runId);
                throw exception;
            }
            Pack saved = findPack(runId);
            if (saved == null) {
                throw new IllegalStateException("示例课程包创建失败");
            }
            return summaryFor(saved);
        }
    }

    public PaperService.VariantQuestionView sampleVariant(String runId, Long paperId, Integer questionNo,
                                                          PaperService.QuestionView original,
                                                          List<String> avoidStems) {
        if (questionNo == null) {
            throw new MaterialNotFoundException("题目不存在");
        }
        List<VariantSpec> variants = variantsByQuestionNo.get(questionNo);
        if (variants == null || variants.isEmpty()) {
            throw new MaterialNotFoundException("题目不存在");
        }
        Set<String> avoided = new LinkedHashSet<>();
        if (avoidStems != null) {
            for (String stem : avoidStems) {
                if (stem != null && !stem.isBlank()) {
                    avoided.add(stem.strip());
                }
            }
        }
        VariantSpec chosen = variants.stream()
                .filter(variant -> !avoided.contains(variant.stem().strip()))
                .findFirst()
                .orElseGet(() -> variants.get(Integer.valueOf(
                        Math.floorMod(avoidStems == null ? 0 : avoidStems.size(), variants.size()))));
        String questionType = chosen.questionType();
        if (questionType == null || questionType.isBlank()) {
            questionType = original != null && original.questionType() != null
                    ? original.questionType() : "简答";
        }
        Map<String, String> source = original == null ? null : original.source();
        return new PaperService.VariantQuestionView(questionNo, questionType, chosen.stem(),
                chosen.options(), chosen.answer(), chosen.steps(), source);
    }

    public OfflineGrade gradeSampleSubjective(String runId, Integer questionNo, String studentAnswer) {
        if (questionNo == null) {
            throw new MaterialNotFoundException("题目不存在");
        }
        JsonNode question = mockQuestionsByNo.get(questionNo);
        if (question == null) {
            throw new MaterialNotFoundException("题目不存在");
        }
        if (studentAnswer == null || studentAnswer.isBlank()) {
            return new OfflineGrade(false, "未作答");
        }
        List<List<String>> groups = keywordGroups(question.path("gradeKeywords"));
        if (groups.isEmpty()) {
            return new OfflineGrade(false, "该题无离线判分关键词，请对照参考答案");
        }
        String normalized = normalizeKeywords(studentAnswer);
        if (normalized.isEmpty()) {
            return new OfflineGrade(false, "未识别到有效作答内容");
        }
        int matched = 0;
        for (List<String> group : groups) {
            boolean hit = false;
            for (String keyword : group) {
                String normalizedKeyword = normalizeKeywords(keyword);
                if (!normalizedKeyword.isEmpty() && normalized.contains(normalizedKeyword)) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                matched++;
            }
        }
        boolean correct = matched == groups.size();
        String reasoning = correct
                ? "关键要点完整，结论正确"
                : "命中 " + matched + "/" + groups.size() + " 组关键要点，请对照参考答案补充";
        return new OfflineGrade(correct, truncate(reasoning, 60));
    }

    private void seedSample(Long userId, String runId, HarnessRun existingRun, Pack existingPack) {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        List<MaterialType> materialTypes = new ArrayList<>();
        for (JsonNode materialNode : config.path("materials")) {
            materialTypes.add(parseMaterialType(text(materialNode, "type"), text(materialNode, "materialType")));
        }
        List<Long> materialIds = ensureMaterials(userId, materialTypes, now);
        List<SeededQuestion> questions = ensureQuestions(materialIds, materialTypes, now);
        ensureRun(userId, runId, existingRun, materialIds, now);

        JsonNode pointsNode = config.path("points");
        String title = textOrDefault(config, "title", DEFAULT_TITLE);
        String structureJson = buildStructureJson(pointsNode);
        Pack pack = existingPack;
        if (pack == null) {
            pack = new Pack();
            pack.setRunId(runId);
            pack.setTitle(title);
            pack.setStatus("DONE");
            pack.setStructureJson(structureJson);
            pack.setCreatedAt(now);
            packMapper.insert(pack);
        } else {
            cleanupPackChildren(pack.getId());
            pack.setTitle(title);
            pack.setStatus("DONE");
            pack.setStructureJson(structureJson);
            if (pack.getCreatedAt() == null) {
                pack.setCreatedAt(now);
            }
            packMapper.updateById(pack);
        }
        if (pack.getId() == null) {
            throw new IllegalStateException("示例课程包写入失败");
        }

        List<SeededPoint> seededPoints = new ArrayList<>();
        int order = 0;
        for (JsonNode pointNode : pointsNode) {
            PackPoint point = new PackPoint();
            point.setPackId(pack.getId());
            point.setSection(text(pointNode, "section"));
            point.setPointName(text(pointNode, "pointName"));
            point.setConclusion(text(pointNode, "conclusion"));
            point.setStatus("DONE");
            point.setOrderIndex(order++);
            point.setExamPaperHits(pointNode.path("examPaperHits").asInt(0));
            point.setPastExamHits(pointNode.path("pastExamHits").asInt(0));
            point.setTotalQuestionHits(pointNode.path("totalQuestionHits").asInt(0));
            point.setExamHeatScore(pointNode.path("examHeatScore").asDouble(0.0));
            point.setExamYearsJson(writeExamYears(pointNode));
            packPointMapper.insert(point);
            if (point.getId() == null) {
                throw new IllegalStateException("示例考点写入失败");
            }
            List<PackEvidence> pointEvidences = new ArrayList<>();
            for (JsonNode evidenceNode : pointNode.path("evidences")) {
                pointEvidences.add(seedEvidence(evidenceNode, point.getId(), materialIds, questions));
            }
            seededPoints.add(new SeededPoint(point, pointEvidences));
            Set<Long> linkedQuestions = new LinkedHashSet<>();
            for (JsonNode linkNode : pointNode.path("pointQuestions")) {
                seedPointQuestion(linkNode, pack.getId(), point.getId(), questions, linkedQuestions);
            }
        }

        seedQuickRefs(pack.getId(), materialIds, questions);
        seedContrasts(pack.getId(), materialIds, questions);
        seedEmphases(pack.getId(), materialIds, seededPoints);
        seedMockPapers(runId, seededPoints, now);
        seedAssistantSession(userId, runId, seededPoints, now);
    }

    private List<Long> ensureMaterials(Long userId, List<MaterialType> materialTypes, LocalDateTime now) {
        List<Long> ids = new ArrayList<>();
        int index = 0;
        for (JsonNode materialNode : config.path("materials")) {
            MaterialType type = materialTypes.get(index);
            String title = textOrDefault(materialNode, "title", "示例材料");
            String objectKey = textOrDefault(materialNode, "objectKey", "sample/material-" + index + ".pdf");
            int pageCount = materialNode.path("pageCount").asInt(0);
            Material material = findExistingMaterial(userId, objectKey);
            if (material == null) {
                material = new Material();
                material.setUserId(userId);
                material.setTitle(title);
                material.setMaterialType(type);
                material.setObjectKey(objectKey);
                material.setPageCount(pageCount > 0 ? pageCount : null);
                material.setStatus("READY");
                material.setPreprocessStage("DONE");
                material.setPreprocessAttempt(0);
                material.setCreatedAt(now);
                materialMapper.insert(material);
            } else {
                material.setUserId(userId);
                material.setTitle(title);
                material.setMaterialType(type);
                material.setObjectKey(objectKey);
                if (pageCount > 0) {
                    material.setPageCount(pageCount);
                }
                material.setStatus("READY");
                material.setPreprocessStage("DONE");
                if (material.getCreatedAt() == null) {
                    material.setCreatedAt(now);
                }
                materialMapper.updateById(material);
            }
            if (material.getId() == null) {
                throw new IllegalStateException("示例材料写入失败");
            }
            ids.add(material.getId());
            ensureMaterialBlocks(material.getId(), materialNode, now);
            index++;
        }
        return ids;
    }

    private Material findExistingMaterial(Long userId, String objectKey) {
        List<Material> rows = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .eq(Material::getUserId, userId));
        if (rows == null) {
            return null;
        }
        for (Material row : rows) {
            if (row != null && Objects.equals(row.getUserId(), userId)
                    && Objects.equals(row.getObjectKey(), objectKey)) {
                return row;
            }
        }
        return null;
    }

    private void ensureMaterialBlocks(Long materialId, JsonNode materialNode, LocalDateTime now) {
        Long existing = materialBlockMapper.selectCount(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId));
        if (existing != null && existing > 0) {
            return;
        }
        JsonNode blocks = materialNode.path("blocks");
        if (!blocks.isArray()) {
            return;
        }
        for (JsonNode blockNode : blocks) {
            MaterialBlock block = new MaterialBlock();
            block.setMaterialId(materialId);
            block.setBlockType(textOrDefault(blockNode, "blockType", "PARAGRAPH"));
            int pageNo = blockNode.path("pageNo").asInt(blockNode.path("page").asInt(0));
            if (pageNo > 0) {
                block.setPageNo(pageNo);
            }
            int slideNo = blockNode.path("slideNo").asInt(blockNode.path("slide").asInt(0));
            if (slideNo > 0) {
                block.setSlideNo(slideNo);
            }
            block.setBlockIndex(blockNode.path("blockIndex").asInt(0));
            block.setText(textOrDefault(blockNode, "text", ""));
            block.setCreatedAt(now);
            materialBlockMapper.insert(block);
        }
    }

    private List<SeededQuestion> ensureQuestions(List<Long> materialIds, List<MaterialType> materialTypes,
                                                 LocalDateTime now) {
        List<SeededQuestion> result = new ArrayList<>();
        for (JsonNode questionNode : config.path("questions")) {
            int materialIndex = questionNode.path("materialIndex").asInt(-1);
            if (materialIndex < 0 || materialIndex >= materialIds.size()) {
                throw new IllegalStateException("示例题目材料索引越界");
            }
            long materialId = materialIds.get(materialIndex);
            MaterialType sourceType = materialTypes.get(materialIndex);
            String questionNo = text(questionNode, "questionNo");
            String questionType = text(questionNode, "questionType");
            String section = text(questionNode, "section");
            String stem = text(questionNode, "stem");
            List<String> options = stringList(questionNode.path("options"));
            String optionsJson = options == null || options.isEmpty() ? null : writeJson(options);
            String answer = text(questionNode, "answer");
            Integer pageNo = jsonInt(questionNode, "pageNo");
            Integer slideNo = jsonInt(questionNode, "slideNo");
            int blockIndex = questionNode.path("blockIndex").asInt(0);
            Question question = findExistingQuestion(materialId, questionNo, stem);
            if (question == null) {
                question = new Question();
                question.setMaterialId(materialId);
                question.setSourceType(sourceType);
                question.setQuestionNo(questionNo);
                question.setQuestionType(questionType);
                question.setSection(section);
                question.setStem(stem);
                question.setOptionsJson(optionsJson);
                question.setAnswer(answer);
                question.setPageNo(pageNo);
                question.setSlideNo(slideNo);
                question.setBlockIndex(blockIndex);
                question.setCreatedAt(now);
                questionMapper.insert(question);
            }
            if (question.getId() == null) {
                throw new IllegalStateException("示例题目写入失败");
            }
            result.add(new SeededQuestion(question.getId(), materialId, questionNo,
                    sourceType == null ? "UNKNOWN" : sourceType.name(), stem, options, answer));
        }
        return result;
    }

    private Question findExistingQuestion(long materialId, String questionNo, String stem) {
        List<Question> rows = questionMapper.selectList(Wrappers.<Question>lambdaQuery()
                .eq(Question::getMaterialId, materialId));
        if (rows == null) {
            return null;
        }
        for (Question row : rows) {
            if (row != null && Objects.equals(row.getMaterialId(), materialId)
                    && Objects.equals(row.getQuestionNo(), questionNo)
                    && Objects.equals(row.getStem(), stem)) {
                return row;
            }
        }
        return null;
    }

    private HarnessRun ensureRun(Long userId, String runId, HarnessRun existing, List<Long> materialIds,
                                 LocalDateTime now) {
        String csv = materialIds.stream().map(String::valueOf).collect(Collectors.joining(","));
        HarnessRun run = existing;
        if (run == null) {
            run = new HarnessRun();
            run.setRunId(runId);
            run.setUserId(userId);
            run.setStatus("DONE");
            run.setMaterialIds(csv);
            run.setAttempts(1);
            run.setForceFailBatch(false);
            run.setCreatedAt(now);
            run.setFinishedAt(now);
            harnessRunMapper.insert(run);
        } else {
            if (run.getUserId() != null && !run.getUserId().equals(userId)) {
                throw new IllegalStateException("示例课程包归属异常");
            }
            run.setUserId(userId);
            run.setStatus("DONE");
            run.setMaterialIds(csv);
            run.setAttempts(1);
            if (run.getCreatedAt() == null) {
                run.setCreatedAt(now);
            }
            run.setFinishedAt(now);
            harnessRunMapper.updateById(run);
        }
        return run;
    }

    private void cleanupPackChildren(Long packId) {
        if (packId == null) {
            return;
        }
        List<PackPoint> oldPoints = packPointMapper.selectList(Wrappers.<PackPoint>lambdaQuery()
                .eq(PackPoint::getPackId, packId));
        if (oldPoints != null) {
            for (PackPoint point : oldPoints) {
                if (point == null || point.getId() == null || !Objects.equals(point.getPackId(), packId)) {
                    continue;
                }
                packEvidenceMapper.delete(Wrappers.<PackEvidence>lambdaQuery()
                        .eq(PackEvidence::getPointId, point.getId()));
                packPointQuestionMapper.delete(Wrappers.<PackPointQuestion>lambdaQuery()
                        .eq(PackPointQuestion::getPointId, point.getId()));
            }
        }
        packPointMapper.delete(Wrappers.<PackPoint>lambdaQuery().eq(PackPoint::getPackId, packId));
        packQuickRefMapper.delete(Wrappers.<PackQuickRef>lambdaQuery().eq(PackQuickRef::getPackId, packId));
        packEmphasisMapper.delete(Wrappers.<PackEmphasis>lambdaQuery().eq(PackEmphasis::getPackId, packId));
        List<PackContrast> oldContrasts = packContrastMapper.selectList(Wrappers.<PackContrast>lambdaQuery()
                .eq(PackContrast::getPackId, packId));
        if (oldContrasts != null) {
            for (PackContrast contrast : oldContrasts) {
                if (contrast == null || contrast.getId() == null
                        || !Objects.equals(contrast.getPackId(), packId)) {
                    continue;
                }
                packContrastEvidenceMapper.delete(Wrappers.<PackContrastEvidence>lambdaQuery()
                        .eq(PackContrastEvidence::getContrastId, contrast.getId()));
            }
        }
        packContrastMapper.delete(Wrappers.<PackContrast>lambdaQuery().eq(PackContrast::getPackId, packId));
    }

    private PackEvidence seedEvidence(JsonNode evidenceNode, Long pointId, List<Long> materialIds,
                                      List<SeededQuestion> questions) {
        String evType = textOrDefault(evidenceNode, "evType", "TEXT");
        String snippet = text(evidenceNode, "snippet");
        if (snippet == null && "QUESTION".equalsIgnoreCase(evType)) {
            Integer questionIndex = jsonInt(evidenceNode, "questionIndex");
            if (questionIndex != null && questionIndex >= 0 && questionIndex < questions.size()) {
                snippet = buildQuestionSnippet(questions.get(questionIndex));
            }
        }
        PackEvidence evidence = new PackEvidence();
        evidence.setPointId(pointId);
        evidence.setEvType(evType);
        evidence.setLocatorJson(resolveLocatorJson(evidenceNode, materialIds, questions));
        evidence.setSnippet(truncate(snippet, 1024));
        evidence.setStatus("DONE");
        evidence.setReason(null);
        packEvidenceMapper.insert(evidence);
        return evidence;
    }

    private void seedPointQuestion(JsonNode linkNode, Long packId, Long pointId, List<SeededQuestion> questions,
                                   Set<Long> linkedQuestions) {
        Integer questionIndex = linkNode.isIntegralNumber()
                ? Integer.valueOf(linkNode.asInt()) : jsonInt(linkNode, "questionIndex");
        if (questionIndex == null) {
            return;
        }
        if (questionIndex < 0 || questionIndex >= questions.size()) {
            throw new IllegalStateException("示例关联题目索引越界");
        }
        SeededQuestion question = questions.get(questionIndex);
        if (!linkedQuestions.add(question.id())) {
            return;
        }
        PackPointQuestion row = new PackPointQuestion();
        row.setPackId(packId);
        row.setPointId(pointId);
        row.setMaterialId(question.materialId());
        row.setQuestionId(question.id());
        row.setSourceType(textOrDefault(linkNode, "sourceType", question.sourceType()));
        row.setYearTag(text(linkNode, "yearTag"));
        row.setIsRepeatStem(linkNode.path("isRepeatStem").asBoolean(false));
        row.setMatchReason(truncate(text(linkNode, "matchReason"), 200));
        packPointQuestionMapper.insert(row);
    }

    private void seedQuickRefs(Long packId, List<Long> materialIds, List<SeededQuestion> questions) {
        int order = 0;
        for (JsonNode refNode : config.path("quickRefs")) {
            PackQuickRef row = new PackQuickRef();
            row.setPackId(packId);
            row.setContent(textOrDefault(refNode, "content", ""));
            row.setEvType(textOrDefault(refNode, "evType", "TEXT"));
            row.setLocatorJson(resolveLocatorJson(refNode, materialIds, questions));
            row.setOrderIndex(order++);
            packQuickRefMapper.insert(row);
        }
    }

    private void seedContrasts(Long packId, List<Long> materialIds, List<SeededQuestion> questions) {
        int order = 0;
        for (JsonNode contrastNode : config.path("contrasts")) {
            PackContrast row = new PackContrast();
            row.setPackId(packId);
            row.setTitle(text(contrastNode, "title"));
            row.setLeftName(textOrDefault(contrastNode, "leftName", "左侧"));
            row.setLeftDesc(text(contrastNode, "leftDesc"));
            row.setRightName(textOrDefault(contrastNode, "rightName", "右侧"));
            row.setRightDesc(text(contrastNode, "rightDesc"));
            row.setOrderIndex(order++);
            packContrastMapper.insert(row);
            if (row.getId() == null) {
                throw new IllegalStateException("示例对比卡片写入失败");
            }
            seedContrastEvidence(row.getId(), "L", contrastNode.path("leftEvidence"), materialIds, questions);
            seedContrastEvidence(row.getId(), "R", contrastNode.path("rightEvidence"), materialIds, questions);
        }
    }

    private void seedContrastEvidence(Long contrastId, String side, JsonNode node, List<Long> materialIds,
                                      List<SeededQuestion> questions) {
        List<JsonNode> items = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(items::add);
        } else if (node != null && node.isObject()) {
            items.add(node);
        }
        for (JsonNode item : items) {
            PackContrastEvidence evidence = new PackContrastEvidence();
            evidence.setContrastId(contrastId);
            evidence.setSide(side);
            evidence.setEvType(textOrDefault(item, "evType", "TEXT"));
            evidence.setLocatorJson(resolveLocatorJson(item, materialIds, questions));
            evidence.setSnippet(truncate(text(item, "snippet"), 1024));
            evidence.setStatus("DONE");
            evidence.setReason(null);
            packContrastEvidenceMapper.insert(evidence);
        }
    }

    private void seedEmphases(Long packId, List<Long> materialIds, List<SeededPoint> seededPoints) {
        int order = 0;
        for (JsonNode emphasisNode : config.path("emphases")) {
            PackEmphasis row = new PackEmphasis();
            row.setPackId(packId);
            Integer materialIndex = jsonInt(emphasisNode, "materialIndex");
            Long materialId = materialIndex != null && materialIndex >= 0 && materialIndex < materialIds.size()
                    ? materialIds.get(materialIndex)
                    : (materialIds.isEmpty() ? null : materialIds.get(0));
            if (materialId == null) {
                throw new IllegalStateException("示例课堂叮嘱缺少材料");
            }
            row.setMaterialId(materialId);
            Integer pointIndex = jsonInt(emphasisNode, "pointIndex");
            Long pointId = pointIndex != null && pointIndex >= 0 && pointIndex < seededPoints.size()
                    ? seededPoints.get(pointIndex).point().getId() : null;
            row.setPointId(pointId);
            String category = textOrDefault(emphasisNode, "category", "MUST_TEST");
            row.setCategory(EMPHASIS_CATEGORIES.contains(category) ? category : "MUST_TEST");
            row.setSummary(textOrDefault(emphasisNode, "summary", ""));
            long startMs = emphasisNode.path("startMs").asLong(0L);
            long endMs = emphasisNode.path("endMs").asLong(startMs + 60_000L);
            if (endMs <= startMs) {
                endMs = startMs + 60_000L;
            }
            row.setStartMs(startMs);
            row.setEndMs(endMs);
            row.setOrderIndex(order++);
            packEmphasisMapper.insert(row);
        }
    }

    private void seedMockPapers(String runId, List<SeededPoint> seededPoints, LocalDateTime now) {
        JsonNode mockPaperNode = config.path("mockPaper");
        String description = text(mockPaperNode, "description");
        List<MockQuestionDraft> drafts = new ArrayList<>();
        for (JsonNode questionNode : mockPaperNode.path("questions")) {
            int questionNo = questionNode.path("questionNo").asInt(0);
            String questionType = textOrDefault(questionNode, "questionType", "简答");
            String stem = textOrDefault(questionNode, "stem", "");
            List<String> options = stringList(questionNode.path("options"));
            String optionsJson = options == null || options.isEmpty() ? null : writeJson(options);
            String answer = text(questionNode, "answer");
            String steps = text(questionNode, "steps");
            Integer pointIndex = jsonInt(questionNode, "pointIndex");
            Long pointId = null;
            String pointName = null;
            if (pointIndex != null && pointIndex >= 0 && pointIndex < seededPoints.size()) {
                PackPoint point = seededPoints.get(pointIndex).point();
                pointId = point.getId();
                pointName = point.getPointName();
            }
            Map<String, String> source = new LinkedHashMap<>();
            source.put("pointId", pointId == null ? "" : String.valueOf(pointId));
            source.put("pointName", pointName == null ? "" : pointName);
            drafts.add(new MockQuestionDraft(questionNo, questionType, stem, optionsJson, answer, steps,
                    writeJson(source)));
        }

        List<MockPaper> existingPapers = mockPaperMapper.selectList(Wrappers.<MockPaper>lambdaQuery()
                .eq(MockPaper::getRunId, runId));
        if (existingPapers != null) {
            for (MockPaper paper : existingPapers) {
                if (paper == null || paper.getId() == null || !Objects.equals(paper.getRunId(), runId)) {
                    continue;
                }
                mockQuestionMapper.delete(Wrappers.<MockQuestion>lambdaQuery()
                        .eq(MockQuestion::getPaperId, paper.getId()));
                mockPaperMapper.deleteById(paper.getId());
            }
        }

        MockPaper answerPaper = insertMockPaper(runId, description, "ANSWER", now);
        for (MockQuestionDraft draft : drafts) {
            insertMockQuestion(answerPaper.getId(), draft, draft.answer(), draft.steps());
        }
        MockPaper blankPaper = insertMockPaper(runId, description, "BLANK", now);
        for (MockQuestionDraft draft : drafts) {
            insertMockQuestion(blankPaper.getId(), draft, null, null);
        }
    }

    private MockPaper insertMockPaper(String runId, String description, String variant, LocalDateTime now) {
        MockPaper paper = new MockPaper();
        paper.setRunId(runId);
        paper.setDescription(description);
        paper.setVariant(variant);
        paper.setCreatedAt(now);
        mockPaperMapper.insert(paper);
        if (paper.getId() == null) {
            throw new IllegalStateException("示例模拟卷写入失败");
        }
        return paper;
    }

    private void insertMockQuestion(Long paperId, MockQuestionDraft draft, String answer, String steps) {
        MockQuestion row = new MockQuestion();
        row.setPaperId(paperId);
        row.setQuestionNo(draft.questionNo());
        row.setQuestionType(draft.questionType());
        row.setStem(draft.stem());
        row.setOptionsJson(draft.optionsJson());
        row.setAnswer(answer);
        row.setSteps(steps);
        row.setSourceJson(draft.sourceJson());
        mockQuestionMapper.insert(row);
    }

    private void seedAssistantSession(Long userId, String runId, List<SeededPoint> seededPoints, LocalDateTime now) {
        if (assistantSessionMapper == null || assistantMessageMapper == null) {
            return;
        }
        JsonNode sessionNode = config.path("assistantSession");
        if (!sessionNode.isObject()) {
            return;
        }
        String sessionId = UUID.nameUUIDFromBytes(("sujistudy-sample-assistant:" + runId)
                .getBytes(StandardCharsets.UTF_8)).toString();
        AssistantSession existing = assistantSessionMapper.selectById(sessionId);
        if (existing != null && existing.getUserId() != null && !existing.getUserId().equals(userId)) {
            throw new IllegalStateException("示例助手会话归属异常");
        }
        if (existing != null) {
            return;
        }
        JsonNode messagesNode = sessionNode.path("messages");
        AssistantSession session = new AssistantSession();
        session.setId(sessionId);
        session.setRunId(runId);
        session.setUserId(userId);
        session.setTitle(textOrDefault(sessionNode, "title", "示例答疑"));
        session.setMessageCount(messagesNode.size());
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        assistantSessionMapper.insert(session);
        int index = 0;
        for (JsonNode messageNode : messagesNode) {
            AssistantMessage message = new AssistantMessage();
            message.setSessionId(sessionId);
            String role = textOrDefault(messageNode, "role", "user");
            message.setRole(role);
            message.setContent(textOrDefault(messageNode, "content", ""));
            if ("assistant".equalsIgnoreCase(role) && messageNode.path("citations").isArray()) {
                List<AssistantView.Citation> citations = new ArrayList<>();
                for (JsonNode citationNode : messageNode.path("citations")) {
                    Integer pointIndex = jsonInt(citationNode, "pointIndex");
                    if (pointIndex == null || pointIndex < 0 || pointIndex >= seededPoints.size()) {
                        continue;
                    }
                    SeededPoint seededPoint = seededPoints.get(pointIndex);
                    PackPoint point = seededPoint.point();
                    Integer evidenceIndex = jsonInt(citationNode, "evidenceIndex");
                    PackEvidence evidence = null;
                    if (evidenceIndex != null && evidenceIndex >= 0
                            && evidenceIndex < seededPoint.evidences().size()) {
                        evidence = seededPoint.evidences().get(evidenceIndex);
                    } else if (!seededPoint.evidences().isEmpty()) {
                        evidence = seededPoint.evidences().get(0);
                    }
                    citations.add(new AssistantView.Citation(point.getId(), point.getPointName(),
                            evidence == null ? null : evidence.getId(),
                            evidence == null ? null : truncate(evidence.getSnippet(), 200)));
                }
                if (!citations.isEmpty()) {
                    message.setCitationsJson(writeJson(citations));
                }
            }
            message.setCreatedAt(now.plusSeconds(index));
            assistantMessageMapper.insert(message);
            index++;
        }
        session.setUpdatedAt(now.plusSeconds(Math.max(0, index - 1)));
        assistantSessionMapper.updateById(session);
    }

    private String resolveLocatorJson(JsonNode node, List<Long> materialIds, List<SeededQuestion> questions) {
        if (node == null) {
            return "{}";
        }
        if (node.path("locatorJson").isTextual() && !node.path("locatorJson").asText().isBlank()) {
            return node.path("locatorJson").asText().strip();
        }
        if (node.path("locator").isObject()) {
            return writeJson(node.path("locator"));
        }
        Integer questionIndex = jsonInt(node, "questionIndex");
        if (questionIndex != null) {
            if (questionIndex < 0 || questionIndex >= questions.size()) {
                throw new IllegalStateException("示例证据题目索引越界");
            }
            SeededQuestion question = questions.get(questionIndex);
            Map<String, Object> locator = new LinkedHashMap<>();
            locator.put("materialId", question.materialId());
            locator.put("question", question.questionNo());
            return writeJson(locator);
        }
        Integer materialIndex = jsonInt(node, "materialIndex");
        long materialId;
        if (materialIndex != null && materialIndex >= 0 && materialIndex < materialIds.size()) {
            materialId = materialIds.get(materialIndex);
        } else if (!materialIds.isEmpty()) {
            materialId = materialIds.get(0);
        } else {
            throw new IllegalStateException("示例材料缺失");
        }
        Map<String, Object> locator = new LinkedHashMap<>();
        locator.put("materialId", materialId);
        Integer page = jsonInt(node, "page");
        if (page == null) {
            page = jsonInt(node, "pageNo");
        }
        if (page != null) {
            locator.put("page", page);
        }
        Integer slide = jsonInt(node, "slide");
        if (slide == null) {
            slide = jsonInt(node, "slideNo");
        }
        if (slide != null) {
            locator.put("slide", slide);
        }
        Integer blockIndex = jsonInt(node, "blockIndex");
        if (blockIndex != null) {
            locator.put("blockIndex", blockIndex);
        }
        return writeJson(locator);
    }

    private String buildQuestionSnippet(SeededQuestion question) {
        StringBuilder snippet = new StringBuilder();
        snippet.append("### 原题（第 ").append(question.questionNo()).append(" 题）\n\n")
                .append(question.stem() == null ? "" : question.stem());
        if (question.options() != null && !question.options().isEmpty()) {
            for (String option : question.options()) {
                if (option != null) {
                    snippet.append("\n- ").append(option);
                }
            }
        }
        if (question.answer() != null && !question.answer().isBlank()) {
            snippet.append("\n\n**参考答案**：").append(question.answer());
        }
        return truncate(snippet.toString(), 1024);
    }

    private String buildStructureJson(JsonNode pointsNode) {
        Map<String, List<String>> grouped = new LinkedHashMap<>();
        for (JsonNode sectionNode : config.path("sections")) {
            String section = sectionNode.isTextual() ? sectionNode.asText() : text(sectionNode, "title");
            if (section != null && !section.isBlank()) {
                grouped.computeIfAbsent(section.strip(), key -> new ArrayList<>());
            }
        }
        for (JsonNode pointNode : pointsNode) {
            String section = text(pointNode, "section");
            String pointName = text(pointNode, "pointName");
            if (section == null || pointName == null) {
                continue;
            }
            grouped.computeIfAbsent(section, key -> new ArrayList<>()).add(pointName);
        }
        List<Map<String, Object>> structure = new ArrayList<>();
        grouped.forEach((section, points) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("section", section);
            entry.put("points", points);
            structure.add(entry);
        });
        return writeJson(structure);
    }

    private String writeExamYears(JsonNode pointNode) {
        JsonNode yearsNode = pointNode.path("examYears");
        if (!yearsNode.isArray()) {
            String raw = text(pointNode, "examYearsJson");
            return raw == null ? "[]" : raw;
        }
        List<String> years = new ArrayList<>();
        for (JsonNode yearNode : yearsNode) {
            if (yearNode != null && yearNode.isValueNode()) {
                String year = yearNode.asText();
                if (year != null && !year.isBlank()) {
                    years.add(year.strip());
                }
            }
        }
        return writeJson(years);
    }

    private void loadMockPaperCatalog() {
        JsonNode mockPaper = config.path("mockPaper");
        for (JsonNode questionNode : mockPaper.path("questions")) {
            Integer questionNo = jsonInt(questionNode, "questionNo");
            if (questionNo == null) {
                continue;
            }
            mockQuestionsByNo.put(questionNo, questionNode);
            List<VariantSpec> variants = new ArrayList<>();
            for (JsonNode variantNode : questionNode.path("variants")) {
                String stem = text(variantNode, "stem");
                if (stem == null) {
                    continue;
                }
                variants.add(new VariantSpec(text(variantNode, "questionType"), stem,
                        stringList(variantNode.path("options")), text(variantNode, "answer"),
                        text(variantNode, "steps")));
            }
            variantsByQuestionNo.put(questionNo, variants);
        }
    }

    private static JsonNode loadConfig(ObjectMapper objectMapper) {
        ClassPathResource resource = new ClassPathResource(RESOURCE_PATH);
        try (InputStream input = resource.getInputStream()) {
            JsonNode root = objectMapper.readTree(input);
            if (root == null || !root.isObject()) {
                throw new IllegalStateException("示例课程包资源格式无效");
            }
            return root;
        } catch (IOException exception) {
            throw new IllegalStateException("加载示例课程包失败：" + RESOURCE_PATH, exception);
        }
    }

    private Pack findPack(String runId) {
        return packMapper.selectOne(Wrappers.<Pack>lambdaQuery().eq(Pack::getRunId, runId));
    }

    private HarnessRun findRun(String runId) {
        return harnessRunMapper.selectOne(Wrappers.<HarnessRun>lambdaQuery().eq(HarnessRun::getRunId, runId));
    }

    private PackService.NoteSummary summaryFor(Pack pack) {
        Long count = packPointMapper.selectCount(Wrappers.<PackPoint>lambdaQuery()
                .eq(PackPoint::getPackId, pack.getId()));
        long pointCount = count == null ? 0L : count;
        LocalDateTime createdAt = pack.getCreatedAt() == null ? LocalDateTime.now() : pack.getCreatedAt();
        String title = pack.getTitle() == null ? DEFAULT_TITLE : pack.getTitle();
        return new PackService.NoteSummary(pack.getRunId(), title,
                createdAt.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME), pointCount);
    }

    private List<List<String>> keywordGroups(JsonNode gradeKeywords) {
        List<List<String>> groups = new ArrayList<>();
        if (gradeKeywords == null || !gradeKeywords.isArray()) {
            return groups;
        }
        for (JsonNode entry : gradeKeywords) {
            List<String> group = new ArrayList<>();
            if (entry != null && entry.isArray()) {
                for (JsonNode keyword : entry) {
                    if (keyword != null && keyword.isTextual() && !keyword.asText().isBlank()) {
                        group.add(keyword.asText());
                    }
                }
            } else if (entry != null && entry.isTextual() && !entry.asText().isBlank()) {
                group.add(entry.asText());
            }
            if (!group.isEmpty()) {
                groups.add(group);
            }
        }
        return groups;
    }

    private static String normalizeKeywords(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder result = new StringBuilder();
        normalized.codePoints().filter(Character::isLetterOrDigit).forEach(result::appendCodePoint);
        return result.toString();
    }

    private static MaterialType parseMaterialType(String rawType, String rawMaterialType) {
        String value = rawType != null && !rawType.isBlank() ? rawType : rawMaterialType;
        if (value == null || value.isBlank()) {
            return MaterialType.LECTURE_PDF;
        }
        String normalized = value.strip().toUpperCase(Locale.ROOT);
        if ("LECTURE".equals(normalized)) {
            return MaterialType.LECTURE_PDF;
        }
        try {
            return MaterialType.valueOf(normalized);
        } catch (IllegalArgumentException exception) {
            return MaterialType.LECTURE_PDF;
        }
    }

    private String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("示例课程包序列化失败", exception);
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.isTextual() ? value.textValue() : value.asText();
        if (text == null || text.isBlank()) {
            return null;
        }
        return text.strip();
    }

    private static String textOrDefault(JsonNode node, String field, String fallback) {
        String value = text(node, field);
        return value == null ? fallback : value;
    }

    private static Integer jsonInt(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value.isIntegralNumber() && value.canConvertToInt()) {
            return value.asInt();
        }
        if (value.isTextual()) {
            try {
                return Integer.valueOf(value.asText().strip());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static List<String> stringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (item == null || item.isNull()) {
                values.add(null);
                continue;
            }
            String value = item.asText();
            values.add(value == null ? null : value.strip());
        }
        return values.isEmpty() ? null : values;
    }

    private static String truncate(String text, int maxCodePoints) {
        if (text == null) {
            return null;
        }
        if (text.codePointCount(0, text.length()) <= maxCodePoints) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints));
    }

    public record OfflineGrade(boolean correct, String reasoning) {
    }

    private record VariantSpec(String questionType, String stem, List<String> options, String answer, String steps) {
    }

    private record SeededQuestion(Long id, long materialId, String questionNo, String sourceType,
                                  String stem, List<String> options, String answer) {
    }

    private record SeededPoint(PackPoint point, List<PackEvidence> evidences) {
    }

    private record MockQuestionDraft(int questionNo, String questionType, String stem, String optionsJson,
                                     String answer, String steps, String sourceJson) {
    }
}
