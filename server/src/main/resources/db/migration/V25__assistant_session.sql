CREATE TABLE assistant_session (
    id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    title VARCHAR(120) NOT NULL,
    message_count INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_assistant_session_user_run_updated (user_id, run_id, updated_at)
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE assistant_message (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    session_id VARCHAR(36) NOT NULL,
    role VARCHAR(16) NOT NULL,
    content MEDIUMTEXT NOT NULL,
    citations_json MEDIUMTEXT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_assistant_message_session_id (session_id, id),
    CONSTRAINT fk_assistant_message_session FOREIGN KEY (session_id) REFERENCES assistant_session(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4;
