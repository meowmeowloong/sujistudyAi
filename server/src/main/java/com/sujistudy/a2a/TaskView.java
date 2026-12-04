package com.sujistudy.a2a;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record TaskView(String id, String contextId, Status status, List<Artifact> artifacts, List<JsonNode> history) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Status(String state, String timestamp, AgentMessage message) {
    }

    public record AgentMessage(String messageId, String role, String taskId, String contextId, List<TextPart> parts) {
    }

    public record TextPart(String text, String mediaType) {
    }

    public record Artifact(String artifactId, String name, String description, List<DataPart> parts) {
    }

    public record DataPart(JsonNode data, String mediaType) {
    }
}
