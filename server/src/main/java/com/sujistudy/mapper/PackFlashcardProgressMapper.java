package com.sujistudy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sujistudy.entity.PackFlashcardProgress;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface PackFlashcardProgressMapper extends BaseMapper<PackFlashcardProgress> {

    @InsertProvider(type = DialectSqlProvider.class, method = "upsertFlashcardProgress")
    int upsert(@Param("userId") Long userId, @Param("runId") String runId, @Param("cardKey") String cardKey,
               @Param("intervalTag") String intervalTag, @Param("nextReviewAt") LocalDateTime nextReviewAt);

    @Select("SELECT card_key, interval_tag, next_review_at, updated_at FROM pack_flashcard_progress "
            + "WHERE user_id = #{userId} AND run_id = #{runId} "
            + "ORDER BY next_review_at ASC, card_key ASC")
    List<PackFlashcardProgress> listByRun(@Param("userId") Long userId, @Param("runId") String runId);
}
