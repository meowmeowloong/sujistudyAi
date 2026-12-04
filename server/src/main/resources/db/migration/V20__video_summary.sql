CREATE TABLE video_summary (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    material_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    error VARCHAR(500) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_video_summary_material (material_id),
    CONSTRAINT chk_video_summary_status CHECK (status IN ('GENERATING', 'READY', 'FAILED')),
    CONSTRAINT fk_video_summary_material FOREIGN KEY (material_id) REFERENCES material (id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE video_summary_sentence (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    summary_id BIGINT NOT NULL,
    seq INT NOT NULL,
    text MEDIUMTEXT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    segment_ids TEXT NOT NULL,
    UNIQUE KEY uk_video_summary_sentence_seq (summary_id, seq),
    CONSTRAINT fk_video_summary_sentence_summary FOREIGN KEY (summary_id) REFERENCES video_summary (id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4;
