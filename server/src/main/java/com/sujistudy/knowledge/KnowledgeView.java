package com.sujistudy.knowledge;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;
import java.util.List;

public record KnowledgeView(int windowDays, long totalAnswers, long correctAnswers, double accuracy,
                            List<WeakPoint> weakPoints) {
    static final int WINDOW_DAYS = 30;

    public KnowledgeView {
        weakPoints = List.copyOf(weakPoints);
    }

    public static KnowledgeView empty() {
        return new KnowledgeView(WINDOW_DAYS, 0, 0, 0.0, List.of());
    }

    public record WeakPoint(String pointName, long total, long wrong, double accuracy,
                            @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
                            LocalDateTime lastAt) {}
}
