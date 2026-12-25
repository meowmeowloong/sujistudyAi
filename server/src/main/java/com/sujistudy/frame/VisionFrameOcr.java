package com.sujistudy.frame;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sujistudy.auth.UserContext;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.LlmConfigService.Config;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.llm.ModelEndpointSecurity;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

@Component
@ConditionalOnProperty(name = "SUJISTUDY_FRAME_OCR", havingValue = "vision", matchIfMissing = true)
public class VisionFrameOcr implements FrameOcr {
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json");
    private static final String PROMPT = "把图片中的所有文字原样输出，按原有行顺序，不要解释，不要加标题，不要补充。没有文字就输出空。";
    private static final String UNCONFIGURED_MESSAGE = "尚未配置视觉识别模型，请在「模型设置」中填写";

    private final Config defaultConfig;
    private final LlmConfigService configs;
    private final ModelEndpointSecurity endpointSecurity;
    private final Duration timeout;
    private final ObjectMapper json = new ObjectMapper();

    public VisionFrameOcr(String baseUrl, String apiKey, String model, int timeoutSeconds) {
        this(baseUrl, apiKey, model, timeoutSeconds, null, null);
    }

    public VisionFrameOcr(String baseUrl, String apiKey, String model, int timeoutSeconds, LlmConfigService configs) {
        this(baseUrl, apiKey, model, timeoutSeconds, configs, null);
    }

    @Autowired
    public VisionFrameOcr(@Value("${SUJISTUDY_MAGPIE_BASE_URL:}") String baseUrl,
                          @Value("${SUJISTUDY_MAGPIE_API_KEY:}") String apiKey,
                          @Value("${SUJISTUDY_MAGPIE_VISION_MODEL:}") String model,
                          @Value("${SUJISTUDY_VISION_OCR_TIMEOUT_SECONDS:120}") int timeoutSeconds,
                          LlmConfigService configs,
                          @Autowired(required = false) ModelEndpointSecurity endpointSecurity) {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("SUJISTUDY_VISION_OCR_TIMEOUT_SECONDS 必须大于 0");
        }
        this.defaultConfig = (baseUrl != null && !baseUrl.isBlank() && model != null && !model.isBlank())
                ? new Config(baseUrl.strip(), model.strip(), apiKey == null ? "" : apiKey.strip())
                : null;
        this.configs = configs;
        this.endpointSecurity = endpointSecurity;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    @Override
    public String recognize(Path image) {
        return recognize(image, PROMPT);
    }

    @Override
    public String recognize(Path image, String prompt) {
        String effectivePrompt = prompt == null || prompt.isBlank() ? PROMPT : prompt;
        ResolvedConfig resolved = resolveConfig();
        Config config = resolved.config();
        OkHttpClient httpClient;
        try {
            httpClient = endpointSecurity != null
                    ? endpointSecurity.httpClientFor(config.baseUrl(), timeout, !resolved.envDefault())
                    : ModelEndpointSecurity.unpinnedClient(timeout);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(exception.getMessage());
        }
        try {
            byte[] bytes = Files.readAllBytes(image);
            ObjectNode body = json.createObjectNode();
            body.put("model", config.model());
            body.put("max_tokens", 1200);
            ArrayNode content = body.putArray("messages").addObject().put("role", "user").putArray("content");
            content.addObject().put("type", "text").put("text", effectivePrompt);
            content.addObject().put("type", "image_url").putObject("image_url")
                    .put("url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes));
            String root = LlmConfigService.rootBaseUrl(config.baseUrl());
            Request request = new Request.Builder()
                    .url(root + "/v1/chat/completions")
                    .header("Authorization", "Bearer " + config.apiKey())
                    .post(RequestBody.create(json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8),
                            JSON_MEDIA_TYPE))
                    .build();
            try (Response response = httpClient.newCall(request).execute()) {
                if (response.code() != 200) {
                    throw new IllegalStateException("视觉识别失败，状态码 " + response.code());
                }
                String responseBody = response.body() == null ? "" : response.body().string();
                JsonNode result = json.readTree(responseBody);
                return result == null ? "" : result.at("/choices/0/message/content").asText("");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("视觉识别请求配置无效，请检查模型地址和 API Key");
        } catch (SocketTimeoutException e) {
            throw new IllegalStateException("视觉识别请求超时");
        } catch (InterruptedIOException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("视觉识别被中断", e);
            }
            throw new IllegalStateException("视觉识别请求超时");
        } catch (IOException e) {
            throw new IllegalStateException("视觉识别读取图片或模型响应失败");
        }
    }

    private ResolvedConfig resolveConfig() {
        if (configs != null) {
            Long userId = UserContext.current();
            if (userId != null) {
                Optional<Config> personal = configs.get(userId, ModelCapability.OCR);
                if (personal.isPresent()) {
                    return new ResolvedConfig(personal.get(), false);
                }
            }
            Optional<Config> system = configs.getSystem(ModelCapability.OCR);
            if (system.isPresent()) {
                return new ResolvedConfig(system.get(), false);
            }
        }
        if (defaultConfig != null) {
            return new ResolvedConfig(defaultConfig, true);
        }
        throw new IllegalStateException(UNCONFIGURED_MESSAGE);
    }

    private record ResolvedConfig(Config config, boolean envDefault) {
    }
}
