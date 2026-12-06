package com.sujistudy.auth;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AuthConfigServiceTest {

    @Test
    void localOpenKeepsUsernameRegistration() {
        var service = new AuthConfigService("local", "open", "jlu.edu.cn", "on");

        assertEquals(new AuthConfigService.Config("local", "open", List.of("jlu.edu.cn"), true),
                service.config());
        assertTrue(service.registrationEnabled());
    }

    @ParameterizedTest
    @ValueSource(strings = {"off", "open", "jlu-email"})
    void cloudRespectsConfiguredRegistrationMode(String mode) {
        var service = new AuthConfigService("cloud", mode, "jlu.edu.cn", "on");

        assertEquals(mode, service.config().registrationMode());
        assertEquals(service.registrationEnabled(), !"off".equals(mode));
    }

    @Test
    void accountManagementAndLocalRegistrationCanBeDisabledIndependently() {
        var registrationOff = new AuthConfigService("local", "off", "jlu.edu.cn", "on");
        var managementOff = new AuthConfigService("cloud", "open", "jlu.edu.cn", "off");

        assertFalse(registrationOff.registrationEnabled());
        assertTrue(registrationOff.config().accountManagementEnabled());
        assertFalse(managementOff.registrationEnabled());
        assertFalse(managementOff.config().accountManagementEnabled());
        assertEquals("open", managementOff.config().registrationMode());
    }

    @Test
    void whitelistUsesTheEntireNormalizedDomain() {
        var service = new AuthConfigService("local", "jlu-email", " JLU.EDU.CN, , mail.example.cn, JLU.EDU.CN ", "on");

        assertEquals(List.of("jlu.edu.cn", "mail.example.cn"), service.config().allowedEmailDomains());
        assertTrue(service.allowsEmail(" Student+study@JLU.EDU.CN "));
        assertTrue(service.allowsEmail("student@mail.example.cn"));
        assertFalse(service.allowsEmail("student@notjlu.edu.cn"));
        assertFalse(service.allowsEmail("student@sub.jlu.edu.cn"));
        assertFalse(service.allowsEmail("student@jlu.edu.cn.example"));
        assertFalse(service.allowsEmail("student@@jlu.edu.cn"));
        assertFalse(service.allowsEmail("stu dent@jlu.edu.cn"));
    }

    @Test
    void emptyWhitelistAllowsAnyValidEmail() {
        var service = new AuthConfigService("cloud", "jlu-email", "", "on");

        assertTrue(service.config().allowedEmailDomains().isEmpty());
        assertTrue(service.allowsEmail("anyone@example.com"));
        assertTrue(service.allowsEmail("student@jlu.edu.cn"));
        assertFalse(service.allowsEmail("not-an-email"));
    }

    @Test
    void nonEmptyWhitelistStillRestrictsDomains() {
        var service = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on");

        assertFalse(service.allowsEmail("anyone@example.com"));
        assertTrue(service.allowsEmail("student@jlu.edu.cn"));
    }

    @Test
    void unknownDeployModeDoesNotFallBackToLocal() {
        assertThrows(IllegalArgumentException.class,
                () -> new AuthConfigService("wrong", "open", "jlu.edu.cn", "on"));
    }
}
