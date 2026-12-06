package com.sujistudy.auth;

import com.sujistudy.entity.SystemSettings;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SystemSettingsServiceTest {

    private final SystemSettingsMapper settingsMapper = mock(SystemSettingsMapper.class);
    private final UserMapper userMapper = mock(UserMapper.class);

    @Test
    void legacyDatabaseWithExistingUsersAutoMarksInitializedFromEnv() {
        var authConfig = new AuthConfigService("cloud", "open", "jlu.edu.cn,example.edu", "on", 35);
        when(settingsMapper.find()).thenReturn(null);
        when(userMapper.selectCount(null)).thenReturn(3L);

        var service = new SystemSettingsService(settingsMapper, userMapper, authConfig);
        service.run(null);

        var captor = ArgumentCaptor.forClass(SystemSettings.class);
        verify(settingsMapper).upsert(captor.capture());
        assertTrue(captor.getValue().isInitialized());
        assertEquals("cloud", captor.getValue().getDeployMode());
        assertEquals("open", captor.getValue().getRegistrationMode());
        assertEquals("jlu.edu.cn,example.edu", captor.getValue().getAllowedEmailDomains());
        assertEquals(35, captor.getValue().getDefaultDailyQuota());

        assertTrue(authConfig.config().initialized());
        assertEquals("cloud", authConfig.config().deployMode());
        assertEquals(35, authConfig.config().defaultDailyQuota());
    }

    @Test
    void freshEmptyDatabaseKeepsUninitializedFalse() {
        var authConfig = new AuthConfigService("local", "open", "jlu.edu.cn", "on", 20);
        when(settingsMapper.find()).thenReturn(null);
        when(userMapper.selectCount(null)).thenReturn(0L);

        var service = new SystemSettingsService(settingsMapper, userMapper, authConfig);
        service.run(null);

        var captor = ArgumentCaptor.forClass(SystemSettings.class);
        verify(settingsMapper).upsert(captor.capture());
        assertFalse(captor.getValue().isInitialized());
        assertFalse(authConfig.config().initialized());
        assertFalse(authConfig.config().emailVerifyEnabled());
    }

    @Test
    void existingSettingsRowOverridesEnvDefaults() {
        var authConfig = new AuthConfigService("local", "open", "jlu.edu.cn", "on", 20);
        SystemSettings row = new SystemSettings();
        row.setId(1);
        row.setInitialized(true);
        row.setDeployMode("cloud");
        row.setRegistrationMode("off");
        row.setAllowedEmailDomains("mail.jlu.edu.cn");
        row.setDefaultDailyQuota(50);
        row.setEmailVerifyEnabled(true);
        when(settingsMapper.find()).thenReturn(row);

        var service = new SystemSettingsService(settingsMapper, userMapper, authConfig);
        service.run(null);

        verify(settingsMapper, never()).upsert(any());
        assertTrue(authConfig.config().initialized());
        assertEquals("cloud", authConfig.config().deployMode());
        assertEquals("off", authConfig.config().registrationMode());
        assertEquals(List.of("mail.jlu.edu.cn"), authConfig.config().allowedEmailDomains());
        assertEquals(50, authConfig.config().defaultDailyQuota());
        assertTrue(authConfig.config().emailVerifyEnabled());
    }

    @Test
    void settingsPatchUsesLockedRowAndPublishesOnlyAfterCommit() {
        var authConfig = new AuthConfigService("local", "open", "jlu.edu.cn", "on");
        var service = new SystemSettingsService(settingsMapper, userMapper, authConfig);
        var locked = new SystemSettings();
        locked.setInitialized(true);
        locked.setDeployMode("cloud");
        locked.setRegistrationMode("jlu-email");
        locked.setAllowedEmailDomains("mail.jlu.edu.cn");
        locked.setDefaultDailyQuota(25);
        locked.setEmailVerifyEnabled(true);
        when(settingsMapper.lockRow()).thenReturn(locked);

        TransactionSynchronizationManager.initSynchronization();
        try {
            var effective = service.updateSettings(null, null, null, 50);

            assertEquals("cloud", effective.deployMode());
            assertEquals("jlu-email", effective.registrationMode());
            assertEquals(List.of("mail.jlu.edu.cn"), effective.allowedEmailDomains());
            assertEquals(50, effective.defaultDailyQuota());
            assertTrue(effective.emailVerifyEnabled());
            assertFalse(authConfig.config().emailVerifyEnabled());
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            assertEquals(effective, authConfig.config());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void settingsPatchAllowsEmptyWhitelistWithEmailVerification() {
        var authConfig = new AuthConfigService("local", "open", "jlu.edu.cn", "on");
        var service = new SystemSettingsService(settingsMapper, userMapper, authConfig);
        var locked = new SystemSettings();
        locked.setInitialized(true);
        locked.setDeployMode("cloud");
        locked.setRegistrationMode("jlu-email");
        locked.setAllowedEmailDomains("");
        locked.setDefaultDailyQuota(20);
        locked.setEmailVerifyEnabled(true);
        when(settingsMapper.lockRow()).thenReturn(locked);

        var effective = service.updateSettings(null, "jlu-email", List.of(), null, true);

        assertEquals("jlu-email", effective.registrationMode());
        assertTrue(effective.allowedEmailDomains().isEmpty());
        assertTrue(effective.emailVerifyEnabled());
        var captor = ArgumentCaptor.forClass(SystemSettings.class);
        verify(settingsMapper).upsert(captor.capture());
        assertEquals("", captor.getValue().getAllowedEmailDomains());
    }

    @Test
    void rolledBackSettingsPatchLeavesRuntimeSwitchUntouched() {
        var authConfig = new AuthConfigService("local", "open", "jlu.edu.cn", "on");
        var service = new SystemSettingsService(settingsMapper, userMapper, authConfig);

        TransactionSynchronizationManager.initSynchronization();
        try {
            var effective = service.updateSettings(null, null, null, null, true);
            assertTrue(effective.emailVerifyEnabled());
            TransactionSynchronizationManager.getSynchronizations().forEach(sync ->
                    sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

            assertFalse(authConfig.config().emailVerifyEnabled());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
