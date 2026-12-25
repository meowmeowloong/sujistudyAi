package com.sujistudy.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class DesktopEnvironmentPostProcessorTest {

    @TempDir
    Path tempDir;

    private final DesktopEnvironmentPostProcessor postProcessor = new DesktopEnvironmentPostProcessor();

    @Test
    void generatesPersistentRandomSecretsAndDatabasePathForDesktopProfile() throws Exception {
        Path dataDir = tempDir.resolve("SujiStudyAI");
        MockEnvironment env = desktopEnvironment(dataDir);

        postProcessor.postProcessEnvironment(env, null);

        assertThat(env.getProperty("SUJISTUDY_DESKTOP_DB_PATH"))
                .isEqualTo(dataDir.resolve("sujistudy.db").toString());
        Path secretsFile = dataDir.resolve(DesktopEnvironmentPostProcessor.SECRETS_FILE);
        assertThat(secretsFile).exists();
        Properties stored = load(secretsFile);
        String jwt = stored.getProperty(DesktopEnvironmentPostProcessor.JWT_SECRET_PROPERTY);
        String secret = stored.getProperty(DesktopEnvironmentPostProcessor.SECRET_KEY_PROPERTY);
        assertThat(jwt).isNotBlank().isNotEqualTo(secret);
        assertThat(env.getProperty(DesktopEnvironmentPostProcessor.JWT_SECRET_PROPERTY)).isEqualTo(jwt);
        assertThat(env.getProperty(DesktopEnvironmentPostProcessor.SECRET_KEY_PROPERTY)).isEqualTo(secret);
        assertThat(Base64.getDecoder().decode(jwt)).hasSize(32);
        assertThat(Base64.getDecoder().decode(secret)).hasSize(32);

        MockEnvironment second = desktopEnvironment(dataDir);
        postProcessor.postProcessEnvironment(second, null);
        assertThat(second.getProperty(DesktopEnvironmentPostProcessor.JWT_SECRET_PROPERTY)).isEqualTo(jwt);
        assertThat(second.getProperty(DesktopEnvironmentPostProcessor.SECRET_KEY_PROPERTY)).isEqualTo(secret);
    }

    @Test
    void keepsExplicitSecretsAndIgnoresNonDesktopProfile() throws Exception {
        Path dataDir = tempDir.resolve("explicit");
        MockEnvironment env = desktopEnvironment(dataDir)
                .withProperty(DesktopEnvironmentPostProcessor.JWT_SECRET_PROPERTY, "explicit-jwt");
        postProcessor.postProcessEnvironment(env, null);

        assertThat(env.getProperty(DesktopEnvironmentPostProcessor.JWT_SECRET_PROPERTY)).isEqualTo("explicit-jwt");
        Properties stored = load(dataDir.resolve(DesktopEnvironmentPostProcessor.SECRETS_FILE));
        assertThat(stored.getProperty(DesktopEnvironmentPostProcessor.JWT_SECRET_PROPERTY)).isNull();
        assertThat(stored.getProperty(DesktopEnvironmentPostProcessor.SECRET_KEY_PROPERTY)).isNotBlank();

        Path ignoredDir = tempDir.resolve("ignored");
        MockEnvironment local = new MockEnvironment()
                .withProperty(DesktopEnvironmentPostProcessor.DATA_DIR_PROPERTY, ignoredDir.toString());
        postProcessor.postProcessEnvironment(local, null);
        assertThat(ignoredDir).doesNotExist();
        assertThat(local.getProperty(DesktopEnvironmentPostProcessor.JWT_SECRET_PROPERTY)).isNull();
    }

    @Test
    void resolvesLocalAppDataBeforeUserHome() {
        Path localAppData = tempDir.resolve("LocalAppData");
        MockEnvironment env = desktopEnvironment(null)
                .withProperty("LOCALAPPDATA", localAppData.toString())
                .withProperty("user.home", tempDir.resolve("home").toString());
        postProcessor.postProcessEnvironment(env, null);

        assertThat(env.getProperty(DesktopEnvironmentPostProcessor.DATA_DIR_PROPERTY))
                .isEqualTo(localAppData.resolve("SujiStudyAI").toString());
        assertThat(env.getProperty(DesktopEnvironmentPostProcessor.DB_PATH_PROPERTY))
                .isEqualTo(localAppData.resolve("SujiStudyAI").resolve("sujistudy.db").toString());
    }

    private MockEnvironment desktopEnvironment(Path dataDir) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("desktop");
        env.setProperty("user.home", tempDir.resolve("home").toString());
        if (dataDir != null) {
            env.setProperty(DesktopEnvironmentPostProcessor.DATA_DIR_PROPERTY, dataDir.toString());
        }
        return env;
    }

    private static Properties load(Path path) throws Exception {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            properties.load(in);
        }
        return properties;
    }
}
