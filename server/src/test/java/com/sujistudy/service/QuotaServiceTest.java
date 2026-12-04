package com.sujistudy.service;

import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.User;
import com.sujistudy.entity.UserLlmConfig;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.mapper.UserQuotaMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuotaServiceTest {
    private static final LocalDate DATABASE_DATE = LocalDate.of(2026, 11, 28);
    private final UserQuotaMapper quota = mock(UserQuotaMapper.class);
    private final UserLlmConfigMapper configs = mock(UserLlmConfigMapper.class);
    private final UserMapper users = mock(UserMapper.class);
    private final QuotaService service = new QuotaService(quota, configs, 20);

    @Test
    void incrementsQuotaBeforeReadingRemaining() {
        when(quota.today()).thenReturn(DATABASE_DATE);
        when(quota.increment(7L, DATABASE_DATE, 20)).thenReturn(1);
        when(quota.usedOn(7L, DATABASE_DATE)).thenReturn(19);

        assertEquals(1, service.consume(7L));

        var order = inOrder(quota);
        order.verify(quota).today();
        order.verify(quota).ensureDate(7L, DATABASE_DATE);
        order.verify(quota).increment(7L, DATABASE_DATE, 20);
        order.verify(quota).usedOn(7L, DATABASE_DATE);
    }

    @Test
    void rejectsWhenConditionalUpdateAffectsNoRows() {
        when(quota.today()).thenReturn(DATABASE_DATE);

        assertThrows(QuotaExhaustedException.class, () -> service.consume(7L));

        verify(quota).increment(7L, DATABASE_DATE, 20);
        verify(quota, never()).usedOn(7L, DATABASE_DATE);
    }

    @Test
    void skipsDeductionWhenUserHasOwnKey() {
        var cloud = serviceFor("cloud");
        when(configs.findByUserAndCapability(7L, "CHAT")).thenReturn(new UserLlmConfig());
        when(quota.usedToday(7L)).thenReturn(20);

        assertEquals(new QuotaService.Admission(0, true), cloud.admit(7L));
        assertEquals(new QuotaService.QuotaStatus(20, 20, 0, false), cloud.status(7L));

        verify(quota, never()).today();
        verify(quota, never()).ensureDate(7L, DATABASE_DATE);
        verify(quota, never()).increment(7L, DATABASE_DATE, 20);
    }

    @Test
    void localModeAdmitsWithoutReadingOrWritingQuota() {
        var local = serviceFor("local");

        assertEquals(new QuotaService.Admission(0, false), local.admit(7L));
        assertEquals(0, local.consume(7L));
        assertEquals(new QuotaService.QuotaStatus(0, 0, 0, true), local.status(7L));
        verifyNoInteractions(quota, configs);
    }

    @ParameterizedTest
    @EnumSource(value = ModelCapability.class, names = {"ASR", "OCR", "EMBEDDING"})
    void cloudDeductsQuotaWhenOnlyAnotherSlotIsConfigured(ModelCapability capability) {
        var cloud = serviceFor("cloud");
        when(configs.findByUserAndCapability(7L, capability.name())).thenReturn(new UserLlmConfig());
        when(quota.today()).thenReturn(DATABASE_DATE);
        when(quota.increment(7L, DATABASE_DATE, 20)).thenReturn(1);
        when(quota.usedOn(7L, DATABASE_DATE)).thenReturn(1);

        assertEquals(new QuotaService.Admission(19, false), cloud.admit(7L));
        verify(configs).findByUserAndCapability(7L, "CHAT");
        verifyNoMoreInteractions(configs);
        verify(quota).increment(7L, DATABASE_DATE, 20);
    }

    @Test
    void supportsUserQuotaOverrideUnlimitedZeroCustomAndDynamicGlobalLimit() {
        var auth = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on", 20);
        var cloud = new QuotaService(quota, configs, users, auth, 20);

        User unlimitedUser = new User();
        unlimitedUser.setId(10L);
        unlimitedUser.setDailyQuotaOverride(-1);
        when(users.selectById(10L)).thenReturn(unlimitedUser);
        when(quota.usedToday(10L)).thenReturn(3);
        assertEquals(new QuotaService.Admission(0, false), cloud.admit(10L));
        assertEquals(new QuotaService.QuotaStatus(0, 3, 0, true), cloud.status(10L));
        verify(quota, never()).increment(eq(10L), any(), anyInt());

        User blockedUser = new User();
        blockedUser.setId(11L);
        blockedUser.setDailyQuotaOverride(0);
        when(users.selectById(11L)).thenReturn(blockedUser);
        when(quota.today()).thenReturn(DATABASE_DATE);
        assertThrows(QuotaExhaustedException.class, () -> cloud.admit(11L));
        assertEquals(new QuotaService.QuotaStatus(0, 0, 0, false), cloud.status(11L));

        User customUser = new User();
        customUser.setId(12L);
        customUser.setDailyQuotaOverride(5);
        when(users.selectById(12L)).thenReturn(customUser);
        when(quota.increment(12L, DATABASE_DATE, 5)).thenReturn(1);
        when(quota.usedOn(12L, DATABASE_DATE)).thenReturn(2);
        assertEquals(3, cloud.consume(12L));

        SystemSettings updated = new SystemSettings();
        updated.setInitialized(true);
        updated.setDeployMode("cloud");
        updated.setRegistrationMode("jlu-email");
        updated.setAllowedEmailDomains("jlu.edu.cn");
        updated.setDefaultDailyQuota(40);
        auth.apply(updated);

        User normalUser = new User();
        normalUser.setId(13L);
        when(users.selectById(13L)).thenReturn(normalUser);
        when(quota.increment(13L, DATABASE_DATE, 40)).thenReturn(1);
        when(quota.usedOn(13L, DATABASE_DATE)).thenReturn(1);
        assertEquals(39, cloud.consume(13L));

        cloud.resetTodayUsage(13L);
        verify(quota).deleteToday(13L, DATABASE_DATE);
    }

    private QuotaService serviceFor(String deployMode) {
        var auth = new AuthConfigService(deployMode, "open", "jlu.edu.cn", "on");
        return new QuotaService(quota, configs, auth, 20);
    }
}
