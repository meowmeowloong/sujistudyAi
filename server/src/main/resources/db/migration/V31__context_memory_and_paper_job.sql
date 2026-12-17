ALTER TABLE assistant_session
    ADD COLUMN session_summary TEXT NULL,
    ADD COLUMN summary_up_to_msg_id BIGINT NULL;

CREATE TABLE user_study_preference (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    pref_key VARCHAR(64) NOT NULL,
    pref_value VARCHAR(1000) NOT NULL,
    confirmed TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_user_study_preference_user_key (user_id, pref_key)
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE paper_generation_job (
    job_id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    stage VARCHAR(24) NOT NULL,
    percent INT NOT NULL DEFAULT 0,
    estimated_ms BIGINT NOT NULL,
    error_message TEXT NULL,
    result_json LONGTEXT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at DATETIME NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_paper_generation_job_user_run (user_id, run_id, updated_at)
) DEFAULT CHARACTER SET utf8mb4;
