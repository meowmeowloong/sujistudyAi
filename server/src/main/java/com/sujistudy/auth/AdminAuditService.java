package com.sujistudy.auth;

import com.sujistudy.entity.AdminAuditLog;
import com.sujistudy.mapper.AdminAuditLogMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;

@Service
public class AdminAuditService {
    private final AdminAuditLogMapper logs;

    public AdminAuditService(AdminAuditLogMapper logs) {
        this.logs = logs;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Long actorId, String actorUsername, Action action, String targetId, String summary) {
        String clientIp = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request
                ? AuthController.resolveClientIp(request.getRequest()) : "";
        var entry = new AdminAuditLog(null, actorId, actorUsername, action.name(), action.targetType,
                targetId, summary, clientIp.isEmpty() ? null : clientIp, null);
        if (logs.insert(entry) != 1) {
            throw new IllegalStateException("管理员操作审计保存失败");
        }
    }

    @Transactional(readOnly = true)
    public Page page(String action, LocalDate from, LocalDate to, int page, int size) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("开始日期不能晚于结束日期");
        }
        String filter = action == null || action.isBlank() ? null : action.strip().toUpperCase(Locale.ROOT);
        LocalDateTime start = from == null ? null : from.atStartOfDay();
        LocalDateTime end = to == null ? null : to.atTime(23, 59, 59);
        long offset = (long) (page - 1) * size;
        long total = logs.count(filter, start, end);
        List<AdminAuditLog> items = offset >= total ? List.of() : logs.searchPage(filter, start, end, offset, size);
        return new Page(items, total, page, size);
    }

    public enum Action {
        SETTINGS_UPDATED("SYSTEM_SETTINGS"),
        SYSTEM_MODEL_SAVED("SYSTEM_MODEL"),
        SYSTEM_MODEL_DELETED("SYSTEM_MODEL"),
        USER_CREATED("USER"),
        USER_UPDATED("USER"),
        USER_QUOTA_RESET("USER"),
        USER_PASSWORD_RESET("USER"),
        USER_TOKENS_REVOKED("USER");

        private final String targetType;

        Action(String targetType) {
            this.targetType = targetType;
        }
    }

    public record Page(List<AdminAuditLog> items, long total, int page, int size) {
    }
}
