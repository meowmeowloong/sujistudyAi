package com.sujistudy.asr;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.asr.AudioSlicer.Chunk;
import com.sujistudy.asr.AudioSlicer.Utterance;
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
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@Component
public class MagpieAsrProvider implements AsrProvider {
    private static final Logger LOG = LoggerFactory.getLogger(MagpieAsrProvider.class);
    private static final int MAX_SPEAKER_LENGTH = 32;

    private enum Endpoint {
        CHAT("/v1/chat/completions"),
        TRANSCRIPTIONS("/v1/audio/transcriptions");

        private final String path;

        Endpoint(String path) {
            this.path = path;
        }
    }

    private record EndpointKey(String baseUrl, String model) {}
    private record ModelEndpoint(EndpointKey key, Endpoint endpoint) {}
    private record Recognition(String text, JsonNode segments) {
        boolean hasSegments() {
            return segments.isArray() && !segments.isEmpty();
        }
    }
    private record FirstRecognition(Endpoint endpoint, Path file, Recognition response) {}

    public record ProbeEndpoint(int status, boolean hasText, boolean hasSegments, String error) {}
    public record ProbeResult(String model, ProbeEndpoint transcriptions, ProbeEndpoint chat) {}

    private final AudioSlicer audioSlicer;
    private final LlmConfigService configs;
    private final ModelEndpointSecurity endpointSecurity;
    private final Config defaultConfig;
    private volatile Endpoint defaultEndpoint;
    private final Duration requestTimeout;
    private final ExecutorService executor;
    private final ConcurrentHashMap<EndpointKey, Endpoint> endpoints = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ModelEndpoint, Boolean> responseShapes = new ConcurrentHashMap<>();
    private final ObjectMapper json = new ObjectMapper();

    public MagpieAsrProvider(AudioSlicer audioSlicer, String baseUrl, String apiKey, String model, int concurrency,
                             String mode, int timeoutSeconds) {
        this(audioSlicer, baseUrl, apiKey, model, concurrency, mode, timeoutSeconds, null, null);
    }

    public MagpieAsrProvider(AudioSlicer audioSlicer, String baseUrl, String apiKey, String model, int concurrency,
                             String mode, int timeoutSeconds, LlmConfigService configs) {
        this(audioSlicer, baseUrl, apiKey, model, concurrency, mode, timeoutSeconds, configs, null);
    }

    @Autowired
    public MagpieAsrProvider(AudioSlicer audioSlicer,
                             @Value("${SUJISTUDY_ASR_BASE_URL:}") String baseUrl,
                             @Value("${SUJISTUDY_ASR_API_KEY:}") String apiKey,
                             @Value("${SUJISTUDY_ASR_MODEL:}") String model,
                             @Value("${SUJISTUDY_ASR_CONCURRENCY:8}") int concurrency,
                             @Value("${SUJISTUDY_ASR_MODE:auto}") String mode,
                             @Value("${SUJISTUDY_ASR_TIMEOUT_SECONDS:300}") int timeoutSeconds,
                             LlmConfigService configs,
                             @Autowired(required = false) ModelEndpointSecurity endpointSecurity) {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("SUJISTUDY_ASR_TIMEOUT_SECONDS 必须大于 0");
        }
        this.audioSlicer = audioSlicer;
        this.configs = configs;
        this.endpointSecurity = endpointSecurity;
        this.defaultConfig = (baseUrl != null && !baseUrl.isBlank() && model != null && !model.isBlank())
                ? new Config(LlmConfigService.rootBaseUrl(baseUrl), model.strip(), apiKey == null ? "" : apiKey.strip())
                : null;
        this.requestTimeout = Duration.ofSeconds(timeoutSeconds);
        this.defaultEndpoint = switch (mode.strip().toLowerCase(Locale.ROOT)) {
            case "auto" -> null;
            case "chat" -> Endpoint.CHAT;
            case "transcriptions" -> Endpoint.TRANSCRIPTIONS;
            default -> throw new IllegalArgumentException("无效的 SUJISTUDY_ASR_MODE: " + mode);
        };
        this.executor = Executors.newFixedThreadPool(concurrency, task -> {
            Thread thread = new Thread(task, "magpie-asr");
            thread.setDaemon(true);
            return thread;
        });
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        executor.shutdown();
    }

    @Override
    public List<AsrSegment> transcribe(InputStream audio) {
        ResolvedConfig resolved = currentConfig();
        validateEndpoint(resolved);
        Config config = resolved.config();
        boolean custom = !resolved.envDefault();
        EndpointKey endpointKey = new EndpointKey(config.baseUrl(), config.model());
        Path workDir = null;
        List<Future<?>> pending = new ArrayList<>();
        // Workers release file handles before the caller removes the directory.
        Object fileLock = new Object();
        try {
            workDir = Files.createTempDirectory("sujistudy-asr-");
            Path source = workDir.resolve("source");
            Files.copy(audio, source);
            List<Chunk> chunks = audioSlicer.prepare(source, workDir).chunks();
            if (chunks.isEmpty()) {
                return List.of();
            }
            List<Utterance> utterances = chunks.stream().flatMap(chunk -> chunk.utterances().stream()).toList();

            Endpoint endpoint = custom ? endpoints.get(endpointKey) : defaultEndpoint;
            FirstRecognition first = null;
            if (endpoint == null) {
                Path chunkFile = chunks.get(0).file();
                Path chatFile = utterances.isEmpty() ? chunkFile : utterances.get(0).file();
                first = submit(pending, () -> detectEndpoint(config, chunkFile, chatFile, fileLock)).get();
                endpoint = first.endpoint();
                if (custom) {
                    endpoints.put(endpointKey, endpoint);
                } else {
                    defaultEndpoint = endpoint;
                }
            }

            if (endpoint == Endpoint.CHAT) {
                return submitUtterances(config, utterances, endpoint, first, fileLock, pending).get();
            }

            ModelEndpoint shapeKey = new ModelEndpoint(endpointKey, endpoint);
            Boolean knownHasSegments = responseShapes.get(shapeKey);
            List<SegmentResults> results = new ArrayList<>();
            if (Boolean.FALSE.equals(knownHasSegments)) {
                for (Chunk chunk : chunks) {
                    results.add(submitUtterances(config, chunk.utterances(), endpoint, null, fileLock, pending));
                }
            } else if (Boolean.TRUE.equals(knownHasSegments)) {
                results.addAll(transcribeChunks(config, chunks, endpoint, first, fileLock, pending));
            } else {
                Chunk firstChunk = chunks.get(0);
                Recognition firstResponse = submitRecognition(config, firstChunk.file(), endpoint, first, fileLock, pending).get();
                if (firstResponse.hasSegments()) {
                    results.add(() -> modelSegments(firstChunk, firstResponse));
                    if (chunks.size() > 1) {
                        results.addAll(transcribeChunks(config, chunks.subList(1, chunks.size()), endpoint, null, fileLock, pending));
                    }
                } else {
                    for (Chunk chunk : chunks) {
                        results.add(submitUtterances(config, chunk.utterances(), endpoint, null, fileLock, pending));
                    }
                }
            }
            List<AsrSegment> segments = new ArrayList<>();
            for (var result : results) {
                segments.addAll(result.get());
            }
            return segments;
        } catch (IOException e) {
            throw new IllegalStateException("ASR 音频准备失败: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ASR 转写中断", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IllegalStateException failure) {
                throw failure;
            }
            throw new IllegalStateException("ASR 转写失败", e.getCause());
        } finally {
            pending.forEach(task -> task.cancel(true));
            synchronized (fileLock) {
                deleteWorkDir(workDir);
            }
        }
    }

    private List<SegmentResults> transcribeChunks(Config config, List<Chunk> chunks, Endpoint endpoint,
                                                  FirstRecognition first, Object fileLock, List<Future<?>> pending) {
        List<Future<Recognition>> responses = new ArrayList<>();
        for (Chunk chunk : chunks) {
            responses.add(submitRecognition(config, chunk.file(), endpoint, first, fileLock, pending));
        }
        List<SegmentResults> results = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            Chunk chunk = chunks.get(i);
            Future<Recognition> responseFuture = responses.get(i);
            results.add(() -> {
                Recognition response = responseFuture.get();
                if (response.hasSegments()) {
                    return modelSegments(chunk, response);
                }
                return submitUtterances(config, chunk.utterances(), endpoint, null, fileLock, pending).get();
            });
        }
        return results;
    }

    private ResolvedConfig currentConfig() {
        if (configs != null) {
            Long userId = UserContext.current();
            if (userId != null) {
                var personal = configs.get(userId, ModelCapability.ASR);
                if (personal.isPresent()) {
                    return new ResolvedConfig(normalizeConfig(personal.get()), false);
                }
            }
            var system = configs.getSystem(ModelCapability.ASR);
            if (system.isPresent()) {
                return new ResolvedConfig(normalizeConfig(system.get()), false);
            }
        }
        if (defaultConfig != null) {
            return new ResolvedConfig(defaultConfig, true);
        }
        throw new IllegalStateException("尚未配置语音转写模型，请在「模型设置」中填写");
    }

    private OkHttpClient httpClientFor(String baseUrl, boolean enforceCloudPinning) {
        if (endpointSecurity == null) {
            return ModelEndpointSecurity.unpinnedClient(requestTimeout);
        }
        try {
            return endpointSecurity.httpClientFor(baseUrl, requestTimeout, enforceCloudPinning);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(exception.getMessage());
        }
    }

    private void validateEndpoint(ResolvedConfig resolved) {
        if (!resolved.envDefault() && endpointSecurity != null) {
            try {
                endpointSecurity.validate(resolved.config().baseUrl());
            } catch (IllegalArgumentException exception) {
                throw new IllegalStateException(exception.getMessage());
            }
        }
    }

    private record ResolvedConfig(Config config, boolean envDefault) {
    }

    private record HttpResult(int statusCode, String body) {
    }

    private static Config normalizeConfig(Config config) {
        return new Config(LlmConfigService.rootBaseUrl(config.baseUrl()), config.model(), config.apiKey());
    }

    private FirstRecognition detectEndpoint(Config config, Path chunkFile, Path chatFile, Object fileLock)
            throws IOException, InterruptedException {
        Endpoint preferred = config.model().startsWith("xiaomi/") ? Endpoint.CHAT : Endpoint.TRANSCRIPTIONS;
        try {
            return identify(config, preferred, preferred == Endpoint.CHAT ? chatFile : chunkFile, fileLock);
        } catch (HttpFailure e) {
            if (!e.unsupportedEndpoint()) {
                throw e;
            }
            Endpoint fallback = preferred == Endpoint.CHAT ? Endpoint.TRANSCRIPTIONS : Endpoint.CHAT;
            return identify(config, fallback, fallback == Endpoint.CHAT ? chatFile : chunkFile, fileLock);
        }
    }

    private FirstRecognition identify(Config config, Endpoint endpoint, Path file, Object fileLock)
            throws IOException, InterruptedException {
        return new FirstRecognition(endpoint, file, recognizeFile(config, file, endpoint, fileLock));
    }

    private Future<Recognition> submitRecognition(Config config, Path file, Endpoint endpoint, FirstRecognition first,
                                                  Object fileLock, List<Future<?>> pending) {
        if (first != null && first.endpoint() == endpoint && first.file().equals(file)) {
            return CompletableFuture.completedFuture(first.response());
        }
        return submit(pending, () -> recognizeFile(config, file, endpoint, fileLock));
    }

    private SegmentResults submitUtterances(Config config, List<Utterance> utterances, Endpoint endpoint,
                                            FirstRecognition first, Object fileLock, List<Future<?>> pending) {
        List<Future<Recognition>> responses = new ArrayList<>();
        for (Utterance utterance : utterances) {
            responses.add(submitRecognition(config, utterance.file(), endpoint, first, fileLock, pending));
        }
        return () -> utteranceSegments(utterances, responses);
    }

    private interface SegmentResults {
        List<AsrSegment> get() throws InterruptedException, ExecutionException;
    }

    private static List<AsrSegment> utteranceSegments(List<Utterance> utterances, List<Future<Recognition>> responses)
            throws InterruptedException, ExecutionException {
        List<AsrSegment> segments = new ArrayList<>();
        for (int i = 0; i < utterances.size(); i++) {
            String text = responses.get(i).get().text();
            if (!text.isEmpty()) {
                Utterance utterance = utterances.get(i);
                segments.add(new AsrSegment(utterance.startMs(), utterance.endMs(), text, null));
            }
        }
        return segments;
    }

    private <T> Future<T> submit(List<Future<?>> pending, Callable<T> task) {
        Future<T> future = executor.submit(task);
        pending.add(future);
        return future;
    }

    private Recognition recognizeFile(Config config, Path file, Endpoint endpoint, Object fileLock)
            throws IOException, InterruptedException {
        byte[] wav;
        synchronized (fileLock) {
            wav = Files.readAllBytes(file);
        }
        Request request = request(config, endpoint, wav);
        boolean enforceCloudPinning = config != defaultConfig;
        for (int attempt = 1; ; attempt++) {
            HttpResult response = null;
            try {
                response = send(config, enforceCloudPinning, request);
                int status = response.statusCode();
                if (successful(status)) {
                    return observe(config, endpoint, parse(endpoint, response.body()));
                }
                if (attempt == 3 || !(status == 429 || status >= 500 && status < 600)) {
                    throw new HttpFailure(response);
                }
            } catch (IOException e) {
                if (e instanceof InterruptedIOException && Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException();
                }
                if (attempt == 3) {
                    if (response != null) {
                        throw new IllegalStateException("ASR 响应无法解析");
                    }
                    throw new IllegalStateException(networkError(e));
                }
            }
            TimeUnit.MILLISECONDS.sleep(500L * attempt);
        }
    }

    private Request request(Config config, Endpoint endpoint, byte[] wav) throws IOException {
        Request.Builder builder;
        try {
            builder = new Request.Builder()
                    .url(config.baseUrl() + endpoint.path)
                    .header("Authorization", "Bearer " + config.apiKey());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("ASR 请求配置无效，请检查模型地址和 API Key");
        }
        if (endpoint == Endpoint.CHAT) {
            var audioPart = Map.of("type", "input_audio", "input_audio",
                    Map.of("data", Base64.getEncoder().encodeToString(wav), "format", "wav"));
            byte[] body = json.writeValueAsString(Map.of("model", config.model(), "messages",
                    List.of(Map.of("role", "user", "content", List.of(audioPart)))))
                    .getBytes(StandardCharsets.UTF_8);
            return builder.post(RequestBody.create(body, MediaType.get("application/json"))).build();
        }

        String boundary = UUID.randomUUID().toString();
        byte[] head = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
                + config.model() + "\r\n--" + boundary
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] multipart = ByteBuffer.allocate(head.length + wav.length + tail.length)
                .put(head).put(wav).put(tail).array();
        return builder.post(RequestBody.create(multipart, MediaType.get("multipart/form-data; boundary=" + boundary)))
                .build();
    }

    private HttpResult send(Config config, boolean enforceCloudPinning, Request request) throws IOException {
        OkHttpClient httpClient = httpClientFor(config.baseUrl(), enforceCloudPinning);
        try (Response response = httpClient.newCall(request).execute()) {
            String responseBody = response.body() == null ? "" : response.body().string();
            return new HttpResult(response.code(), responseBody);
        }
    }

    private Recognition parse(Endpoint endpoint, String body) throws IOException {
        JsonNode root = json.readTree(body);
        if (root == null || !root.isObject()) {
            throw new IOException("ASR 响应不是 JSON 对象");
        }
        String text = endpoint == Endpoint.CHAT ? chatText(root.at("/choices/0/message/content"))
                : text(root.path("text"));
        return new Recognition(text, root.path("segments"));
    }

    private Recognition observe(Config config, Endpoint endpoint, Recognition response) {
        var key = new ModelEndpoint(new EndpointKey(config.baseUrl(), config.model()), endpoint);
        responseShapes.computeIfAbsent(key, ignored -> {
            LOG.info("ASR endpoint={} hasSegments={}", endpoint.path, response.hasSegments());
            return response.hasSegments();
        });
        return response;
    }

    private static String chatText(JsonNode content) {
        if (!content.isArray()) {
            return text(content);
        }
        StringBuilder result = new StringBuilder();
        for (JsonNode part : content) {
            JsonNode value = part.path("text");
            if (value.isTextual()) {
                result.append(value.textValue());
            }
        }
        return result.toString().strip();
    }

    private static String text(JsonNode value) {
        return value.isTextual() ? value.textValue().strip() : "";
    }

    private static List<AsrSegment> modelSegments(Chunk chunk, Recognition response) {
        List<AsrSegment> segments = new ArrayList<>();
        for (JsonNode segment : response.segments()) {
            JsonNode startNode = segment.path("start");
            JsonNode endNode = segment.path("end");
            double start = startNode.asDouble(Double.NaN);
            double end = endNode.asDouble(Double.NaN);
            String text = text(segment.path("text"));
            if (!startNode.isNumber() || !endNode.isNumber() || !Double.isFinite(start) || !Double.isFinite(end)
                    || start < 0 || end <= start || end * 1000 >= Long.MAX_VALUE - chunk.startMs() || text.isEmpty()) {
                continue;
            }
            long startMs = Math.round(start * 1000);
            long endMs = Math.round(end * 1000);
            if (endMs > startMs) {
                String speaker = normalizeSpeaker(segment.path("speaker"));
                segments.add(new AsrSegment(chunk.startMs() + startMs, chunk.startMs() + endMs, text, speaker));
            }
        }
        return segments;
    }

    private static String normalizeSpeaker(JsonNode value) {
        if (!value.isTextual() && !value.isNumber()) {
            return null;
        }
        String speaker = value.asText().strip();
        if (speaker.isEmpty()) {
            return null;
        }
        if (speaker.codePointCount(0, speaker.length()) > MAX_SPEAKER_LENGTH) {
            return speaker.substring(0, speaker.offsetByCodePoints(0, MAX_SPEAKER_LENGTH));
        }
        return speaker;
    }

    public ProbeResult probe(String requestedModel, Path wavFile) throws IOException, InterruptedException {
        ResolvedConfig active = currentConfig();
        validateEndpoint(active);
        byte[] wav = Files.readAllBytes(wavFile);
        boolean enforceCloudPinning = !active.envDefault();
        Config config = new Config(active.config().baseUrl(), requestedModel, active.config().apiKey());
        return new ProbeResult(requestedModel, probe(config, enforceCloudPinning, Endpoint.TRANSCRIPTIONS, wav),
                probe(config, enforceCloudPinning, Endpoint.CHAT, wav));
    }

    private ProbeEndpoint probe(Config config, boolean enforceCloudPinning, Endpoint endpoint, byte[] wav)
            throws InterruptedException {
        int status = 0;
        try {
            HttpResult response = send(config, enforceCloudPinning, request(config, endpoint, wav));
            status = response.statusCode();
            if (successful(status)) {
                Recognition recognition = observe(config, endpoint, parse(endpoint, response.body()));
                return new ProbeEndpoint(status, !recognition.text().isEmpty(), recognition.hasSegments(), null);
            }
            return new ProbeEndpoint(status, false, false, httpError(status));
        } catch (IOException e) {
            if (e instanceof InterruptedIOException && Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            return new ProbeEndpoint(status, false, false, status == 0 ? networkError(e) : "ASR 响应无法解析");
        }
    }

    private static boolean successful(int status) {
        return status >= 200 && status < 300;
    }

    private static final class HttpFailure extends IllegalStateException {
        private final boolean unsupportedEndpoint;

        private HttpFailure(HttpResult response) {
            super(httpError(response.statusCode()));
            this.unsupportedEndpoint = unsupportedEndpoint(response.statusCode(), response.body());
        }

        private boolean unsupportedEndpoint() {
            return unsupportedEndpoint;
        }

        private static boolean unsupportedEndpoint(int status, String body) {
            if (status == 404 || status == 405) {
                return true;
            }
            if (status != 400 && status != 422) {
                return false;
            }
            String message = body.toLowerCase(Locale.ROOT);
            return message.contains("model does not exist") || message.contains("not supported")
                    || message.contains("does not support");
        }
    }

    private static String httpError(int status) {
        return "ASR 调用失败，HTTP " + status;
    }

    private static String networkError(IOException e) {
        boolean timeout = e instanceof SocketTimeoutException
                || (e instanceof InterruptedIOException && "timeout".equalsIgnoreCase(e.getMessage()));
        return timeout ? "ASR 请求超时" : "ASR 调用失败，请检查网络连接";
    }

    private static void deleteWorkDir(Path directory) {
        if (directory == null) {
            return;
        }
        try {
            List<Path> paths;
            try (var tree = Files.walk(directory)) {
                paths = tree.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            LOG.warn("无法清理 ASR 临时目录 {}", directory, e);
        }
    }
}
