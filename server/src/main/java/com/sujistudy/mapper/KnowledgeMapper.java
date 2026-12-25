package com.sujistudy.mapper;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface KnowledgeMapper {
    @Select("""
            WITH recent_answers AS (
                SELECT attempt.created_at, answer.point_name, answer.correct
                FROM mock_attempt attempt
                JOIN mock_attempt_answer answer ON answer.attempt_id = attempt.id
                WHERE attempt.user_id = #{userId}
                  AND attempt.created_at >= DATE_SUB(NOW(), INTERVAL 30 DAY)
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
            """)
    @ConstructorArgs({
            @Arg(column = "totalAnswers", javaType = long.class),
            @Arg(column = "correctAnswers", javaType = long.class),
            @Arg(column = "pointName", javaType = String.class),
            @Arg(column = "pointTotal", javaType = Long.class),
            @Arg(column = "pointWrong", javaType = Long.class),
            @Arg(column = "lastAt", javaType = LocalDateTime.class)
    })
    List<KnowledgeRow> selectKnowledge(@Param("userId") Long userId);

    @Select("""
            WITH recent_answers AS (
                SELECT attempt.created_at, answer.point_name, answer.correct
                FROM mock_attempt attempt
                JOIN mock_attempt_answer answer ON answer.attempt_id = attempt.id
                WHERE attempt.user_id = #{userId}
                  AND attempt.run_id = #{runId}
                  AND attempt.created_at >= DATE_SUB(NOW(), INTERVAL 30 DAY)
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
            """)
    @ConstructorArgs({
            @Arg(column = "totalAnswers", javaType = long.class),
            @Arg(column = "correctAnswers", javaType = long.class),
            @Arg(column = "pointName", javaType = String.class),
            @Arg(column = "pointTotal", javaType = Long.class),
            @Arg(column = "pointWrong", javaType = Long.class),
            @Arg(column = "lastAt", javaType = LocalDateTime.class)
    })
    List<KnowledgeRow> selectKnowledgeByRun(@Param("userId") Long userId, @Param("runId") String runId);

    @SelectProvider(type = DialectSqlProvider.class, method = "selectKnowledgeSince")
    @ConstructorArgs({
            @Arg(column = "totalAnswers", javaType = long.class),
            @Arg(column = "correctAnswers", javaType = long.class),
            @Arg(column = "pointName", javaType = String.class),
            @Arg(column = "pointTotal", javaType = Long.class),
            @Arg(column = "pointWrong", javaType = Long.class),
            @Arg(column = "lastAt", javaType = LocalDateTime.class)
    })
    List<KnowledgeRow> selectKnowledgeSince(@Param("userId") Long userId, @Param("cutoff") LocalDateTime cutoff);

    @SelectProvider(type = DialectSqlProvider.class, method = "selectKnowledgeByRunSince")
    @ConstructorArgs({
            @Arg(column = "totalAnswers", javaType = long.class),
            @Arg(column = "correctAnswers", javaType = long.class),
            @Arg(column = "pointName", javaType = String.class),
            @Arg(column = "pointTotal", javaType = Long.class),
            @Arg(column = "pointWrong", javaType = Long.class),
            @Arg(column = "lastAt", javaType = LocalDateTime.class)
    })
    List<KnowledgeRow> selectKnowledgeByRunSince(@Param("userId") Long userId, @Param("runId") String runId,
                                                 @Param("cutoff") LocalDateTime cutoff);

    record KnowledgeRow(long totalAnswers, long correctAnswers, String pointName, Long pointTotal, Long pointWrong,
                        LocalDateTime lastAt) {}
}
