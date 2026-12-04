CREATE TABLE `question` (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    material_id BIGINT NOT NULL,
    question_no VARCHAR(32) NOT NULL,
    question_type VARCHAR(16) NULL,
    section VARCHAR(128) NULL,
    stem MEDIUMTEXT NOT NULL,
    options_json JSON NULL,
    answer VARCHAR(512) NULL,
    image_refs_json JSON NULL,
    page_no INT NULL,
    slide_no INT NULL,
    block_index INT NOT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_question_material (material_id)
) DEFAULT CHARACTER SET utf8mb4;
