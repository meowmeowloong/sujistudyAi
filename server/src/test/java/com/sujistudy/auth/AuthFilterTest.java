package com.sujistudy.auth;

import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static jakarta.servlet.http.HttpServletResponse.SC_FORBIDDEN;
import static jakarta.servlet.http.HttpServletResponse.SC_NO_CONTENT;
import static jakarta.servlet.http.HttpServletResponse.SC_UNAUTHORIZED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthFilterTest {
    private static final String CONTENT_PATH = "/api/materials/1/content";
    private final TokenService tokens = new TokenService("test-jwt-secret", 1);
    private final AuthFilter filter = new AuthFilter(tokens);
    private final String token = tokens.issue(42L, "alice", "USER");
    private final String previewToken = tokens.issuePreview(42L, "alice", "USER", 1);

    @Test
    void acceptsBearerAuthorization() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/me");
        request.addHeader("Authorization", "Bearer " + token);

        assertAuthenticated(request);
    }

    @ParameterizedTest
    @ValueSource(strings = {CONTENT_PATH, "/api/materials/1/pages/1", "/api/materials/1/pages/1/text"})
    void acceptsPreviewQueryTokenForExactMaterialsGet(String path) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.addParameter("access_token", previewToken);

        assertAuthenticated(request);
    }

    @Test
    void prefersBearerAuthorizationOverQueryToken() throws Exception {
        var request = new MockHttpServletRequest("GET", CONTENT_PATH);
        request.addHeader("Authorization", "Bearer " + token);
        request.addParameter("access_token", tokens.issuePreview(43L, "bob", "USER", 1));

        assertAuthenticated(request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Basic ignored", "Bearer invalid"})
    void rejectsInvalidAuthorizationEvenWithValidQueryToken(String authorization) throws Exception {
        var request = new MockHttpServletRequest("GET", CONTENT_PATH);
        request.addHeader("Authorization", authorization);
        request.addParameter("access_token", previewToken);

        assertUnauthorized(request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HEAD", "POST", "DELETE"})
    void rejectsPreviewQueryTokenForNonGetMethods(String method) throws Exception {
        var request = new MockHttpServletRequest(method, CONTENT_PATH);
        request.addParameter("access_token", previewToken);

        assertUnauthorized(request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/me", "/api/assistant/ask", "/api/admin/users", "/api/materials",
            "/api/materials-other/1/content", "/api/materials/1/prepare", "/api/materials/1/content/",
            "/api/materials/1/content;extra=x", "/api/materials//1/content", "/api/materials/1/pages/1/extra",
            "/api/materials/1/pages/1/text/extra", "/api/materials/1/pages/1/text;extra=x"})
    void rejectsPreviewQueryTokenOutsideExactMaterialRoutes(String path) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.addParameter("access_token", previewToken);

        assertUnauthorized(request);
    }

    @Test
    void rejectsInvalidQueryToken() throws Exception {
        var request = new MockHttpServletRequest("GET", CONTENT_PATH);
        request.addParameter("access_token", previewToken + "x");

        assertUnauthorized(request);
    }

    @Test
    void rejectsSessionJwtInQueryString() throws Exception {
        var request = new MockHttpServletRequest("GET", CONTENT_PATH);
        request.addParameter("access_token", token);

        assertUnauthorized(request);
    }

    @ParameterizedTest
    @ValueSource(strings = {CONTENT_PATH, "/api/assistant/ask", "/api/me", "/api/admin/users"})
    void rejectsPreviewJwtInBearerHeader(String path) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.addHeader("Authorization", "Bearer " + previewToken);

        assertUnauthorized(request);
    }

    @Test
    void rejectsQueryTokenEvenWithLegacyAdminHeader() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/admin/users");
        request.addHeader("X-Admin-Token", "test-admin-token");
        request.addParameter("access_token", previewToken);

        assertUnauthorized(request);
    }

    @Test
    void treatsMissingStoredVersionAsVersionOne() throws Exception {
        var users = mock(UserMapper.class);
        var active = new User();
        active.setTokenVersion(null);
        when(users.selectById(42L)).thenReturn(active);
        var request = new MockHttpServletRequest("GET", "/api/me");
        request.addHeader("Authorization", "Bearer " + token);

        assertPassesThrough(new AuthFilter(tokens, null, users), request);
    }

    @Test
    void accountManagementOffBlocksAdminApi() throws Exception {
        var config = new AuthConfigService("local", "open", "jlu.edu.cn", "off");
        var restricted = new AuthFilter(tokens, config);

        assertForbidden(restricted, new MockHttpServletRequest("POST", "/api/admin/users"));
        assertForbidden(restricted, new MockHttpServletRequest("POST", "/api/admin/users/7/password"));
        assertForbidden(restricted, new MockHttpServletRequest("GET", "/api/admin"));
    }

    @Test
    void registrationOffBlocksRegisterButKeepsConfigAndLoginPublic() throws Exception {
        var config = new AuthConfigService("local", "off", "jlu.edu.cn", "on");
        var restricted = new AuthFilter(tokens, config);

        assertForbidden(restricted, new MockHttpServletRequest("POST", "/api/auth/register"));
        assertForbidden(restricted, new MockHttpServletRequest("POST", "/api/auth/register/send-code"));
        assertPassesThrough(restricted, new MockHttpServletRequest("GET", "/api/auth/config"));
        assertPassesThrough(restricted, new MockHttpServletRequest("POST", "/api/auth/login"));
    }

    @Test
    void registrationAndAccountManagementOnLetPublicAndAdminRequestsThrough() throws Exception {
        var config = new AuthConfigService("local", "open", "jlu.edu.cn", "on");
        var open = new AuthFilter(tokens, config);

        assertPassesThrough(open, new MockHttpServletRequest("POST", "/api/auth/register"));
        assertPassesThrough(open, new MockHttpServletRequest("POST", "/api/auth/register/send-code"));
        assertPassesThrough(open, new MockHttpServletRequest("POST", "/api/admin/users"));
        assertPassesThrough(open, new MockHttpServletRequest("GET", "/api/setup/status"));
        assertPassesThrough(open, new MockHttpServletRequest("GET", "/api/setup/update-check"));
        assertPassesThrough(open, new MockHttpServletRequest("POST", "/api/setup/initialize"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "DISABLED"})
    void rejectsStaleSessionAndPreviewVersionsBeforeStatusCheck(String status) throws Exception {
        var users = mock(UserMapper.class);
        var account = new User();
        account.setId(42L);
        account.setStatus(status);
        account.setTokenVersion(2);
        when(users.selectById(42L)).thenReturn(account);
        var filtered = new AuthFilter(tokens, null, users);

        var session = new MockHttpServletRequest("GET", "/api/me");
        session.addHeader("Authorization", "Bearer " + token);
        assertUnauthorized(filtered, session);

        var preview = new MockHttpServletRequest("GET", CONTENT_PATH);
        preview.addParameter("access_token", previewToken);
        assertUnauthorized(filtered, preview);
    }

    @Test
    void adminSupportsBearerJwtAndRejectsDisabledUsersWithAccountDisabledCode() throws Exception {
        var config = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on");
        var users = mock(UserMapper.class);
        User active = new User();
        active.setId(42L);
        active.setStatus("ACTIVE");
        User disabled = new User();
        disabled.setId(43L);
        disabled.setStatus("DISABLED");
        when(users.selectById(42L)).thenReturn(active);
        when(users.selectById(43L)).thenReturn(disabled);

        var userFilter = new AuthFilter(tokens, config, users);

        var adminReq = new MockHttpServletRequest("GET", "/api/admin/users");
        adminReq.addHeader("Authorization", "Bearer " + token);
        var adminRes = new MockHttpServletResponse();
        userFilter.doFilter(adminReq, adminRes, (req, res) -> {
            assertEquals(42L, UserContext.current());
            adminRes.setStatus(SC_NO_CONTENT);
        });
        assertEquals(SC_NO_CONTENT, adminRes.getStatus());
        assertNull(UserContext.current());

        var disabledReq = new MockHttpServletRequest("GET", "/api/me");
        disabledReq.addHeader("Authorization", "Bearer " + tokens.issue(43L, "bob", "USER"));
        var disabledRes = new MockHttpServletResponse();
        userFilter.doFilter(disabledReq, disabledRes, (req, res) -> fail("Filter chain was called"));
        assertEquals(SC_FORBIDDEN, disabledRes.getStatus());
        assertTrue(disabledRes.getContentAsString().contains("ACCOUNT_DISABLED"));

        var invalidAdminReq = new MockHttpServletRequest("GET", "/api/admin/users");
        invalidAdminReq.addHeader("Authorization", "Bearer invalid");
        var invalidAdminRes = new MockHttpServletResponse();
        userFilter.doFilter(invalidAdminReq, invalidAdminRes, (req, res) -> fail("Filter chain was called"));
        assertEquals(SC_UNAUTHORIZED, invalidAdminRes.getStatus());

        SystemSettings updated = new SystemSettings();
        updated.setId(1);
        updated.setInitialized(true);
        updated.setDeployMode("cloud");
        updated.setRegistrationMode("off");
        updated.setAllowedEmailDomains("jlu.edu.cn");
        updated.setDefaultDailyQuota(20);
        config.apply(updated);
        assertForbidden(userFilter, new MockHttpServletRequest("POST", "/api/auth/register"));
    }

    private void assertPassesThrough(AuthFilter filter, MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> response.setStatus(SC_NO_CONTENT));

        assertEquals(SC_NO_CONTENT, response.getStatus());
    }

    private void assertForbidden(AuthFilter filter, MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> fail("Filter chain was called"));

        assertEquals(SC_FORBIDDEN, response.getStatus());
    }

    private void assertAuthenticated(MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> {
            assertEquals(42L, UserContext.current());
            response.setStatus(SC_NO_CONTENT);
        });

        assertEquals(SC_NO_CONTENT, response.getStatus());
        assertNull(UserContext.current());
    }

    private void assertUnauthorized(MockHttpServletRequest request) throws Exception {
        assertUnauthorized(filter, request);
    }

    private void assertUnauthorized(AuthFilter filter, MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> fail("Filter chain was called"));

        assertEquals(SC_UNAUTHORIZED, response.getStatus());
    }
}
