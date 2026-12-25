package com.sujistudy.auth;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.sujistudy.controller.LlmConfigController.SaveRequest;
import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.lock.LocalRowLockManager;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.service.UpdateCheckService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/setup")
public class SetupController {

    private static final int USERNAME_LIMIT = 64;
    private static final int MIN_PASSWORD_LENGTH = 8;

    private final SystemSettingsMapper settingsMapper;
    private final UserMapper users;
    private final PasswordHasher hasher;
    private final TokenService tokens;
    private final AuthConfigService authConfig;
    private final LlmConfigService llmConfigs;
    private final String icpNumber;
    private LocalRowLockManager localRowLockManager = LocalRowLockManager.withoutLocking();
    private UpdateCheckService updateCheckService;

    public SetupController(SystemSettingsMapper settingsMapper,
                           UserMapper users,
                           PasswordHasher hasher,
                           TokenService tokens,
                           AuthConfigService authConfig,
                           LlmConfigService llmConfigs) {
        this(settingsMapper, users, hasher, tokens, authConfig, llmConfigs, "");
    }

    @Autowired
    public SetupController(SystemSettingsMapper settingsMapper,
                           UserMapper users,
                           PasswordHasher hasher,
                           TokenService tokens,
                           AuthConfigService authConfig,
                           LlmConfigService llmConfigs,
                           @Value("${SUJISTUDY_ICP_NUMBER:}") String icpNumber) {
        this.settingsMapper = settingsMapper;
        this.users = users;
        this.hasher = hasher;
        this.tokens = tokens;
        this.authConfig = authConfig;
        this.llmConfigs = llmConfigs;
        this.icpNumber = icpNumber == null ? "" : icpNumber.strip();
    }

    @Autowired(required = false)
    public void setLocalRowLockManager(LocalRowLockManager localRowLockManager) {
        if (localRowLockManager != null) {
            this.localRowLockManager = localRowLockManager;
        }
    }

    @Autowired(required = false)
    public void setUpdateCheckService(UpdateCheckService updateCheckService) {
        this.updateCheckService = updateCheckService;
    }

    @GetMapping("/update-check")
    public ResponseEntity<UpdateCheckService.UpdateCheckResult> updateCheck(
            @RequestParam(defaultValue = "false") boolean force) {
        UpdateCheckService.UpdateCheckResult result = updateCheckService == null
                ? UpdateCheckService.disabled("unknown", "更新检测服务未启用")
                : updateCheckService.check(force);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @GetMapping("/status")
    public SetupStatusResponse status() {
        AuthConfigService.Config current = authConfig.config();
        return new SetupStatusResponse(
                current.initialized(),
                current.deployMode(),
                current.registrationMode(),
                current.allowedEmailDomains(),
                current.defaultDailyQuota(),
                current.emailVerifyEnabled(),
                icpNumber
        );
    }

    @PostMapping("/initialize")
    @Transactional
    public ResponseEntity<InitializeResponse> initialize(@RequestBody InitializeRequest request) {
        String deployMode = AuthConfigService.normalizeDeployMode(request.deployMode());
        String adminUsername = validateUsername(request.adminUsername());
        validatePassword(request.adminPassword());
        String adminEmail = validateAdminEmail(deployMode, request.adminEmail());

        List<String> domains = new ArrayList<>();
        if (request.allowedEmailDomains() != null) {
            request.allowedEmailDomains().stream()
                    .map(AuthConfigService::normalize)
                    .filter(domain -> !domain.isEmpty())
                    .distinct()
                    .forEach(domains::add);
        }
        if (adminEmail != null) {
            String domain = AuthConfigService.emailDomain(adminEmail);
            if (!domain.isEmpty() && !domains.contains(domain)) {
                domains.add(domain);
            }
        }

        String registrationMode = (request.registrationMode() == null || request.registrationMode().isBlank())
                ? ("cloud".equals(deployMode) ? "jlu-email" : "open")
                : AuthConfigService.normalizeRegistrationMode(request.registrationMode());
        boolean emailVerifyEnabled = Boolean.TRUE.equals(request.emailVerifyEnabled());

        int defaultDailyQuota = request.defaultDailyQuota() == null ? 20 : request.defaultDailyQuota();
        if (defaultDailyQuota < 0) {
            throw new IllegalArgumentException("默认每日额度不能小于 0");
        }

        settingsMapper.ensureRow();
        SystemSettings locked;
        if (localRowLockManager.supportsSelectForUpdate()) {
            locked = settingsMapper.lockRow();
        } else {
            localRowLockManager.lockRow("system_settings", 1);
            locked = settingsMapper.find();
        }
        if ((locked != null && locked.isInitialized()) || users.selectCount(null) > 0) {
            throw new AlreadyInitializedException("系统已完成初始化");
        }

        User admin = new User();
        admin.setUsername(adminUsername);
        admin.setEmail(adminEmail);
        admin.setPasswordHash(hasher.hash(request.adminPassword()));
        admin.setRole("ADMIN");
        admin.setStatus("ACTIVE");
        try {
            users.insert(admin);
        } catch (DuplicateKeyException exception) {
            throw new AlreadyInitializedException("管理员账号已存在");
        }

        SystemSettings settings = new SystemSettings();
        settings.setId(1);
        settings.setInitialized(true);
        settings.setDeployMode(deployMode);
        settings.setRegistrationMode(registrationMode);
        settings.setAllowedEmailDomains(AuthConfigService.formatDomains(domains));
        settings.setDefaultDailyQuota(defaultDailyQuota);
        settings.setEmailVerifyEnabled(emailVerifyEnabled);
        settingsMapper.upsert(settings);

        saveInitialModels(request.models());

        AuthConfigService.Config config = authConfig.applyAfterCommit(settings);
        int tokenVersion = admin.effectiveTokenVersion();
        String token = tokens.issue(admin.getId(), admin.getUsername(), admin.getRole(), tokenVersion);
        String previewToken = tokens.issuePreview(admin.getId(), admin.getUsername(), admin.getRole(),
                tokenVersion);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new InitializeResponse(token, AuthController.UserView.from(admin), config, previewToken));
    }

    private void saveInitialModels(ModelSlotsInput models) {
        if (models == null) {
            return;
        }
        saveIfPresent(ModelCapability.CHAT, models.chat());
        saveIfPresent(ModelCapability.ASR, models.asr());
        saveIfPresent(ModelCapability.OCR, models.ocr());
        saveIfPresent(ModelCapability.EMBEDDING, models.embedding());
    }

    private void saveIfPresent(ModelCapability capability, SaveRequest slot) {
        if (slot == null) {
            return;
        }
        boolean hasAny = (slot.baseUrl() != null && !slot.baseUrl().isBlank())
                || (slot.model() != null && !slot.model().isBlank())
                || (slot.apiKey() != null && !slot.apiKey().isBlank());
        if (!hasAny) {
            return;
        }
        llmConfigs.saveSystem(capability, slot.baseUrl(), slot.model(), slot.apiKey());
    }

    private static String validateUsername(String username) {
        String name = username == null ? "" : username.strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > USERNAME_LIMIT) {
            throw new IllegalArgumentException("管理员用户名必须为 1 到 64 个字符");
        }
        return name;
    }

    private static void validatePassword(String password) {
        if (password == null || password.isBlank()
                || password.codePointCount(0, password.length()) < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("管理员密码至少 8 位");
        }
    }

    private static String validateAdminEmail(String deployMode, String rawEmail) {
        String email = (rawEmail == null || rawEmail.isBlank()) ? null : AuthConfigService.normalize(rawEmail);
        if ("cloud".equals(deployMode)) {
            if (email == null || !AuthConfigService.isValidEmailSyntax(email)) {
                throw new IllegalArgumentException("云端模式必须提供有效的管理员邮箱");
            }
        } else if (email != null && !AuthConfigService.isValidEmailSyntax(email)) {
            throw new IllegalArgumentException("管理员邮箱格式无效");
        }
        return email;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidArgument(IllegalArgumentException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(AlreadyInitializedException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> alreadyInitialized(AlreadyInitializedException exception) {
        return Map.of("error", exception.getMessage());
    }

    private static final class AlreadyInitializedException extends RuntimeException {
        private AlreadyInitializedException(String message) {
            super(message);
        }
    }

    public record SetupStatusResponse(
            boolean initialized,
            String deployMode,
            String registrationMode,
            List<String> allowedEmailDomains,
            int defaultDailyQuota,
            boolean emailVerifyEnabled,
            String icpNumber) {
        public SetupStatusResponse(boolean initialized, String deployMode, String registrationMode,
                                   List<String> allowedEmailDomains, int defaultDailyQuota) {
            this(initialized, deployMode, registrationMode, allowedEmailDomains, defaultDailyQuota, false, "");
        }

        public SetupStatusResponse(boolean initialized, String deployMode, String registrationMode,
                                   List<String> allowedEmailDomains, int defaultDailyQuota,
                                   boolean emailVerifyEnabled) {
            this(initialized, deployMode, registrationMode, allowedEmailDomains, defaultDailyQuota,
                    emailVerifyEnabled, "");
        }
    }

    public record InitializeRequest(
            String deployMode,
            String adminUsername,
            String adminEmail,
            String adminPassword,
            String registrationMode,
            @JsonDeserialize(using = DomainListDeserializer.class) List<String> allowedEmailDomains,
            Integer defaultDailyQuota,
            ModelSlotsInput models,
            Boolean emailVerifyEnabled) {
        public InitializeRequest(String deployMode, String adminUsername, String adminEmail, String adminPassword,
                                 String registrationMode, List<String> allowedEmailDomains, Integer defaultDailyQuota,
                                 ModelSlotsInput models) {
            this(deployMode, adminUsername, adminEmail, adminPassword, registrationMode, allowedEmailDomains,
                    defaultDailyQuota, models, null);
        }
    }

    public record ModelSlotsInput(
            SaveRequest chat,
            SaveRequest asr,
            SaveRequest ocr,
            SaveRequest embedding) {
    }

    public record InitializeResponse(
            String token,
            AuthController.UserView user,
            AuthConfigService.Config config,
            String previewToken) {
        public InitializeResponse(String token, AuthController.UserView user, AuthConfigService.Config config) {
            this(token, user, config, null);
        }
    }
}
