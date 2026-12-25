package com.sujistudy.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.SelectProvider;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;

public interface UserQuotaMapper {

    @SelectProvider(type = DialectSqlProvider.class, method = "today")
    LocalDate today();

    @InsertProvider(type = DialectSqlProvider.class, method = "ensureUserQuota")
    void ensureDate(@Param("userId") Long userId, @Param("date") LocalDate date);

    @Update("""
            UPDATE user_quota SET used_count = used_count + 1
            WHERE user_id = #{userId} AND quota_date = #{date} AND used_count < #{limit}
            """)
    int increment(@Param("userId") Long userId, @Param("date") LocalDate date, @Param("limit") int limit);

    @Select("SELECT used_count FROM user_quota WHERE user_id = #{userId} AND quota_date = #{date}")
    Integer usedOn(@Param("userId") Long userId, @Param("date") LocalDate date);

    @SelectProvider(type = DialectSqlProvider.class, method = "usedToday")
    Integer usedToday(@Param("userId") Long userId);

    @Delete("DELETE FROM user_quota WHERE user_id = #{userId} AND quota_date = #{date}")
    int deleteToday(@Param("userId") Long userId, @Param("date") LocalDate date);
}
