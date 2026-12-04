package com.sujistudy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Material;
import com.sujistudy.harness.AgentRole;
import com.sujistudy.harness.ClaimBatch;
import com.sujistudy.harness.CriticAgent;
import com.sujistudy.harness.HarnessAgent;
import com.sujistudy.harness.HarnessContext;
import com.sujistudy.harness.NoteClaim;
import com.sujistudy.harness.RunMessage;
import com.sujistudy.mapper.AgentRunMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class HarnessOrchestratorTest {
    private final HarnessRunMapper runs = mock(HarnessRunMapper.class);
    private final HarnessProducer producer = mock(HarnessProducer.class);
    private final MaterialService materials = mock(MaterialService.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final HarnessAgent planner = mock(HarnessAgent.class);
    private final PackService packs = mock(PackService.class);

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void queuedUserRunRetainsOwnerAndByokDecisionThroughWorkerFailure() {
        var orchestrator = orchestrator();
        when(materials.requireOwned(1L, 7L)).thenReturn(materialWithStatus("READY"));
        when(quota.admit(7L)).thenReturn(new QuotaService.Admission(0, true));
        var start = orchestrator.enqueue(List.of(1L), false, null, 7L);
        var inserted = ArgumentCaptor.forClass(HarnessRun.class);
        verify(runs).insert(inserted.capture());
        HarnessRun run = inserted.getValue();
        assertEquals(7L, run.getUserId());
        verify(materials).requireOwned(1L, 7L);
        var message = new RunMessage(start.runId(), true);
        verify(producer).publish(message);
        when(runs.selectOne(any())).thenReturn(run);
        when(planner.execute(any())).thenAnswer(call -> {
            assertEquals(7L, UserContext.current());
            assertTrue(UserContext.requiresOwnKey());
            throw new IllegalStateException("模型不可用");
        });

        assertEquals("FAILED", orchestrator.processRun(message).status());

        assertNull(UserContext.current());
        assertFalse(UserContext.requiresOwnKey());
        verify(quota).admit(7L);
        verifyNoMoreInteractions(quota);
    }

    @Test
    void rejectsRunWithAnUnreadyMaterialBeforeChargingOrPublishing() {
        var orchestrator = orchestrator();
        when(materials.requireOwned(1L, 7L)).thenReturn(materialWithStatus("READY"));
        when(materials.requireOwned(2L, 7L)).thenReturn(materialWithStatus("PROCESSING"));

        var exception = assertThrows(IllegalArgumentException.class,
                () -> orchestrator.enqueue(List.of(1L, 2L), false, null, 7L));

        assertEquals("材料未完成预处理，请等待或重试", exception.getMessage());
        verifyNoInteractions(quota, runs, producer);
    }

    @Test
    void legacyMessageAndOwnerlessRunUseDefaultRoutingWithoutQuota() throws Exception {
        var orchestrator = orchestrator();
        when(materials.findById(1L)).thenReturn(Optional.of(materialWithStatus("READY")));
        var start = orchestrator.enqueue(List.of(1L), false, null, null);
        var inserted = ArgumentCaptor.forClass(HarnessRun.class);
        verify(runs).insert(inserted.capture());
        HarnessRun run = inserted.getValue();
        assertNull(run.getUserId());
        verify(producer).publish(new RunMessage(start.runId(), false));
        RunMessage legacy = new ObjectMapper().readValue(
                "{\"runId\":\"" + start.runId() + "\"}", RunMessage.class);
        when(runs.selectOne(any())).thenReturn(run);
        when(planner.execute(any())).thenAnswer(call -> {
            assertNull(UserContext.current());
            assertFalse(UserContext.requiresOwnKey());
            throw new IllegalStateException("模型不可用");
        });

        UserContext.set(99L, true);
        assertEquals("FAILED", orchestrator.processRun(legacy).status());

        verify(materials).findById(1L);
        verifyNoInteractions(quota);
        assertNull(UserContext.current());
        assertFalse(UserContext.requiresOwnKey());
    }

    @Test
    void pendingConfirmBatchDoesNotTriggerRewrite() {
        HarnessAgent writer = agentWithRole(AgentRole.WRITER);
        when(writer.execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            ctx.putState("batches", List.of(new ClaimBatch("b1", List.of(
                    new NoteClaim("Section", "Point", "待确认",
                            List.of(Map.of("snippet", "supporting text")))), null)));
            return "{}";
        });
        var orchestrator = orchestrator(writer);
        HarnessRun run = runWithMaterial();
        when(runs.selectOne(any())).thenReturn(run);

        assertEquals("DONE", orchestrator.processRun(new RunMessage(run.getRunId(), false)).status());

        verify(writer, times(1)).execute(any());
        assertEquals("PENDING_CONFIRM", persistedBatchStatus("b1"));
    }

    @Test
    void invalidBatchIsRewrittenAtMostTwiceThenMarkedPendingConfirm() {
        HarnessAgent writer = agentWithRole(AgentRole.WRITER);
        when(writer.execute(any())).thenAnswer(call -> {
            HarnessContext ctx = call.getArgument(0);
            ctx.putState("batches", List.of(new ClaimBatch("b1", List.of(
                    new NoteClaim("Section", "Point", "证据仅提到 MAC 地址，未给出长度。",
                            List.of(Map.of("snippet", "supporting text")))), null)));
            return "{}";
        });
        var orchestrator = orchestrator(writer);
        HarnessRun run = runWithMaterial();
        when(runs.selectOne(any())).thenReturn(run);

        assertEquals("DONE", orchestrator.processRun(new RunMessage(run.getRunId(), false)).status());

        verify(writer, times(3)).execute(any());
        assertEquals("PENDING_CONFIRM", persistedBatchStatus("b1"));
    }

    private String persistedBatchStatus(String batchId) {
        var context = ArgumentCaptor.forClass(HarnessContext.class);
        verify(packs).persist(any(), context.capture());
        @SuppressWarnings("unchecked")
        List<ClaimBatch> batches = (List<ClaimBatch>) context.getValue().getState("batches");
        return batches.stream()
                .filter(batch -> batchId.equals(batch.id()))
                .map(ClaimBatch::status)
                .findFirst()
                .orElse(null);
    }

    private HarnessAgent agentWithRole(AgentRole role) {
        HarnessAgent agent = mock(HarnessAgent.class);
        when(agent.role()).thenReturn(role);
        return agent;
    }

    private HarnessOrchestrator orchestrator(HarnessAgent writer) {
        return new HarnessOrchestrator(runs, mock(AgentRunMapper.class),
                List.of(agentWithRole(AgentRole.PLANNER), agentWithRole(AgentRole.HARVESTER),
                        agentWithRole(AgentRole.ALIGNER), writer, new CriticAgent(),
                        agentWithRole(AgentRole.EXAMINER)),
                producer, packs, materials, quota, TransactionOperations.withoutTransaction());
    }

    private static HarnessRun runWithMaterial() {
        HarnessRun run = new HarnessRun();
        run.setRunId("run-test");
        run.setStatus("PENDING");
        run.setMaterialIds("1");
        run.setForceFailBatch(false);
        run.setAttempts(0);
        return run;
    }

    private static Material materialWithStatus(String status) {
        Material material = new Material();
        material.setStatus(status);
        return material;
    }

    private HarnessOrchestrator orchestrator() {
        when(planner.role()).thenReturn(AgentRole.PLANNER);
        return new HarnessOrchestrator(runs, mock(AgentRunMapper.class), List.of(planner),
                producer, packs, materials, quota, TransactionOperations.withoutTransaction());
    }
}
