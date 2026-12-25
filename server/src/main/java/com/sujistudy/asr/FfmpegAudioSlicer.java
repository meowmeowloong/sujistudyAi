package com.sujistudy.asr;

import com.sujistudy.service.FfmpegBinaryResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Component
public class FfmpegAudioSlicer implements AudioSlicer {
    private static final Logger LOG = LoggerFactory.getLogger(FfmpegAudioSlicer.class);
    private static final int CUT_LOOKBACK_SECONDS = 120;
    private static final double MIN_CUT_SILENCE_SECONDS = 0.3;
    private static final int MIN_TAIL_SECONDS = 5;
    private static final Pattern SILENCE_EVENT = Pattern.compile(
            "silence_(start|end):\\s*([-+]?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?)");

    private final String ffmpeg;
    private final String ffprobe;
    private final int maxSingleSeconds;
    private FfmpegBinaryResolver binaryResolver;

    public FfmpegAudioSlicer(@Value("${SUJISTUDY_FFMPEG_PATH:ffmpeg}") String ffmpeg,
                            @Value("${SUJISTUDY_FFPROBE_PATH:ffprobe}") String ffprobe,
                            @Value("${SUJISTUDY_ASR_MAX_SINGLE_SECONDS:600}") int maxSingleSeconds) {
        if (maxSingleSeconds <= 0) {
            throw new IllegalArgumentException("SUJISTUDY_ASR_MAX_SINGLE_SECONDS 必须大于 0");
        }
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
        this.maxSingleSeconds = maxSingleSeconds;
    }

    @Autowired(required = false)
    public void setFfmpegBinaryResolver(FfmpegBinaryResolver binaryResolver) {
        this.binaryResolver = binaryResolver;
    }

    @Override
    public PreparedAudio prepare(Path audioFile, Path workDir) {
        double duration = duration(audioFile);
        List<double[]> cutSilences = duration > maxSingleSeconds
                ? detectSilences(audioFile, duration, "silencedetect=noise=-30dB:d=" + MIN_CUT_SILENCE_SECONDS)
                : List.of();
        List<Chunk> chunks = new ArrayList<>();
        double offset = 0;
        while (offset < duration) {
            double target = offset + maxSingleSeconds;
            double cut = target < duration ? cutEnd(offset, target, cutSilences) : duration;
            double end = mergeShortTail(cut, duration);
            double length = end - offset;
            int chunkIndex = chunks.size();
            Path chunk = workDir.resolve("chunk-" + chunkIndex + ".wav");
            run(ffmpegCommand(), "-y", "-nostdin", "-v", "error", "-ss", Double.toString(offset), "-t",
                    Double.toString(length), "-i", audioFile.toString(), "-vn", "-ac", "1", "-ar", "16000",
                    "-c:a", "pcm_s16le", chunk.toString());

            // Container duration can exceed the decoded audio track's duration.
            double chunkDuration = Math.min(length, duration(chunk));
            List<double[]> vadSilences = detectSilences(chunk, chunkDuration, "silencedetect=noise=-35dB:d=0.5");
            List<Utterance> utterances = new ArrayList<>();
            for (double[] speech : speechIntervals(chunkDuration, vadSilences)) {
                double start = Math.max(0, speech[0] - 0.15);
                double paddedLength = Math.min(chunkDuration, speech[1] + 0.15) - start;
                Path file = workDir.resolve("utter-" + chunkIndex + "-" + utterances.size() + ".wav");
                run(ffmpegCommand(), "-y", "-nostdin", "-v", "error", "-ss", Double.toString(start), "-t",
                        Double.toString(paddedLength), "-i", chunk.toString(), "-c:a", "pcm_s16le", file.toString());
                utterances.add(new Utterance(file, Math.round((offset + speech[0]) * 1000),
                        Math.round((offset + speech[1]) * 1000)));
            }
            chunks.add(new Chunk(chunk, Math.round(offset * 1000),
                    Math.round((offset + chunkDuration) * 1000), List.copyOf(utterances)));
            offset = end;
        }
        return new PreparedAudio(List.copyOf(chunks));
    }

    static double cutEnd(double offset, double target, List<double[]> silences) {
        double windowStart = Math.max(offset, target - CUT_LOOKBACK_SECONDS);
        // silencedetect reports intervals in chronological order.
        for (int i = silences.size() - 1; i >= 0; i--) {
            double[] silence = silences.get(i);
            double start = Math.max(windowStart, silence[0]);
            double end = Math.min(target, silence[1]);
            if (end >= start + MIN_CUT_SILENCE_SECONDS) {
                double cut = start + (end - start) / 2;
                LOG.info("ASR cut at {} silence={}-{}", cut, start, end);
                return cut;
            }
        }
        LOG.warn("ASR cut fallback at {}", target);
        return target;
    }

    static double mergeShortTail(double end, double duration) {
        if (end < duration && duration - end < MIN_TAIL_SECONDS) {
            return duration;
        }
        return end;
    }

    private List<double[]> detectSilences(Path file, double duration, String filter) {
        return detectSilencesOrEmpty(() -> {
            String output = run(ffmpegCommand(), "-nostdin", "-hide_banner", "-nostats", "-v", "info", "-i",
                    file.toString(), "-vn", "-af", filter, "-f", "null", "-");
            return silences(output, duration);
        });
    }

    static List<double[]> detectSilencesOrEmpty(Supplier<List<double[]>> detection) {
        try {
            return detection.get();
        } catch (IllegalStateException e) {
            LOG.warn("ASR silence detect failed: {}", e.getMessage());
            return List.of();
        }
    }

    public void generateProbeAudio(Path target) {
        run(ffmpegCommand(), "-y", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
                "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", target.toString());
    }

    private double duration(Path file) {
        String output = run(ffprobeCommand(), "-v", "error", "-show_entries", "format=duration", "-of",
                "default=nw=1:nk=1", file.toString()).strip();
        try {
            double duration = Double.parseDouble(output);
            if (Double.isFinite(duration) && duration >= 0) {
                return duration;
            }
        } catch (NumberFormatException ignored) {
            // Report ffprobe's output below.
        }
        throw new IllegalStateException("ffprobe 返回无效时长: " + summarize(output));
    }

    private String ffmpegCommand() {
        return binaryResolver != null ? binaryResolver.resolveFfmpeg() : ffmpeg;
    }

    private String ffprobeCommand() {
        return binaryResolver != null ? binaryResolver.resolveFfprobe() : ffprobe;
    }

    private static List<double[]> silences(String output, double duration) {
        List<double[]> silences = new ArrayList<>();
        var matcher = SILENCE_EVENT.matcher(output);
        double start = 0;
        boolean silent = false;
        while (matcher.find()) {
            double time = Double.parseDouble(matcher.group(2));
            if ("start".equals(matcher.group(1))) {
                start = time;
                silent = true;
            } else if (silent) {
                silences.add(new double[]{start, time});
                silent = false;
            }
        }
        if (silent) {
            silences.add(new double[]{start, duration});
        }
        return silences;
    }

    static List<double[]> speechIntervals(double durationSec, List<double[]> silences) {
        List<double[]> speech = new ArrayList<>();
        double cursor = 0;
        for (double[] silence : silences.stream().sorted(Comparator.comparingDouble(range -> range[0])).toList()) {
            double start = Math.max(0, Math.min(durationSec, silence[0]));
            double end = Math.min(durationSec, silence[1]);
            if (end <= start) {
                continue;
            }
            addSpeech(speech, cursor, start);
            cursor = Math.max(cursor, end);
        }
        addSpeech(speech, cursor, durationSec);
        return speech;
    }

    private static void addSpeech(List<double[]> speech, double start, double end) {
        double length = end - start;
        if (length < 0.5) {
            return;
        }
        int parts = (int) Math.ceil(length / 20);
        for (int i = 0; i < parts; i++) {
            speech.add(new double[]{start + length * i / parts,
                    i + 1 == parts ? end : start + length * (i + 1) / parts});
        }
    }

    private static String run(String... command) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output;
            try (var stream = process.getInputStream()) {
                output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new IllegalStateException(command[0] + " 退出码 " + exitCode + ": " + summarize(output));
            }
            return output;
        } catch (IOException e) {
            throw new IllegalStateException(command[0] + " 执行失败: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(command[0] + " 执行中断", e);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String summarize(String output) {
        String stripped = output.strip();
        return stripped.substring(Math.max(0, stripped.length() - 1000));
    }
}
