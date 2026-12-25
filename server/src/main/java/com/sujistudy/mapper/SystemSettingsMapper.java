package com.sujistudy.mapper;

import com.sujistudy.entity.SystemSettings;
import org.apache.ibatis.annotations.InsertProvider;
import org.apache.ibatis.annotations.Select;

public interface SystemSettingsMapper {

    String COLUMNS = "id, initialized, deploy_mode AS deployMode, registration_mode AS registrationMode, "
            + "allowed_email_domains AS allowedEmailDomains, default_daily_quota AS defaultDailyQuota, "
            + "email_verify_enabled AS emailVerifyEnabled, updated_at AS updatedAt";

    @Select("SELECT " + COLUMNS + " FROM system_settings WHERE id = 1")
    SystemSettings find();

    @InsertProvider(type = DialectSqlProvider.class, method = "ensureSystemSettingsRow")
    int ensureRow();

    @Select("SELECT " + COLUMNS + " FROM system_settings WHERE id = 1 FOR UPDATE")
    SystemSettings lockRow();

    @InsertProvider(type = DialectSqlProvider.class, method = "upsertSystemSettings")
    int upsert(SystemSettings settings);
}
