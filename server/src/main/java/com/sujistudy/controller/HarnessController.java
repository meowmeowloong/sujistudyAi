package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.harness.RunView;
import com.sujistudy.harness.StartResult;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.PackService;
import com.sujistudy.service.PaperGenerationJobService;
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
    private final PaperGenerationJobService paperJobs;

    public HarnessController(HarnessOrchestrator orchestrator, PackService packService, PaperService paperService,
                             QuotaService quota, ChatModelFactory models, RedisLock redisLock,
                             PaperGenerationJobService paperJobs) {
        this.orchestrator = orchestrator;
        this.packService = packService;
        this.paperService = paperService;
        this.quota = quota;
        this.models = models;
        this.redisLock = redisLock;
        this.paperJobs = paperJobs;
    }

    @PostMapping("/runs")
    public StartResult start(@RequestBody StartRunRequest request) {
        return orchestrator.enqueue(request.materialIds(), request.forceFailBatch(), request.forceFailRole(),
                UserContext.require());
    }

    @GetMapping("/runs")
    public List<PackService.NoteSummary> listNotes() {
        return packService.listNotes(UserContext.require());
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

    @GetMapping("/runs/{runId}/papers/{paperId}")
    public PaperService.PaperPair getPaper(@PathVariable("runId") String runId,
                                          @PathVariable("paperId") Long paperId) {
        var run = orchestrator.requireOwnedRun(runId, UserContext.require());
        return paperService.get(run.getRunId(), paperId);
    }

    @PostMapping("/runs/{runId}/papers/jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public PaperGenerationJobService.StartResult startPaperGeneration(@PathVariable("runId") String runId,
                                                                      @RequestBody PaperRequest request) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (!"DONE".equals(run.getStatus())) {
            throw new IllegalArgumentException("尚未生成复习笔记");
        }
        boolean ownKeyRequired = quota.admit(userId).ownKeyRequired();
        return paperJobs.start(run.getRunId(), userId, ownKeyRequired, request.description());
    }

    @GetMapping("/runs/{runId}/papers/jobs/{jobId}")
    public PaperGenerationJobService.JobView getPaperGeneration(@PathVariable("runId") String runId,
                                                                 @PathVariable("jobId") String jobId) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        return paperJobs.get(run.getRunId(), userId, jobId);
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
