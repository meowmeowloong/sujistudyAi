package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("system_settings")
public class SystemSettings {

    @TableId
    private Integer id;
    private boolean initialized;
    @TableField("deploy_mode")
    private String deployMode;
    @TableField("registration_mode")
    private String registrationMode;
    @TableField("allowed_email_domains")
    private String allowedEmailDomains;
    @TableField("default_daily_quota")
    private int defaultDailyQuota;
    @TableField("email_verify_enabled")
    private boolean emailVerifyEnabled;
    @TableField("updated_at")
    private LocalDateTime updatedAt;

    public Integer getId() {
        return id;
    }

    public void setId(Integer id) {
        this.id = id;
    }

    public boolean isInitialized() {
        return initialized;
    }

    public void setInitialized(boolean initialized) {
        this.initialized = initialized;
    }

    public String getDeployMode() {
        return deployMode;
    }

    public void setDeployMode(String deployMode) {
        this.deployMode = deployMode;
    }

    public String getRegistrationMode() {
        return registrationMode;
    }

    public void setRegistrationMode(String registrationMode) {
        this.registrationMode = registrationMode;
    }

    public String getAllowedEmailDomains() {
        return allowedEmailDomains;
    }

    public void setAllowedEmailDomains(String allowedEmailDomains) {
        this.allowedEmailDomains = allowedEmailDomains;
    }

    public int getDefaultDailyQuota() {
        return defaultDailyQuota;
    }

    public void setDefaultDailyQuota(int defaultDailyQuota) {
        this.defaultDailyQuota = defaultDailyQuota;
    }

    public boolean isEmailVerifyEnabled() {
        return emailVerifyEnabled;
    }

    public void setEmailVerifyEnabled(boolean emailVerifyEnabled) {
        this.emailVerifyEnabled = emailVerifyEnabled;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
