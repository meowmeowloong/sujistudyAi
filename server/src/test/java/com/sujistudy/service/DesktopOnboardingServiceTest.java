package com.sujistudy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.PasswordHasher;
import com.sujistudy.auth.SetupController;
import com.sujistudy.auth.TokenService;
import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.llm.ModelEndpointSecurity;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.mapper.UserQuotaMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DesktopOnboardingServiceTest {

    @TempDir
    Path tempDir;

    private final UserMapper users = mock(UserMapper.class);
    private final PasswordHasher hasher = new PasswordHasher();
    private final TokenService tokens = new TokenService("test-jwt-secret", 1);
    private final LlmConfigService llmConfigs = mock(LlmConfigService.class);
    private final SystemSettingsMapper settingsMapper = mock(SystemSettingsMapper.class);
    private final FFmpegInstallerService ffmpegInstaller = mock(FFmpegInstallerService.class);
    private final AtomicReference<User> storedUser = new AtomicReference<>();
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void machineCodeHashIsStableLowercaseHexAndPersisted() throws Exception {
        Path dataDir = tempDir.resolve("data");
        var service = service("", dataDir);
        when(users.selectByUsername(DesktopOnboardingService.DESKTOP_USERNAME)).thenReturn(null);

        String first = service.machineCodeHash();
        String second = service.machineCodeHash();
        String third = service("", dataDir).machineCodeHash();

        assertEquals(64, first.length());
        assertTrue(first.matches("[0-9a-f]{64}"));
        assertEquals(first, second);
        assertEquals(first, third);
        Path idFile = dataDir.resolve("desktop-machine-id.txt");
        assertEquals(first, Files.readString(idFile, StandardCharsets.UTF_8).strip());
    }

    @Test
    void sessionAtomicallyCreatesOneLocalAdminWithRandomPasswordAndTokens() {
        Path dataDir = tempDir.resolve("data");
        when(users.selectByUsername(DesktopOnboardingService.DESKTOP_USERNAME))
                .thenAnswer(invocation -> storedUser.get());
        when(users.insert(any(User.class))).thenAnswer(invocation -> {
            User inserted = invocation.getArgument(0);
            inserted.setId(1L);
            storedUser.set(inserted);
            return 1;
        });
        when(users.selectById(1L)).thenAnswer(invocation -> storedUser.get());
        var service = service("", dataDir);

        var session = service.ensureDesktopUserSession();
        var second = service.ensureDesktopUserSession();

        var userCaptor = ArgumentCaptor.forClass(User.class);
        verify(users).insert(userCaptor.capture());
        User created = userCaptor.getValue();
        assertEquals("desktop", created.getUsername());
        assertEquals("ADMIN", created.getRole());
        assertEquals("ACTIVE", created.getStatus());
        assertNotNull(created.getPasswordHash());
        assertFalse(created.getPasswordHash().contains("desktop"));
        assertFalse(hasher.verify("desktop", created.getPasswordHash()));
        assertFalse(hasher.verify("admin", created.getPasswordHash()));
        assertFalse(hasher.verify("12345678", created.getPasswordHash()));

        assertEquals(1L, session.user().id());
        assertEquals("desktop", session.user().username());
        assertEquals("ADMIN", session.user().role());
        assertFalse(session.onboardingCompleted());
        TokenService.Claims sessionClaims = tokens.verify(session.token());
        assertEquals(1L, sessionClaims.userId());
        assertEquals(TokenService.TokenType.SESSION, sessionClaims.type());
        assertEquals("ADMIN", sessionClaims.role());
        TokenService.Claims previewClaims = tokens.verify(session.previewToken());
        assertEquals(TokenService.TokenType.PREVIEW, previewClaims.type());
        assertEquals(1L, previewClaims.userId());
        assertEquals(1L, second.user().id());
    }

    @Test
    void claimTrialSavesAllFourSlotsAndPersistsNonSensitiveState() throws Exception {
        storedUser.set(user(1L));
        when(users.selectByUsername(DesktopOnboardingService.DESKTOP_USERNAME))
                .thenAnswer(invocation -> storedUser.get());
        when(users.selectById(1L)).thenAnswer(invocation -> storedUser.get());
        when(llmConfigs.viewAll(1L)).thenReturn(configuredView());
        AtomicReference<String> requestBody = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/trial/claim", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = """
                    {"token":"trial-token-abc","remainingUnits":880,"limitUnits":1000,
                     "expiresAt":"2027-01-01T00:00:00.000Z",
                     "guides":[{"provider":"siliconflow","url":"https://cloud.siliconflow.cn"}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
        String gatewayUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        Path dataDir = tempDir.resolve("data");
        var service = service(gatewayUrl, dataDir);

        var result = service.claimTrialAndApply(1L);

        JsonNode request = json.readTree(requestBody.get());
        assertEquals(service.machineCodeHash(), request.path("machineCodeHash").asText());
        String baseUrl = gatewayUrl + "/v1";
        verify(llmConfigs).save(1L, ModelCapability.CHAT, baseUrl, "trial-chat", "trial-token-abc");
        verify(llmConfigs).save(1L, ModelCapability.ASR, baseUrl, "trial-asr", "trial-token-abc");
        verify(llmConfigs).save(1L, ModelCapability.OCR, baseUrl, "trial-ocr", "trial-token-abc");
        verify(llmConfigs).save(1L, ModelCapability.EMBEDDING, baseUrl, "trial-embed", "trial-token-abc");

        assertTrue(result.claimed());
        assertEquals(880, result.remainingUnits());
        assertEquals(1000, result.limitUnits());
        assertEquals("2027-01-01T00:00:00.000Z", result.expiresAt());
        assertEquals("siliconflow", result.guides().get(0).path("provider").asText());
        assertTrue(result.status().usingTrialGateway());
        assertEquals(880, result.status().trialRemainingUnits());
        assertEquals(1000, result.status().trialLimitUnits());
        assertTrue(result.status().trialGatewayConfigured());
        assertEquals(gatewayUrl, result.status().trialGatewayUrl());
        assertTrue(result.status().modelsConfigured());

        Path stateFile = dataDir.resolve("desktop-state.properties");
        Properties state = loadProperties(stateFile);
        assertEquals("true", state.getProperty("usingTrialGateway"));
        assertEquals("880", state.getProperty("trialRemainingUnits"));
        assertEquals("1000", state.getProperty("trialLimitUnits"));
        assertFalse(Files.readString(stateFile, StandardCharsets.UTF_8).contains("trial-token-abc"));
    }

    @Test
    void claimTrialMapsUnreachableOrRejectedGatewayToClearUnavailableException() throws Exception {
        storedUser.set(user(1L));
        when(users.selectByUsername(DesktopOnboardingService.DESKTOP_USERNAME))
                .thenAnswer(invocation -> storedUser.get());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/trial/claim", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response = "{\"code\":\"TRIAL_QUOTA_EXHAUSTED\",\"message\":\"体验额度已用完\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(503, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
        var service = service("http://127.0.0.1:" + server.getAddress().getPort(), tempDir.resolve("data"));

        var exception = assertThrows(DesktopOnboardingService.TrialGatewayUnavailableException.class,
                () -> service.claimTrialAndApply(1L));

        assertTrue(exception.getMessage().contains("HTTP 503"));
        assertTrue(exception.getMessage().contains("TRIAL_QUOTA_EXHAUSTED"));
        verifyNoInteractions(llmConfigs);
        assertFalse(service.status().usingTrialGateway());

        var unconfigured = service("", tempDir.resolve("data2"));
        var missing = assertThrows(DesktopOnboardingService.TrialGatewayUnavailableException.class,
                () -> unconfigured.claimTrialAndApply(1L));
        assertTrue(missing.getMessage().contains("体验网关"));
    }

    @Test
    void applyPresetKeySavesSelectedSlotsAndDisablesTrialGateway() throws Exception {
        storedUser.set(user(1L));
        when(users.selectByUsername(DesktopOnboardingService.DESKTOP_USERNAME))
                .thenAnswer(invocation -> storedUser.get());
        when(users.selectById(1L)).thenAnswer(invocation -> storedUser.get());
        when(llmConfigs.viewAll(1L)).thenReturn(configuredView());
        Path dataDir = tempDir.resolve("data");
        Files.createDirectories(dataDir);
        Files.writeString(dataDir.resolve("desktop-state.properties"), """
                usingTrialGateway=true
                trialRemainingUnits=500
                trialLimitUnits=1000
                """, StandardCharsets.UTF_8);
        var service = service("http://127.0.0.1:65530", dataDir);

        var status = service.applyPresetKey(1L, "https://api.siliconflow.cn/v1", "sk-personal-key",
                Map.of("chat", "Qwen/Qwen2.5-72B-Instruct",
                        "asr", "FunAudioLLM/SenseVoiceSmall",
                        "ocr", "Qwen/Qwen2.5-VL-72B-Instruct",
                        "embedding", "BAAI/bge-m3"));

        verify(llmConfigs).save(1L, ModelCapability.CHAT, "https://api.siliconflow.cn/v1",
                "Qwen/Qwen2.5-72B-Instruct", "sk-personal-key");
        verify(llmConfigs).save(1L, ModelCapability.ASR, "https://api.siliconflow.cn/v1",
                "FunAudioLLM/SenseVoiceSmall", "sk-personal-key");
        verify(llmConfigs).save(1L, ModelCapability.OCR, "https://api.siliconflow.cn/v1",
                "Qwen/Qwen2.5-VL-72B-Instruct", "sk-personal-key");
        verify(llmConfigs).save(1L, ModelCapability.EMBEDDING, "https://api.siliconflow.cn/v1",
                "BAAI/bge-m3", "sk-personal-key");
        assertFalse(status.usingTrialGateway());
        assertTrue(status.modelsConfigured());
        assertEquals("false", loadProperties(dataDir.resolve("desktop-state.properties"))
                .getProperty("usingTrialGateway"));
        assertThrows(IllegalArgumentException.class,
                () -> service.applyPresetKey(1L, "https://api.siliconflow.cn/v1", "", Map.of("chat", "m")));
        assertThrows(IllegalArgumentException.class,
                () -> service.applyPresetKey(1L, "https://api.siliconflow.cn/v1", "sk", Map.of()));
    }

    @Test
    void completeOnboardingMarksSetupInitializedDesktopAndAppliesAuthConfig() {
        storedUser.set(user(1L));
        when(users.selectByUsername(DesktopOnboardingService.DESKTOP_USERNAME))
                .thenAnswer(invocation -> storedUser.get());
        when(users.selectById(1L)).thenAnswer(invocation -> storedUser.get());
        SystemSettings existing = new SystemSettings();
        existing.setId(1);
        existing.setInitialized(false);
        existing.setDeployMode("local");
        existing.setRegistrationMode("open");
        existing.setAllowedEmailDomains("jlu.edu.cn");
        existing.setDefaultDailyQuota(20);
        existing.setEmailVerifyEnabled(false);
        when(settingsMapper.find()).thenReturn(existing);
        var authConfig = new AuthConfigService("local", "open", "jlu.edu.cn", "on", 20);
        var service = new DesktopOnboardingService(users, hasher, tokens, llmConfigs, settingsMapper,
                authConfig, ffmpegInstaller, tempDir.resolve("data").toString(), "",
                "trial-chat", "trial-asr", "trial-ocr", "trial-embed");

        var status = service.completeOnboarding();

        var settingsCaptor = ArgumentCaptor.forClass(SystemSettings.class);
        verify(settingsMapper).upsert(settingsCaptor.capture());
        SystemSettings saved = settingsCaptor.getValue();
        assertEquals(1, saved.getId());
        assertTrue(saved.isInitialized());
        assertEquals("desktop", saved.getDeployMode());
        assertEquals("open", saved.getRegistrationMode());
        assertEquals("jlu.edu.cn", saved.getAllowedEmailDomains());
        assertEquals(20, saved.getDefaultDailyQuota());
        assertTrue(authConfig.config().initialized());
        assertEquals("desktop", authConfig.config().deployMode());
        assertTrue(status.onboardingCompleted());
        var setup = new SetupController(settingsMapper, users, hasher, tokens, authConfig, llmConfigs);
        assertTrue(setup.status().initialized());
        assertEquals("desktop", setup.status().deployMode());
    }

    @Test
    void desktopModeKeepsModelEndpointsLocalAllowedAndQuotaUnlimited() {
        var authConfig = new AuthConfigService("desktop", "open", "jlu.edu.cn", "on", 20);
        var endpointSecurity = new ModelEndpointSecurity(authConfig);
        endpointSecurity.validate("http://127.0.0.1:8787/v1");
        assertEquals("desktop", authConfig.config().deployMode());
        assertFalse(endpointSecurity.isCloudMode());

        var quota = new QuotaService(mock(UserQuotaMapper.class), mock(UserLlmConfigMapper.class), authConfig, 20);
        assertEquals(new QuotaService.QuotaStatus(0, 0, 0, true), quota.status(1L));
        assertEquals(new QuotaService.Admission(0, false), quota.admit(1L));
    }

    private DesktopOnboardingService service(String gatewayUrl, Path dataDir) {
        return new DesktopOnboardingService(users, hasher, tokens, llmConfigs, settingsMapper,
                new AuthConfigService("desktop", "open", "jlu.edu.cn", "on", 20), ffmpegInstaller,
                dataDir.toString(), gatewayUrl, "trial-chat", "trial-asr", "trial-ocr", "trial-embed");
    }

    private static User user(long id) {
        User user = new User();
        user.setId(id);
        user.setUsername(DesktopOnboardingService.DESKTOP_USERNAME);
        user.setRole("ADMIN");
        user.setStatus("ACTIVE");
        user.setTokenVersion(1);
        return user;
    }

    private static LlmConfigService.AllConfigView configuredView() {
        var view = new LlmConfigService.ConfigView(true, "https://example/v1", "model", "sk-***1234");
        return new LlmConfigService.AllConfigView(true, "https://example/v1", "model", "sk-***1234",
                new LlmConfigService.SlotsView(view, view, view, view));
    }

    private static Properties loadProperties(Path file) throws IOException {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            properties.load(in);
        }
        return properties;
    }
}
