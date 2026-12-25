package com.sujistudy.auth;

import com.sujistudy.cache.InMemoryExpiringCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

@Component
public class LoginRateLimiter {
    private static final Logger LOGGER = LoggerFactory.getLogger(LoginRateLimiter.class);
    private static final String IP_PREFIX = "sujistudy:rate:login:ip:";
    private static final String ACCOUNT_PREFIX = "sujistudy:rate:login:acct:";
    private static final int MAX_PLAIN_ACCOUNT_LENGTH = 128;
    private static final int MAX_ATTEMPTS = 10;
    private static final String WINDOW_SECONDS = "60";
    private static final RedisScript<Long> COUNT_ATTEMPT = new DefaultRedisScript<>(
            "local current = redis.call('incr', KEYS[1]); "
                    + "if current == 1 then redis.call('expire', KEYS[1], ARGV[1]) end; return current",
            Long.class);

    @Nullable
    private final StringRedisTemplate redis;
    private final InMemoryExpiringCache memory = new InMemoryExpiringCache(2048);

    public LoginRateLimiter(@Nullable StringRedisTemplate redis) {
        this.redis = redis;
    }

    public boolean allow(String ip) {
        return allow(ip, null);
    }

    public boolean allow(String ip, String account) {
        String normalizedIp = normalizeIp(ip);
        if (!normalizedIp.isEmpty() && !allowKey(IP_PREFIX + normalizedIp)) {
            return false;
        }
        String normalizedAccount = normalizeAccount(account);
        if (!normalizedAccount.isEmpty() && !allowKey(ACCOUNT_PREFIX + accountKeySegment(normalizedAccount))) {
            return false;
        }
        return true;
    }

    private boolean allowKey(String key) {
        if (redis == null) {
            return memory.increment(key, Duration.ofSeconds(60)) <= MAX_ATTEMPTS;
        }
        try {
            Long attempts = redis.execute(COUNT_ATTEMPT, List.of(key), WINDOW_SECONDS);
            return attempts == null || attempts <= MAX_ATTEMPTS;
        } catch (DataAccessException exception) {
            LOGGER.debug("记录登录次数失败，继续登录");
            return true;
        }
    }

    static String normalizeIp(String ip) {
        return ip == null ? "" : ip.strip();
    }

    static String normalizeAccount(String account) {
        return account == null ? "" : account.strip().toLowerCase(Locale.ROOT);
    }

    static String accountKeySegment(String normalizedAccount) {
        if (normalizedAccount.length() <= MAX_PLAIN_ACCOUNT_LENGTH) {
            return normalizedAccount;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalizedAccount.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法计算账号摘要", exception);
        }
    }
}
