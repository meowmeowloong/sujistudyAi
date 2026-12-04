package com.sujistudy.mapper;

import com.sujistudy.entity.UserLlmConfig;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface UserLlmConfigMapper {

    String SLOT_COLUMNS = "user_id AS userId, capability, base_url AS baseUrl, model, "
            + "api_key_cipher AS apiKeyCipher, updated_at AS updatedAt";

    @Select("SELECT " + SLOT_COLUMNS + " FROM user_llm_config WHERE user_id = #{userId} AND capability = #{capability}")
    UserLlmConfig findByUserAndCapability(@Param("userId") Long userId, @Param("capability") String capability);

    @Select("SELECT " + SLOT_COLUMNS + " FROM user_llm_config WHERE user_id = #{userId}")
    List<UserLlmConfig> listByUser(@Param("userId") Long userId);

    @Insert("""
            INSERT INTO user_llm_config (user_id, capability, base_url, model, api_key_cipher)
            VALUES (#{userId}, #{capability}, #{baseUrl}, #{model}, #{cipher})
            ON DUPLICATE KEY UPDATE base_url = #{baseUrl}, model = #{model}, api_key_cipher = #{cipher}
            """)
    int upsertSlot(@Param("userId") Long userId, @Param("capability") String capability, @Param("baseUrl") String baseUrl,
                   @Param("model") String model, @Param("cipher") String cipher);

    @Select("SELECT user_id FROM user_llm_config WHERE user_id = #{userId} AND capability = #{capability} FOR UPDATE")
    Long lockSlot(@Param("userId") Long userId, @Param("capability") String capability);

    @Update("""
            UPDATE user_llm_config SET base_url = #{baseUrl}, model = #{model}
            WHERE user_id = #{userId} AND capability = #{capability}
            """)
    void updateSlotEndpoint(@Param("userId") Long userId, @Param("capability") String capability,
                            @Param("baseUrl") String baseUrl, @Param("model") String model);

    @Delete("DELETE FROM user_llm_config WHERE user_id = #{userId} AND capability = #{capability}")
    int deleteSlot(@Param("userId") Long userId, @Param("capability") String capability);
}
