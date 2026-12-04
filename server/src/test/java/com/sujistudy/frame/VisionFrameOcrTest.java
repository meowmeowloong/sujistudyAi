package com.sujistudy.frame;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.UserContext;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.image.MagpieImageUnderstandingProvider;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.llm.ChatModelFactory.VisionModel;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.LlmConfigService.Config;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.llm.ModelEndpointSecurity;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import okhttp3.Dns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class VisionFrameOcrTest {
    private static final byte[] IMAGE = new byte[]{1, 2, 3};
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;

    @TempDir
    Path directory;

    @AfterEach
    void cleanUp() {
        UserContext.clear();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void routesByOcrSlotAndFallsBackForOtherUsers() throws IOException {
        startServer();
        Config defaults = new Config(baseUrl(), "default-vision", UUID.randomUUID().toString());
        Config custom = new Config(baseUrl() + "/custom/v1///", "custom-vision", UUID.randomUUID().toString());
        server.createContext("/v1/chat/completions", exchange -> recognize(exchange, defaults, "默认识别"));
        server.createContext("/custom/v1/chat/completions", exchange -> recognize(exchange, custom, "自定义识别"));
        var configs = mock(LlmConfigService.class);
        when(configs.get(7L, ModelCapability.OCR)).thenReturn(Optional.of(custom));
        when(configs.get(8L, ModelCapability.OCR)).thenReturn(Optional.empty());
        Path image = Files.write(directory.resolve("frame.jpg"), IMAGE);
        var ocr = new VisionFrameOcr(defaults.baseUrl(), defaults.apiKey(), defaults.model(), 5, configs);

        UserContext.set(7L, true);
        assertEquals("自定义识别", ocr.recognize(image));
        UserContext.set(8L, true);
        assertEquals("默认识别", ocr.recognize(image));
        UserContext.clear();
        assertEquals("默认识别", ocr.recognize(image));
        verify(configs).get(7L, ModelCapability.OCR);
        verify(configs).get(8L, ModelCapability.OCR);
        verify(configs, times(2)).getSystem(ModelCapability.OCR);
        verifyNoMoreInteractions(configs);
    }

    @Test
    void usesSystemOcrWhenPersonalMissingAndThrowsClearErrorWhenAllUnconfigured() throws IOException {
        startServer();
        Config systemConfig = new Config(baseUrl(), "system-vision", UUID.randomUUID().toString());
        server.createContext("/v1/chat/completions", exchange -> recognize(exchange, systemConfig, "系统识别"));
        var configs = mock(LlmConfigService.class);
        when(configs.get(7L, ModelCapability.OCR)).thenReturn(Optional.empty());
        when(configs.getSystem(ModelCapability.OCR)).thenReturn(Optional.of(systemConfig));
        Path image = Files.write(directory.resolve("frame.jpg"), IMAGE);

        var ocr = new VisionFrameOcr("", "", "", 5, configs);
        UserContext.set(7L);
        assertEquals("系统识别", ocr.recognize(image));

        when(configs.getSystem(ModelCapability.OCR)).thenReturn(Optional.empty());
        var failure = assertThrows(IllegalStateException.class, () -> ocr.recognize(image));
        assertEquals("尚未配置视觉识别模型，请在「模型设置」中填写", failure.getMessage());
    }

    @Test
    void sanitizesHttpAndJsonFailures() throws IOException {
        startServer();
        String fakeKey = UUID.randomUUID().toString();
        server.createContext("/http-error/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                respond(exchange, 401, exchange.getRequestHeaders().getFirst("Authorization"));
            }
        });
        server.createContext("/invalid-json/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                respond(exchange, 200, exchange.getRequestHeaders().getFirst("Authorization"));
            }
        });
        Path image = Files.write(directory.resolve("frame.jpg"), IMAGE);
        var httpFailure = new VisionFrameOcr(baseUrl() + "/http-error", fakeKey, "model", 5);
        var parseFailure = new VisionFrameOcr(baseUrl() + "/invalid-json", fakeKey, "model", 5);

        var error = assertThrows(IllegalStateException.class, () -> httpFailure.recognize(image));
        assertEquals("视觉识别失败，状态码 401", error.getMessage());
        assertNull(error.getCause());
        var invalid = assertThrows(IllegalStateException.class, () -> parseFailure.recognize(image));
        assertEquals("视觉识别读取图片或模型响应失败", invalid.getMessage());
        assertNull(invalid.getCause());
    }

    @Test
    void imageRecognitionAndUnderstandingUseTheSelectedVisionModel() {
        var localOcr = mock(FrameOcr.class);
        var factory = mock(ChatModelFactory.class);
        var defaults = mock(ChatModel.class);
        var custom = mock(ChatModel.class);
        when(localOcr.recognize(any())).thenReturn("");
        when(factory.currentVision(defaults, "default-vision")).thenAnswer(invocation -> {
            assertEquals(7L, UserContext.current());
            return new VisionModel(custom, "custom-vision");
        });
        when(custom.chat(any(UserMessage.class))).thenReturn(response("图片中的题干文字"),
                response("{\"summary\":\"图片主题\",\"keyElements\":[\"元素\"],\"relatedPoints\":[\"考点\"]}"));
        UserContext.set(7L);

        var recognizer = new ImageTextRecognizer(localOcr, defaults, "default-vision", factory);
        assertEquals(Optional.of("图片中的题干文字"), recognizer.recognize(IMAGE, "image/png"));

        var understanding = new MagpieImageUnderstandingProvider(defaults, "default-vision", factory);
        var description = understanding.describe(IMAGE, "image/png");
        assertEquals("图片主题", description.summary());
        assertEquals("custom-vision", description.model());
        verifyNoInteractions(defaults);
    }

    @Test
    void imageVisionFailuresDoNotExposeUpstreamExceptions() {
        var localOcr = mock(FrameOcr.class);
        var model = mock(ChatModel.class);
        String fakeKey = UUID.randomUUID().toString();
        when(localOcr.recognize(any())).thenThrow(new IllegalStateException(fakeKey));
        when(model.chat(any(UserMessage.class))).thenThrow(new IllegalStateException(fakeKey));

        var recognizer = new ImageTextRecognizer(localOcr, model, "default-vision");
        var recognitionError = assertThrows(IllegalStateException.class,
                () -> recognizer.recognize(IMAGE, "image/png"));
        assertEquals("调用 Magpie 图片题干转写失败", recognitionError.getMessage());
        assertNull(recognitionError.getCause());

        var understanding = new MagpieImageUnderstandingProvider(model, "default-vision");
        var understandingError = assertThrows(IllegalStateException.class,
                () -> understanding.describe(IMAGE, "image/png"));
        assertEquals("调用 Magpie 图片理解失败", understandingError.getMessage());
        assertNull(understandingError.getCause());
    }

    @Test
    void cloudModeBlocksPrivateEndpointForUserSlotWhileLocalAllowsSidecar() throws IOException {
        startServer();
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                respond(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"本地通过\"}}]}");
            }
        });
        var configs = mock(LlmConfigService.class);
        when(configs.get(7L, ModelCapability.OCR))
                .thenReturn(Optional.of(new Config("http://169.254.169.254", "vision", "sk-test")));
        when(configs.get(8L, ModelCapability.OCR))
                .thenReturn(Optional.of(new Config(baseUrl(), "vision", "sk-test")));
        Path image = Files.write(directory.resolve("frame.jpg"), IMAGE);

        var cloudSecurity = new ModelEndpointSecurity(new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on"));
        var cloudOcr = new VisionFrameOcr("", "", "", 5, configs, cloudSecurity);
        UserContext.set(7L);
        var blocked = assertThrows(IllegalStateException.class, () -> cloudOcr.recognize(image));
        assertTrue(blocked.getMessage().contains("公网模型地址"));

        var localSecurity = new ModelEndpointSecurity(new AuthConfigService("local", "open", "jlu.edu.cn", "on"));
        var localOcr = new VisionFrameOcr("", "", "", 5, configs, localSecurity);
        UserContext.set(8L);
        assertEquals("本地通过", localOcr.recognize(image));
    }

    @Test
    void cloudModeBlocksDnsRebindingToPrivateIp() throws Exception {
        var resolver = mock(Dns.class);
        when(resolver.lookup("rebind.example"))
                .thenReturn(List.of(InetAddress.getByAddress(new byte[]{127, 0, 0, 1})));
        var configs = mock(LlmConfigService.class);
        when(configs.get(7L, ModelCapability.OCR))
                .thenReturn(Optional.of(new Config("https://rebind.example", "vision", "sk-test")));
        Path image = Files.write(directory.resolve("frame.jpg"), IMAGE);

        var cloudSecurity = new ModelEndpointSecurity(
                new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on"), "", resolver);
        var cloudOcr = new VisionFrameOcr("", "", "", 5, configs, cloudSecurity);
        UserContext.set(7L);

        var failure = assertThrows(IllegalStateException.class, () -> cloudOcr.recognize(image));
        assertTrue(failure.getMessage().contains("公网模型地址"));
        verify(resolver).lookup("rebind.example");
    }

    private void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void recognize(HttpExchange exchange, Config config, String text) throws IOException {
        try (exchange) {
            var body = json.readTree(exchange.getRequestBody());
            var parts = body.at("/messages/0/content");
            boolean valid = ("Bearer " + config.apiKey()).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                    && config.model().equals(body.path("model").asText())
                    && "text".equals(parts.path(0).path("type").asText())
                    && "image_url".equals(parts.path(1).path("type").asText())
                    && "data:image/jpeg;base64,AQID".equals(parts.at("/1/image_url/url").asText());
            respond(exchange, valid ? 200 : 401,
                    "{\"choices\":[{\"message\":{\"content\":\"" + text + "\"}}]}");
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
    }

    private static ChatResponse response(String text) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }
}
