ALTER TABLE `user`
    ADD COLUMN role VARCHAR(16) NOT NULL DEFAULT 'USER';

ALTER TABLE harness_run
    ADD COLUMN user_id BIGINT NULL,
    ADD INDEX idx_harness_run_user (user_id);

CREATE TABLE user_llm_config (
    user_id BIGINT PRIMARY KEY,
    base_url VARCHAR(255) NOT NULL,
    model VARCHAR(128) NOT NULL,
    api_key_cipher VARCHAR(1024) NOT NULL,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE user_quota (
    user_id BIGINT NOT NULL,
    quota_date DATE NOT NULL,
    used_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, quota_date)
) DEFAULT CHARACTER SET utf8mb4;
