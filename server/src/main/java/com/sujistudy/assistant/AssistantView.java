package com.sujistudy.assistant;

import java.util.List;
import java.util.UUID;

public record AssistantView(UUID sessionId, String answer, List<Citation> citations) {
    public record Citation(Long pointId, String pointName, Long evidenceId, String snippet) {
    }

    public record AssistantSessionSummary(UUID sessionId, String title, int messageCount,
                                          String createdAt, String updatedAt) {
    }

    public record AssistantMessageItem(Long id, String role, String content, List<Citation> citations, String createdAt) {
    }

    public record AssistantSessionDetail(UUID sessionId, String title, String createdAt, String updatedAt,
                                         List<AssistantMessageItem> messages) {
    }
}
