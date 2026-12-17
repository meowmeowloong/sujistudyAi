package com.sujistudy.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class LlmSupportTest {

    @AfterEach
    void clearTrace() {
        LlmTraceCollector.clear();
    }

    @Test
    void capturesTokenUsageModelNameAndSanitizedPromptSnippet() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        ChatModel model = mock(ChatModel.class);
        when(factory.current()).thenReturn(model);
        when(model.chat(any(UserMessage.class))).thenReturn(response("ok", "primary-model", 12, 8));
        LlmTraceCollector trace = LlmTraceCollector.start("WRITER");
        String fakeKey = "sk" + "-" + "fixture" + "123456";
        String fakeBearer = "Bearer " + "fixture.token.value";
        String fakeSecret = "api_key=" + "fixture-secret-value";
        String prompt = "请整理 key " + fakeKey + " 与 " + fakeBearer + "，"
                + "并用 " + fakeSecret + " 访问。" + "补充材料".repeat(200);

        String answer = new LlmSupport(factory).complete(prompt);

        assertEquals("ok", answer);
        assertThat(trace.promptTokens()).isEqualTo(12);
        assertThat(trace.completionTokens()).isEqualTo(8);
        assertThat(trace.totalTokens()).isEqualTo(20);
        assertThat(trace.modelName()).isEqualTo("primary-model");
        assertThat(trace.fallbackUsed()).isFalse();
        assertThat(trace.promptSnippet())
                .doesNotContain(fakeKey)
                .doesNotContain("fixture.token.value")
                .doesNotContain("fixture-secret-value")
                .hasSizeLessThanOrEqualTo(LlmTraceCollector.PROMPT_SNIPPET_LIMIT);
    }

    @Test
    void fallsBackOnceOnRateLimitAndRecordsFallbackModel() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        ChatModel primary = mock(ChatModel.class);
        ChatModel fallback = mock(ChatModel.class);
        when(factory.current()).thenReturn(primary);
        when(factory.fallbackModel()).thenReturn(fallback);
        when(factory.fallbackModelName()).thenReturn("backup-model");
        when(primary.chat(any(UserMessage.class))).thenThrow(new RateLimitException("429 Too Many Requests"));
        when(fallback.chat(any(UserMessage.class))).thenReturn(response("fallback-ok", "backup-model", 4, 6));
        LlmTraceCollector trace = LlmTraceCollector.start("PLANNER");

        String answer = new LlmSupport(factory).complete("请生成大纲");

        assertEquals("fallback-ok", answer);
        assertThat(trace.fallbackUsed()).isTrue();
        assertThat(trace.modelName()).isEqualTo("backup-model");
        assertThat(trace.totalTokens()).isEqualTo(10);
        verify(primary).chat(any(UserMessage.class));
        verify(fallback).chat(any(UserMessage.class));
    }

    @Test
    void fallsBackOnServerErrorAndTimeoutForCompleteJson() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        ChatModel primary = mock(ChatModel.class);
        ChatModel fallback = mock(ChatModel.class);
        when(factory.current()).thenReturn(primary);
        when(factory.fallbackModel()).thenReturn(fallback);
        when(factory.fallbackModelName()).thenReturn("backup-model");
        when(primary.chat(any(UserMessage.class)))
                .thenThrow(new HttpException(503, "Service Unavailable"));
        when(fallback.chat(any(UserMessage.class)))
                .thenReturn(response("{\"status\":\"ok\"}", "backup-model", 2, 3));
        LlmTraceCollector trace = LlmTraceCollector.start("ALIGNER");

        assertThat(new LlmSupport(factory).completeJson("请输出 JSON").path("status").asText())
                .isEqualTo("ok");
        assertThat(trace.fallbackUsed()).isTrue();
        assertThat(trace.totalTokens()).isEqualTo(5);

        ChatModel timeoutPrimary = mock(ChatModel.class);
        ChatModel timeoutFallback = mock(ChatModel.class);
        ChatModelFactory timeoutFactory = mock(ChatModelFactory.class);
        when(timeoutFactory.current()).thenReturn(timeoutPrimary);
        when(timeoutFactory.fallbackModel()).thenReturn(timeoutFallback);
        when(timeoutPrimary.chat(any(UserMessage.class)))
                .thenThrow(new IllegalStateException("连接超时", new java.net.SocketTimeoutException("timeout")));
        when(timeoutFallback.chat(any(UserMessage.class)))
                .thenReturn(response("timeout-fallback", "backup-model", 1, 1));

        assertThat(new LlmSupport(timeoutFactory).complete("测试超时")).isEqualTo("timeout-fallback");
    }

    @Test
    void concurrentCallsKeepThreadLocalTracesSeparateAndClearWorkerState() throws Exception {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        ChatModel model = mock(ChatModel.class);
        when(factory.current()).thenReturn(model);
        when(factory.roleModelName("PLANNER")).thenReturn("planner-model");
        when(factory.roleModelName("WRITER")).thenReturn("writer-model");
        CyclicBarrier bothModelsCalled = new CyclicBarrier(2);
        when(model.chat(any(ChatRequest.class))).thenAnswer(call -> {
            ChatRequest request = call.getArgument(0);
            bothModelsCalled.await(5, TimeUnit.SECONDS);
            if ("planner-model".equals(request.modelName())) {
                return response("outline", "planner-model", 5, 2);
            }
            assertEquals("writer-model", request.modelName());
            return response("notes", "writer-model", 11, 6);
        });
        LlmSupport support = new LlmSupport(factory);
        LlmTraceCollector parent = LlmTraceCollector.start("PARENT");
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<LlmTraceCollector> planner = workers.submit(
                    () -> tracedCall(support, "PLANNER", "列出提纲", "outline"));
            Future<LlmTraceCollector> writer = workers.submit(
                    () -> tracedCall(support, "WRITER", "撰写复习笔记", "notes"));

            LlmTraceCollector plannerTrace = planner.get(10, TimeUnit.SECONDS);
            LlmTraceCollector writerTrace = writer.get(10, TimeUnit.SECONDS);
            assertThat(plannerTrace).isNotSameAs(writerTrace);
            assertThat(plannerTrace.role()).isEqualTo("PLANNER");
            assertThat(plannerTrace.promptSnippet()).isEqualTo("列出提纲");
            assertThat(plannerTrace.modelName()).isEqualTo("planner-model");
            assertThat(plannerTrace.totalTokens()).isEqualTo(7);
            assertThat(writerTrace.role()).isEqualTo("WRITER");
            assertThat(writerTrace.promptSnippet()).isEqualTo("撰写复习笔记");
            assertThat(writerTrace.modelName()).isEqualTo("writer-model");
            assertThat(writerTrace.totalTokens()).isEqualTo(17);
            assertSame(parent, LlmTraceCollector.current());
            assertThat(parent.totalTokens()).isZero();
            assertNull(parent.promptSnippet());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static LlmTraceCollector tracedCall(LlmSupport support, String role, String prompt, String expectedAnswer) {
        assertNull(LlmTraceCollector.current());
        LlmTraceCollector trace = LlmTraceCollector.start(role);
        try {
            assertEquals(expectedAnswer, support.complete(prompt));
            assertSame(trace, LlmTraceCollector.current());
        } finally {
            LlmTraceCollector.clear();
        }
        assertNull(LlmTraceCollector.current());
        return trace;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reportsTransientFailureWhenPrimaryAndFallbackBothFail(boolean serverErrorFirst) {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        ChatModel primary = mock(ChatModel.class);
        ChatModel fallback = mock(ChatModel.class);
        when(factory.current()).thenReturn(primary);
        when(factory.fallbackModel()).thenReturn(fallback);
        var serverError = new HttpException(503, "Service Unavailable");
        var connectionTimeout = new IllegalStateException("连接未能建立", new SocketTimeoutException("connect timed out"));
        RuntimeException primaryError = serverErrorFirst ? serverError : connectionTimeout;
        RuntimeException fallbackError = serverErrorFirst ? connectionTimeout : serverError;
        when(primary.chat(any(UserMessage.class))).thenThrow(primaryError);
        when(fallback.chat(any(UserMessage.class))).thenThrow(fallbackError);

        var failure = assertThrows(IllegalStateException.class,
                () -> new LlmSupport(factory).completeJson("请输出 JSON"));

        assertTrue(LlmSupport.isTransient(failure));
        assertSame(fallbackError, failure.getCause());
        verify(factory).fallbackModel();
        verify(primary).chat(any(UserMessage.class));
        verify(fallback).chat(any(UserMessage.class));
        verifyNoMoreInteractions(primary, fallback);
    }

    @Test
    void doesNotFallBackForDeterministicFailure() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        ChatModel primary = mock(ChatModel.class);
        when(factory.current()).thenReturn(primary);
        when(primary.chat(any(UserMessage.class))).thenThrow(new IllegalArgumentException("参数非法"));

        assertThrows(IllegalStateException.class, () -> new LlmSupport(factory).complete("hello"));
        verify(factory, never()).fallbackModel();
    }

    @Test
    void routesRoleSpecificModelNameThroughChatRequest() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        ChatModel model = mock(ChatModel.class);
        when(factory.current()).thenReturn(model);
        when(factory.roleModelName("WRITER")).thenReturn("writer-model");
        when(model.chat(any(ChatRequest.class))).thenReturn(response("ok", "writer-model", 3, 4));
        LlmTraceCollector.start("WRITER");

        assertEquals("ok", new LlmSupport(factory).complete("撰写笔记"));

        ArgumentCaptor<ChatRequest> request = ArgumentCaptor.forClass(ChatRequest.class);
        verify(model).chat(request.capture());
        assertEquals("writer-model", request.getValue().modelName());
    }

    @Test
    void roleModelOverrideReachesRealOpenAiHttpRequest() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] response = """
                        {"id":"reply","object":"chat.completion","model":"writer-model",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"routed"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            ChatModel realModel = OpenAiChatModel.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .apiKey("sk-test-key")
                    .modelName("base-model")
                    .timeout(Duration.ofSeconds(10))
                    .build();
            ChatModelFactory factory = mock(ChatModelFactory.class);
            when(factory.current()).thenReturn(realModel);
            when(factory.roleModelName("EXAMINER")).thenReturn("writer-model");
            LlmTraceCollector trace = LlmTraceCollector.start("EXAMINER");

            assertEquals("routed", new LlmSupport(factory).complete("测试角色路由"));

            var body = new ObjectMapper().readTree(requestBody.get());
            assertEquals("writer-model", body.path("model").asText());
            assertThat(trace.totalTokens()).isEqualTo(7);
            assertThat(trace.modelName()).isEqualTo("writer-model");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sanitizesBearerAndApiKeysBeforeTruncating() {
        String fakeSk = "sk-" + "9876543210";
        String fakeBearer = "Bearer " + "fixture-bearer-token";
        String sanitized = LlmTraceCollector.sanitizePrompt(
                "Authorization: " + fakeBearer + " 和 " + fakeSk + " 与 password=" + "fixture-pass");

        assertTrue(sanitized.contains("Bearer ***"));
        assertTrue(sanitized.contains("sk-***"));
        assertTrue(sanitized.contains("password=***"));
        assertThat(sanitized).doesNotContain("fixture-bearer-token", "9876543210", "fixture-pass");
    }

    private static ChatResponse response(String text, String modelName, int inputTokens, int outputTokens) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(text))
                .modelName(modelName)
                .tokenUsage(new TokenUsage(inputTokens, outputTokens, inputTokens + outputTokens))
                .build();
    }
}
