package com.sujistudy.auth;

import com.sujistudy.entity.User;
import com.sujistudy.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class RootAccountInitializer implements ApplicationRunner {
    static final String ROOT_USERNAME = "root";
    private static final String ROOT_ROLE = "ADMIN";
    private static final Logger LOGGER = LoggerFactory.getLogger(RootAccountInitializer.class);

    private final UserMapper users;
    private final PasswordHasher hasher;
    private final AuthConfigService authConfig;
    private final String initialPassword;

    public RootAccountInitializer(UserMapper users, PasswordHasher hasher, String initialPassword) {
        this(users, hasher, null, initialPassword);
    }

    @Autowired
    public RootAccountInitializer(UserMapper users, PasswordHasher hasher,
                                  @Autowired(required = false) AuthConfigService authConfig,
                                  @Value("${SUJISTUDY_ROOT_PASSWORD:}") String initialPassword) {
        this.users = users;
        this.hasher = hasher;
        this.authConfig = authConfig;
        this.initialPassword = initialPassword;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        if (authConfig != null && !authConfig.config().initialized()) {
            LOGGER.info("系统尚未完成初始化，跳过自动创建 root 账户，等待初始化向导创建管理员");
            return;
        }
        User existing = users.selectByUsername(ROOT_USERNAME);
        if (existing != null) {
            if (!isRootAccount(existing)) {
                LOGGER.warn("root 用户名已存在，请检查账户角色");
            }
            return;
        }
        if (initialPassword.isBlank()) {
            LOGGER.warn("未配置 SUJISTUDY_ROOT_PASSWORD，跳过 root 账户初始化");
            return;
        }

        User root = new User();
        root.setUsername(ROOT_USERNAME);
        root.setPasswordHash(hasher.hash(initialPassword));
        root.setRole(ROOT_ROLE);
        root.setStatus("ACTIVE");
        try {
            users.insert(root);
        } catch (DuplicateKeyException exception) {
            LOGGER.debug("root 账户已存在，保留现有账户");
        }
    }

    static boolean isRootAccount(User user) {
        return ROOT_USERNAME.equalsIgnoreCase(user.getUsername()) && ROOT_ROLE.equals(user.getRole());
    }
}
