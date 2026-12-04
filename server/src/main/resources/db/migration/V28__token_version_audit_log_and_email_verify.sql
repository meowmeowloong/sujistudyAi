ALTER TABLE `user`
    ADD COLUMN token_version INT NOT NULL DEFAULT 1 AFTER daily_quota_override;

CREATE TABLE admin_audit_log (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    admin_user_id BIGINT NULL,
    admin_username VARCHAR(64) NOT NULL,
    action VARCHAR(64) NOT NULL,
    target_type VARCHAR(32) NOT NULL,
    target_id VARCHAR(64) NULL,
    summary VARCHAR(512) NOT NULL,
    client_ip VARCHAR(64) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_admin_audit_created_at (created_at),
    INDEX idx_admin_audit_action_created_at (action, created_at)
) DEFAULT CHARACTER SET utf8mb4;

ALTER TABLE system_settings
    ADD COLUMN email_verify_enabled TINYINT(1) NOT NULL DEFAULT 0 AFTER default_daily_quota;
