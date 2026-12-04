package com.sujistudy.frame;

import com.sujistudy.frame.FrameDeduplicator.HashedFrame;
import com.sujistudy.frame.VideoFrameExtractor.Frame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FrameDeduplicatorTest {
    private static final int WIDTH = 64;
    private static final int HEIGHT = 36;

    private final FrameDeduplicator deduplicator = new FrameDeduplicator(true, 3.0, 0.01, 8);

    @TempDir
    Path samples;

    @Test
    void keepsOnlyTheFirstOfIdenticalSamples() throws IOException {
        byte[] pixels = new byte[WIDTH * HEIGHT];
        Frame first = frame(0, pixels);
        Frame duplicate = frame(1, pixels);

        assertEquals(List.of(new HashedFrame(first, 0L)), deduplicator.select(List.of(first, duplicate)));
    }

    @Test
    void keepsClearlyChangedFramesAndHashesAllSixtyFourComparisons() throws IOException {
        byte[] ascending = new byte[WIDTH * HEIGHT];
        byte[] descending = new byte[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                ascending[y * WIDTH + x] = (byte) (x * 4);
                descending[y * WIDTH + x] = (byte) (252 - x * 4);
            }
        }
        Frame first = frame(0, ascending);
        Frame changed = frame(1, descending);

        assertEquals(List.of(new HashedFrame(first, 0L), new HashedFrame(changed, -1L)),
                deduplicator.select(List.of(first, changed)));
    }

    @Test
    void accumulatesNewRowsAgainstTheLastKeptFrame() throws IOException {
        byte[] pixels = new byte[WIDTH * HEIGHT];
        List<Frame> frames = new ArrayList<>();
        frames.add(frame(0, pixels));
        for (int row = 0; row < 4; row++) {
            int start = row * WIDTH;
            Arrays.fill(pixels, start, start + 8, (byte) 40);
            frames.add(frame(row + 1, pixels));
        }

        // Three rows change 24 of 2304 pixels. The MAD stays below its threshold.
        assertEquals(List.of(frames.get(0), frames.get(3)),
                deduplicator.select(frames).stream().map(HashedFrame::frame).toList());
    }

    @Test
    void keepsAFrameWhenOnlyMadExceedsItsThreshold() throws IOException {
        byte[] pixels = new byte[WIDTH * HEIGHT];
        Frame first = frame(0, pixels);
        Arrays.fill(pixels, (byte) 3);
        Frame atThreshold = frame(1, pixels);
        Arrays.fill(pixels, (byte) 4);
        Frame aboveThreshold = frame(2, pixels);

        assertEquals(List.of(first, aboveThreshold), deduplicator.select(List.of(first, atThreshold, aboveThreshold))
                .stream().map(HashedFrame::frame).toList());
    }

    @Test
    void requiresPixelDeltaAndChangeRatioToExceedTheirThresholds() throws IOException {
        byte[] pixels = new byte[100];
        Frame first = frame(0, 10, 10, pixels);
        Arrays.fill(pixels, (byte) 8);
        Frame atPixelThreshold = frame(1, 10, 10, pixels);
        Arrays.fill(pixels, (byte) 0);
        pixels[0] = 9;
        Frame atRatioThreshold = frame(2, 10, 10, pixels);
        pixels[1] = 9;
        Frame aboveRatioThreshold = frame(3, 10, 10, pixels);

        var selector = new FrameDeduplicator(true, 255, 0.01, 8);
        assertEquals(List.of(first, aboveRatioThreshold),
                selector.select(List.of(first, atPixelThreshold, atRatioThreshold, aboveRatioThreshold))
                        .stream().map(HashedFrame::frame).toList());
    }

    @Test
    void keepsAndHashesAllFramesWhenPixelDeduplicationIsDisabled() throws IOException {
        byte[] pixels = new byte[WIDTH * HEIGHT];
        Frame first = frame(0, pixels);
        Frame duplicate = frame(1, pixels);

        var disabled = new FrameDeduplicator(false, 3.0, 0.01, 8);
        assertEquals(List.of(new HashedFrame(first, 0L), new HashedFrame(duplicate, 0L)),
                disabled.select(List.of(first, duplicate)));
    }

    @Test
    void readsPgmCommentsAndCrlfWithoutConsumingBinaryPixels() throws IOException {
        byte[] pixels = {'#', '\n', '\r', ' ', '\t', '\f', (byte) 128, (byte) 255};
        Path sample = writePgm(samples.resolve("commented.pgm"), "P5\r\n# comment\r\n4\t2\r\n255\r\n", pixels);

        var grayscale = FrameDeduplicator.readSample(sample);

        assertEquals(4, grayscale.width());
        assertEquals(2, grayscale.height());
        assertArrayEquals(pixels, grayscale.pixels());
    }

    @Test
    void keepsANewlinePixelAfterTheRasterDelimiter() throws IOException {
        byte[] pixels = {'\n', '#'};
        Path sample = writePgm(samples.resolve("leading-lf.pgm"), "P5\n2 1\n255\r", pixels);

        assertArrayEquals(pixels, FrameDeduplicator.readSample(sample).pixels());
    }

    private Frame frame(int index, byte[] pixels) throws IOException {
        return frame(index, WIDTH, HEIGHT, pixels);
    }

    private Frame frame(int index, int width, int height, byte[] pixels) throws IOException {
        Path sample = writePgm(samples.resolve(index + ".pgm"), width, height, pixels);
        return new Frame(samples.resolve(index + ".jpg"), sample, index * 10_000L);
    }

    static Path writePgm(Path path, int width, int height, byte[] pixels) throws IOException {
        return writePgm(path, "P5\n" + width + " " + height + "\n255\n", pixels);
    }

    private static Path writePgm(Path path, String header, byte[] pixels) throws IOException {
        try (var output = Files.newOutputStream(path)) {
            output.write(header.getBytes(StandardCharsets.US_ASCII));
            output.write(pixels);
        }
        return path;
    }
}
