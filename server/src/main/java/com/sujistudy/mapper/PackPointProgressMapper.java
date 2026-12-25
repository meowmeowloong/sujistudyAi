package com.sujistudy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sujistudy.entity.PackPointProgress;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface PackPointProgressMapper extends BaseMapper<PackPointProgress> {

    @InsertProvider(type = DialectSqlProvider.class, method = "upsertPackPointProgress")
    int upsert(@Param("userId") Long userId, @Param("runId") String runId, @Param("pointId") Long pointId,
               @Param("mastered") int mastered);

    @Select("SELECT point_id FROM pack_point_progress WHERE user_id = #{userId} AND run_id = #{runId} "
            + "AND mastered = 1 ORDER BY point_id ASC")
    List<Long> listMasteredPointIds(@Param("userId") Long userId, @Param("runId") String runId);
}
