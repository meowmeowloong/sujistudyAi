package com.sujistudy.controller;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.sujistudy.auth.UserContext;
import com.sujistudy.service.DesktopOnboardingService;
import com.sujistudy.service.DesktopOnboardingService.DesktopStatus;
import com.sujistudy.service.DesktopOnboardingService.TrialClaimResult;
import com.sujistudy.service.FFmpegInstallerService;
import com.sujistudy.service.FFmpegInstallerService.FfmpegInstallException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/desktop")
@Profile("desktop")
public class DesktopController {

    private final DesktopOnboardingService onboarding;
    private final FFmpegInstallerService ffmpegInstaller;

    public DesktopController(DesktopOnboardingService onboarding, FFmpegInstallerService ffmpegInstaller) {
        this.onboarding = onboarding;
        this.ffmpegInstaller = ffmpegInstaller;
    }

    @GetMapping("/status")
    public ResponseEntity<DesktopStatus> status() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(onboarding.status());
    }

    @PostMapping("/session")
    public ResponseEntity<DesktopOnboardingService.DesktopSession> session() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(onboarding.ensureDesktopUserSession());
    }

    @PostMapping("/trial/claim")
    public ResponseEntity<TrialClaimResponse> claimTrial() {
        Long userId = UserContext.require();
        TrialClaimResult result = onboarding.claimTrialAndApply(userId);
        DesktopStatus status = result.status() == null ? onboarding.status() : result.status();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(TrialClaimResponse.from(result, status));
    }

    @PostMapping("/models/apply-key")
    public ResponseEntity<DesktopStatus> applyKey(@RequestBody ApplyKeyRequest request) {
        Long userId = UserContext.require();
        Map<String, String> models = request.resolvedModels();
        DesktopStatus status = onboarding.applyPresetKey(userId, request.baseUrl(), request.apiKey(), models);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status);
    }

    @GetMapping("/ffmpeg/status")
    public ResponseEntity<FFmpegInstallerService.Status> ffmpegStatus() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ffmpegInstaller.status());
    }

    @PostMapping("/ffmpeg/install")
    public ResponseEntity<FFmpegInstallerService.Status> installFfmpeg() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ffmpegInstaller.install());
    }

    @PostMapping("/complete")
    public ResponseEntity<DesktopStatus> complete() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(onboarding.completeOnboarding());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidArgument(IllegalArgumentException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(DesktopOnboardingService.TrialGatewayUnavailableException.class)
    public ResponseEntity<Map<String, String>> trialGatewayUnavailable(
            DesktopOnboardingService.TrialGatewayUnavailableException exception) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                "error", exception.getMessage(),
                "code", DesktopOnboardingService.TrialGatewayUnavailableException.CODE));
    }

    @ExceptionHandler(FfmpegInstallException.class)
    public ResponseEntity<Map<String, String>> ffmpegInstallFailed(FfmpegInstallException exception) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                "error", exception.getMessage(),
                "code", "FFMPEG_INSTALL_FAILED"));
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ApplyKeyRequest(
            String baseUrl,
            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String apiKey,
            Map<String, String> models,
            String chat,
            String asr,
            String ocr,
            String embedding) {

        Map<String, String> resolvedModels() {
            Map<String, String> result = new LinkedHashMap<>();
            if (models != null) {
                result.putAll(models);
            }
            putIfAbsent(result, "chat", chat);
            putIfAbsent(result, "asr", asr);
            putIfAbsent(result, "ocr", ocr);
            putIfAbsent(result, "embedding", embedding);
            return result;
        }

        private static void putIfAbsent(Map<String, String> target, String key, String value) {
            if (value != null && !value.isBlank() && target.keySet().stream()
                    .noneMatch(existing -> existing != null && existing.equalsIgnoreCase(key))) {
                target.put(key, value);
            }
        }
    }

    public record TrialClaimResponse(
            boolean claimed,
            int remainingUnits,
            int limitUnits,
            String expiresAt,
            JsonNode guides,
            boolean usingTrialGateway,
            boolean modelsConfigured,
            boolean onboardingCompleted,
            DesktopStatus status) {
        static TrialClaimResponse from(TrialClaimResult result, DesktopStatus status) {
            return new TrialClaimResponse(
                    result.claimed(),
                    result.remainingUnits(),
                    result.limitUnits(),
                    result.expiresAt(),
                    result.guides(),
                    status != null && status.usingTrialGateway(),
                    status != null && status.modelsConfigured(),
                    status != null && status.onboardingCompleted(),
                    status);
        }
    }
}
