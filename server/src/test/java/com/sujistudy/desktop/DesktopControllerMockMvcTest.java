package com.sujistudy.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.PasswordHasher;
import com.sujistudy.auth.SetupController;
import com.sujistudy.auth.TokenService;
import com.sujistudy.controller.DesktopController;
import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.service.DesktopOnboardingService;
import com.sujistudy.service.FFmpegInstallerService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DesktopControllerMockMvcTest {

    @TempDir
    Path tempDir;

    private final UserMapper users = mock(UserMapper.class);
    private final PasswordHasher hasher = new PasswordHasher();
    private final TokenService tokens = new TokenService("test-jwt-secret", 1);
    private final LlmConfigService llmConfigs = mock(LlmConfigService.class);
    private final SystemSettingsMapper settingsMapper = mock(SystemSettingsMapper.class);
    private final FFmpegInstallerService ffmpegInstaller = mock(FFmpegInstallerService.class);
    private final AuthConfigService authConfig = new AuthConfigService("desktop", "open", "jlu.edu.cn", "on", 20);
    private final AtomicReference<User> storedUser = new AtomicReference<>();
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;

    private DesktopOnboardingService onboarding;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(users.selectByUsername(DesktopOnboardingService.DESKTOP_USERNAME))
                .thenAnswer(invocation -> storedUser.get());
        when(users.selectById(1L)).thenAnswer(invocation -> storedUser.get());
        when(users.insert(any(User.class))).thenAnswer(invocation -> {
            User inserted = invocation.getArgument(0);
            inserted.setId(1L);
            storedUser.set(inserted);
            return 1;
        });
        when(llmConfigs.viewAll(1L)).thenReturn(configuredView());
        when(settingsMapper.find()).thenReturn(existingSettings());
        when(settingsMapper.upsert(any(SystemSettings.class))).thenReturn(1);
        when(ffmpegInstaller.status()).thenReturn(ffmpegStatus(false, "IDLE", "missing"));
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void statusAndSessionArePublicWhileProtectedDesktopEndpointsRequireBearerSession() throws Exception {
        buildMvc("");

        mvc.perform(get("/api/desktop/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deployMode").value("desktop"))
                .andExpect(jsonPath("$.dataDir").value(tempDir.resolve("data").toString()))
                .andExpect(jsonPath("$.onboardingCompleted").value(false))
                .andExpect(jsonPath("$.usingTrialGateway").value(false))
                .andExpect(jsonPath("$.trialGatewayConfigured").value(false))
                .andExpect(jsonPath("$.trialRemainingUnits").value(0))
                .andExpect(jsonPath("$.machineCodeHash").isString())
                .andExpect(jsonPath("$.ffmpeg.phase").value("IDLE"));

        MvcResult sessionResult = mvc.perform(post("/api/desktop/session"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isString())
                .andExpect(jsonPath("$.previewToken").isString())
                .andExpect(jsonPath("$.user.id").value(1))
                .andExpect(jsonPath("$.user.username").value("desktop"))
                .andExpect(jsonPath("$.user.role").value("ADMIN"))
                .andExpect(jsonPath("$.onboardingCompleted").value(false))
                .andReturn();
        String sessionToken = json.readTree(sessionResult.getResponse().getContentAsString())
                .path("token").asText();

        mvc.perform(post("/api/desktop/trial/claim")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/desktop/models/apply-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseUrl\":\"https://api.siliconflow.cn/v1\",\"apiKey\":\"sk\",\"models\":{\"chat\":\"m\"}}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/desktop/ffmpeg/status")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/desktop/ffmpeg/install")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/desktop/complete")).andExpect(status().isUnauthorized());

        mvc.perform(get("/api/desktop/ffmpeg/status")
                        .header("Authorization", "Bearer " + sessionToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("IDLE"))
                .andExpect(jsonPath("$.ffmpeg.source").value("missing"));
    }

    @Test
    void trialClaimEndpointCallsGatewaySavesFourSlotsAndUpdatesStatus() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        String response = """
                {"token":"trial-token-xyz","remainingUnits":900,"limitUnits":1000,
                 "expiresAt":"2027-01-01T00:00:00.000Z",
                 "guides":[{"provider":"siliconflow","name":"硅基流动 SiliconFlow","url":"https://cloud.siliconflow.cn"}]}
                """;
        String gatewayUrl = startGateway(200, response, requestBody);
        buildMvc(gatewayUrl);

        mvc.perform(get("/api/desktop/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trialGatewayConfigured").value(true))
                .andExpect(jsonPath("$.trialGatewayUrl").value(gatewayUrl));
        JsonNode initialStatus = json.readTree(mvc.perform(get("/api/desktop/status"))
                .andReturn().getResponse().getContentAsString());
        String machineCodeHash = initialStatus.path("machineCodeHash").asText();
        assertEquals(64, machineCodeHash.length());

        String token = sessionToken();
        mvc.perform(post("/api/desktop/trial/claim")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.claimed").value(true))
                .andExpect(jsonPath("$.remainingUnits").value(900))
                .andExpect(jsonPath("$.limitUnits").value(1000))
                .andExpect(jsonPath("$.usingTrialGateway").value(true))
                .andExpect(jsonPath("$.modelsConfigured").value(true))
                .andExpect(jsonPath("$.guides[0].provider").value("siliconflow"))
                .andExpect(jsonPath("$.status.usingTrialGateway").value(true))
                .andExpect(jsonPath("$.status.trialRemainingUnits").value(900))
                .andExpect(jsonPath("$.status.trialLimitUnits").value(1000))
                .andExpect(jsonPath("$.status.trialGatewayUrl").value(gatewayUrl));

        JsonNode gatewayRequest = json.readTree(requestBody.get());
        assertEquals(machineCodeHash, gatewayRequest.path("machineCodeHash").asText());
        String baseUrl = gatewayUrl + "/v1";
        verify(llmConfigs).save(1L, ModelCapability.CHAT, baseUrl, "trial-chat", "trial-token-xyz");
        verify(llmConfigs).save(1L, ModelCapability.ASR, baseUrl, "trial-asr", "trial-token-xyz");
        verify(llmConfigs).save(1L, ModelCapability.OCR, baseUrl, "trial-ocr", "trial-token-xyz");
        verify(llmConfigs).save(1L, ModelCapability.EMBEDDING, baseUrl, "trial-embed", "trial-token-xyz");

        mvc.perform(get("/api/desktop/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.usingTrialGateway").value(true))
                .andExpect(jsonPath("$.trialRemainingUnits").value(900))
                .andExpect(jsonPath("$.trialLimitUnits").value(1000));
        Properties state = loadState();
        assertEquals("true", state.getProperty("usingTrialGateway"));
        assertEquals("900", state.getProperty("trialRemainingUnits"));
    }

    @Test
    void trialClaimGatewayFailureReturns503WithUnavailableCode() throws Exception {
        String gatewayUrl = startGateway(503,
                "{\"code\":\"TRIAL_QUOTA_EXHAUSTED\",\"message\":\"体验额度已用完\"}", new AtomicReference<>());
        buildMvc(gatewayUrl);
        String token = sessionToken();

        mvc.perform(post("/api/desktop/trial/claim")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("TRIAL_GATEWAY_UNAVAILABLE"))
                .andExpect(jsonPath("$.error").value(containsString("TRIAL_QUOTA_EXHAUSTED")));

        verify(llmConfigs, never()).save(any(), any(), any(), any(), any());
    }

    @Test
    void applyKeyEndpointSavesPersonalKeySlotsAndDisablesTrialGateway() throws Exception {
        buildMvc("");
        String token = sessionToken();

        mvc.perform(post("/api/desktop/models/apply-key")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseUrl":"https://api.siliconflow.cn/v1","apiKey":"sk-personal",
                                 "models":{"chat":"Qwen/Qwen2.5-72B-Instruct",
                                           "asr":"FunAudioLLM/SenseVoiceSmall",
                                           "ocr":"Qwen/Qwen2.5-VL-72B-Instruct",
                                           "embedding":"BAAI/bge-m3"}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.usingTrialGateway").value(false))
                .andExpect(jsonPath("$.modelsConfigured").value(true));

        verify(llmConfigs).save(1L, ModelCapability.CHAT, "https://api.siliconflow.cn/v1",
                "Qwen/Qwen2.5-72B-Instruct", "sk-personal");
        verify(llmConfigs).save(1L, ModelCapability.ASR, "https://api.siliconflow.cn/v1",
                "FunAudioLLM/SenseVoiceSmall", "sk-personal");
        verify(llmConfigs).save(1L, ModelCapability.OCR, "https://api.siliconflow.cn/v1",
                "Qwen/Qwen2.5-VL-72B-Instruct", "sk-personal");
        verify(llmConfigs).save(1L, ModelCapability.EMBEDDING, "https://api.siliconflow.cn/v1",
                "BAAI/bge-m3", "sk-personal");
        assertEquals("false", loadState().getProperty("usingTrialGateway"));
    }

    @Test
    void completeEndpointMakesSetupStatusInitializedTrue() throws Exception {
        buildMvc("");
        String token = sessionToken();

        mvc.perform(post("/api/desktop/complete")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.onboardingCompleted").value(true))
                .andExpect(jsonPath("$.deployMode").value("desktop"));

        mvc.perform(get("/api/setup/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.initialized").value(true))
                .andExpect(jsonPath("$.deployMode").value("desktop"));
        mvc.perform(get("/api/desktop/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.onboardingCompleted").value(true));
        assertTrue(authConfig.config().initialized());
        assertEquals("desktop", authConfig.config().deployMode());
    }

    @Test
    void ffmpegStatusAndInstallEndpointsDelegateAndMapFailures() throws Exception {
        buildMvc("");
        String token = sessionToken();
        var installedStatus = ffmpegStatus(true, "DONE", "private-bin");
        when(ffmpegInstaller.install()).thenReturn(installedStatus);

        mvc.perform(post("/api/desktop/ffmpeg/install")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.phase").value("DONE"))
                .andExpect(jsonPath("$.ffmpeg.source").value("private-bin"));
        verify(ffmpegInstaller).install();

        when(ffmpegInstaller.install()).thenThrow(
                new FFmpegInstallerService.FfmpegInstallException("FFmpeg 安装包 SHA-256 校验失败"));
        mvc.perform(post("/api/desktop/ffmpeg/install")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("FFMPEG_INSTALL_FAILED"))
                .andExpect(jsonPath("$.error").value(containsString("SHA-256")));
    }

    private void buildMvc(String gatewayUrl) {
        onboarding = new DesktopOnboardingService(users, hasher, tokens, llmConfigs, settingsMapper,
                authConfig, ffmpegInstaller, tempDir.resolve("data").toString(), gatewayUrl,
                "trial-chat", "trial-asr", "trial-ocr", "trial-embed");
        var controller = new DesktopController(onboarding, ffmpegInstaller);
        var setupController = new SetupController(settingsMapper, users, hasher, tokens, authConfig, llmConfigs);
        mvc = MockMvcBuilders.standaloneSetup(controller, setupController)
                .addFilters(new AuthFilter(tokens, authConfig, users))
                .build();
    }

    private String sessionToken() throws Exception {
        MvcResult result = mvc.perform(post("/api/desktop/session"))
                .andExpect(status().isOk())
                .andReturn();
        return json.readTree(result.getResponse().getContentAsString()).path("token").asText();
    }

    private String startGateway(int statusCode, String responseBody, AtomicReference<String> capturedBody)
            throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/trial/claim", exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private Properties loadState() throws IOException {
        Properties properties = new Properties();
        try (var in = Files.newInputStream(tempDir.resolve("data").resolve("desktop-state.properties"))) {
            properties.load(in);
        }
        return properties;
    }

    private static SystemSettings existingSettings() {
        SystemSettings settings = new SystemSettings();
        settings.setId(1);
        settings.setInitialized(false);
        settings.setDeployMode("desktop");
        settings.setRegistrationMode("open");
        settings.setAllowedEmailDomains("jlu.edu.cn");
        settings.setDefaultDailyQuota(20);
        return settings;
    }

    private static LlmConfigService.AllConfigView configuredView() {
        var view = new LlmConfigService.ConfigView(true, "https://example/v1", "model", "sk-***1234");
        return new LlmConfigService.AllConfigView(true, "https://example/v1", "model", "sk-***1234",
                new LlmConfigService.SlotsView(view, view, view, view));
    }

    private static FFmpegInstallerService.Status ffmpegStatus(boolean available, String phase, String source) {
        var binary = new FFmpegInstallerService.BinaryStatus(available, source,
                available ? "private-bin-path" : "ffmpeg", available ? "ffmpeg version test" : null);
        return new FFmpegInstallerService.Status(available, false, true,
                available ? 100 : 0, available ? 100 : 0, phase, null, binary, binary);
    }
}
