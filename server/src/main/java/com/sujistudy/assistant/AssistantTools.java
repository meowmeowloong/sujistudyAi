package com.sujistudy.assistant;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sujistudy.assistant.AssistantView.ToolEvent;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.knowledge.KnowledgeStateService;
import com.sujistudy.knowledge.KnowledgeView;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.rag.Chunk;
import com.sujistudy.rag.ChunkRetriever;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.MockAttemptService;
import com.sujistudy.service.MockAttemptService.SubmittedAnswer;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.OperationGuardService.LimitExceededException;
import com.sujistudy.service.PaperService;
import com.sujistudy.service.PaperService.PaperScopeException;
import com.sujistudy.service.QuotaExhaustedException;
import com.sujistudy.service.QuotaService;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class AssistantTools {

    private static final Logger LOGGER = LoggerFactory.getLogger(AssistantTools.class);
    private static final int MAX_ARGUMENT_LENGTH = 64_000;
    private static final int MAX_DESCRIPTION_LENGTH = 1_000;
    private static final int MAX_ANSWERS = 50;
    private static final int MAX_ANSWER_LENGTH = 4_000;
    private static final int MAX_QUERY_LENGTH = 500;
    private static final int DEFAULT_SEARCH_LIMIT = 5;
    private static final int MAX_SEARCH_LIMIT = 8;
    private static final int DEFAULT_WEAK_LIMIT = 5;
    private static final int MAX_WEAK_LIMIT = 10;
    private static final int EVIDENCE_SNIPPET_LIMIT = 240;
    private static final int SUMMARY_LIMIT = 3_000;
    private static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final ObjectReader ARGUMENTS_READER = new ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final String RUN_ID_DESCRIPTION =
            "当前会话绑定复习笔记时可省略。通用会话须填写用户明确指定的本人复习笔记 runId。";

    private static final JsonObjectSchema ANSWER_SCHEMA = JsonObjectSchema.builder()
            .addIntegerProperty("questionNo", "留白卷中该题的题号。")
            .addStringProperty("answer", "原样保留用户给出的作答内容。")
            .required("questionNo", "answer")
            .additionalProperties(false)
            .build();
    private static final ToolSpecification GENERATE = ToolSpecification.builder()
            .name("generate_mock_paper")
            .description("用户明确请求出题时，基于指定复习笔记生成模拟卷。")
            .parameters(JsonObjectSchema.builder()
                    .addStringProperty("runId", RUN_ID_DESCRIPTION)
                    .addStringProperty("description", "用户指定的出题范围或考点，省略时按整份复习笔记取材。")
                    .addIntegerProperty("questionCount", "题数 1 至 " + PaperService.MAX_QUESTION_COUNT
                            + "，默认 " + PaperService.DEFAULT_QUESTION_COUNT + "。")
                    .additionalProperties(false)
                    .build())
            .build();
    private static final ToolSpecification GRADE = ToolSpecification.builder()
            .name("grade_mock_attempt")
            .description("用户要求提交或批改模拟卷时，只提交用户实际提供的作答，并返回得分与解析摘要。")
            .parameters(JsonObjectSchema.builder()
                    .addStringProperty("runId", RUN_ID_DESCRIPTION)
                    .addIntegerProperty("paperId", "用户指定的留白卷编号。")
                    .addProperty("answers", JsonArraySchema.builder()
                            .description("每题一条，省略未作答的题目。")
                            .items(ANSWER_SCHEMA)
                            .build())
                    .required("paperId", "answers")
                    .additionalProperties(false)
                    .build())
            .build();
    private static final ToolSpecification SEARCH_EVIDENCE = ToolSpecification.builder()
            .name("search_material_evidence")
            .description("按问题或关键词检索当前复习笔记关联材料中的原文证据与出处。仅读取，不产生任何修改。")
            .parameters(JsonObjectSchema.builder()
                    .addStringProperty("runId", RUN_ID_DESCRIPTION)
                    .addStringProperty("query", "要检索的问题或关键词，不能为空。")
                    .addIntegerProperty("limit", "返回片段数量 1 至 " + MAX_SEARCH_LIMIT
                            + "，默认 " + DEFAULT_SEARCH_LIMIT + "。")
                    .required("query")
                    .additionalProperties(false)
                    .build())
            .build();
    private static final ToolSpecification WEAK_POINTS = ToolSpecification.builder()
            .name("get_weak_points")
            .description("查询当前用户最近 30 天的薄弱考点画像，可按本人复习笔记 runId 过滤。仅读取，不产生任何修改。")
            .parameters(JsonObjectSchema.builder()
                    .addStringProperty("runId", RUN_ID_DESCRIPTION)
                    .addIntegerProperty("limit", "返回薄弱点数量 1 至 " + MAX_WEAK_LIMIT
                            + "，默认 " + DEFAULT_WEAK_LIMIT + "。")
                    .additionalProperties(false)
                    .build())
            .build();
    private static final List<RegisteredTool> REGISTERED = List.of(
            new RegisteredTool(GENERATE, ToolPermission.GUARDED_WRITE),
            new RegisteredTool(GRADE, ToolPermission.GUARDED_WRITE),
            new RegisteredTool(SEARCH_EVIDENCE, ToolPermission.READ_ONLY),
            new RegisteredTool(WEAK_POINTS, ToolPermission.READ_ONLY));
    private static final List<ToolSpecification> SPECIFICATIONS = REGISTERED.stream()
            .map(RegisteredTool::specification)
            .toList();

    private final HarnessOrchestrator orchestrator;
    private final PaperService papers;
    private final MockAttemptService attempts;
    private final OperationGuardService guard;
    private final QuotaService quota;
    private final ChatModelFactory models;
    private final RedisLock paperLock;
    private final ChunkRetriever chunkRetriever;
    private final KnowledgeStateService knowledge;

    public AssistantTools(HarnessOrchestrator orchestrator, PaperService papers, MockAttemptService attempts,
                          OperationGuardService guard, QuotaService quota, ChatModelFactory models, RedisLock paperLock) {
        this(orchestrator, papers, attempts, guard, quota, models, paperLock, null, null);
    }

    @Autowired
    public AssistantTools(HarnessOrchestrator orchestrator, PaperService papers, MockAttemptService attempts,
                          OperationGuardService guard, QuotaService quota, ChatModelFactory models, RedisLock paperLock,
                          ChunkRetriever chunkRetriever, KnowledgeStateService knowledge) {
        this.orchestrator = orchestrator;
        this.papers = papers;
        this.attempts = attempts;
        this.guard = guard;
        this.quota = quota;
        this.models = models;
        this.paperLock = paperLock;
        this.chunkRetriever = chunkRetriever;
        this.knowledge = knowledge;
    }

    public List<ToolSpecification> specifications() {
        return SPECIFICATIONS;
    }

    public List<RegisteredTool> registeredTools() {
        return REGISTERED;
    }

    public List<RegisteredTool> readOnlyTools() {
        return REGISTERED.stream().filter(tool -> tool.permission() == ToolPermission.READ_ONLY).toList();
    }

    public ToolPermission permission(String name) {
        return REGISTERED.stream()
                .filter(tool -> tool.specification().name().equals(name))
                .map(RegisteredTool::permission)
                .findFirst()
                .orElse(null);
    }

    public boolean isReadOnly(String name) {
        return permission(name) == ToolPermission.READ_ONLY;
    }

    public ToolEvent execute(String callId, String name, String encodedArguments, String boundRunId) {
        RegisteredTool tool = REGISTERED.stream()
                .filter(candidate -> candidate.specification().name().equals(name))
                .findFirst()
                .orElse(null);
        if (tool == null) {
            return failed(callId, name, "助手不支持此工具。");
        }

        try {
            Long userId = UserContext.require();
            JsonNode arguments = parseArguments(encodedArguments);
            requireKnownFields(arguments, tool.specification().parameters());
            return switch (tool.specification().name()) {
                case "generate_mock_paper" -> generate(callId, arguments, resolveRunId(arguments, boundRunId), userId);
                case "grade_mock_attempt" -> grade(callId, arguments, resolveRunId(arguments, boundRunId), userId);
                case "search_material_evidence" -> searchEvidence(callId, arguments, boundRunId, userId);
                case "get_weak_points" -> weakPoints(callId, arguments, boundRunId, userId);
                default -> failed(callId, name, "此工具不可用。");
            };
        } catch (RejectedToolCall | PaperScopeException exception) {
            return failed(callId, name, exception.getMessage());
        } catch (MaterialNotFoundException exception) {
            return failed(callId, name, "找不到对应的复习笔记或留白卷。");
        } catch (QuotaExhaustedException exception) {
            return failed(callId, name, "今日免费模型额度已用完，请配置个人聊天模型后重试。");
        } catch (LimitExceededException exception) {
            return failed(callId, name, "提交作答过于频繁，请稍后重试。");
        } catch (RuntimeException exception) {
            LOGGER.debug("助手工具执行失败，工具 {}，异常类型 {}", name, exception.getClass().getSimpleName());
            String summary = switch (tool.specification().name()) {
                case "generate_mock_paper" -> "模拟卷生成失败，请稍后重试。";
                case "grade_mock_attempt" -> "批改失败，请核对留白卷编号与题号后重试。";
                case "search_material_evidence" -> "材料证据检索失败，请稍后重试。";
                default -> "薄弱考点查询失败，请稍后重试。";
            };
            return failed(callId, name, summary);
        }
    }

    private ToolEvent searchEvidence(String callId, JsonNode arguments, String boundRunId, Long userId) {
        String query = requiredText(arguments.get("query"), MAX_QUERY_LENGTH,
                "请提供要检索的材料问题或关键词。").strip();
        int limit = boundedLimit(arguments.get("limit"), DEFAULT_SEARCH_LIMIT, MAX_SEARCH_LIMIT,
                "请提供有效的检索条数。");
        HarnessRun run = orchestrator.requireOwnedRun(resolveRunId(arguments, boundRunId), userId);
        String storedRunId = run.getRunId();
        List<Long> materialIds = materialIds(run.getMaterialIds());
        if (materialIds.isEmpty()) {
            return new ToolEvent(callId, SEARCH_EVIDENCE.name(), "completed",
                    "该复习笔记没有关联材料，无法检索证据。", storedRunId, null, null, null);
        }
        if (chunkRetriever == null) {
            throw new IllegalStateException("材料证据检索不可用");
        }
        Set<Long> allowed = Set.copyOf(materialIds);
        List<Chunk> chunks = chunkRetriever.retrieve(query, materialIds);
        List<Chunk> results = chunks == null ? List.of() : chunks.stream()
                .filter(chunk -> chunk != null && allowed.contains(chunk.materialId()))
                .limit(limit)
                .toList();
        String summary = results.isEmpty() ? "未在关联材料中检索到相关证据。" : formatEvidence(results);
        return new ToolEvent(callId, SEARCH_EVIDENCE.name(), "completed",
                truncate(summary, SUMMARY_LIMIT), storedRunId, null, null, null);
    }

    private ToolEvent weakPoints(String callId, JsonNode arguments, String boundRunId, Long userId) {
        int limit = boundedLimit(arguments.get("limit"), DEFAULT_WEAK_LIMIT, MAX_WEAK_LIMIT,
                "请提供有效的薄弱点数量。");
        String explicitRunId = optionalRunId(arguments.get("runId"));
        if (explicitRunId != null && boundRunId != null && !boundRunId.equalsIgnoreCase(explicitRunId)) {
            throw new RejectedToolCall("请对当前会话绑定的复习笔记执行工具。");
        }
        String filterRunId = explicitRunId != null ? explicitRunId : boundRunId;
        String storedRunId = null;
        if (filterRunId != null) {
            storedRunId = orchestrator.requireOwnedRun(filterRunId, userId).getRunId();
        }
        if (knowledge == null) {
            throw new IllegalStateException("学习画像不可用");
        }
        KnowledgeView profile = knowledge.getKnowledge(userId, storedRunId);
        if (profile == null) {
            profile = KnowledgeView.empty();
        }
        List<KnowledgeView.WeakPoint> weakPoints = profile.weakPoints().stream().limit(limit).toList();
        String summary = weakPoints.isEmpty()
                ? "最近 30 天暂无薄弱考点记录。"
                : "最近 30 天共作答 %d 题，整体正确率 %.0f%%，薄弱考点：%s。".formatted(
                profile.totalAnswers(), profile.accuracy() * 100,
                weakPoints.stream()
                        .map(point -> "%s（错 %d/%d）".formatted(point.pointName(), point.wrong(), point.total()))
                        .collect(Collectors.joining("、")));
        return new ToolEvent(callId, WEAK_POINTS.name(), "completed",
                truncate(summary, SUMMARY_LIMIT), storedRunId, null, null, null);
    }

    private static String formatEvidence(List<Chunk> results) {
        StringBuilder summary = new StringBuilder("检索到 ").append(results.size()).append(" 条材料证据：");
        for (int i = 0; i < results.size(); i++) {
            Chunk chunk = results.get(i);
            summary.append('\n').append(i + 1).append(". [材料 ").append(chunk.materialId())
                    .append(locator(chunk.locator())).append("] ")
                    .append(truncate(chunk.text() == null ? "" : chunk.text().strip(), EVIDENCE_SNIPPET_LIMIT));
        }
        return summary.toString();
    }

    private static String locator(Chunk.Locator locator) {
        if (locator == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        if (locator.pageNo() != null) {
            parts.add("page=" + locator.pageNo());
        }
        if (locator.slideNo() != null) {
            parts.add("slide=" + locator.slideNo());
        }
        if (locator.blockIndex() != null) {
            parts.add("block=" + locator.blockIndex());
        }
        if (locator.startMs() != null) {
            parts.add("startMs=" + locator.startMs());
        }
        if (locator.endMs() != null) {
            parts.add("endMs=" + locator.endMs());
        }
        return parts.isEmpty() ? "" : " " + String.join(", ", parts);
    }

    private static List<Long> materialIds(String storedIds) {
        if (storedIds == null || storedIds.isBlank()) {
            return List.of();
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (String part : storedIds.split(",")) {
            String value = part.strip();
            if (value.isEmpty()) {
                continue;
            }
            try {
                long id = Long.parseLong(value);
                if (id <= 0) {
                    return List.of();
                }
                ids.add(id);
            } catch (NumberFormatException exception) {
                return List.of();
            }
        }
        return List.copyOf(ids);
    }

    private static int boundedLimit(JsonNode value, int defaultValue, int max, String rejection) {
        if (value == null) {
            return defaultValue;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < 1 || value.intValue() > max) {
            throw new RejectedToolCall(rejection);
        }
        return value.intValue();
    }

    private static String optionalRunId(JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new RejectedToolCall("请提供有效的复习笔记 runId。");
        }
        String value = node.textValue();
        if (!RUN_ID.matcher(value).matches()) {
            throw new RejectedToolCall("请提供有效的复习笔记 runId。");
        }
        return value;
    }

    private static String truncate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        if (text.codePointCount(0, text.length()) <= maxLength) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, maxLength));
    }

    private ToolEvent generate(String callId, JsonNode arguments, String runId, Long userId) {
        String description = arguments.has("description")
                ? requiredText(arguments.get("description"), MAX_DESCRIPTION_LENGTH, "请提供有效的出题范围或考点。").strip()
                : null;
        int questionCount = questionCount(arguments.get("questionCount"));
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (!"DONE".equals(run.getStatus())) {
            throw new RejectedToolCall("复习笔记尚未生成，请完成后再出题。");
        }
        String storedRunId = run.getRunId();
        var lease = paperLock.tryAcquire(storedRunId)
                .orElseThrow(() -> new RejectedToolCall("正在生成模拟卷，请稍候。"));

        PaperService.PaperPair pair;
        try (lease) {
            boolean ownKeyRequired = quota.admit(userId).ownKeyRequired();
            pair = models.withCurrent(ownKeyRequired, () -> papers.generate(storedRunId, description, questionCount));
        }
        return new ToolEvent(callId, GENERATE.name(), "completed", "已生成 %d 道模拟题。".formatted(questionCount),
                storedRunId, pair.blank().id(), null, null);
    }

    private ToolEvent grade(String callId, JsonNode arguments, String runId, Long userId) {
        JsonNode paperId = arguments.path("paperId");
        if (!paperId.isIntegralNumber() || !paperId.canConvertToLong() || paperId.longValue() <= 0) {
            throw new RejectedToolCall("请提供有效的留白卷编号。");
        }
        List<SubmittedAnswer> submissions = submittedAnswers(arguments.path("answers"));
        String storedRunId = orchestrator.requireOwnedRun(runId, userId).getRunId();
        guard.requireMockAttempt(userId);
        var diagnosis = attempts.submit(storedRunId, userId, paperId.longValue(), submissions);

        int incorrect = submissions.size() - diagnosis.correct();
        int unanswered = diagnosis.total() - submissions.size();
        String summary = "已批改，得分 %d/%d，答错 %d 题，未作答 %d 题。"
                .formatted(diagnosis.correct(), diagnosis.total(), incorrect, unanswered);
        String questionsToReview = diagnosis.questions().stream()
                .filter(question -> !question.correct())
                .limit(3)
                .map(question -> Integer.toString(question.questionNo()))
                .collect(Collectors.joining("、"));
        if (!questionsToReview.isEmpty()) {
            summary += "可查看第 %s 题的解析。".formatted(questionsToReview);
        }
        return new ToolEvent(callId, GRADE.name(), "completed", summary, storedRunId,
                paperId.longValue(), null, diagnosis.attemptId());
    }

    private static JsonNode parseArguments(String encodedArguments) {
        if (encodedArguments == null || encodedArguments.length() > MAX_ARGUMENT_LENGTH) {
            throw new RejectedToolCall("工具参数缺失或过长。");
        }
        try {
            JsonNode arguments = ARGUMENTS_READER.readTree(encodedArguments);
            if (arguments != null && arguments.isObject()) {
                return arguments;
            }
        } catch (JsonProcessingException ignored) {
            // 统一提示，由模型根据工具定义重新组织参数。
        }
        throw new RejectedToolCall("工具参数须为有效的 JSON 对象。");
    }

    private static void requireKnownFields(JsonNode arguments, JsonObjectSchema schema) {
        arguments.fieldNames().forEachRemaining(name -> {
            if (!schema.properties().containsKey(name)) {
                throw new RejectedToolCall("工具参数含有不支持的字段。");
            }
        });
    }

    private static String resolveRunId(JsonNode arguments, String boundRunId) {
        JsonNode runIdNode = arguments.get("runId");
        String runId = runIdNode == null ? null : runIdNode.textValue();
        if (runIdNode != null && (runId == null || !RUN_ID.matcher(runId).matches())) {
            throw new RejectedToolCall("请提供有效的复习笔记 runId。");
        }
        if (boundRunId != null) {
            if (runId != null && !boundRunId.equalsIgnoreCase(runId)) {
                throw new RejectedToolCall("请对当前会话绑定的复习笔记执行工具。");
            }
            return boundRunId;
        }
        if (runId == null) {
            throw new RejectedToolCall("请指定要使用的复习笔记 runId。");
        }
        return runId;
    }

    private static int questionCount(JsonNode count) {
        if (count == null) {
            return PaperService.DEFAULT_QUESTION_COUNT;
        }
        if (!count.isIntegralNumber() || !count.canConvertToInt()
                || count.intValue() < 1 || count.intValue() > PaperService.MAX_QUESTION_COUNT) {
            throw new RejectedToolCall("请提供 1 至 " + PaperService.MAX_QUESTION_COUNT + " 之间的整数题数。");
        }
        return count.intValue();
    }

    private static List<SubmittedAnswer> submittedAnswers(JsonNode answers) {
        if (!answers.isArray() || answers.isEmpty() || answers.size() > MAX_ANSWERS) {
            throw new RejectedToolCall("请提供 1 至 " + MAX_ANSWERS + " 道题的实际作答。");
        }
        List<SubmittedAnswer> submissions = new ArrayList<>(answers.size());
        Set<Integer> questionNumbers = new HashSet<>();
        for (JsonNode entry : answers) {
            requireKnownFields(entry, ANSWER_SCHEMA);
            JsonNode questionNo = entry.path("questionNo");
            if (!questionNo.isIntegralNumber() || !questionNo.canConvertToInt() || questionNo.intValue() <= 0) {
                throw new RejectedToolCall("请提供有效的作答题号。");
            }
            if (!questionNumbers.add(questionNo.intValue())) {
                throw new RejectedToolCall("作答题号重复。");
            }
            String answer = requiredText(entry.path("answer"), MAX_ANSWER_LENGTH,
                    "请提供对应题目的实际作答内容。");
            submissions.add(new SubmittedAnswer(questionNo.intValue(), answer));
        }
        return submissions;
    }

    private static String requiredText(JsonNode node, int maxLength, String rejection) {
        if (node == null || !node.isTextual() || node.textValue().isBlank()
                || node.textValue().length() > maxLength) {
            throw new RejectedToolCall(rejection);
        }
        return node.textValue();
    }

    private static ToolEvent failed(String callId, String name, String summary) {
        return new ToolEvent(callId, name, "failed", summary, null, null, null, null);
    }

    private static final class RejectedToolCall extends RuntimeException {
        private RejectedToolCall(String message) {
            super(message);
        }
    }

    public enum ToolPermission {
        READ_ONLY,
        GUARDED_WRITE
    }

    public record RegisteredTool(ToolSpecification specification, ToolPermission permission) {
    }
}
