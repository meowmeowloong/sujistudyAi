package com.sujistudy.harness;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.RateLimitException;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StepExecutionExceptionTest {

    @Test
    void classifiesTransientFailuresAsRetryable() {
        var rateLimit = new StepExecutionException(AgentRole.PLANNER, new RateLimitException("429"));
        var serverError = new StepExecutionException(AgentRole.WRITER, new HttpException(503, "busy"));
        var timeout = new StepExecutionException(AgentRole.ALIGNER,
                new IllegalStateException("请求超时", new SocketTimeoutException("timeout")));
        var concurrentTimeout = new StepExecutionException(AgentRole.CRITIC, new TimeoutException("timeout"));

        for (StepExecutionException exception : java.util.List.of(rateLimit, serverError, timeout, concurrentTimeout)) {
            assertTrue(exception.retryable());
            assertEquals(StepExecutionException.TRANSIENT, exception.errorType());
            assertEquals(StepExecutionException.ErrorType.TRANSIENT, exception.classification());
        }
    }

    @Test
    void classifiesDeterministicFailuresAsNonRetryable() {
        var missingMaterial = new StepExecutionException(AgentRole.HARVESTER, new IllegalArgumentException("参数非法"));
        var missingAgent = new StepExecutionException(AgentRole.EXAMINER,
                new IllegalStateException("缺少角色实现：EXAMINER"), StepExecutionException.ErrorType.DETERMINISTIC);
        var explicitNonRetryable = new StepExecutionException(AgentRole.WRITER,
                new RateLimitException("429"), false);

        for (StepExecutionException exception : java.util.List.of(missingMaterial, missingAgent, explicitNonRetryable)) {
            assertFalse(exception.retryable());
            assertEquals(StepExecutionException.DETERMINISTIC, exception.errorType());
        }
    }

    @Test
    void supportsExplicitRetryableBoolean() {
        var exception = new StepExecutionException(AgentRole.WRITER, new IllegalStateException("模型通道异常"), true);

        assertTrue(exception.retryable());
        assertEquals(StepExecutionException.TRANSIENT, exception.errorType());
    }
}
