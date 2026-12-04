CREATE TABLE point_supplement (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    point_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    mode VARCHAR(20) NOT NULL,
    content MEDIUMTEXT NOT NULL,
    sources_json JSON NOT NULL,
    model VARCHAR(255) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_point_supplement_run (run_id),
    CONSTRAINT chk_point_supplement_mode CHECK (mode IN ('MODEL_KNOWLEDGE', 'WEB_SEARCH')),
    CONSTRAINT fk_point_supplement_point FOREIGN KEY (point_id) REFERENCES pack_point (id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4;
