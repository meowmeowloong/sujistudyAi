package com.sujistudy.rag;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.fasterxml.jackson.databind.DeserializationFeature;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component
public class EmbeddingClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(EmbeddingClient.class);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json");
    private static final int MAX_ERROR_LENGTH = 200;

    private final Config defaultConfig;
    private final int batchSize;
    private final ObjectMapper json;
    private final HttpClient http;
    private final LlmConfigService configs;
    private final ModelEndpointSecurity endpointSecurity;

    public EmbeddingClient(String baseUrl, String apiKey, String model, int batchSize, ObjectMapper json) {
        this(baseUrl, apiKey, model, batchSize, json, (HttpClient) null, null, null);
    }

    public EmbeddingClient(String baseUrl, String apiKey, String model, int batchSize, ObjectMapper json,
                           LlmConfigService configs) {
        this(baseUrl, apiKey, model, batchSize, json, (HttpClient) null, configs, null);
    }

    @Autowired
    public EmbeddingClient(@Value("${SUJISTUDY_MAGPIE_BASE_URL:}") String baseUrl,
                           @Value("${SUJISTUDY_MAGPIE_API_KEY:}") String apiKey,
                           @Value("${SUJISTUDY_EMBEDDING_MODEL:}") String model,
                           @Value("${SUJISTUDY_EMBEDDING_BATCH:16}") int batchSize,
                           ObjectMapper json,
                           LlmConfigService configs,
                           @Autowired(required = false) ModelEndpointSecurity endpointSecurity) {
        this(baseUrl, apiKey, model, batchSize, json, (HttpClient) null, configs, endpointSecurity);
    }

    EmbeddingClient(String baseUrl, String apiKey, String model, int batchSize, ObjectMapper json, HttpClient http) {
        this(baseUrl, apiKey, model, batchSize, json, http, null, null);
    }

    EmbeddingClient(String baseUrl, String apiKey, String model, int batchSize, ObjectMapper json, HttpClient http,
                    LlmConfigService configs) {
        this(baseUrl, apiKey, model, batchSize, json, http, configs, null);
    }

    EmbeddingClient(String baseUrl, String apiKey, String model, int batchSize, ObjectMapper json,
                    LlmConfigService configs, ModelEndpointSecurity endpointSecurity, boolean useOkHttp) {
        this(baseUrl, apiKey, model, batchSize, json, (HttpClient) null, configs, endpointSecurity);
    }

    EmbeddingClient(String baseUrl, String apiKey, String model, int batchSize, ObjectMapper json, HttpClient http,
                    LlmConfigService configs, ModelEndpointSecurity endpointSecurity) {
        this.defaultConfig = (baseUrl != null && !baseUrl.isBlank() && model != null && !model.isBlank())
                ? new Config(LlmConfigService.rootBaseUrl(baseUrl), model.strip(), apiKey == null ? "" : apiKey.strip())
                : null;
        this.batchSize = batchSize;
        this.json = json;
        this.http = http;
        this.configs = configs;
        this.endpointSecurity = endpointSecurity;
    }

    public List<float[]> embed(List<String> texts) {
        if (texts.isEmpty()) {
            return List.of();
        }
        if (batchSize <= 0) {
            throw new RagUnavailableException("SUJISTUDY_EMBEDDING_BATCH 必须大于 0");
        }
        ResolvedConfig resolved = resolveConfig();
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size();) {
            int end = start + Math.min(batchSize, texts.size() - start);
            vectors.addAll(embedBatch(resolved, texts.subList(start, end)));
            start = end;
        }
        return vectors;
    }

    private ResolvedConfig resolveConfig() {
        if (configs != null) {
            Long userId = UserContext.current();
            if (userId != null) {
                Optional<Config> personal = configs.get(userId, ModelCapability.EMBEDDING);
                if (personal.isPresent()) {
                    return new ResolvedConfig(normalizeConfig(personal.get()), false);
                }
            }
            Optional<Config> system = configs.getSystem(ModelCapability.EMBEDDING);
            if (system.isPresent()) {
                return new ResolvedConfig(normalizeConfig(system.get()), false);
            }
        }
        if (defaultConfig != null) {
            return new ResolvedConfig(defaultConfig, true);
        }
        throw new RagUnavailableException("尚未配置向量嵌入模型");
    }

    private static Config normalizeConfig(Config config) {
        return new Config(LlmConfigService.rootBaseUrl(config.baseUrl()), config.model(),
                config.apiKey() == null ? "" : config.apiKey());
    }

    private List<float[]> embedBatch(ResolvedConfig resolved, List<String> texts) {
        Config config = resolved.config();
        ObjectNode body = json.createObjectNode().put("model", config.model());
        ArrayNode input = body.putArray("input");
        texts.forEach(input::add);
        String endpoint = config.baseUrl() + "/v1/embeddings";
        HttpResult response = send(resolved, endpoint, config.apiKey(), body);
        if (response.statusCode() != 200) {
            logFailure(response, config.apiKey());
            throw new RagUnavailableException("向量请求失败，HTTP " + response.statusCode());
        }
        try {
            return parseVectors(response.body(), texts.size());
        } catch (IOException | RuntimeException exception) {
            logFailure(response, config.apiKey());
            throw new RagUnavailableException("向量响应解析失败，HTTP " + response.statusCode());
        }
    }

    private HttpResult send(ResolvedConfig resolved, String endpoint, String apiKey, ObjectNode body) {
        Config config = resolved.config();
        if (http != null) {
            if (!resolved.envDefault() && endpointSecurity != null) {
                try {
                    endpointSecurity.validate(config.baseUrl());
                } catch (IllegalArgumentException exception) {
                    throw new RagUnavailableException(exception.getMessage());
                }
            }
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                        .timeout(REQUEST_TIMEOUT)
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new HttpResult(response.statusCode(), response.body());
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new RagUnavailableException("向量请求被中断");
            } catch (IOException | IllegalArgumentException exception) {
                // 请求头无效等错误的原始异常可能包含鉴权值。
                throw new RagUnavailableException("向量请求失败，异常类型 " + exception.getClass().getSimpleName());
            }
        }

        OkHttpClient client;
        try {
            client = endpointSecurity != null
                    ? endpointSecurity.httpClientFor(config.baseUrl(), REQUEST_TIMEOUT, !resolved.envDefault())
                    : ModelEndpointSecurity.unpinnedClient(REQUEST_TIMEOUT);
        } catch (IllegalArgumentException exception) {
            throw new RagUnavailableException(exception.getMessage());
        }
        try {
            Request request = new Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer " + apiKey)
                    .post(RequestBody.create(body.toString().getBytes(StandardCharsets.UTF_8), JSON_MEDIA_TYPE))
                    .build();
            try (Response response = client.newCall(request).execute()) {
                String responseBody = response.body() == null ? "" : response.body().string();
                return new HttpResult(response.code(), responseBody);
            }
        } catch (IOException | IllegalArgumentException exception) {
            throw new RagUnavailableException("向量请求失败，异常类型 " + exception.getClass().getSimpleName());
        }
    }

    private List<float[]> parseVectors(String body, int expectedCount) throws IOException {
        JsonNode data = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(body).path("data");
        if (!data.isArray() || data.size() != expectedCount) {
            throw new IllegalArgumentException("返回的向量数量不匹配");
        }

        float[][] vectors = new float[expectedCount][];
        for (JsonNode item : data) {
            JsonNode index = item.path("index");
            int position = index.intValue();
            if (!index.isIntegralNumber() || !index.canConvertToInt()
                    || position < 0 || position >= expectedCount || vectors[position] != null) {
                throw new IllegalArgumentException("返回的向量索引无效");
            }
            JsonNode values = item.path("embedding");
            if (!values.isArray() || values.isEmpty()) {
                throw new IllegalArgumentException("返回的向量为空");
            }
            float[] vector = new float[values.size()];
            for (int i = 0; i < vector.length; i++) {
                JsonNode value = values.get(i);
                if (!value.isNumber() || !Float.isFinite(value.floatValue())) {
                    throw new IllegalArgumentException("返回的向量包含非有限数值");
                }
                vector[i] = value.floatValue();
            }
            vectors[position] = vector;
        }
        return List.of(vectors);
    }

    private void logFailure(HttpResult response, String apiKey) {
        String detail = response.body() == null ? "" : response.body();
        if (apiKey != null && !apiKey.isEmpty()) {
            String quotedKey = new String(JsonStringEncoder.getInstance().quoteAsString(apiKey));
            detail = detail.replace(quotedKey, "[已隐藏]").replace(apiKey, "[已隐藏]");
        }
        detail = detail.replace('\r', ' ').replace('\n', ' ');
        int length = Math.min(detail.codePointCount(0, detail.length()), MAX_ERROR_LENGTH);
        LOGGER.warn("向量服务响应异常，HTTP {}，响应片段 {}",
                response.statusCode(), detail.substring(0, detail.offsetByCodePoints(0, length)));
    }

    private record ResolvedConfig(Config config, boolean envDefault) {
    }

    private record HttpResult(int statusCode, String body) {
    }
}
