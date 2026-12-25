package com.sujistudy.assistant;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.UUID;

public record AssistantView(UUID sessionId, String answer, List<Citation> citations,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ToolEvent> tools,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Long messageId) {
    public AssistantView(UUID sessionId, String answer, List<Citation> citations) {
        this(sessionId, answer, citations, List.of(), null);
    }

    public AssistantView(UUID sessionId, String answer, List<Citation> citations, List<ToolEvent> tools) {
        this(sessionId, answer, citations, tools, null);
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
                                          @JsonInclude(JsonInclude.Include.NON_NULL) String runTitle,
                                          @JsonInclude(JsonInclude.Include.NON_NULL) String parentSessionId,
                                          @JsonInclude(JsonInclude.Include.NON_NULL) Long branchUpToMsgId) {
        public AssistantSessionSummary(UUID sessionId, String title, int messageCount, String createdAt,
                                       String updatedAt, String runId, String runTitle) {
            this(sessionId, title, messageCount, createdAt, updatedAt, runId, runTitle, null, null);
        }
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
                                         @JsonInclude(JsonInclude.Include.NON_NULL) String runTitle,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) String parentSessionId,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) Long branchUpToMsgId) {
        public AssistantSessionDetail(UUID sessionId, String title, String createdAt, String updatedAt,
                                      List<AssistantMessageItem> messages, String runId, String runTitle) {
            this(sessionId, title, createdAt, updatedAt, messages, runId, runTitle, null, null);
        }
    }
}
