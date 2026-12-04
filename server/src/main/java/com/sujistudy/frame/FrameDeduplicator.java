package com.sujistudy.frame;

import com.sujistudy.frame.VideoFrameExtractor.Frame;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Component
public class FrameDeduplicator {
    private static final int HASH_WIDTH = 9;
    private static final int HASH_HEIGHT = 8;

    private final boolean enabled;
    private final double madThreshold;
    private final double changeRatioThreshold;
    private final int pixelDelta;

    public FrameDeduplicator(@Value("${SUJISTUDY_FRAME_DEDUP:true}") boolean enabled,
                             @Value("${SUJISTUDY_FRAME_DEDUP_MAD:3.0}") double madThreshold,
                             @Value("${SUJISTUDY_FRAME_DEDUP_CHANGE_RATIO:0.01}") double changeRatioThreshold,
                             @Value("${SUJISTUDY_FRAME_DEDUP_PIXEL_DELTA:8}") int pixelDelta) {
        this.enabled = enabled;
        this.madThreshold = madThreshold;
        this.changeRatioThreshold = changeRatioThreshold;
        this.pixelDelta = pixelDelta;
    }

    public List<HashedFrame> select(List<Frame> frames) {
        List<HashedFrame> kept = new ArrayList<>();
        Sample lastKept = null;
        for (Frame frame : frames) {
            Sample sample;
            try {
                sample = readSample(frame.sample());
            } catch (IOException e) {
                throw new IllegalStateException("Unable to read frame sample: " + frame.sample(), e);
            }
            if (!enabled || lastKept == null || hasChanged(lastKept, sample)) {
                kept.add(new HashedFrame(frame, hash(sample)));
                lastKept = sample;
            }
        }
        return kept;
    }

    private boolean hasChanged(Sample previous, Sample current) {
        if (previous.width() != current.width() || previous.height() != current.height()) {
            return true;
        }
        byte[] before = previous.pixels();
        byte[] after = current.pixels();
        long sum = 0;
        int changed = 0;
        for (int i = 0; i < after.length; i++) {
            int delta = Math.abs(Byte.toUnsignedInt(before[i]) - Byte.toUnsignedInt(after[i]));
            sum += delta;
            if (delta > pixelDelta) {
                changed++;
            }
        }
        return (double) sum / after.length > madThreshold
                || (double) changed / after.length > changeRatioThreshold;
    }

    private static long hash(Sample sample) {
        long hash = 0L;
        for (int row = 0; row < HASH_HEIGHT; row++) {
            double left = blockMean(sample, 0, row);
            for (int col = 1; col < HASH_WIDTH; col++) {
                double right = blockMean(sample, col, row);
                hash = (hash << 1) | (left > right ? 1L : 0L);
                left = right;
            }
        }
        return hash;
    }

    private static double blockMean(Sample sample, int col, int row) {
        int startX = (int) ((long) col * sample.width() / HASH_WIDTH);
        int endX = Math.max(startX + 1, (int) ((long) (col + 1) * sample.width() / HASH_WIDTH));
        int startY = (int) ((long) row * sample.height() / HASH_HEIGHT);
        int endY = Math.max(startY + 1, (int) ((long) (row + 1) * sample.height() / HASH_HEIGHT));
        long sum = 0;
        for (int y = startY; y < endY; y++) {
            for (int x = startX; x < endX; x++) {
                sum += Byte.toUnsignedInt(sample.pixels()[y * sample.width() + x]);
            }
        }
        return (double) sum / ((endX - startX) * (endY - startY));
    }

    static Sample readSample(Path path) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(Files.readAllBytes(path));
        if (!"P5".equals(readHeaderToken(data))) {
            throw new IOException("Expected a P5 graymap");
        }
        int width;
        int height;
        int maxValue;
        try {
            width = Integer.parseInt(readHeaderToken(data));
            height = Integer.parseInt(readHeaderToken(data));
            maxValue = Integer.parseInt(readHeaderToken(data));
        } catch (NumberFormatException e) {
            throw new IOException("Invalid P5 header", e);
        }
        if (width < 1 || height < 1 || maxValue != 255) {
            throw new IOException("Expected a P5 graymap with positive dimensions and max value 255");
        }
        if (!data.hasRemaining() || !isWhitespace(data.get(data.position()))) {
            throw new IOException("Missing P5 raster delimiter");
        }
        long pixelCount = (long) width * height;
        byte delimiter = data.get();
        // Use the expected raster length to distinguish CRLF from a leading LF pixel.
        if (delimiter == '\r' && data.remaining() == pixelCount + 1 && data.get(data.position()) == '\n') {
            data.get();
        }
        if (data.remaining() != pixelCount) {
            throw new IOException("P5 raster length does not match its dimensions");
        }
        byte[] pixels = new byte[data.remaining()];
        data.get(pixels);
        return new Sample(width, height, pixels);
    }

    private static String readHeaderToken(ByteBuffer data) throws IOException {
        while (data.hasRemaining()) {
            byte next = data.get(data.position());
            if (isWhitespace(next)) {
                data.get();
            } else if (next == '#') {
                while (data.hasRemaining() && (next = data.get()) != '\n' && next != '\r') {
                    // Skip the contents of this header comment.
                }
            } else {
                break;
            }
        }
        int start = data.position();
        while (data.hasRemaining()) {
            byte next = data.get(data.position());
            if (isWhitespace(next) || next == '#') {
                break;
            }
            data.get();
        }
        if (data.position() == start) {
            throw new IOException("Incomplete P5 header");
        }
        return new String(data.array(), start, data.position() - start, StandardCharsets.US_ASCII);
    }

    private static boolean isWhitespace(byte value) {
        return value == ' ' || (value >= '\t' && value <= '\r');
    }

    public record HashedFrame(Frame frame, long hash) {}

    record Sample(int width, int height, byte[] pixels) {}
}
