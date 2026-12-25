package com.sujistudy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.AuthController;
import com.sujistudy.auth.PasswordHasher;
import com.sujistudy.auth.TokenService;
import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * 桌面端免登录本机账号、体验网关领取、个人 Key 应用与向导完成状态。
 */
@Service
@Profile("desktop")
public class DesktopOnboardingService {

    private static final Logger LOGGER = LoggerFactory.getLogger(DesktopOnboardingService.class);
    public static final String DESKTOP_USERNAME = "desktop";
    private static final String MACHINE_ID_FILE = "desktop-machine-id.txt";
    private static final String STATE_FILE = "desktop-state.properties";
    private static final Pattern MACHINE_HASH_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final Duration GATEWAY_TIMEOUT = Duration.ofSeconds(15);
    private static final int RANDOM_PASSWORD_BYTES = 48;
    private static final int MACHINE_SALT_BYTES = 32;

    private final UserMapper users;
    private final PasswordHasher hasher;
    private final TokenService tokens;
    private final LlmConfigService llmConfigs;
    private final SystemSettingsMapper settingsMapper;
    private final AuthConfigService authConfig;
    private final FFmpegInstallerService ffmpegInstaller;
    private final Path dataDir;
    private final String gatewayRoot;
    private final String trialChatModel;
    private final String trialAsrModel;
    private final String trialOcrModel;
    private final String trialEmbeddingModel;
    private final HttpClient httpClient;
    private final ObjectMapper json = new ObjectMapper();
    private final SecureRandom random = new SecureRandom();
    private final Object stateLock = new Object();
    private final Object userLock = new Object();
    private SamplePackService samplePackService;

    private boolean stateLoaded;
    private boolean usingTrialGateway;
    private int trialRemainingUnits;
    private int trialLimitUnits;
    private String trialExpiresAt = "";
    private boolean onboardingCompleted;

    @Autowired
    public DesktopOnboardingService(UserMapper users, PasswordHasher hasher, TokenService tokens,
                                    LlmConfigService llmConfigs, SystemSettingsMapper settingsMapper,
                                    AuthConfigService authConfig,
                                    @Autowired(required = false) FFmpegInstallerService ffmpegInstaller,
                                    @Value("${SUJISTUDY_DESKTOP_DATA_DIR:}") String dataDir,
                                    @Value("${SUJISTUDY_TRIAL_GATEWAY_URL:}") String trialGatewayUrl,
                                    @Value("${SUJISTUDY_TRIAL_CHAT_MODEL:Qwen/Qwen2.5-72B-Instruct}")
                                    String trialChatModel,
                                    @Value("${SUJISTUDY_TRIAL_ASR_MODEL:FunAudioLLM/SenseVoiceSmall}")
                                    String trialAsrModel,
                                    @Value("${SUJISTUDY_TRIAL_OCR_MODEL:Qwen/Qwen3-VL-32B-Instruct}")
                                    String trialOcrModel,
                                    @Value("${SUJISTUDY_TRIAL_EMBEDDING_MODEL:BAAI/bge-m3}")
                                    String trialEmbeddingModel) {
        this(users, hasher, tokens, llmConfigs, settingsMapper, authConfig, ffmpegInstaller,
                dataDir, trialGatewayUrl, trialChatModel, trialAsrModel, trialOcrModel, trialEmbeddingModel,
                defaultHttpClient());
    }

    DesktopOnboardingService(UserMapper users, PasswordHasher hasher, TokenService tokens,
                             LlmConfigService llmConfigs, SystemSettingsMapper settingsMapper,
                             AuthConfigService authConfig, FFmpegInstallerService ffmpegInstaller,
                             String dataDir, String trialGatewayUrl, String trialChatModel,
                             String trialAsrModel, String trialOcrModel, String trialEmbeddingModel,
                             HttpClient httpClient) {
        this.users = users;
        this.hasher = hasher;
        this.tokens = tokens;
        this.llmConfigs = llmConfigs;
        this.settingsMapper = settingsMapper;
        this.authConfig = authConfig;
        this.ffmpegInstaller = ffmpegInstaller;
        this.dataDir = parseDataDir(dataDir);
        this.gatewayRoot = normalizeGatewayRoot(trialGatewayUrl);
        this.trialChatModel = defaultModel(trialChatModel, "Qwen/Qwen2.5-72B-Instruct");
        this.trialAsrModel = defaultModel(trialAsrModel, "FunAudioLLM/SenseVoiceSmall");
        this.trialOcrModel = defaultModel(trialOcrModel, "Qwen/Qwen3-VL-32B-Instruct");
        this.trialEmbeddingModel = defaultModel(trialEmbeddingModel, "BAAI/bge-m3");
        this.httpClient = httpClient == null ? defaultHttpClient() : httpClient;
    }

    @Autowired(required = false)
    public void setSamplePackService(SamplePackService samplePackService) {
        this.samplePackService = samplePackService;
    }

    public User ensureDesktopUser() {
        synchronized (userLock) {
            User existing = users.selectByUsername(DESKTOP_USERNAME);
            if (existing != null) {
                return existing;
            }
            byte[] secretBytes = new byte[RANDOM_PASSWORD_BYTES];
            random.nextBytes(secretBytes);
            String randomPassword = Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes);
            User user = new User();
            user.setUsername(DESKTOP_USERNAME);
            user.setRole("ADMIN");
            user.setStatus("ACTIVE");
            user.setPasswordHash(hasher.hash(randomPassword));
            user.setTokenVersion(1);
            try {
                users.insert(user);
            } catch (DuplicateKeyException exception) {
                User created = users.selectByUsername(DESKTOP_USERNAME);
                if (created != null) {
                    return created;
                }
                throw exception;
            }
            if (user.getId() == null) {
                User persisted = users.selectByUsername(DESKTOP_USERNAME);
                if (persisted != null && persisted.getId() != null) {
                    return persisted;
                }
                throw new IllegalStateException("创建桌面本机账户失败");
            }
            return user;
        }
    }

    @Transactional
    public DesktopSession ensureDesktopUserSession() {
        User user = ensureDesktopUser();
        int version = user.effectiveTokenVersion();
        String token = tokens.issue(user.getId(), user.getUsername(), user.getRole(), version);
        String previewToken = tokens.issuePreview(user.getId(), user.getUsername(), user.getRole(), version);
        return new DesktopSession(token, previewToken, AuthController.UserView.from(user), onboardingCompleted());
    }

    public String machineCodeHash() {
        synchronized (stateLock) {
            Path file = dataDir.resolve(MACHINE_ID_FILE);
            if (Files.isRegularFile(file)) {
                try {
                    String stored = Files.readString(file, StandardCharsets.UTF_8).strip()
                            .toLowerCase(Locale.ROOT);
                    if (MACHINE_HASH_PATTERN.matcher(stored).matches()) {
                        return stored;
                    }
                } catch (IOException exception) {
                    LOGGER.warn("读取桌面机器码文件失败，将重新生成：{}", file, exception);
                }
            }
            String generated = generateMachineCodeHash();
            writeAtomically(file, generated);
            return generated;
        }
    }

    public TrialClaimResult claimTrialAndApply(Long userId) {
        requireUserId(userId);
        if (gatewayRoot.isEmpty()) {
            throw new TrialGatewayUnavailableException("未配置公益体验网关地址（SUJISTUDY_TRIAL_GATEWAY_URL），请填写个人 API Key");
        }
        String machineHash = machineCodeHash();
        JsonNode response = requestTrialClaim(machineHash);
        String trialToken = response.path("token").asText("").strip();
        if (trialToken.isEmpty()) {
            throw new TrialGatewayUnavailableException("体验网关未返回有效体验令牌，请稍后重试或填写个人 API Key");
        }
        int remainingUnits = Math.max(0, response.path("remainingUnits").asInt(0));
        int limitUnits = Math.max(0, response.path("limitUnits").asInt(remainingUnits));
        String expiresAt = response.path("expiresAt").asText("");
        JsonNode guides = response.has("guides") ? response.path("guides") : json.createArrayNode();

        String gatewayBaseUrl = gatewayRoot + "/v1";
        Map<ModelCapability, String> models = new EnumMap<>(ModelCapability.class);
        models.put(ModelCapability.CHAT, trialChatModel);
        models.put(ModelCapability.ASR, trialAsrModel);
        models.put(ModelCapability.OCR, trialOcrModel);
        models.put(ModelCapability.EMBEDDING, trialEmbeddingModel);
        for (Map.Entry<ModelCapability, String> entry : models.entrySet()) {
            llmConfigs.save(userId, entry.getKey(), gatewayBaseUrl, entry.getValue(), trialToken);
        }

        synchronized (stateLock) {
            ensureStateLoadedLocked();
            usingTrialGateway = true;
            trialRemainingUnits = remainingUnits;
            trialLimitUnits = limitUnits;
            trialExpiresAt = expiresAt == null ? "" : expiresAt;
            persistStateLocked();
        }
        return new TrialClaimResult(true, remainingUnits, limitUnits, expiresAt, guides, status());
    }

    @Transactional
    public DesktopStatus applyPresetKey(Long userId, String baseUrl, String apiKey, Map<String, String> models) {
        requireUserId(userId);
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("请填写模型地址");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("请填写 API Key");
        }
        Map<ModelCapability, String> selected = new EnumMap<>(ModelCapability.class);
        if (models != null) {
            for (Map.Entry<String, String> entry : models.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null || entry.getValue().isBlank()) {
                    continue;
                }
                ModelCapability capability;
                try {
                    capability = ModelCapability.from(entry.getKey());
                } catch (IllegalArgumentException exception) {
                    continue;
                }
                selected.put(capability, entry.getValue().strip());
            }
        }
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("请至少配置一个模型槽位");
        }
        String url = baseUrl.strip();
        String key = apiKey.strip();
        for (ModelCapability capability : ModelCapability.values()) {
            String model = selected.get(capability);
            if (model != null) {
                llmConfigs.save(userId, capability, url, model, key);
            }
        }
        synchronized (stateLock) {
            ensureStateLoadedLocked();
            usingTrialGateway = false;
            persistStateLocked();
        }
        return status();
    }

    @Transactional
    public DesktopStatus completeOnboarding() {
        AuthConfigService.Config current = authConfig == null ? null : authConfig.config();
        SystemSettings existing = settingsMapper.find();
        SystemSettings next = new SystemSettings();
        next.setId(1);
        next.setInitialized(true);
        next.setDeployMode("desktop");
        if (existing != null) {
            String registrationMode = existing.getRegistrationMode();
            next.setRegistrationMode(registrationMode == null || registrationMode.isBlank()
                    ? (current == null ? "open" : current.registrationMode())
                    : registrationMode);
            next.setAllowedEmailDomains(existing.getAllowedEmailDomains() == null
                    ? (current == null ? "" : AuthConfigService.formatDomains(current.allowedEmailDomains()))
                    : existing.getAllowedEmailDomains());
            next.setDefaultDailyQuota(existing.getDefaultDailyQuota());
            next.setEmailVerifyEnabled(existing.isEmailVerifyEnabled());
        } else if (current != null) {
            next.setRegistrationMode(current.registrationMode());
            next.setAllowedEmailDomains(AuthConfigService.formatDomains(current.allowedEmailDomains()));
            next.setDefaultDailyQuota(current.defaultDailyQuota());
            next.setEmailVerifyEnabled(current.emailVerifyEnabled());
        } else {
            next.setRegistrationMode("open");
            next.setAllowedEmailDomains("");
            next.setDefaultDailyQuota(20);
        }
        settingsMapper.upsert(next);
        if (authConfig != null) {
            authConfig.apply(next);
        }
        synchronized (stateLock) {
            ensureStateLoadedLocked();
            onboardingCompleted = true;
            persistStateLocked();
        }
        if (samplePackService != null) {
            try {
                User user = ensureDesktopUser();
                if (user != null && user.getId() != null) {
                    samplePackService.ensureSamplePack(user.getId());
                }
            } catch (RuntimeException exception) {
                LOGGER.warn("桌面端预置示例课程包失败", exception);
            }
        }
        return status();
    }

    public DesktopStatus status() {
        ensureStateLoaded();
        AuthConfigService.Config current = authConfig == null ? null : authConfig.config();
        String deployMode = current != null && current.deployMode() != null && !current.deployMode().isBlank()
                ? current.deployMode() : "desktop";
        boolean databaseInitialized = current != null && current.initialized();
        boolean usingTrial;
        int remainingUnits;
        int limitUnits;
        boolean stateOnboarded;
        synchronized (stateLock) {
            usingTrial = usingTrialGateway;
            remainingUnits = trialRemainingUnits;
            limitUnits = trialLimitUnits;
            stateOnboarded = onboardingCompleted;
        }
        boolean modelsConfigured = resolveModelsConfigured();
        FFmpegInstallerService.Status ffmpegStatus = ffmpegInstaller == null ? null : ffmpegInstaller.status();
        return new DesktopStatus(
                deployMode,
                dataDir.toString(),
                databaseInitialized || stateOnboarded,
                usingTrial,
                !gatewayRoot.isEmpty(),
                gatewayRoot,
                remainingUnits,
                limitUnits,
                machineCodeHash(),
                modelsConfigured,
                ffmpegStatus
        );
    }

    public boolean onboardingCompleted() {
        ensureStateLoaded();
        AuthConfigService.Config current = authConfig == null ? null : authConfig.config();
        if (current != null && current.initialized()) {
            return true;
        }
        synchronized (stateLock) {
            return onboardingCompleted;
        }
    }

    private JsonNode requestTrialClaim(String machineHash) {
        URI uri;
        try {
            uri = URI.create(gatewayRoot + "/trial/claim");
        } catch (IllegalArgumentException exception) {
            throw new TrialGatewayUnavailableException("体验网关地址无效，请检查配置或填写个人 API Key", exception);
        }
        String payload;
        try {
            payload = json.writeValueAsString(Map.of("machineCodeHash", machineHash));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法序列化体验领取请求", exception);
        }
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(GATEWAY_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new TrialGatewayUnavailableException("连接体验网关被中断，请重试或填写个人 API Key", exception);
        } catch (IOException | IllegalArgumentException exception) {
            throw new TrialGatewayUnavailableException("无法连接体验网关，请检查网络或填写个人 API Key", exception);
        }
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            String detail = gatewayErrorDetail(response.body());
            throw new TrialGatewayUnavailableException(
                    "体验网关领取失败（HTTP " + status + "）" + detail);
        }
        try {
            JsonNode parsed = json.readTree(response.body());
            if (parsed == null || !parsed.isObject()) {
                throw new TrialGatewayUnavailableException("体验网关返回了无效响应");
            }
            return parsed;
        } catch (JsonProcessingException exception) {
            throw new TrialGatewayUnavailableException("体验网关返回了无效响应", exception);
        }
    }

    private String gatewayErrorDetail(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode parsed = json.readTree(body);
            String code = parsed.path("code").asText("");
            String message = parsed.path("message").asText("");
            if (code.isBlank() && message.isBlank()) {
                return "";
            }
            if (message.isBlank()) {
                return "：" + code;
            }
            return code.isBlank() ? "：" + message : "：" + code + " - " + message;
        } catch (JsonProcessingException exception) {
            return "";
        }
    }

    private boolean resolveModelsConfigured() {
        if (users == null || llmConfigs == null) {
            return false;
        }
        User desktopUser = users.selectByUsername(DESKTOP_USERNAME);
        if (desktopUser == null || desktopUser.getId() == null) {
            return false;
        }
        LlmConfigService.AllConfigView view;
        try {
            view = llmConfigs.viewAll(desktopUser.getId());
        } catch (RuntimeException exception) {
            LOGGER.warn("读取桌面用户模型配置失败：{}", exception.getMessage());
            return false;
        }
        if (view == null) {
            return false;
        }
        if (view.configured()) {
            return true;
        }
        LlmConfigService.SlotsView slots = view.slots();
        return slots != null && (configured(slots.chat()) || configured(slots.asr())
                || configured(slots.ocr()) || configured(slots.embedding()));
    }

    private static boolean configured(LlmConfigService.ConfigView view) {
        return view != null && view.configured();
    }

    private void ensureStateLoaded() {
        synchronized (stateLock) {
            ensureStateLoadedLocked();
        }
    }

    private void ensureStateLoadedLocked() {
        if (stateLoaded) {
            return;
        }
        Path file = dataDir.resolve(STATE_FILE);
        if (Files.isRegularFile(file)) {
            Properties properties = new Properties();
            try (InputStream in = Files.newInputStream(file)) {
                properties.load(in);
            } catch (IOException exception) {
                LOGGER.warn("读取桌面状态文件失败，将使用默认状态：{}", file, exception);
            }
            usingTrialGateway = Boolean.parseBoolean(properties.getProperty("usingTrialGateway", "false"));
            trialRemainingUnits = parseInt(properties.getProperty("trialRemainingUnits"), 0);
            trialLimitUnits = parseInt(properties.getProperty("trialLimitUnits"), 0);
            trialExpiresAt = properties.getProperty("trialExpiresAt", "");
            onboardingCompleted = Boolean.parseBoolean(properties.getProperty("onboardingCompleted", "false"));
        }
        stateLoaded = true;
    }

    private void persistStateLocked() {
        Properties properties = new Properties();
        properties.setProperty("usingTrialGateway", Boolean.toString(usingTrialGateway));
        properties.setProperty("trialRemainingUnits", Integer.toString(trialRemainingUnits));
        properties.setProperty("trialLimitUnits", Integer.toString(trialLimitUnits));
        properties.setProperty("trialExpiresAt", trialExpiresAt == null ? "" : trialExpiresAt);
        properties.setProperty("onboardingCompleted", Boolean.toString(onboardingCompleted));
        Path file = dataDir.resolve(STATE_FILE);
        Path temp = null;
        try {
            Files.createDirectories(dataDir);
            temp = Files.createTempFile(dataDir, ".desktop-state-", ".tmp");
            try (OutputStream out = Files.newOutputStream(temp)) {
                properties.store(out, "SujiStudyAI desktop non-sensitive state");
            }
            moveReplacing(temp, file);
        } catch (IOException exception) {
            throw new IllegalStateException("写入桌面状态文件失败：" + file, exception);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 临时文件在系统清理时删除。
                }
            }
        }
    }

    private String generateMachineCodeHash() {
        String osInfo = String.join("|",
                System.getProperty("os.name", ""),
                System.getProperty("os.version", ""),
                System.getProperty("os.arch", ""));
        byte[] salt = new byte[MACHINE_SALT_BYTES];
        random.nextBytes(salt);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(osInfo.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(salt);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前运行环境缺少 SHA-256 支持", exception);
        }
    }

    private void writeAtomically(Path file, String content) {
        Path temp = null;
        try {
            Files.createDirectories(file.getParent());
            temp = Files.createTempFile(file.getParent(), ".desktop-machine-", ".tmp");
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            moveReplacing(temp, file);
        } catch (IOException exception) {
            throw new IllegalStateException("写入桌面机器码文件失败：" + file, exception);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 临时文件在系统清理时删除。
                }
            }
        }
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void requireUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("用户未登录或账号无效");
        }
    }

    private static int parseInt(String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static String defaultModel(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static Path parseDataDir(String value) {
        String effective = value == null ? "" : value.strip();
        if (effective.isEmpty()) {
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                effective = Paths.get(localAppData, "SujiStudyAI").toString();
            } else {
                effective = Paths.get(System.getProperty("user.home", "."), ".sujistudy").toString();
            }
        }
        return Paths.get(effective).toAbsolutePath().normalize();
    }

    private static String normalizeGatewayRoot(String raw) {
        String value = raw == null ? "" : raw.strip();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.endsWith("/trial/claim")) {
            value = value.substring(0, value.length() - "/trial/claim".length());
            while (value.endsWith("/")) {
                value = value.substring(0, value.length() - 1);
            }
        }
        if (value.endsWith("/v1")) {
            value = value.substring(0, value.length() - 3);
            while (value.endsWith("/")) {
                value = value.substring(0, value.length() - 1);
            }
        }
        return value;
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public record DesktopSession(String token, String previewToken, AuthController.UserView user,
                                 boolean onboardingCompleted) {
    }

    public record TrialClaimResult(boolean claimed, int remainingUnits, int limitUnits, String expiresAt,
                                   JsonNode guides, DesktopStatus status) {
    }

    public record DesktopStatus(String deployMode, String dataDir, boolean onboardingCompleted,
                                boolean usingTrialGateway, boolean trialGatewayConfigured,
                                String trialGatewayUrl, int trialRemainingUnits, int trialLimitUnits,
                                String machineCodeHash, boolean modelsConfigured,
                                FFmpegInstallerService.Status ffmpeg) {
    }

    public static class TrialGatewayUnavailableException extends RuntimeException {
        public static final String CODE = "TRIAL_GATEWAY_UNAVAILABLE";

        public TrialGatewayUnavailableException(String message) {
            super(message);
        }

        public TrialGatewayUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
