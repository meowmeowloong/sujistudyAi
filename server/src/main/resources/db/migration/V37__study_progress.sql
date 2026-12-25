CREATE TABLE pack_point_progress (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    point_id BIGINT NOT NULL,
    mastered TINYINT(1) NOT NULL DEFAULT 1,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT uk_pack_point_progress_user_point UNIQUE (user_id, point_id),
    INDEX idx_pack_point_progress_user_run (user_id, run_id),
    CONSTRAINT fk_pack_point_progress_point FOREIGN KEY (point_id) REFERENCES pack_point (id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4;
