package com.sujistudy.auth;

import com.sujistudy.entity.SystemSettings;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UserMapper;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SystemSettingsService implements ApplicationRunner {

    private final SystemSettingsMapper settingsMapper;
    private final UserMapper userMapper;
    private final AuthConfigService authConfig;

    public SystemSettingsService(SystemSettingsMapper settingsMapper,
                                 UserMapper userMapper,
                                 AuthConfigService authConfig) {
        this.settingsMapper = settingsMapper;
        this.userMapper = userMapper;
        this.authConfig = authConfig;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        loadOrInitialize();
    }

    @Transactional
    public void loadOrInitialize() {
        SystemSettings existing = settingsMapper.find();
        if (existing != null) {
            authConfig.apply(existing);
            return;
        }
        boolean hasExistingUsers = userMapper.selectCount(null) > 0;
        AuthConfigService.Config defaults = authConfig.envDefaults();
        SystemSettings row = new SystemSettings();
        row.setId(1);
        row.setInitialized(hasExistingUsers);
        row.setDeployMode(defaults.deployMode());
        row.setRegistrationMode(defaults.registrationMode());
        row.setAllowedEmailDomains(AuthConfigService.formatDomains(defaults.allowedEmailDomains()));
        row.setDefaultDailyQuota(defaults.defaultDailyQuota());
        row.setEmailVerifyEnabled(defaults.emailVerifyEnabled());
        settingsMapper.upsert(row);
        authConfig.apply(row);
    }

    @Transactional
    public AuthConfigService.Config updateSettings(String deployMode, String registrationMode,
                                                   List<String> allowedEmailDomains, Integer defaultDailyQuota) {
        return updateSettings(deployMode, registrationMode, allowedEmailDomains, defaultDailyQuota, null);
    }

    @Transactional
    public AuthConfigService.Config updateSettings(String deployMode, String registrationMode,
                                                   List<String> allowedEmailDomains, Integer defaultDailyQuota,
                                                   Boolean emailVerifyEnabled) {
        SystemSettings locked = settingsMapper.lockRow();
        AuthConfigService.Config current = locked == null ? authConfig.config() : authConfig.configFrom(locked);
        String nextDeployMode = (deployMode == null || deployMode.isBlank())
                ? current.deployMode()
                : AuthConfigService.normalizeDeployMode(deployMode);
        String nextRegistration = (registrationMode == null || registrationMode.isBlank())
                ? current.registrationMode()
                : AuthConfigService.normalizeRegistrationMode(registrationMode);
        List<String> nextDomains = allowedEmailDomains == null
                ? current.allowedEmailDomains()
                : allowedEmailDomains.stream()
                        .map(AuthConfigService::normalize)
                        .filter(domain -> !domain.isEmpty())
                        .distinct()
                        .toList();
        boolean nextEmailVerify = emailVerifyEnabled == null ? current.emailVerifyEnabled() : emailVerifyEnabled;
        if (("jlu-email".equals(nextRegistration) || (nextEmailVerify && !"off".equals(nextRegistration)))
                && nextDomains.isEmpty()) {
            throw new IllegalArgumentException("启用邮箱域名注册时，邮箱白名单不能为空");
        }
        int nextQuota = defaultDailyQuota == null ? current.defaultDailyQuota() : defaultDailyQuota;
        if (nextQuota < 0) {
            throw new IllegalArgumentException("默认每日额度不能小于 0");
        }

        SystemSettings next = new SystemSettings();
        next.setId(1);
        next.setInitialized(current.initialized());
        next.setDeployMode(nextDeployMode);
        next.setRegistrationMode(nextRegistration);
        next.setAllowedEmailDomains(AuthConfigService.formatDomains(nextDomains));
        next.setDefaultDailyQuota(nextQuota);
        next.setEmailVerifyEnabled(nextEmailVerify);
        settingsMapper.upsert(next);
        return authConfig.applyAfterCommit(next);
    }
}
