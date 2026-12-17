package com.sujistudy.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.UserContext;
import com.sujistudy.config.LangChainModelConfig;
import com.sujistudy.entity.SystemModelConfig;
import com.sujistudy.entity.UserLlmConfig;
import com.sujistudy.mapper.SystemModelConfigMapper;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import okhttp3.Dns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatModelFactoryTest {
    private final UserLlmConfigMapper mapper = mock(UserLlmConfigMapper.class);
    private final EnumMap<ModelCapability, UserLlmConfig> stored = new EnumMap<>(ModelCapability.class);
    private final ChatModel defaultModel = mock(ChatModel.class);
    private final StreamingChatModel defaultStreamingModel = mock(StreamingChatModel.class);
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private final LlmConfigService configs = new LlmConfigService(mapper, "test-encryption-secret",
            this::onConfigChanged);
    private final ChatModelFactory factory = new ChatModelFactory(defaultModel, defaultStreamingModel, configs);
    private HttpServer server;

    private void onConfigChanged(Object event) {
        factory.invalidate((LlmConfigService.ConfigChanged) event);
    }

    @BeforeEach
    void setUp() {
        when(mapper.findByUserAndCapability(eq(7L), anyString()))
                .thenAnswer(call -> stored.get(ModelCapability.from(call.getArgument(1))));
        when(mapper.listByUser(7L)).thenAnswer(call -> new ArrayList<>(stored.values()));
        stubUpsert();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
        LlmTraceCollector.clear();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void routesUserModelToConfiguredEndpointAndUsesDefaultWithoutContext() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] response = """
                        {"id":"reply","object":"chat.completion","model":"user-model",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        configs.save(7L, baseUrl, "user-model", "sk-user-abcd");
        UserContext.set(7L);
        ChatModel firstModel = factory.current();

        assertEquals("ok", new LlmSupport(factory).complete("hello"));
        assertSame(firstModel, factory.current());
        assertEquals("Bearer sk-user-abcd", authorization.get());
        var request = new ObjectMapper().readTree(requestBody.get());
        assertEquals("user-model", request.path("model").asText());
        assertFalse(request.has("reasoning"));

        configs.save(7L, baseUrl + "v1", "replacement", "sk-user-efgh");
        assertNotSame(firstModel, factory.current());
        assertEquals("ok", new LlmSupport(factory).complete("hello again"));
        assertEquals("Bearer sk-user-efgh", authorization.get());
        assertEquals("replacement", new ObjectMapper().readTree(requestBody.get()).path("model").asText());

        configs.delete(7L);
        assertSame(defaultModel, factory.current());
        UserContext.clear();
        assertSame(defaultModel, factory.current());
    }

    @Test
    void routesAndInvalidatesUserStreamingModels() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] response = """
                        data: {"id":"reply","model":"user-model","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        configs.save(7L, baseUrl + "/", "user-model", "sk-user-abcd");
        assertSame(defaultStreamingModel, factory.currentStreaming());
        UserContext.set(7L);

        StreamingChatModel first = factory.currentStreaming();
        assertSame(first, factory.currentStreaming());
        assertEquals("ok", stream(first));
        assertEquals("Bearer sk-user-abcd", authorization.get());
        var request = new ObjectMapper().readTree(requestBody.get());
        assertEquals("user-model", request.path("model").textValue());
        assertTrue(request.path("stream").booleanValue());
        assertEquals(0.2, request.path("temperature").doubleValue());
        assertEquals(16384, request.path("max_tokens").intValue());
        assertFalse(request.has("reasoning"));

        configs.save(7L, baseUrl + "/v1", "replacement", "sk-user-efgh");
        StreamingChatModel replacement = factory.currentStreaming();
        assertNotSame(first, replacement);
        assertEquals("ok", stream(replacement));
        assertEquals("Bearer sk-user-efgh", authorization.get());
        assertEquals("replacement", new ObjectMapper().readTree(requestBody.get()).path("model").textValue());

        configs.delete(7L);
        assertSame(defaultStreamingModel, factory.currentStreaming());
    }

    @Test
    void requiresTheUsersOwnStreamingModelAfterByokAdmission() {
        configs.save(7L, "https://models.example", "user-model", "sk-user-abcd");
        UserContext.set(7L, true);
        assertNotSame(defaultStreamingModel, factory.currentStreaming());

        configs.delete(7L);
        var failure = assertThrows(IllegalStateException.class, factory::currentStreaming);
        assertEquals("提交时使用了自带 API Key，请重新配置后提交", failure.getMessage());
        verifyNoInteractions(defaultStreamingModel);
    }

    @Test
    void reportsWhenNoDefaultStreamingModelIsConfigured() {
        var legacyFactory = new ChatModelFactory(defaultModel, configs);

        assertSame(defaultModel, legacyFactory.current());
        var failure = assertThrows(IllegalStateException.class, legacyFactory::currentStreaming);
        assertEquals("未配置流式聊天模型", failure.getMessage());
    }

    @Test
    void storesEncryptedKeyAndReturnsOnlyMaskInPublicView() {
        configs.save(7L, "https://models.example", "user-model", "sk-user-abcd");
        String firstCipher = stored.get(ModelCapability.CHAT).getApiKeyCipher();
        configs.save(7L, "https://models.example", "user-model", "sk-user-abcd");

        assertNotEquals("sk-user-abcd", firstCipher);
        assertNotEquals(firstCipher, stored.get(ModelCapability.CHAT).getApiKeyCipher());
        assertEquals("sk-user-abcd", configs.get(7L).orElseThrow().apiKey());
        assertEquals("sk-***abcd", configs.view(7L).keyMask());
    }

    @Test
    void byokAdmissionCannotUseSharedModelAfterKeyIsDeleted() {
        configs.save(7L, "https://models.example", "user-model", "sk-user-abcd");
        UserContext.set(7L, true);
        assertNotSame(defaultModel, factory.current());

        configs.delete(7L);

        assertThrows(IllegalStateException.class, factory::current);
        verifyNoInteractions(defaultModel);
    }

    @Test
    void savingWithoutNewKeyUpdatesEndpointAndPreservesCiphertext() {
        configs.save(7L, "https://models.example", "old-model", "sk-user-abcd");
        String cipher = stored.get(ModelCapability.CHAT).getApiKeyCipher();

        configs.save(7L, "https://new.example", "new-model", "");

        assertEquals("new-model", configs.view(7L).model());
        assertEquals("sk-***abcd", configs.view(7L).keyMask());
        assertEquals(cipher, stored.get(ModelCapability.CHAT).getApiKeyCipher());
    }

    @Test
    void unreadableCiphertextDoesNotPreventOpeningSettings() {
        configs.save(7L, "https://models.example", "user-model", "sk-user-abcd");
        var rotated = new LlmConfigService(mapper, "test-rotated-secret", event -> {});

        assertEquals(new LlmConfigService.ConfigView(true, "https://models.example", "user-model", "***"),
                rotated.view(7L));
        assertThrows(IllegalStateException.class, () -> rotated.get(7L));
    }

    @Test
    void savesUpdatesAndDeletesEachSlotIndependently() {
        configs.save(7L, "https://chat.example", "chat", "fixture-chat-key");
        configs.save(7L, ModelCapability.ASR, "https://asr.example", "asr", "fixture-asr-key");
        assertThrows(IllegalArgumentException.class,
                () -> configs.save(7L, ModelCapability.OCR, "https://ocr.example", "ocr", ""));
        configs.save(7L, ModelCapability.OCR, "https://ocr.example", "ocr", "fixture-ocr-key");

        String cipher = stored.get(ModelCapability.ASR).getApiKeyCipher();
        configs.save(7L, ModelCapability.ASR, "https://asr-new.example", "asr-new", " ");
        assertEquals(cipher, stored.get(ModelCapability.ASR).getApiKeyCipher());

        var all = configs.viewAll(7L);
        assertEquals(all.slots().chat(), configs.view(7L));
        assertTrue(all.configured());
        assertEquals(all.slots().chat().baseUrl(), all.baseUrl());
        assertEquals(all.slots().chat().model(), all.model());
        assertEquals(all.slots().chat().keyMask(), all.keyMask());
        assertEquals("asr-new", all.slots().asr().model());
        assertEquals("ocr", all.slots().ocr().model());

        configs.delete(7L, ModelCapability.OCR);
        assertFalse(configs.viewAll(7L).slots().ocr().configured());
        assertEquals("asr-new", configs.get(7L, ModelCapability.ASR).orElseThrow().model());
        assertEquals("chat", configs.get(7L).orElseThrow().model());
    }

    @Test
    void visionRoutesByUserAndSlotAndOnlyInvalidatesTheChangedCache() {
        var fallback = mock(ChatModel.class);
        configs.save(7L, "https://chat.example", "chat", "fixture-chat-key");
        assertSame(fallback, factory.currentVision(fallback));
        UserContext.set(7L, true);
        assertSame(fallback, factory.currentVision(fallback));
        var chat = factory.current();
        var streaming = factory.currentStreaming();

        configs.save(7L, ModelCapability.OCR, "https://ocr.example", "vision", "fixture-ocr-key");
        var vision = factory.currentVision(fallback, "system-vision");
        assertNotSame(fallback, vision.chatModel());
        assertEquals("vision", vision.modelName());
        assertSame(vision.chatModel(), factory.currentVision(fallback));
        assertSame(chat, factory.current());
        assertSame(streaming, factory.currentStreaming());

        configs.save(7L, ModelCapability.ASR, "https://asr.example", "asr", "fixture-asr-key");
        assertSame(vision.chatModel(), factory.currentVision(fallback));
        assertSame(chat, factory.current());
        assertSame(streaming, factory.currentStreaming());

        configs.save(7L, "https://chat.example", "new-chat", " ");
        assertNotSame(chat, factory.current());
        assertNotSame(streaming, factory.currentStreaming());
        assertSame(vision.chatModel(), factory.currentVision(fallback));
        UserContext.set(8L);
        assertEquals(new ChatModelFactory.VisionModel(fallback, "system-vision"),
                factory.currentVision(fallback, "system-vision"));

        UserContext.set(7L);
        configs.delete(7L, ModelCapability.OCR);
        assertSame(fallback, factory.currentVision(fallback));
        assertNotSame(defaultModel, factory.current());
    }

    @Test
    void rootBaseUrlPreservesHostnameV1AndStripsOnlyPathSuffix() {
        assertEquals("https://v1", LlmConfigService.rootBaseUrl("https://v1"));
        assertEquals("https://v1", LlmConfigService.rootBaseUrl("https://v1/"));
        assertEquals("https://v1", LlmConfigService.rootBaseUrl("https://v1/v1"));
        assertEquals("https://models.example/gateway", LlmConfigService.rootBaseUrl("https://models.example/gateway/v1/"));
        assertEquals("https://models.example/v1beta", LlmConfigService.rootBaseUrl("https://models.example/v1beta"));
    }

    @Test
    void readsFallbackChannelAndRoleModelOverridesFromRoutingProperties() {
        var routing = new LlmRoutingProperties();
        routing.getFallback().setBaseUrl("http://127.0.0.1:9");
        routing.getFallback().setApiKey("fixture-key");
        routing.getFallback().setModel("fallback-model");
        routing.setRoleModels(Map.of("planner", "role-model-a", "EXAMINER", " "));
        var configured = new ChatModelFactory(defaultModel, defaultStreamingModel, configs, null, routing);

        assertEquals("role-model-a", configured.roleModelName("PLANNER"));
        assertNull(configured.roleModelName("EXAMINER"));
        assertNull(configured.roleModelName("WRITER"));
        assertEquals("fallback-model", configured.fallbackModelName());
        assertNotNull(configured.fallbackModel());
        assertSame(configured.fallbackModel(), configured.fallbackModel());
    }

    @Test
    void fallsBackToConfiguredChannelWhenPrimaryHitsRateLimit() throws Exception {
        when(defaultModel.chat(any(UserMessage.class))).thenThrow(new RateLimitException("429 Too Many Requests"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] response = """
                        {"id":"reply","object":"chat.completion","model":"fallback-model",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"fallback-ok"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        var routing = new LlmRoutingProperties();
        routing.getFallback().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        routing.getFallback().setApiKey("fallback-key");
        routing.getFallback().setModel("fallback-model");
        var configured = new ChatModelFactory(defaultModel, defaultStreamingModel, configs, null, routing);
        LlmTraceCollector trace = LlmTraceCollector.start("WRITER");

        assertEquals("fallback-ok", new LlmSupport(configured).complete("请撰写结论"));

        assertEquals("Bearer fallback-key", authorization.get());
        assertTrue(trace.fallbackUsed());
        assertEquals("fallback-model", trace.modelName());
        assertEquals(7, trace.totalTokens());
        assertEquals("请撰写结论", trace.promptSnippet());
    }

    @Test
    void resolvesSystemDefaultModelsAndHandlesUnconfiguredZeroKeyGracefully() throws Exception {
        var systemMapper = mock(SystemModelConfigMapper.class);
        var systemStored = new EnumMap<ModelCapability, SystemModelConfig>(ModelCapability.class);
        when(systemMapper.findByCapability(anyString()))
                .thenAnswer(call -> systemStored.get(ModelCapability.from(call.getArgument(0))));
        when(systemMapper.listAll()).thenAnswer(call -> new ArrayList<>(systemStored.values()));
        when(systemMapper.upsertSlot(anyString(), anyString(), anyString(), anyString())).thenAnswer(call -> {
            SystemModelConfig row = new SystemModelConfig();
            row.setCapability(call.getArgument(0));
            row.setBaseUrl(call.getArgument(1));
            row.setModel(call.getArgument(2));
            row.setApiKeyCipher(call.getArgument(3));
            systemStored.put(ModelCapability.from(row.getCapability()), row);
            return 1;
        });
        when(systemMapper.deleteSlot(anyString())).thenAnswer(call ->
                systemStored.remove(ModelCapability.from(call.getArgument(0))) != null ? 1 : 0);

        var envConfig = new LangChainModelConfig();
        ChatModel placeholder = envConfig.magpieChatModel("", "", "");
        StreamingChatModel streamingPlaceholder = envConfig.magpieStreamingChatModel("", "", "");
        assertFalse(LangChainModelConfig.isConfigured(placeholder));
        assertFalse(LangChainModelConfig.isConfigured(streamingPlaceholder));
        assertThrows(IllegalStateException.class, () -> placeholder.chat("hi"));

        var holder = new ChatModelFactory[1];
        var sysConfigs = new LlmConfigService(mapper, systemMapper, "test-encryption-secret", event -> {
            if (event instanceof LlmConfigService.ConfigChanged c) {
                holder[0].invalidate(c);
            } else if (event instanceof LlmConfigService.SystemModelChanged s) {
                holder[0].invalidateSystem(s);
            }
        });
        var zeroKeyFactory = new ChatModelFactory(placeholder, streamingPlaceholder, sysConfigs);
        holder[0] = zeroKeyFactory;

        assertFalse(zeroKeyFactory.hasEffectiveChatModel(7L));
        var noModelErr = assertThrows(IllegalStateException.class, zeroKeyFactory::current);
        assertEquals(LangChainModelConfig.UNCONFIGURED_CHAT_MESSAGE, noModelErr.getMessage());
        assertThrows(IllegalStateException.class, zeroKeyFactory::currentStreaming);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] response = """
                        {"id":"reply","object":"chat.completion","model":"sys-model",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"sys-ok"},"finish_reason":"stop"}]}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        sysConfigs.saveSystem(ModelCapability.CHAT, baseUrl, "sys-model", "sk-sys-1234");
        assertTrue(zeroKeyFactory.hasEffectiveChatModel(7L));
        assertEquals("sys-ok", new LlmSupport(zeroKeyFactory).complete("hello"));
        assertEquals("Bearer sk-sys-1234", authorization.get());

        UserContext.set(7L, true);
        assertThrows(IllegalStateException.class, zeroKeyFactory::current);
        UserContext.clear();

        sysConfigs.deleteSystem(ModelCapability.CHAT);
        assertFalse(zeroKeyFactory.hasEffectiveChatModel(7L));
        assertThrows(IllegalStateException.class, zeroKeyFactory::current);
    }

    @Test
    void cloudBlocksRuntimeSelectionOnModeSwitchAndDnsDrift() throws Exception {
        var resolver = mock(Dns.class);
        when(resolver.lookup("drift.example"))
                .thenReturn(List.of(InetAddress.getByAddress(new byte[]{8, 8, 8, 8})))
                .thenReturn(List.of(InetAddress.getByAddress(new byte[]{127, 0, 0, 1})));
        var cloudAuth = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on");
        var security = new ModelEndpointSecurity(cloudAuth, "", resolver);
        var securedFactory = new ChatModelFactory(defaultModel, defaultStreamingModel, configs, security);

        configs.save(7L, "https://drift.example", "user-model", "sk-user-abcd");
        UserContext.set(7L);
        assertNotNull(securedFactory.current());
        var driftFailure = assertThrows(IllegalArgumentException.class, securedFactory::current);
        assertTrue(driftFailure.getMessage().contains("公网模型地址"));

        configs.save(7L, "http://169.254.169.254", "meta-model", "sk-user-abcd");
        assertThrows(IllegalArgumentException.class, securedFactory::currentStreaming);
        configs.save(7L, ModelCapability.OCR, "http://10.0.0.1", "ocr-model", "sk-user-abcd");
        assertThrows(IllegalArgumentException.class, () -> securedFactory.currentVision(defaultModel));
    }

    private static String stream(StreamingChatModel model) throws Exception {
        CompletableFuture<String> answer = new CompletableFuture<>();
        model.chat("hello", new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse response) {
                answer.complete(response.aiMessage().text());
            }

            @Override
            public void onError(Throwable error) {
                answer.completeExceptionally(error);
            }
        });
        return answer.get(5, TimeUnit.SECONDS);
    }

    private void stubUpsert() {
        when(mapper.upsertSlot(eq(7L), anyString(), anyString(), anyString(), anyString())).thenAnswer(call -> {
            UserLlmConfig row = new UserLlmConfig();
            row.setUserId(call.getArgument(0));
            row.setCapability(call.getArgument(1));
            row.setBaseUrl(call.getArgument(2));
            row.setModel(call.getArgument(3));
            row.setApiKeyCipher(call.getArgument(4));
            stored.put(ModelCapability.from(row.getCapability()), row);
            return 1;
        });
        when(mapper.deleteSlot(eq(7L), anyString())).thenAnswer(call ->
                stored.remove(ModelCapability.from(call.getArgument(1))) != null ? 1 : 0);
        when(mapper.lockSlot(eq(7L), anyString())).thenAnswer(call ->
                stored.containsKey(ModelCapability.from(call.getArgument(1))) ? 7L : null);
        doAnswer(call -> {
            UserLlmConfig row = stored.get(ModelCapability.from(call.getArgument(1)));
            row.setBaseUrl(call.getArgument(2));
            row.setModel(call.getArgument(3));
            return null;
        }).when(mapper).updateSlotEndpoint(eq(7L), anyString(), anyString(), anyString());
    }
}
