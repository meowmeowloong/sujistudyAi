package com.sujistudy.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Service
public class ModelConnectivityService {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final int MAX_MODELS_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final String PIXEL_IMAGE = "data:image/png;base64,"
            + "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAADUlEQVR4AQECAP3/AAAAAgABfgUN0gAAAABJRU5ErkJggg==";
    private static final byte[] SILENT_WAV = silentWav();

    private final LlmConfigService configs;
    private final ModelEndpointSecurity endpointSecurity;
    private final ProbeClient client;
    private final ObjectMapper json = new ObjectMapper();

    public ModelConnectivityService(LlmConfigService configs, AuthConfigService authConfig) {
        this(configs, authConfig, new ModelEndpointSecurity(authConfig));
    }

    @Autowired
    public ModelConnectivityService(LlmConfigService configs, AuthConfigService authConfig,
                                    @Autowired(required = false) ModelEndpointSecurity endpointSecurity) {
        this(configs, endpointSecurity != null ? endpointSecurity : new ModelEndpointSecurity(authConfig),
                productionClient());
    }

    ModelConnectivityService(LlmConfigService configs, AuthConfigService authConfig, HttpClient client) {
        this(configs, authConfig, client, Dns.SYSTEM);
    }

    ModelConnectivityService(LlmConfigService configs, AuthConfigService authConfig, HttpClient client, Dns resolver) {
        this(configs, new ModelEndpointSecurity(authConfig, "", resolver), (uri, apiKey, payload, addresses, maxBytes) -> {
            var builder = HttpRequest.newBuilder(uri)
                    .timeout(TIMEOUT)
                    .header("Authorization", "Bearer " + apiKey);
            if (payload == null) {
                builder.GET();
            } else {
                builder.header("Content-Type", payload.contentType())
                        .POST(HttpRequest.BodyPublishers.ofByteArray(payload.body()));
            }
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new ProbeResponse(response.statusCode(), response.body());
        });
    }

    private ModelConnectivityService(LlmConfigService configs, ModelEndpointSecurity endpointSecurity,
                                     ProbeClient client) {
        this.configs = configs;
        this.endpointSecurity = endpointSecurity;
        this.client = client;
    }

    public ConnectivityResult test(Long userId, ModelCapability capability, String baseUrl, String model,
                                   String apiKey) {
        return runTest(capability, baseUrl, model, apiKey, () -> configs.get(userId, capability));
    }

    public ConnectivityResult testSystem(ModelCapability capability, String baseUrl, String model, String apiKey) {
        return runTest(capability, baseUrl, model, apiKey, () -> configs.getSystem(capability));
    }

    public ModelsResult listModels(Long userId, String baseUrl, String apiKey, String capability) {
        String root = LlmConfigService.rootBaseUrl(LlmConfigService.validateBaseUrl(baseUrl));
        Supplier<Optional<LlmConfigService.Config>> storedSupplier = (capability != null && !capability.isBlank())
                ? () -> configs.get(userId, ModelCapability.from(capability))
                : Optional::empty;
        String key = resolveKey(apiKey, storedSupplier);
        List<InetAddress> addresses = endpointSecurity.validateAndResolve(root);

        try {
            ModelsResult v1Result = fetchModels(root + "/v1/models", key, addresses);
            if (v1Result.ok()) {
                return v1Result;
            }
            ModelsResult plainResult = fetchModels(root + "/models", key, addresses);
            return plainResult.ok() ? plainResult : v1Result;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return new ModelsResult(false, List.of(), "获取模型列表已中断");
        }
    }

    private ModelsResult fetchModels(String url, String key, List<InetAddress> addresses) throws InterruptedException {
        try {
            ProbeResponse response = client.send(URI.create(url), key, null, addresses, MAX_MODELS_RESPONSE_BYTES);
            if (response.status() != 200) {
                return new ModelsResult(false, List.of(), describeError(response));
            }
            if (response.body() != null && response.body().length > MAX_MODELS_RESPONSE_BYTES) {
                return new ModelsResult(false, List.of(), "模型列表响应过大（超过 2 MB）");
            }
            JsonNode body = parse(response.body(), MAX_MODELS_RESPONSE_BYTES);
            JsonNode data = body.path("data");
            if (!data.isArray()) {
                return new ModelsResult(false, List.of(), "模型服务返回的响应格式不符合模型列表要求");
            }
            Set<String> ids = new LinkedHashSet<>();
            for (JsonNode item : data) {
                String id = item.path("id").asText("").strip();
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            }
            List<String> sorted = ids.stream().sorted().toList();
            return new ModelsResult(true, sorted, "获取成功（共 " + sorted.size() + " 个模型）");
        } catch (HttpTimeoutException | InterruptedIOException exception) {
            return new ModelsResult(false, List.of(), "获取模型列表超时（15 秒）");
        } catch (IOException | IllegalArgumentException exception) {
            return new ModelsResult(false, List.of(), "连接模型服务失败，请检查模型地址与网络");
        }
    }

    private ConnectivityResult runTest(ModelCapability capability, String baseUrl, String model, String apiKey,
                                       Supplier<Optional<LlmConfigService.Config>> storedSupplier) {
        String root = LlmConfigService.rootBaseUrl(LlmConfigService.validateBaseUrl(baseUrl));
        String modelName = LlmConfigService.validateModel(model);
        String key = resolveKey(apiKey, storedSupplier);
        long started = System.nanoTime();
        List<InetAddress> addresses = endpointSecurity.validateAndResolve(root);

        try {
            if (capability == ModelCapability.EMBEDDING) {
                var result = probe(root, modelName, key, capability, Endpoint.EMBEDDINGS, addresses);
                return result(started, result);
            }
            if (capability != ModelCapability.ASR) {
                var result = probe(root, modelName, key, capability, Endpoint.CHAT, addresses);
                return result(started, result);
            }
            Endpoint first = modelName.toLowerCase(Locale.ROOT).startsWith("xiaomi/")
                    ? Endpoint.CHAT : Endpoint.TRANSCRIPTIONS;
            Endpoint second = first == Endpoint.CHAT ? Endpoint.TRANSCRIPTIONS : Endpoint.CHAT;
            var preferred = probe(root, modelName, key, capability, first, addresses);
            if (preferred.ok()) {
                return result(started, preferred);
            }
            var alternate = probe(root, modelName, key, capability, second, addresses);
            if (alternate.ok()) {
                return result(started, alternate);
            }
            return result(started, new ProbeOutcome(false,
                    first.path + "：" + preferred.message() + "；" + second.path + "：" + alternate.message()));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return result(started, new ProbeOutcome(false, "连接测试已中断"));
        }
    }

    private static String resolveKey(String apiKey, Supplier<Optional<LlmConfigService.Config>> storedSupplier) {
        String key = apiKey == null ? "" : apiKey.strip();
        if (key.isEmpty()) {
            try {
                key = storedSupplier.get().map(LlmConfigService.Config::apiKey).orElse("");
            } catch (IllegalStateException exception) {
                throw new IllegalArgumentException("已保存的 API Key 无法解密，请重新填写");
            }
        }
        if (key.isBlank()) {
            throw new IllegalArgumentException("首次测试必须提供 API Key");
        }
        if (key.chars().anyMatch(value -> value < 0x20 || value > 0x7e)) {
            throw new IllegalArgumentException("API Key 含不支持的字符");
        }
        return key;
    }

    private ProbeOutcome probe(String root, String model, String key, ModelCapability capability, Endpoint endpoint,
                               List<InetAddress> addresses) throws InterruptedException {
        try {
            ProbePayload payload = switch (endpoint) {
                case TRANSCRIPTIONS -> multipart(model);
                case EMBEDDINGS -> embeddingPayload(model);
                case CHAT -> chatPayload(capability, model);
            };
            ProbeResponse response = client.send(URI.create(root + endpoint.path), key, payload, addresses,
                    MAX_RESPONSE_BYTES);
            if (response.status() != 200) {
                return new ProbeOutcome(false, describeError(response));
            }
            JsonNode body = parse(response.body());
            if (endpoint == Endpoint.EMBEDDINGS) {
                JsonNode vector = body.at("/data/0/embedding");
                return vector.isArray() && !vector.isEmpty()
                        ? new ProbeOutcome(true, "连接成功（/v1/embeddings，维度 " + vector.size() + "）")
                        : new ProbeOutcome(false, "模型服务返回的响应格式不符合该能力要求");
            }
            boolean valid = endpoint == Endpoint.TRANSCRIPTIONS
                    ? body.path("text").isTextual() || body.path("segments").isArray()
                    : body.at("/choices/0/message").isObject();
            return valid ? new ProbeOutcome(true, "连接成功（" + endpoint.path + "）")
                    : new ProbeOutcome(false, "模型服务返回的响应格式不符合该能力要求");
        } catch (HttpTimeoutException | InterruptedIOException exception) {
            return new ProbeOutcome(false, "连接测试超时（15 秒）");
        } catch (IOException | IllegalArgumentException exception) {
            return new ProbeOutcome(false, "连接模型服务失败，请检查模型地址与网络");
        }
    }

    private static ConnectivityResult result(long started, ProbeOutcome result) {
        return new ConnectivityResult(result.ok(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                result.message());
    }

    private ProbePayload embeddingPayload(String model) throws IOException {
        return new ProbePayload("application/json",
                json.writeValueAsBytes(Map.of("model", model, "input", List.of("ping"))));
    }

    private ProbePayload chatPayload(ModelCapability capability, String model) throws IOException {
        Object content = switch (capability) {
            case CHAT -> "ping";
            case OCR -> List.of(Map.of("type", "text", "text", "识别图片。"),
                    Map.of("type", "image_url", "image_url", Map.of("url", PIXEL_IMAGE)));
            case ASR -> List.of(Map.of("type", "input_audio", "input_audio",
                    Map.of("format", "wav", "data", Base64.getEncoder().encodeToString(SILENT_WAV))));
            case EMBEDDING -> throw new IllegalStateException("嵌入探测不走对话负载");
        };
        var messages = List.of(Map.of("role", "user", "content", content));
        return new ProbePayload("application/json", json.writeValueAsBytes(Map.of("model", model,
                "max_tokens", capability == ModelCapability.CHAT ? 8 : 16, "messages", messages)));
    }

    private static ProbePayload multipart(String model) {
        String boundary = UUID.randomUUID().toString();
        byte[] head = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
                + model + "\r\n--" + boundary
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"probe.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] body = ByteBuffer.allocate(head.length + SILENT_WAV.length + tail.length)
                .put(head).put(SILENT_WAV).put(tail).array();
        return new ProbePayload("multipart/form-data; boundary=" + boundary, body);
    }

    private static byte[] silentWav() {
        int sampleRate = 16_000;
        short channels = 1;
        short bitsPerSample = 16;
        short bytesPerFrame = (short) (channels * bitsPerSample / Byte.SIZE);
        int samplesBytes = sampleRate / 5 * bytesPerFrame;
        return ByteBuffer.allocate(44 + samplesBytes).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + samplesBytes)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort(channels).putInt(sampleRate).putInt(sampleRate * bytesPerFrame)
                .putShort(bytesPerFrame).putShort(bitsPerSample)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(samplesBytes).array();
    }

    private String describeError(ProbeResponse response) {
        int status = response.status();
        String reason = switch (status) {
            case 401, 403 -> "模型服务拒绝授权，请检查 API Key 与访问权限";
            case 404 -> "模型或接口不存在，请检查模型名称与接口地址";
            case 429 -> "模型服务请求过多，请稍后重试";
            default -> status >= 300 && status < 400 ? "模型地址返回重定向，请填写最终接口地址"
                    : status >= 500 ? "模型服务暂时不可用" : "模型服务拒绝请求";
        };
        // 仅输出由固定错误码映射出的摘要，避免上游内容回显请求凭据。
        String detail = switch (parse(response.body()).path("error").path("code").asText()) {
            case "model_not_found" -> "模型不存在或当前账号无权访问";
            case "invalid_api_key" -> "模型服务报告 API Key 无效";
            case "unsupported_value", "unsupported_content_type" -> "模型服务不支持该探测请求的内容格式";
            default -> "";
        };
        return reason + "（HTTP " + status + "）" + (detail.isEmpty() ? "" : "，" + detail);
    }

    private JsonNode parse(byte[] body) {
        return parse(body, MAX_RESPONSE_BYTES);
    }

    private JsonNode parse(byte[] body, int maxBytes) {
        if (body != null && body.length <= maxBytes) {
            try {
                JsonNode parsed = json.readTree(body);
                if (parsed != null) {
                    return parsed;
                }
            } catch (IOException ignored) {
                // 错误信息可能包含上游响应内容。
            }
        }
        return json.missingNode();
    }

    private static ProbeClient productionClient() {
        return (uri, apiKey, payload, addresses, maxBytes) -> {
            var builder = new Request.Builder()
                    .url(uri.toString())
                    .header("Authorization", "Bearer " + apiKey);
            if (payload == null) {
                builder.get();
            } else {
                builder.post(RequestBody.create(payload.body(), MediaType.get(payload.contentType())));
            }
            var request = builder.build();
            // 云端连接只使用已校验的地址，URL 主机名仍用于 Host、SNI 与证书校验。
            var client = ModelEndpointSecurity.pinnedClient(uri.toString(), TIMEOUT, addresses);
            try (var response = client.newCall(request).execute()) {
                byte[] body = response.body() == null ? new byte[0]
                        : response.body().byteStream().readNBytes(maxBytes + 1);
                return new ProbeResponse(response.code(), body);
            }
        };
    }

    private enum Endpoint {
        CHAT("/v1/chat/completions"),
        TRANSCRIPTIONS("/v1/audio/transcriptions"),
        EMBEDDINGS("/v1/embeddings");

        private final String path;

        Endpoint(String path) {
            this.path = path;
        }
    }

    @FunctionalInterface
    private interface ProbeClient {
        ProbeResponse send(URI uri, String apiKey, ProbePayload payload, List<InetAddress> addresses, int maxBytes)
                throws IOException, InterruptedException;
    }

    private record ProbePayload(String contentType, byte[] body) {
    }

    private record ProbeResponse(int status, byte[] body) {
    }

    private record ProbeOutcome(boolean ok, String message) {
    }

    public record ConnectivityResult(boolean ok, long latencyMs, String message) {
    }

    public record ModelsResult(boolean ok, List<String> models, String message) {
    }
}
