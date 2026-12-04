CREATE TABLE pack_quick_ref (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    pack_id BIGINT NOT NULL,
    content TEXT NOT NULL,
    ev_type VARCHAR(32) NOT NULL,
    locator_json VARCHAR(512) NOT NULL,
    order_index INT NOT NULL,
    INDEX idx_pack_quick_ref_pack (pack_id)
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE pack_contrast (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    pack_id BIGINT NOT NULL,
    title VARCHAR(200) NULL,
    left_name VARCHAR(200) NOT NULL,
    left_desc VARCHAR(1024) NULL,
    right_name VARCHAR(200) NOT NULL,
    right_desc VARCHAR(1024) NULL,
    order_index INT NOT NULL,
    INDEX idx_pack_contrast_pack (pack_id)
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE pack_contrast_evidence (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    contrast_id BIGINT NOT NULL,
    side VARCHAR(1) NOT NULL,
    ev_type VARCHAR(32) NOT NULL,
    locator_json VARCHAR(512) NULL,
    snippet VARCHAR(1024) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DONE',
    reason VARCHAR(200) NULL,
    INDEX idx_pack_contrast_evidence_contrast (contrast_id)
) DEFAULT CHARACTER SET utf8mb4;
