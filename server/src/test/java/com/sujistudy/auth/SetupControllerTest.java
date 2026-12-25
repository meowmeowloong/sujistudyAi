package com.sujistudy.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.service.UpdateCheckService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SetupControllerTest {

    private final SystemSettingsMapper settingsMapper = mock(SystemSettingsMapper.class);
    private final UserMapper users = mock(UserMapper.class);
    private final PasswordHasher hasher = new PasswordHasher();
    private final TokenService tokens = new TokenService("test-jwt-secret", 1);
    private final LlmConfigService llmConfigs = mock(LlmConfigService.class);
    private final AuthConfigService authConfig = new AuthConfigService("local", "open", "jlu.edu.cn", "on", 20);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var controller = new SetupController(settingsMapper, users, hasher, tokens, authConfig, llmConfigs);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new AuthFilter(tokens, authConfig, users))
                .build();
        when(users.insert(any(User.class))).thenAnswer(invocation -> {
            User inserted = invocation.getArgument(0);
            inserted.setId(1L);
            return 1;
        });
    }

    @Test
    void statusReturnsUninitializedDefaultsWithoutAuth() throws Exception {
        mvc.perform(get("/api/setup/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.initialized").value(false))
                .andExpect(jsonPath("$.deployMode").value("local"))
                .andExpect(jsonPath("$.registrationMode").value("open"))
                .andExpect(jsonPath("$.allowedEmailDomains[0]").value("jlu.edu.cn"))
                .andExpect(jsonPath("$.defaultDailyQuota").value(20))
                .andExpect(jsonPath("$.emailVerifyEnabled").value(false))
                .andExpect(jsonPath("$.icpNumber").value(""));
    }

    @Test
    void statusExposesConfiguredIcpNumberOnlyWhenProvided() throws Exception {
        var controller = new SetupController(
                settingsMapper, users, hasher, tokens, authConfig, llmConfigs, "  京ICP备00000000号-1  ");
        MockMvc customMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new AuthFilter(tokens, authConfig, users))
                .build();
        customMvc.perform(get("/api/setup/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.icpNumber").value("京ICP备00000000号-1"));
    }

    @Test
    void updateCheckEndpointIsPublicAndDelegatesToService() throws Exception {
        var controller = new SetupController(settingsMapper, users, hasher, tokens, authConfig, llmConfigs);
        var updateService = mock(UpdateCheckService.class);
        when(updateService.check(true)).thenReturn(new UpdateCheckService.UpdateCheckResult(
                "1.0.19", "1.0.20", true, "UPDATE_AVAILABLE",
                "https://github.com/meowmeowloong/sujistudyAi/releases/tag/v1.0.20",
                "https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.20/Setup.exe",
                null, "2026-12-26T00:00:00Z", "修复问题", "2026-12-26T01:00:00Z", "发现新版本 v1.0.20"
        ));
        controller.setUpdateCheckService(updateService);
        MockMvc customMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new AuthFilter(tokens, authConfig, users))
                .build();

        customMvc.perform(get("/api/setup/update-check").param("force", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasUpdate").value(true))
                .andExpect(jsonPath("$.status").value("UPDATE_AVAILABLE"))
                .andExpect(jsonPath("$.currentVersion").value("1.0.19"))
                .andExpect(jsonPath("$.latestVersion").value("1.0.20"));
    }

    @Test
    void initializesLocalDeploymentWithOptionalModelsAndIssuesAdminJwt() throws Exception {
        String body = mvc.perform(post("/api/setup/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deployMode": "local",
                                  "adminUsername": "admin",
                                  "adminPassword": "strong-password-1",
                                  "models": {
                                    "chat": {"baseUrl": "https://chat.example/v1", "model": "gpt-test", "apiKey": "sk-chat"},
                                    "asr": {"baseUrl": "", "model": "", "apiKey": ""},
                                    "embedding": {"baseUrl": "https://emb.example", "model": "bge-m3", "apiKey": "sk-emb"}
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.username").value("admin"))
                .andExpect(jsonPath("$.user.role").value("ADMIN"))
                .andExpect(jsonPath("$.config.initialized").value(true))
                .andExpect(jsonPath("$.config.deployMode").value("local"))
                .andReturn().getResponse().getContentAsString();

        var response = new ObjectMapper().readTree(body);
        String jwt = response.path("token").asText();
        TokenService.Claims claims = tokens.verify(jwt);
        assertEquals(1L, claims.userId());
        assertEquals("ADMIN", claims.role());
        assertEquals(1, claims.tokenVersion());
        assertEquals(TokenService.TokenType.PREVIEW, tokens.verify(response.path("previewToken").asText()).type());

        verify(settingsMapper).ensureRow();
        verify(settingsMapper).lockRow();
        var userCaptor = ArgumentCaptor.forClass(User.class);
        verify(users).insert(userCaptor.capture());
        assertEquals("ADMIN", userCaptor.getValue().getRole());
        assertEquals("ACTIVE", userCaptor.getValue().getStatus());
        assertTrue(hasher.verify("strong-password-1", userCaptor.getValue().getPasswordHash()));

        var settingsCaptor = ArgumentCaptor.forClass(SystemSettings.class);
        verify(settingsMapper).upsert(settingsCaptor.capture());
        assertTrue(settingsCaptor.getValue().isInitialized());

        verify(llmConfigs).saveSystem(ModelCapability.CHAT, "https://chat.example/v1", "gpt-test", "sk-chat");
        verify(llmConfigs).saveSystem(ModelCapability.EMBEDDING, "https://emb.example", "bge-m3", "sk-emb");
        verifyNoMoreInteractions(llmConfigs);
        assertTrue(authConfig.config().initialized());
    }

    @Test
    void initializesCloudDeploymentAndAddsAdminDomainToWhitelist() throws Exception {
        mvc.perform(post("/api/setup/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deployMode": "cloud",
                                  "adminUsername": "cloud-admin",
                                  "adminEmail": "Admin@Campus.Example.Edu",
                                  "adminPassword": "strong-password-2",
                                  "registrationMode": "jlu-email",
                                  "allowedEmailDomains": ["jlu.edu.cn"],
                                  "defaultDailyQuota": 30,
                                  "emailVerifyEnabled": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config.deployMode").value("cloud"))
                .andExpect(jsonPath("$.config.registrationMode").value("jlu-email"))
                .andExpect(jsonPath("$.config.defaultDailyQuota").value(30))
                .andExpect(jsonPath("$.config.emailVerifyEnabled").value(true))
                .andExpect(jsonPath("$.config.allowedEmailDomains[0]").value("jlu.edu.cn"))
                .andExpect(jsonPath("$.config.allowedEmailDomains[1]").value("campus.example.edu"));

        assertEquals(List.of("jlu.edu.cn", "campus.example.edu"), authConfig.config().allowedEmailDomains());
        assertTrue(authConfig.config().emailVerifyEnabled());
    }

    @Test
    void rejectsInvalidCloudEmailShortPasswordAndNegativeQuota() throws Exception {
        mvc.perform(post("/api/setup/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"deployMode":"cloud","adminUsername":"admin","adminPassword":"strong-password-1"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("云端模式必须提供有效的管理员邮箱"));

        mvc.perform(post("/api/setup/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"deployMode":"local","adminUsername":"admin","adminPassword":"short"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("管理员密码至少 8 位"));

        mvc.perform(post("/api/setup/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"deployMode":"local","adminUsername":"admin","adminPassword":"strong-password-1","defaultDailyQuota":-1}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("默认每日额度不能小于 0"));
    }

    @Test
    void returns409WhenAlreadyInitializedOrUsersExist() throws Exception {
        SystemSettings already = new SystemSettings();
        already.setId(1);
        already.setInitialized(true);
        when(settingsMapper.lockRow()).thenReturn(already);

        mvc.perform(post("/api/setup/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"deployMode":"local","adminUsername":"admin","adminPassword":"strong-password-1"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("系统已完成初始化"));

        when(settingsMapper.lockRow()).thenReturn(null);
        when(users.selectCount(null)).thenReturn(1L);
        mvc.perform(post("/api/setup/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"deployMode":"local","adminUsername":"admin","adminPassword":"strong-password-1"}
                                """))
                .andExpect(status().isConflict());
    }
}
