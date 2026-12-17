package com.sujistudy.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.sujistudy.entity.AgentRun;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.harness.AgentRole;
import com.sujistudy.harness.ClaimBatch;
import com.sujistudy.harness.HarnessAgent;
import com.sujistudy.harness.HarnessContext;
import com.sujistudy.harness.NoteClaim;
import com.sujistudy.harness.RunMessage;
import com.sujistudy.harness.RunView;
import com.sujistudy.harness.StartResult;
import com.sujistudy.llm.LlmTraceCollector;
import com.sujistudy.mapper.AgentRunMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionOperations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HarnessOrchestratorResumeTest {

    private final HarnessRunMapper runs = mock(HarnessRunMapper.class);
    private final AgentRunMapper agentRuns = mock(AgentRunMapper.class);
    private final HarnessProducer producer = mock(HarnessProducer.class);
    private final MaterialService materials = mock(MaterialService.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final PackService packs = mock(PackService.class);
    private final List<AgentRun> stored = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUpAgentRuns() {
        stored.clear();
        when(agentRuns.insert(any(AgentRun.class))).thenAnswer(call -> {
            AgentRun row = call.getArgument(0);
            row.setId((long) stored.size() + 1);
            stored.add(row);
            return 1;
        });
        when(agentRuns.selectList(any(Wrapper.class))).thenAnswer(call -> new ArrayList<>(stored));
    }

    @Test
    void deterministicForceFailRecordsAttemptOneAndReportsDeterministicError() {
        HarnessAgent[] agents = allAgents();
        HarnessRun run = runWithMaterial("run-deterministic", 7L);
        run.setForceFailRole("WRITER");
        when(runs.selectOne(any())).thenReturn(run);

        StartResult result = orchestrator(200_000, agents).processRun(new RunMessage(run.getRunId(), false));

        assertEquals("FAILED", result.status());
        assertEquals("DETERMINISTIC", result.errorType());
        assertEquals(1, run.getAttempts());
        assertEquals("WRITER", run.getFailedRole());
        assertThat(stored).extracting(AgentRun::getRole, AgentRun::getAttempt, AgentRun::getStatus, AgentRun::getErrorType)
                .containsExactly(
                        tuple("PLANNER", 1, "SUCCESS", null),
                        tuple("HARVESTER", 1, "SUCCESS", null),
                        tuple("ALIGNER", 1, "SUCCESS", null),
                        tuple("WRITER", 1, "FAILED", "DETERMINISTIC"));
        verify(agents[3], never()).execute(any());
        verify(packs, never()).persist(any(), any());
    }

    @Test
    void transientForceFailRetriesAndSkipsCompletedStepsOnSecondAttempt() {
        HarnessAgent[] agents = allAgents();
        HarnessRun run = runWithMaterial("run-transient-force", 7L);
        run.setForceFailRole("WRITER:TRANSIENT");
        when(runs.selectOne(any())).thenReturn(run);
        HarnessOrchestrator orchestrator = orchestrator(200_000, agents);

        StartResult first = orchestrator.processRun(new RunMessage(run.getRunId(), false));

        assertEquals("FAILED", first.status());
        assertEquals("TRANSIENT", first.errorType());
        assertEquals(1, run.getAttempts());
        verify(agents[0], times(1)).execute(any());
        verify(agents[1], times(1)).execute(any());
        verify(agents[2], times(1)).execute(any());

        run.setForceFailRole(null);
        StartResult second = orchestrator.processRun(new RunMessage(run.getRunId(), false));

        assertEquals("DONE", second.status());
        assertEquals(2, run.getAttempts());
        verify(agents[0], times(1)).execute(any());
        verify(agents[1], times(1)).execute(any());
        verify(agents[2], times(1)).execute(any());
        verify(agents[3], times(1)).execute(any());
        assertThat(stored).filteredOn(row -> "WRITER".equals(row.getRole()))
                .extracting(AgentRun::getAttempt, AgentRun::getStatus)
                .containsExactly(tuple(1, "FAILED"), tuple(2, "SUCCESS"));
        verify(agentRuns, never()).delete(any(Wrapper.class));
    }

    @Test
    void transientAgentFailureKeepsHistoryAndResumesFromSavedSnapshot() {
        HarnessAgent planner = agent(AgentRole.PLANNER);
        when(planner.execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            ctx.putState("outline", List.of(Map.of("section", "第一章", "point", "TCP 与 UDP")));
            return "[\"TCP 与 UDP\"]";
        });
        HarnessAgent harvester = agent(AgentRole.HARVESTER);
        when(harvester.execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            ctx.putState("evidence", List.of(Map.of("evType", "LECTURE_PAGE", "snippet", "材料片段")));
            return "[]";
        });
        HarnessAgent aligner = agent(AgentRole.ALIGNER);
        when(aligner.execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            ctx.putState("aligned", List.of(Map.of("section", "第一章", "point", "TCP 与 UDP")));
            return "[]";
        });
        HarnessAgent writer = agent(AgentRole.WRITER);
        AtomicInteger writerCalls = new AtomicInteger();
        when(writer.execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            if (writerCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("上游模型限流 429");
            }
            assertNotNull(ctx.getState("aligned"));
            ctx.putState("batches", List.of());
            return "[]";
        });
        HarnessAgent critic = agent(AgentRole.CRITIC);
        when(critic.execute(any())).thenReturn("{}");
        HarnessAgent examiner = agent(AgentRole.EXAMINER);
        when(examiner.execute(any())).thenReturn("[]");
        HarnessRun run = runWithMaterial("run-resume", 7L);
        when(runs.selectOne(any())).thenReturn(run);
        HarnessOrchestrator orchestrator = orchestrator(200_000,
                planner, harvester, aligner, writer, critic, examiner);

        StartResult first = orchestrator.processRun(new RunMessage(run.getRunId(), false));

        assertEquals("FAILED", first.status());
        assertEquals("TRANSIENT", first.errorType());
        assertEquals(1, run.getAttempts());
        assertEquals(4, stored.size());
        assertThat(stored).extracting(AgentRun::getRole, AgentRun::getAttempt, AgentRun::getStatus, AgentRun::getErrorType)
                .containsExactly(
                        tuple("PLANNER", 1, "SUCCESS", null),
                        tuple("HARVESTER", 1, "SUCCESS", null),
                        tuple("ALIGNER", 1, "SUCCESS", null),
                        tuple("WRITER", 1, "FAILED", "TRANSIENT"));
        assertThat(stored.subList(0, 3)).allSatisfy(row ->
                assertThat(row.getStateSnapshotJson()).isNotBlank());

        StartResult second = orchestrator.processRun(new RunMessage(run.getRunId(), false));

        assertEquals("DONE", second.status());
        assertEquals(2, run.getAttempts());
        verify(planner, times(1)).execute(any());
        verify(harvester, times(1)).execute(any());
        verify(aligner, times(1)).execute(any());
        verify(writer, times(2)).execute(any());
        assertThat(stored).filteredOn(row -> "WRITER".equals(row.getRole()))
                .extracting(AgentRun::getAttempt, AgentRun::getStatus)
                .containsExactly(tuple(1, "FAILED"), tuple(2, "SUCCESS"));
        AgentRun resumedWriter = stored.stream()
                .filter(row -> "WRITER".equals(row.getRole()) && row.getAttempt() == 2)
                .findFirst().orElseThrow();
        assertEquals("SUCCESS", resumedWriter.getStatus());
        assertThat(resumedWriter.getStateSnapshotJson()).contains("\"aligned\"");
        verify(agentRuns, never()).delete(any(Wrapper.class));
    }

    @Test
    void resumesAtFailedCriticInsideRewriteLoopWithoutRepeatingSuccessfulRewrite() {
        HarnessAgent[] agents = allAgents();
        HarnessAgent writer = agents[3];
        HarnessAgent critic = agents[4];
        NoteClaim firstClaim = new NoteClaim("传输层", "累计确认", "确认单个分组。", List.of());
        NoteClaim revisedClaim = new NoteClaim("传输层", "累计确认", "确认此前连续收到的数据。", List.of());
        ClaimBatch initial = new ClaimBatch("batch-1", List.of(firstClaim), "DRAFT");
        ClaimBatch rejected = new ClaimBatch("batch-1", List.of(firstClaim), "INVALID");
        ClaimBatch rewritten = new ClaimBatch("batch-1", List.of(revisedClaim), "DRAFT");
        ClaimBatch accepted = new ClaimBatch("batch-1", List.of(revisedClaim), "VALID");
        when(writer.execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            assertNull(ctx.getState("pendingRewrite"));
            ctx.putState("batches", List.of(initial));
            return "[]";
        }).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            assertEquals(List.of("batch-1"), ctx.getState("pendingRewrite"));
            assertEquals(List.of(rejected), ctx.getState("batches"));
            ctx.putState("batches", List.of(rewritten));
            return "[]";
        });
        when(critic.execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            assertEquals(List.of(initial), ctx.getState("batches"));
            ctx.putState("batches", List.of(rejected));
            return "{}";
        }).thenThrow(new IllegalStateException("上游模型 503")).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            assertNull(ctx.getState("pendingRewrite"));
            assertEquals(List.of(rewritten), ctx.getState("batches"));
            ctx.putState("batches", List.of(accepted));
            return "{}";
        });
        when(agents[5].execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            assertEquals(List.of(accepted), ctx.getState("batches"));
            return "[]";
        });
        HarnessRun run = runWithMaterial("run-rewrite-resume", 7L);
        when(runs.selectOne(any())).thenReturn(run);
        RunMessage message = new RunMessage(run.getRunId(), false);

        StartResult first = orchestrator(200_000, agents).processRun(message);

        assertEquals("FAILED", first.status());
        assertEquals("TRANSIENT", first.errorType());
        assertEquals("CRITIC", run.getFailedRole());
        verify(packs, never()).persist(any(), any());

        StartResult second = orchestrator(200_000, agents).processRun(message);

        assertEquals("DONE", second.status());
        assertEquals(2, run.getAttempts());
        assertThat(stored).extracting(AgentRun::getStepIndex, AgentRun::getRole, AgentRun::getAttempt,
                        AgentRun::getStatus)
                .containsExactly(
                        tuple(0, "PLANNER", 1, "SUCCESS"),
                        tuple(1, "HARVESTER", 1, "SUCCESS"),
                        tuple(2, "ALIGNER", 1, "SUCCESS"),
                        tuple(3, "WRITER", 1, "SUCCESS"),
                        tuple(4, "CRITIC", 1, "SUCCESS"),
                        tuple(5, "WRITER", 1, "SUCCESS"),
                        tuple(6, "CRITIC", 1, "FAILED"),
                        tuple(6, "CRITIC", 2, "SUCCESS"),
                        tuple(7, "EXAMINER", 2, "SUCCESS"));
        verify(writer, times(2)).execute(any());
        verify(critic, times(3)).execute(any());
        verify(packs).persist(eq(run.getRunId()), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"aligned\":", "{\"aligned\":{}}", "null"})
    void rerunsStepWhenPersistedSnapshotIsCorrupt(String corruptSnapshot) {
        HarnessAgent[] agents = allAgents();
        HarnessAgent aligner = agents[2];
        HarnessAgent writer = agents[3];
        when(agents[0].execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            ctx.putState("outline", List.of(Map.of("section", "传输层", "point", "滑动窗口")));
            return "[]";
        });
        when(aligner.execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            assertEquals(List.of(Map.of("section", "传输层", "point", "滑动窗口")), ctx.getState("outline"));
            ctx.putState("aligned", List.of(Map.of("point", "滑动窗口")));
            return "[]";
        });
        when(writer.execute(any())).thenThrow(new IllegalStateException("连接超时")).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            assertEquals(List.of(Map.of("point", "滑动窗口")), ctx.getState("aligned"));
            return "[]";
        });
        HarnessRun run = runWithMaterial("run-corrupt-snapshot", 7L);
        when(runs.selectOne(any())).thenReturn(run);
        RunMessage message = new RunMessage(run.getRunId(), false);
        StartResult first = orchestrator(200_000, agents).processRun(message);
        assertEquals("TRANSIENT", first.errorType());
        assertEquals("FAILED", first.status());
        AgentRun previousAligner = stored.stream().filter(row -> "ALIGNER".equals(row.getRole()))
                .findFirst().orElseThrow();
        previousAligner.setStateSnapshotJson(corruptSnapshot);

        StartResult resumed = orchestrator(200_000, agents).processRun(message);

        assertEquals("DONE", resumed.status());
        assertEquals(2, run.getAttempts());
        verify(agents[0]).execute(any());
        verify(agents[1]).execute(any());
        verify(aligner, times(2)).execute(any());
        assertThat(stored).filteredOn(row -> "ALIGNER".equals(row.getRole()))
                .extracting(AgentRun::getStepIndex, AgentRun::getAttempt, AgentRun::getStatus)
                .containsExactly(tuple(2, 1, "SUCCESS"), tuple(2, 2, "SUCCESS"));
        assertThat(stored).filteredOn(row -> "ALIGNER".equals(row.getRole()) && row.getAttempt() == 2)
                .allSatisfy(row -> assertThat(row.getStateSnapshotJson()).contains("\"aligned\""));
        verify(agentRuns, never()).delete(any(Wrapper.class));
        verify(packs).persist(eq(run.getRunId()), any());
    }

    @Test
    void recordsTraceFieldsAndExposesSoftBudgetExceededInRunView() {
        HarnessAgent[] agents = allAgents();
        when(agents[0].execute(any())).thenAnswer(call -> {
            LlmTraceCollector trace = LlmTraceCollector.current();
            assertNotNull(trace);
            assertEquals("PLANNER", trace.role());
            String fakePrompt = "secret " + "sk" + "-" + "trace123456 " + "长".repeat(600);
            trace.capturePrompt(fakePrompt);
            trace.recordResponse("primary-model", false, ChatResponse.builder()
                    .aiMessage(AiMessage.from("ok"))
                    .modelName("primary-model")
                    .tokenUsage(new TokenUsage(7, 8, 15))
                    .build());
            return "{\"outline\":[]}";
        });
        HarnessRun run = runWithMaterial("run-trace", 7L);
        when(runs.selectOne(any())).thenReturn(run);
        HarnessOrchestrator orchestrator = orchestrator(10, agents);

        StartResult result = orchestrator.processRun(new RunMessage(run.getRunId(), false));

        assertEquals("DONE", result.status());
        AgentRun plannerRow = stored.stream().filter(row -> "PLANNER".equals(row.getRole()))
                .findFirst().orElseThrow();
        assertEquals(15, plannerRow.getTokenUsage());
        assertEquals("primary-model", plannerRow.getModelName());
        assertEquals(Boolean.FALSE, plannerRow.getFallbackUsed());
        assertThat(plannerRow.getPromptSnippet())
                .hasSizeLessThanOrEqualTo(500)
                .doesNotContain("trace123456");
        assertTrue(stored.stream().allMatch(row -> row.getAttempt() == 1));

        RunView view = orchestrator.getRun("run-trace", 7L);
        assertTrue(view.tokenSoftBudgetExceeded());
        assertEquals(15, view.totalTokenUsage());
        assertEquals(10, view.tokenSoftBudget());
        assertEquals("primary-model", view.steps().get(0).getModelName());
    }

    private HarnessAgent[] allAgents() {
        return new HarnessAgent[]{
                agent(AgentRole.PLANNER),
                agent(AgentRole.HARVESTER),
                agent(AgentRole.ALIGNER),
                agent(AgentRole.WRITER),
                agent(AgentRole.CRITIC),
                agent(AgentRole.EXAMINER)
        };
    }

    private HarnessAgent agent(AgentRole role) {
        HarnessAgent agent = mock(HarnessAgent.class);
        when(agent.role()).thenReturn(role);
        return agent;
    }

    private HarnessOrchestrator orchestrator(int budget, HarnessAgent... agents) {
        return new HarnessOrchestrator(runs, agentRuns, List.of(agents), producer, packs, materials, quota,
                TransactionOperations.withoutTransaction(), budget);
    }

    private static HarnessRun runWithMaterial(String runId, Long userId) {
        HarnessRun run = new HarnessRun();
        run.setRunId(runId);
        run.setUserId(userId);
        run.setStatus("PENDING");
        run.setMaterialIds("1");
        run.setForceFailBatch(false);
        run.setAttempts(0);
        return run;
    }
}
