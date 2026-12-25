package com.sujistudy.frame;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.service.FfmpegBinaryResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Component
public class FfmpegFrameExtractor implements VideoFrameExtractor {
    private static final long DEFAULT_STREAM_BONUS = 5_000_000L;

    private final ObjectMapper json = new ObjectMapper();
    private final String ffmpeg;
    private final String ffprobe;
    private final int intervalSeconds;
    private final int maxCount;
    private final int maxWidth;
    private FfmpegBinaryResolver binaryResolver;

    public FfmpegFrameExtractor(@Value("${SUJISTUDY_FFMPEG_PATH:ffmpeg}") String ffmpeg,
                                @Value("${SUJISTUDY_FFPROBE_PATH:ffprobe}") String ffprobe,
                                @Value("${SUJISTUDY_FRAME_INTERVAL_SECONDS:10}") int intervalSeconds,
                                @Value("${SUJISTUDY_FRAME_MAX_COUNT:1200}") int maxCount,
                                @Value("${SUJISTUDY_FRAME_MAX_WIDTH:1920}") int maxWidth) {
        if (intervalSeconds < 1 || maxCount < 1 || maxWidth < 1) {
            throw new IllegalArgumentException("Frame interval, maximum count and maximum width must be positive");
        }
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
        this.intervalSeconds = intervalSeconds;
        this.maxCount = maxCount;
        this.maxWidth = maxWidth;
    }

    @Autowired(required = false)
    public void setFfmpegBinaryResolver(FfmpegBinaryResolver binaryResolver) {
        this.binaryResolver = binaryResolver;
    }

    @Override
    public ExtractedFrames extract(Path video, Path workDir) {
        String output = runCommand(List.of(ffprobeCommand(), "-v", "error", "-select_streams", "v", "-show_entries",
                "format=duration:stream=index,width,height:stream_disposition=attached_pic,default",
                "-of", "json", video.toString()), workDir);
        JsonNode metadata;
        try {
            metadata = json.readTree(output);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("ffprobe returned invalid video metadata", e);
        }
        BigDecimal duration;
        try {
            duration = new BigDecimal(metadata.at("/format/duration").asText());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("ffprobe returned an invalid duration", e);
        }
        long durationMs = duration.movePointRight(3).setScale(0, RoundingMode.CEILING).longValueExact();
        long interval = Math.max(intervalSeconds,
                duration.divide(BigDecimal.valueOf(maxCount), 0, RoundingMode.CEILING).longValueExact());

        int streamIndex = selectVideoStream(metadata.path("streams"));
        String filter = "[0:" + streamIndex + "]select='isnan(prev_selected_t)+gte(t-prev_selected_t,"
                + interval + ")',split=2[imageInput][sampleInput];"
                + "[imageInput]scale=" + maxWidth + ":-2,format=yuvj420p[image];"
                + "[sampleInput]scale=64:36,format=gray[sample]";
        String frameLimit = String.valueOf(maxCount);
        runCommand(List.of(ffmpegCommand(), "-y", "-nostdin", "-v", "error", "-i", video.toString(),
                "-filter_complex", filter,
                "-map", "[image]", "-q:v", "2", "-frames:v", frameLimit,
                workDir.resolve("frame-%05d.jpg").toString(),
                "-map", "[sample]", "-frames:v", frameLimit,
                workDir.resolve("sample-%05d.pgm").toString()), workDir);
        try (var paths = Files.list(workDir)) {
            List<String> names = paths.map(path -> path.getFileName().toString()).toList();
            long imageCount = names.stream().filter(name -> name.matches("frame-\\d+\\.jpg")).count();
            long sampleCount = names.stream().filter(name -> name.matches("sample-\\d+\\.pgm")).count();
            if (imageCount != sampleCount || imageCount > maxCount) {
                throw new IllegalStateException("FFmpeg returned inconsistent frame counts");
            }

            List<Frame> frames = new ArrayList<>((int) imageCount);
            for (int i = 0; i < imageCount; i++) {
                String number = String.format(Locale.ROOT, "%05d", i + 1);
                Path image = workDir.resolve("frame-" + number + ".jpg");
                Path sample = workDir.resolve("sample-" + number + ".pgm");
                if (!Files.isRegularFile(image) || !Files.isRegularFile(sample)) {
                    throw new IllegalStateException("Missing FFmpeg frame pair " + number);
                }
                frames.add(new Frame(image, sample, i * interval * 1000));
            }
            return new ExtractedFrames(durationMs, frames);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to list extracted video frames", e);
        }
    }

    private String ffmpegCommand() {
        return binaryResolver != null ? binaryResolver.resolveFfmpeg() : ffmpeg;
    }

    private String ffprobeCommand() {
        return binaryResolver != null ? binaryResolver.resolveFfprobe() : ffprobe;
    }

    private static int selectVideoStream(JsonNode streams) {
        // Match FFmpeg's automatic preference for moving video, then resolution and default disposition.
        int bestIndex = -1;
        long bestScore = -1;
        for (JsonNode stream : streams) {
            int index = stream.path("index").asInt(-1);
            if (index < 0) {
                continue;
            }
            JsonNode disposition = stream.path("disposition");
            long score = 0;
            if (disposition.path("attached_pic").asInt() == 0) {
                score = 1 + stream.path("width").asLong() * stream.path("height").asLong();
                if (disposition.path("default").asInt() != 0) {
                    score += DEFAULT_STREAM_BONUS;
                }
            }
            if (score > bestScore || (score == bestScore && index < bestIndex)) {
                bestIndex = index;
                bestScore = score;
            }
        }
        if (bestIndex < 0) {
            throw new IllegalStateException("ffprobe returned no video streams");
        }
        return bestIndex;
    }

    static String runCommand(List<String> command, Path workDir) {
        Path stderr = null;
        Path stdout = null;
        Process process = null;
        try {
            stderr = Files.createTempFile(workDir, "stderr-", ".log");
            stdout = Files.createTempFile(workDir, "stdout-", ".log");
            process = new ProcessBuilder(command).redirectError(stderr.toFile()).redirectOutput(stdout.toFile()).start();
            process.getOutputStream().close();
            int status = process.waitFor();
            if (status != 0) {
                try (var reader = new java.io.InputStreamReader(Files.newInputStream(stderr), StandardCharsets.UTF_8)) {
                    char[] summary = new char[1000];
                    int length = reader.read(summary);
                    throw new IllegalStateException(command.get(0) + " exited with code " + status
                            + ": " + new String(summary, 0, Math.max(0, length)).strip());
                }
            }
            return Files.readString(stdout, StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(command.get(0) + " was interrupted", e);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to run " + command.get(0), e);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly().onExit().join();
            }
            deleteCommandOutput(stderr);
            deleteCommandOutput(stdout);
        }
    }

    private static void deleteCommandOutput(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // The service also removes the working directory.
            }
        }
    }
}
