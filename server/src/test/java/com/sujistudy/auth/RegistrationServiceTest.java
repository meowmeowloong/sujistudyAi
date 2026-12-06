package com.sujistudy.auth;

import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RegistrationServiceTest {
    private static final String EMAIL = "student@jlu.edu.cn";
    private static final String IP = "203.0.113.15";
    private final UserMapper users = mock(UserMapper.class);
    private final PasswordHasher hasher = mock(PasswordHasher.class);

    @Test
    void openRegistrationCreatesUserWithHashedPassword() {
        when(hasher.hash("fixture password")).thenReturn("stored-hash");

        User user = service("local", "open", "on").register(" alice ", null, "fixture password");

        assertEquals("alice", user.getUsername());
        assertEquals("USER", user.getRole());
        assertEquals("stored-hash", user.getPasswordHash());
        assertNull(user.getEmail());
        verify(users).insert(user);
    }

    @ParameterizedTest
    @ValueSource(strings = {"root", "ROOT", "ＲＯＯＴ", "ròot"})
    void rootUsernameIsReserved(String username) {
        var exception = assertThrows(RegistrationService.RegistrationException.class,
                () -> service("local", "open", "on").register(username, null, "fixture password"));

        assertEquals(HttpStatus.BAD_REQUEST, exception.status());
        verifyNoInteractions(users, hasher);
    }

    @Test
    void disabledRegistrationRejectsBeforePersisting() {
        var registrationOff = service("local", "off", "on");
        var managementOff = service("cloud", "open", "off");

        for (var service : new RegistrationService[]{registrationOff, managementOff}) {
            var exception = assertThrows(RegistrationService.RegistrationException.class,
                    () -> service.register("alice", null, "fixture password"));
            assertEquals(HttpStatus.FORBIDDEN, exception.status());
            assertEquals("未开放注册", exception.getMessage());
        }
        verifyNoInteractions(users, hasher);
    }

    @Test
    void normalizesEmailAndFitsLongAddressesIntoUsernameSchema() {
        var service = service("cloud", "jlu-email", "on");
        User shortAddress = service.register(null, " Student@JLU.EDU.CN ", "fixture password");
        String longAddress = "a".repeat(64) + "@jlu.edu.cn";
        User longAddressUser = service.register(null, longAddress, "fixture password");

        assertEquals("student@jlu.edu.cn", shortAddress.getEmail());
        assertEquals(shortAddress.getEmail(), shortAddress.getUsername());
        assertEquals(longAddress, longAddressUser.getEmail());
        assertTrue(longAddressUser.getUsername().length() <= 64);
        assertEquals("USER", longAddressUser.getRole());
        verify(users).insert(shortAddress);
        verify(users).insert(longAddressUser);
    }

    @Test
    void databaseDuplicateReturnsConflictForEmail() {
        when(users.insert(any(User.class))).thenThrow(new DuplicateKeyException("fixture duplicate"));

        var exception = assertThrows(RegistrationService.RegistrationException.class,
                () -> service("cloud", "jlu-email", "on").register(null, "student@jlu.edu.cn", "fixture password"));

        assertEquals(HttpStatus.CONFLICT, exception.status());
        assertEquals("邮箱已存在", exception.getMessage());
    }

    @Test
    void disabledVerificationSkipsVerificationAndBlocksSend() {
        var verification = mock(EmailVerificationService.class);
        var config = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on");
        var registration = new RegistrationService(users, hasher, config, verification);

        User registered = registration.register(null, EMAIL, "fixture password", "123456");
        var exception = assertThrows(RegistrationService.RegistrationException.class,
                () -> registration.sendVerificationCode(EMAIL, IP));

        assertEquals(EMAIL, registered.getEmail());
        assertEquals(HttpStatus.FORBIDDEN, exception.status());
        verifyNoInteractions(verification);
    }

    @ParameterizedTest
    @ValueSource(strings = {"jlu-email", "open"})
    void checksCodeBeforeWritingUserInBothRegistrationModes(String mode) {
        var verification = mock(EmailVerificationService.class);
        var registration = verifiedService(mode, verification);

        User registered = registration.register("alice", " Student@JLU.EDU.CN ", "fixture password", "031234");

        assertEquals(EMAIL, registered.getEmail());
        assertEquals("open".equals(mode) ? "alice" : EMAIL, registered.getUsername());
        var order = inOrder(verification, users);
        order.verify(verification).verify(EMAIL, "031234");
        order.verify(users).insert(registered);
    }

    @ParameterizedTest
    @ValueSource(strings = {"student@example.edu", "a..b@jlu.edu.cn", "jlu.edu.cn", "student@jlu.edu.cn\r\nbcc:x"})
    void validatesEmailBeforeSending(String email) {
        var verification = mock(EmailVerificationService.class);
        var registration = verifiedService("jlu-email", verification);

        var exception = assertThrows(RegistrationService.RegistrationException.class,
                () -> registration.sendVerificationCode(email, IP));

        assertEquals(HttpStatus.BAD_REQUEST, exception.status());
        verifyNoInteractions(verification, users, hasher);
    }

    @Test
    void usesEmailAndIpCooldownAndAcceptsSentCodeOnlyOnce() {
        var redis = mock(StringRedisTemplate.class);
        var sender = mock(SmtpEmailCodeSender.class);
        var verification = new EmailVerificationService(redis, sender, "fixture-signing-key");
        var registration = verifiedService("jlu-email", verification);
        Set<String> cooldownKeys = new HashSet<>();
        when(redis.execute(any(), anyList(), anyString(), eq("60"), eq("5"))).thenAnswer(invocation -> {
            List<String> keys = invocation.getArgument(1);
            assertEquals(3, keys.size());
            assertFalse(keys.get(0).contains(EMAIL));
            if (cooldownKeys.contains(keys.get(1)) || cooldownKeys.contains(keys.get(2))) {
                return 0L;
            }
            cooldownKeys.add(keys.get(1));
            cooldownKeys.add(keys.get(2));
            return 1L;
        });
        var storedDigest = ArgumentCaptor.forClass(String.class);
        when(redis.execute(any(), anyList(), anyString(), anyString(), eq("600"), eq("5"))).thenReturn(1L);

        registration.sendVerificationCode(" Student@JLU.EDU.CN ", IP);

        var code = ArgumentCaptor.forClass(String.class);
        verify(sender).send(eq(EMAIL), code.capture());
        assertTrue(code.getValue().matches("[0-9]{6}"));
        verify(redis).execute(any(), anyList(), anyString(), storedDigest.capture(), eq("600"), eq("5"));
        assertTrue(storedDigest.getValue().matches("[a-f0-9]{64}"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, assertThrows(RegistrationService.RegistrationException.class,
                () -> registration.sendVerificationCode("other@jlu.edu.cn", IP)).status());
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, assertThrows(RegistrationService.RegistrationException.class,
                () -> registration.sendVerificationCode(EMAIL, "203.0.113.16")).status());
        verify(sender, times(1)).send(anyString(), anyString());

        when(redis.execute(any(), anyList(), eq(storedDigest.getValue()), eq("5"))).thenReturn(1L, -1L);
        User account = registration.register(null, EMAIL, "fixture password", code.getValue());
        var reused = assertThrows(RegistrationService.RegistrationException.class,
                () -> registration.register(null, EMAIL, "fixture password", code.getValue()));

        assertEquals(HttpStatus.BAD_REQUEST, reused.status());
        assertEquals("邮箱验证码已失效，请重新获取", reused.getMessage());
        verify(users, times(1)).insert(account);
    }

    @Test
    void missingAndWrongCodesAreRejectedAndFiveFailuresBlockRegistration() {
        var redis = mock(StringRedisTemplate.class);
        var sender = mock(SmtpEmailCodeSender.class);
        var registration = verifiedService("jlu-email", new EmailVerificationService(redis, sender, "fixture-signing-key"));
        var missing = assertThrows(RegistrationService.RegistrationException.class,
                () -> registration.register(null, EMAIL, "fixture password"));
        assertEquals("请输入邮箱验证码", missing.getMessage());
        verifyNoInteractions(redis);

        when(redis.execute(any(), anyList(), anyString(), eq("5"))).thenReturn(0L, 0L, 0L, 0L, -2L);
        for (int attempt = 1; attempt <= 4; attempt++) {
            var wrong = assertThrows(RegistrationService.RegistrationException.class,
                    () -> registration.register(null, EMAIL, "fixture password", "123456"));
            assertEquals(HttpStatus.BAD_REQUEST, wrong.status());
        }
        var blocked = assertThrows(RegistrationService.RegistrationException.class,
                () -> registration.register(null, EMAIL, "fixture password", "654321"));

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, blocked.status());
        assertTrue(blocked.getMessage().contains("错误次数过多"));
        verifyNoInteractions(users, hasher);
    }

    @Test
    void reportsInvalidSmtpConfigurationBeforeUsingRedis() {
        var redis = mock(StringRedisTemplate.class);
        var invalidSenders = List.of(
                new SmtpEmailCodeSender("", 0, "", "", "", true),
                new SmtpEmailCodeSender("smtp.example.edu", "invalid", "", "", "mail@example.edu", "true"),
                new SmtpEmailCodeSender("smtp.example.edu", "465", "", "", "mail@example.edu", "invalid"),
                new SmtpEmailCodeSender("smtp://smtp.example.edu", "465", "", "", "mail@example.edu", "true"));

        for (var sender : invalidSenders) {
            var registration = verifiedService("jlu-email",
                    new EmailVerificationService(redis, sender, "fixture-signing-key"));
            var error = assertThrows(RegistrationService.RegistrationException.class,
                    () -> registration.sendVerificationCode(EMAIL, IP));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.status());
            assertTrue(error.getMessage().contains("邮件服务配置"));
        }

        verifyNoInteractions(redis, users);
    }

    @Test
    void failsClosedWhenRedisUnavailable() {
        var redis = mock(StringRedisTemplate.class);
        var sender = mock(SmtpEmailCodeSender.class);
        var registration = verifiedService("jlu-email", new EmailVerificationService(redis, sender, "fixture-signing-key"));
        when(redis.execute(any(), anyList(), anyString(), eq("5")))
                .thenThrow(new RedisConnectionFailureException("fixture connection failure"));

        var error = assertThrows(RegistrationService.RegistrationException.class,
                () -> registration.register(null, EMAIL, "fixture password", "123456"));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.status());
        verifyNoInteractions(sender, users, hasher);
    }

    @Test
    void emptyWhitelistRegistersAnyEmailDomain() {
        var verification = mock(EmailVerificationService.class);
        var registration = emptyWhitelistService(false, verification);

        User registered = registration.register(null, " Anyone@Example.COM ", "fixture password");

        assertEquals("anyone@example.com", registered.getEmail());
        assertEquals("anyone@example.com", registered.getUsername());
        assertEquals("USER", registered.getRole());
        verify(users).insert(registered);
        verifyNoInteractions(verification);
    }

    @Test
    void emptyWhitelistStillRejectsMalformedEmail() {
        var verification = mock(EmailVerificationService.class);
        var registration = emptyWhitelistService(true, verification);

        var exception = assertThrows(RegistrationService.RegistrationException.class,
                () -> registration.sendVerificationCode("not-an-email", IP));

        assertEquals(HttpStatus.BAD_REQUEST, exception.status());
        verifyNoInteractions(verification, users, hasher);
    }

    private RegistrationService verifiedService(String mode, EmailVerificationService verification) {
        var config = new AuthConfigService("local", mode, "jlu.edu.cn", "on");
        var row = new SystemSettings();
        row.setDeployMode("local");
        row.setRegistrationMode(mode);
        row.setAllowedEmailDomains("jlu.edu.cn");
        row.setEmailVerifyEnabled(true);
        config.apply(row);
        return new RegistrationService(users, hasher, config, verification);
    }

    private RegistrationService emptyWhitelistService(boolean emailVerifyEnabled, EmailVerificationService verification) {
        var config = new AuthConfigService("cloud", "jlu-email", "", "on");
        var row = new SystemSettings();
        row.setDeployMode("cloud");
        row.setRegistrationMode("jlu-email");
        row.setAllowedEmailDomains("");
        row.setEmailVerifyEnabled(emailVerifyEnabled);
        config.apply(row);
        assertTrue(config.config().allowedEmailDomains().isEmpty());
        return new RegistrationService(users, hasher, config, verification);
    }

    private RegistrationService service(String deployMode, String registrationMode, String accountManagement) {
        var authConfig = new AuthConfigService(deployMode, registrationMode, "jlu.edu.cn", accountManagement);
        return new RegistrationService(users, hasher, authConfig);
    }
}
