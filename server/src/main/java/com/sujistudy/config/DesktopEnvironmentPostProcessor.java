package com.sujistudy.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

public class DesktopEnvironmentPostProcessor implements EnvironmentPostProcessor {
    public static final String DESKTOP_PROFILE = "desktop";
    public static final String DATA_DIR_PROPERTY = "SUJISTUDY_DESKTOP_DATA_DIR";
    public static final String DB_PATH_PROPERTY = "SUJISTUDY_DESKTOP_DB_PATH";
    public static final String JWT_SECRET_PROPERTY = "SUJISTUDY_JWT_SECRET";
    public static final String SECRET_KEY_PROPERTY = "SUJISTUDY_SECRET_KEY";
    public static final String SECRETS_FILE = "desktop-secrets.properties";
    private static final int SECRET_BYTES = 32;

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!isDesktop(environment)) {
            return;
        }
        Path dataDir = resolveDataDir(environment);
        boolean explicitDataDir = !isBlank(environment.getProperty(DATA_DIR_PROPERTY));
        try {
            Files.createDirectories(dataDir);
        } catch (IOException exception) {
            if (explicitDataDir) {
                throw new IllegalStateException("无法创建桌面数据目录：" + dataDir, exception);
            }
            Path fallback = Paths.get(System.getProperty("java.io.tmpdir", "."),
                    "SujiStudyAI-" + ProcessHandle.current().pid()).toAbsolutePath().normalize();
            try {
                Files.createDirectories(fallback);
            } catch (IOException fallbackException) {
                fallbackException.addSuppressed(exception);
                throw new IllegalStateException("无法创建桌面数据目录：" + dataDir, fallbackException);
            }
            dataDir = fallback;
        }
        Map<String, Object> defaults = new LinkedHashMap<>();
        String configuredDbPath = environment.getProperty(DB_PATH_PROPERTY);
        if (isBlank(configuredDbPath)) {
            defaults.put(DB_PATH_PROPERTY, dataDir.resolve("sujistudy.db").toString());
        } else {
            Path dbParent = Paths.get(configuredDbPath).toAbsolutePath().getParent();
            if (dbParent != null) {
                try {
                    Files.createDirectories(dbParent);
                } catch (IOException exception) {
                    throw new IllegalStateException("无法创建桌面数据库目录：" + dbParent, exception);
                }
            }
        }
        if (isBlank(environment.getProperty(DATA_DIR_PROPERTY))) {
            defaults.put(DATA_DIR_PROPERTY, dataDir.toString());
        }
        ensureSecrets(dataDir, environment, defaults);
        if (!defaults.isEmpty()) {
            environment.getPropertySources().addLast(new MapPropertySource("desktopDefaults", defaults));
        }
    }

    public static boolean isDesktop(Environment environment) {
        for (String profile : environment.getActiveProfiles()) {
            if (DESKTOP_PROFILE.equalsIgnoreCase(profile)) {
                return true;
            }
        }
        String active = environment.getProperty("spring.profiles.active");
        if (active == null) {
            return false;
        }
        for (String profile : active.split(",")) {
            if (DESKTOP_PROFILE.equalsIgnoreCase(profile.strip())) {
                return true;
            }
        }
        return false;
    }

    static Path resolveDataDir(Environment environment) {
        String configured = environment.getProperty(DATA_DIR_PROPERTY);
        if (!isBlank(configured)) {
            return Paths.get(configured.strip()).toAbsolutePath().normalize();
        }
        String localAppData = environment.getProperty("LOCALAPPDATA");
        if (!isBlank(localAppData)) {
            return Paths.get(localAppData.strip(), "SujiStudyAI").toAbsolutePath().normalize();
        }
        String userHome = environment.getProperty("user.home");
        if (isBlank(userHome)) {
            userHome = System.getProperty("user.home");
        }
        if (isBlank(userHome)) {
            throw new IllegalStateException("无法确定当前用户目录，无法初始化桌面数据目录");
        }
        return Paths.get(userHome, ".sujistudy").toAbsolutePath().normalize();
    }

    private static void ensureSecrets(Path dataDir, Environment environment, Map<String, Object> defaults) {
        Path secretsFile = dataDir.resolve(SECRETS_FILE);
        Properties stored = new Properties();
        if (Files.exists(secretsFile)) {
            try (InputStream in = Files.newInputStream(secretsFile)) {
                stored.load(in);
            } catch (IOException exception) {
                throw new IllegalStateException("读取桌面密钥文件失败：" + secretsFile, exception);
            }
        }
        boolean changed = false;
        for (String key : new String[]{JWT_SECRET_PROPERTY, SECRET_KEY_PROPERTY}) {
            if (!isBlank(environment.getProperty(key))) {
                continue;
            }
            String value = stored.getProperty(key);
            if (isBlank(value)) {
                value = generateSecret();
                stored.setProperty(key, value);
                changed = true;
            }
            defaults.put(key, value);
        }
        if (changed || (!Files.exists(secretsFile) && !stored.isEmpty())) {
            writeSecrets(secretsFile, stored);
        }
    }

    private static void writeSecrets(Path secretsFile, Properties properties) {
        try (OutputStream out = Files.newOutputStream(secretsFile)) {
            properties.store(out, "SujiStudyAI desktop local secrets");
        } catch (IOException exception) {
            throw new IllegalStateException("写入桌面密钥文件失败：" + secretsFile, exception);
        }
        try {
            Files.setPosixFilePermissions(secretsFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 文件系统不支持 POSIX 权限时沿用用户目录默认权限。
        }
    }

    static String generateSecret() {
        byte[] bytes = new byte[SECRET_BYTES];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
