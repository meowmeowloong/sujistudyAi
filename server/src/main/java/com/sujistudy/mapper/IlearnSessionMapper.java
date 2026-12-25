package com.sujistudy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sujistudy.entity.IlearnSession;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Param;

public interface IlearnSessionMapper extends BaseMapper<IlearnSession> {

    @InsertProvider(type = DialectSqlProvider.class, method = "upsertIlearnSession")
    int upsert(@Param("userId") Long userId,
               @Param("studentName") String studentName,
               @Param("studentNo") String studentNo,
               @Param("schoolName") String schoolName,
               @Param("cookiesCipher") String cookiesCipher);
}
