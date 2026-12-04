package com.sujistudy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sujistudy.entity.IlearnSession;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

public interface IlearnSessionMapper extends BaseMapper<IlearnSession> {

    @Insert("""
            INSERT INTO ilearn_session (user_id, student_name, student_no, school_name, cookies_cipher)
            VALUES (#{userId}, #{studentName}, #{studentNo}, #{schoolName}, #{cookiesCipher})
            ON DUPLICATE KEY UPDATE
                student_name = #{studentName},
                student_no = #{studentNo},
                school_name = #{schoolName},
                cookies_cipher = #{cookiesCipher},
                updated_at = CURRENT_TIMESTAMP
            """)
    int upsert(@Param("userId") Long userId,
               @Param("studentName") String studentName,
               @Param("studentNo") String studentNo,
               @Param("schoolName") String schoolName,
               @Param("cookiesCipher") String cookiesCipher);
}
