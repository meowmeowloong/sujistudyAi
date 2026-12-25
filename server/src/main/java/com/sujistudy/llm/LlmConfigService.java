package com.sujistudy.llm;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.sujistudy.entity.SystemModelConfig;
import com.sujistudy.entity.UserLlmConfig;
import com.sujistudy.lock.LocalRowLockManager;
import com.sujistudy.mapper.SystemModelConfigMapper;
import com.sujistudy.mapper.UserLlmConfigMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.EnumMap;
import java.util.Optional;

@Service
public class LlmConfigService {

    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_KEY_BYTES = 740;
    private static final String CIPHER = "AES/GCM/NoPadding";

    private final UserLlmConfigMapper mapper;
    private final SystemModelConfigMapper systemMapper;
    private final ApplicationEventPublisher events;
    private final ModelEndpointSecurity endpointSecurity;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    private LocalRowLockManager localRowLockManager = LocalRowLockManager.withoutLocking();

    public LlmConfigService(UserLlmConfigMapper mapper,
                            @Value("${SUJISTUDY_SECRET_KEY}") String secret,
                            ApplicationEventPublisher events) {
        this(mapper, null, secret, events, null);
    }

    public LlmConfigService(UserLlmConfigMapper mapper,
                            @Autowired(required = false) SystemModelConfigMapper systemMapper,
                            @Value("${SUJISTUDY_SECRET_KEY}") String secret,
                            ApplicationEventPublisher events) {
        this(mapper, systemMapper, secret, events, null);
    }

    @Autowired
    public LlmConfigService(UserLlmConfigMapper mapper,
                            @Autowired(required = false) SystemModelConfigMapper systemMapper,
                            @Value("${SUJISTUDY_SECRET_KEY}") String secret,
                            ApplicationEventPublisher events,
                            @Autowired(required = false) ModelEndpointSecurity endpointSecurity) {
        this.mapper = mapper;
        this.systemMapper = systemMapper;
        this.events = events;
        this.endpointSecurity = endpointSecurity;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            this.key = new SecretKeySpec(digest, "AES");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法派生 API Key 加密密钥", exception);
        }
    }

    @Autowired(required = false)
    public void setLocalRowLockManager(LocalRowLockManager localRowLockManager) {
        if (localRowLockManager != null) {
            this.localRowLockManager = localRowLockManager;
        }
    }

    @Transactional
    public void save(Long userId, String baseUrl, String model, String apiKey) {
        save(userId, ModelCapability.CHAT, baseUrl, model, apiKey);
    }

    @Transactional
    public void save(Long userId, ModelCapability capability, String baseUrl, String model, String apiKey) {
        String url = validateAndSecureBaseUrl(baseUrl);
        String modelName = validateModel(model);
        String slot = capability.name();
        if (apiKey == null || apiKey.isBlank()) {
            boolean exists;
            if (localRowLockManager.supportsSelectForUpdate()) {
                exists = mapper.lockSlot(userId, slot) != null;
            } else {
                localRowLockManager.lockRow("user_llm_config", userId + ":" + slot);
                exists = mapper.findByUserAndCapability(userId, slot) != null;
            }
            if (!exists) {
                throw new IllegalArgumentException("首次保存必须提供 API Key");
            }
            mapper.updateSlotEndpoint(userId, slot, url, modelName);
        } else {
            mapper.upsertSlot(userId, slot, url, modelName, encrypt(apiKey.strip()));
        }
        events.publishEvent(new ConfigChanged(userId, capability));
    }

    public Optional<Config> get(Long userId) {
        return get(userId, ModelCapability.CHAT);
    }

    public Optional<Config> get(Long userId, ModelCapability capability) {
        return Optional.ofNullable(mapper.findByUserAndCapability(userId, capability.name()))
                .map(row -> new Config(row.getBaseUrl(), row.getModel(), decrypt(row.getApiKeyCipher())));
    }

    public ConfigView view(Long userId) {
        return view(userId, ModelCapability.CHAT);
    }

    public ConfigView view(Long userId, ModelCapability capability) {
        UserLlmConfig row = mapper.findByUserAndCapability(userId, capability.name());
        return row == null ? emptyView() : toView(row.getBaseUrl(), row.getModel(), row.getApiKeyCipher());
    }

    public AllConfigView viewAll(Long userId) {
        var rows = new EnumMap<ModelCapability, UserLlmConfig>(ModelCapability.class);
        for (UserLlmConfig row : mapper.listByUser(userId)) {
            rows.put(ModelCapability.from(row.getCapability()), row);
        }
        ConfigView chat = toUserView(rows.get(ModelCapability.CHAT));
        var slots = new SlotsView(
                chat,
                toUserView(rows.get(ModelCapability.ASR)),
                toUserView(rows.get(ModelCapability.OCR)),
                toUserView(rows.get(ModelCapability.EMBEDDING))
        );
        return new AllConfigView(chat.configured(), chat.baseUrl(), chat.model(), chat.keyMask(), slots);
    }

    @Transactional
    public void delete(Long userId) {
        delete(userId, ModelCapability.CHAT);
    }

    @Transactional
    public void delete(Long userId, ModelCapability capability) {
        mapper.deleteSlot(userId, capability.name());
        events.publishEvent(new ConfigChanged(userId, capability));
    }

    @Transactional
    public void saveSystem(ModelCapability capability, String baseUrl, String model, String apiKey) {
        if (systemMapper == null) {
            throw new IllegalStateException("系统模型配置存储未初始化");
        }
        String url = validateAndSecureBaseUrl(baseUrl);
        String modelName = validateModel(model);
        String slot = capability.name();
        if (apiKey == null || apiKey.isBlank()) {
            boolean exists;
            if (localRowLockManager.supportsSelectForUpdate()) {
                exists = systemMapper.lockSlot(slot) != null;
            } else {
                localRowLockManager.lockRow("system_model_config", slot);
                exists = systemMapper.findByCapability(slot) != null;
            }
            if (!exists) {
                throw new IllegalArgumentException("首次保存必须提供 API Key");
            }
            systemMapper.updateSlotEndpoint(slot, url, modelName);
        } else {
            systemMapper.upsertSlot(slot, url, modelName, encrypt(apiKey.strip()));
        }
        events.publishEvent(new SystemModelChanged(capability));
    }

    public Optional<Config> getSystem(ModelCapability capability) {
        if (systemMapper == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(systemMapper.findByCapability(capability.name()))
                .map(row -> new Config(row.getBaseUrl(), row.getModel(), decrypt(row.getApiKeyCipher())));
    }

    public ConfigView viewSystem(ModelCapability capability) {
        if (systemMapper == null) {
            return emptyView();
        }
        return toSystemView(systemMapper.findByCapability(capability.name()));
    }

    public SlotsView viewAllSystem() {
        if (systemMapper == null) {
            return new SlotsView(emptyView(), emptyView(), emptyView(), emptyView());
        }
        var rows = new EnumMap<ModelCapability, SystemModelConfig>(ModelCapability.class);
        for (SystemModelConfig row : systemMapper.listAll()) {
            rows.put(ModelCapability.from(row.getCapability()), row);
        }
        return new SlotsView(
                toSystemView(rows.get(ModelCapability.CHAT)),
                toSystemView(rows.get(ModelCapability.ASR)),
                toSystemView(rows.get(ModelCapability.OCR)),
                toSystemView(rows.get(ModelCapability.EMBEDDING))
        );
    }

    @Transactional
    public void deleteSystem(ModelCapability capability) {
        if (systemMapper == null) {
            return;
        }
        systemMapper.deleteSlot(capability.name());
        events.publishEvent(new SystemModelChanged(capability));
    }

    public Optional<Config> resolveUserOrSystem(Long userId, ModelCapability capability) {
        if (userId != null) {
            Optional<Config> personal = get(userId, capability);
            if (personal.isPresent()) {
                return personal;
            }
        }
        return getSystem(capability);
    }

    private ConfigView toUserView(UserLlmConfig row) {
        return row == null ? emptyView() : toView(row.getBaseUrl(), row.getModel(), row.getApiKeyCipher());
    }

    private ConfigView toSystemView(SystemModelConfig row) {
        return row == null ? emptyView() : toView(row.getBaseUrl(), row.getModel(), row.getApiKeyCipher());
    }

    private ConfigView toView(String baseUrl, String model, String cipher) {
        String keyMask;
        try {
            keyMask = mask(decrypt(cipher));
        } catch (IllegalStateException exception) {
            // 加密密钥更换后仍可打开配置页并填写新 Key。
            keyMask = "***";
        }
        return new ConfigView(true, baseUrl, model, keyMask);
    }

    private static ConfigView emptyView() {
        return new ConfigView(false, null, null, null);
    }

    private String validateAndSecureBaseUrl(String baseUrl) {
        return endpointSecurity != null ? endpointSecurity.validateBaseUrl(baseUrl) : validateBaseUrl(baseUrl);
    }

    public static String validateBaseUrl(String baseUrl) {
        String url = baseUrl == null ? "" : baseUrl.strip();
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("模型地址必须是有效的 HTTP 或 HTTPS 地址");
        }
        if ((!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getPort() > 65535 || uri.getPort() == 0
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || url.codePointCount(0, url.length()) > 255) {
            throw new IllegalArgumentException("模型地址必须是有效的 HTTP 或 HTTPS 地址");
        }
        return url;
    }

    public static String rootBaseUrl(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.strip();
        if (trimmed.isEmpty()) {
            return "";
        }
        try {
            URI uri = URI.create(trimmed);
            if (uri.getScheme() != null && uri.getRawAuthority() != null) {
                String path = uri.getRawPath();
                path = path == null ? "" : path.replaceFirst("/+$", "");
                if (path.endsWith("/v1")) {
                    path = path.substring(0, path.length() - 3);
                }
                return uri.getScheme() + "://" + uri.getRawAuthority() + path;
            }
        } catch (IllegalArgumentException ignored) {
        }
        String url = trimmed.replaceFirst("/+$", "");
        return url.endsWith("/v1") ? url.substring(0, url.length() - 3) : url;
    }

    static String validateModel(String model) {
        String modelName = model == null ? "" : model.strip();
        if (modelName.isEmpty() || modelName.codePointCount(0, modelName.length()) > 128) {
            throw new IllegalArgumentException("模型名称必须为 1 到 128 个字符");
        }
        return modelName;
    }

    private String encrypt(String apiKey) {
        byte[] bytes = apiKey.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_KEY_BYTES) {
            throw new IllegalArgumentException("API Key 过长");
        }
        byte[] iv = new byte[IV_LENGTH];
        random.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(bytes);
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + encrypted.length)
                    .put(iv).put(encrypted).array());
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法加密 API Key", exception);
        }
    }

    private String decrypt(String stored) {
        try {
            byte[] encoded = Base64.getDecoder().decode(stored);
            if (encoded.length <= IV_LENGTH + TAG_BITS / Byte.SIZE) {
                throw new IllegalArgumentException("API Key 密文长度无效");
            }
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, encoded, 0, IV_LENGTH));
            byte[] decrypted = cipher.doFinal(encoded, IV_LENGTH, encoded.length - IV_LENGTH);
            return new String(decrypted, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw new IllegalStateException("无法解密 API Key", exception);
        }
    }

    private static String mask(String apiKey) {
        int length = apiKey.codePointCount(0, apiKey.length());
        if (length <= 7) {
            return "***";
        }
        return apiKey.substring(0, apiKey.offsetByCodePoints(0, 3)) + "***"
                + apiKey.substring(apiKey.offsetByCodePoints(0, length - 4));
    }

    public record Config(String baseUrl, String model, @JsonIgnore String apiKey) {
        @Override
        public String toString() {
            return "Config[baseUrl=" + baseUrl + ", model=" + model + "]";
        }
    }

    public record ConfigView(boolean configured, String baseUrl, String model, String keyMask) {
    }

    public record SlotsView(ConfigView chat, ConfigView asr, ConfigView ocr, ConfigView embedding) {
        public SlotsView(ConfigView chat, ConfigView asr, ConfigView ocr) {
            this(chat, asr, ocr, new ConfigView(false, null, null, null));
        }
    }

    public record AllConfigView(boolean configured, String baseUrl, String model, String keyMask, SlotsView slots) {
    }

    public record ConfigChanged(Long userId, ModelCapability capability) {
        public ConfigChanged(Long userId) {
            this(userId, ModelCapability.CHAT);
        }
    }

    public record SystemModelChanged(ModelCapability capability) {
    }
}
