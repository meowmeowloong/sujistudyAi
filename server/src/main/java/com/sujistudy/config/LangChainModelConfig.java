package com.sujistudy.config;

import com.sujistudy.llm.LlmConfigService;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Map;

@Configuration
public class LangChainModelConfig {

    public static final String UNCONFIGURED_CHAT_MESSAGE =
            "尚未配置文本对话模型，请在「模型设置」中填写接口地址与 API Key";

    @Bean
    public ChatModel magpieChatModel(
            @Value("${SUJISTUDY_MAGPIE_BASE_URL:}") String baseUrl,
            @Value("${SUJISTUDY_MAGPIE_API_KEY:}") String apiKey,
            @Value("${SUJISTUDY_MAGPIE_CHAT_MODEL:}") String model) {
        if (!hasEndpoint(baseUrl, model)) {
            return new UnconfiguredChatModel();
        }
        return OpenAiChatModel.builder()
                .baseUrl(magpieUrl(baseUrl))
                .apiKey(apiKey == null ? "" : apiKey.strip())
                .modelName(model.strip())
                .temperature(0.2)
                .maxTokens(16384)
                .customParameters(Map.of("reasoning", Map.of("effort", "low")))
                .timeout(Duration.ofSeconds(600))
                .logRequests(false)
                .build();
    }

    @Bean
    public StreamingChatModel magpieStreamingChatModel(
            @Value("${SUJISTUDY_MAGPIE_BASE_URL:}") String baseUrl,
            @Value("${SUJISTUDY_MAGPIE_API_KEY:}") String apiKey,
            @Value("${SUJISTUDY_MAGPIE_CHAT_MODEL:}") String model) {
        if (!hasEndpoint(baseUrl, model)) {
            return new UnconfiguredStreamingChatModel();
        }
        return OpenAiStreamingChatModel.builder()
                .baseUrl(magpieUrl(baseUrl))
                .apiKey(apiKey == null ? "" : apiKey.strip())
                .modelName(model.strip())
                .temperature(0.2)
                .maxTokens(16384)
                .customParameters(Map.of("reasoning", Map.of("effort", "low")))
                .timeout(Duration.ofSeconds(600))
                .logRequests(false)
                .build();
    }

    public static boolean isConfigured(Object model) {
        return model != null
                && !(model instanceof UnconfiguredChatModel)
                && !(model instanceof UnconfiguredStreamingChatModel);
    }

    private static boolean hasEndpoint(String baseUrl, String model) {
        return baseUrl != null && !baseUrl.isBlank() && model != null && !model.isBlank();
    }

    private static String magpieUrl(String baseUrl) {
        return LlmConfigService.rootBaseUrl(baseUrl) + "/v1";
    }

    public static final class UnconfiguredChatModel implements ChatModel {
        @Override
        public ChatResponse doChat(ChatRequest request) {
            throw new IllegalStateException(UNCONFIGURED_CHAT_MESSAGE);
        }
    }

    public static final class UnconfiguredStreamingChatModel implements StreamingChatModel {
        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            throw new IllegalStateException(UNCONFIGURED_CHAT_MESSAGE);
        }
    }
}
