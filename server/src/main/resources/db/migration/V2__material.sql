CREATE TABLE material (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NULL,
    title VARCHAR(200) NOT NULL,
    material_type VARCHAR(32) NOT NULL,
    object_key VARCHAR(255) NULL,
    duration_sec INT NULL,
    page_count INT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'CREATED',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_material_type (material_type),
    INDEX idx_material_status (status)
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE upload_session (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    upload_id VARCHAR(64) NOT NULL UNIQUE,
    material_id BIGINT NOT NULL,
    total_parts INT NOT NULL DEFAULT 0,
    done_parts INT NOT NULL DEFAULT 0,
    object_key VARCHAR(255) NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'INIT',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_upload_session_material (material_id)
) DEFAULT CHARACTER SET utf8mb4;
