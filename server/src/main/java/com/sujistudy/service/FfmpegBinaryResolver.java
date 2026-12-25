package com.sujistudy.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Optional;

/**
 * 实时解析 ffmpeg / ffprobe 可执行文件路径。
 *
 * <p>显式配置的非默认路径优先；否则优先使用桌面端应用私有目录下的二进制，
 * 这样安装完成后无需重启进程即可生效。</p>
 */
@Component
public class FfmpegBinaryResolver {

    public static final String DATA_DIR_PROPERTY = "SUJISTUDY_DESKTOP_DATA_DIR";
    public static final String FFMPEG_PROPERTY = "SUJISTUDY_FFMPEG_PATH";
    public static final String FFPROBE_PROPERTY = "SUJISTUDY_FFPROBE_PATH";
    public static final String DEFAULT_FFMPEG = "ffmpeg";
    public static final String DEFAULT_FFPROBE = "ffprobe";

    private final Path dataDir;
    private final String configuredFfmpeg;
    private final String configuredFfprobe;
    private final boolean windows;

    public FfmpegBinaryResolver(String ffmpeg, String ffprobe) {
        this(defaultDataDir(), ffmpeg, ffprobe);
    }

    public FfmpegBinaryResolver(Path dataDir, String ffmpeg, String ffprobe) {
        this(dataDir == null ? "" : dataDir.toString(), ffmpeg, ffprobe);
    }

    @Autowired
    public FfmpegBinaryResolver(@Value("${SUJISTUDY_DESKTOP_DATA_DIR:}") String dataDir,
                                @Value("${SUJISTUDY_FFMPEG_PATH:ffmpeg}") String ffmpeg,
                                @Value("${SUJISTUDY_FFPROBE_PATH:ffprobe}") String ffprobe) {
        this.dataDir = parseDataDir(dataDir);
        this.configuredFfmpeg = ffmpeg == null ? "" : ffmpeg.strip();
        this.configuredFfprobe = ffprobe == null ? "" : ffprobe.strip();
        this.windows = isWindowsSystem();
    }

    public String resolveFfmpeg() {
        if (isExplicit(configuredFfmpeg, DEFAULT_FFMPEG)) {
            return configuredFfmpeg;
        }
        return privateFfmpegPath().map(Path::toString).orElse(DEFAULT_FFMPEG);
    }

    public String resolveFfprobe() {
        if (isExplicit(configuredFfprobe, DEFAULT_FFPROBE)) {
            return configuredFfprobe;
        }
        return privateFfprobePath().map(Path::toString).orElse(DEFAULT_FFPROBE);
    }

    public String ffmpeg() {
        return resolveFfmpeg();
    }

    public String ffprobe() {
        return resolveFfprobe();
    }

    public String configuredFfmpeg() {
        return configuredFfmpeg;
    }

    public String configuredFfprobe() {
        return configuredFfprobe;
    }

    public boolean usesConfiguredFfmpeg() {
        return isExplicit(configuredFfmpeg, DEFAULT_FFMPEG);
    }

    public boolean usesConfiguredFfprobe() {
        return isExplicit(configuredFfprobe, DEFAULT_FFPROBE);
    }

    public Optional<Path> privateFfmpegPath() {
        return privateExecutable("ffmpeg");
    }

    public Optional<Path> privateFfprobePath() {
        return privateExecutable("ffprobe");
    }

    public Optional<Path> privateBinDir() {
        return dataDir == null ? Optional.empty() : Optional.of(dataDir.resolve("bin"));
    }

    public String dataDir() {
        return dataDir == null ? "" : dataDir.toString();
    }

    public boolean isWindows() {
        return windows;
    }

    private Optional<Path> privateExecutable(String name) {
        if (dataDir == null) {
            return Optional.empty();
        }
        Path binDir = dataDir.resolve("bin");
        String[] candidates = windows
                ? new String[]{name + ".exe", name}
                : new String[]{name, name + ".exe"};
        for (String candidate : candidates) {
            Path path = binDir.resolve(candidate);
            if (isExecutableFile(path)) {
                return Optional.of(path.toAbsolutePath().normalize());
            }
        }
        return Optional.empty();
    }

    private boolean isExecutableFile(Path path) {
        if (!Files.isRegularFile(path)) {
            return false;
        }
        return windows || Files.isExecutable(path);
    }

    private static boolean isExplicit(String configured, String defaultName) {
        return !configured.isBlank() && !defaultName.equalsIgnoreCase(configured);
    }

    private static Path parseDataDir(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Paths.get(value.strip()).toAbsolutePath().normalize();
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static String defaultDataDir() {
        String env = System.getenv(DATA_DIR_PROPERTY);
        if (env != null && !env.isBlank()) {
            return env;
        }
        String property = System.getProperty(DATA_DIR_PROPERTY);
        if (property != null && !property.isBlank()) {
            return property;
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            return Paths.get(localAppData, "SujiStudyAI").toString();
        }
        String userHome = System.getProperty("user.home");
        return userHome == null ? "" : Paths.get(userHome, ".sujistudy").toString();
    }

    private static boolean isWindowsSystem() {
        String osName = System.getProperty("os.name", "");
        return osName.toLowerCase(Locale.ROOT).contains("win");
    }
}
