package com.sujistudy.auth;

import com.sujistudy.auth.RegistrationService.RegistrationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class EmailVerificationService {
    private static final String PREFIX = "sujistudy:auth:{email-verification}:";
    private static final String HMAC = "HmacSHA256";
    private static final String COOLDOWN_SECONDS = "60";
    private static final String CODE_TTL_SECONDS = "600";
    private static final String MAX_FAILURES = "5";
    private static final Pattern CODE = Pattern.compile("[0-9]{6}");

    private static final RedisScript<Long> RESERVE_SEND = new DefaultRedisScript<>("""
            if tonumber(redis.call('hget', KEYS[1], 'failures') or '0') >= tonumber(ARGV[3]) then
                return -1
            end
            if redis.call('exists', KEYS[2], KEYS[3]) > 0 then
                return 0
            end
            redis.call('set', KEYS[2], ARGV[1], 'EX', ARGV[2])
            redis.call('set', KEYS[3], '1', 'EX', ARGV[2])
            return 1
            """, Long.class);

    private static final RedisScript<Long> STORE_CODE = new DefaultRedisScript<>("""
            if redis.call('get', KEYS[2]) ~= ARGV[1] then
                return 0
            end
            if tonumber(redis.call('hget', KEYS[1], 'failures') or '0') >= tonumber(ARGV[4]) then
                return -1
            end
            redis.call('hset', KEYS[1], 'code', ARGV[2])
            redis.call('expire', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    private static final RedisScript<Long> VERIFY_CODE = new DefaultRedisScript<>("""
            if tonumber(redis.call('hget', KEYS[1], 'failures') or '0') >= tonumber(ARGV[2]) then
                return -2
            end
            local code = redis.call('hget', KEYS[1], 'code')
            if not code then
                return -1
            end
            if code == ARGV[1] then
                redis.call('del', KEYS[1])
                return 1
            end
            if redis.call('hincrby', KEYS[1], 'failures', 1) >= tonumber(ARGV[2]) then
                redis.call('hdel', KEYS[1], 'code')
                return -2
            end
            return 0
            """, Long.class);

    @Nullable
    private final StringRedisTemplate redis;
    private final SmtpEmailCodeSender sender;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    private final InMemoryVerificationStore memory = new InMemoryVerificationStore(2048);

    EmailVerificationService(@Nullable StringRedisTemplate redis, SmtpEmailCodeSender sender,
                             @Value("${SUJISTUDY_JWT_SECRET}") String secret) {
        this.redis = redis;
        this.sender = sender;
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC);
    }

    public void send(String email, String ip) {
        sender.validateConfiguration();
        String emailDigest = digest("email", email);
        String challenge = PREFIX + "challenge:" + emailDigest;
        String cooldownEmail = PREFIX + "send:email:" + emailDigest;
        String cooldownIp = PREFIX + "send:ip:" + digest("ip", LoginRateLimiter.normalizeIp(ip));
        String reservation = UUID.randomUUID().toString();
        long reserved = redis == null
                ? memory.reserveSend(challenge, cooldownEmail, cooldownIp, reservation, COOLDOWN_SECONDS, MAX_FAILURES)
                : execute(RESERVE_SEND, List.of(challenge, cooldownEmail, cooldownIp),
                        reservation, COOLDOWN_SECONDS, MAX_FAILURES);
        if (reserved == -1) {
            throw tooManyFailures();
        }
        if (reserved == 0) {
            throw new RegistrationException(HttpStatus.TOO_MANY_REQUESTS, "验证码发送过于频繁，请稍后再试");
        }

        String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        sender.send(email, code);
        String codeDigest = digest(email, code);
        long stored = redis == null
                ? memory.storeCode(challenge, cooldownEmail, reservation, codeDigest, CODE_TTL_SECONDS, MAX_FAILURES)
                : execute(STORE_CODE, List.of(challenge, cooldownEmail),
                        reservation, codeDigest, CODE_TTL_SECONDS, MAX_FAILURES);
        if (stored == -1) {
            throw tooManyFailures();
        }
        if (stored != 1) {
            throw unavailable();
        }
    }

    public void verify(String email, String rawCode) {
        String code = rawCode == null ? "" : rawCode.strip();
        if (code.isEmpty()) {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "请输入邮箱验证码");
        }
        String codeDigest = CODE.matcher(code).matches() ? digest(email, code) : "";
        String challenge = PREFIX + "challenge:" + digest("email", email);
        long result = redis == null
                ? memory.verifyCode(challenge, codeDigest, MAX_FAILURES)
                : execute(VERIFY_CODE, List.of(challenge), codeDigest, MAX_FAILURES);
        if (result == 1) {
            return;
        }
        if (result == -2) {
            throw tooManyFailures();
        }
        String message = result == -1 ? "邮箱验证码已失效，请重新获取" : "邮箱验证码错误";
        throw new RegistrationException(HttpStatus.BAD_REQUEST, message);
    }

    private long execute(RedisScript<Long> script, List<String> keys, String... arguments) {
        try {
            Long result = redis.execute(script, keys, (Object[]) arguments);
            if (result != null) {
                return result;
            }
        } catch (DataAccessException exception) {
            throw unavailable();
        }
        throw unavailable();
    }

    private String digest(String purpose, String value) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(key);
            byte[] bytes = mac.doFinal((purpose + "\n" + value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法计算邮箱验证码摘要", exception);
        }
    }

    private static RegistrationException tooManyFailures() {
        return new RegistrationException(HttpStatus.TOO_MANY_REQUESTS, "验证码错误次数过多，请在验证码失效后重试");
    }

    static RegistrationException unavailable() {
        return new RegistrationException(HttpStatus.SERVICE_UNAVAILABLE, "邮箱验证码服务暂不可用，请稍后再试");
    }

    private static final class InMemoryVerificationStore {
        private final int maxEntries;
        private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();

        private InMemoryVerificationStore(int maxEntries) {
            this.maxEntries = maxEntries;
        }

        private synchronized long reserveSend(String challengeKey, String emailKey, String ipKey,
                                              String reservation, String cooldownSeconds, String maxFailures) {
            Entry challenge = live(challengeKey);
            long failures = challenge == null ? 0L : parseLong(challenge.fields.get("failures"));
            if (failures >= parseLong(maxFailures)) {
                return -1L;
            }
            if (live(emailKey) != null || live(ipKey) != null) {
                return 0L;
            }
            setString(emailKey, reservation, parseLong(cooldownSeconds));
            setString(ipKey, "1", parseLong(cooldownSeconds));
            return 1L;
        }

        private synchronized long storeCode(String challengeKey, String emailKey, String reservation,
                                            String codeDigest, String ttlSeconds, String maxFailures) {
            Entry email = live(emailKey);
            if (email == null || !reservation.equals(email.fields.get("value"))) {
                return 0L;
            }
            Entry challenge = live(challengeKey);
            long failures = challenge == null ? 0L : parseLong(challenge.fields.get("failures"));
            if (failures >= parseLong(maxFailures)) {
                return -1L;
            }
            long ttlMillis = Math.max(1L, parseLong(ttlSeconds)) * 1000L;
            if (challenge == null) {
                challenge = new Entry(ttlMillis);
            } else {
                challenge.expiresAtNanos = System.nanoTime() + ttlMillis * 1_000_000L;
            }
            challenge.fields.put("code", codeDigest);
            entries.put(challengeKey, challenge);
            evictIfNeeded();
            return 1L;
        }

        private synchronized long verifyCode(String challengeKey, String codeDigest, String maxFailures) {
            Entry challenge = live(challengeKey);
            long failures = challenge == null ? 0L : parseLong(challenge.fields.get("failures"));
            if (failures >= parseLong(maxFailures)) {
                return -2L;
            }
            if (challenge == null) {
                return -1L;
            }
            String code = challenge.fields.get("code");
            if (code == null) {
                return -1L;
            }
            if (code.equals(codeDigest)) {
                entries.remove(challengeKey);
                return 1L;
            }
            failures++;
            challenge.fields.put("failures", Long.toString(failures));
            if (failures >= parseLong(maxFailures)) {
                challenge.fields.remove("code");
                return -2L;
            }
            return 0L;
        }

        private void setString(String key, String value, long ttlSeconds) {
            entries.put(key, new Entry(Math.max(1L, ttlSeconds) * 1000L, value));
            evictIfNeeded();
        }

        private Entry live(String key) {
            Entry entry = entries.get(key);
            if (entry == null) {
                return null;
            }
            if (System.nanoTime() - entry.expiresAtNanos >= 0L) {
                entries.remove(key);
                return null;
            }
            return entry;
        }

        private void evictIfNeeded() {
            Iterator<String> iterator = entries.keySet().iterator();
            while (entries.size() > maxEntries && iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            }
        }

        private static long parseLong(String value) {
            if (value == null) {
                return 0L;
            }
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }

        private static final class Entry {
            private final java.util.Map<String, String> fields = new java.util.HashMap<>();
            private long expiresAtNanos;

            private Entry(long ttlMillis) {
                this.expiresAtNanos = System.nanoTime() + ttlMillis * 1_000_000L;
            }

            private Entry(long ttlMillis, String value) {
                this(ttlMillis);
                fields.put("value", value);
            }
        }
    }
}
