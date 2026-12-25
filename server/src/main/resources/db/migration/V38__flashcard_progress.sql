CREATE TABLE pack_flashcard_progress (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    card_key VARCHAR(96) NOT NULL,
    interval_tag VARCHAR(16) NOT NULL,
    next_review_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT uk_pack_flashcard_user_key UNIQUE (user_id, run_id, card_key),
    INDEX idx_pack_flashcard_user_run (user_id, run_id)
);
