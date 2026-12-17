package com.sujistudy.assistant;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.UUID;

public record AssistantView(UUID sessionId, String answer, List<Citation> citations,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ToolEvent> tools) {
    public AssistantView(UUID sessionId, String answer, List<Citation> citations) {
        this(sessionId, answer, citations, List.of());
    }

    public record Citation(Long pointId, String pointName, Long evidenceId, String snippet) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolEvent(String callId, String name, String status, String summary, String runId,
                            Long paperId, String jobId, Long attemptId) {
    }

    public record AssistantSessionSummary(UUID sessionId, String title, int messageCount,
                                          String createdAt, String updatedAt,
                                          @JsonInclude(JsonInclude.Include.NON_NULL) String runId,
                                          @JsonInclude(JsonInclude.Include.NON_NULL) String runTitle) {
    }

    public record AssistantMessageItem(Long id, String role, String content, List<Citation> citations, String createdAt,
                                       @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ToolEvent> tools) {
        public AssistantMessageItem(Long id, String role, String content, List<Citation> citations, String createdAt) {
            this(id, role, content, citations, createdAt, List.of());
        }
    }

    public record AssistantSessionDetail(UUID sessionId, String title, String createdAt, String updatedAt,
                                         List<AssistantMessageItem> messages,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) String runId,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) String runTitle) {
    }
}
