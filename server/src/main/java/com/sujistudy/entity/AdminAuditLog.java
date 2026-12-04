package com.sujistudy.entity;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

public record AdminAuditLog(Long id, Long actorId, String actorUsername, String action, String targetType,
                            String targetId, String summary, String clientIp,
                            @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
                            LocalDateTime createdAt) {
}
