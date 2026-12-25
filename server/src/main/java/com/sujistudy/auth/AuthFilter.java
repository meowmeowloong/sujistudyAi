package com.sujistudy.auth;

import com.sujistudy.entity.User;
import com.sujistudy.mapper.UserMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

public class AuthFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";
    private static final String CLAIMS_ATTRIBUTE = AuthFilter.class.getName() + ".claims";
    private static final Pattern PREVIEW_PATH =
            Pattern.compile("/api/materials/[0-9]+/(?:content|pages/[0-9]+|pages/[0-9]+/text|assets/[A-Za-z0-9._-]+)");

    private final TokenService tokens;
    private final AuthConfigService authConfig;
    private final UserMapper users;

    public AuthFilter(TokenService tokens) {
        this(tokens, null, null);
    }

    public AuthFilter(TokenService tokens, AuthConfigService config) {
        this(tokens, config, null);
    }

    public AuthFilter(TokenService tokens, AuthConfigService config, UserMapper users) {
        this.tokens = tokens;
        this.authConfig = config;
        this.users = users;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        AuthConfigService.Config current = authConfig == null ? null : authConfig.config();
        boolean accountManagementEnabled = current == null || current.accountManagementEnabled();
        String authorization = request.getHeader("Authorization");

        if (path.equals("/api/admin") || path.startsWith("/api/admin/")) {
            if (!accountManagementEnabled) {
                reject(response, HttpServletResponse.SC_FORBIDDEN, "{\"error\":\"账户管理已关闭\"}");
                return;
            }
            if (authorization == null) {
                if (request.getParameter("access_token") == null) {
                    chain.doFilter(request, response);
                } else {
                    unauthorized(response);
                }
                return;
            }
        }
        if (isRegistrationPath(path) && authConfig != null && !authConfig.registrationEnabled()) {
            reject(response, HttpServletResponse.SC_FORBIDDEN, "{\"error\":\"未开放注册\"}");
            return;
        }
        if (isPublicPath(path)) {
            chain.doFilter(request, response);
            return;
        }

        String token = extractBearerToken(authorization);
        TokenService.TokenType type = TokenService.TokenType.SESSION;
        if (authorization == null && "GET".equals(request.getMethod()) && PREVIEW_PATH.matcher(path).matches()
                && request.getRequestURI().equals(request.getContextPath() + path)) {
            token = request.getParameter("access_token");
            type = TokenService.TokenType.PREVIEW;
        }
        if (token == null) {
            unauthorized(response);
            return;
        }

        authenticateAndProceed(token, type, request, response, chain);
    }

    private void authenticateAndProceed(String token, TokenService.TokenType expectedType, HttpServletRequest request,
                                        HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        TokenService.Claims claims;
        try {
            claims = tokens.verify(token);
        } catch (IllegalArgumentException exception) {
            unauthorized(response);
            return;
        }
        if (claims.type() != expectedType) {
            unauthorized(response);
            return;
        }

        Long userId = claims.userId();
        if (users != null) {
            User user = users.selectById(userId);
            if (user == null || user.effectiveTokenVersion() != claims.tokenVersion()) {
                unauthorized(response);
                return;
            }
            if (user.getStatus() != null && !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
                reject(response, HttpServletResponse.SC_FORBIDDEN,
                        "{\"error\":\"账户已被禁用，请联系管理员\",\"code\":\"ACCOUNT_DISABLED\"}");
                return;
            }
        }

        request.setAttribute(CLAIMS_ATTRIBUTE, claims);
        UserContext.set(userId);
        try {
            chain.doFilter(request, response);
        } finally {
            request.removeAttribute(CLAIMS_ATTRIBUTE);
            UserContext.clear();
        }
    }

    static TokenService.Claims claims(HttpServletRequest request) {
        return (TokenService.Claims) request.getAttribute(CLAIMS_ATTRIBUTE);
    }

    private static boolean isRegistrationPath(String path) {
        return path.equals("/api/auth/register") || path.equals("/api/auth/register/send-code");
    }

    private static boolean isPublicPath(String path) {
        return (!path.equals("/api") && !path.startsWith("/api/"))
                || path.equals("/api/ping")
                || path.equals("/api/auth/login")
                || path.equals("/api/auth/config")
                || isRegistrationPath(path)
                || path.equals("/api/setup/status")
                || path.equals("/api/setup/update-check")
                || path.equals("/api/setup/initialize")
                || path.equals("/api/desktop/status")
                || path.equals("/api/desktop/shutdown")
                || path.equals("/api/desktop/session");
    }

    private static String extractBearerToken(String authorization) {
        if (authorization != null && authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return authorization.substring(BEARER.length());
        }
        return null;
    }

    private static void unauthorized(HttpServletResponse response) throws IOException {
        reject(response, HttpServletResponse.SC_UNAUTHORIZED,
                "{\"error\":\"未登录或登录已过期\",\"code\":\"UNAUTHORIZED\"}");
    }

    private static void reject(HttpServletResponse response, int status, String body) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(body);
    }
}
