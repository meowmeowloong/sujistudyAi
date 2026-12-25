package com.sujistudy.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 桌面端 FFmpeg / ffprobe 体检与私有目录安装服务。
 */
@Service
@Profile("desktop")
public class FFmpegInstallerService {

    private static final Logger LOGGER = LoggerFactory.getLogger(FFmpegInstallerService.class);
    private static final long MAX_DOWNLOAD_BYTES = 512L * 1024 * 1024;
    private static final long MAX_BINARY_BYTES = 256L * 1024 * 1024;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration VERSION_TIMEOUT = Duration.ofSeconds(5);
    private static final int VERSION_SUMMARY_LIMIT = 240;

    public static final String SOURCE_PRIVATE_BIN = "private-bin";
    public static final String SOURCE_SYSTEM_PATH = "system-path";
    public static final String SOURCE_CONFIGURED = "configured";
    public static final String SOURCE_MISSING = "missing";

    private final FfmpegBinaryResolver resolver;
    private final Path dataDir;
    private final Path binDir;
    private final String downloadUrl;
    private final String sha256;
    private final HttpClient httpClient;
    private final VersionChecker versionChecker;
    private final boolean windows;
    private final AtomicBoolean installing = new AtomicBoolean();

    private volatile int progressPercent;
    private volatile int downloadProgressPercent;
    private volatile String phase = "IDLE";
    private volatile String lastError;

    public FFmpegInstallerService(FfmpegBinaryResolver resolver, String downloadUrl, String sha256) {
        this(resolver, resolver == null ? "" : resolver.dataDir(), downloadUrl, sha256,
                defaultHttpClient(), null);
    }

    public FFmpegInstallerService(String dataDir, String downloadUrl, String sha256) {
        this(null, dataDir, downloadUrl, sha256, defaultHttpClient(), null);
    }

    @Autowired
    public FFmpegInstallerService(FfmpegBinaryResolver resolver,
                                  @Value("${SUJISTUDY_DESKTOP_DATA_DIR:}") String dataDir,
                                  @Value("${SUJISTUDY_FFMPEG_DOWNLOAD_URL:}") String downloadUrl,
                                  @Value("${SUJISTUDY_FFMPEG_SHA256:}") String sha256) {
        this(resolver, dataDir, downloadUrl, sha256, defaultHttpClient(), null);
    }

    public FFmpegInstallerService(FfmpegBinaryResolver resolver, String dataDir, String downloadUrl,
                                  String sha256, HttpClient httpClient, VersionChecker versionChecker) {
        this.resolver = resolver;
        String effectiveDataDir = dataDir == null ? "" : dataDir.strip();
        if (effectiveDataDir.isEmpty() && resolver != null) {
            effectiveDataDir = resolver.dataDir();
        }
        this.dataDir = effectiveDataDir.isEmpty()
                ? null
                : Paths.get(effectiveDataDir).toAbsolutePath().normalize();
        this.binDir = this.dataDir == null ? null : this.dataDir.resolve("bin");
        this.downloadUrl = downloadUrl == null ? "" : downloadUrl.strip();
        this.sha256 = sha256 == null ? "" : sha256.strip();
        this.httpClient = httpClient == null ? defaultHttpClient() : httpClient;
        this.versionChecker = versionChecker == null ? this::probeVersion : versionChecker;
        this.windows = isWindowsSystem();
    }

    public Status status() {
        BinaryStatus ffmpeg = binaryStatus(FfmpegBinaryResolver.DEFAULT_FFMPEG);
        BinaryStatus ffprobe = binaryStatus(FfmpegBinaryResolver.DEFAULT_FFPROBE);
        return new Status(
                ffmpeg.available() && ffprobe.available(),
                installing.get(),
                !downloadUrl.isEmpty(),
                progressPercent,
                downloadProgressPercent,
                phase,
                lastError,
                ffmpeg,
                ffprobe
        );
    }

    public BinaryStatus ffmpegStatus() {
        return binaryStatus(FfmpegBinaryResolver.DEFAULT_FFMPEG);
    }

    public BinaryStatus ffprobeStatus() {
        return binaryStatus(FfmpegBinaryResolver.DEFAULT_FFPROBE);
    }

    public int progressPercent() {
        return progressPercent;
    }

    public Status install() {
        if (!installing.compareAndSet(false, true)) {
            throw new FfmpegInstallException("FFmpeg 正在安装，请稍候");
        }
        Path tempZip = null;
        List<Path> tempFiles = new ArrayList<>();
        Path movedFfmpeg = null;
        Path movedFfprobe = null;
        boolean succeeded = false;
        try {
            if (downloadUrl.isEmpty()) {
                throw new FfmpegInstallException("未配置 FFmpeg 下载地址 SUJISTUDY_FFMPEG_DOWNLOAD_URL");
            }
            if (binDir == null) {
                throw new FfmpegInstallException("桌面数据目录未初始化，无法安装 FFmpeg");
            }
            URI uri = parseDownloadUri(downloadUrl);
            Files.createDirectories(binDir);
            resetProgress("DOWNLOADING");
            tempZip = Files.createTempFile(binDir, "ffmpeg-download-", ".zip");
            String actualSha256 = download(uri, tempZip);
            progressPercent = 70;
            downloadProgressPercent = 100;

            if (!sha256.isEmpty()) {
                phase = "VERIFYING";
                progressPercent = 75;
                if (!actualSha256.equalsIgnoreCase(sha256)) {
                    throw new FfmpegInstallException("FFmpeg 安装包 SHA-256 校验失败");
                }
            }

            phase = "EXTRACTING";
            progressPercent = 80;
            Extracted extracted = extract(tempZip, tempFiles);

            progressPercent = 90;
            Path ffmpegTarget = binDir.resolve(windows ? "ffmpeg.exe" : "ffmpeg");
            Path ffprobeTarget = binDir.resolve(windows ? "ffprobe.exe" : "ffprobe");
            moveAtomically(extracted.ffmpeg(), ffmpegTarget);
            movedFfmpeg = ffmpegTarget;
            moveAtomically(extracted.ffprobe(), ffprobeTarget);
            movedFfprobe = ffprobeTarget;

            phase = "VERIFYING_BINARIES";
            progressPercent = 95;
            String ffmpegVersion = versionChecker.version(ffmpegTarget);
            if (ffmpegVersion == null || ffmpegVersion.isBlank()) {
                throw new FfmpegInstallException("FFmpeg 安装后 -version 实测校验失败");
            }
            String ffprobeVersion = versionChecker.version(ffprobeTarget);
            if (ffprobeVersion == null || ffprobeVersion.isBlank()) {
                throw new FfmpegInstallException("ffprobe 安装后 -version 实测校验失败");
            }

            succeeded = true;
            progressPercent = 100;
            downloadProgressPercent = 100;
            phase = "DONE";
            lastError = null;
            LOGGER.info("FFmpeg 已安装到私有目录 {}：{} / {}", binDir, ffmpegVersion, ffprobeVersion);
            installing.set(false);
            return status();
        } catch (FfmpegInstallException exception) {
            fail(exception.getMessage());
            throw exception;
        } catch (Exception exception) {
            String message = exception.getMessage() == null || exception.getMessage().isBlank()
                    ? "FFmpeg 安装失败" : exception.getMessage();
            fail(message);
            throw new FfmpegInstallException("FFmpeg 安装失败：" + message, exception);
        } finally {
            installing.set(false);
            deleteQuietly(tempZip);
            for (Path temp : tempFiles) {
                deleteQuietly(temp);
            }
            if (!succeeded) {
                deleteQuietly(movedFfmpeg);
                deleteQuietly(movedFfprobe);
            }
        }
    }

    private void fail(String message) {
        lastError = message;
        phase = "FAILED";
        progressPercent = 0;
    }

    private void resetProgress(String nextPhase) {
        progressPercent = 0;
        downloadProgressPercent = 0;
        lastError = null;
        phase = nextPhase;
    }

    private BinaryStatus binaryStatus(String name) {
        boolean ffmpeg = FfmpegBinaryResolver.DEFAULT_FFMPEG.equals(name);
        if (resolver != null) {
            boolean configured = ffmpeg ? resolver.usesConfiguredFfmpeg() : resolver.usesConfiguredFfprobe();
            if (configured) {
                String configuredPath = ffmpeg ? resolver.configuredFfmpeg() : resolver.configuredFfprobe();
                Path path = safePath(configuredPath);
                String version = path == null ? null : checkVersion(path);
                if (version != null) {
                    return new BinaryStatus(true, SOURCE_CONFIGURED, configuredPath, version);
                }
                return new BinaryStatus(false, SOURCE_MISSING, configuredPath, null);
            }
            Path privatePath = ffmpeg
                    ? resolver.privateFfmpegPath().orElse(null)
                    : resolver.privateFfprobePath().orElse(null);
            if (privatePath != null) {
                String version = checkVersion(privatePath);
                if (version != null) {
                    return new BinaryStatus(true, SOURCE_PRIVATE_BIN, privatePath.toString(), version);
                }
                return new BinaryStatus(false, SOURCE_MISSING, privatePath.toString(), null);
            }
        } else if (binDir != null) {
            Path privatePath = localPrivateExecutable(name);
            if (privatePath != null) {
                String version = checkVersion(privatePath);
                if (version != null) {
                    return new BinaryStatus(true, SOURCE_PRIVATE_BIN, privatePath.toString(), version);
                }
                return new BinaryStatus(false, SOURCE_MISSING, privatePath.toString(), null);
            }
        }
        String command = resolver == null ? name : (ffmpeg ? resolver.resolveFfmpeg() : resolver.resolveFfprobe());
        Path commandPath = safePath(command);
        String version = commandPath == null ? null : checkVersion(commandPath);
        if (version != null) {
            return new BinaryStatus(true, SOURCE_SYSTEM_PATH, command, version);
        }
        return new BinaryStatus(false, SOURCE_MISSING, command, null);
    }

    private Path localPrivateExecutable(String name) {
        if (binDir == null) {
            return null;
        }
        String[] candidates = windows
                ? new String[]{name + ".exe", name}
                : new String[]{name, name + ".exe"};
        for (String candidate : candidates) {
            Path path = binDir.resolve(candidate);
            if (Files.isRegularFile(path) && (windows || Files.isExecutable(path))) {
                return path.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private String checkVersion(Path binary) {
        try {
            return versionChecker.version(binary);
        } catch (RuntimeException exception) {
            LOGGER.debug("检测 {} 版本失败", binary, exception);
            return null;
        }
    }

    private String probeVersion(Path binary) {
        Process process = null;
        try {
            process = new ProcessBuilder(binary.toString(), "-version")
                    .redirectErrorStream(true)
                    .start();
            process.getOutputStream().close();
            if (!process.waitFor(VERSION_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (output.isEmpty()) {
                return null;
            }
            int newline = output.indexOf('\n');
            String firstLine = newline >= 0 ? output.substring(0, newline).strip() : output;
            if (firstLine.isEmpty()) {
                return null;
            }
            return firstLine.length() <= VERSION_SUMMARY_LIMIT
                    ? firstLine
                    : firstLine.substring(0, VERSION_SUMMARY_LIMIT);
        } catch (IOException exception) {
            return null;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private String download(URI uri, Path target) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/octet-stream, application/zip, */*")
                .header("User-Agent", "SujiStudyAI-desktop-ffmpeg-installer")
                .GET()
                .build();
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException exception) {
            throw new FfmpegInstallException("无法连接 FFmpeg 下载地址：" + exception.getMessage(), exception);
        }
        if (response.statusCode() != 200) {
            try {
                response.body().close();
            } catch (IOException ignored) {
                // 连接由客户端回收。
            }
            throw new FfmpegInstallException("下载 FFmpeg 失败（HTTP " + response.statusCode() + "）");
        }
        long contentLength = response.headers().firstValueAsLong("content-length").orElse(-1L);
        if (contentLength > MAX_DOWNLOAD_BYTES) {
            response.body().close();
            throw new FfmpegInstallException("FFmpeg 安装包超过 512MB 上限");
        }
        MessageDigest digest = sha256Digest();
        long total = 0;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(target)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_DOWNLOAD_BYTES) {
                    throw new FfmpegInstallException("FFmpeg 安装包超过 512MB 上限");
                }
                out.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                updateDownloadProgress(total, contentLength);
            }
        }
        downloadProgressPercent = 100;
        progressPercent = 70;
        return HexFormat.of().formatHex(digest.digest());
    }

    private void updateDownloadProgress(long downloaded, long contentLength) {
        if (contentLength > 0) {
            int percent = (int) Math.min(100L, downloaded * 100L / contentLength);
            downloadProgressPercent = percent;
            progressPercent = (int) Math.min(70L, downloaded * 70L / contentLength);
        } else if (downloaded > 0) {
            progressPercent = Math.max(progressPercent, 5);
        }
    }

    private Extracted extract(Path zipFile, List<Path> tempFiles) throws IOException {
        Path ffmpegTemp = null;
        Path ffprobeTemp = null;
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(zipFile), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                validateEntryPath(name);
                if (entry.isDirectory()) {
                    zip.closeEntry();
                    continue;
                }
                String baseName = baseName(name);
                String normalized = baseName.toLowerCase(Locale.ROOT);
                boolean ffmpegEntry = "ffmpeg".equals(normalized) || "ffmpeg.exe".equals(normalized);
                boolean ffprobeEntry = "ffprobe".equals(normalized) || "ffprobe.exe".equals(normalized);
                if (!ffmpegEntry && !ffprobeEntry) {
                    zip.closeEntry();
                    continue;
                }
                if ((ffmpegEntry && ffmpegTemp != null) || (ffprobeEntry && ffprobeTemp != null)) {
                    zip.closeEntry();
                    continue;
                }
                Path temp = Files.createTempFile(binDir, "ffmpeg-extract-", ".tmp");
                tempFiles.add(temp);
                copyLimited(zip, temp);
                zip.closeEntry();
                if (ffmpegEntry) {
                    ffmpegTemp = temp;
                } else {
                    ffprobeTemp = temp;
                }
            }
        }
        if (ffmpegTemp == null) {
            throw new FfmpegInstallException("FFmpeg 安装包中缺少 ffmpeg 可执行文件");
        }
        if (ffprobeTemp == null) {
            throw new FfmpegInstallException("FFmpeg 安装包中缺少 ffprobe 可执行文件");
        }
        return new Extracted(ffmpegTemp, ffprobeTemp);
    }

    private void validateEntryPath(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return;
        }
        if (rawName.indexOf('\0') >= 0) {
            throw new FfmpegInstallException("FFmpeg 安装包包含非法路径");
        }
        String normalized = rawName.replace('\\', '/');
        if (normalized.startsWith("/")
                || (normalized.length() >= 2 && Character.isLetter(normalized.charAt(0))
                && normalized.charAt(1) == ':')) {
            throw new FfmpegInstallException("FFmpeg 安装包包含非法路径：" + rawName);
        }
        for (String segment : normalized.split("/")) {
            if ("..".equals(segment)) {
                throw new FfmpegInstallException("FFmpeg 安装包包含路径穿越条目：" + rawName);
            }
        }
        if (binDir != null) {
            Path resolved = binDir.resolve(normalized).normalize();
            if (!resolved.startsWith(binDir.normalize())) {
                throw new FfmpegInstallException("FFmpeg 安装包包含路径穿越条目：" + rawName);
            }
        }
    }

    private void copyLimited(InputStream in, Path target) throws IOException {
        long total = 0;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (OutputStream out = Files.newOutputStream(target)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_BINARY_BYTES) {
                    throw new FfmpegInstallException("FFmpeg 安装包中的可执行文件超过 256MB 上限");
                }
                out.write(buffer, 0, read);
            }
        }
    }

    private void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            target.toFile().setExecutable(true, false);
        } catch (SecurityException ignored) {
            // 权限不足时交给后续 -version 实测校验判断。
        }
        try {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 文件系统不支持 POSIX 权限。
        }
    }

    private static URI parseDownloadUri(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException exception) {
            throw new FfmpegInstallException("FFmpeg 下载地址格式无效");
        }
        if (uri.getScheme() == null
                || (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null) {
            throw new FfmpegInstallException("FFmpeg 下载地址必须是有效的 HTTP 或 HTTPS 地址");
        }
        return uri;
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前运行环境缺少 SHA-256 支持", exception);
        }
    }

    private static String baseName(String name) {
        String normalized = name.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        return slash < 0 ? normalized : normalized.substring(slash + 1);
    }

    private static Path safePath(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Paths.get(value.strip());
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static boolean isWindowsSystem() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 临时文件在系统清理时删除。
        }
    }

    @FunctionalInterface
    public interface VersionChecker {
        String version(Path binary);
    }

    public record BinaryStatus(boolean available, String source, String path, String version) {
    }

    public record Status(boolean available, boolean installing, boolean downloadConfigured,
                         int progressPercent, int downloadProgressPercent, String phase, String lastError,
                         BinaryStatus ffmpeg, BinaryStatus ffprobe) {
    }

    private record Extracted(Path ffmpeg, Path ffprobe) {
    }

    public static class FfmpegInstallException extends RuntimeException {
        public FfmpegInstallException(String message) {
            super(message);
        }

        public FfmpegInstallException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
