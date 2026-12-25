package com.sujistudy.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FfmpegBinaryResolverTest {

    @TempDir
    Path tempDir;

    @Test
    void fallsBackToDefaultCommandsWithoutPrivateBinaries() {
        var resolver = new FfmpegBinaryResolver(tempDir, "ffmpeg", "ffprobe");

        assertEquals("ffmpeg", resolver.resolveFfmpeg());
        assertEquals("ffprobe", resolver.resolveFfprobe());
        assertEquals("ffmpeg", resolver.ffmpeg());
        assertEquals("ffprobe", resolver.ffprobe());
        assertTrue(resolver.privateFfmpegPath().isEmpty());
        assertTrue(resolver.privateFfprobePath().isEmpty());
    }

    @Test
    void resolvesPrivateBinariesDynamicallyWithoutRestart() throws IOException {
        var resolver = new FfmpegBinaryResolver(tempDir, "ffmpeg", "ffprobe");
        Path binDir = tempDir.resolve("bin");
        Path ffmpeg = executable(binDir.resolve(platformName("ffmpeg")));
        Path ffprobe = executable(binDir.resolve(platformName("ffprobe")));

        assertEquals(ffmpeg.toAbsolutePath().normalize().toString(), resolver.resolveFfmpeg());
        assertEquals(ffprobe.toAbsolutePath().normalize().toString(), resolver.resolveFfprobe());
        assertTrue(resolver.privateFfmpegPath().isPresent());

        Files.delete(ffmpeg);
        assertEquals("ffmpeg", resolver.resolveFfmpeg());
        assertEquals(ffprobe.toAbsolutePath().normalize().toString(), resolver.resolveFfprobe());

        executable(ffmpeg);
        assertEquals(ffmpeg.toAbsolutePath().normalize().toString(), resolver.resolveFfmpeg());
    }

    @Test
    void explicitConfiguredExecutableWinsOverPrivateBinaries() throws IOException {
        executable(tempDir.resolve("bin").resolve(platformName("ffmpeg")));
        executable(tempDir.resolve("bin").resolve(platformName("ffprobe")));
        var resolver = new FfmpegBinaryResolver(tempDir, "/custom/tools/ffmpeg-custom", "ffprobe");

        assertEquals("/custom/tools/ffmpeg-custom", resolver.resolveFfmpeg());
        assertTrue(resolver.usesConfiguredFfmpeg());
        assertEquals(tempDir.resolve("bin").resolve(platformName("ffprobe")).toAbsolutePath().normalize().toString(),
                resolver.resolveFfprobe());
        assertTrue(!resolver.usesConfiguredFfprobe());
    }

    @Test
    void convenienceConstructorKeepsExplicitConfiguredPaths() {
        var resolver = new FfmpegBinaryResolver("my-ffmpeg", "my-ffprobe");

        assertEquals("my-ffmpeg", resolver.resolveFfmpeg());
        assertEquals("my-ffprobe", resolver.resolveFfprobe());
    }

    @Test
    void defaultConstructorAcceptsBlankConfiguredPathsAsDefaults() {
        var resolver = new FfmpegBinaryResolver(tempDir, "", "  ");

        assertEquals("ffmpeg", resolver.resolveFfmpeg());
        assertEquals("ffprobe", resolver.resolveFfprobe());
    }

    private static Path executable(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, new byte[]{1, 2, 3});
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException ignored) {
            path.toFile().setExecutable(true, false);
        }
        return path;
    }

    private static String platformName(String base) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return windows ? base + ".exe" : base;
    }
}
