package com.sujistudy.mapper;

import com.sujistudy.entity.SystemSettings;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;

public interface SystemSettingsMapper {

    String COLUMNS = "id, initialized, deploy_mode AS deployMode, registration_mode AS registrationMode, "
            + "allowed_email_domains AS allowedEmailDomains, default_daily_quota AS defaultDailyQuota, "
            + "email_verify_enabled AS emailVerifyEnabled, updated_at AS updatedAt";

    @Select("SELECT " + COLUMNS + " FROM system_settings WHERE id = 1")
    SystemSettings find();

    @Insert("""
            INSERT IGNORE INTO system_settings
                (id, initialized, deploy_mode, registration_mode, allowed_email_domains, default_daily_quota)
            VALUES (1, 0, 'local', 'open', 'jlu.edu.cn', 20)
            """)
    int ensureRow();

    @Select("SELECT " + COLUMNS + " FROM system_settings WHERE id = 1 FOR UPDATE")
    SystemSettings lockRow();

    @Insert("""
            INSERT INTO system_settings
                (id, initialized, deploy_mode, registration_mode, allowed_email_domains, default_daily_quota,
                 email_verify_enabled)
            VALUES (1, #{initialized}, #{deployMode}, #{registrationMode}, #{allowedEmailDomains},
                    #{defaultDailyQuota}, #{emailVerifyEnabled})
            ON DUPLICATE KEY UPDATE
                initialized = VALUES(initialized),
                deploy_mode = VALUES(deploy_mode),
                registration_mode = VALUES(registration_mode),
                allowed_email_domains = VALUES(allowed_email_domains),
                default_daily_quota = VALUES(default_daily_quota),
                email_verify_enabled = VALUES(email_verify_enabled)
            """)
    int upsert(SystemSettings settings);
}
