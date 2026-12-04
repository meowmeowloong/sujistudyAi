package com.sujistudy.a2a;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
record JsonRpcResponse(String jsonrpc, @JsonInclude(JsonInclude.Include.ALWAYS) JsonNode id,
                       Object result, RpcError error) {
    static JsonRpcResponse success(JsonNode id, Object result) {
        return new JsonRpcResponse("2.0", id, result, null);
    }

    static JsonRpcResponse failure(JsonNode id, A2aException exception) {
        return new JsonRpcResponse("2.0", id, null,
                new RpcError(exception.getCode(), exception.getMessage(), exception.getDetails()));
    }

    static JsonRpcResponse failure(JsonNode id, int code, String message) {
        return new JsonRpcResponse("2.0", id, null, new RpcError(code, message, null));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record RpcError(int code, String message, List<Map<String, Object>> data) {
    }
}
