package com.sujistudy.mapper;

import com.sujistudy.entity.SystemModelConfig;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface SystemModelConfigMapper {

    String SLOT_COLUMNS = "capability, base_url AS baseUrl, model, "
            + "api_key_cipher AS apiKeyCipher, updated_at AS updatedAt";

    @Select("SELECT " + SLOT_COLUMNS + " FROM system_model_config WHERE capability = #{capability}")
    SystemModelConfig findByCapability(@Param("capability") String capability);

    @Select("SELECT " + SLOT_COLUMNS + " FROM system_model_config")
    List<SystemModelConfig> listAll();

    @InsertProvider(type = DialectSqlProvider.class, method = "upsertSystemModelSlot")
    int upsertSlot(@Param("capability") String capability, @Param("baseUrl") String baseUrl,
                   @Param("model") String model, @Param("cipher") String cipher);

    @Select("SELECT capability FROM system_model_config WHERE capability = #{capability} FOR UPDATE")
    String lockSlot(@Param("capability") String capability);

    @Update("""
            UPDATE system_model_config
            SET base_url = #{baseUrl}, model = #{model}, updated_at = CURRENT_TIMESTAMP
            WHERE capability = #{capability}
            """)
    void updateSlotEndpoint(@Param("capability") String capability,
                            @Param("baseUrl") String baseUrl, @Param("model") String model);

    @Delete("DELETE FROM system_model_config WHERE capability = #{capability}")
    int deleteSlot(@Param("capability") String capability);
}
