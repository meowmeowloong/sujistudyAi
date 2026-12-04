package com.sujistudy.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.AdminAuditLog;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.entity.UserLlmConfig;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.LlmConfigService.ConfigView;
import com.sujistudy.llm.LlmConfigService.SlotsView;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.llm.ModelConnectivityService;
import com.sujistudy.llm.ModelConnectivityService.ConnectivityResult;
import com.sujistudy.mapper.AdminAuditLogMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.rag.MaterialIndexService;
import com.sujistudy.service.QuotaService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdminControllerTest {
    private static final String ADMIN_TOKEN = "test-admin-token";

    private final TokenService tokens = new TokenService("test-jwt-secret", 1);
    private final PasswordHasher hasher = new PasswordHasher();
    private final UserMapper users = mock(UserMapper.class);
    private final MaterialMapper materials = mock(MaterialMapper.class);
    private final MaterialIndexService materialIndex = mock(MaterialIndexService.class);
    private final SystemSettingsMapper settingsMapper = mock(SystemSettingsMapper.class);
    private final LlmConfigService llmConfigs = mock(LlmConfigService.class);
    private final ModelConnectivityService connectivity = mock(ModelConnectivityService.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final UserLlmConfigMapper userLlmConfigs = mock(UserLlmConfigMapper.class);
    private final AdminAuditLogMapper auditLogs = mock(AdminAuditLogMapper.class);

    private MockMvc mvc(AuthConfigService config) {
        var controller = new AdminController(users, hasher, new RegistrationService(users, hasher, config), ADMIN_TOKEN);
        return MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new AuthFilter(tokens, config))
                .build();
    }

    private MockMvc fullMvc(AuthConfigService config) {
        var systemSettings = new SystemSettingsService(settingsMapper, users, config);
        var controller = new AdminController(
                users, hasher, new RegistrationService(users, hasher, config),
                materials, materialIndex, config, systemSettings,
                llmConfigs, connectivity, quota, userLlmConfigs, new AdminAuditService(auditLogs), tokens, ADMIN_TOKEN);
        when(auditLogs.insert(any())).thenReturn(1);
        return MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new AuthFilter(tokens, config, users))
                .build();
    }

    private static User user(long id, String username, String role, String status) {
        User u = new User();
        u.setId(id);
        u.setUsername(username);
        u.setRole(role);
        u.setStatus(status);
        u.setCreatedAt(LocalDateTime.of(2026, 12, 1, 10, 0));
        return u;
    }

    @Test
    void accountManagementOffReturns403WithoutTouchingUsers() throws Exception {
        mvc(new AuthConfigService("local", "open", "jlu.edu.cn", "off"))
                .perform(post("/api/admin/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"password\":\"bob password\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("账户管理已关闭"));

        verifyNoInteractions(users);
    }

    @Test
    void requiresMatchingAdminToken() throws Exception {
        var open = mvc(new AuthConfigService("local", "open", "jlu.edu.cn", "on"));

        open.perform(post("/api/admin/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"password\":\"bob password\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("管理员令牌无效"));

        open.perform(post("/api/admin/users")
                        .header("X-Admin-Token", "wrong-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"password\":\"bob password\"}"))
                .andExpect(status().isUnauthorized());

        verify(users, never()).insert(any(User.class));
    }

    @Test
    void createsUserWithValidAdminToken() throws Exception {
        mvc(new AuthConfigService("local", "open", "jlu.edu.cn", "on"))
                .perform(post("/api/admin/users")
                        .header("X-Admin-Token", ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"password\":\"bob password\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.username").value("bob"))
                .andExpect(jsonPath("$.role").value("USER"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist());

        var inserted = ArgumentCaptor.forClass(User.class);
        verify(users).insert(inserted.capture());
        assertTrue(hasher.verify("bob password", inserted.getValue().getPasswordHash()));
    }

    @Test
    void supportsJwtForActiveAdminsAndRejectsNormalUsersAndDisabledAdmins() throws Exception {
        var config = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on", 20);
        var mvc = fullMvc(config);
        User admin = user(1L, "admin", "ADMIN", "ACTIVE");
        User regular = user(2L, "alice@jlu.edu.cn", "USER", "ACTIVE");
        User disabledAdmin = user(3L, "disabled-admin", "ADMIN", "DISABLED");
        when(users.selectById(1L)).thenReturn(admin);
        when(users.selectById(2L)).thenReturn(regular);
        when(users.selectById(3L)).thenReturn(disabledAdmin);

        var empty = new ConfigView(false, null, null, null);
        when(llmConfigs.viewAllSystem()).thenReturn(new SlotsView(empty, empty, empty, empty));

        mvc.perform(get("/api/admin/settings")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deployMode").value("cloud"))
                .andExpect(jsonPath("$.defaultDailyQuota").value(20))
                .andExpect(jsonPath("$.models.embedding.configured").value(false));

        mvc.perform(get("/api/admin/settings")
                        .header("Authorization", "Bearer " + tokens.issue(2L, "alice@jlu.edu.cn", "USER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("需要管理员权限"));

        mvc.perform(get("/api/admin/settings")
                        .header("Authorization", "Bearer " + tokens.issue(3L, "disabled-admin", "ADMIN")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
    }

    @Test
    void updatesSettingsAndManagesSystemFourModelSlots() throws Exception {
        var config = new AuthConfigService("local", "open", "jlu.edu.cn", "on", 20);
        var mvc = fullMvc(config);
        User admin = user(1L, "admin", "ADMIN", "ACTIVE");
        when(users.selectById(1L)).thenReturn(admin);
        var locked = new SystemSettings();
        locked.setId(1);
        locked.setInitialized(true);
        locked.setDeployMode("local");
        locked.setRegistrationMode("open");
        locked.setAllowedEmailDomains("jlu.edu.cn");
        locked.setDefaultDailyQuota(20);
        when(settingsMapper.lockRow()).thenReturn(locked);

        var chatView = new ConfigView(true, "https://chat.example", "gpt-test", "sk-***1234");
        var embView = new ConfigView(true, "https://emb.example", "bge-m3", "sk-***5678");
        var empty = new ConfigView(false, null, null, null);
        when(llmConfigs.viewAllSystem()).thenReturn(new SlotsView(chatView, empty, empty, embView));
        when(connectivity.testSystem(ModelCapability.EMBEDDING, "https://emb.example", "bge-m3", "sk-emb"))
                .thenReturn(new ConnectivityResult(true, 18, "连接成功（/v1/embeddings，维度 1024）"));

        mvc.perform(put("/api/admin/settings")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deployMode": "cloud",
                                  "registrationMode": "jlu-email",
                                  "allowedEmailDomains": ["jlu.edu.cn", "mails.jlu.edu.cn"],
                                  "defaultDailyQuota": 50,
                                  "emailVerifyEnabled": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deployMode").value("cloud"))
                .andExpect(jsonPath("$.registrationMode").value("jlu-email"))
                .andExpect(jsonPath("$.allowedEmailDomains[1]").value("mails.jlu.edu.cn"))
                .andExpect(jsonPath("$.defaultDailyQuota").value(50))
                .andExpect(jsonPath("$.emailVerifyEnabled").value(true));

        assertEquals(50, config.config().defaultDailyQuota());

        mvc.perform(put("/api/admin/models/embedding")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseUrl\":\"https://emb.example\",\"model\":\"bge-m3\",\"apiKey\":\"sk-emb\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.embedding.model").value("bge-m3"));

        mvc.perform(post("/api/admin/models/embedding/test")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseUrl\":\"https://emb.example\",\"model\":\"bge-m3\",\"apiKey\":\"sk-emb\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.message").value("连接成功（/v1/embeddings，维度 1024）"));

        mvc.perform(delete("/api/admin/models/embedding")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN")))
                .andExpect(status().isNoContent());

        verify(llmConfigs).saveSystem(ModelCapability.EMBEDDING, "https://emb.example", "bge-m3", "sk-emb");
        verify(llmConfigs).deleteSystem(ModelCapability.EMBEDDING);
        var audit = ArgumentCaptor.forClass(AdminAuditLog.class);
        verify(auditLogs, times(3)).insert(audit.capture());
        assertEquals(List.of("SETTINGS_UPDATED", "SYSTEM_MODEL_SAVED", "SYSTEM_MODEL_DELETED"),
                audit.getAllValues().stream().map(AdminAuditLog::action).toList());
        for (var entry : audit.getAllValues()) {
            assertEquals("admin", entry.actorUsername());
            assertFalse(entry.toString().contains("sk-emb"));
            assertFalse(entry.toString().contains("https://emb.example"));
        }
    }

    @Test
    void listsSearchesUpdatesUsersAndProtectsLastActiveAdmin() throws Exception {
        var config = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on", 20);
        var mvc = fullMvc(config);
        User admin = user(1L, "admin", "ADMIN", "ACTIVE");
        User alice = user(2L, "alice@jlu.edu.cn", "USER", "ACTIVE");
        alice.setEmail("alice@jlu.edu.cn");
        alice.setDailyQuotaOverride(-1);

        when(users.selectById(1L)).thenReturn(admin);
        when(users.selectById(2L)).thenReturn(alice);
        when(users.incrementTokenVersion(2L)).thenReturn(1);
        when(users.countByKeyword("ali")).thenReturn(1L);
        when(users.searchPage("ali", 0, 10)).thenReturn(List.of(alice));
        when(quota.status(2L)).thenReturn(new QuotaService.QuotaStatus(0, 4, 0, true));
        when(userLlmConfigs.findByUserAndCapability(2L, "CHAT")).thenReturn(new UserLlmConfig());

        mvc.perform(get("/api/admin/users?q=ali&page=1&size=10")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].username").value("alice@jlu.edu.cn"))
                .andExpect(jsonPath("$.items[0].dailyQuotaOverride").value(-1))
                .andExpect(jsonPath("$.items[0].unlimited").value(true))
                .andExpect(jsonPath("$.items[0].usedToday").value(4))
                .andExpect(jsonPath("$.items[0].hasOwnChatKey").value(true));

        mvc.perform(patch("/api/admin/users/1")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DISABLED\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("不能禁用当前登录的管理员账号"));

        when(users.countActiveAdmins()).thenReturn(1L);
        mvc.perform(patch("/api/admin/users/1")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"USER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("不能禁用或降级最后一个启用中的管理员"));

        mvc.perform(patch("/api/admin/users/2")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DISABLED\",\"clearQuotaOverride\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISABLED"));

        verify(users).updateAdminFields(2L, "DISABLED", null, null, true);
        verify(users).incrementTokenVersion(2L);

        mvc.perform(post("/api/admin/users/2/quota/reset")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN")))
                .andExpect(status().isNoContent());
        verify(quota).resetTodayUsage(2L);

        when(users.updatePasswordHash(eq(2L), anyString())).thenReturn(1);
        mvc.perform(post("/api/admin/users/2/password")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"new-password-123\"}"))
                .andExpect(status().isNoContent());

        when(materials.selectById(9L)).thenReturn(new Material());
        when(materialIndex.indexMaterial(9L)).thenReturn(12);
        mvc.perform(post("/api/admin/materials/9/index")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chunks").value(12));

        var audit = ArgumentCaptor.forClass(AdminAuditLog.class);
        verify(auditLogs, times(3)).insert(audit.capture());
        assertEquals(List.of("USER_UPDATED", "USER_QUOTA_RESET", "USER_PASSWORD_RESET"),
                audit.getAllValues().stream().map(AdminAuditLog::action).toList());
        assertTrue(audit.getAllValues().get(0).summary().contains("禁用"));
        assertEquals("重置密码并使此前的全部历史登录凭证失效", audit.getValue().summary());
        assertFalse(audit.getValue().toString().contains("new-password-123"));
    }

    @Test
    void ownPasswordResetIssuesNewCredentialsAndRevokesPreviousOnes() throws Exception {
        var config = new AuthConfigService("local", "open", "jlu.edu.cn", "on");
        var mvc = fullMvc(config);
        var admin = user(1L, "admin", "ADMIN", "ACTIVE");
        var storedAdmin = new AtomicReference<>(admin);
        when(users.selectById(1L)).thenAnswer(invocation -> storedAdmin.get());
        when(users.updatePasswordHash(eq(1L), anyString())).thenAnswer(invocation -> {
            var updated = user(1L, "admin", "ADMIN", "ACTIVE");
            updated.setTokenVersion(admin.effectiveTokenVersion() + 1);
            storedAdmin.set(updated);
            return 1;
        });

        String oldSession = tokens.issue(1L, "admin", "ADMIN");
        String oldPreview = tokens.issuePreview(1L, "admin", "ADMIN", admin.effectiveTokenVersion());
        assertEquals(200, previewStatus(config, oldPreview));

        var response = mvc.perform(post("/api/admin/users/1/password")
                        .header("Authorization", "Bearer " + oldSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"fixture-password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.selfSessionRefreshed").value(true))
                .andReturn().getResponse();
        var credentials = new ObjectMapper().readTree(response.getContentAsString());
        String session = credentials.path("token").asText();
        String preview = credentials.path("previewToken").asText();
        var sessionClaims = tokens.verify(session);
        assertEquals(1L, sessionClaims.userId());
        assertEquals(2, sessionClaims.tokenVersion());
        assertEquals(TokenService.TokenType.SESSION, sessionClaims.type());
        var previewClaims = tokens.verify(preview);
        assertEquals(1L, previewClaims.userId());
        assertEquals(2, previewClaims.tokenVersion());
        assertEquals(TokenService.TokenType.PREVIEW, previewClaims.type());

        mvc.perform(get("/api/admin/audit-logs").header("Authorization", "Bearer " + oldSession))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/audit-logs").header("Authorization", "Bearer " + session))
                .andExpect(status().isOk());
        assertEquals(401, previewStatus(config, oldPreview));
        assertEquals(200, previewStatus(config, preview));

        var audit = ArgumentCaptor.forClass(AdminAuditLog.class);
        verify(auditLogs).insert(audit.capture());
        assertEquals(1L, audit.getValue().actorId());
        assertEquals("USER_PASSWORD_RESET", audit.getValue().action());
        assertEquals("1", audit.getValue().targetId());
        assertEquals("重置当前管理员密码并刷新当前窗口会话，此前的历史登录凭证已失效",
                audit.getValue().summary());
    }

    private int previewStatus(AuthConfigService config, String token) throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/materials/1/content");
        request.addParameter("access_token", token);
        var response = new MockHttpServletResponse();
        new AuthFilter(tokens, config, users).doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    void ownPasswordResetWithLegacyConstructorReturnsNoContent() throws Exception {
        var mvc = mvc(new AuthConfigService("local", "open", "jlu.edu.cn", "on"));
        when(users.selectById(1L)).thenReturn(user(1L, "admin", "ADMIN", "ACTIVE"));
        when(users.updatePasswordHash(eq(1L), anyString())).thenReturn(1);

        mvc.perform(post("/api/admin/users/1/password")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"fixture-password\"}"))
                .andExpect(status().isNoContent());
    }

    @Test
    void createsUserAndRevokesTokensWithRedactedAuditFromTrustedProxy() throws Exception {
        var mvc = fullMvc(new AuthConfigService("local", "open", "jlu.edu.cn", "on"));
        when(users.insert(any(User.class))).thenAnswer(invocation -> {
            User user = invocation.getArgument(0);
            user.setId(18L);
            return 1;
        });
        when(quota.status(18L)).thenReturn(new QuotaService.QuotaStatus(0, 0, 0, true));
        when(users.incrementTokenVersion(18L)).thenReturn(1);

        mvc.perform(post("/api/admin/users")
                        .header("X-Admin-Token", ADMIN_TOKEN)
                        .header("X-Forwarded-For", "203.0.113.8, 127.0.0.2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"fixture-user\",\"password\":\"fixture-password\"}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/admin/users/18/revoke-tokens").header("X-Admin-Token", ADMIN_TOKEN))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/admin/users/99/revoke-tokens").header("X-Admin-Token", ADMIN_TOKEN))
                .andExpect(status().isNotFound());

        var audit = ArgumentCaptor.forClass(AdminAuditLog.class);
        verify(auditLogs, times(2)).insert(audit.capture());
        var entry = audit.getAllValues().get(0);
        assertEquals("USER_CREATED", entry.action());
        assertNull(entry.actorId());
        assertEquals("管理员令牌", entry.actorUsername());
        assertEquals("18", entry.targetId());
        assertEquals("203.0.113.8", entry.clientIp());
        assertFalse(entry.toString().contains("fixture-password"));
        assertFalse(entry.toString().contains(ADMIN_TOKEN));
        assertEquals("USER_TOKENS_REVOKED", audit.getValue().action());
        verify(users).incrementTokenVersion(18L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"disable", "password", "revoke"})
    void sensitiveAccountWritesRejectPreviousSessionOnNextRequest(String action) throws Exception {
        var mvc = fullMvc(new AuthConfigService("local", "open", "jlu.edu.cn", "on"));
        var target = user(2L, "other-admin", "ADMIN", "ACTIVE");
        when(users.selectById(2L)).thenReturn(target);
        when(users.countActiveAdmins()).thenReturn(2L);
        when(quota.status(2L)).thenReturn(new QuotaService.QuotaStatus(0, 0, 0, true));
        when(users.incrementTokenVersion(2L)).thenAnswer(invocation -> {
            target.setTokenVersion(target.effectiveTokenVersion() + 1);
            return 1;
        });
        when(users.updatePasswordHash(eq(2L), anyString())).thenAnswer(invocation -> {
            target.setTokenVersion(target.effectiveTokenVersion() + 1);
            return 1;
        });
        String previousSession = "Bearer " + tokens.issue(2L, "other-admin", "ADMIN");

        mvc.perform(get("/api/admin/audit-logs").header("Authorization", previousSession))
                .andExpect(status().isOk());

        switch (action) {
            case "disable" -> mvc.perform(patch("/api/admin/users/2").header("X-Admin-Token", ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"DISABLED\"}"))
                    .andExpect(status().isOk());
            case "password" -> mvc.perform(post("/api/admin/users/2/password").header("X-Admin-Token", ADMIN_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"fixture-password\"}"))
                    .andExpect(status().isNoContent());
            case "revoke" -> mvc.perform(post("/api/admin/users/2/revoke-tokens").header("X-Admin-Token", ADMIN_TOKEN))
                    .andExpect(status().isNoContent());
            default -> throw new AssertionError(action);
        }

        mvc.perform(get("/api/admin/audit-logs").header("Authorization", previousSession))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        assertEquals(2, target.effectiveTokenVersion());
    }

    @Test
    void filtersAuditLogByActionAndInclusiveDateWithPaging() throws Exception {
        var mvc = fullMvc(new AuthConfigService("local", "open", "jlu.edu.cn", "on"));
        var from = LocalDateTime.of(2026, 12, 1, 0, 0);
        var through = LocalDateTime.of(2026, 12, 2, 23, 59, 59);
        when(auditLogs.count("USER_TOKENS_REVOKED", from, through)).thenReturn(3L);
        when(auditLogs.searchPage("USER_TOKENS_REVOKED", from, through, 2L, 2))
                .thenReturn(List.of(new AdminAuditLog(9L, 1L, "admin", "USER_TOKENS_REVOKED", "USER", "18",
                        "撤销账号的全部会话", "203.0.113.8", through)));

        mvc.perform(get("/api/admin/audit-logs?action=USER_TOKENS_REVOKED&from=2026-12-01&to=2026-12-02&page=2&size=2")
                        .header("X-Admin-Token", ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.items[0].actorUsername").value("admin"))
                .andExpect(jsonPath("$.items[0].targetId").value("18"))
                .andExpect(jsonPath("$.items[0].createdAt").value("2026-12-02T23:59:59"));

        mvc.perform(get("/api/admin/audit-logs?from=2026-12-03&to=2026-12-02").header("X-Admin-Token", ADMIN_TOKEN))
                .andExpect(status().isBadRequest());
    }

    @Test
    void hugePageNumberReturnsEmptyPageWithoutIntegerOverflow() throws Exception {
        var config = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on", 20);
        var mvc = fullMvc(config);
        User admin = user(1L, "admin", "ADMIN", "ACTIVE");
        when(users.selectById(1L)).thenReturn(admin);
        when(users.countByKeyword(null)).thenReturn(1L);

        mvc.perform(get("/api/admin/users?page=22000000&size=100")
                        .header("Authorization", "Bearer " + tokens.issue(1L, "admin", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.page").value(22000000))
                .andExpect(jsonPath("$.size").value(100));

        verify(users, never()).searchPage(any(), anyInt(), anyInt());
    }
}
