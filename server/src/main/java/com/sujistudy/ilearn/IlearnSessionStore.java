package com.sujistudy.ilearn;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.IlearnSession;
import com.sujistudy.mapper.IlearnSessionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

@Service
public class IlearnSessionStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(IlearnSessionStore.class);
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final TypeReference<List<StoredCookie>> COOKIE_LIST_TYPE = new TypeReference<>() {
    };

    private final IlearnSessionMapper mapper;
    private final ObjectMapper objectMapper;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public IlearnSessionStore(IlearnSessionMapper mapper,
                              ObjectMapper objectMapper,
                              @Value("${SUJISTUDY_SECRET_KEY}") String secret) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            this.key = new SecretKeySpec(digest, "AES");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法派生学在吉大会话加密密钥", exception);
        }
    }

    @Transactional
    public StoredSession save(Long userId, StudentInfo info, CookieManager cookieManager) {
        List<StoredCookie> cookies = extractCookies(cookieManager);
        String json;
        try {
            json = objectMapper.writeValueAsString(cookies);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("序列化会话 Cookie 失败", exception);
        }
        String cipher = encrypt(json);
        mapper.upsert(userId, info.studentName(), info.studentNo(), info.schoolName(), cipher);
        IlearnSession saved = mapper.selectById(userId);
        LocalDateTime updatedAt = saved != null && saved.getUpdatedAt() != null
                ? saved.getUpdatedAt() : LocalDateTime.now();
        return new StoredSession(userId, info.studentName(), info.studentNo(), info.schoolName(), cookies, updatedAt);
    }

    public Optional<StoredSession> load(Long userId) {
        IlearnSession row = mapper.selectById(userId);
        if (row == null) {
            return Optional.empty();
        }
        try {
            String json = decrypt(row.getCookiesCipher());
            List<StoredCookie> cookies = objectMapper.readValue(json, COOKIE_LIST_TYPE);
            return Optional.of(new StoredSession(
                    row.getUserId(),
                    row.getStudentName(),
                    row.getStudentNo(),
                    row.getSchoolName(),
                    cookies == null ? List.of() : cookies,
                    row.getUpdatedAt()));
        } catch (RuntimeException | JsonProcessingException exception) {
            LOGGER.warn("用户 {} 的学在吉大会话解密或反序列化失败，已清理损坏记录", userId, exception);
            delete(userId);
            return Optional.empty();
        }
    }

    @Transactional
    public void delete(Long userId) {
        mapper.deleteById(userId);
    }

    public CookieManager toCookieManager(List<StoredCookie> cookies) {
        CookieManager manager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        if (cookies == null) {
            return manager;
        }
        for (StoredCookie stored : cookies) {
            if (stored == null || stored.name() == null || stored.name().isBlank() || stored.domain() == null
                    || stored.domain().isBlank()) {
                continue;
            }
            HttpCookie cookie = new HttpCookie(stored.name(), stored.value() == null ? "" : stored.value());
            cookie.setDomain(stored.domain());
            String path = stored.path() == null || stored.path().isBlank() ? "/" : stored.path();
            cookie.setPath(path);
            cookie.setSecure(stored.secure());
            cookie.setHttpOnly(stored.httpOnly());
            cookie.setVersion(0);
            cookie.setMaxAge(-1);
            String host = stored.domain().startsWith(".") ? stored.domain().substring(1) : stored.domain();
            if (host.isBlank()) {
                continue;
            }
            URI uri;
            try {
                uri = URI.create((stored.secure() ? "https://" : "http://")
                        + host + (path.startsWith("/") ? path : "/" + path));
            } catch (IllegalArgumentException exception) {
                continue;
            }
            manager.getCookieStore().add(uri, cookie);
        }
        return manager;
    }

    static List<StoredCookie> extractCookies(CookieManager cookieManager) {
        if (cookieManager == null) {
            return List.of();
        }
        List<StoredCookie> list = new ArrayList<>();
        for (HttpCookie cookie : cookieManager.getCookieStore().getCookies()) {
            if (cookie.hasExpired()) {
                continue;
            }
            String domain = cookie.getDomain();
            if (domain == null || domain.isBlank()) {
                continue;
            }
            list.add(new StoredCookie(
                    cookie.getName(),
                    cookie.getValue(),
                    domain,
                    cookie.getPath() == null || cookie.getPath().isBlank() ? "/" : cookie.getPath(),
                    cookie.getSecure(),
                    cookie.isHttpOnly()));
        }
        return list;
    }

    private String encrypt(String plaintext) {
        byte[] bytes = plaintext.getBytes(StandardCharsets.UTF_8);
        byte[] iv = new byte[IV_LENGTH];
        random.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(bytes);
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + encrypted.length)
                    .put(iv).put(encrypted).array());
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法加密学在吉大会话", exception);
        }
    }

    private String decrypt(String stored) {
        if (stored == null || stored.isBlank()) {
            throw new IllegalArgumentException("密文为空");
        }
        try {
            byte[] encoded = Base64.getDecoder().decode(stored);
            if (encoded.length <= IV_LENGTH + TAG_BITS / Byte.SIZE) {
                throw new IllegalArgumentException("密文长度无效");
            }
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, encoded, 0, IV_LENGTH));
            byte[] decrypted = cipher.doFinal(encoded, IV_LENGTH, encoded.length - IV_LENGTH);
            return new String(decrypted, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw new IllegalStateException("无法解密学在吉大会话", exception);
        }
    }

    public record StoredCookie(String name, String value, String domain, String path, boolean secure, boolean httpOnly) {
    }

    public record StudentInfo(String studentName, String studentNo, String schoolName) {
    }

    public record StoredSession(Long userId, String studentName, String studentNo, String schoolName,
                                List<StoredCookie> cookies, LocalDateTime updatedAt) {
        public IlearnSessionView toView() {
            return new IlearnSessionView(
                    true,
                    studentName,
                    studentNo,
                    schoolName,
                    updatedAt == null ? null : updatedAt.toString());
        }
    }
}
