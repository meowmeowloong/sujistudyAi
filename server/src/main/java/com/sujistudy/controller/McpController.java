package com.sujistudy.controller;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sujistudy.assistant.AssistantTools;
import com.sujistudy.assistant.AssistantTools.RegisteredTool;
import com.sujistudy.assistant.AssistantView.ToolEvent;
import com.sujistudy.auth.UserContext;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.UUID;

@RestController
public class McpController {
    private static final Logger LOGGER = LoggerFactory.getLogger(McpController.class);
    private static final String MCP_PATH = "/api/mcp";
    private static final String DEFAULT_PROTOCOL_VERSION = "2024-11-05";
    private static final String SERVER_NAME = "sujistudy";
    private static final String SERVER_VERSION = "1.0.0";

    private final AssistantTools tools;
    private final ObjectMapper json;

    public McpController(AssistantTools tools, ObjectMapper json) {
        this.tools = tools;
        this.json = json;
    }

    @PostMapping(value = MCP_PATH, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> rpc(@RequestBody(required = false) byte[] body) {
        if (UserContext.current() == null) {
            ObjectNode error = json.createObjectNode();
            error.put("error", "未登录或登录已过期");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).contentType(MediaType.APPLICATION_JSON)
                    .body(error);
        }
        JsonNode request;
        try {
            request = body == null || body.length == 0 ? null : json.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(body);
        } catch (IOException exception) {
            return json(failure(NullNode.getInstance(), -32700, "JSON 解析失败"));
        }
        if (request == null || !request.isObject()) {
            return json(failure(NullNode.getInstance(), -32700, "JSON 解析失败"));
        }
        JsonNode id = requestId(request);
        if (!validRequest(request)) {
            return json(failure(id, -32600, "无效 JSON-RPC 请求"));
        }
        String method = request.path("method").textValue();
        JsonNode params = request.path("params");
        if (method.startsWith("notifications/")) {
            return ResponseEntity.accepted().build();
        }
        try {
            if (!params.isMissingNode() && !params.isNull() && !params.isObject()) {
                throw new RpcException(-32602, "params 必须为对象");
            }
            return switch (method) {
                case "initialize" -> json(success(id, initialize(params)));
                case "ping" -> json(success(id, json.createObjectNode()));
                case "tools/list" -> json(success(id, listTools()));
                case "tools/call" -> json(success(id, callTool(params)));
                default -> json(failure(id, -32601, "未知方法"));
            };
        } catch (RpcException exception) {
            return json(failure(id, exception.code, exception.getMessage()));
        } catch (RuntimeException exception) {
            LOGGER.warn("MCP JSON-RPC 请求失败，方法 {}，异常类型 {}", method, exception.getClass().getSimpleName());
            return json(failure(id, -32603, "内部错误"));
        }
    }

    private ObjectNode initialize(JsonNode params) {
        ObjectNode result = json.createObjectNode();
        String requested = params.path("protocolVersion").isTextual()
                ? params.path("protocolVersion").textValue().strip()
                : "";
        result.put("protocolVersion", requested.isEmpty() ? DEFAULT_PROTOCOL_VERSION : requested);
        result.putObject("capabilities").putObject("tools");
        ObjectNode serverInfo = result.putObject("serverInfo");
        serverInfo.put("name", SERVER_NAME);
        serverInfo.put("version", SERVER_VERSION);
        return result;
    }

    private ObjectNode listTools() {
        ObjectNode result = json.createObjectNode();
        ArrayNode list = result.putArray("tools");
        for (RegisteredTool registered : tools.readOnlyTools()) {
            ToolSpecification specification = registered.specification();
            ObjectNode tool = list.addObject();
            tool.put("name", specification.name());
            tool.put("description", specification.description() == null ? "" : specification.description());
            tool.set("inputSchema", objectSchema(specification.parameters()));
        }
        return result;
    }

    private ObjectNode callTool(JsonNode params) {
        JsonNode nameNode = params.path("name");
        if (!nameNode.isTextual() || nameNode.textValue().isBlank()) {
            throw new RpcException(-32602, "缺少工具名称");
        }
        String name = nameNode.textValue().strip();
        if (!tools.isReadOnly(name)) {
            if (tools.permission(name) == null) {
                throw new RpcException(-32601, "未知工具");
            }
            throw new RpcException(-32601, "MCP 端点仅允许调用只读工具");
        }
        JsonNode arguments = params.path("arguments");
        if (!arguments.isMissingNode() && !arguments.isNull() && !arguments.isObject()) {
            throw new RpcException(-32602, "arguments 必须为对象");
        }
        String encodedArguments = arguments.isMissingNode() || arguments.isNull() ? "{}" : arguments.toString();
        ToolEvent event = tools.execute("mcp-" + UUID.randomUUID(), name, encodedArguments, null);
        ObjectNode result = json.createObjectNode();
        ArrayNode content = result.putArray("content");
        ObjectNode text = content.addObject();
        text.put("type", "text");
        text.put("text", event == null || event.summary() == null ? "" : event.summary());
        result.put("isError", event == null || !"completed".equals(event.status()));
        return result;
    }

    private ObjectNode objectSchema(JsonObjectSchema schema) {
        ObjectNode node = json.createObjectNode();
        node.put("type", "object");
        if (schema.description() != null && !schema.description().isBlank()) {
            node.put("description", schema.description());
        }
        ObjectNode properties = node.putObject("properties");
        if (schema.properties() != null) {
            schema.properties().forEach((name, element) -> properties.set(name, elementSchema(element)));
        }
        if (schema.required() != null && !schema.required().isEmpty()) {
            ArrayNode required = node.putArray("required");
            schema.required().forEach(required::add);
        }
        node.put("additionalProperties", schema.additionalProperties() != null && schema.additionalProperties());
        return node;
    }

    private JsonNode elementSchema(JsonSchemaElement element) {
        if (element instanceof JsonObjectSchema object) {
            return objectSchema(object);
        }
        ObjectNode node = json.createObjectNode();
        if (element.description() != null && !element.description().isBlank()) {
            node.put("description", element.description());
        }
        if (element instanceof JsonStringSchema) {
            node.put("type", "string");
        } else if (element instanceof JsonIntegerSchema) {
            node.put("type", "integer");
        } else if (element instanceof JsonArraySchema array) {
            node.put("type", "array");
            if (array.items() != null) {
                node.set("items", elementSchema(array.items()));
            }
        } else if (element instanceof JsonEnumSchema enumSchema) {
            node.put("type", "string");
            ArrayNode values = node.putArray("enum");
            enumSchema.enumValues().forEach(values::add);
        } else {
            String simpleName = element.getClass().getSimpleName();
            if ("JsonBooleanSchema".equals(simpleName)) {
                node.put("type", "boolean");
            } else if ("JsonNumberSchema".equals(simpleName)) {
                node.put("type", "number");
            }
        }
        return node;
    }

    private static JsonNode requestId(JsonNode request) {
        JsonNode id = request.get("id");
        return id != null && (id.isTextual() || id.isNumber()) ? id : NullNode.getInstance();
    }

    private static boolean validRequest(JsonNode request) {
        JsonNode id = request.path("id");
        return "2.0".equals(request.path("jsonrpc").textValue())
                && request.path("method").isTextual()
                && (id.isMissingNode() || id.isNull() || id.isTextual() || id.isNumber());
    }

    private ObjectNode success(JsonNode id, ObjectNode result) {
        ObjectNode response = json.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id == null || id.isMissingNode() ? NullNode.getInstance() : id);
        response.set("result", result);
        return response;
    }

    private ObjectNode failure(JsonNode id, int code, String message) {
        ObjectNode response = json.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id == null || id.isMissingNode() ? NullNode.getInstance() : id);
        ObjectNode error = response.putObject("error");
        error.put("code", code);
        error.put("message", message == null ? "" : message);
        return response;
    }

    private static ResponseEntity<JsonNode> json(JsonNode body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static final class RpcException extends RuntimeException {
        private final int code;

        private RpcException(int code, String message) {
            super(message);
            this.code = code;
        }
    }
}
