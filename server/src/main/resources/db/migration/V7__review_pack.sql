CREATE TABLE pack (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL UNIQUE,
    title VARCHAR(200) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'RUNNING',
    structure_json MEDIUMTEXT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE pack_point (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    pack_id BIGINT NOT NULL,
    section VARCHAR(200) NULL,
    point_name VARCHAR(400) NOT NULL,
    conclusion MEDIUMTEXT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DONE',
    order_index INT NOT NULL,
    INDEX idx_pack_point_pack (pack_id)
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE pack_evidence (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    point_id BIGINT NOT NULL,
    ev_type VARCHAR(32) NOT NULL,
    locator_json VARCHAR(512) NULL,
    snippet VARCHAR(1024) NULL,
    INDEX idx_pack_evidence_point (point_id)
) DEFAULT CHARACTER SET utf8mb4;
