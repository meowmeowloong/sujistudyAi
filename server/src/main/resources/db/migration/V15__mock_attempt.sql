CREATE TABLE mock_attempt (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    paper_id BIGINT NOT NULL,
    answer_paper_id BIGINT NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_mock_attempt_run_user (run_id, user_id, id)
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE mock_attempt_answer (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    attempt_id BIGINT NOT NULL,
    question_no INT NOT NULL,
    point_name VARCHAR(255) NULL,
    answer_text TEXT NULL,
    correct TINYINT(1) NOT NULL,
    reasoning TEXT NULL,
    KEY idx_mock_attempt_answer (attempt_id)
) DEFAULT CHARACTER SET utf8mb4;
