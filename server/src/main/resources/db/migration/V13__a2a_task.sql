CREATE TABLE a2a_task (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_id VARCHAR(64) NOT NULL,
    context_id VARCHAR(64) NOT NULL,
    skill VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NULL,
    state VARCHAR(32) NOT NULL,
    request_json MEDIUMTEXT NOT NULL,
    error_message VARCHAR(1000) NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    finished_at DATETIME NULL,
    UNIQUE KEY uk_a2a_task_task_id (task_id),
    INDEX idx_a2a_task_context (context_id),
    INDEX idx_a2a_task_state (state)
) DEFAULT CHARACTER SET utf8mb4;
