package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MockAttemptService;
import com.sujistudy.service.MockAttemptService.Diagnosis;
import com.sujistudy.service.MockAttemptService.SubmittedAnswer;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.OperationGuardService.LimitExceededException;
import com.sujistudy.service.SamplePackService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
@RequestMapping("/api/harness/runs/{runId}")
public class MockAttemptController {
    private final MockAttemptService service;
    private final OperationGuardService guard;
    private SamplePackService samplePackService;

    public MockAttemptController(MockAttemptService service) {
        this(service, OperationGuardService.withoutRedis());
    }

    @Autowired
    public MockAttemptController(MockAttemptService service, OperationGuardService guard) {
        this.service = service;
        this.guard = guard;
    }

    @Autowired(required = false)
    public void setSamplePackService(SamplePackService samplePackService) {
        this.samplePackService = samplePackService;
    }

    @PostMapping("/attempts")
    @ResponseStatus(HttpStatus.CREATED)
    public Diagnosis submit(@PathVariable("runId") String runId, @RequestBody AttemptRequest request) {
        Long userId = UserContext.require();
        if (!SamplePackService.isSampleRun(runId)) {
            guard.requireMockAttempt(userId);
        }
        return service.submit(runId, userId, request.paperId(), request.answers());
    }

    @GetMapping("/diagnosis")
    public Diagnosis latest(@PathVariable("runId") String runId) {
        return service.latest(runId, UserContext.require());
    }

    @GetMapping("/attempts/{attemptId}")
    public Diagnosis get(@PathVariable("runId") String runId, @PathVariable("attemptId") Long attemptId) {
        return service.get(runId, UserContext.require(), attemptId);
    }

    @ExceptionHandler(LimitExceededException.class)
    public ResponseEntity<Map<String, String>> rateLimited(LimitExceededException exception) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", exception.getMessage()));
    }

    @ExceptionHandler(MaterialNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> notFound(MaterialNotFoundException exception) {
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

    public record AttemptRequest(Long paperId, List<SubmittedAnswer> answers) {}
}
