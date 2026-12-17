package com.sujistudy.llm;

import com.sujistudy.auth.UserContext;
import com.sujistudy.config.LangChainModelConfig;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;
import java.util.function.Supplier;

@Component
public class ChatModelFactory {

    private final ChatModel defaultModel;
    private final StreamingChatModel defaultStreamingModel;
    private final LlmConfigService configs;
    private final ModelEndpointSecurity endpointSecurity;
    private final LlmRoutingProperties routing;
    private final ConcurrentMap<Long, CachedModel<ChatModel>> models = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, CachedModel<StreamingChatModel>> streamingModels = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, CachedModel<ChatModel>> visionModels = new ConcurrentHashMap<>();
    private final ConcurrentMap<ModelCapability, Optional<CachedModel<ChatModel>>> systemModels = new ConcurrentHashMap<>();
    private final ConcurrentMap<ModelCapability, Optional<CachedModel<StreamingChatModel>>> systemStreamingModels = new ConcurrentHashMap<>();
    private final ThreadLocal<ChatModel> selectedModel = new ThreadLocal<>();
    private volatile CachedFallback fallbackModel;

    public ChatModelFactory(ChatModel defaultModel,
                            StreamingChatModel defaultStreamingModel,
                            LlmConfigService configs) {
        this(defaultModel, defaultStreamingModel, configs, null, new LlmRoutingProperties());
    }

    @Autowired
    public ChatModelFactory(@Qualifier("magpieChatModel") ChatModel defaultModel,
                            @Qualifier("magpieStreamingChatModel") StreamingChatModel defaultStreamingModel,
                            LlmConfigService configs,
                            @Autowired(required = false) ModelEndpointSecurity endpointSecurity,
                            LlmRoutingProperties routing) {
        this.defaultModel = defaultModel;
        this.defaultStreamingModel = defaultStreamingModel;
        this.configs = configs;
        this.endpointSecurity = endpointSecurity;
        this.routing = routing == null ? new LlmRoutingProperties() : routing;
    }

    public ChatModelFactory(ChatModel defaultModel, StreamingChatModel defaultStreamingModel,
                            LlmConfigService configs, ModelEndpointSecurity endpointSecurity) {
        this(defaultModel, defaultStreamingModel, configs, endpointSecurity, new LlmRoutingProperties());
    }

    public ChatModelFactory(ChatModel defaultModel, LlmConfigService configs) {
        this(defaultModel, null, configs, null, new LlmRoutingProperties());
    }

    public String roleModelName(String role) {
        String model = routing.roleModel(role);
        return model == null || model.isBlank() ? null : model.strip();
    }

    public String fallbackModelName() {
        String model = routing.getFallback().getModel();
        return model == null || model.isBlank() ? null : model.strip();
    }

    public ChatModel fallbackModel() {
        LlmRoutingProperties.Fallback fallback = routing.getFallback();
        if (fallback == null || !fallback.isConfigured()) {
            return null;
        }
        String baseUrl = fallback.getBaseUrl().strip();
        String modelName = fallback.getModel().strip();
        String apiKey = fallback.getApiKey() == null ? "" : fallback.getApiKey().strip();
        String cacheKey = baseUrl + "|" + modelName + "|" + apiKey;
        CachedFallback cached = fallbackModel;
        if (cached != null && cached.cacheKey().equals(cacheKey)) {
            return cached.model();
        }
        synchronized (this) {
            cached = fallbackModel;
            if (cached != null && cached.cacheKey().equals(cacheKey)) {
                return cached.model();
            }
            validateEndpoint(baseUrl);
            ChatModel built = build(new LlmConfigService.Config(baseUrl, modelName, apiKey));
            fallbackModel = new CachedFallback(cacheKey, built);
            return built;
        }
    }

    public ChatModel current() {
        ChatModel selected = selectedModel.get();
        return selected == null ? select(UserContext.requiresOwnKey()) : selected;
    }

    public StreamingChatModel currentStreaming() {
        boolean ownKeyRequired = UserContext.requiresOwnKey();
        StreamingChatModel customModel = selectCustom(streamingModels, ChatModelFactory::buildStreaming,
                ModelCapability.CHAT, ownKeyRequired);
        if (customModel != null) {
            return customModel;
        }
        StreamingChatModel systemModel = selectSystem(systemStreamingModels, ChatModelFactory::buildStreaming,
                ModelCapability.CHAT);
        if (systemModel != null) {
            return systemModel;
        }
        if (defaultStreamingModel == null) {
            throw new IllegalStateException("未配置流式聊天模型");
        }
        if (!LangChainModelConfig.isConfigured(defaultStreamingModel)) {
            throw new IllegalStateException(LangChainModelConfig.UNCONFIGURED_CHAT_MESSAGE);
        }
        return defaultStreamingModel;
    }

    public ChatModel currentVision(ChatModel fallback) {
        return currentVision(fallback, null).chatModel();
    }

    public VisionModel currentVision(ChatModel fallback, String fallbackModel) {
        ChatModel customModel = selectCustom(visionModels, ChatModelFactory::build, ModelCapability.OCR, false);
        if (customModel != null) {
            return new VisionModel(customModel, customModel.defaultRequestParameters().modelName());
        }
        ChatModel systemVision = selectSystem(systemModels, ChatModelFactory::build, ModelCapability.OCR);
        if (systemVision != null) {
            return new VisionModel(systemVision, systemVision.defaultRequestParameters().modelName());
        }
        return new VisionModel(fallback, fallbackModel);
    }

    public boolean hasEffectiveChatModel(Long userId) {
        if (userId != null) {
            try {
                if (configs.get(userId, ModelCapability.CHAT).isPresent()) {
                    return true;
                }
            } catch (IllegalStateException ignored) {
                // 个人槽位密文不可读时继续检查系统与环境配置。
            }
        }
        try {
            if (configs.getSystem(ModelCapability.CHAT).isPresent()) {
                return true;
            }
        } catch (IllegalStateException ignored) {
        }
        return LangChainModelConfig.isConfigured(defaultModel);
    }

    public <T> T withCurrent(boolean ownKeyRequired, Supplier<T> operation) {
        // 在模拟卷事务开始前选定模型，避免读到旧配置快照。
        selectedModel.set(select(ownKeyRequired));
        try {
            return operation.get();
        } finally {
            selectedModel.remove();
        }
    }

    private ChatModel select(boolean ownKeyRequired) {
        ChatModel customModel = selectCustom(models, ChatModelFactory::build, ModelCapability.CHAT, ownKeyRequired);
        if (customModel != null) {
            return customModel;
        }
        ChatModel systemModel = selectSystem(systemModels, ChatModelFactory::build, ModelCapability.CHAT);
        if (systemModel != null) {
            return systemModel;
        }
        if (!LangChainModelConfig.isConfigured(defaultModel)) {
            throw new IllegalStateException(LangChainModelConfig.UNCONFIGURED_CHAT_MESSAGE);
        }
        return defaultModel;
    }

    private <T> T selectCustom(ConcurrentMap<Long, CachedModel<T>> cache, Function<LlmConfigService.Config, T> buildModel,
                               ModelCapability capability, boolean ownKeyRequired) {
        Long userId = UserContext.current();
        if (userId == null) {
            return null;
        }
        CachedModel<T> existing = cache.get(userId);
        if (existing != null) {
            validateEndpoint(existing.baseUrl());
            return existing.model();
        }
        CachedModel<T> created = cache.computeIfAbsent(userId, id -> configs.get(id, capability)
                .map(config -> {
                    validateEndpoint(config.baseUrl());
                    return new CachedModel<>(config.baseUrl(), buildModel.apply(config));
                })
                .orElse(null));
        if (created == null) {
            if (ownKeyRequired) {
                throw new IllegalStateException("提交时使用了自带 API Key，请重新配置后提交");
            }
            return null;
        }
        return created.model();
    }

    private <T> T selectSystem(ConcurrentMap<ModelCapability, Optional<CachedModel<T>>> cache,
                               Function<LlmConfigService.Config, T> buildModel,
                               ModelCapability capability) {
        Optional<CachedModel<T>> existing = cache.get(capability);
        if (existing != null) {
            if (existing.isEmpty()) {
                return null;
            }
            CachedModel<T> cached = existing.get();
            validateEndpoint(cached.baseUrl());
            return cached.model();
        }
        CachedModel<T> created = cache.computeIfAbsent(capability, cap -> configs.getSystem(cap)
                        .map(config -> {
                            validateEndpoint(config.baseUrl());
                            return new CachedModel<>(config.baseUrl(), buildModel.apply(config));
                        }))
                .orElse(null);
        return created == null ? null : created.model();
    }

    private void validateEndpoint(String baseUrl) {
        if (endpointSecurity != null) {
            endpointSecurity.validate(baseUrl);
        }
    }

    @TransactionalEventListener(fallbackExecution = true)
    void invalidate(LlmConfigService.ConfigChanged change) {
        switch (change.capability()) {
            case CHAT -> {
                models.remove(change.userId());
                streamingModels.remove(change.userId());
            }
            case OCR -> visionModels.remove(change.userId());
            case ASR, EMBEDDING -> {
            }
        }
    }

    @TransactionalEventListener(fallbackExecution = true)
    void invalidateSystem(LlmConfigService.SystemModelChanged change) {
        switch (change.capability()) {
            case CHAT -> {
                systemModels.remove(ModelCapability.CHAT);
                systemStreamingModels.remove(ModelCapability.CHAT);
            }
            case OCR -> systemModels.remove(ModelCapability.OCR);
            case ASR, EMBEDDING -> {
            }
        }
    }

    private static ChatModel build(LlmConfigService.Config config) {
        return OpenAiChatModel.builder()
                .baseUrl(LlmConfigService.rootBaseUrl(config.baseUrl()) + "/v1")
                .apiKey(config.apiKey())
                .modelName(config.model())
                .temperature(0.2)
                .maxTokens(16384)
                .timeout(Duration.ofSeconds(600))
                .logRequests(false)
                .build();
    }

    private static StreamingChatModel buildStreaming(LlmConfigService.Config config) {
        return OpenAiStreamingChatModel.builder()
                .baseUrl(LlmConfigService.rootBaseUrl(config.baseUrl()) + "/v1")
                .apiKey(config.apiKey())
                .modelName(config.model())
                .temperature(0.2)
                .maxTokens(16384)
                .timeout(Duration.ofSeconds(600))
                .logRequests(false)
                .build();
    }

    private record CachedModel<T>(String baseUrl, T model) {
    }

    private record CachedFallback(String cacheKey, ChatModel model) {
    }

    public record VisionModel(ChatModel chatModel, String modelName) {
    }
}
