ALTER TABLE assistant_session ADD COLUMN parent_session_id VARCHAR(64) NULL, ADD COLUMN branch_up_to_msg_id BIGINT NULL, ADD INDEX idx_assistant_session_parent (parent_session_id);
