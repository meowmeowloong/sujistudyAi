package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.AgentRun;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Material;
import com.sujistudy.harness.AgentRole;
import com.sujistudy.harness.ClaimBatch;
import com.sujistudy.harness.ExaminerAgent;
import com.sujistudy.harness.HarnessAgent;
import com.sujistudy.harness.HarnessContext;
import com.sujistudy.harness.QuickRefBuilder;
import com.sujistudy.harness.RunMessage;
import com.sujistudy.harness.RunView;
import com.sujistudy.harness.StartResult;
import com.sujistudy.harness.StepExecutionException;
import com.sujistudy.harness.StepExecutionException.ErrorType;
import com.sujistudy.llm.LlmTraceCollector;
import com.sujistudy.mapper.AgentRunMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class HarnessOrchestrator {

    private static final Logger LOGGER = LoggerFactory.getLogger(HarnessOrchestrator.class);
    public static final int DEFAULT_TOKEN_SOFT_BUDGET = 200_000;

    private final HarnessRunMapper harnessRunMapper;
    private final AgentRunMapper agentRunMapper;
    private TaskQueueGateway taskQueueGateway;
    private final PackService packService;
    private final MaterialService materialService;
    private final QuotaService quota;
    private final TransactionOperations transactions;
    private final int tokenSoftBudget;
    private final Map<AgentRole, HarnessAgent> agents = new EnumMap<>(AgentRole.class);
    private final ObjectMapper objectMapper = new ObjectMapper();

    public HarnessOrchestrator(HarnessRunMapper harnessRunMapper, AgentRunMapper agentRunMapper,
                               List<HarnessAgent> agentList, HarnessProducer producer, PackService packService,
                               MaterialService materialService, QuotaService quota, TransactionOperations transactions) {
        this(harnessRunMapper, agentRunMapper, agentList, producer, packService, materialService, quota,
                transactions, DEFAULT_TOKEN_SOFT_BUDGET);
    }

    @Autowired
    public HarnessOrchestrator(HarnessRunMapper harnessRunMapper, AgentRunMapper agentRunMapper,
                               List<HarnessAgent> agentList, @Nullable HarnessProducer producer, PackService packService,
                               MaterialService materialService, QuotaService quota, TransactionOperations transactions,
                               @Value("${sujistudy.harness.token-soft-budget:200000}") int tokenSoftBudget) {
        this.harnessRunMapper = harnessRunMapper;
        this.agentRunMapper = agentRunMapper;
        this.taskQueueGateway = producer == null ? null : TaskQueueGateway.harnessOnly(producer);
        this.packService = packService;
        this.materialService = materialService;
        this.quota = quota;
        this.transactions = transactions;
        this.tokenSoftBudget = tokenSoftBudget > 0 ? tokenSoftBudget : DEFAULT_TOKEN_SOFT_BUDGET;
        for (HarnessAgent agent : agentList) {
            agents.put(agent.role(), agent);
        }
    }

    @Autowired(required = false)
    public void setTaskQueueGateway(TaskQueueGateway taskQueueGateway) {
        if (taskQueueGateway != null) {
            this.taskQueueGateway = taskQueueGateway;
        }
    }

    public StartResult enqueue(List<Long> materialIds, boolean forceFailBatch, String forceFailRole, Long userId) {
        List<Long> ids = materialIds == null ? List.of() : materialIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        for (Long id : ids) {
            Material material = userId == null
                    ? materialService.findById(id).orElseThrow(() -> new MaterialNotFoundException("材料不存在"))
                    : materialService.requireOwned(id, userId);
            if (!MaterialPreprocessService.STATUS_READY.equals(material.getStatus())) {
                throw new IllegalArgumentException("材料未完成预处理，请等待或重试");
            }
        }
        String runId = UUID.randomUUID().toString();
        HarnessRun run = new HarnessRun();
        run.setRunId(runId);
        run.setUserId(userId);
        run.setStatus("PENDING");
        run.setMaterialIds(ids.stream().map(String::valueOf).collect(Collectors.joining(",")));
        run.setForceFailBatch(forceFailBatch);
        run.setForceFailRole(forceFailRole);
        run.setAttempts(0);
        RunMessage message = transactions.execute(transaction -> {
            boolean ownKeyRequired = userId != null && quota.admit(userId).ownKeyRequired();
            harnessRunMapper.insert(run);
            return new RunMessage(runId, ownKeyRequired);
        });
        if (taskQueueGateway == null) {
            throw new IllegalStateException("编排任务队列未初始化");
        }
        taskQueueGateway.enqueueHarness(message);
        return new StartResult(runId, "PENDING");
    }

    public StartResult processRun(RunMessage message) {
        try {
            HarnessRun run = requireRun(message.runId());
            UserContext.set(run.getUserId(), message.ownKeyRequired());
            return processRun(run);
        } finally {
            UserContext.clear();
        }
    }

    private StartResult processRun(HarnessRun run) {
        String runId = run.getRunId();
        if ("DONE".equals(run.getStatus())) {
            return new StartResult(runId, "DONE");
        }

        run.setAttempts((run.getAttempts() == null ? 0 : run.getAttempts()) + 1);
        run.setStatus("RUNNING");
        run.setFailedRole(null);
        run.setFinishedAt(null);
        harnessRunMapper.updateById(run);

        List<Long> ids = run.getMaterialIds() == null ? List.of() : Arrays.stream(run.getMaterialIds().split(","))
                .map(String::strip)
                .filter(id -> !id.isEmpty())
                .map(Long::valueOf)
                .distinct()
                .toList();
        HarnessContext ctx = new HarnessContext(runId, ids, Boolean.TRUE.equals(run.getForceFailBatch()));
        Map<String, AgentRun> completed = loadCompletedSteps(runId);
        ForceFailRule failRule = ForceFailRule.parse(run.getForceFailRole());
        int attempt = run.getAttempts();
        String errorType = null;
        try {
            runPipeline(ctx, failRule, completed, attempt);
            packService.persist(runId, ctx);
            run.setStatus("DONE");
        } catch (StepExecutionException exception) {
            run.setStatus("FAILED");
            run.setFailedRole(exception.role().name());
            errorType = exception.errorType();
        }
        run.setFinishedAt(LocalDateTime.now());
        harnessRunMapper.updateById(run);
        return new StartResult(runId, run.getStatus(), errorType);
    }

    private void runPipeline(HarnessContext ctx, ForceFailRule failRule, Map<String, AgentRun> completed, int attempt) {
        int step = runStep(ctx, AgentRole.PLANNER, 0, failRule, completed, attempt);
        step = runStep(ctx, AgentRole.HARVESTER, step, failRule, completed, attempt);
        step = runStep(ctx, AgentRole.ALIGNER, step, failRule, completed, attempt);
        step = runStep(ctx, AgentRole.WRITER, step, failRule, completed, attempt);
        step = runStep(ctx, AgentRole.CRITIC, step, failRule, completed, attempt);

        int rounds = 0;
        while (hasInvalid(ctx) && rounds < 2) {
            ctx.putState("pendingRewrite", invalidBatchIds(ctx));
            step = runStep(ctx, AgentRole.WRITER, step, failRule, completed, attempt);
            ctx.putState("pendingRewrite", null);
            step = runStep(ctx, AgentRole.CRITIC, step, failRule, completed, attempt);
            rounds++;
        }
        if (hasInvalid(ctx)) {
            markPendingConfirm(ctx);
        }
        runStep(ctx, AgentRole.EXAMINER, step, failRule, completed, attempt);
    }

    private int runStep(HarnessContext ctx, AgentRole role, int step, ForceFailRule failRule,
                        Map<String, AgentRun> completed, int attempt) {
        AgentRun completedStep = completed.get(stepKey(step, role.name()));
        if (completedStep != null && restoreSnapshot(ctx, completedStep.getStateSnapshotJson())) {
            LOGGER.info("断点续跑跳过已完成步骤 {} step={}", role, step);
            return step + 1;
        }
        if (failRule != null && failRule.matches(role)) {
            String error = "强制失败：" + role;
            ErrorType errorType = failRule.transientFailure() ? ErrorType.TRANSIENT : ErrorType.DETERMINISTIC;
            LocalDateTime now = LocalDateTime.now();
            AgentRun row = new AgentRun();
            row.setRunId(ctx.runId());
            row.setRole(role.name());
            row.setStepIndex(step);
            row.setAttempt(attempt);
            row.setInputJson(buildInput(ctx, role));
            row.setStartedAt(now);
            row.setFinishedAt(now);
            row.setDurationMs(0L);
            row.setStatus("FAILED");
            row.setErrorMessage(error);
            row.setErrorType(errorType.name());
            row.setFallbackUsed(false);
            agentRunMapper.insert(row);
            throw new StepExecutionException(role, new IllegalStateException(error), errorType);
        }

        HarnessAgent agent = agents.get(role);
        if (agent == null) {
            throw new StepExecutionException(role, new IllegalStateException("缺少角色实现：" + role),
                    ErrorType.DETERMINISTIC);
        }

        AgentRun row = new AgentRun();
        row.setRunId(ctx.runId());
        row.setRole(role.name());
        row.setStepIndex(step);
        row.setAttempt(attempt);
        row.setInputJson(buildInput(ctx, role));
        row.setStartedAt(LocalDateTime.now());
        long t0 = System.currentTimeMillis();
        LlmTraceCollector trace = LlmTraceCollector.start(role.name());
        try {
            String output = agent.execute(ctx);
            row.setDurationMs(System.currentTimeMillis() - t0);
            row.setFinishedAt(LocalDateTime.now());
            row.setStatus("SUCCESS");
            row.setOutputJson(output);
            applyTrace(row, trace);
            updateTokenBudget(ctx, trace.totalTokens());
            row.setStateSnapshotJson(snapshotState(ctx));
            agentRunMapper.insert(row);
            return step + 1;
        } catch (RuntimeException exception) {
            StepExecutionException failure = exception instanceof StepExecutionException stepFailure
                    ? stepFailure : new StepExecutionException(role, exception);
            row.setDurationMs(System.currentTimeMillis() - t0);
            row.setFinishedAt(LocalDateTime.now());
            row.setStatus("FAILED");
            row.setOutputJson(null);
            row.setErrorMessage(exception.getMessage());
            row.setErrorType(failure.errorType());
            applyTrace(row, trace);
            updateTokenBudget(ctx, trace.totalTokens());
            agentRunMapper.insert(row);
            throw failure;
        } finally {
            LlmTraceCollector.clear();
        }
    }

    private static void applyTrace(AgentRun row, LlmTraceCollector trace) {
        row.setTokenUsage(trace.totalTokens());
        row.setModelName(trace.modelName());
        row.setFallbackUsed(trace.fallbackUsed());
        row.setPromptSnippet(trace.promptSnippet());
    }

    private void updateTokenBudget(HarnessContext ctx, int spent) {
        if (spent <= 0) {
            return;
        }
        int prior = ctx.getState("tokenUsageTotal") instanceof Number number ? number.intValue() : 0;
        int total = prior + spent;
        ctx.putState("tokenUsageTotal", total);
        if (total > tokenSoftBudget && !Boolean.TRUE.equals(ctx.getState("tokenSoftBudgetExceeded"))) {
            ctx.putState("tokenSoftBudgetExceeded", true);
            LOGGER.warn("编排 {} 累计 Token {} 超出软预算 {}", ctx.runId(), total, tokenSoftBudget);
        }
    }

    private Map<String, AgentRun> loadCompletedSteps(String runId) {
        List<AgentRun> rows;
        try {
            rows = agentRunMapper.selectList(Wrappers.<AgentRun>lambdaQuery()
                    .eq(AgentRun::getRunId, runId)
                    .orderByAsc(AgentRun::getStepIndex)
                    .orderByAsc(AgentRun::getId));
        } catch (RuntimeException exception) {
            LOGGER.warn("读取编排历史步骤失败，将重新执行", exception);
            return Map.of();
        }
        Map<String, AgentRun> completed = new LinkedHashMap<>();
        if (rows == null) {
            return completed;
        }
        for (AgentRun row : rows) {
            if (row != null && "SUCCESS".equals(row.getStatus()) && row.getStepIndex() != null
                    && row.getRole() != null && row.getStateSnapshotJson() != null
                    && !row.getStateSnapshotJson().isBlank()) {
                completed.put(stepKey(row.getStepIndex(), row.getRole()), row);
            }
        }
        return completed;
    }

    private String snapshotState(HarnessContext ctx) {
        try {
            return objectMapper.writeValueAsString(ctx.state());
        } catch (JsonProcessingException exception) {
            LOGGER.warn("序列化编排状态快照失败", exception);
            return null;
        }
    }

    private boolean restoreSnapshot(HarnessContext ctx, String snapshot) {
        if (snapshot == null || snapshot.isBlank()) {
            return false;
        }
        try {
            Map<String, Object> raw = objectMapper.readValue(snapshot,
                    new TypeReference<Map<String, Object>>() {});
            if (raw == null) {
                LOGGER.warn("恢复编排状态快照失败，快照不是对象");
                return false;
            }
            Map<String, Object> restored = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : raw.entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (value == null) {
                    restored.put(key, null);
                    continue;
                }
                switch (key) {
                    case "outline", "evidence" -> restored.put(key, objectMapper.convertValue(value,
                            new TypeReference<List<Map<String, String>>>() {}));
                    case "aligned" -> restored.put(key, objectMapper.convertValue(value,
                            new TypeReference<List<Map<String, Object>>>() {}));
                    case "batches" -> restored.put(key, objectMapper.convertValue(value,
                            new TypeReference<List<ClaimBatch>>() {}));
                    case "pendingRewrite" -> restored.put(key, objectMapper.convertValue(value,
                            new TypeReference<List<String>>() {}));
                    case "criticPass" -> restored.put(key, objectMapper.convertValue(value, Integer.class));
                    case "criticResult" -> restored.put(key, objectMapper.convertValue(value,
                            new TypeReference<Map<String, String>>() {}));
                    case "contrasts" -> restored.put(key, objectMapper.convertValue(value,
                            new TypeReference<List<ExaminerAgent.Contrast>>() {}));
                    case "quickRefs" -> restored.put(key, objectMapper.convertValue(value,
                            new TypeReference<List<QuickRefBuilder.Candidate>>() {}));
                    default -> restored.put(key, value);
                }
            }
            ctx.state().clear();
            ctx.state().putAll(restored);
            return true;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            LOGGER.warn("恢复编排状态快照失败，将重新执行该步骤", exception);
            return false;
        }
    }

    private static String stepKey(int step, String role) {
        return step + ":" + role;
    }

    private String buildInput(HarnessContext ctx, AgentRole role) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("role", role.name());
        input.put("materialIds", ctx.materialIds());
        input.put("forceFailBatch", ctx.forceFailBatch());
        input.put("pendingRewrite", ctx.getState("pendingRewrite"));
        try {
            return objectMapper.writeValueAsString(input);
        } catch (Exception exception) {
            return "{}";
        }
    }

    @SuppressWarnings("unchecked")
    private List<ClaimBatch> batches(HarnessContext ctx) {
        Object value = ctx.getState("batches");
        return value instanceof List<?> list ? (List<ClaimBatch>) list : List.of();
    }

    private boolean hasInvalid(HarnessContext ctx) {
        return batches(ctx).stream().anyMatch(batch -> "INVALID".equals(batch.status()));
    }

    private List<String> invalidBatchIds(HarnessContext ctx) {
        return batches(ctx).stream()
                .filter(batch -> "INVALID".equals(batch.status()))
                .map(ClaimBatch::id)
                .toList();
    }

    private void markPendingConfirm(HarnessContext ctx) {
        List<ClaimBatch> updated = batches(ctx).stream()
                .map(batch -> "INVALID".equals(batch.status())
                        ? new ClaimBatch(batch.id(), batch.claims(), "PENDING_CONFIRM") : batch)
                .toList();
        ctx.putState("batches", updated);
    }

    private HarnessRun requireRun(String runId) {
        HarnessRun run = harnessRunMapper.selectOne(Wrappers.<HarnessRun>lambdaQuery()
                .eq(HarnessRun::getRunId, runId));
        if (run == null) {
            throw new MaterialNotFoundException("运行不存在");
        }
        return run;
    }

    public HarnessRun requireOwnedRun(String runId, Long userId) {
        HarnessRun run = requireRun(runId);
        if (userId == null || !userId.equals(run.getUserId())) {
            throw new MaterialNotFoundException("运行不存在");
        }
        return run;
    }

    public Material requireOwnedReadyMaterial(Long materialId, Long userId) {
        if (materialId == null) {
            throw new IllegalArgumentException("材料编号无效");
        }
        Material material = userId == null
                ? materialService.findById(materialId)
                        .orElseThrow(() -> new MaterialNotFoundException("材料不存在"))
                : materialService.requireOwned(materialId, userId);
        if (material == null) {
            throw new MaterialNotFoundException("材料不存在");
        }
        if (!MaterialPreprocessService.STATUS_READY.equals(material.getStatus())) {
            throw new IllegalArgumentException("材料未完成预处理，请等待或重试");
        }
        return material;
    }

    public void updateMaterialIds(HarnessRun run, List<Long> materialIds) {
        String csv = materialIds == null ? "" : materialIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .map(String::valueOf)
                .collect(Collectors.joining(","));
        run.setMaterialIds(csv);
        harnessRunMapper.updateById(run);
    }

    public RunView getRun(String runId, Long userId) {
        HarnessRun run = requireOwnedRun(runId, userId);
        List<AgentRun> steps = agentRunMapper.selectList(Wrappers.<AgentRun>lambdaQuery()
                .eq(AgentRun::getRunId, runId)
                .orderByAsc(AgentRun::getStepIndex)
                .orderByAsc(AgentRun::getId));
        if (steps == null) {
            steps = List.of();
        }
        int totalTokenUsage = RunView.sumTokens(steps);
        return new RunView(run, steps, totalTokenUsage, tokenSoftBudget,
                totalTokenUsage > tokenSoftBudget);
    }

    private record ForceFailRule(String roleName, boolean transientFailure) {
        static ForceFailRule parse(String raw) {
            if (raw == null) {
                return null;
            }
            String value = raw.strip();
            if (value.isEmpty()) {
                return null;
            }
            boolean transientFailure = false;
            int separator = value.indexOf(':');
            if (separator < 0) {
                separator = value.indexOf('|');
            }
            if (separator > 0) {
                String suffix = value.substring(separator + 1).strip();
                if ("TRANSIENT".equalsIgnoreCase(suffix) || "RETRYABLE".equalsIgnoreCase(suffix)) {
                    transientFailure = true;
                }
                value = value.substring(0, separator).strip();
            }
            return value.isEmpty() ? null : new ForceFailRule(value, transientFailure);
        }

        boolean matches(AgentRole role) {
            return role.name().equalsIgnoreCase(roleName);
        }
    }
}
