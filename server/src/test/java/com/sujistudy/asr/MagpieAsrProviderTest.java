package com.sujistudy.asr;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.UserContext;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.LlmConfigService.Config;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.llm.ModelEndpointSecurity;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import okhttp3.Dns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MagpieAsrProviderTest {
    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger transcriptionRequests = new AtomicInteger();
    private final AtomicInteger chunkRequests = new AtomicInteger();
    private final ObjectMapper json = new ObjectMapper();
    private boolean failFirstRequest;
    private boolean blankSecondUtterance;
    private int transcriptionStatus = 200;
    private String transcriptionBody = "{\"text\":\" transcript \"}";

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var body = json.readTree(exchange.getRequestBody());
                var content = body.at("/messages/0/content");
                var audio = content.path(0).path("input_audio");
                boolean valid = content.size() == 1 && "input_audio".equals(content.path(0).path("type").asText())
                        && "wav".equals(audio.path("format").asText())
                        && "Bearer test-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        && "test-model".equals(body.path("model").asText());
                int count = requests.incrementAndGet();
                int status = valid ? (count == 1 && failFirstRequest ? 500 : 200) : 400;
                String data = audio.path("data").asText();
                String result = switch (data) {
                    case "AQ==" -> "\" first \"";
                    case "Ag==" -> blankSecondUtterance ? "\"  \"" : "[{\"text\":\"sec\"},{\"text\":\"ond\"}]";
                    case "Aw==" -> "\"third\"";
                    case "BA==" -> "\"fourth\"";
                    default -> "null";
                };
                byte[] response = ("{\"choices\":[{\"message\":{\"content\":" + result + "}}]}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.createContext("/v1/audio/transcriptions", exchange -> {
            try (exchange) {
                transcriptionRequests.incrementAndGet();
                byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
                String body = new String(bodyBytes, StandardCharsets.UTF_8);
                String rawBody = new String(bodyBytes, StandardCharsets.ISO_8859_1);
                if (rawBody.indexOf('\u0005') >= 0 || rawBody.indexOf('\u0006') >= 0) {
                    chunkRequests.incrementAndGet();
                }
                boolean valid = exchange.getRequestHeaders().getFirst("Content-Type").startsWith("multipart/form-data; boundary=")
                        && "Bearer test-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        && body.contains("name=\"model\"\r\n\r\ntest-model")
                        && body.contains("name=\"file\"; filename=\"audio.wav\"")
                        && body.contains("Content-Type: audio/wav");
                byte[] response = transcriptionBody.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(valid ? transcriptionStatus : 400, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void returnsTextAndTimestampsInUtteranceOrder() {
        assertEquals(expectedSegments(), transcribe());
        assertEquals(4, requests.get());
    }

    @Test
    void skipsBlankContent() {
        blankSecondUtterance = true;
        var expected = expectedSegments();
        assertEquals(List.of(expected.get(0), expected.get(2), expected.get(3)), transcribe());
    }

    @Test
    void retriesHttp500() {
        failFirstRequest = true;
        assertEquals(expectedSegments(), transcribe());
        assertEquals(5, requests.get());
    }

    @Test
    void usesModelTimestampsWithChunkOffsetsAndSkipsUtterances() {
        transcriptionBody = """
                {"text":"ignored","segments":[
                  {"start":0.125,"end":0.875,"text":" timed ","speaker":"S1"},
                  {"start":1,"end":1.5,"text":"numeric speaker","speaker":1},
                  {"start":1.5,"end":1.75,"text":"unknown speaker"},
                  {"start":-1,"end":1,"text":"invalid"},
                  {"start":0,"end":1,"text":" "},
                  {"end":1,"text":"missing start"}]}
                """;
        var provider = provider("auto");
        try {
            assertEquals(List.of(new AsrSegment(125, 875, "timed", "S1"),
                    new AsrSegment(1000, 1500, "numeric speaker", "1"),
                    new AsrSegment(1500, 1750, "unknown speaker", null),
                    new AsrSegment(2125, 2875, "timed", "S1"),
                    new AsrSegment(3000, 3500, "numeric speaker", "1"),
                    new AsrSegment(3500, 3750, "unknown speaker", null)), transcribe(provider));
            assertEquals(2, transcriptionRequests.get());
            assertEquals(0, requests.get());
        } finally {
            provider.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            '"  S1  "', S1
            7, 7
            true,
            '{"id":1}',
            '["S1"]',
            '""',
            '"  "',
            '"abcdefghijklmnopqrstuvwxyz1234567"', abcdefghijklmnopqrstuvwxyz123456
            '"abcdefghijklmnopqrstuvwxyz12345𠮷7"', abcdefghijklmnopqrstuvwxyz12345𠮷
            null,
            ,
            """)
    void normalizesSpeakersInModelSegments(String speakerJson, String expectedSpeaker) {
        String speakerField = speakerJson == null ? "" : ",\"speaker\":" + speakerJson;
        transcriptionBody = """
                {"segments":[{"start":0,"end":1,"text":"timed"%s}]}
                """.formatted(speakerField);
        var provider = provider("transcriptions");
        try {
            assertEquals(List.of(new AsrSegment(0, 1000, "timed", expectedSpeaker),
                    new AsrSegment(2000, 3000, "timed", expectedSpeaker)), transcribe(provider));
        } finally {
            provider.shutdown();
        }
    }

    @Test
    void retranscribesEachUtteranceWhenChunksReturnOnlyText() {
        var provider = provider("transcriptions");
        try {
            var expected = expectedSegments().stream()
                    .map(segment -> new AsrSegment(segment.startMs(), segment.endMs(), "transcript", null))
                    .toList();
            assertEquals(expected, transcribe(provider));
            assertEquals(5, transcriptionRequests.get());
            assertEquals(1, chunkRequests.get());
            assertEquals(0, requests.get());
            assertEquals(expected, transcribe(provider));
            assertEquals(9, transcriptionRequests.get());
            assertEquals(1, chunkRequests.get());
        } finally {
            provider.shutdown();
        }
    }

    @Test
    void fallsBackToChatAndCachesTheEndpoint() {
        transcriptionStatus = 400;
        transcriptionBody = "{\"error\":\"Model does not exist\"}";
        var provider = provider("auto");
        try {
            assertEquals(expectedSegments(), transcribe(provider));
            assertEquals(expectedSegments(), transcribe(provider));
            assertEquals(1, transcriptionRequests.get());
            assertEquals(8, requests.get());
        } finally {
            provider.shutdown();
        }
    }

    @Test
    void isolatesConcurrentUserRequestsAndCachesTheProtocolByRootAndModel() throws Exception {
        var configs = mock(LlmConfigService.class);
        String firstKey = UUID.randomUUID().toString();
        String secondKey = UUID.randomUUID().toString();
        var first = new Config(baseUrl() + "/first/v1///", "user-model", firstKey);
        var second = new Config(baseUrl() + "/second/", "user-model", secondKey);
        when(configs.get(7L, ModelCapability.ASR)).thenAnswer(invocation -> {
            assertEquals(7L, UserContext.current());
            return Optional.of(first);
        });
        when(configs.get(8L, ModelCapability.ASR)).thenAnswer(invocation -> {
            assertEquals(8L, UserContext.current());
            return Optional.of(second);
        });
        when(configs.get(9L, ModelCapability.ASR)).thenReturn(Optional.empty());
        var firstProbeCount = new AtomicInteger();
        var firstRecognitions = new AtomicInteger();
        var secondRecognitions = new AtomicInteger();
        server.createContext("/first/v1/audio/transcriptions", exchange -> {
            try (exchange) {
                boolean valid = acceptsTranscription(exchange, first);
                firstProbeCount.incrementAndGet();
                respond(exchange, valid ? 404 : 401, "{}");
            }
        });
        server.createContext("/first/v1/chat/completions", exchange -> {
            try (exchange) {
                var body = json.readTree(exchange.getRequestBody());
                boolean valid = authorized(exchange, first)
                        && first.model().equals(body.path("model").asText())
                        && "input_audio".equals(body.at("/messages/0/content/0/type").asText());
                firstRecognitions.incrementAndGet();
                respond(exchange, valid ? 200 : 401,
                        "{\"choices\":[{\"message\":{\"content\":\"first user\"}}]}");
            }
        });
        server.createContext("/second/v1/audio/transcriptions", exchange -> {
            try (exchange) {
                boolean valid = acceptsTranscription(exchange, second);
                secondRecognitions.incrementAndGet();
                respond(exchange, valid ? 200 : 401,
                        "{\"segments\":[{\"start\":0,\"end\":1,\"text\":\"second user\"}]}");
            }
        });

        var provider = provider("transcriptions", configs);
        var callers = Executors.newFixedThreadPool(2);
        try {
            var firstResult = callers.submit(() -> transcribeAs(provider, 7L));
            var secondResult = callers.submit(() -> transcribeAs(provider, 8L));
            assertEquals(List.of("first user", "first user", "first user", "first user"),
                    firstResult.get(10, TimeUnit.SECONDS).stream().map(AsrSegment::text).toList());
            assertEquals(List.of("second user", "second user"),
                    secondResult.get(10, TimeUnit.SECONDS).stream().map(AsrSegment::text).toList());
            assertEquals(4, transcribeAs(provider, 7L).size());
            assertEquals(2, transcribeAs(provider, 8L).size());
            assertEquals(List.of("transcript", "transcript", "transcript", "transcript"),
                    transcribeAs(provider, 9L).stream().map(AsrSegment::text).toList());
            assertEquals(1, firstProbeCount.get());
            assertEquals(8, firstRecognitions.get());
            assertEquals(4, secondRecognitions.get());
            assertEquals(5, transcriptionRequests.get());
            assertEquals(1, chunkRequests.get());
            verify(configs, times(2)).get(7L, ModelCapability.ASR);
            verify(configs, times(2)).get(8L, ModelCapability.ASR);
            verify(configs).get(9L, ModelCapability.ASR);
            verify(configs).getSystem(ModelCapability.ASR);
            verifyNoMoreInteractions(configs);
        } finally {
            callers.shutdownNow();
            provider.shutdown();
        }
    }

    @Test
    void usesSystemAsrWhenPersonalMissingAndThrowsWhenAllUnconfigured() {
        var configs = mock(LlmConfigService.class);
        String systemKey = "test-key";
        when(configs.get(7L, ModelCapability.ASR)).thenReturn(Optional.empty());
        when(configs.getSystem(ModelCapability.ASR))
                .thenReturn(Optional.of(new Config(baseUrl(), "test-model", systemKey)));

        AudioSlicer slicer = (source, directory) -> {
            try {
                List<AudioSlicer.Utterance> utterances = new ArrayList<>();
                for (int i = 1; i <= 4; i++) {
                    var file = Files.write(directory.resolve("utter-" + i + ".wav"), new byte[]{(byte) i});
                    long start = (i - 1) * 1000L;
                    utterances.add(new AudioSlicer.Utterance(file, start, start + 750));
                }
                var first = Files.write(directory.resolve("chunk-0.wav"), new byte[]{5});
                var second = Files.write(directory.resolve("chunk-1.wav"), new byte[]{6});
                return new AudioSlicer.PreparedAudio(List.of(
                        new AudioSlicer.Chunk(first, 0, 2000, utterances.subList(0, 2)),
                        new AudioSlicer.Chunk(second, 2000, 4000, utterances.subList(2, 4))));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        var provider = new MagpieAsrProvider(slicer, "", "", "", 2, "auto", 300, configs);
        try {
            UserContext.set(7L);
            assertEquals(List.of("transcript", "transcript", "transcript", "transcript"),
                    transcribe(provider).stream().map(AsrSegment::text).toList());
            UserContext.clear();

            when(configs.getSystem(ModelCapability.ASR)).thenReturn(Optional.empty());
            var failure = assertThrows(IllegalStateException.class, () -> transcribe(provider));
            assertEquals("尚未配置语音转写模型，请在「模型设置」中填写", failure.getMessage());
        } finally {
            UserContext.clear();
            provider.shutdown();
        }
    }

    @Test
    void keepsUpstreamErrorContentOutOfTranscriptionAndProbe(@TempDir Path directory) throws Exception {
        transcriptionStatus = 401;
        transcriptionBody = "{\"error\":\"Echo of Authorization header: Bearer test-key\"}";
        var provider = provider("auto");
        try {
            var failure = assertThrows(IllegalStateException.class, () -> transcribe(provider));
            assertEquals("ASR 调用失败，HTTP 401", failure.getMessage());
            assertNull(failure.getCause());

            Path wav = Files.write(directory.resolve("sample.wav"), new byte[]{1});
            var probe = provider.probe("test-model", wav);
            assertEquals("ASR 调用失败，HTTP 401", probe.transcriptions().error());
        } finally {
            provider.shutdown();
        }
    }

    @Test
    void cloudModeBlocksPrivateAsrEndpointOnTranscribeAndProbe(@TempDir Path directory) throws Exception {
        var configs = mock(LlmConfigService.class);
        when(configs.get(7L, ModelCapability.ASR))
                .thenReturn(Optional.of(new Config("http://127.0.0.1:" + server.getAddress().getPort(), "test-model", "test-key")));
        var cloudSecurity = new ModelEndpointSecurity(new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on"));
        AudioSlicer slicer = (source, dir) -> new AudioSlicer.PreparedAudio(List.of());
        var provider = new MagpieAsrProvider(slicer, "", "", "", 1, "auto", 300, configs, cloudSecurity);
        UserContext.set(7L);
        try {
            var transcribeFailure = assertThrows(IllegalStateException.class, () -> transcribe(provider));
            assertTrue(transcribeFailure.getMessage().contains("公网模型地址"));

            Path wav = Files.write(directory.resolve("sample.wav"), new byte[]{1});
            var probeFailure = assertThrows(IllegalStateException.class, () -> provider.probe("test-model", wav));
            assertTrue(probeFailure.getMessage().contains("公网模型地址"));
            assertEquals(0, requests.get());
            assertEquals(0, transcriptionRequests.get());
        } finally {
            UserContext.clear();
            provider.shutdown();
        }
    }

    @Test
    void cloudModeBlocksDnsDriftToPrivateIpBeforeProbeRequest(@TempDir Path directory) throws Exception {
        var resolver = mock(Dns.class);
        when(resolver.lookup("drift-asr.example"))
                .thenReturn(List.of(InetAddress.getByAddress(new byte[]{8, 8, 8, 8})))
                .thenReturn(List.of(InetAddress.getByAddress(new byte[]{10, 0, 0, 5})));
        var configs = mock(LlmConfigService.class);
        when(configs.get(7L, ModelCapability.ASR))
                .thenReturn(Optional.of(new Config("https://drift-asr.example", "test-model", "test-key")));
        var cloudSecurity = new ModelEndpointSecurity(
                new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on"), "", resolver);
        AudioSlicer slicer = (source, dir) -> new AudioSlicer.PreparedAudio(List.of());
        var provider = new MagpieAsrProvider(slicer, "", "", "", 1, "auto", 300, configs, cloudSecurity);
        UserContext.set(7L);
        try {
            Path wav = Files.write(directory.resolve("sample.wav"), new byte[]{1});
            var driftFailure = assertThrows(IllegalStateException.class, () -> provider.probe("test-model", wav));
            assertTrue(driftFailure.getMessage().contains("公网模型地址"));
            verify(resolver, times(2)).lookup("drift-asr.example");
        } finally {
            UserContext.clear();
            provider.shutdown();
        }
    }

    private static boolean acceptsTranscription(HttpExchange exchange, Config config) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        return authorized(exchange, config) && body.contains("name=\"model\"\r\n\r\n" + config.model());
    }

    private static boolean authorized(HttpExchange exchange, Config config) {
        return ("Bearer " + config.apiKey()).equals(exchange.getRequestHeaders().getFirst("Authorization"));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
    }

    private MagpieAsrProvider provider(String mode) {
        return provider(mode, null);
    }

    private MagpieAsrProvider provider(String mode, LlmConfigService configs) {
        AudioSlicer slicer = (source, directory) -> {
            try {
                List<AudioSlicer.Utterance> utterances = new ArrayList<>();
                for (int i = 1; i <= 4; i++) {
                    var file = Files.write(directory.resolve("utter-" + i + ".wav"), new byte[]{(byte) i});
                    long start = (i - 1) * 1000L;
                    utterances.add(new AudioSlicer.Utterance(file, start, start + 750));
                }
                var first = Files.write(directory.resolve("chunk-0.wav"), new byte[]{5});
                var second = Files.write(directory.resolve("chunk-1.wav"), new byte[]{6});
                return new AudioSlicer.PreparedAudio(List.of(
                        new AudioSlicer.Chunk(first, 0, 2000, utterances.subList(0, 2)),
                        new AudioSlicer.Chunk(second, 2000, 4000, utterances.subList(2, 4))));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        return configs == null
                ? new MagpieAsrProvider(slicer, baseUrl() + "/", "test-key", "test-model", 3, mode, 300)
                : new MagpieAsrProvider(slicer, baseUrl() + "/", "test-key", "test-model", 3, mode, 300, configs);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private List<AsrSegment> transcribeAs(MagpieAsrProvider provider, long userId) {
        UserContext.set(userId);
        try {
            return transcribe(provider);
        } finally {
            UserContext.clear();
        }
    }

    private List<AsrSegment> transcribe() {
        var provider = provider("chat");
        try {
            return transcribe(provider);
        } finally {
            provider.shutdown();
        }
    }

    private List<AsrSegment> transcribe(MagpieAsrProvider provider) {
        return provider.transcribe(new ByteArrayInputStream(new byte[]{0}));
    }

    private List<AsrSegment> expectedSegments() {
        return List.of(new AsrSegment(0, 750, "first", null), new AsrSegment(1000, 1750, "second", null),
                new AsrSegment(2000, 2750, "third", null), new AsrSegment(3000, 3750, "fourth", null));
    }
}
