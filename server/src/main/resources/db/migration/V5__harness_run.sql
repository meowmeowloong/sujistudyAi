CREATE TABLE harness_run (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL UNIQUE,
    status VARCHAR(16) NOT NULL,
    material_ids VARCHAR(512) NULL,
    failed_role VARCHAR(32) NULL,
    force_fail_batch TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    finished_at DATETIME NULL
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE agent_run (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    role VARCHAR(32) NOT NULL,
    step_index INT NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempt INT NOT NULL DEFAULT 1,
    input_json MEDIUMTEXT NULL,
    output_json MEDIUMTEXT NULL,
    error_message TEXT NULL,
    token_usage INT NULL,
    started_at DATETIME(3) NULL,
    finished_at DATETIME(3) NULL,
    duration_ms BIGINT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_agent_run_run (run_id),
    INDEX idx_agent_run_role (run_id, role)
) DEFAULT CHARACTER SET utf8mb4;
