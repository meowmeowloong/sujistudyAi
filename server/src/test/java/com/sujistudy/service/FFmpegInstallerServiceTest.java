package com.sujistudy.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FFmpegInstallerServiceTest {

    @TempDir
    Path tempDir;

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void downloadsVerifiesSha256ExtractsToPrivateBinAndResolvesDynamically() throws Exception {
        byte[] ffmpegBytes = "ffmpeg-binary".getBytes(StandardCharsets.UTF_8);
        byte[] ffprobeBytes = "ffprobe-binary".getBytes(StandardCharsets.UTF_8);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("ffmpeg-release/bin/ffmpeg.exe", ffmpegBytes);
        entries.put("ffmpeg-release/bin/ffprobe.exe", ffprobeBytes);
        byte[] archive = zip(entries);
        String url = serve(archive);
        var resolver = new FfmpegBinaryResolver(tempDir, "ffmpeg", "ffprobe");
        var checked = new java.util.ArrayList<Path>();
        var installer = installer(resolver, url, sha256(archive), binary -> {
            checked.add(binary);
            return Files.isRegularFile(binary) ? "ffmpeg version test" : null;
        });

        var status = installer.install();

        assertTrue(status.available());
        assertFalse(status.installing());
        assertEquals(100, status.progressPercent());
        assertEquals(100, status.downloadProgressPercent());
        assertEquals("DONE", status.phase());
        assertEquals("private-bin", status.ffmpeg().source());
        assertEquals("private-bin", status.ffprobe().source());

        Path binDir = tempDir.resolve("bin");
        Path ffmpeg = binDir.resolve(platformName("ffmpeg"));
        Path ffprobe = binDir.resolve(platformName("ffprobe"));
        assertTrue(Files.isRegularFile(ffmpeg));
        assertTrue(Files.isRegularFile(ffprobe));
        assertArrayEquals(ffmpegBytes, Files.readAllBytes(ffmpeg));
        assertArrayEquals(ffprobeBytes, Files.readAllBytes(ffprobe));
        assertTrue(checked.containsAll(java.util.List.of(ffmpeg, ffprobe)));

        assertEquals(ffmpeg.toAbsolutePath().normalize().toString(), resolver.resolveFfmpeg());
        assertEquals(ffprobe.toAbsolutePath().normalize().toString(), resolver.resolveFfprobe());
    }

    @Test
    void rejectsArchiveWhenSha256DoesNotMatch() throws Exception {
        byte[] archive = zip(Map.of(
                "ffmpeg.exe", new byte[]{1, 2, 3},
                "ffprobe.exe", new byte[]{4, 5, 6}));
        String url = serve(archive);
        var resolver = new FfmpegBinaryResolver(tempDir, "ffmpeg", "ffprobe");
        var installer = installer(resolver, url, "0".repeat(64), binary -> "ffmpeg version test");

        var exception = assertThrows(FFmpegInstallerService.FfmpegInstallException.class, installer::install);

        assertTrue(exception.getMessage().contains("SHA-256"));
        assertFalse(Files.exists(tempDir.resolve("bin").resolve(platformName("ffmpeg"))));
        assertFalse(Files.exists(tempDir.resolve("bin").resolve(platformName("ffprobe"))));
        assertEquals("ffmpeg", resolver.resolveFfmpeg());
        assertTrue(installer.status().lastError().contains("SHA-256"));
    }

    @Test
    void rejectsZipSlipPathTraversalEntries() throws Exception {
        byte[] archive = zip(Map.of(
                "../evil.exe", "evil".getBytes(StandardCharsets.UTF_8),
                "ffmpeg-release/ffmpeg.exe", "ffmpeg".getBytes(StandardCharsets.UTF_8),
                "ffmpeg-release/ffprobe.exe", "ffprobe".getBytes(StandardCharsets.UTF_8)));
        String url = serve(archive);
        var resolver = new FfmpegBinaryResolver(tempDir, "ffmpeg", "ffprobe");
        var installer = installer(resolver, url, "", binary -> "ffmpeg version test");

        var exception = assertThrows(FFmpegInstallerService.FfmpegInstallException.class, installer::install);

        assertTrue(exception.getMessage().contains("路径穿越") || exception.getMessage().contains("非法路径"));
        assertFalse(Files.exists(tempDir.resolve("evil.exe")));
        assertFalse(Files.exists(tempDir.getParent().resolve("evil.exe")));
        assertFalse(Files.exists(tempDir.resolve("bin").resolve(platformName("ffmpeg"))));
    }

    @Test
    void rejectsArchiveMissingRequiredBinary() throws Exception {
        byte[] archive = zip(Map.of(
                "bin/ffmpeg.exe", "ffmpeg".getBytes(StandardCharsets.UTF_8),
                "README.txt", "missing ffprobe".getBytes(StandardCharsets.UTF_8)));
        String url = serve(archive);
        var resolver = new FfmpegBinaryResolver(tempDir, "ffmpeg", "ffprobe");
        var installer = installer(resolver, url, "", binary -> "ffmpeg version test");

        var exception = assertThrows(FFmpegInstallerService.FfmpegInstallException.class, installer::install);

        assertTrue(exception.getMessage().contains("ffprobe"));
        assertFalse(Files.exists(tempDir.resolve("bin").resolve(platformName("ffmpeg"))));
    }

    @Test
    void requiresDownloadUrlBeforeNetworkAccess() {
        var resolver = new FfmpegBinaryResolver(tempDir, "ffmpeg", "ffprobe");
        var installer = installer(resolver, "  ", "", binary -> "ffmpeg version test");

        var exception = assertThrows(FFmpegInstallerService.FfmpegInstallException.class, installer::install);

        assertTrue(exception.getMessage().contains("SUJISTUDY_FFMPEG_DOWNLOAD_URL"));
        assertFalse(installer.status().downloadConfigured());
    }

    @Test
    void tracksDownloadProgressWhileInstalling() throws Exception {
        byte[] extra = new byte[256 * 1024];
        new Random(7).nextBytes(extra);
        byte[] archive = zip(Map.of(
                "ffmpeg.exe", "ffmpeg".getBytes(StandardCharsets.UTF_8),
                "ffprobe.exe", "ffprobe".getBytes(StandardCharsets.UTF_8),
                "payload.bin", extra));
        CountDownLatch halfSent = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ffmpeg.zip", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, archive.length);
            try (OutputStream out = exchange.getResponseBody()) {
                int half = archive.length / 2;
                out.write(archive, 0, half);
                out.flush();
                halfSent.countDown();
                try {
                    Thread.sleep(400);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                out.write(archive, half, archive.length - half);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/ffmpeg.zip";
        var resolver = new FfmpegBinaryResolver(tempDir, "ffmpeg", "ffprobe");
        var installer = installer(resolver, url, "", binary -> "ffmpeg version test");

        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(installer::install);
            assertTrue(halfSent.await(5, TimeUnit.SECONDS));
            int observed = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) {
                observed = Math.max(observed, installer.status().progressPercent());
                if (observed > 0 && observed < 70) {
                    break;
                }
                Thread.sleep(5);
            }
            var status = future.get(10, TimeUnit.SECONDS);
            assertTrue(observed > 0, "expected progress to be observable during download");
            assertTrue(status.available());
            assertEquals(100, status.progressPercent());
        } finally {
            executor.shutdownNow();
        }
    }

    private FFmpegInstallerService installer(FfmpegBinaryResolver resolver, String url, String sha256,
                                             FFmpegInstallerService.VersionChecker checker) {
        return new FFmpegInstallerService(resolver, tempDir.toString(), url, sha256, null, checker);
    }

    private String serve(byte[] body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ffmpeg.zip", exchange -> respond(exchange, body));
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/ffmpeg.zip";
    }

    private static void respond(HttpExchange exchange, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/zip");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return buffer.toByteArray();
    }

    private static String sha256(byte[] body) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    }

    private static String platformName(String base) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return windows ? base + ".exe" : base;
    }
}
