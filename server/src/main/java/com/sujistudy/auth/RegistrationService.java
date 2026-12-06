package com.sujistudy.auth;

import com.sujistudy.entity.User;
import com.sujistudy.mapper.UserMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.util.Locale;
import java.util.UUID;

@Service
public class RegistrationService {
    private static final int USERNAME_LIMIT = 64;

    private final UserMapper users;
    private final PasswordHasher hasher;
    private final AuthConfigService authConfig;
    private final EmailVerificationService emailVerification;

    public RegistrationService(UserMapper users, PasswordHasher hasher, AuthConfigService authConfig) {
        this(users, hasher, authConfig, null);
    }

    @Autowired
    public RegistrationService(UserMapper users, PasswordHasher hasher, AuthConfigService authConfig,
                               EmailVerificationService emailVerification) {
        this.users = users;
        this.hasher = hasher;
        this.authConfig = authConfig;
        this.emailVerification = emailVerification;
    }

    public User register(String username, String email, String password) {
        return register(username, email, password, null);
    }

    public User register(String username, String email, String password, String verificationCode) {
        AuthConfigService.Config current = requireRegistration();
        boolean open = "open".equals(current.registrationMode());
        if (open && !current.emailVerifyEnabled()) {
            return createUsernameAccount(username, password);
        }

        String normalizedEmail = allowedEmail(email, current);
        String name = open ? validateUsername(username) : usernameForEmail(normalizedEmail);
        if (current.emailVerifyEnabled()) {
            validatePassword(password);
            verificationService().verify(normalizedEmail, verificationCode);
        }
        return createAccount(name, normalizedEmail, password, "USER", null);
    }

    public void sendVerificationCode(String email, String ip) {
        AuthConfigService.Config current = requireRegistration();
        if (!current.emailVerifyEnabled()) {
            throw new RegistrationException(HttpStatus.FORBIDDEN, "邮箱验证码未启用");
        }
        verificationService().send(allowedEmail(email, current), ip);
    }

    private AuthConfigService.Config requireRegistration() {
        AuthConfigService.Config current = authConfig.config();
        if (!current.accountManagementEnabled() || "off".equals(current.registrationMode())) {
            throw new RegistrationException(HttpStatus.FORBIDDEN, "未开放注册");
        }
        return current;
    }

    private static String allowedEmail(String email, AuthConfigService.Config current) {
        String normalized = AuthConfigService.normalize(email);
        boolean valid = current.emailVerifyEnabled() ? AuthConfigService.isValidSmtpEmailSyntax(normalized)
                : AuthConfigService.isValidEmailSyntax(normalized);
        if (!valid) {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "请输入允许的邮箱");
        }
        var domains = current.allowedEmailDomains();
        if (!domains.isEmpty() && !domains.contains(AuthConfigService.emailDomain(normalized))) {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "请输入允许的邮箱");
        }
        return normalized;
    }

    private EmailVerificationService verificationService() {
        if (emailVerification == null) {
            throw EmailVerificationService.unavailable();
        }
        return emailVerification;
    }

    User createUsernameAccount(String username, String password) {
        String name = validateUsername(username);
        return createAccount(name, null, password, "USER", null);
    }

    User createByAdmin(String username, String email, String password, String role, Integer dailyQuotaOverride) {
        String targetRole = (role == null || role.isBlank()) ? "USER" : role.strip().toUpperCase(Locale.ROOT);
        if (!"USER".equals(targetRole) && !"ADMIN".equals(targetRole)) {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "角色必须为 USER 或 ADMIN");
        }
        if (dailyQuotaOverride != null && dailyQuotaOverride < -1) {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "个人每日限额不能小于 -1");
        }
        String normalizedEmail = null;
        if (email != null && !email.isBlank()) {
            normalizedEmail = AuthConfigService.normalize(email);
            if (!AuthConfigService.isValidEmailSyntax(normalizedEmail)) {
                throw new RegistrationException(HttpStatus.BAD_REQUEST, "邮箱格式无效");
            }
        }
        String finalUsername;
        if (username != null && !username.isBlank()) {
            finalUsername = validateUsername(username);
        } else if (normalizedEmail != null) {
            finalUsername = usernameForEmail(normalizedEmail);
        } else {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "用户名必须为 1 到 64 个字符");
        }
        return createAccount(finalUsername, normalizedEmail, password, targetRole, dailyQuotaOverride);
    }

    private static String validateUsername(String username) {
        String name = username == null ? "" : username.strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > USERNAME_LIMIT) {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "用户名必须为 1 到 64 个字符");
        }
        String comparableName = Normalizer.normalize(name, Normalizer.Form.NFKD).replaceAll("[\\p{M}\\p{Cf}]", "");
        if (RootAccountInitializer.ROOT_USERNAME.equalsIgnoreCase(comparableName)) {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "此用户名已保留");
        }
        return name;
    }

    private static void validatePassword(String password) {
        if (password == null || password.isBlank()) {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "密码不能为空");
        }
    }

    private User createAccount(String username, String email, String password, String role, Integer dailyQuotaOverride) {
        validatePassword(password);
        User user = new User();
        user.setUsername(username);
        user.setEmail(email);
        user.setPasswordHash(hasher.hash(password));
        user.setRole(role);
        user.setStatus("ACTIVE");
        user.setDailyQuotaOverride(dailyQuotaOverride);
        try {
            users.insert(user);
        } catch (DuplicateKeyException exception) {
            throw new RegistrationException(HttpStatus.CONFLICT, email == null ? "用户名已存在" : "邮箱已存在");
        }
        return user;
    }

    private static String usernameForEmail(String email) {
        if (email.length() <= USERNAME_LIMIT) {
            return email;
        }
        String suffix = "-" + UUID.randomUUID();
        int prefixLength = Math.min(email.indexOf('@'), USERNAME_LIMIT - suffix.length());
        return email.substring(0, prefixLength) + suffix;
    }

    static final class RegistrationException extends RuntimeException {
        private final HttpStatus status;

        RegistrationException(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }

        HttpStatus status() {
            return status;
        }
    }
}
