package com.sujistudy.service;

import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.entity.User;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.mapper.UserQuotaMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Objects;

@Service
public class QuotaService {

    private final UserQuotaMapper quota;
    private final UserLlmConfigMapper llmConfigs;
    private final UserMapper users;
    private final AuthConfigService authConfig;
    private final int fallbackLimit;
    private final boolean fallbackEnforced;

    @Autowired
    public QuotaService(UserQuotaMapper quota, UserLlmConfigMapper llmConfigs, UserMapper users,
                        AuthConfigService authConfig, @Value("${SUJISTUDY_DAILY_QUOTA:20}") int limit) {
        this(quota, llmConfigs, users, authConfig, limit, true);
    }

    public QuotaService(UserQuotaMapper quota, UserLlmConfigMapper llmConfigs, AuthConfigService authConfig,
                        int limit) {
        this(quota, llmConfigs, null, authConfig, limit, true);
    }

    public QuotaService(UserQuotaMapper quota, UserLlmConfigMapper llmConfigs, int limit) {
        this(quota, llmConfigs, null, null, limit, true);
    }

    private QuotaService(UserQuotaMapper quota, UserLlmConfigMapper llmConfigs, UserMapper users,
                         AuthConfigService authConfig, int limit, boolean fallbackEnforced) {
        if (limit < 0) {
            throw new IllegalArgumentException("每日额度不能小于 0");
        }
        this.quota = quota;
        this.llmConfigs = llmConfigs;
        this.users = users;
        this.authConfig = authConfig;
        this.fallbackLimit = limit;
        this.fallbackEnforced = fallbackEnforced;
    }

    @Transactional
    public int consume(Long userId) {
        return admit(userId).remaining();
    }

    @Transactional
    public Admission admit(Long userId) {
        if (!isEnforced()) {
            return new Admission(0, false);
        }
        if (hasOwnChatKey(userId)) {
            return new Admission(status(userId).remaining(), true);
        }
        Integer effectiveLimit = resolveEffectiveLimit(userId);
        if (effectiveLimit == null) {
            return new Admission(0, false);
        }
        LocalDate date = quota.today();
        quota.ensureDate(userId, date);
        if (effectiveLimit == 0 || quota.increment(userId, date, effectiveLimit) == 0) {
            throw new QuotaExhaustedException();
        }
        return new Admission(toStatus(effectiveLimit, quota.usedOn(userId, date)).remaining(), false);
    }

    /** 检查可用额度，返回本次模型调用是否必须使用个人聊天配置。 */
    @Transactional(readOnly = true)
    public boolean checkSharedModelAvailability(Long userId) {
        if (!isEnforced()) {
            return false;
        }
        if (hasOwnChatKey(userId)) {
            return true;
        }
        Integer effectiveLimit = resolveEffectiveLimit(userId);
        if (effectiveLimit != null && (effectiveLimit == 0
                || Objects.requireNonNullElse(quota.usedToday(userId), 0) >= effectiveLimit)) {
            throw new QuotaExhaustedException();
        }
        return false;
    }

    public QuotaStatus status(Long userId) {
        if (!isEnforced()) {
            return new QuotaStatus(0, 0, 0, true);
        }
        Integer effectiveLimit = resolveEffectiveLimit(userId);
        int used = Objects.requireNonNullElse(quota.usedToday(userId), 0);
        if (effectiveLimit == null) {
            return new QuotaStatus(0, used, 0, true);
        }
        return toStatus(effectiveLimit, used);
    }

    public boolean requiresOwnKey(Long userId) {
        return isEnforced() && userId != null && hasOwnChatKey(userId);
    }

    @Transactional
    public void resetTodayUsage(Long userId) {
        LocalDate date = quota.today();
        quota.deleteToday(userId, date);
    }

    private boolean isEnforced() {
        return authConfig != null ? "cloud".equals(authConfig.config().deployMode()) : fallbackEnforced;
    }

    private boolean hasOwnChatKey(Long userId) {
        return llmConfigs.findByUserAndCapability(userId, ModelCapability.CHAT.name()) != null;
    }

    private Integer resolveEffectiveLimit(Long userId) {
        if (users != null && userId != null) {
            User user = users.selectById(userId);
            if (user != null && user.getDailyQuotaOverride() != null) {
                int override = user.getDailyQuotaOverride();
                return override < 0 ? null : override;
            }
        }
        return authConfig != null ? authConfig.config().defaultDailyQuota() : fallbackLimit;
    }

    private static QuotaStatus toStatus(int limit, Integer dayUsage) {
        int used = Objects.requireNonNullElse(dayUsage, 0);
        return new QuotaStatus(limit, used, Math.max(0, limit - used), false);
    }

    public record Admission(int remaining, boolean ownKeyRequired) {
    }

    public record QuotaStatus(int limit, int used, int remaining, boolean unlimited) {
        public QuotaStatus(int limit, int used, int remaining) {
            this(limit, used, remaining, false);
        }
    }
}
