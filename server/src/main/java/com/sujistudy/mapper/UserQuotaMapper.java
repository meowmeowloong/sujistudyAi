package com.sujistudy.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;

public interface UserQuotaMapper {

    @Select("SELECT CURDATE()")
    LocalDate today();

    @Insert("""
            INSERT INTO user_quota (user_id, quota_date) VALUES (#{userId}, #{date})
            ON DUPLICATE KEY UPDATE used_count = used_count
            """)
    void ensureDate(@Param("userId") Long userId, @Param("date") LocalDate date);

    @Update("""
            UPDATE user_quota SET used_count = used_count + 1
            WHERE user_id = #{userId} AND quota_date = #{date} AND used_count < #{limit}
            """)
    int increment(@Param("userId") Long userId, @Param("date") LocalDate date, @Param("limit") int limit);

    @Select("SELECT used_count FROM user_quota WHERE user_id = #{userId} AND quota_date = #{date}")
    Integer usedOn(@Param("userId") Long userId, @Param("date") LocalDate date);

    @Select("SELECT used_count FROM user_quota WHERE user_id = #{userId} AND quota_date = CURDATE()")
    Integer usedToday(@Param("userId") Long userId);

    @Delete("DELETE FROM user_quota WHERE user_id = #{userId} AND quota_date = #{date}")
    int deleteToday(@Param("userId") Long userId, @Param("date") LocalDate date);
}
