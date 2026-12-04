package com.sujistudy.auth;

import com.sujistudy.entity.User;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.service.QuotaService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
public class AuthController {

    private static final Pattern IPV4_LITERAL = Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}");
    private static final Pattern IPV6_LITERAL = Pattern.compile("[0-9a-fA-F:]+(?:\\.[0-9]{1,3}){0,3}");

    private final UserMapper users;
    private final PasswordHasher hasher;
    private final TokenService tokens;
    private final QuotaService quota;
    private final LlmConfigService llmConfigs;
    private final LoginRateLimiter rateLimiter;
    private final AuthConfigService authConfig;
    private final RegistrationService registration;
    private final ChatModelFactory chatModelFactory;

    public AuthController(UserMapper users, PasswordHasher hasher, TokenService tokens,
                          QuotaService quota, LlmConfigService llmConfigs, LoginRateLimiter rateLimiter,
                          AuthConfigService authConfig, RegistrationService registration) {
        this(users, hasher, tokens, quota, llmConfigs, rateLimiter, authConfig, registration, null);
    }

    @Autowired
    public AuthController(UserMapper users, PasswordHasher hasher, TokenService tokens,
                          QuotaService quota, LlmConfigService llmConfigs, LoginRateLimiter rateLimiter,
                          AuthConfigService authConfig, RegistrationService registration,
                          ChatModelFactory chatModelFactory) {
        this.users = users;
        this.hasher = hasher;
        this.tokens = tokens;
        this.quota = quota;
        this.llmConfigs = llmConfigs;
        this.rateLimiter = rateLimiter;
        this.authConfig = authConfig;
        this.registration = registration;
        this.chatModelFactory = chatModelFactory;
    }

    @GetMapping("/api/auth/config")
    public AuthConfigService.Config config() {
        return authConfig.config();
    }

    @PostMapping("/api/auth/register")
    public ResponseEntity<?> register(@RequestBody RegistrationRequest request) {
        try {
            User user = registration.register(request.username(), request.email(), request.password(),
                    request.verificationCode());
            return ResponseEntity.status(HttpStatus.CREATED).body(UserView.from(user));
        } catch (RegistrationService.RegistrationException exception) {
            return ResponseEntity.status(exception.status()).body(Map.of("error", exception.getMessage()));
        }
    }

    @PostMapping("/api/auth/register/send-code")
    public ResponseEntity<Map<String, String>> sendCode(@RequestBody SendCodeRequest request,
                                                       HttpServletRequest httpRequest) {
        try {
            registration.sendVerificationCode(request.email(), resolveClientIp(httpRequest));
            return ResponseEntity.ok(Map.of());
        } catch (RegistrationService.RegistrationException exception) {
            return ResponseEntity.status(exception.status()).body(Map.of("error", exception.getMessage()));
        }
    }

    @PostMapping("/api/auth/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest request, HttpServletRequest httpRequest) {
        String clientIp = resolveClientIp(httpRequest);
        String account = request == null ? null
                : (request.email() != null && !request.email().isBlank() ? request.email() : request.username());
        if (!rateLimiter.allow(clientIp, account)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "登录尝试过于频繁，请稍后再试"));
        }
        if (request.password() == null || request.password().isBlank()) {
            return incorrectCredentials();
        }
        User user = findLoginUser(request);
        if (user == null || !hasher.verify(request.password(), user.getPasswordHash())) {
            return incorrectCredentials();
        }
        if (user.getStatus() != null && !"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "账户已被禁用，请联系管理员", "code", "ACCOUNT_DISABLED"));
        }
        String token = tokens.issue(user.getId(), user.getUsername(), user.getRole(), user.effectiveTokenVersion());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new LoginResponse(token, UserView.from(user), issuePreview(user)));
    }

    private User findLoginUser(LoginRequest request) {
        if (request.email() != null && !request.email().isBlank()) {
            return findByEmail(request.email());
        }
        if (request.username() == null || request.username().isBlank()) {
            return null;
        }

        String identifier = request.username().strip();
        if (!authConfig.requiresEmailLogin()) {
            User user = users.selectByUsername(identifier);
            if (user != null) {
                return user;
            }
        } else {
            User candidate = users.selectByUsername(identifier);
            if (candidate != null && "ADMIN".equals(candidate.getRole())) {
                return candidate;
            }
        }
        return findByEmail(identifier);
    }

    private User findByEmail(String identifier) {
        String email = AuthConfigService.normalize(identifier);
        if (email.indexOf('@') < 1 || email.length() > 255
                || (authConfig.requiresEmailLogin() && !authConfig.allowsEmail(email))) {
            return null;
        }
        User user = users.selectByEmail(email);
        return user != null && email.equals(AuthConfigService.normalize(user.getEmail())) ? user : null;
    }

    @GetMapping("/api/me")
    public ResponseEntity<?> me(HttpServletRequest request) {
        User user = authenticatedUser(request);
        if (user == null) {
            return unauthorized();
        }
        Long userId = user.getId();
        LlmConfigService.ConfigView llmView = llmConfigs.view(userId);
        boolean hasChatModel = chatModelFactory != null
                ? chatModelFactory.hasEffectiveChatModel(userId)
                : (llmView != null && llmView.configured());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new MeResponse(userId, user.getUsername(), user.getRole(), quota.status(userId), llmView,
                        hasChatModel, issuePreview(user)));
    }

    @PostMapping("/api/auth/preview-token")
    public ResponseEntity<Map<String, String>> previewToken(HttpServletRequest request) {
        User user = authenticatedUser(request);
        if (user == null) {
            return unauthorized();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("previewToken", issuePreview(user)));
    }

    private User authenticatedUser(HttpServletRequest request) {
        User user = users.selectById(UserContext.require());
        TokenService.Claims claims = AuthFilter.claims(request);
        if (user == null || (user.getStatus() != null && !"ACTIVE".equalsIgnoreCase(user.getStatus()))
                || (claims != null && user.effectiveTokenVersion() != claims.tokenVersion())) {
            return null;
        }
        return user;
    }

    private String issuePreview(User user) {
        return tokens.issuePreview(user.getId(), user.getUsername(), user.getRole(), user.effectiveTokenVersion());
    }

    private static ResponseEntity<Map<String, String>> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("error", "未登录或登录已过期", "code", "UNAUTHORIZED"));
    }

    private static ResponseEntity<Map<String, String>> incorrectCredentials() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "用户名或密码错误"));
    }

    static String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String remoteAddr = normalizeIpLiteral(request.getRemoteAddr());
        if (!isTrustedProxy(remoteAddr)) {
            return remoteAddr;
        }
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            String[] parts = forwardedFor.split(",");
            String firstValid = "";
            for (int i = parts.length - 1; i >= 0; i--) {
                String candidate = parseIpLiteral(parts[i]);
                if (candidate.isEmpty()) {
                    continue;
                }
                firstValid = candidate;
                if (!isTrustedProxy(candidate)) {
                    return candidate;
                }
            }
            if (!firstValid.isEmpty()) {
                return firstValid;
            }
        }
        String realIp = parseIpLiteral(request.getHeader("X-Real-IP"));
        if (!realIp.isEmpty()) {
            return realIp;
        }
        return remoteAddr;
    }

    private static boolean isTrustedProxy(String ip) {
        InetAddress address = toInetAddressLiteral(ip);
        if (address == null) {
            return false;
        }
        return address.isLoopbackAddress()
                || address.isSiteLocalAddress()
                || address.isLinkLocalAddress();
    }

    private static String parseIpLiteral(String raw) {
        String normalized = normalizeIpLiteral(raw);
        return toInetAddressLiteral(normalized) != null ? normalized : "";
    }

    private static String normalizeIpLiteral(String raw) {
        if (raw == null) {
            return "";
        }
        String stripped = raw.strip();
        if (stripped.startsWith("[") && stripped.endsWith("]") && stripped.length() > 2) {
            stripped = stripped.substring(1, stripped.length() - 1);
        }
        int zoneIndex = stripped.indexOf('%');
        if (zoneIndex > 0) {
            stripped = stripped.substring(0, zoneIndex);
        }
        return stripped.toLowerCase(Locale.ROOT);
    }

    private static InetAddress toInetAddressLiteral(String ip) {
        if (ip == null || ip.isEmpty()) {
            return null;
        }
        boolean looksLikeIp = IPV4_LITERAL.matcher(ip).matches()
                || (ip.contains(":") && IPV6_LITERAL.matcher(ip).matches());
        if (!looksLikeIp) {
            return null;
        }
        try {
            return InetAddress.getByName(ip);
        } catch (UnknownHostException exception) {
            return null;
        }
    }

    public record LoginRequest(String username, String password, String email) {
    }

    public record RegistrationRequest(String username, String email, String password, String verificationCode) {
        public RegistrationRequest(String username, String email, String password) {
            this(username, email, password, null);
        }
    }

    public record SendCodeRequest(String email) {
    }

    public record LoginResponse(String token, UserView user, String previewToken) {
        public LoginResponse(String token, UserView user) {
            this(token, user, null);
        }
    }

    public record UserView(Long id, String username, String role) {
        public static UserView from(User user) {
            return new UserView(user.getId(), user.getUsername(), user.getRole());
        }
    }

    public record MeResponse(Long id, String username, String role, QuotaService.QuotaStatus quota,
                             LlmConfigService.ConfigView llm, boolean hasChatModel, String previewToken) {
        public MeResponse(Long id, String username, String role, QuotaService.QuotaStatus quota,
                          LlmConfigService.ConfigView llm) {
            this(id, username, role, quota, llm, llm != null && llm.configured());
        }

        public MeResponse(Long id, String username, String role, QuotaService.QuotaStatus quota,
                          LlmConfigService.ConfigView llm, boolean hasChatModel) {
            this(id, username, role, quota, llm, hasChatModel, null);
        }
    }
}
