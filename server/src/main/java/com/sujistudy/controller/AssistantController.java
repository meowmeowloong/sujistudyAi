package com.sujistudy.controller;

import com.sujistudy.assistant.AssistantService;
import com.sujistudy.assistant.AssistantService.StreamHandle;
import com.sujistudy.assistant.AssistantService.StreamObserver;
import com.sujistudy.assistant.AssistantView;
import com.sujistudy.assistant.AssistantView.AssistantSessionDetail;
import com.sujistudy.assistant.AssistantView.AssistantSessionSummary;
import com.sujistudy.assistant.AssistantView.ToolEvent;
import com.sujistudy.auth.UserContext;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.OperationGuardService.LimitExceededException;
import com.sujistudy.service.OperationGuardService.StreamLease;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.beans.PropertyEditorSupport;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

@RestController
public class AssistantController {
    private static final String RUN_ASSISTANT = "/api/harness/runs/{runId}/assistant";
    private static final String ASSISTANT = "/api/assistant";
    private static final String INVALID_SESSION_ID = "会话编号格式不正确。";
    private static final long STREAM_TIMEOUT_MS = OperationGuardService.ASSISTANT_STREAM_TIMEOUT.toMillis();
    private final AssistantService assistant;
    private final OperationGuardService guard;

    public AssistantController(AssistantService assistant) {
        this(assistant, OperationGuardService.withoutRedis());
    }

    @Autowired
    public AssistantController(AssistantService assistant, OperationGuardService guard) {
        this.assistant = assistant;
        this.guard = guard;
    }

    @PostMapping(RUN_ASSISTANT + "/chat")
    public AssistantView chat(@PathVariable("runId") String runId, @RequestBody ChatRequest request) {
        Long userId = UserContext.require();
        guard.requireAssistantRequest(userId);
        return assistant.chat(runId, userId, request.sessionId(), request.message());
    }

    @PostMapping(value = RUN_ASSISTANT + "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> chatStream(@PathVariable("runId") String runId, @RequestBody ChatRequest request) {
        Long userId = UserContext.require();
        return startStream(userId,
                stream -> assistant.chatStream(runId, userId, request.sessionId(), request.message(), stream));
    }

    @PostMapping(value = ASSISTANT + "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> chatSessionStream(@RequestBody SessionChatRequest request) {
        Long userId = UserContext.require();
        return startStream(userId, stream ->
                assistant.chatSessionStream(request.runId(), userId, request.sessionId(), request.message(), stream));
    }

    private ResponseEntity<SseEmitter> startStream(Long userId, Function<SseStream, StreamHandle> start) {
        guard.requireAssistantRequest(userId);
        var emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        var stream = new SseStream(emitter, guard.acquireAssistantStream(userId));
        try {
            stream.attach(start.apply(stream));
        } catch (RuntimeException | Error exception) {
            stream.close();
            throw exception;
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).cacheControl(CacheControl.noCache())
                .header("X-Accel-Buffering", "no").body(emitter);
    }

    @GetMapping({RUN_ASSISTANT + "/sessions", ASSISTANT + "/sessions"})
    public List<AssistantSessionSummary> listSessions(@PathVariable(value = "runId", required = false) String boundRunId,
                                                       @RequestParam(value = "runId", required = false) String runId) {
        return assistant.listSessions(boundRunId == null ? runId : boundRunId, UserContext.require());
    }

    @PostMapping(ASSISTANT + "/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public AssistantSessionDetail createSession(@RequestBody(required = false) CreateSessionRequest request) {
        return assistant.createSession(request == null ? null : request.runId(), UserContext.require());
    }

    @GetMapping({RUN_ASSISTANT + "/sessions/{sessionId}", ASSISTANT + "/sessions/{sessionId}"})
    public AssistantSessionDetail getSession(@PathVariable(value = "runId", required = false) String runId,
                                             @PathVariable("sessionId") UUID sessionId) {
        return assistant.getSession(runId, UserContext.require(), sessionId);
    }

    @DeleteMapping({RUN_ASSISTANT + "/sessions/{sessionId}", ASSISTANT + "/sessions/{sessionId}"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteSession(@PathVariable(value = "runId", required = false) String runId,
                              @PathVariable("sessionId") UUID sessionId) {
        assistant.deleteSession(runId, UserContext.require(), sessionId);
    }

    @PostMapping({RUN_ASSISTANT + "/sessions/{sessionId}/branch", ASSISTANT + "/sessions/{sessionId}/branch"})
    @ResponseStatus(HttpStatus.CREATED)
    public AssistantSessionDetail branchSession(@PathVariable(value = "runId", required = false) String runId,
                                                @PathVariable("sessionId") UUID sessionId,
                                                @RequestBody BranchSessionRequest request) {
        return assistant.branchSession(runId, UserContext.require(), sessionId,
                request == null ? null : request.messageId());
    }

    @InitBinder("sessionId")
    public void bindSessionId(WebDataBinder binder) {
        binder.registerCustomEditor(UUID.class, new PropertyEditorSupport() {
            @Override
            public void setAsText(String text) {
                UUID value = UUID.fromString(text);
                if (!value.toString().equalsIgnoreCase(text)) {
                    throw new IllegalArgumentException(INVALID_SESSION_ID);
                }
                setValue(value);
            }
        });
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> invalidBody() {
        return jsonError(HttpStatus.BAD_REQUEST, "请求格式不正确，请检查问题与会话编号。");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, String>> invalidSessionId() {
        return jsonError(HttpStatus.BAD_REQUEST, INVALID_SESSION_ID);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalidRequest(IllegalArgumentException exception) {
        return jsonError(HttpStatus.BAD_REQUEST, exception.getMessage());
    }

    @ExceptionHandler(MaterialNotFoundException.class)
    public ResponseEntity<Map<String, String>> notFound(MaterialNotFoundException exception) {
        return jsonError(HttpStatus.NOT_FOUND, exception.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> assistantFailed(IllegalStateException exception) {
        return jsonError(HttpStatus.INTERNAL_SERVER_ERROR, exception.getMessage());
    }

    @ExceptionHandler(LimitExceededException.class)
    public ResponseEntity<Map<String, String>> rateLimited(LimitExceededException exception) {
        return jsonError(HttpStatus.TOO_MANY_REQUESTS, exception.getMessage());
    }

    private static ResponseEntity<Map<String, String>> jsonError(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", Objects.toString(message, "")));
    }

    static final class SseStream implements StreamObserver {
        private static final StreamHandle CLOSED = () -> {};
        private final SseEmitter emitter;
        private final StreamLease lease;
        private final AtomicReference<StreamHandle> handle = new AtomicReference<>();

        SseStream(SseEmitter emitter) {
            this(emitter, () -> {});
        }

        SseStream(SseEmitter emitter, StreamLease lease) {
            this.emitter = emitter;
            this.lease = lease;
            emitter.onCompletion(this::close);
            emitter.onTimeout(this::close);
            emitter.onError(error -> close());
        }

        void attach(StreamHandle stream) {
            if (!handle.compareAndSet(null, stream)) {
                stream.cancel();
            }
        }

        @Override
        public boolean isClosed() {
            return handle.get() == CLOSED;
        }

        @Override
        public void onDelta(String text) {
            send("delta", Map.of("text", text), false);
        }

        @Override
        public void onToolCall(ToolEvent event) {
            send("tool_call", event, false);
        }

        @Override
        public void onToolResult(ToolEvent event) {
            send("tool_result", event, false);
        }

        @Override
        public void onDone(AssistantView reply) {
            send("done", reply, true);
        }

        @Override
        public void onError(String error) {
            send("error", Map.of("error", error), true);
        }

        private void send(String event, Object data, boolean terminal) {
            if (isClosed()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
            } catch (IOException exception) {
                // Servlet 容器负责结束写入失败的连接。
                close();
                return;
            } catch (RuntimeException exception) {
                if (close()) {
                    emitter.complete();
                }
                return;
            }
            if (terminal && close()) {
                emitter.complete();
            }
        }

        private boolean close() {
            StreamHandle stream = handle.getAndSet(CLOSED);
            if (stream == CLOSED) {
                return false;
            }
            try {
                if (stream != null) {
                    stream.cancel();
                }
            } finally {
                lease.close();
            }
            return true;
        }
    }

    public record ChatRequest(UUID sessionId, String message) {
    }

    public record SessionChatRequest(String runId, UUID sessionId, String message) {
    }

    public record CreateSessionRequest(String runId) {
    }

    public record BranchSessionRequest(Long messageId) {
    }
}
