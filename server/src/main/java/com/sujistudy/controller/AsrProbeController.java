package com.sujistudy.controller;

import com.sujistudy.asr.FfmpegAudioSlicer;
import com.sujistudy.asr.MagpieAsrProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@RestController
@RequestMapping("/api/asr")
public class AsrProbeController {
    private static final Logger LOG = LoggerFactory.getLogger(AsrProbeController.class);

    private final MagpieAsrProvider provider;
    private final FfmpegAudioSlicer audioSlicer;

    public AsrProbeController(MagpieAsrProvider provider, FfmpegAudioSlicer audioSlicer) {
        this.provider = provider;
        this.audioSlicer = audioSlicer;
    }

    public record ProbeRequest(String model) {}

    @PostMapping("/probe")
    public MagpieAsrProvider.ProbeResult probe(@RequestBody ProbeRequest request) throws IOException {
        if (request.model() == null || request.model().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "model 不能为空");
        }
        Path wav = Files.createTempFile("sujistudy-asr-probe-", ".wav");
        try {
            audioSlicer.generateProbeAudio(wav);
            return provider.probe(request.model().strip(), wav);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ASR 探测中断", e);
        } finally {
            try {
                Files.deleteIfExists(wav);
            } catch (IOException e) {
                LOG.warn("无法清理 ASR 探测音频 {}", wav, e);
            }
        }
    }
}
