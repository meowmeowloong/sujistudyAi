package com.sujistudy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sujistudy.entity.UploadSession;
import com.sujistudy.model.MaterialType;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

public interface UploadSessionMapper extends BaseMapper<UploadSession> {

    @Select("""
            SELECT m.id
            FROM upload_session u
            JOIN material m ON m.id = u.material_id
            WHERE m.user_id = #{userId}
              AND u.status = 'DONE'
              AND u.file_hash LIKE 'zip-sha256:%'
              AND u.file_hash = #{fileHash}
              AND u.file_size = #{fileSize}
              AND m.id <> #{materialId}
            ORDER BY u.id DESC
            LIMIT 1
            """)
    Long findDuplicateMaterial(@Param("userId") Long userId,
                               @Param("fileHash") String fileHash,
                               @Param("fileSize") Long fileSize,
                               @Param("materialId") Long materialId);

    @Update("""
            UPDATE upload_session
            SET done_parts = #{doneParts}
            WHERE upload_id = #{uploadId} AND status = 'INIT'
            """)
    int updateDoneParts(@Param("uploadId") String uploadId, @Param("doneParts") int doneParts);

    @Select("""
            SELECT u.upload_id, u.material_id, m.title, m.material_type, u.total_parts, u.done_parts, u.created_at
            FROM upload_session u
            JOIN material m ON m.id = u.material_id
            WHERE m.user_id = #{userId} AND u.status = 'INIT'
            ORDER BY u.created_at DESC, u.id DESC
            """)
    @ConstructorArgs({
            @Arg(column = "upload_id", javaType = String.class),
            @Arg(column = "material_id", javaType = Long.class),
            @Arg(column = "title", javaType = String.class),
            @Arg(column = "material_type", javaType = MaterialType.class),
            @Arg(column = "total_parts", javaType = int.class),
            @Arg(column = "done_parts", javaType = int.class),
            @Arg(column = "created_at", javaType = LocalDateTime.class)
    })
    List<ActiveSession> selectActiveByUserId(@Param("userId") Long userId);

    record ActiveSession(String uploadId, Long materialId, String materialTitle, MaterialType materialType,
                         int totalParts, int doneParts, LocalDateTime createdAt) {
    }
}
