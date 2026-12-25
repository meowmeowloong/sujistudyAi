CREATE TABLE IF NOT EXISTS pack_point_progress (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    point_id BIGINT NOT NULL,
    mastered INTEGER NOT NULL DEFAULT 1,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_pack_point_progress_user_point UNIQUE (user_id, point_id),
    CONSTRAINT fk_pack_point_progress_point FOREIGN KEY (point_id) REFERENCES pack_point (id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_pack_point_progress_user_run ON pack_point_progress (user_id, run_id);
