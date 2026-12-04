package com.sujistudy.mapper;

import com.sujistudy.entity.AdminAuditLog;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

public interface AdminAuditLogMapper {
    String FILTERS = """
            <where>
              <if test="action != null">action = #{action}</if>
              <if test="from != null">AND created_at &gt;= #{from}</if>
              <if test="through != null">AND created_at &lt;= #{through}</if>
            </where>
            """;

    @Insert("""
            INSERT INTO admin_audit_log (admin_user_id, admin_username, action, target_type, target_id, summary, client_ip)
            VALUES (#{entry.actorId}, #{entry.actorUsername}, #{entry.action}, #{entry.targetType}, #{entry.targetId},
                    #{entry.summary}, #{entry.clientIp})
            """)
    int insert(@Param("entry") AdminAuditLog entry);

    @Select("<script>SELECT COUNT(*) FROM admin_audit_log " + FILTERS + "</script>")
    long count(@Param("action") String action, @Param("from") LocalDateTime from,
               @Param("through") LocalDateTime through);

    @Select("""
            <script>
            SELECT id, admin_user_id AS actorId, admin_username AS actorUsername, action,
                   target_type AS targetType, target_id AS targetId, summary, client_ip AS clientIp,
                   created_at AS createdAt
            FROM admin_audit_log
            """ + FILTERS + """
            ORDER BY created_at DESC, id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<AdminAuditLog> searchPage(@Param("action") String action, @Param("from") LocalDateTime from,
                                  @Param("through") LocalDateTime through, @Param("offset") long offset,
                                  @Param("limit") int limit);
}
