package com.sujistudy.service;

import com.sujistudy.harness.RunMessage;
import com.sujistudy.harness.StartResult;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InProcessTaskQueueGatewayTest {

    @Test
    void runsPreprocessAsynchronouslyAndWaitsForCompletionOnShutdown() throws Exception {
        MaterialPreprocessService preprocess = mock(MaterialPreprocessService.class);
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        InProcessTaskQueueGateway gateway = new InProcessTaskQueueGateway(() -> preprocess, () -> orchestrator, 1, 8);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> threadName = new AtomicReference<>();
        doAnswer(call -> {
            threadName.set(Thread.currentThread().getName());
            started.countDown();
            assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(preprocess).process(42L);

        gateway.enqueuePreprocess(42L);

        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(threadName.get()).startsWith("desktop-task-");
        release.countDown();
        gateway.destroy();
        assertThat(gateway.isTerminated()).isTrue();
        verify(preprocess).process(42L);
    }

    @Test
    void logsTaskFailureWithoutStoppingFollowingTasksAndDelegatesHarness() throws Exception {
        MaterialPreprocessService preprocess = mock(MaterialPreprocessService.class);
        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        InProcessTaskQueueGateway gateway = new InProcessTaskQueueGateway(() -> preprocess, () -> orchestrator, 2, 8);
        doThrow(new IllegalStateException("boom")).when(preprocess).process(1L);
        CountDownLatch ran = new CountDownLatch(1);
        doAnswer(call -> {
            ran.countDown();
            return null;
        }).when(preprocess).process(2L);
        RunMessage message = new RunMessage("run-9", false);
        CountDownLatch harnessRan = new CountDownLatch(1);
        when(orchestrator.processRun(eq(message))).thenAnswer(call -> {
            harnessRan.countDown();
            return new StartResult("run-9", "DONE");
        });

        gateway.enqueuePreprocess(1L);
        gateway.enqueuePreprocess(2L);
        gateway.enqueueHarness(message);

        assertThat(ran.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(harnessRan.await(3, TimeUnit.SECONDS)).isTrue();
        gateway.destroy();
        verify(orchestrator).processRun(message);
        assertThatThrownBy(() -> gateway.enqueuePreprocess(3L))
                .isInstanceOf(RejectedExecutionException.class);
    }

    @Test
    void rejectsTasksWhenQueueIsClosed() {
        MaterialPreprocessService preprocess = mock(MaterialPreprocessService.class);
        InProcessTaskQueueGateway gateway = new InProcessTaskQueueGateway(() -> preprocess,
                () -> mock(HarnessOrchestrator.class), 1, 1);
        gateway.destroy();

        assertThatThrownBy(() -> gateway.enqueueHarness(new RunMessage("run-1", false)))
                .isInstanceOf(RejectedExecutionException.class);
        verify(preprocess, org.mockito.Mockito.never()).process(any());
    }
}
