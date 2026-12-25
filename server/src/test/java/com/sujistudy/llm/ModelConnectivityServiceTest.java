package com.sujistudy.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import okhttp3.Dns;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import javax.net.ssl.SSLSession;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ModelConnectivityServiceTest {
    private static final String CHAT_RESPONSE = """
            {"choices":[{"message":{"role":"assistant","content":"ok"}}]}
            """;
    private final LlmConfigService configs = mock(LlmConfigService.class);
    private final HttpClient client = mock(HttpClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final String fixtureKey = "fixture-" + UUID.randomUUID();
    private final ModelConnectivityService local = new ModelConnectivityService(configs, auth("local"), client);

    @Test
    void chatSendsShortMessageToNormalizedEndpoint() throws Exception {
        when(send()).thenReturn(response(200, CHAT_RESPONSE));

        var result = local.test(7L, ModelCapability.CHAT, " https://models.example/gateway/v1/ ", " model ", fixtureKey);

        assertTrue(result.ok());
        assertTrue(result.latencyMs() >= 0);
        var request = captured(1).get(0);
        assertEquals(URI.create("https://models.example/gateway/v1/chat/completions"), request.uri());
        assertEquals(Duration.ofSeconds(15), request.timeout().orElseThrow());
        assertEquals("POST", request.method());
        assertTrue(("Bearer " + fixtureKey).equals(request.headers().firstValue("Authorization").orElseThrow()));
        var body = json.readTree(requestBody(request));
        assertEquals("model", body.path("model").asText());
        assertEquals(8, body.path("max_tokens").asInt());
        assertEquals("user", body.at("/messages/0/role").asText());
        assertEquals("ping", body.at("/messages/0/content").asText());
        verifyNoInteractions(configs);
    }

    @Test
    void ocrSendsRealOnePixelPngAndCanReuseStoredKey() throws Exception {
        when(configs.get(7L, ModelCapability.OCR))
                .thenReturn(Optional.of(new LlmConfigService.Config("https://saved.example", "saved", fixtureKey)));
        when(send()).thenReturn(response(200, CHAT_RESPONSE));

        var result = local.test(7L, ModelCapability.OCR, "https://new.example", "vision", " ");

        assertTrue(result.ok());
        var request = captured(1).get(0);
        assertEquals("new.example", request.uri().getHost());
        assertTrue(("Bearer " + fixtureKey).equals(request.headers().firstValue("Authorization").orElseThrow()));
        var body = json.readTree(requestBody(request));
        assertEquals(16, body.path("max_tokens").asInt());
        String dataUri = body.at("/messages/0/content/1/image_url/url").asText();
        assertTrue(dataUri.startsWith("data:image/png;base64,"));
        var png = Base64.getDecoder().decode(dataUri.substring(dataUri.indexOf(',') + 1));
        var image = ImageIO.read(new ByteArrayInputStream(png));
        assertEquals(1, image.getWidth());
        assertEquals(1, image.getHeight());
    }

    @Test
    void asrTriesMultipartFirstAndFallsBackToChatAudio() throws Exception {
        when(send()).thenReturn(response(404, "{}"), response(200, CHAT_RESPONSE));

        var result = local.test(7L, ModelCapability.ASR, "https://models.example", "whisper", fixtureKey);

        assertTrue(result.ok());
        assertTrue(result.message().contains("/v1/chat/completions"));
        var requests = captured(2);
        assertEquals("/v1/audio/transcriptions", requests.get(0).uri().getPath());
        assertTrue(requests.get(0).headers().firstValue("Content-Type").orElseThrow()
                .startsWith("multipart/form-data; boundary="));
        byte[] multipart = requestBody(requests.get(0));
        String parts = new String(multipart, StandardCharsets.ISO_8859_1);
        assertTrue(parts.contains("name=\"model\"\r\n\r\nwhisper"));
        assertTrue(parts.contains("name=\"file\"; filename=\"probe.wav\""));
        int wavStart = parts.indexOf("RIFF");
        assertTrue(wavStart > 0);
        assertWav(ByteBuffer.wrap(multipart, wavStart, 6444).slice().array(), wavStart);

        var chat = json.readTree(requestBody(requests.get(1)));
        assertEquals("input_audio", chat.at("/messages/0/content/0/type").asText());
        byte[] embedded = Base64.getDecoder().decode(chat.at("/messages/0/content/0/input_audio/data").asText());
        assertEquals(6444, embedded.length);
        assertWav(embedded, 0);
    }

    @Test
    void asrPrefersChatForXiaomiAndAcceptsEmptyTextFromMultipartSilence() throws Exception {
        when(send()).thenReturn(response(200, "{}"), response(200, "{\"text\":\"\"}"));

        var result = local.test(7L, ModelCapability.ASR, "http://models.example/v1", "xiaomi/asr", fixtureKey);

        assertTrue(result.ok());
        assertTrue(result.message().contains("/v1/audio/transcriptions"));
        var requests = captured(2);
        assertEquals("/v1/chat/completions", requests.get(0).uri().getPath());
        assertEquals("/v1/audio/transcriptions", requests.get(1).uri().getPath());
    }

    @ParameterizedTest
    @EnumSource(ModelCapability.class)
    void upstreamErrorsDoNotEchoBodyOrKey(ModelCapability capability) throws Exception {
        when(send()).thenReturn(response(401, "{\"error\":{\"message\":\"" + fixtureKey + "\"}}"));

        var result = local.test(7L, capability, "https://models.example", "model", fixtureKey);

        assertFalse(result.ok());
        assertTrue(result.message().contains("HTTP 401"));
        assertFalse(result.message().contains(fixtureKey));
    }

    @Test
    void unreadableBodiesAndTimeoutsReturnSafeResults() throws Exception {
        when(send()).thenReturn(response(200, fixtureKey)).thenThrow(new HttpTimeoutException(fixtureKey));

        var malformed = local.test(7L, ModelCapability.CHAT, "https://models.example", "model", fixtureKey);
        var timeout = local.test(7L, ModelCapability.CHAT, "https://models.example", "model", fixtureKey);

        assertFalse(malformed.ok());
        assertTrue(malformed.message().contains("响应格式"));
        assertFalse(timeout.ok());
        assertTrue(timeout.message().contains("超时"));
        assertFalse(timeout.message().contains(fixtureKey));
    }

    @Test
    void rejectsMissingKeyAndInvalidParametersBeforeSending() {
        when(configs.get(7L, ModelCapability.ASR)).thenReturn(Optional.empty());

        var missingKey = assertThrows(IllegalArgumentException.class,
                () -> local.test(7L, ModelCapability.ASR, "http://models.example", "model", " "));
        assertEquals("首次测试必须提供 API Key", missingKey.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> local.test(7L, ModelCapability.CHAT, "file:///secret", "model", fixtureKey));
        assertThrows(IllegalArgumentException.class,
                () -> local.test(7L, ModelCapability.CHAT, "https://models.example", " ", fixtureKey));
        var invalidKey = assertThrows(IllegalArgumentException.class,
                () -> local.test(7L, ModelCapability.CHAT, "https://models.example", "model", fixtureKey + "\ninvalid"));
        assertFalse(invalidKey.getMessage().contains(fixtureKey));
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "127.0.0.1", "10.0.0.1", "172.31.1.1", "192.168.2.1",
            "169.254.169.254", "100.64.0.1", "192.0.2.17", "[::]", "[::1]", "[fc00::1]", "[fe80::1]",
            "[::ffff:127.0.0.1]"})
    void cloudBlocksReservedAddresses(String address) {
        var cloud = new ModelConnectivityService(configs, auth("cloud"), client);

        assertThrows(IllegalArgumentException.class,
                () -> cloud.test(7L, ModelCapability.CHAT, "http://" + address, "model", fixtureKey));

        verifyNoInteractions(client);
    }

    @Test
    void cloudBlocksMixedOrUnresolvedDnsAnswers() throws Exception {
        var resolver = mock(Dns.class);
        when(resolver.lookup("mixed.example")).thenReturn(List.of(
                InetAddress.getByAddress(new byte[]{8, 8, 8, 8}),
                InetAddress.getByAddress(new byte[]{127, 0, 0, 1})));
        when(resolver.lookup("missing.example")).thenThrow(new UnknownHostException());
        var cloud = new ModelConnectivityService(configs, auth("cloud"), client, resolver);

        assertThrows(IllegalArgumentException.class,
                () -> cloud.test(7L, ModelCapability.CHAT, "https://mixed.example", "model", fixtureKey));
        var unresolved = assertThrows(IllegalArgumentException.class,
                () -> cloud.test(7L, ModelCapability.CHAT, "https://missing.example", "model", fixtureKey));
        assertTrue(unresolved.getMessage().contains("无法解析"));
        verifyNoInteractions(client);
    }

    @Test
    void cloudResolvesOnceAcrossAsrAttempts() throws Exception {
        var resolver = mock(Dns.class);
        when(resolver.lookup("models.example")).thenReturn(List.of(InetAddress.getByAddress(new byte[]{8, 8, 8, 8})));
        when(send()).thenReturn(response(404, "{}"), response(200, CHAT_RESPONSE));
        var cloud = new ModelConnectivityService(configs, auth("cloud"), client, resolver);

        assertTrue(cloud.test(7L, ModelCapability.ASR, "https://models.example", "model", fixtureKey).ok());

        verify(resolver).lookup("models.example");
        assertEquals(2, captured(2).size());
    }

    @Test
    void localAllowsLoopbackAndReportsRedirectAsFailure() throws Exception {
        when(send()).thenReturn(response(200, CHAT_RESPONSE), response(302, "{}"));

        assertTrue(local.test(7L, ModelCapability.CHAT, "http://127.0.0.1:3425", "model", fixtureKey).ok());
        var redirect = local.test(7L, ModelCapability.CHAT, "http://127.0.0.1:3425", "model", fixtureKey);

        assertFalse(redirect.ok());
        assertTrue(redirect.message().contains("重定向"));
        assertEquals("127.0.0.1", captured(2).get(1).uri().getHost());
    }

    @Test
    void embeddingProbesEmbeddingsEndpointAndReportsDimension() throws Exception {
        when(send()).thenReturn(
                response(200, "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3,0.4]}]}"),
                response(200, "{\"data\":[{\"index\":0,\"embedding\":[]}]}"));

        var ok = local.test(7L, ModelCapability.EMBEDDING, "https://models.example/v1", "bge-m3", fixtureKey);
        var empty = local.test(7L, ModelCapability.EMBEDDING, "https://models.example", "bge-m3", fixtureKey);

        assertTrue(ok.ok());
        assertEquals("连接成功（/v1/embeddings，维度 4）", ok.message());
        assertFalse(empty.ok());
        assertTrue(empty.message().contains("响应格式"));

        var req = captured(2).get(0);
        assertEquals(URI.create("https://models.example/v1/embeddings"), req.uri());
        var body = json.readTree(requestBody(req));
        assertEquals("bge-m3", body.path("model").asText());
        assertEquals("ping", body.at("/input/0").asText());
    }

    @Test
    void testSystemReusesStoredSystemKeyAndRespectsDynamicDeployMode() throws Exception {
        var dynamicAuth = auth("local");
        var dynamicService = new ModelConnectivityService(configs, dynamicAuth, client);
        when(configs.getSystem(ModelCapability.EMBEDDING))
                .thenReturn(Optional.of(new LlmConfigService.Config("https://models.example", "bge-m3", fixtureKey)));
        when(send()).thenReturn(response(200, "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2]}]}"));

        var res = dynamicService.testSystem(ModelCapability.EMBEDDING, "http://127.0.0.1:3425", "bge-m3", "");
        assertTrue(res.ok());
        assertEquals("连接成功（/v1/embeddings，维度 2）", res.message());

        var cloudSettings = new com.sujistudy.entity.SystemSettings();
        cloudSettings.setId(1);
        cloudSettings.setInitialized(true);
        cloudSettings.setDeployMode("cloud");
        cloudSettings.setRegistrationMode("jlu-email");
        cloudSettings.setAllowedEmailDomains("jlu.edu.cn");
        cloudSettings.setDefaultDailyQuota(20);
        dynamicAuth.apply(cloudSettings);

        assertThrows(IllegalArgumentException.class,
                () -> dynamicService.testSystem(ModelCapability.EMBEDDING, "http://127.0.0.1:3425", "bge-m3", ""));
    }

    @Test
    void cloudAllowsExplicitAllowlistedHostWhileBlockingOthers() throws Exception {
        var resolver = mock(Dns.class);
        when(resolver.lookup("sidecar.internal")).thenReturn(List.of(InetAddress.getByAddress(new byte[]{10, 0, 0, 8})));
        when(resolver.lookup("metadata.internal")).thenReturn(List.of(InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})));
        var security = new ModelEndpointSecurity(auth("cloud"), "sidecar.internal", resolver);

        assertEquals(1, security.validateAndResolve("http://sidecar.internal:3425").size());
        assertThrows(IllegalArgumentException.class, () -> security.validate("http://metadata.internal"));
    }

    @Test
    void listModelsFetchesDeduplicatesAndSortsFromV1Models() throws Exception {
        when(send()).thenReturn(response(200, """
                {"data":[{"id":"gpt-4o"},{"id":"deepseek-chat"},{"id":"gpt-4o"},{"id":" "}]}
                """));

        var result = local.listModels(7L, "https://models.example/v1/", fixtureKey, null);

        assertTrue(result.ok());
        assertEquals(List.of("deepseek-chat", "gpt-4o"), result.models());
        var req = captured(1).get(0);
        assertEquals("GET", req.method());
        assertEquals(URI.create("https://models.example/v1/models"), req.uri());
        assertEquals("Bearer " + fixtureKey, req.headers().firstValue("Authorization").orElseThrow());
    }

    @Test
    void listModelsFallsBackToPlainModelsAndReusesStoredKey() throws Exception {
        when(configs.get(7L, ModelCapability.CHAT))
                .thenReturn(Optional.of(new LlmConfigService.Config("https://saved.example", "saved", fixtureKey)));
        when(send()).thenReturn(response(404, "{}"), response(200, """
                {"data":[{"id":"b-model"},{"id":"a-model"}]}
                """));

        var result = local.listModels(7L, "https://models.example", " ", "chat");

        assertTrue(result.ok());
        assertEquals(List.of("a-model", "b-model"), result.models());
        var requests = captured(2);
        assertEquals(URI.create("https://models.example/v1/models"), requests.get(0).uri());
        assertEquals(URI.create("https://models.example/models"), requests.get(1).uri());
    }

    @Test
    void listModelsHandlesPayloadsLargerThanDefaultProbeLimit() throws Exception {
        String padding = "x".repeat(70 * 1024);
        String body = "{\"data\":[{\"id\":\"magpie/model-b\",\"meta\":\"" + padding
                + "\"},{\"id\":\"magpie/model-a\"}]}";
        when(send()).thenReturn(response(200, body));

        var result = local.listModels(7L, "http://127.0.0.1:3425/v1", fixtureKey, null);

        assertTrue(result.ok());
        assertEquals(List.of("magpie/model-a", "magpie/model-b"), result.models());
    }

    @Test
    void listModelsBlocksSsrfInCloudMode() {
        var cloud = new ModelConnectivityService(configs, auth("cloud"), client);

        assertThrows(IllegalArgumentException.class,
                () -> cloud.listModels(7L, "http://127.0.0.1:3425", fixtureKey, null));

        verifyNoInteractions(client);
    }

    private static AuthConfigService auth(String mode) {
        return new AuthConfigService(mode, "open", "jlu.edu.cn", "on");
    }

    private HttpResponse<byte[]> send() throws IOException, InterruptedException {
        return client.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any());
    }

    private List<HttpRequest> captured(int count) throws IOException, InterruptedException {
        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client, times(count)).send(captor.capture(), ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any());
        return captor.getAllValues();
    }

    private static HttpResponse<byte[]> response(int status, String body) {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        return new HttpResponse<>() {
            @Override
            public int statusCode() {
                return status;
            }

            @Override
            public HttpRequest request() {
                return null;
            }

            @Override
            public Optional<HttpResponse<byte[]>> previousResponse() {
                return Optional.empty();
            }

            @Override
            public HttpHeaders headers() {
                return HttpHeaders.of(Map.of(), (name, value) -> true);
            }

            @Override
            public byte[] body() {
                return payload;
            }

            @Override
            public Optional<SSLSession> sslSession() {
                return Optional.empty();
            }

            @Override
            public URI uri() {
                return null;
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
    }

    private static byte[] requestBody(HttpRequest request) throws Exception {
        var result = new CompletableFuture<byte[]>();
        var bytes = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer buffer) {
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }

            @Override
            public void onError(Throwable error) {
                result.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                result.complete(bytes.toByteArray());
            }
        });
        return result.get();
    }

    private static void assertWav(byte[] bytes, int offset) {
        ByteBuffer wav = ByteBuffer.wrap(bytes, offset, 6444).slice().order(ByteOrder.LITTLE_ENDIAN);
        assertEquals("RIFF", new String(bytes, offset, 4, StandardCharsets.US_ASCII));
        assertEquals("WAVE", new String(bytes, offset + 8, 4, StandardCharsets.US_ASCII));
        assertEquals(1, wav.getShort(22));
        assertEquals(16_000, wav.getInt(24));
        assertEquals(16, wav.getShort(34));
        assertEquals(6400, wav.getInt(40));
        assertEquals(0, wav.getShort(44));
        assertEquals(0, wav.getShort(6442));
    }
}
