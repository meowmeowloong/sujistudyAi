CREATE TABLE mock_paper (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id VARCHAR(64) NOT NULL,
  description VARCHAR(1000) NULL,
  variant VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_mock_paper_run (run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE mock_question (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  paper_id BIGINT NOT NULL,
  question_no INT NOT NULL,
  question_type VARCHAR(32) NOT NULL,
  stem TEXT NOT NULL,
  options_json TEXT NULL,
  answer TEXT NULL,
  steps TEXT NULL,
  source_json TEXT NULL,
  KEY idx_mock_question_paper (paper_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
