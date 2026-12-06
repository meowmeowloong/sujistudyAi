package com.sujistudy.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.mapper.UserQuotaMapper;
import com.sujistudy.service.QuotaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthControllerTest {
    private static final String REMOTE_IP = "203.0.113.14";
    private static final String RATE_KEY = "sujistudy:rate:login:ip:" + REMOTE_IP;

    private final TokenService tokens = new TokenService("test-jwt-secret", 1);
    private final PasswordHasher hasher = new PasswordHasher();
    private final UserMapper users = mock(UserMapper.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final LlmConfigService configs = mock(LlmConfigService.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final AuthConfigService localOpen = new AuthConfigService("local", "open", "jlu.edu.cn", "on");
    private User user;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        user = account(42L, "alice", "USER", "correct password");
        mvc = mvcFor(localOpen);
    }

    private MockMvc mvcFor(AuthConfigService config) {
        return mvcFor(config, quota);
    }

    private MockMvc mvcFor(AuthConfigService config, QuotaService quotaService) {
        var controller = new AuthController(users, hasher, tokens, quotaService, configs, new LoginRateLimiter(redis),
                config, new RegistrationService(users, hasher, config));
        return MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new AuthFilter(tokens, config))
                .build();
    }

    private User account(long id, String username, String role, String password) {
        User account = new User();
        account.setId(id);
        account.setUsername(username);
        account.setRole(role);
        account.setPasswordHash(hasher.hash(password));
        return account;
    }

    @Test
    void loginReturnsUserAndSignedToken() throws Exception {
        user.setTokenVersion(3);
        when(users.selectByUsername("alice")).thenReturn(user);

        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"correct password"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.id").value(42))
                .andExpect(jsonPath("$.user.username").value("alice"))
                .andExpect(jsonPath("$.user.role").value("USER"))
                .andExpect(jsonPath("$.user.passwordHash").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        var response = new ObjectMapper().readTree(body);
        var session = tokens.verify(response.path("token").asText());
        var preview = tokens.verify(response.path("previewToken").asText());
        assertEquals(42L, session.userId());
        assertEquals(3, session.tokenVersion());
        assertEquals(TokenService.TokenType.SESSION, session.type());
        assertEquals(42L, preview.userId());
        assertEquals(3, preview.tokenVersion());
        assertEquals(TokenService.TokenType.PREVIEW, preview.type());
    }

    @Test
    void rejectsIncorrectPassword() throws Exception {
        when(users.selectByUsername("alice")).thenReturn(user);

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"wrong password"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(content().json("""
                        {"error":"用户名或密码错误"}
                        """, true));
    }

    @Test
    void eleventhLoginFromSameRemoteAddressReturns429BeforeLookingUpUser() throws Exception {
        when(users.selectByUsername(any())).thenReturn(null);
        when(redis.execute(any(), eq(List.of(RATE_KEY)), eq("60")))
                .thenReturn(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L);

        for (int attempt = 1; attempt <= 10; attempt++) {
            mvc.perform(post("/api/auth/login")
                            .with(request -> {
                                request.setRemoteAddr(REMOTE_IP);
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"unknown\",\"password\":\"guess\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/auth/login")
                        .with(request -> {
                            request.setRemoteAddr(REMOTE_IP);
                            return request;
                        })
                        .header("X-Forwarded-For", "192.0.2.5")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"correct password\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").value("登录尝试过于频繁，请稍后再试"));

        verify(users, times(10)).selectByUsername(any());
        verify(redis, times(11)).execute(any(), eq(List.of(RATE_KEY)), eq("60"));
    }

    @Test
    void trustedProxyHeadersResolveClientIpAndAccountRateLimitBlocksDistributedBruteForce() throws Exception {
        when(users.selectByUsername("alice")).thenReturn(user);
        when(users.selectByUsername("bob")).thenReturn(account(43L, "bob", "USER", "bob password"));
        when(redis.execute(any(), eq(List.of("sujistudy:rate:login:acct:alice")), eq("60")))
                .thenReturn(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L);

        for (int i = 1; i <= 10; i++) {
            String clientIp = "198.51.100." + i;
            mvc.perform(post("/api/auth/login")
                            .with(request -> {
                                request.setRemoteAddr("127.0.0.1");
                                return request;
                            })
                            .header("X-Forwarded-For", "192.0.2.99, " + clientIp)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\" Alice \",\"password\":\"wrong\"}"))
                    .andExpect(status().isUnauthorized());
            verify(redis).execute(any(), eq(List.of("sujistudy:rate:login:ip:" + clientIp)), eq("60"));
        }

        mvc.perform(post("/api/auth/login")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            return request;
                        })
                        .header("X-Real-IP", "198.51.100.20")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"correct password\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").value("登录尝试过于频繁，请稍后再试"));

        mvc.perform(post("/api/auth/login")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            return request;
                        })
                        .header("X-Real-IP", "198.51.100.21")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"password\":\"bob password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.username").value("bob"));
    }

    @Test
    void trustedProxyPrefersXForwardedForOverSpoofedXRealIpAndDoesNotTrustAnyLocalAddress() throws Exception {
        when(users.selectByUsername("alice")).thenReturn(user);

        mvc.perform(post("/api/auth/login")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            return request;
                        })
                        .header("X-Real-IP", "192.0.2.88")
                        .header("X-Forwarded-For", "198.51.100.77")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"correct password\"}"))
                .andExpect(status().isOk());

        verify(redis).execute(any(), eq(List.of("sujistudy:rate:login:ip:198.51.100.77")), eq("60"));

        mvc.perform(post("/api/auth/login")
                        .with(request -> {
                            request.setRemoteAddr("0.0.0.0");
                            return request;
                        })
                        .header("X-Forwarded-For", "198.51.100.99")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"correct password\"}"))
                .andExpect(status().isOk());

        verify(redis).execute(any(), eq(List.of("sujistudy:rate:login:ip:0.0.0.0")), eq("60"));
    }

    @Test
    void redisFailureStillAllowsLogin() throws Exception {
        when(users.selectByUsername("alice")).thenReturn(user);
        when(redis.execute(any(), anyList(), eq("60")))
                .thenThrow(new RedisConnectionFailureException("fixture connection error"));

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"correct password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.id").value(42));
    }

    @Test
    void configEndpointExposesDeploymentSettingsWithoutSecrets() throws Exception {
        mvc.perform(get("/api/auth/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deployMode").value("local"))
                .andExpect(jsonPath("$.registrationMode").value("open"))
                .andExpect(jsonPath("$.allowedEmailDomains[0]").value("jlu.edu.cn"))
                .andExpect(jsonPath("$.accountManagementEnabled").value(true))
                .andExpect(jsonPath("$.rootPassword").doesNotExist())
                .andExpect(jsonPath("$.adminToken").doesNotExist());
    }

    @Test
    void openRegistrationCreatesNormalUser() throws Exception {
        mvc.perform(post("/api/auth/register")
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
    void disabledRegistrationAndAccountManagementReturn403() throws Exception {
        var registrationOff = mvcFor(new AuthConfigService("local", "off", "jlu.edu.cn", "on"));
        var managementOff = mvcFor(new AuthConfigService("local", "open", "jlu.edu.cn", "off"));

        registrationOff.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"password\":\"bob password\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("未开放注册"));

        managementOff.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"password\":\"bob password\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("未开放注册"));

        when(users.selectByUsername("root")).thenReturn(account(1L, "root", "ADMIN", "root fixture password"));
        managementOff.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"root\",\"password\":\"root fixture password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.role").value("ADMIN"));
    }

    @Test
    void cloudEmailRegistrationRejectsUsernameAndNonJluEmailRegistration() throws Exception {
        var cloud = mvcFor(new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on"));

        cloud.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"password\":\"bob password\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("请输入允许的邮箱"));

        cloud.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"student@example.com\",\"password\":\"student password\"}"))
                .andExpect(status().isBadRequest());

        verify(users, never()).insert(any(User.class));
    }

    @Test
    void cloudAcceptsJluEmailRegistrationAndEmailLogin() throws Exception {
        var cloud = mvcFor(new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on"));

        cloud.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\" Student@JLU.EDU.CN \",\"password\":\"student password\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.username").value("student@jlu.edu.cn"));

        var inserted = ArgumentCaptor.forClass(User.class);
        verify(users).insert(inserted.capture());
        User student = inserted.getValue();
        student.setId(77L);
        assertEquals("student@jlu.edu.cn", student.getEmail());
        when(users.selectByEmail("student@jlu.edu.cn")).thenReturn(student);

        cloud.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"student@jlu.edu.cn\",\"password\":\"student password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.id").value(77))
                .andExpect(jsonPath("$.user.username").value("student@jlu.edu.cn"));
    }

    @Test
    void cloudRejectsOrdinaryUsernameAndForeignEmailButKeepsRootLogin() throws Exception {
        var cloud = mvcFor(new AuthConfigService("cloud", "open", "jlu.edu.cn", "on"));
        User root = account(1L, "root", "ADMIN", "root fixture password");
        when(users.selectByUsername("root")).thenReturn(root);

        cloud.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"correct password\"}"))
                .andExpect(status().isUnauthorized());

        cloud.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"student@example.com\",\"password\":\"student password\"}"))
                .andExpect(status().isUnauthorized());

        cloud.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"root\",\"password\":\"root fixture password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.role").value("ADMIN"));
    }

    @Test
    void sendsVerificationCodeUsingResolvedIpAndPassesCodeToRegistration() throws Exception {
        var row = new SystemSettings();
        row.setInitialized(true);
        row.setDeployMode("cloud");
        row.setRegistrationMode("jlu-email");
        row.setAllowedEmailDomains("jlu.edu.cn");
        row.setEmailVerifyEnabled(true);
        var cloud = new AuthConfigService("cloud", "open", "jlu.edu.cn", "on");
        cloud.apply(row);
        var emailVerification = mock(EmailVerificationService.class);
        var controller = new AuthController(users, hasher, tokens, quota, configs, new LoginRateLimiter(redis),
                cloud, new RegistrationService(users, hasher, cloud, emailVerification));
        var cloudMvc = MockMvcBuilders.standaloneSetup(controller).addFilters(new AuthFilter(tokens, cloud)).build();

        cloudMvc.perform(get("/api/auth/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.emailVerifyEnabled").value(true));
        cloudMvc.perform(post("/api/auth/register/send-code")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            return request;
                        })
                        .header("X-Forwarded-For", REMOTE_IP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\" Student@JLU.EDU.CN \"}"))
                .andExpect(status().isOk())
                .andExpect(content().json("{}", true));
        verify(emailVerification).send("student@jlu.edu.cn", REMOTE_IP);

        cloudMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"student@jlu.edu.cn","password":"fixture password","verificationCode":"031234"}
                                """))
                .andExpect(status().isCreated());
        verify(emailVerification).verify("student@jlu.edu.cn", "031234");
        verify(users).insert(any(User.class));
    }

    @Test
    void disabledVerificationReturnsForbiddenWithoutRedis() throws Exception {
        mvc.perform(post("/api/auth/register/send-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"student@jlu.edu.cn\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("邮箱验证码未启用"));

        verifyNoInteractions(redis, users);
    }

    @Test
    void rejectsMissingOrInvalidBearerToken() throws Exception {
        mvc.perform(get("/api/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(get("/api/me").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("未登录或登录已过期"));
        assertNull(UserContext.current());
    }

    @Test
    void meUsesBearerIdentityAndClearsContextAfterRequest() throws Exception {
        when(users.selectById(42L)).thenReturn(user);
        when(quota.status(42L)).thenReturn(new QuotaService.QuotaStatus(20, 1, 19));
        when(configs.view(42L)).thenReturn(
                new LlmConfigService.ConfigView(true, "https://models.example", "user-model", "sk-***abcd"));

        String body = mvc.perform(get("/api/me").header("Authorization", "Bearer " + tokens.issue(42L, "alice", "USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(42))
                .andExpect(jsonPath("$.username").value("alice"))
                .andExpect(jsonPath("$.role").value("USER"))
                .andExpect(jsonPath("$.quota.remaining").value(19))
                .andExpect(jsonPath("$.quota.unlimited").value(false))
                .andExpect(jsonPath("$.llm.keyMask").value("sk-***abcd"))
                .andExpect(jsonPath("$.llm.apiKey").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        var preview = tokens.verify(new ObjectMapper().readTree(body).path("previewToken").asText());
        assertEquals(TokenService.TokenType.PREVIEW, preview.type());
        assertNull(UserContext.current());
    }

    @Test
    void refreshesPreviewWithCurrentSessionAndRejectsStaleSession() throws Exception {
        user.setTokenVersion(2);
        when(users.selectById(42L)).thenReturn(user);
        String session = tokens.issue(42L, "alice", "USER", 2);

        String body = mvc.perform(post("/api/auth/preview-token").header("Authorization", "Bearer " + session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String previewToken = new ObjectMapper().readTree(body).path("previewToken").asText();
        var preview = tokens.verify(previewToken);
        assertEquals(TokenService.TokenType.PREVIEW, preview.type());
        assertEquals(2, preview.tokenVersion());

        mvc.perform(post("/api/auth/preview-token").header("Authorization", "Bearer " + previewToken))
                .andExpect(status().isUnauthorized());
        user.setTokenVersion(3);
        mvc.perform(post("/api/auth/preview-token").header("Authorization", "Bearer " + session))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void meReportsLocalUnlimitedQuota() throws Exception {
        var quotaRows = mock(UserQuotaMapper.class);
        var configRows = mock(UserLlmConfigMapper.class);
        var localMvc = mvcFor(localOpen, new QuotaService(quotaRows, configRows, localOpen, 20));
        when(users.selectById(42L)).thenReturn(user);

        localMvc.perform(get("/api/me").header("Authorization", "Bearer " + tokens.issue(42L, "alice", "USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.quota.limit").value(0))
                .andExpect(jsonPath("$.quota.used").value(0))
                .andExpect(jsonPath("$.quota.remaining").value(0))
                .andExpect(jsonPath("$.quota.unlimited").value(true));

        verifyNoInteractions(quotaRows, configRows);
        assertNull(UserContext.current());
    }

    @Test
    void disabledUserLoginReturns403AndNonRootAdminCanLoginInCloudMode() throws Exception {
        user.setStatus("DISABLED");
        when(users.selectByUsername("alice")).thenReturn(user);

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"correct password\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("账户已被禁用，请联系管理员"));

        var cloud = mvcFor(new AuthConfigService("cloud", "open", "jlu.edu.cn", "on"));
        User customAdmin = account(99L, "cloudadmin", "ADMIN", "admin-password-1");
        when(users.selectByUsername("cloudadmin")).thenReturn(customAdmin);

        cloud.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"cloudadmin\",\"password\":\"admin-password-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.role").value("ADMIN"));
    }

    @Test
    void meExposesHasChatModelFromChatModelFactory() throws Exception {
        var chatFactory = mock(com.sujistudy.llm.ChatModelFactory.class);
        var controller = new AuthController(users, hasher, tokens, quota, configs,
                new LoginRateLimiter(redis), localOpen, new RegistrationService(users, hasher, localOpen), chatFactory);
        var customMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new AuthFilter(tokens, localOpen, users))
                .build();

        when(users.selectById(42L)).thenReturn(user);
        when(quota.status(42L)).thenReturn(new QuotaService.QuotaStatus(0, 0, 0, true));
        when(configs.view(42L)).thenReturn(new LlmConfigService.ConfigView(false, null, null, null));
        when(chatFactory.hasEffectiveChatModel(42L)).thenReturn(false);

        customMvc.perform(get("/api/me").header("Authorization", "Bearer " + tokens.issue(42L, "alice", "USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasChatModel").value(false));
    }
}
