package com.sujistudy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.User;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface UserMapper extends BaseMapper<User> {

    String USER_COLUMNS = "id, username, email, password_hash AS passwordHash, role, status, "
            + "daily_quota_override AS dailyQuotaOverride, token_version AS tokenVersion, created_at AS createdAt";

    default User selectByUsername(String username) {
        return selectOne(Wrappers.<User>lambdaQuery().eq(User::getUsername, username));
    }

    default User selectByEmail(String email) {
        return selectOne(Wrappers.<User>lambdaQuery().eq(User::getEmail, email));
    }

    @Select("SELECT id FROM `user` WHERE id = #{id} FOR UPDATE")
    Long lockById(@Param("id") Long id);

    @Select("SELECT id FROM `user` WHERE id = #{id}")
    Long selectIdById(@Param("id") Long id);

    @Select("""
            <script>
            SELECT id, username, email, password_hash AS passwordHash, role, status,
                   daily_quota_override AS dailyQuotaOverride, token_version AS tokenVersion, created_at AS createdAt
            FROM `user`
            <where>
              <if test="keyword != null and keyword != ''">
                <bind name="pattern" value="'%' + keyword + '%'"/>
                (username LIKE #{pattern} ESCAPE '!'
                 OR email LIKE #{pattern} ESCAPE '!')
              </if>
            </where>
            ORDER BY id ASC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<User> searchPage(@Param("keyword") String keyword, @Param("offset") int offset, @Param("limit") int limit);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM `user`
            <where>
              <if test="keyword != null and keyword != ''">
                <bind name="pattern" value="'%' + keyword + '%'"/>
                (username LIKE #{pattern} ESCAPE '!'
                 OR email LIKE #{pattern} ESCAPE '!')
              </if>
            </where>
            </script>
            """)
    long countByKeyword(@Param("keyword") String keyword);

    @Select("SELECT COUNT(*) FROM `user` WHERE role = 'ADMIN' AND status = 'ACTIVE'")
    long countActiveAdmins();

    @Update("UPDATE `user` SET password_hash = #{passwordHash}, token_version = token_version + 1 WHERE id = #{id}")
    int updatePasswordHash(@Param("id") Long id, @Param("passwordHash") String passwordHash);

    @Update("UPDATE `user` SET token_version = token_version + 1 WHERE id = #{id}")
    int incrementTokenVersion(@Param("id") Long id);

    @Update("""
            <script>
            UPDATE `user`
            <set>
              <if test="status != null">status = #{status},</if>
              <if test="role != null">role = #{role},</if>
              <if test="clearQuotaOverride">daily_quota_override = NULL,</if>
              <if test="!clearQuotaOverride and dailyQuotaOverride != null">daily_quota_override = #{dailyQuotaOverride},</if>
            </set>
            WHERE id = #{id}
            </script>
            """)
    int updateAdminFields(@Param("id") Long id,
                          @Param("status") String status,
                          @Param("role") String role,
                          @Param("dailyQuotaOverride") Integer dailyQuotaOverride,
                          @Param("clearQuotaOverride") boolean clearQuotaOverride);
}
