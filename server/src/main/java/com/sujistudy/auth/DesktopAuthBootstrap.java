package com.sujistudy.auth;

import com.sujistudy.service.DesktopOnboardingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 桌面端启动时确保存在唯一本机管理员账号，供前端静默换取会话。
 */
@Component
@Profile("desktop")
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class DesktopAuthBootstrap implements ApplicationRunner {
    private static final Logger LOGGER = LoggerFactory.getLogger(DesktopAuthBootstrap.class);

    private final DesktopOnboardingService onboarding;

    public DesktopAuthBootstrap(DesktopOnboardingService onboarding) {
        this.onboarding = onboarding;
    }

    @Override
    public void run(ApplicationArguments args) {
        var user = onboarding.ensureDesktopUser();
        LOGGER.info("桌面本机账户已就绪：id={}, username={}", user.getId(), user.getUsername());
    }
}
