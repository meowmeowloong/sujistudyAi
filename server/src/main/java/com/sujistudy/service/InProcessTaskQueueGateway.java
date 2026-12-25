package com.sujistudy.service;

import com.sujistudy.harness.RunMessage;
import com.sujistudy.harness.StartResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Component
@Profile("desktop")
public class InProcessTaskQueueGateway implements TaskQueueGateway, DisposableBean {
    private static final Logger LOGGER = LoggerFactory.getLogger(InProcessTaskQueueGateway.class);
    private static final int DEFAULT_THREADS = 2;
    private static final int DEFAULT_CAPACITY = 64;
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 10L;

    private final Supplier<MaterialPreprocessService> preprocessSupplier;
    private final Supplier<HarnessOrchestrator> orchestratorSupplier;
    private final ThreadPoolExecutor executor;

    @Autowired
    public InProcessTaskQueueGateway(ObjectProvider<MaterialPreprocessService> preprocessProvider,
                                     ObjectProvider<HarnessOrchestrator> orchestratorProvider,
                                     @Value("${sujistudy.desktop.queue.threads:" + DEFAULT_THREADS + "}") int threads,
                                     @Value("${sujistudy.desktop.queue.capacity:" + DEFAULT_CAPACITY + "}") int capacity) {
        this(preprocessProvider::getObject, orchestratorProvider::getObject, threads, capacity);
    }

    public InProcessTaskQueueGateway(Supplier<MaterialPreprocessService> preprocessSupplier,
                                     Supplier<HarnessOrchestrator> orchestratorSupplier) {
        this(preprocessSupplier, orchestratorSupplier, DEFAULT_THREADS, DEFAULT_CAPACITY);
    }

    public InProcessTaskQueueGateway(Supplier<MaterialPreprocessService> preprocessSupplier,
                                     Supplier<HarnessOrchestrator> orchestratorSupplier,
                                     int threads, int capacity) {
        if (preprocessSupplier == null || orchestratorSupplier == null) {
            throw new IllegalArgumentException("桌面任务处理器不能为空");
        }
        if (threads <= 0 || capacity <= 0) {
            throw new IllegalArgumentException("桌面任务队列线程数与容量必须大于 0");
        }
        this.preprocessSupplier = preprocessSupplier;
        this.orchestratorSupplier = orchestratorSupplier;
        this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), threadFactory(), new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadFactory threadFactory() {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "desktop-task-" + counter.incrementAndGet());
            thread.setDaemon(false);
            return thread;
        };
    }

    @Override
    public void enqueuePreprocess(Long materialId) {
        submit("材料预处理 " + materialId, () -> preprocessSupplier.get().process(materialId));
    }

    @Override
    public void enqueueHarness(RunMessage message) {
        submit("复习编排 " + message.runId(), () -> {
            StartResult result = orchestratorSupplier.get().processRun(message);
            if (result != null && "FAILED".equals(result.status())) {
                LOGGER.warn("桌面编排任务 {} 执行失败，错误类型 {}", message.runId(), result.errorType());
            }
        });
    }

    private void submit(String taskName, Runnable task) {
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException exception) {
                    LOGGER.error("桌面进程内任务失败：{}", taskName, exception);
                }
            });
        } catch (RejectedExecutionException exception) {
            LOGGER.warn("桌面进程内任务队列已满或已关闭：{}", taskName);
            throw exception;
        }
    }

    @Override
    public void destroy() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                executor.awaitTermination(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException exception) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    boolean isTerminated() {
        return executor.isTerminated();
    }
}
