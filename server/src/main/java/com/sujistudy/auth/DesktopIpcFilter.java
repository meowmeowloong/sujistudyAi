package com.sujistudy.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public class DesktopIpcFilter extends OncePerRequestFilter {

    private static final String TOKEN_HEADER = "X-Desktop-Token";

    private final String expectedToken;

    public DesktopIpcFilter(String expectedToken) {
        this.expectedToken = expectedToken;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (expectedToken == null || expectedToken.isBlank()) {
            chain.doFilter(request, response);
            return;
        }
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        if (path.equals("/api") || path.startsWith("/api/")) {
            String actualToken = request.getHeader(TOKEN_HEADER);
            if (actualToken == null || !MessageDigest.isEqual(
                    expectedToken.getBytes(StandardCharsets.UTF_8),
                    actualToken.getBytes(StandardCharsets.UTF_8))) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.getWriter().write("{\"error\":\"桌面端本地访问凭证无效\",\"code\":\"DESKTOP_IPC_UNAUTHORIZED\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
