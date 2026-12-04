package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.harness.RunView;
import com.sujistudy.harness.StartResult;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.PackService;
import com.sujistudy.service.PaperService;
import com.sujistudy.service.QuotaService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@RestController
@RequestMapping("/api/harness")
public class HarnessController {

    private final HarnessOrchestrator orchestrator;
    private final PackService packService;
    private final PaperService paperService;
    private final QuotaService quota;
    private final ChatModelFactory models;
    private final RedisLock redisLock;

    public HarnessController(HarnessOrchestrator orchestrator, PackService packService, PaperService paperService,
                             QuotaService quota, ChatModelFactory models, RedisLock redisLock) {
        this.orchestrator = orchestrator;
        this.packService = packService;
        this.paperService = paperService;
        this.quota = quota;
        this.models = models;
        this.redisLock = redisLock;
    }

    @PostMapping("/runs")
    public StartResult start(@RequestBody StartRunRequest request) {
        return orchestrator.enqueue(request.materialIds(), request.forceFailBatch(), request.forceFailRole(),
                UserContext.require());
    }

    @GetMapping("/runs/{runId}")
    public RunView getRun(@PathVariable("runId") String runId) {
        return orchestrator.getRun(runId, UserContext.require());
    }

    @GetMapping("/runs/{runId}/pack")
    public PackService.PackView getPack(@PathVariable("runId") String runId) {
        var run = orchestrator.requireOwnedRun(runId, UserContext.require());
        return packService.getPack(run.getRunId());
    }

    @PostMapping("/runs/{runId}/papers")
    public PaperService.PaperPair generatePapers(@PathVariable("runId") String runId,
                                                 @RequestBody PaperRequest request) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (!"DONE".equals(run.getStatus())) {
            throw new IllegalArgumentException("尚未生成复习笔记");
        }
        String storedRunId = run.getRunId();
        var lease = redisLock.tryAcquire(storedRunId).orElseThrow(PaperGenerationBusyException::new);
        try (lease) {
            boolean ownKeyRequired = quota.admit(userId).ownKeyRequired();
            return models.withCurrent(ownKeyRequired, () -> paperService.generate(storedRunId, request.description()));
        }
    }

    @GetMapping("/runs/{runId}/papers")
    public PaperService.PaperPair getPapers(@PathVariable("runId") String runId) {
        orchestrator.requireOwnedRun(runId, UserContext.require());
        return paperService.latest(runId);
    }

    @ExceptionHandler(MaterialNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> runNotFound(MaterialNotFoundException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(PaperGenerationBusyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> generationBusy(PaperGenerationBusyException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidArgument(IllegalArgumentException exception) {
        return Map.of("error", Objects.toString(exception.getMessage(), ""));
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public Map<String, String> illegalState(IllegalStateException exception) {
        return Map.of("error", Objects.toString(exception.getMessage(), ""));
    }

    public record StartRunRequest(List<Long> materialIds, boolean forceFailBatch, String forceFailRole) {}

    public record PaperRequest(String description) {}
}
