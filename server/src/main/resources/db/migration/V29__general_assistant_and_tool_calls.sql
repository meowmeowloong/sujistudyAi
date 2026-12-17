ALTER TABLE assistant_session
    MODIFY COLUMN run_id VARCHAR(64) NULL,
    ADD INDEX idx_assistant_session_user_updated (user_id, updated_at, id);

ALTER TABLE assistant_message
    ADD COLUMN tools_json MEDIUMTEXT NULL;
