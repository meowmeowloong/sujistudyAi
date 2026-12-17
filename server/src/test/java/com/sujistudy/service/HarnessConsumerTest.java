package com.sujistudy.service;

import com.sujistudy.harness.RunMessage;
import com.sujistudy.harness.StartResult;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HarnessConsumerTest {

    @Test
    void deterministicFailureIsRejectedWithoutRequeue() {
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.processRun(any())).thenReturn(new StartResult("run-1", "FAILED", "DETERMINISTIC"));

        var failure = assertThrows(AmqpRejectAndDontRequeueException.class,
                () -> new HarnessConsumer(orchestrator).onMessage(new RunMessage("run-1", false)));

        assertTrue(failure.getMessage().contains("run-1"));
    }

    @Test
    void failedResultWithoutErrorTypeDefaultsToDeadLetterRejection() {
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.processRun(any())).thenReturn(new StartResult("run-2", "FAILED"));

        assertThrows(AmqpRejectAndDontRequeueException.class,
                () -> new HarnessConsumer(orchestrator).onMessage(new RunMessage("run-2", false)));
    }

    @Test
    void transientFailureThrowsForRetry() {
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.processRun(any())).thenReturn(new StartResult("run-3", "FAILED", "TRANSIENT"));

        var failure = assertThrows(IllegalStateException.class,
                () -> new HarnessConsumer(orchestrator).onMessage(new RunMessage("run-3", false)));

        assertTrue(failure.getMessage().contains("run-3"));
    }

    @Test
    void completedRunDoesNotThrow() {
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.processRun(any())).thenReturn(new StartResult("run-4", "DONE"));

        assertDoesNotThrow(() -> new HarnessConsumer(orchestrator).onMessage(new RunMessage("run-4", false)));
        verify(orchestrator).processRun(any());
    }
}
