CREATE TABLE video_frame (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    material_id BIGINT NOT NULL,
    ts_ms BIGINT NOT NULL,
    text MEDIUMTEXT NOT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_video_frame_material (material_id, ts_ms)
) DEFAULT CHARACTER SET utf8mb4;
