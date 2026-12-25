package com.sujistudy.mapper;

import org.apache.ibatis.builder.annotation.ProviderContext;

public class DialectSqlProvider {

    public String today(ProviderContext context) {
        return sqlite(context) ? "SELECT DATE('now','localtime')" : "SELECT CURDATE()";
    }

    public String ensureUserQuota(ProviderContext context) {
        if (sqlite(context)) {
            return """
                    INSERT INTO user_quota (user_id, quota_date) VALUES (#{userId}, #{date})
                    ON CONFLICT(user_id, quota_date) DO UPDATE SET used_count = user_quota.used_count
                    """;
        }
        return """
                INSERT INTO user_quota (user_id, quota_date) VALUES (#{userId}, #{date})
                ON DUPLICATE KEY UPDATE used_count = used_count
                """;
    }

    public String usedToday(ProviderContext context) {
        if (sqlite(context)) {
            return "SELECT used_count FROM user_quota WHERE user_id = #{userId} AND quota_date = DATE('now','localtime')";
        }
        return "SELECT used_count FROM user_quota WHERE user_id = #{userId} AND quota_date = CURDATE()";
    }

    public String ensureSystemSettingsRow(ProviderContext context) {
        return (sqlite(context) ? "INSERT OR IGNORE" : "INSERT IGNORE") + """
                 INTO system_settings
                    (id, initialized, deploy_mode, registration_mode, allowed_email_domains, default_daily_quota)
                VALUES (1, 0, 'local', 'open', 'jlu.edu.cn', 20)
                """;
    }

    public String upsertSystemSettings(ProviderContext context) {
        if (sqlite(context)) {
            return """
                    INSERT INTO system_settings
                        (id, initialized, deploy_mode, registration_mode, allowed_email_domains, default_daily_quota,
                         email_verify_enabled)
                    VALUES (1, #{initialized}, #{deployMode}, #{registrationMode}, #{allowedEmailDomains},
                            #{defaultDailyQuota}, #{emailVerifyEnabled})
                    ON CONFLICT(id) DO UPDATE SET
                        initialized = excluded.initialized,
                        deploy_mode = excluded.deploy_mode,
                        registration_mode = excluded.registration_mode,
                        allowed_email_domains = excluded.allowed_email_domains,
                        default_daily_quota = excluded.default_daily_quota,
                        email_verify_enabled = excluded.email_verify_enabled,
                        updated_at = CURRENT_TIMESTAMP
                    """;
        }
        return """
                INSERT INTO system_settings
                    (id, initialized, deploy_mode, registration_mode, allowed_email_domains, default_daily_quota,
                     email_verify_enabled)
                VALUES (1, #{initialized}, #{deployMode}, #{registrationMode}, #{allowedEmailDomains},
                        #{defaultDailyQuota}, #{emailVerifyEnabled})
                ON DUPLICATE KEY UPDATE
                    initialized = VALUES(initialized),
                    deploy_mode = VALUES(deploy_mode),
                    registration_mode = VALUES(registration_mode),
                    allowed_email_domains = VALUES(allowed_email_domains),
                    default_daily_quota = VALUES(default_daily_quota),
                    email_verify_enabled = VALUES(email_verify_enabled),
                    updated_at = CURRENT_TIMESTAMP
                """;
    }

    public String upsertSystemModelSlot(ProviderContext context) {
        if (sqlite(context)) {
            return """
                    INSERT INTO system_model_config (capability, base_url, model, api_key_cipher)
                    VALUES (#{capability}, #{baseUrl}, #{model}, #{cipher})
                    ON CONFLICT(capability) DO UPDATE SET
                        base_url = excluded.base_url,
                        model = excluded.model,
                        api_key_cipher = excluded.api_key_cipher,
                        updated_at = CURRENT_TIMESTAMP
                    """;
        }
        return """
                INSERT INTO system_model_config (capability, base_url, model, api_key_cipher)
                VALUES (#{capability}, #{baseUrl}, #{model}, #{cipher})
                ON DUPLICATE KEY UPDATE
                    base_url = #{baseUrl},
                    model = #{model},
                    api_key_cipher = #{cipher},
                    updated_at = CURRENT_TIMESTAMP
                """;
    }

    public String upsertUserLlmSlot(ProviderContext context) {
        if (sqlite(context)) {
            return """
                    INSERT INTO user_llm_config (user_id, capability, base_url, model, api_key_cipher)
                    VALUES (#{userId}, #{capability}, #{baseUrl}, #{model}, #{cipher})
                    ON CONFLICT(user_id, capability) DO UPDATE SET
                        base_url = excluded.base_url,
                        model = excluded.model,
                        api_key_cipher = excluded.api_key_cipher,
                        updated_at = CURRENT_TIMESTAMP
                    """;
        }
        return """
                INSERT INTO user_llm_config (user_id, capability, base_url, model, api_key_cipher)
                VALUES (#{userId}, #{capability}, #{baseUrl}, #{model}, #{cipher})
                ON DUPLICATE KEY UPDATE
                    base_url = #{baseUrl},
                    model = #{model},
                    api_key_cipher = #{cipher},
                    updated_at = CURRENT_TIMESTAMP
                """;
    }

    public String upsertIlearnSession(ProviderContext context) {
        if (sqlite(context)) {
            return """
                    INSERT INTO ilearn_session (user_id, student_name, student_no, school_name, cookies_cipher)
                    VALUES (#{userId}, #{studentName}, #{studentNo}, #{schoolName}, #{cookiesCipher})
                    ON CONFLICT(user_id) DO UPDATE SET
                        student_name = excluded.student_name,
                        student_no = excluded.student_no,
                        school_name = excluded.school_name,
                        cookies_cipher = excluded.cookies_cipher,
                        updated_at = CURRENT_TIMESTAMP
                    """;
        }
        return """
                INSERT INTO ilearn_session (user_id, student_name, student_no, school_name, cookies_cipher)
                VALUES (#{userId}, #{studentName}, #{studentNo}, #{schoolName}, #{cookiesCipher})
                ON DUPLICATE KEY UPDATE
                    student_name = #{studentName},
                    student_no = #{studentNo},
                    school_name = #{schoolName},
                    cookies_cipher = #{cookiesCipher},
                    updated_at = CURRENT_TIMESTAMP
                """;
    }

    public String upsertPackPointProgress(ProviderContext context) {
        if (sqlite(context)) {
            return """
                    INSERT INTO pack_point_progress (user_id, run_id, point_id, mastered)
                    VALUES (#{userId}, #{runId}, #{pointId}, #{mastered})
                    ON CONFLICT(user_id, point_id) DO UPDATE SET
                        run_id = excluded.run_id,
                        mastered = excluded.mastered,
                        updated_at = CURRENT_TIMESTAMP
                    """;
        }
        return """
                INSERT INTO pack_point_progress (user_id, run_id, point_id, mastered)
                VALUES (#{userId}, #{runId}, #{pointId}, #{mastered})
                ON DUPLICATE KEY UPDATE
                    run_id = VALUES(run_id),
                    mastered = VALUES(mastered),
                    updated_at = CURRENT_TIMESTAMP
                """;
    }

    public String upsertFlashcardProgress(ProviderContext context) {
        if (sqlite(context)) {
            return """
                    INSERT INTO pack_flashcard_progress (user_id, run_id, card_key, interval_tag, next_review_at)
                    VALUES (#{userId}, #{runId}, #{cardKey}, #{intervalTag}, #{nextReviewAt})
                    ON CONFLICT(user_id, run_id, card_key) DO UPDATE SET
                        interval_tag = excluded.interval_tag,
                        next_review_at = excluded.next_review_at,
                        updated_at = CURRENT_TIMESTAMP
                    """;
        }
        return """
                INSERT INTO pack_flashcard_progress (user_id, run_id, card_key, interval_tag, next_review_at)
                VALUES (#{userId}, #{runId}, #{cardKey}, #{intervalTag}, #{nextReviewAt})
                ON DUPLICATE KEY UPDATE
                    interval_tag = VALUES(interval_tag),
                    next_review_at = VALUES(next_review_at),
                    updated_at = CURRENT_TIMESTAMP
                """;
    }

    public String selectKnowledgeSince(ProviderContext context) {
        if (sqlite(context)) {
            return """
                    WITH recent_answers AS (
                        SELECT attempt.created_at, answer.point_name, answer.correct
                        FROM mock_attempt attempt
                        JOIN mock_attempt_answer answer ON answer.attempt_id = attempt.id
                        WHERE attempt.user_id = #{userId}
                          AND attempt.created_at >= #{cutoff}
                    ), totals AS (
                        SELECT COUNT(*) AS total_answers,
                               COUNT(CASE WHEN correct <> 0 THEN 1 END) AS correct_answers
                        FROM recent_answers
                    ), point_counts AS (
                        SELECT TRIM(point_name) COLLATE BINARY AS point_key, COUNT(*) AS total,
                               COUNT(CASE WHEN correct = 0 THEN 1 END) AS wrong, MAX(created_at) AS last_at
                        FROM recent_answers
                        WHERE point_name IS NOT NULL AND TRIM(point_name) <> ''
                        GROUP BY TRIM(point_name) COLLATE BINARY
                        HAVING wrong > 0
                    ), weak_points AS (
                        SELECT point_key, total, wrong, last_at,
                               CAST(total - wrong AS REAL) / total AS accuracy
                        FROM point_counts
                        ORDER BY accuracy ASC, wrong DESC, point_key ASC
                        LIMIT 10
                    )
                    SELECT totals.total_answers AS totalAnswers, totals.correct_answers AS correctAnswers,
                           weak_points.point_key AS pointName,
                           weak_points.total AS pointTotal, weak_points.wrong AS pointWrong, weak_points.last_at AS lastAt
                    FROM totals
                    LEFT JOIN weak_points ON TRUE
                    ORDER BY weak_points.accuracy ASC, weak_points.wrong DESC, weak_points.point_key ASC
                    """;
        }
        return """
                WITH recent_answers AS (
                    SELECT attempt.created_at, answer.point_name, answer.correct
                    FROM mock_attempt attempt
                    JOIN mock_attempt_answer answer ON answer.attempt_id = attempt.id
                    WHERE attempt.user_id = #{userId}
                      AND attempt.created_at >= #{cutoff}
                ), totals AS (
                    SELECT COUNT(*) AS total_answers,
                           COUNT(CASE WHEN correct <> 0 THEN 1 END) AS correct_answers
                    FROM recent_answers
                ), point_counts AS (
                    SELECT CAST(point_name AS BINARY) AS point_key, COUNT(*) AS total,
                           COUNT(CASE WHEN correct = 0 THEN 1 END) AS wrong, MAX(created_at) AS last_at
                    FROM recent_answers
                    WHERE point_name IS NOT NULL AND point_name REGEXP '[^[:space:]]'
                    GROUP BY CAST(point_name AS BINARY)
                    HAVING wrong > 0
                ), weak_points AS (
                    SELECT point_key, total, wrong, last_at,
                           CAST(total - wrong AS DECIMAL(50, 30)) / total AS accuracy
                    FROM point_counts
                    ORDER BY accuracy ASC, wrong DESC, point_key ASC
                    LIMIT 10
                )
                SELECT totals.total_answers AS totalAnswers, totals.correct_answers AS correctAnswers,
                       CONVERT(weak_points.point_key USING utf8mb4) AS pointName,
                       weak_points.total AS pointTotal, weak_points.wrong AS pointWrong, weak_points.last_at AS lastAt
                FROM totals
                LEFT JOIN weak_points ON TRUE
                ORDER BY weak_points.accuracy ASC, weak_points.wrong DESC, weak_points.point_key ASC
                """;
    }

    public String selectKnowledgeByRunSince(ProviderContext context) {
        if (sqlite(context)) {
            return """
                    WITH recent_answers AS (
                        SELECT attempt.created_at, answer.point_name, answer.correct
                        FROM mock_attempt attempt
                        JOIN mock_attempt_answer answer ON answer.attempt_id = attempt.id
                        WHERE attempt.user_id = #{userId}
                          AND attempt.run_id = #{runId}
                          AND attempt.created_at >= #{cutoff}
                    ), totals AS (
                        SELECT COUNT(*) AS total_answers,
                               COUNT(CASE WHEN correct <> 0 THEN 1 END) AS correct_answers
                        FROM recent_answers
                    ), point_counts AS (
                        SELECT TRIM(point_name) COLLATE BINARY AS point_key, COUNT(*) AS total,
                               COUNT(CASE WHEN correct = 0 THEN 1 END) AS wrong, MAX(created_at) AS last_at
                        FROM recent_answers
                        WHERE point_name IS NOT NULL AND TRIM(point_name) <> ''
                        GROUP BY TRIM(point_name) COLLATE BINARY
                        HAVING wrong > 0
                    ), weak_points AS (
                        SELECT point_key, total, wrong, last_at,
                               CAST(total - wrong AS REAL) / total AS accuracy
                        FROM point_counts
                        ORDER BY accuracy ASC, wrong DESC, point_key ASC
                        LIMIT 10
                    )
                    SELECT totals.total_answers AS totalAnswers, totals.correct_answers AS correctAnswers,
                           weak_points.point_key AS pointName,
                           weak_points.total AS pointTotal, weak_points.wrong AS pointWrong, weak_points.last_at AS lastAt
                    FROM totals
                    LEFT JOIN weak_points ON TRUE
                    ORDER BY weak_points.accuracy ASC, weak_points.wrong DESC, weak_points.point_key ASC
                    """;
        }
        return """
                WITH recent_answers AS (
                    SELECT attempt.created_at, answer.point_name, answer.correct
                    FROM mock_attempt attempt
                    JOIN mock_attempt_answer answer ON answer.attempt_id = attempt.id
                    WHERE attempt.user_id = #{userId}
                      AND attempt.run_id = #{runId}
                      AND attempt.created_at >= #{cutoff}
                ), totals AS (
                    SELECT COUNT(*) AS total_answers,
                           COUNT(CASE WHEN correct <> 0 THEN 1 END) AS correct_answers
                    FROM recent_answers
                ), point_counts AS (
                    SELECT CAST(point_name AS BINARY) AS point_key, COUNT(*) AS total,
                           COUNT(CASE WHEN correct = 0 THEN 1 END) AS wrong, MAX(created_at) AS last_at
                    FROM recent_answers
                    WHERE point_name IS NOT NULL AND point_name REGEXP '[^[:space:]]'
                    GROUP BY CAST(point_name AS BINARY)
                    HAVING wrong > 0
                ), weak_points AS (
                    SELECT point_key, total, wrong, last_at,
                           CAST(total - wrong AS DECIMAL(50, 30)) / total AS accuracy
                    FROM point_counts
                    ORDER BY accuracy ASC, wrong DESC, point_key ASC
                    LIMIT 10
                )
                SELECT totals.total_answers AS totalAnswers, totals.correct_answers AS correctAnswers,
                       CONVERT(weak_points.point_key USING utf8mb4) AS pointName,
                       weak_points.total AS pointTotal, weak_points.wrong AS pointWrong, weak_points.last_at AS lastAt
                FROM totals
                LEFT JOIN weak_points ON TRUE
                ORDER BY weak_points.accuracy ASC, weak_points.wrong DESC, weak_points.point_key ASC
                """;
    }

    private static boolean sqlite(ProviderContext context) {
        return context != null && "sqlite".equalsIgnoreCase(context.getDatabaseId());
    }
}
