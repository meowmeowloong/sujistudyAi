package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.AgentRun;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Material;
import com.sujistudy.harness.AgentRole;
import com.sujistudy.harness.ClaimBatch;
import com.sujistudy.harness.HarnessAgent;
import com.sujistudy.harness.HarnessContext;
import com.sujistudy.harness.RunMessage;
import com.sujistudy.harness.RunView;
import com.sujistudy.harness.StartResult;
import com.sujistudy.harness.StepExecutionException;
import com.sujistudy.mapper.AgentRunMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class HarnessOrchestrator {

    private final HarnessRunMapper harnessRunMapper;
    private final AgentRunMapper agentRunMapper;
    private final HarnessProducer producer;
    private final PackService packService;
    private final MaterialService materialService;
    private final QuotaService quota;
    private final TransactionOperations transactions;
    private final Map<AgentRole, HarnessAgent> agents = new EnumMap<>(AgentRole.class);
    private final ObjectMapper objectMapper = new ObjectMapper();

    public HarnessOrchestrator(HarnessRunMapper harnessRunMapper, AgentRunMapper agentRunMapper,
                               List<HarnessAgent> agentList, HarnessProducer producer, PackService packService,
                               MaterialService materialService, QuotaService quota, TransactionOperations transactions) {
        this.harnessRunMapper = harnessRunMapper;
        this.agentRunMapper = agentRunMapper;
        this.producer = producer;
        this.packService = packService;
        this.materialService = materialService;
        this.quota = quota;
        this.transactions = transactions;
        for (HarnessAgent agent : agentList) {
            agents.put(agent.role(), agent);
        }
    }

    public StartResult enqueue(List<Long> materialIds, boolean forceFailBatch, String forceFailRole, Long userId) {
        List<Long> ids = materialIds == null ? List.of() : materialIds;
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
        producer.publish(message);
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
        agentRunMapper.delete(Wrappers.<AgentRun>lambdaQuery().eq(AgentRun::getRunId, runId));

        List<Long> ids = run.getMaterialIds() == null ? List.of() : Arrays.stream(run.getMaterialIds().split(","))
                .map(String::strip)
                .filter(id -> !id.isEmpty())
                .map(Long::valueOf)
                .toList();
        HarnessContext ctx = new HarnessContext(runId, ids, Boolean.TRUE.equals(run.getForceFailBatch()));
        try {
            runPipeline(ctx, run.getForceFailRole());
            packService.persist(runId, ctx);
            run.setStatus("DONE");
        } catch (StepExecutionException exception) {
            run.setStatus("FAILED");
            run.setFailedRole(exception.role().name());
        }
        run.setFinishedAt(LocalDateTime.now());
        harnessRunMapper.updateById(run);
        return new StartResult(runId, run.getStatus());
    }

    private void runPipeline(HarnessContext ctx, String failRole) {
        int step = runStep(ctx, AgentRole.PLANNER, 0, failRole);
        step = runStep(ctx, AgentRole.HARVESTER, step, failRole);
        step = runStep(ctx, AgentRole.ALIGNER, step, failRole);
        step = runStep(ctx, AgentRole.WRITER, step, failRole);
        step = runStep(ctx, AgentRole.CRITIC, step, failRole);

        int rounds = 0;
        while (hasInvalid(ctx) && rounds < 2) {
            ctx.putState("pendingRewrite", invalidBatchIds(ctx));
            step = runStep(ctx, AgentRole.WRITER, step, failRole);
            ctx.putState("pendingRewrite", null);
            step = runStep(ctx, AgentRole.CRITIC, step, failRole);
            rounds++;
        }
        if (hasInvalid(ctx)) {
            markPendingConfirm(ctx);
        }
        runStep(ctx, AgentRole.EXAMINER, step, failRole);
    }

    private int runStep(HarnessContext ctx, AgentRole role, int step, String failRole) {
        if (failRole != null && role.name().equals(failRole)) {
            String error = "强制失败：" + role;
            LocalDateTime now = LocalDateTime.now();
            AgentRun row = new AgentRun();
            row.setRunId(ctx.runId());
            row.setRole(role.name());
            row.setStepIndex(step);
            row.setAttempt(1);
            row.setInputJson(buildInput(ctx, role));
            row.setStartedAt(now);
            row.setFinishedAt(now);
            row.setDurationMs(0L);
            row.setStatus("FAILED");
            row.setErrorMessage(error);
            agentRunMapper.insert(row);
            throw new StepExecutionException(role, new IllegalStateException(error));
        }

        HarnessAgent agent = agents.get(role);
        if (agent == null) {
            throw new StepExecutionException(role, new IllegalStateException("缺少角色实现：" + role));
        }

        AgentRun row = new AgentRun();
        row.setRunId(ctx.runId());
        row.setRole(role.name());
        row.setStepIndex(step);
        row.setAttempt(1);
        row.setInputJson(buildInput(ctx, role));
        row.setStartedAt(LocalDateTime.now());
        long t0 = System.currentTimeMillis();
        try {
            String output = agent.execute(ctx);
            row.setDurationMs(System.currentTimeMillis() - t0);
            row.setFinishedAt(LocalDateTime.now());
            row.setStatus("SUCCESS");
            row.setOutputJson(output);
            agentRunMapper.insert(row);
            return step + 1;
        } catch (RuntimeException exception) {
            row.setDurationMs(System.currentTimeMillis() - t0);
            row.setFinishedAt(LocalDateTime.now());
            row.setStatus("FAILED");
            row.setOutputJson(null);
            row.setErrorMessage(exception.getMessage());
            agentRunMapper.insert(row);
            throw new StepExecutionException(role, exception);
        }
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

    public RunView getRun(String runId, Long userId) {
        HarnessRun run = requireOwnedRun(runId, userId);
        List<AgentRun> steps = agentRunMapper.selectList(Wrappers.<AgentRun>lambdaQuery()
                .eq(AgentRun::getRunId, runId)
                .orderByAsc(AgentRun::getStepIndex)
                .orderByAsc(AgentRun::getId));
        return new RunView(run, steps);
    }
}
