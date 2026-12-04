package com.sujistudy.a2a;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.A2aTask;
import com.sujistudy.entity.AgentRun;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.mapper.AgentRunMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.PaperService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static com.sujistudy.a2a.A2aTaskViews.*;

@Component
public class A2aTaskWorker {
    private static final Logger LOG = LoggerFactory.getLogger(A2aTaskWorker.class);
    private static final String TIMEOUT = "生成超时";

    private final ExecutorService executor;
    private final ScheduledExecutorService timeouts;
    private final A2aTaskStore store;
    private final HarnessOrchestrator orchestrator;
    private final HarnessRunMapper harnessRuns;
    private final AgentRunMapper agentRuns;
    private final PaperService papers;
    private final A2aTaskViews views;
    private final A2aTaskEventBus events;
    private final int timeoutSeconds;

    public A2aTaskWorker(@Qualifier("a2aExecutor") ExecutorService executor,
                         @Qualifier("a2aTimeouts") ScheduledExecutorService timeouts, A2aTaskStore store,
                         HarnessOrchestrator orchestrator, HarnessRunMapper harnessRuns, AgentRunMapper agentRuns,
                         PaperService papers, A2aTaskViews views, A2aTaskEventBus events,
                         @Value("${SUJISTUDY_A2A_TASK_TIMEOUT_SECONDS:1800}") int timeoutSeconds) {
        this.executor = executor;
        this.timeouts = timeouts;
        this.store = store;
        this.orchestrator = orchestrator;
        this.harnessRuns = harnessRuns;
        this.agentRuns = agentRuns;
        this.papers = papers;
        this.views = views;
        this.events = events;
        this.timeoutSeconds = timeoutSeconds;
    }

    public void start(String taskId) {
        try {
            // The worker may be queued or inside a blocking paper generation call at the deadline.
            var timeout = timeouts.schedule(() -> {
                try {
                    finish(taskId, FAILED, TIMEOUT, List.of());
                } catch (RuntimeException exception) {
                    failSafely(taskId, exception);
                }
            }, timeoutSeconds, TimeUnit.SECONDS);
            try {
                executor.submit(() -> {
                    try {
                        execute(taskId);
                    } finally {
                        timeout.cancel(false);
                    }
                });
            } catch (RejectedExecutionException exception) {
                timeout.cancel(false);
                throw exception;
            }
        } catch (RejectedExecutionException exception) {
            failSafely(taskId, exception);
        }
    }

    private void execute(String taskId) {
        try {
            run(taskId);
        } catch (InterruptedException exception) {
            failSafely(taskId, exception);
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            failSafely(taskId, exception);
        }
    }

    private void run(String taskId) throws InterruptedException {
        A2aTask task = store.get(taskId);
        if (isTerminal(task.getState())) {
            return;
        }
        LocalDateTime deadline = task.getCreatedAt().plusSeconds(timeoutSeconds);
        if (expired(deadline)) {
            finish(taskId, FAILED, TIMEOUT, List.of());
            return;
        }

        var request = A2aMessages.readInputs(readJson(task.getRequestJson()), task.getSkill());
        boolean examPrepPack = A2aMessages.EXAM_PREP_PACK.equals(task.getSkill());
        String runId = examPrepPack
                ? orchestrator.enqueue(request.materialIds(), false, null, null).runId() : request.runId();
        if (!store.setRunId(task, runId)) {
            return;
        }

        int attempts = 0;
        Set<Long> seenSteps = new HashSet<>();
        while (!expired(deadline)) {
            task = store.get(taskId);
            if (isTerminal(task.getState())) {
                return;
            }
            HarnessRun run = harnessRuns.selectOne(Wrappers.<HarnessRun>lambdaQuery().eq(HarnessRun::getRunId, runId));
            if (run == null) {
                throw new IllegalStateException("编排运行不存在：" + runId);
            }
            if (examPrepPack) {
                int runAttempts = Objects.requireNonNullElse(run.getAttempts(), 0);
                if (runAttempts > attempts) {
                    attempts = runAttempts;
                    seenSteps.clear();
                    progress(taskId, "第 " + attempts + " 次尝试", null);
                }
                for (AgentRun step : agentRuns.selectList(Wrappers.<AgentRun>lambdaQuery()
                        .eq(AgentRun::getRunId, runId).orderByAsc(AgentRun::getStepIndex, AgentRun::getId))) {
                    if (seenSteps.add(step.getId())) {
                        progress(taskId, stepMessage(step), Map.of("role", step.getRole(), "stepIndex", step.getStepIndex()));
                    }
                }
            }

            if ("DONE".equals(run.getStatus())) {
                generate(task, request.mockPaperDescription(), deadline);
                return;
            }
            if (examPrepPack && "FAILED".equals(run.getStatus()) && attempts >= 3) {
                finish(taskId, FAILED, "编排失败：" + run.getFailedRole(), List.of());
                return;
            }
            Thread.sleep(500);
        }
        finish(taskId, FAILED, TIMEOUT, List.of());
    }

    private void generate(A2aTask task, String description, LocalDateTime deadline) {
        String taskId = task.getTaskId();
        if (expired(deadline)) {
            finish(taskId, FAILED, TIMEOUT, List.of());
            return;
        }
        String message = A2aMessages.EXAM_PREP_PACK.equals(task.getSkill())
                ? "复习笔记已生成，开始生成模拟卷" : "开始生成模拟卷";
        if (!progress(taskId, message, null)) {
            return;
        }
        PaperService.PaperPair paper = papers.generate(task.getRunId(), description);
        List<TaskView.Artifact> artifacts = expired(deadline) ? List.of() : views.artifacts(task, paper);
        if (expired(deadline)) {
            finish(taskId, FAILED, TIMEOUT, List.of());
        } else {
            finish(taskId, COMPLETED, null, artifacts);
        }
    }

    private boolean progress(String taskId, String text, Map<String, Object> metadata) {
        synchronized (events.lock(taskId)) {
            A2aTask task = store.get(taskId);
            if (isTerminal(task.getState())) {
                return false;
            }
            if (text == null && WORKING.equals(task.getState())) {
                return true;
            }
            if (!store.transition(task, WORKING, null)) {
                return false;
            }
            events.publishStatus(taskId, statusEvent(task, text, metadata));
            return true;
        }
    }

    private void finish(String taskId, String state, String error, List<TaskView.Artifact> artifacts) {
        synchronized (events.lock(taskId)) {
            A2aTask task = store.get(taskId);
            if (isTerminal(task.getState()) || !store.transition(task, state, error)) {
                return;
            }
            for (TaskView.Artifact artifact : artifacts) {
                events.publishArtifact(taskId, artifactEvent(task, artifact));
            }
            events.publishStatus(taskId, statusEvent(task, error, null));
            events.complete(taskId);
        }
    }

    private void failSafely(String taskId, Exception exception) {
        String message = Objects.toString(exception.getMessage(), exception.getClass().getSimpleName());
        if (message.length() > 1000) {
            int end = Character.isHighSurrogate(message.charAt(999)) ? 999 : 1000;
            message = message.substring(0, end);
        }
        try {
            finish(taskId, FAILED, message, List.of());
        } catch (RuntimeException persistenceError) {
            LOG.error("Could not persist failure for A2A task {}", taskId, persistenceError);
            events.complete(taskId);
        }
    }

    private static boolean expired(LocalDateTime deadline) {
        return !now().isBefore(deadline);
    }

    private static String stepMessage(AgentRun step) {
        String role = step.getRole();
        String title = role.substring(0, 1) + role.substring(1).toLowerCase(Locale.ROOT);
        return "FAILED".equals(step.getStatus()) ? title + " 失败：" + step.getErrorMessage()
                : title + " 完成，耗时 " + step.getDurationMs() + " 毫秒";
    }
}
