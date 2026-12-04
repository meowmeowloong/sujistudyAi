package com.sujistudy.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.sujistudy.auth.AdminAuditService.Action;
import com.sujistudy.controller.LlmConfigController.SaveRequest;
import com.sujistudy.entity.User;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.LlmConfigService.SlotsView;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.llm.ModelConnectivityService;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.rag.MaterialIndexService;
import com.sujistudy.service.QuotaService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final UserMapper users;
    private final PasswordHasher hasher;
    private final RegistrationService registration;
    private final MaterialMapper materials;
    private final MaterialIndexService materialIndexService;
    private final AuthConfigService authConfig;
    private final SystemSettingsService systemSettings;
    private final LlmConfigService llmConfigs;
    private final ModelConnectivityService connectivity;
    private final QuotaService quota;
    private final UserLlmConfigMapper userLlmConfigs;
    private final AdminAuditService audit;
    private final TokenService tokens;
    private final String adminToken;

    public AdminController(UserMapper users, PasswordHasher hasher, RegistrationService registration, String adminToken) {
        this(users, hasher, registration, null, null, null, null, null, null, null, null, adminToken);
    }

    public AdminController(UserMapper users, PasswordHasher hasher, RegistrationService registration,
                           MaterialMapper materials, MaterialIndexService materialIndexService, String adminToken) {
        this(users, hasher, registration, materials, materialIndexService,
                null, null, null, null, null, null, adminToken);
    }

    public AdminController(UserMapper users,
                           PasswordHasher hasher,
                           RegistrationService registration,
                           MaterialMapper materials,
                           MaterialIndexService materialIndexService,
                           AuthConfigService authConfig,
                           SystemSettingsService systemSettings,
                           LlmConfigService llmConfigs,
                           ModelConnectivityService connectivity,
                           QuotaService quota,
                           UserLlmConfigMapper userLlmConfigs,
                           String adminToken) {
        this(users, hasher, registration, materials, materialIndexService, authConfig, systemSettings, llmConfigs,
                connectivity, quota, userLlmConfigs, null, adminToken);
    }

    public AdminController(UserMapper users,
                           PasswordHasher hasher,
                           RegistrationService registration,
                           MaterialMapper materials,
                           MaterialIndexService materialIndexService,
                           AuthConfigService authConfig,
                           SystemSettingsService systemSettings,
                           LlmConfigService llmConfigs,
                           ModelConnectivityService connectivity,
                           QuotaService quota,
                           UserLlmConfigMapper userLlmConfigs,
                           AdminAuditService audit,
                           String adminToken) {
        this(users, hasher, registration, materials, materialIndexService, authConfig, systemSettings, llmConfigs,
                connectivity, quota, userLlmConfigs, audit, null, adminToken);
    }

    @Autowired
    public AdminController(UserMapper users,
                           PasswordHasher hasher,
                           RegistrationService registration,
                           MaterialMapper materials,
                           MaterialIndexService materialIndexService,
                           AuthConfigService authConfig,
                           SystemSettingsService systemSettings,
                           LlmConfigService llmConfigs,
                           ModelConnectivityService connectivity,
                           QuotaService quota,
                           UserLlmConfigMapper userLlmConfigs,
                           AdminAuditService audit,
                           TokenService tokens,
                           @Value("${SUJISTUDY_ADMIN_TOKEN:}") String adminToken) {
        this.users = users;
        this.hasher = hasher;
        this.registration = registration;
        this.materials = materials;
        this.materialIndexService = materialIndexService;
        this.authConfig = authConfig;
        this.systemSettings = systemSettings;
        this.llmConfigs = llmConfigs;
        this.connectivity = connectivity;
        this.quota = quota;
        this.userLlmConfigs = userLlmConfigs;
        this.audit = audit;
        this.tokens = tokens;
        this.adminToken = adminToken == null ? "" : adminToken;
    }

    @GetMapping("/settings")
    public ResponseEntity<?> getSettings(@RequestHeader(value = "X-Admin-Token", required = false) String token) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        return ResponseEntity.ok(buildSettingsView(authConfig.config()));
    }

    @PutMapping("/settings")
    @Transactional
    public ResponseEntity<?> updateSettings(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                            @RequestBody UpdateSettingsRequest request) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        if (systemSettings == null) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "系统设置服务未初始化");
        }
        var config = systemSettings.updateSettings(request.deployMode(), request.registrationMode(),
                request.allowedEmailDomains(), request.defaultDailyQuota(), request.emailVerifyEnabled());
        recordAudit(auth, Action.SETTINGS_UPDATED, "1",
                "部署模式：%s，注册模式：%s，邮箱白名单：%d 项，默认每日额度：%d，邮箱验证码：%s"
                        .formatted(config.deployMode(), config.registrationMode(), config.allowedEmailDomains().size(),
                                config.defaultDailyQuota(), config.emailVerifyEnabled() ? "开启" : "关闭"));
        return ResponseEntity.ok(buildSettingsView(config));
    }

    @PutMapping("/models/{capability}")
    @Transactional
    public ResponseEntity<?> saveSystemModel(@PathVariable String capability,
                                             @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                             @RequestBody SaveRequest request) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        ModelCapability slot = ModelCapability.from(capability);
        llmConfigs.saveSystem(slot, request.baseUrl(), request.model(), request.apiKey());
        recordAudit(auth, Action.SYSTEM_MODEL_SAVED, slot.name(), "保存共享模型配置");
        return ResponseEntity.ok(llmConfigs.viewAllSystem());
    }

    @DeleteMapping("/models/{capability}")
    @Transactional
    public ResponseEntity<?> deleteSystemModel(@PathVariable String capability,
                                               @RequestHeader(value = "X-Admin-Token", required = false) String token) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        ModelCapability slot = ModelCapability.from(capability);
        llmConfigs.deleteSystem(slot);
        recordAudit(auth, Action.SYSTEM_MODEL_DELETED, slot.name(), "删除共享模型配置");
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/models/{capability}/test")
    public ResponseEntity<?> testSystemModel(@PathVariable String capability,
                                             @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                             @RequestBody SaveRequest request) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        return ResponseEntity.ok(connectivity.testSystem(ModelCapability.from(capability),
                request.baseUrl(), request.model(), request.apiKey()));
    }

    @GetMapping("/users")
    public ResponseEntity<?> listUsers(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                       @RequestParam(value = "q", required = false) String q,
                                       @RequestParam(value = "page", defaultValue = "1") int page,
                                       @RequestParam(value = "size", defaultValue = "20") int size) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        int safePage = Math.max(1, page);
        int safeSize = normalizePageSize(size);
        String escapedKeyword = escapeLike(q);
        long total = users.countByKeyword(escapedKeyword);
        long rawOffset = (long) (safePage - 1) * safeSize;
        if (rawOffset >= total || rawOffset > Integer.MAX_VALUE) {
            return ResponseEntity.ok(new UserPageView(List.of(), total, safePage, safeSize));
        }
        List<AdminUserView> items = users.searchPage(escapedKeyword, (int) rawOffset, safeSize).stream()
                .map(this::toAdminUserView)
                .toList();
        return ResponseEntity.ok(new UserPageView(items, total, safePage, safeSize));
    }

    @GetMapping("/audit-logs")
    public ResponseEntity<?> listAuditLogs(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestParam(value = "action", required = false) String action,
            @RequestParam(value = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(value = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        if (audit == null) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "操作审计服务未初始化");
        }
        return ResponseEntity.ok(audit.page(action, from, to, Math.max(1, page), normalizePageSize(size)));
    }

    @PostMapping("/users")
    @Transactional
    public ResponseEntity<?> createUser(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                        @RequestBody CreateUserRequest request) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }

        try {
            User user = registration.createByAdmin(request.username(), request.email(), request.password(),
                    request.role(), request.dailyQuotaOverride());
            recordAudit(auth, Action.USER_CREATED, user.getId() == null ? null : user.getId().toString(),
                    "创建账号，角色：%s，个人每日限额：%s".formatted(user.getRole(), quotaLabel(user.getDailyQuotaOverride())));
            return ResponseEntity.status(HttpStatus.CREATED).body(toAdminUserView(user));
        } catch (RegistrationService.RegistrationException exception) {
            return error(exception.status(), exception.getMessage());
        }
    }

    @PatchMapping("/users/{id}")
    @Transactional
    public ResponseEntity<?> updateUser(@PathVariable("id") Long id,
                                        @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                        @RequestBody UpdateUserRequest request) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        User target = users.selectById(id);
        if (target == null) {
            return error(HttpStatus.NOT_FOUND, "用户不存在");
        }

        String nextStatus = normalizeStatus(request.status());
        String nextRole = normalizeRole(request.role());
        boolean clearQuota = Boolean.TRUE.equals(request.clearQuotaOverride());
        Integer nextQuotaOverride = clearQuota ? null : request.dailyQuotaOverride();
        if (nextQuotaOverride != null && nextQuotaOverride < -1) {
            return error(HttpStatus.BAD_REQUEST, "个人每日限额不能小于 -1");
        }

        if (auth.actingAdminId() != null && auth.actingAdminId().equals(id) && "DISABLED".equals(nextStatus)) {
            return error(HttpStatus.BAD_REQUEST, "不能禁用当前登录的管理员账号");
        }

        boolean wasActiveAdmin = "ADMIN".equals(target.getRole())
                && (target.getStatus() == null || "ACTIVE".equalsIgnoreCase(target.getStatus()));
        String effectiveRole = nextRole != null ? nextRole : target.getRole();
        String effectiveStatus = nextStatus != null ? nextStatus
                : (target.getStatus() == null ? "ACTIVE" : target.getStatus());
        boolean remainsActiveAdmin = "ADMIN".equals(effectiveRole) && "ACTIVE".equalsIgnoreCase(effectiveStatus);
        if (wasActiveAdmin && !remainsActiveAdmin && users.countActiveAdmins() <= 1) {
            return error(HttpStatus.BAD_REQUEST, "不能禁用或降级最后一个启用中的管理员");
        }

        if (nextStatus != null || nextRole != null || clearQuota || nextQuotaOverride != null) {
            users.updateAdminFields(id, nextStatus, nextRole, nextQuotaOverride, clearQuota);
            if ("DISABLED".equals(nextStatus) && users.incrementTokenVersion(id) == 0) {
                throw new IllegalStateException("账号会话撤销失败");
            }
        }

        List<String> changes = new ArrayList<>(3);
        if (nextStatus != null) {
            target.setStatus(nextStatus);
            changes.add("状态：" + ("DISABLED".equals(nextStatus) ? "禁用" : "启用"));
        }
        if (nextRole != null) {
            target.setRole(nextRole);
            changes.add("角色：" + nextRole);
        }
        if (clearQuota) {
            target.setDailyQuotaOverride(null);
        } else if (nextQuotaOverride != null) {
            target.setDailyQuotaOverride(nextQuotaOverride);
        }
        if (clearQuota || nextQuotaOverride != null) {
            changes.add("个人每日限额：" + quotaLabel(nextQuotaOverride));
        }
        if (!changes.isEmpty()) {
            recordAudit(auth, Action.USER_UPDATED, id.toString(), String.join("，", changes));
        }
        User refreshed = users.selectById(id);
        return ResponseEntity.ok(toAdminUserView(refreshed != null ? refreshed : target));
    }

    @PostMapping("/users/{id}/quota/reset")
    @Transactional
    public ResponseEntity<?> resetQuota(@PathVariable("id") Long id,
                                        @RequestHeader(value = "X-Admin-Token", required = false) String token) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        if (users.selectById(id) == null) {
            return error(HttpStatus.NOT_FOUND, "用户不存在");
        }
        quota.resetTodayUsage(id);
        recordAudit(auth, Action.USER_QUOTA_RESET, id.toString(), "清零今日用量");
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/users/{id}/password")
    @Transactional
    public ResponseEntity<?> resetPassword(@PathVariable("id") Long id,
                                           @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                           @RequestBody PasswordRequest request) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        if (request.password() == null || request.password().isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "密码不能为空");
        }

        int updated = users.updatePasswordHash(id, hasher.hash(request.password()));
        if (updated == 0) {
            return error(HttpStatus.NOT_FOUND, "用户不存在");
        }
        if (tokens != null && auth.actingAdminId() != null && auth.actingAdminId().equals(id)) {
            User user = users.selectById(id);
            if (user == null) {
                throw new IllegalStateException("重置密码后未找到当前管理员");
            }
            int version = user.effectiveTokenVersion();
            String sessionToken = tokens.issue(id, user.getUsername(), user.getRole(), version);
            String previewToken = tokens.issuePreview(id, user.getUsername(), user.getRole(), version);
            recordAudit(auth, Action.USER_PASSWORD_RESET, id.toString(),
                    "重置当前管理员密码并刷新当前窗口会话，此前的历史登录凭证已失效");
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                    "selfSessionRefreshed", true, "token", sessionToken, "previewToken", previewToken));
        }
        recordAudit(auth, Action.USER_PASSWORD_RESET, id.toString(), "重置密码并使此前的全部历史登录凭证失效");
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/users/{id}/revoke-tokens")
    @Transactional
    public ResponseEntity<?> revokeTokens(@PathVariable("id") Long id,
                                          @RequestHeader(value = "X-Admin-Token", required = false) String token) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        if (users.incrementTokenVersion(id) == 0) {
            return error(HttpStatus.NOT_FOUND, "用户不存在");
        }
        recordAudit(auth, Action.USER_TOKENS_REVOKED, id.toString(), "撤销账号的全部会话");
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/materials/{id}/index")
    public ResponseEntity<?> indexMaterial(@PathVariable("id") Long id,
                                           @RequestHeader(value = "X-Admin-Token", required = false) String token) {
        var auth = authorize(token);
        if (auth.denied() != null) {
            return auth.denied();
        }
        if (materials.selectById(id) == null) {
            return error(HttpStatus.NOT_FOUND, "材料不存在");
        }

        return ResponseEntity.ok(Map.of("materialId", id, "chunks", materialIndexService.indexMaterial(id)));
    }

    private AuthResult authorize(String token) {
        if (token != null && !token.isBlank()) {
            if (adminToken.isBlank()) {
                return AuthResult.denied(error(HttpStatus.SERVICE_UNAVAILABLE, "未配置管理员令牌"));
            }
            if (!MessageDigest.isEqual(adminToken.getBytes(StandardCharsets.UTF_8),
                    token.getBytes(StandardCharsets.UTF_8))) {
                return AuthResult.denied(error(HttpStatus.UNAUTHORIZED, "管理员令牌无效"));
            }
            return AuthResult.allowed(null, "管理员令牌");
        }

        Long currentUserId = UserContext.current();
        if (currentUserId != null) {
            User actor = users.selectById(currentUserId);
            if (actor == null) {
                return AuthResult.denied(error(HttpStatus.UNAUTHORIZED, "未登录或登录已过期"));
            }
            if (actor.getStatus() != null && !"ACTIVE".equalsIgnoreCase(actor.getStatus())) {
                return AuthResult.denied(ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .body(Map.of("error", "账户已被禁用，请联系管理员", "code", "ACCOUNT_DISABLED")));
            }
            if (!"ADMIN".equals(actor.getRole())) {
                return AuthResult.denied(error(HttpStatus.FORBIDDEN, "需要管理员权限"));
            }
            return AuthResult.allowed(actor.getId(), actor.getUsername());
        }

        if (!adminToken.isBlank()) {
            return AuthResult.denied(error(HttpStatus.UNAUTHORIZED, "管理员令牌无效"));
        }
        return AuthResult.denied(error(HttpStatus.UNAUTHORIZED, "未登录或缺少管理员凭证"));
    }

    private AdminSettingsView buildSettingsView(AuthConfigService.Config current) {
        SlotsView models = llmConfigs == null
                ? new SlotsView(new LlmConfigService.ConfigView(false, null, null, null),
                new LlmConfigService.ConfigView(false, null, null, null),
                new LlmConfigService.ConfigView(false, null, null, null),
                new LlmConfigService.ConfigView(false, null, null, null))
                : llmConfigs.viewAllSystem();
        return new AdminSettingsView(
                current.deployMode(),
                current.registrationMode(),
                current.allowedEmailDomains(),
                current.defaultDailyQuota(),
                current.emailVerifyEnabled(),
                models
        );
    }

    private void recordAudit(AuthResult auth, Action action, String targetId, String summary) {
        if (audit != null) {
            audit.record(auth.actingAdminId(), auth.actingAdminUsername(), action, targetId, summary);
        }
    }

    private static int normalizePageSize(int size) {
        return size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
    }

    private static String quotaLabel(Integer quota) {
        if (quota == null) {
            return "沿用默认额度";
        }
        return quota < 0 ? "不限" : quota.toString();
    }

    private AdminUserView toAdminUserView(User user) {
        String status = user.getStatus() == null ? "ACTIVE" : user.getStatus();
        QuotaService.QuotaStatus quotaStatus = quota != null
                ? quota.status(user.getId())
                : new QuotaService.QuotaStatus(0, 0, 0, true);
        Integer effectiveDailyQuota = quotaStatus.unlimited() ? null : quotaStatus.limit();
        boolean hasOwnChatKey = userLlmConfigs != null
                && userLlmConfigs.findByUserAndCapability(user.getId(), ModelCapability.CHAT.name()) != null;
        return new AdminUserView(
                user.getId(),
                user.getUsername(),
                user.getEmail(),
                user.getRole(),
                status,
                user.getDailyQuotaOverride(),
                effectiveDailyQuota,
                quotaStatus.used(),
                quotaStatus.remaining(),
                quotaStatus.unlimited(),
                hasOwnChatKey,
                user.getCreatedAt()
        );
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String normalized = status.strip().toUpperCase(Locale.ROOT);
        if (!"ACTIVE".equals(normalized) && !"DISABLED".equals(normalized)) {
            throw new IllegalArgumentException("账号状态必须为 ACTIVE 或 DISABLED");
        }
        return normalized;
    }

    private static String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return null;
        }
        String normalized = role.strip().toUpperCase(Locale.ROOT);
        if (!"USER".equals(normalized) && !"ADMIN".equals(normalized)) {
            throw new IllegalArgumentException("角色必须为 USER 或 ADMIN");
        }
        return normalized;
    }

    private static String escapeLike(String raw) {
        if (raw == null) {
            return null;
        }
        String stripped = raw.strip();
        if (stripped.isEmpty()) {
            return null;
        }
        return stripped
                .replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidArgument(IllegalArgumentException exception) {
        return Map.of("error", exception.getMessage());
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }

    private record AuthResult(Long actingAdminId, String actingAdminUsername, ResponseEntity<Map<String, String>> denied) {
        static AuthResult allowed(Long actingAdminId, String actingAdminUsername) {
            return new AuthResult(actingAdminId, actingAdminUsername, null);
        }

        static AuthResult denied(ResponseEntity<Map<String, String>> denied) {
            return new AuthResult(null, null, denied);
        }
    }

    public record PasswordRequest(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password) {
    }

    public record CreateUserRequest(
            String username,
            String email,
            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password,
            String role,
            Integer dailyQuotaOverride) {
    }

    public record UpdateUserRequest(
            String status,
            String role,
            Integer dailyQuotaOverride,
            Boolean clearQuotaOverride) {
    }

    public record UpdateSettingsRequest(
            String deployMode,
            String registrationMode,
            @JsonDeserialize(using = DomainListDeserializer.class) List<String> allowedEmailDomains,
            Integer defaultDailyQuota,
            Boolean emailVerifyEnabled) {
    }

    public record AdminSettingsView(
            String deployMode,
            String registrationMode,
            List<String> allowedEmailDomains,
            int defaultDailyQuota,
            boolean emailVerifyEnabled,
            SlotsView models) {
    }

    public record AdminUserView(
            Long id,
            String username,
            String email,
            String role,
            String status,
            Integer dailyQuotaOverride,
            Integer effectiveDailyQuota,
            int usedToday,
            int remainingToday,
            boolean unlimited,
            boolean hasOwnChatKey,
            LocalDateTime createdAt) {
    }

    public record UserPageView(
            List<AdminUserView> items,
            long total,
            int page,
            int size) {
    }
}
