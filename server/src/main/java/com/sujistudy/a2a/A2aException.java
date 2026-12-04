package com.sujistudy.a2a;

import java.util.List;
import java.util.Map;

public class A2aException extends RuntimeException {
    private static final String DOMAIN = "a2a-protocol.org";

    private final int code;
    private final List<Map<String, Object>> details;

    private A2aException(int code, String message, List<Map<String, Object>> details) {
        super(message);
        this.code = code;
        this.details = details;
    }

    public int getCode() {
        return code;
    }

    public List<Map<String, Object>> getDetails() {
        return details;
    }

    public static A2aException taskNotFound(String taskId) {
        return errorInfo(-32001, "任务不存在：" + taskId, "TASK_NOT_FOUND");
    }

    public static A2aException taskNotCancelable(String taskId) {
        return errorInfo(-32002, "任务无法取消：" + taskId, "TASK_NOT_CANCELABLE");
    }

    public static A2aException unsupportedOperation(String message) {
        return errorInfo(-32004, message, "UNSUPPORTED_OPERATION");
    }

    public static A2aException contentTypeNotSupported(String message) {
        return errorInfo(-32005, message, "CONTENT_TYPE_NOT_SUPPORTED");
    }

    public static A2aException invalidParams(String field, String description) {
        return new A2aException(-32602, description, List.of(Map.of(
                "@type", "type.googleapis.com/google.rpc.BadRequest",
                "fieldViolations", List.of(Map.of("field", field, "description", description)))));
    }

    public static A2aException internal(String message) {
        return errorInfo(-32603, message, "INTERNAL_ERROR");
    }

    static A2aException unsupportedVersion() {
        return errorInfo(-32009, "仅支持 A2A 1.0", "VERSION_NOT_SUPPORTED");
    }

    private static A2aException errorInfo(int code, String message, String reason) {
        return new A2aException(code, message, List.of(Map.of(
                "@type", "type.googleapis.com/google.rpc.ErrorInfo", "reason", reason, "domain", DOMAIN)));
    }
}
