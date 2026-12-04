package com.sujistudy.asr;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FfmpegAudioSlicerTest {
    @Test
    void defaultsToTenMinutesWithoutAnOverride() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(new MockEnvironment());
            context.register(FfmpegAudioSlicer.class);
            context.refresh();

            assertEquals(600, ReflectionTestUtils.getField(context.getBean(FfmpegAudioSlicer.class), "maxSingleSeconds"));
        }
    }

    @Test
    void preparesChunkFilesAndUtterancesWithGlobalTimestamps(@TempDir Path directory) throws Exception {
        String ffmpeg = System.getenv().getOrDefault("SUJISTUDY_FFMPEG_PATH", "ffmpeg");
        String ffprobe = System.getenv().getOrDefault("SUJISTUDY_FFPROBE_PATH", "ffprobe");
        assumeTrue(available(ffmpeg) && available(ffprobe), "ffmpeg and ffprobe are required");
        var slicer = new FfmpegAudioSlicer(ffmpeg, ffprobe, 2);
        Path source = directory.resolve("source.wav");
        generateAudio(ffmpeg, source, 8);

        var chunks = slicer.prepare(source, directory).chunks();

        assertEquals(2, chunks.size());
        assertChunk(chunks.get(0), 0, 2000);
        // 尾片只剩 4 秒，不足 5 秒，并入上一片后第二片覆盖 2 到 8 秒。
        assertChunk(chunks.get(1), 2000, 8000);
    }

    private static void generateAudio(String ffmpeg, Path target, int seconds) throws Exception {
        var process = new ProcessBuilder(ffmpeg, "-y", "-nostdin", "-v", "error", "-f", "lavfi",
                "-i", "sine=frequency=440:duration=" + seconds, "-ac", "1", "-ar", "16000",
                "-c:a", "pcm_s16le", target.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertEquals(0, process.waitFor());
    }

    private static boolean available(String executable) throws InterruptedException {
        try {
            return new ProcessBuilder(executable, "-version")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static void assertChunk(AudioSlicer.Chunk chunk, long start, long end) throws IOException {
        assertEquals(start, chunk.startMs());
        assertEquals(end, chunk.endMs());
        assertTrue(Files.size(chunk.file()) > 44);
        assertEquals(1, chunk.utterances().size());
        var utterance = chunk.utterances().get(0);
        assertEquals(start, utterance.startMs());
        assertEquals(end, utterance.endMs());
        assertTrue(Files.size(utterance.file()) > 44);
    }

    @Test
    void cutsAtTheLatestQualifyingSilenceInTheWindow() {
        var silences = List.of(new double[]{1720, 1721}, new double[]{1790, 1792},
                new double[]{1798, 1798.2}, new double[]{1801, 1802});

        assertEquals(1791, FfmpegAudioSlicer.cutEnd(0, 1800, silences));
    }

    @Test
    void cutsInsideThePartOfSilenceBeforeTheLimit() {
        assertEquals(1799.5, FfmpegAudioSlicer.cutEnd(0, 1800, List.of(new double[]{1799, 1802})));
    }

    @Test
    void fallsBackToTheLimitWhenSilenceIsOutsideTheWindow() {
        var silences = List.of(new double[]{1678, 1679}, new double[]{1799, 1799.2}, new double[]{1801, 1803});

        assertEquals(1800, FfmpegAudioSlicer.cutEnd(0, 1800, silences));
    }

    @Test
    void startsCutWindowAtOffsetWhenLookbackReachesBeforeIt() {
        var silences = List.of(new double[]{1790, 1795}, new double[]{1802, 1804});

        assertEquals(1803, FfmpegAudioSlicer.cutEnd(1800, 1900, silences), 1e-9);
    }

    @Test
    void mergesTailShorterThanFiveSecondsIntoThePreviousChunk() {
        assertEquals(600.1, FfmpegAudioSlicer.mergeShortTail(600, 600.1), 1e-9);
        assertEquals(1800, FfmpegAudioSlicer.mergeShortTail(1799, 1800), 1e-9);
    }

    @Test
    void keepsTailOfFiveSecondsOrMore() {
        assertEquals(595, FfmpegAudioSlicer.mergeShortTail(595, 600), 1e-9);
        assertEquals(600, FfmpegAudioSlicer.mergeShortTail(600, 600), 1e-9);
    }

    @Test
    void fallsBackToHardCutWhenSilenceDetectionFails() {
        var silences = FfmpegAudioSlicer.detectSilencesOrEmpty(() -> {
            throw new IllegalStateException("ffmpeg 退出码 1: 模拟检测失败");
        });

        assertTrue(silences.isEmpty());
        assertEquals(1800, FfmpegAudioSlicer.cutEnd(0, 1800, silences));
    }

    @Test
    void takesComplementOfSilences() {
        var speech = FfmpegAudioSlicer.speechIntervals(10, List.of(new double[]{2, 4}, new double[]{7, 8}));
        assertEquals(3, speech.size());
        assertArrayEquals(new double[]{0, 2}, speech.get(0));
        assertArrayEquals(new double[]{4, 7}, speech.get(1));
        assertArrayEquals(new double[]{8, 10}, speech.get(2));
    }

    @Test
    void dropsSpeechShorterThanHalfSecond() {
        var speech = FfmpegAudioSlicer.speechIntervals(2, List.of(new double[]{0.25, 1.5}));
        assertEquals(1, speech.size());
        assertArrayEquals(new double[]{1.5, 2}, speech.get(0));
    }

    @Test
    void splitsLongSpeechIntoEqualIntervals() {
        var speech = FfmpegAudioSlicer.speechIntervals(45, List.of());
        assertEquals(3, speech.size());
        assertArrayEquals(new double[]{0, 15}, speech.get(0));
        assertArrayEquals(new double[]{15, 30}, speech.get(1));
        assertArrayEquals(new double[]{30, 45}, speech.get(2));
    }

    @Test
    void returnsNoSpeechForAllSilence() {
        assertTrue(FfmpegAudioSlicer.speechIntervals(5, List.of(new double[]{0, 5})).isEmpty());
    }
}
