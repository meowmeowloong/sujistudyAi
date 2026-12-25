CREATE TABLE video_emphasis (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    material_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    error VARCHAR(500) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_video_emphasis_material (material_id),
    CONSTRAINT chk_video_emphasis_status CHECK (status IN ('GENERATING', 'READY', 'FAILED')),
    CONSTRAINT fk_video_emphasis_material FOREIGN KEY (material_id) REFERENCES material (id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE video_emphasis_item (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    emphasis_id BIGINT NOT NULL,
    seq INT NOT NULL,
    category VARCHAR(16) NOT NULL,
    summary TEXT NOT NULL,
    quote_text TEXT NOT NULL,
    matched_keywords VARCHAR(512) NOT NULL DEFAULT '',
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    segment_ids TEXT NOT NULL,
    UNIQUE KEY uk_video_emphasis_item_seq (emphasis_id, seq),
    INDEX idx_video_emphasis_item_category (emphasis_id, category),
    CONSTRAINT chk_video_emphasis_item_category CHECK (category IN ('MUST_TEST', 'TRAP', 'SCOPE', 'HOMEWORK')),
    CONSTRAINT fk_video_emphasis_item_emphasis FOREIGN KEY (emphasis_id) REFERENCES video_emphasis (id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE pack_emphasis (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    pack_id BIGINT NOT NULL,
    material_id BIGINT NOT NULL,
    point_id BIGINT NULL,
    category VARCHAR(16) NOT NULL,
    summary TEXT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    order_index INT NOT NULL,
    INDEX idx_pack_emphasis_pack (pack_id),
    INDEX idx_pack_emphasis_material (material_id),
    INDEX idx_pack_emphasis_point (point_id),
    CONSTRAINT fk_pack_emphasis_pack FOREIGN KEY (pack_id) REFERENCES pack (id) ON DELETE CASCADE,
    CONSTRAINT fk_pack_emphasis_material FOREIGN KEY (material_id) REFERENCES material (id) ON DELETE CASCADE,
    CONSTRAINT fk_pack_emphasis_point FOREIGN KEY (point_id) REFERENCES pack_point (id) ON DELETE SET NULL
) DEFAULT CHARACTER SET utf8mb4;
