ALTER TABLE pack_point
    ADD COLUMN exam_paper_hits INT NOT NULL DEFAULT 0,
    ADD COLUMN past_exam_hits INT NOT NULL DEFAULT 0,
    ADD COLUMN total_question_hits INT NOT NULL DEFAULT 0,
    ADD COLUMN exam_heat_score DOUBLE NOT NULL DEFAULT 0,
    ADD COLUMN exam_years_json VARCHAR(512) NULL;

CREATE TABLE pack_point_question (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    pack_id BIGINT NOT NULL,
    point_id BIGINT NOT NULL,
    material_id BIGINT NOT NULL,
    question_id BIGINT NOT NULL,
    source_type VARCHAR(32) NOT NULL,
    year_tag VARCHAR(64) NULL,
    is_repeat_stem TINYINT(1) NOT NULL DEFAULT 0,
    match_reason VARCHAR(200) NULL,
    UNIQUE KEY uk_ppq_point_question (point_id, question_id),
    INDEX idx_ppq_pack (pack_id),
    INDEX idx_ppq_point (point_id),
    CONSTRAINT fk_ppq_pack FOREIGN KEY (pack_id) REFERENCES pack (id) ON DELETE CASCADE,
    CONSTRAINT fk_ppq_point FOREIGN KEY (point_id) REFERENCES pack_point (id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4;
