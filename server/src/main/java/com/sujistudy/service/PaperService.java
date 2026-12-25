package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.MockPaper;
import com.sujistudy.entity.MockQuestion;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.Question;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.lock.LocalRowLockManager;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MockPaperMapper;
import com.sujistudy.mapper.MockQuestionMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class PaperService {

    public static final int DEFAULT_QUESTION_COUNT = 10;
    public static final int MAX_QUESTION_COUNT = 20;
    private static final String ANSWER = "ANSWER";
    private static final String BLANK = "BLANK";
    private static final Set<String> CHOICE_QUESTION_TYPES = Set.of(
            "单选", "多选", "CHOICE", "SINGLE", "MULTIPLE");

    private final PackMapper packMapper;
    private final PackPointMapper packPointMapper;
    private final PackEvidenceMapper packEvidenceMapper;
    private final HarnessRunMapper harnessRunMapper;
    private final QuestionMapper questionMapper;
    private final MockPaperMapper mockPaperMapper;
    private final MockQuestionMapper mockQuestionMapper;
    private final LlmSupport llmSupport;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private LocalRowLockManager localRowLockManager = LocalRowLockManager.withoutLocking();
    private SamplePackService samplePackService;

    public PaperService(PackMapper packMapper, PackPointMapper packPointMapper, PackEvidenceMapper packEvidenceMapper,
                        HarnessRunMapper harnessRunMapper, QuestionMapper questionMapper,
                        MockPaperMapper mockPaperMapper, MockQuestionMapper mockQuestionMapper,
                        LlmSupport llmSupport) {
        this.packMapper = packMapper;
        this.packPointMapper = packPointMapper;
        this.packEvidenceMapper = packEvidenceMapper;
        this.harnessRunMapper = harnessRunMapper;
        this.questionMapper = questionMapper;
        this.mockPaperMapper = mockPaperMapper;
        this.mockQuestionMapper = mockQuestionMapper;
        this.llmSupport = llmSupport;
    }

    @Autowired(required = false)
    public void setLocalRowLockManager(LocalRowLockManager localRowLockManager) {
        if (localRowLockManager != null) {
            this.localRowLockManager = localRowLockManager;
        }
    }

    @Autowired(required = false)
    public void setSamplePackService(SamplePackService samplePackService) {
        this.samplePackService = samplePackService;
    }

    @Transactional
    public PaperPair generate(String runId, String description) {
        return generate(runId, description, (stage, percent) -> {});
    }

    @Transactional
    public PaperPair generate(String runId, String description, ProgressSink progress) {
        return generate(runId, description, null, progress);
    }

    @Transactional
    public PaperPair generate(String runId, String description, int questionCount) {
        if (questionCount < 1 || questionCount > MAX_QUESTION_COUNT) {
            throw new IllegalArgumentException("模拟卷题数须为 1 至 " + MAX_QUESTION_COUNT + " 道");
        }
        return generate(runId, description, questionCount, (stage, percent) -> {});
    }

    private PaperPair generate(String runId, String description, Integer questionCount, ProgressSink progress) {
        Pack pack = packMapper.selectOne(Wrappers.<Pack>lambdaQuery().eq(Pack::getRunId, runId));
        if (pack == null) {
            throw new IllegalArgumentException("尚未生成复习笔记");
        }
        List<PackPoint> points = packPointMapper.selectList(Wrappers.<PackPoint>lambdaQuery()
                .eq(PackPoint::getPackId, pack.getId())
                .orderByAsc(PackPoint::getOrderIndex, PackPoint::getId));
        Map<String, Integer> frequencies = questionTypeFrequencies(runId);
        String storedDescription = blankToNull(description == null ? null : description.strip());
        progress.update(Stage.SELECTING, 20);
        if (storedDescription != null) {
            points = selectPoints(points, description, questionCount != null);
        }
        if (questionCount != null && points.isEmpty()) {
            throw new PaperScopeException("出题范围内没有可用考点，请调整范围。");
        }
        String scope = storedDescription == null ? "使用默认模板，覆盖所列考点。"
                : "按以下描述限定出题范围与难度：\n" + storedDescription
                + "\n只从与该描述相关的考点中出题，不相关的考点不要出。"
                + (questionCount == null ? "题量可以少于 " + DEFAULT_QUESTION_COUNT + " 题，" : "")
                + "不得为了凑满题量引入范围外考点。";
        String target = questionCount == null
                ? "目标为 " + DEFAULT_QUESTION_COUNT + " 道，题量服从出题范围"
                : "在给定范围内恰好生成 " + questionCount + " 道题";
        List<PackPoint> promptPoints = orderPointsForPrompt(points);
        Map<Long, PackEvidence> firstEvidence = firstEvidenceByPoint(promptPoints);
        Map<String, Map<String, String>> sourcesByPointName = new LinkedHashMap<>();
        StringBuilder pointText = new StringBuilder();
        boolean hasHeat = false;
        for (PackPoint point : promptPoints) {
            String pointName = point.getPointName();
            sourcesByPointName.putIfAbsent(pointName.strip(), questionSource(pointName, firstEvidence.get(point.getId())));
            pointText.append("- ").append(pointName);
            if (heatOf(point) > 0) {
                hasHeat = true;
                pointText.append(' ').append(examFrequencyLabel(point));
            }
            pointText.append('\n');
        }
        String heatGuidance = hasHeat
                ? "考点后标注了历年真题频次与热度，高热度考点已排在前面，请将其作为优先覆盖参考。\n"
                : "";
        String prompt = """
                请根据复习包生成模拟题，%s，禁止编造材料外的考点。
                参考题库题型频次安排题型。答案和解题步骤按教材符号与步骤组织。
                答案和步骤仅放入 answer 和 steps 字段，留白版不得出现答案或步骤。
                %s%s
                题库题型频次：%s
                考点：
                %s
                仅返回 JSON 对象 {"questions":[...]}。
                每题包含 type、pointName、stem、options、answer、steps。
                pointName 必须与上面给定的一个考点名逐字一致。
                options 为字符串数组，无选项时填 null。
                """.formatted(target, scope, heatGuidance, writeJson(frequencies), pointText);
        progress.update(Stage.GENERATING, 25);
        JsonNode generated = llmSupport.completeJson(prompt);
        progress.update(Stage.GENERATING, 85);
        List<QuestionView> questions = parseQuestions(generated.path("questions"), sourcesByPointName);
        if (questionCount != null) {
            if (questions.size() < questionCount) {
                throw new PaperScopeException("生成的有效题目不足，请减少题数或调整范围。");
            }
            questions = questions.subList(0, questionCount);
        }
        progress.update(Stage.SAVING, 92);
        // 同一运行的两份卷连续写入，避免并发生成时交错。
        var runQuery = Wrappers.<HarnessRun>lambdaQuery()
                .select(HarnessRun::getId)
                .eq(HarnessRun::getRunId, runId);
        if (localRowLockManager.supportsSelectForUpdate()) {
            runQuery.last("FOR UPDATE");
        } else {
            localRowLockManager.lockRow("harness_run", runId);
        }
        HarnessRun run = harnessRunMapper.selectOne(runQuery);
        if (run == null) {
            throw new MaterialNotFoundException("运行不存在");
        }
        PaperView answer = insertPaper(runId, storedDescription, ANSWER, questions);
        PaperView blank = insertPaper(runId, storedDescription, BLANK, withoutAnswers(questions));
        return new PaperPair(answer, blank);
    }

    public VariantQuestionView generateVariant(String runId, Long paperId, Integer questionNo,
                                               List<String> avoidStems) {
        if (paperId == null || paperId <= 0) {
            throw new IllegalArgumentException("请提供有效的模拟卷编号");
        }
        if (questionNo == null || questionNo <= 0) {
            throw new IllegalArgumentException("请提供有效的题号");
        }
        MockPaper target = mockPaperMapper.selectById(paperId);
        if (target == null || runId == null || !runId.equals(target.getRunId())) {
            throw new MaterialNotFoundException("模拟卷不存在");
        }
        PaperView targetPaper = toView(target);
        PaperView answerPaper = ANSWER.equals(target.getVariant())
                ? targetPaper : answerForBlank(runId, targetPaper);
        QuestionView original = answerPaper.questions().stream()
                .filter(question -> Objects.equals(question.questionNo(), questionNo))
                .findFirst()
                .orElseThrow(() -> new MaterialNotFoundException("题目不存在"));
        String pointName = original.source() == null ? null : original.source().get("pointName");
        Pack pack = packMapper.selectOne(Wrappers.<Pack>lambdaQuery().eq(Pack::getRunId, runId));
        PackPoint point = null;
        if (pack != null && pointName != null && !pointName.isBlank()) {
            List<PackPoint> points = packPointMapper.selectList(Wrappers.<PackPoint>lambdaQuery()
                    .eq(PackPoint::getPackId, pack.getId())
                    .orderByAsc(PackPoint::getOrderIndex, PackPoint::getId));
            if (points != null) {
                String wantedPointName = pointName.strip();
                point = points.stream()
                        .filter(candidate -> candidate != null && candidate.getPointName() != null
                                && candidate.getPointName().strip().equals(wantedPointName))
                        .findFirst()
                        .orElse(null);
            }
        }
        List<PackEvidence> evidences = List.of();
        if (point != null) {
            List<PackEvidence> snippets = packEvidenceMapper.selectList(Wrappers.<PackEvidence>lambdaQuery()
                    .eq(PackEvidence::getPointId, point.getId())
                    .orderByAsc(PackEvidence::getId));
            if (snippets != null) {
                evidences = snippets.stream()
                        .filter(evidence -> evidence != null && evidence.getSnippet() != null
                                && !evidence.getSnippet().isBlank())
                        .limit(2)
                        .toList();
            }
        }
        List<String> recentStems = avoidStems == null ? List.of() : avoidStems.stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(stem -> !stem.isEmpty())
                .limit(5)
                .toList();
        if (samplePackService != null && SamplePackService.isSampleRun(runId)) {
            return samplePackService.sampleVariant(runId, paperId, questionNo, original, recentStems);
        }
        JsonNode generated = llmSupport.completeJson(buildVariantPrompt(original, point, evidences, recentStems));
        String questionType = generated.path("questionType").asText("").strip();
        if (questionType.isEmpty()) {
            questionType = original.questionType() == null ? "简答" : original.questionType().strip();
        }
        String stem = generated.path("stem").asText("").strip();
        String answer = generated.path("answer").asText("").strip();
        if (stem.isEmpty() || answer.isEmpty()) {
            throw new IllegalStateException("变式题生成结果不完整，请重试");
        }
        List<String> options = variantOptions(generated.path("options"));
        if (isChoiceQuestionType(questionType) && (options == null || options.size() < 2)) {
            throw new IllegalStateException("变式题生成结果不完整，请重试");
        }
        String steps = blankToNull(generated.path("steps").asText(null));
        return new VariantQuestionView(questionNo, questionType, stem, options, answer, steps, original.source());
    }

    private String buildVariantPrompt(QuestionView original, PackPoint point, List<PackEvidence> evidences,
                                      List<String> recentStems) {
        StringBuilder context = new StringBuilder();
        String pointName = original.source() == null ? null : original.source().get("pointName");
        if (pointName != null && !pointName.isBlank()) {
            context.append("核心考点：").append(pointName.strip()).append('\n');
        }
        if (point != null && point.getConclusion() != null && !point.getConclusion().isBlank()) {
            context.append("考点结论：").append(point.getConclusion().strip()).append('\n');
        }
        if (!evidences.isEmpty()) {
            context.append("事实依据：\n");
            for (PackEvidence evidence : evidences) {
                context.append("- ").append(evidence.getSnippet().strip()).append('\n');
            }
        }
        StringBuilder avoid = new StringBuilder();
        if (recentStems.isEmpty()) {
            avoid.append("无\n");
        } else {
            for (String stem : recentStems) {
                avoid.append("- ").append(stem).append('\n');
            }
        }
        return """
                请基于原题生成 1 道变式题，考查同一核心知识点，并更换题干情境、数字或选项表述。
                不得直接重复原题题干，也要避开下面列出的近期题干。
                原题题型：%s
                原题题干：%s
                原题选项：%s
                原题答案：%s
                原题解析：%s
                %s近期题干（避免重复）：
                %s仅返回 JSON 对象 {"questionType":"...","stem":"...","options":[...]或null,"answer":"...","steps":"..."}。
                """.formatted(
                Objects.toString(original.questionType(), "简答"),
                Objects.toString(original.stem(), ""),
                original.options() == null ? "无" : writeJson(original.options()),
                Objects.toString(original.answer(), ""),
                Objects.toString(original.steps(), ""),
                context,
                avoid);
    }

    private static List<String> variantOptions(JsonNode optionEntries) {
        if (optionEntries == null || !optionEntries.isArray() || optionEntries.isEmpty()) {
            return null;
        }
        List<String> options = new ArrayList<>();
        for (JsonNode entry : optionEntries) {
            if (entry == null || entry.isNull()) {
                continue;
            }
            String value = entry.isTextual() ? entry.textValue() : entry.toString();
            if (value == null || value.isBlank()) {
                continue;
            }
            options.add(value.strip());
        }
        return options.isEmpty() ? null : options;
    }

    private static boolean isChoiceQuestionType(String questionType) {
        if (questionType == null) {
            return false;
        }
        String stripped = questionType.strip();
        return CHOICE_QUESTION_TYPES.contains(stripped)
                || CHOICE_QUESTION_TYPES.contains(stripped.toUpperCase(Locale.ROOT));
    }

    private static double heatOf(PackPoint point) {
        Double heat = point == null ? null : point.getExamHeatScore();
        return heat == null ? 0.0 : heat;
    }

    private static List<PackPoint> orderPointsForPrompt(List<PackPoint> points) {
        List<PackPoint> ordered = new ArrayList<>(points);
        ordered.sort(Comparator.comparingDouble(PaperService::heatOf).reversed());
        return ordered;
    }

    private String examFrequencyLabel(PackPoint point) {
        StringBuilder label = new StringBuilder();
        label.append("[考频：真题 ")
                .append(point.getPastExamHits() == null ? 0 : point.getPastExamHits())
                .append(" 份，题库 ")
                .append(point.getExamPaperHits() == null ? 0 : point.getExamPaperHits())
                .append(" 份，命中 ")
                .append(point.getTotalQuestionHits() == null ? 0 : point.getTotalQuestionHits())
                .append(" 题，热度 ")
                .append(formatHeat(heatOf(point)));
        String years = readableYears(point.getExamYearsJson());
        if (!years.isEmpty()) {
            label.append("，年份 ").append(years);
        }
        label.append(']');
        return label.toString();
    }

    private static String formatHeat(double heat) {
        return BigDecimal.valueOf(heat).stripTrailingZeros().toPlainString();
    }

    private String readableYears(String examYearsJson) {
        if (examYearsJson == null || examYearsJson.isBlank()) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(examYearsJson);
            if (node != null && node.isArray()) {
                List<String> values = new ArrayList<>();
                for (JsonNode entry : node) {
                    if (entry.isTextual() && !entry.textValue().isBlank()) {
                        values.add(entry.textValue());
                    }
                }
                return String.join("、", values);
            }
        } catch (JsonProcessingException ignored) {
            return examYearsJson.strip();
        }
        return examYearsJson.strip();
    }

    private List<PackPoint> selectPoints(List<PackPoint> points, String description, boolean requireMatch) {
        String selectionPrompt = """
                请从以下复习包考点中筛选模拟卷考点。
                用户描述：
                %s
                全部考点名：
                %s
                只返回与描述直接相关的考点，宁少勿多。
                考点名必须与列表中的名称逐字一致。仅返回 JSON 对象 {"points":["考点名",...]}。
                """.formatted(description, writeJson(points.stream().map(PackPoint::getPointName).toList()));
        JsonNode selection;
        try {
            selection = llmSupport.completeJson(selectionPrompt).path("points");
        } catch (RuntimeException exception) {
            if (requireMatch) {
                throw exception;
            }
            return points;
        }
        if (!selection.isArray()) {
            return requireMatch ? List.of() : points;
        }
        Set<String> selectedNames = new HashSet<>();
        for (JsonNode entry : selection) {
            if (entry.isTextual()) {
                selectedNames.add(entry.textValue().strip());
            }
        }
        List<PackPoint> selected = points.stream()
                .filter(point -> selectedNames.contains(point.getPointName().strip()))
                .toList();
        return selected.isEmpty() && !requireMatch ? points : selected;
    }

    private Map<String, Integer> questionTypeFrequencies(String runId) {
        HarnessRun run = harnessRunMapper.selectOne(Wrappers.<HarnessRun>lambdaQuery()
                .eq(HarnessRun::getRunId, runId));
        Map<String, Integer> frequencies = new LinkedHashMap<>();
        if (run == null || run.getMaterialIds() == null) {
            return frequencies;
        }
        List<Long> materialIds = Arrays.stream(run.getMaterialIds().split(","))
                .map(String::strip)
                .filter(id -> !id.isEmpty())
                .map(Long::valueOf)
                .toList();
        if (!materialIds.isEmpty()) {
            for (Question question : questionMapper.selectList(Wrappers.<Question>lambdaQuery()
                    .in(Question::getMaterialId, materialIds))) {
                String type = question.getQuestionType();
                frequencies.merge(type == null || type.isBlank() ? "未分类" : type.strip(), 1, Integer::sum);
            }
        }
        return frequencies;
    }

    private Map<Long, PackEvidence> firstEvidenceByPoint(List<PackPoint> points) {
        Map<Long, PackEvidence> evidenceByPoint = new LinkedHashMap<>();
        if (!points.isEmpty()) {
            List<Long> pointIds = points.stream().map(PackPoint::getId).toList();
            for (PackEvidence evidence : packEvidenceMapper.selectList(Wrappers.<PackEvidence>lambdaQuery()
                    .in(PackEvidence::getPointId, pointIds)
                    .orderByAsc(PackEvidence::getId))) {
                evidenceByPoint.putIfAbsent(evidence.getPointId(), evidence);
            }
        }
        return evidenceByPoint;
    }

    private Map<String, String> questionSource(String pointName, PackEvidence evidence) {
        Map<String, String> source = new LinkedHashMap<>();
        source.put("pointName", pointName);
        if (evidence != null) {
            String locatorJson = evidence.getLocatorJson();
            if (locatorJson != null) {
                try {
                    JsonNode locator = objectMapper.reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(locatorJson);
                    if (locator.isObject()) {
                        locator.fields().forEachRemaining(field -> source.putIfAbsent(field.getKey(), stringValue(field.getValue())));
                    }
                } catch (JsonProcessingException ignored) {
                    // Keep the known point and evidence type when the locator is malformed.
                }
            }
            source.put("evType", evidence.getEvType());
        }
        return source;
    }

    private List<QuestionView> parseQuestions(JsonNode entries, Map<String, Map<String, String>> sourcesByPointName) {
        List<QuestionView> questions = new ArrayList<>();
        if (!entries.isArray()) {
            return questions;
        }
        for (JsonNode entry : entries) {
            String pointName = entry.path("pointName").textValue();
            Map<String, String> source = pointName == null ? null : sourcesByPointName.get(pointName.strip());
            String stem = entry.path("stem").asText("").trim();
            if (source == null || stem.isBlank() || stem.length() < 6) {
                continue;
            }
            String type = entry.path("type").asText("").strip();
            List<String> options = new ArrayList<>();
            JsonNode optionEntries = entry.path("options");
            if (optionEntries.isArray()) {
                optionEntries.forEach(option -> options.add(option.isNull() ? null : blankToNull(stringValue(option))));
            }
            questions.add(new QuestionView(questions.size() + 1, type.isEmpty() ? "简答" : type, stem,
                    options.isEmpty() ? null : options, blankToNull(entry.path("answer").asText(null)),
                    blankToNull(entry.path("steps").asText(null)), source));
        }
        return questions;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String stringValue(JsonNode value) {
        return value.isTextual() ? value.textValue() : value.toString();
    }

    private PaperView insertPaper(String runId, String description, String variant, List<QuestionView> questions) {
        MockPaper paper = new MockPaper();
        paper.setRunId(runId);
        paper.setDescription(description);
        paper.setVariant(variant);
        mockPaperMapper.insert(paper);
        for (QuestionView question : questions) {
            MockQuestion row = new MockQuestion();
            row.setPaperId(paper.getId());
            row.setQuestionNo(question.questionNo());
            row.setQuestionType(question.questionType());
            row.setStem(question.stem());
            row.setOptionsJson(writeJson(question.options()));
            row.setAnswer(question.answer());
            row.setSteps(question.steps());
            row.setSourceJson(writeJson(question.source()));
            mockQuestionMapper.insert(row);
        }
        return new PaperView(paper.getId(), description, variant, questions);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PaperPair latest(String runId) {
        MockPaper answer = latestPaper(runId, ANSWER);
        MockPaper blank = latestPaper(runId, BLANK);
        if (answer == null || blank == null) {
            throw new IllegalArgumentException("尚未生成模拟卷");
        }
        return new PaperPair(toView(answer), toView(blank));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PaperPair get(String runId, Long paperId) {
        PaperView blank = requireBlankPaper(runId, paperId);
        return new PaperPair(answerForBlank(runId, blank), blank);
    }

    PaperView answerForBlank(String runId, Long paperId) {
        return answerForBlank(runId, requireBlankPaper(runId, paperId));
    }

    private PaperView requireBlankPaper(String runId, Long paperId) {
        if (paperId == null || paperId <= 0) {
            throw new IllegalArgumentException("请提供有效的模拟卷编号");
        }
        MockPaper blank = mockPaperMapper.selectById(paperId);
        if (blank == null || !runId.equals(blank.getRunId())) {
            throw new MaterialNotFoundException("模拟卷不存在");
        }
        if (!BLANK.equals(blank.getVariant())) {
            throw new IllegalArgumentException("仅支持提交留白卷");
        }
        return toView(blank);
    }

    private PaperView answerForBlank(String runId, PaperView blank) {
        List<QuestionView> blankQuestions = blank.questions();
        List<MockPaper> earlierPapers = mockPaperMapper.selectList(Wrappers.<MockPaper>lambdaQuery()
                .select(MockPaper::getId, MockPaper::getDescription, MockPaper::getVariant)
                .eq(MockPaper::getRunId, runId)
                .in(MockPaper::getVariant, ANSWER, BLANK)
                .lt(MockPaper::getId, blank.id())
                .orderByAsc(MockPaper::getId));
        // 每次生成先写答案卷，后写留白卷。数量重新持平时，此前的卷已全部配对。
        List<MockPaper> openGroup = new ArrayList<>();
        int openPairs = 0;
        for (MockPaper earlier : earlierPapers) {
            if (!Objects.equals(earlier.getDescription(), blank.description())) {
                continue;
            }
            openPairs += ANSWER.equals(earlier.getVariant()) ? 1 : -1;
            if (openPairs <= 0) {
                openGroup.clear();
                openPairs = 0;
            } else {
                openGroup.add(earlier);
            }
        }

        // 同一批并发生成的旧卷中，每套公开题目独立配对。
        List<PaperView> matches = new ArrayList<>();
        int openMatches = 0;
        for (MockPaper earlier : openGroup) {
            PaperView paper = toView(earlier);
            if (!withoutAnswers(paper.questions()).equals(blankQuestions)) {
                continue;
            }
            if (ANSWER.equals(paper.variant())) {
                matches.add(paper);
                openMatches++;
            } else if (openMatches > 0 && --openMatches == 0) {
                matches.clear();
            }
        }
        if (matches.isEmpty()) {
            throw new IllegalStateException("未找到匹配的答案卷");
        }
        PaperView matched = matches.get(matches.size() - 1);
        if (matches.stream().anyMatch(answer -> !matched.questions().equals(answer.questions()))) {
            throw new IllegalStateException("无法确定对应的答案卷");
        }
        return matched;
    }

    private static List<QuestionView> withoutAnswers(List<QuestionView> questions) {
        return questions.stream()
                .map(question -> new QuestionView(question.questionNo(), question.questionType(),
                        question.stem(), question.options(), null, null, question.source()))
                .toList();
    }

    private MockPaper latestPaper(String runId, String variant) {
        return mockPaperMapper.selectOne(Wrappers.<MockPaper>lambdaQuery()
                .eq(MockPaper::getRunId, runId)
                .eq(MockPaper::getVariant, variant)
                .orderByDesc(MockPaper::getId)
                .last("LIMIT 1"));
    }

    private PaperView toView(MockPaper paper) {
        List<QuestionView> questions = mockQuestionMapper.selectList(Wrappers.<MockQuestion>lambdaQuery()
                        .eq(MockQuestion::getPaperId, paper.getId())
                        .orderByAsc(MockQuestion::getQuestionNo))
                .stream()
                .map(row -> new QuestionView(row.getQuestionNo(), row.getQuestionType(), row.getStem(),
                        readJson(row.getOptionsJson(), new TypeReference<List<String>>() {}),
                        row.getAnswer(), row.getSteps(),
                        readJson(row.getSourceJson(), new TypeReference<Map<String, String>>() {})))
                .toList();
        return new PaperView(paper.getId(), paper.getDescription(), paper.getVariant(), questions);
    }

    private String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private <T> T readJson(String json, TypeReference<T> type) {
        if (json == null) {
            return null;
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public enum Stage { PREPARING, SELECTING, GENERATING, SAVING, DONE }

    public static final class PaperScopeException extends RuntimeException {
        private PaperScopeException(String message) {
            super(message);
        }
    }

    @FunctionalInterface
    public interface ProgressSink {
        void update(Stage stage, int percent);
    }

    public record PaperPair(PaperView answer, PaperView blank) {}

    public record PaperView(Long id, String description, String variant, List<QuestionView> questions) {}

    public record QuestionView(Integer questionNo, String questionType, String stem, List<String> options,
                               String answer, String steps, Map<String, String> source) {}

    public record VariantQuestionView(Integer variantOfQuestionNo, String questionType, String stem,
                                      List<String> options, String answer, String steps,
                                      Map<String, String> source) {}
}
