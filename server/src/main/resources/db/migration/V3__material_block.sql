CREATE TABLE material_block (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    material_id BIGINT NOT NULL,
    block_type VARCHAR(16) NOT NULL,
    page_no INT NULL,
    slide_no INT NULL,
    block_index INT NOT NULL,
    text MEDIUMTEXT NOT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    CHECK (block_type IN ('TITLE', 'PARAGRAPH', 'LIST', 'IMAGE')),
    INDEX idx_material_block_material (material_id)
) DEFAULT CHARACTER SET utf8mb4;
