package com.sujistudy.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

@Service
public class TokenService {

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final String HEADER = ENCODER.encodeToString(
            "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    private static final String HMAC = "HmacSHA256";
    private static final long DEFAULT_PREVIEW_TTL_SECONDS = 300;
    private static final int INITIAL_VERSION = 1;

    private final ObjectMapper json = new ObjectMapper();
    private final SecretKeySpec key;
    private final Duration ttl;
    private final Duration previewTtl;
    private final Clock clock;

    public TokenService(String secret, long ttlHours) {
        this(secret, ttlHours, Clock.systemUTC());
    }

    @Autowired
    public TokenService(@Value("${SUJISTUDY_JWT_SECRET}") String secret,
                        @Value("${SUJISTUDY_TOKEN_TTL_HOURS:168}") long ttlHours,
                        @Value("${SUJISTUDY_PREVIEW_TOKEN_TTL_SECONDS:300}") long previewTtlSeconds) {
        this(secret, ttlHours, previewTtlSeconds, Clock.systemUTC());
    }

    TokenService(String secret, long ttlHours, Clock clock) {
        this(secret, ttlHours, DEFAULT_PREVIEW_TTL_SECONDS, clock);
    }

    TokenService(String secret, long ttlHours, long previewTtlSeconds, Clock clock) {
        if (previewTtlSeconds <= 0) {
            throw new IllegalArgumentException("SUJISTUDY_PREVIEW_TOKEN_TTL_SECONDS 必须大于 0");
        }
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC);
        this.ttl = Duration.ofHours(ttlHours);
        this.previewTtl = Duration.ofSeconds(previewTtlSeconds);
        this.clock = clock;
    }

    public String issue(Long userId, String username, String role) {
        return issue(userId, username, role, INITIAL_VERSION);
    }

    public String issue(Long userId, String username, String role, int version) {
        return issue(userId, username, role, version, TokenType.SESSION, ttl);
    }

    public String issuePreview(Long userId, String username, String role, int version) {
        return issue(userId, username, role, version, TokenType.PREVIEW, previewTtl);
    }

    private String issue(Long userId, String username, String role, int version, TokenType type, Duration lifetime) {
        if (version < INITIAL_VERSION) {
            throw new IllegalArgumentException("令牌版本无效");
        }
        Instant now = clock.instant();
        try {
            String payload = ENCODER.encodeToString(json.writeValueAsBytes(Map.of(
                    "sub", userId.toString(), "name", username, "role", role,
                    "iat", now.getEpochSecond(), "exp", now.plus(lifetime).getEpochSecond(),
                    "ver", version, "typ", type.name())));
            String content = HEADER + "." + payload;
            return content + "." + ENCODER.encodeToString(sign(content));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法签发登录令牌", exception);
        }
    }

    public Claims verify(String token) {
        String[] parts = token == null ? new String[0] : token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty()) {
            throw invalidToken();
        }
        byte[] expected = ENCODER.encode(sign(parts[0] + "." + parts[1]));
        if (!MessageDigest.isEqual(expected, parts[2].getBytes(StandardCharsets.UTF_8))) {
            throw invalidToken();
        }

        try {
            JsonNode header = json.readTree(DECODER.decode(parts[0]));
            JsonNode payload = json.readTree(DECODER.decode(parts[1]));
            if (header == null || payload == null || !"HS256".equals(header.path("alg").asText())) {
                throw invalidToken();
            }
            long userId = Long.parseLong(requiredText(payload, "sub"));
            String username = requiredText(payload, "name");
            String role = requiredText(payload, "role");
            long issuedAt = requiredTimestamp(payload, "iat");
            long expiresAt = requiredTimestamp(payload, "exp");
            int version = readVersion(payload);
            TokenType type = payload.has("typ") ? TokenType.valueOf(requiredText(payload, "typ")) : TokenType.SESSION;
            if (userId <= 0 || expiresAt <= clock.instant().getEpochSecond()) {
                throw invalidToken();
            }
            return new Claims(userId, username, role, issuedAt, expiresAt, version, type);
        } catch (IOException | IllegalArgumentException exception) {
            throw invalidToken();
        }
    }

    private static int readVersion(JsonNode payload) {
        JsonNode value = payload.path("ver");
        if (value.isMissingNode()) {
            return INITIAL_VERSION;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < INITIAL_VERSION) {
            throw invalidToken();
        }
        return value.intValue();
    }

    private byte[] sign(String content) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(key);
            return mac.doFinal(content.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法计算令牌签名", exception);
        }
    }

    private static String requiredText(JsonNode payload, String name) {
        JsonNode value = payload.path(name);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw invalidToken();
        }
        return value.textValue();
    }

    private static long requiredTimestamp(JsonNode payload, String name) {
        JsonNode value = payload.path(name);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalidToken();
        }
        return value.longValue();
    }

    private static IllegalArgumentException invalidToken() {
        return new IllegalArgumentException("登录令牌无效或已过期");
    }

    public enum TokenType {
        SESSION, PREVIEW
    }

    public record Claims(Long userId, String username, String role, long issuedAt, long expiresAt,
                         int tokenVersion, TokenType type) {
        public Claims(Long userId, String username, String role, long issuedAt, long expiresAt) {
            this(userId, username, role, issuedAt, expiresAt, INITIAL_VERSION, TokenType.SESSION);
        }
    }
}
