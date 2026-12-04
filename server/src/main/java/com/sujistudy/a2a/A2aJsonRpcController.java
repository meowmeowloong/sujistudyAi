package com.sujistudy.a2a;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@RestController
public class A2aJsonRpcController {
    private static final Logger LOG = LoggerFactory.getLogger(A2aJsonRpcController.class);
    private static final Set<String> TASK_STATES = Set.of(
            "TASK_STATE_UNSPECIFIED", "TASK_STATE_SUBMITTED", "TASK_STATE_WORKING", "TASK_STATE_COMPLETED",
            "TASK_STATE_FAILED", "TASK_STATE_CANCELED", "TASK_STATE_INPUT_REQUIRED", "TASK_STATE_REJECTED",
            "TASK_STATE_AUTH_REQUIRED");
    private static final long STREAM_TIMEOUT = TimeUnit.MINUTES.toMillis(30);

    private final A2aTaskService tasks;
    private final byte[] apiKey;

    public A2aJsonRpcController(A2aTaskService tasks, @Value("${SUJISTUDY_A2A_API_KEY:}") String apiKey) {
        this.tasks = tasks;
        this.apiKey = (apiKey == null || apiKey.isBlank()) ? null : apiKey.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping(value = "/a2a", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE})
    public Object rpc(@RequestHeader(value = "X-API-Key", required = false) String suppliedKey,
                      @RequestHeader(value = "A2A-Version", required = false) String version,
                      @RequestBody(required = false) byte[] body) {
        if (apiKey == null || suppliedKey == null
                || !MessageDigest.isEqual(apiKey, suppliedKey.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(401).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "unauthorized"));
        }

        boolean supportedVersion = "1.0".equals(version);
        JsonNode request;
        try {
            request = body == null ? null : A2aTaskViews.JSON.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(body);
        } catch (IOException exception) {
            return supportedVersion ? json(JsonRpcResponse.failure(NullNode.getInstance(), -32700, "JSON 解析失败"))
                    : unsupportedVersion(NullNode.getInstance());
        }

        JsonNode id = requestId(request);
        if (!supportedVersion) {
            return unsupportedVersion(id);
        }
        if (request == null || request.isMissingNode()) {
            return json(JsonRpcResponse.failure(id, -32700, "JSON 解析失败"));
        }
        if (!validRequest(request)) {
            return json(JsonRpcResponse.failure(id, -32600, "无效 JSON-RPC 请求"));
        }

        JsonNode params = request.path("params");
        String method = request.path("method").textValue();
        try {
            return switch (method) {
                case "SendMessage" -> sendMessage(id, requireParams(params, false));
                case "SendStreamingMessage" -> sendStreaming(id, requireParams(params, false));
                case "GetTask" -> {
                    requireParams(params, false);
                    yield success(id, tasks.get(taskId(params), optionalInteger(params, "historyLength", 0)));
                }
                case "ListTasks" -> success(id, listTasks(requireParams(params, true)));
                case "CancelTask" -> success(id, tasks.cancel(taskId(requireParams(params, false))));
                case "SubscribeToTask" -> subscribe(id, taskId(requireParams(params, false)));
                default -> json(JsonRpcResponse.failure(id, -32601, "未知方法"));
            };
        } catch (RuntimeException exception) {
            return error(id, exception);
        }
    }

    private Object sendMessage(JsonNode id, JsonNode params) {
        JsonNode message = params.path("message");
        String skill = A2aMessages.skill(message);
        JsonNode config = params.path("configuration");
        if (!config.isMissingNode() && !config.isObject()) {
            throw A2aException.invalidParams("configuration", "必须为对象");
        }
        optionalBoolean(config, "returnImmediately", false);
        return success(id, Map.of("task", tasks.submit(message, skill)));
    }

    private SseEmitter sendStreaming(JsonNode id, JsonNode params) {
        JsonNode message = params.path("message");
        String skill = A2aMessages.skill(message);
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT);
        tasks.submitStreaming(message, skill, emitter, id);
        return emitter;
    }

    private SseEmitter subscribe(JsonNode id, String taskId) {
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT);
        tasks.subscribe(taskId, emitter, id);
        return emitter;
    }

    private A2aTaskService.ListTasksResult listTasks(JsonNode params) {
        String state = optionalText(params, "status");
        if (state == null) {
            state = optionalText(params, "state");
        }
        if (state != null && !TASK_STATES.contains(state)) {
            throw A2aException.invalidParams("status", "需要有效的任务状态");
        }
        Integer size = optionalInteger(params, "pageSize", 0);
        return tasks.list(optionalText(params, "contextId"), state, size == null || size == 0 ? 50 : size,
                optionalText(params, "pageToken"), optionalBoolean(params, "includeArtifacts", false));
    }

    private static JsonNode requestId(JsonNode request) {
        JsonNode id = request == null ? null : request.get("id");
        return id != null && (id.isTextual() || id.isNumber()) ? id : NullNode.getInstance();
    }

    private static boolean validRequest(JsonNode request) {
        JsonNode id = request.path("id");
        return request.isObject() && "2.0".equals(request.path("jsonrpc").textValue())
                && request.path("method").isTextual()
                && (id.isMissingNode() || id.isNull() || id.isTextual() || id.isNumber());
    }

    private static JsonNode requireParams(JsonNode params, boolean optional) {
        if (optional && params.isMissingNode()) {
            return params;
        }
        if (!params.isObject()) {
            throw A2aException.invalidParams("params", "需要提供参数对象");
        }
        return params;
    }

    private static String taskId(JsonNode params) {
        String taskId = optionalText(params, "id");
        if (taskId == null || taskId.isBlank()) {
            throw A2aException.invalidParams("id", "需要提供任务 ID");
        }
        return taskId;
    }

    private static String optionalText(JsonNode params, String field) {
        JsonNode value = params.path(field);
        if (value.isMissingNode()) {
            return null;
        }
        if (!value.isTextual()) {
            throw A2aException.invalidParams(field, "必须为字符串");
        }
        return value.textValue();
    }

    private static Integer optionalInteger(JsonNode params, String field, int minimum) {
        JsonNode value = params.path(field);
        if (value.isMissingNode()) {
            return null;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < minimum) {
            throw A2aException.invalidParams(field, "必须为不小于 " + minimum + " 的整数");
        }
        return value.intValue();
    }

    private static boolean optionalBoolean(JsonNode params, String field, boolean defaultValue) {
        JsonNode value = params.path(field);
        if (value.isMissingNode()) {
            return defaultValue;
        }
        if (!value.isBoolean()) {
            throw A2aException.invalidParams(field, "必须为布尔值");
        }
        return value.booleanValue();
    }

    private static ResponseEntity<JsonRpcResponse> unsupportedVersion(JsonNode id) {
        return json(JsonRpcResponse.failure(id, A2aException.unsupportedVersion()));
    }

    private static ResponseEntity<JsonRpcResponse> success(JsonNode id, Object result) {
        return json(JsonRpcResponse.success(id, result));
    }

    private static ResponseEntity<JsonRpcResponse> error(JsonNode id, RuntimeException exception) {
        if (exception instanceof A2aException a2a) {
            return json(JsonRpcResponse.failure(id, a2a));
        }
        LOG.error("A2A JSON-RPC request failed", exception);
        return json(JsonRpcResponse.failure(id, A2aException.internal("内部异常")));
    }

    private static ResponseEntity<JsonRpcResponse> json(JsonRpcResponse response) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response);
    }
}
