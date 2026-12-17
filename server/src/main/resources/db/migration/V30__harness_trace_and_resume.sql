ALTER TABLE agent_run
    ADD COLUMN model_name VARCHAR(128) NULL,
    ADD COLUMN fallback_used TINYINT(1) NOT NULL DEFAULT 0,
    ADD COLUMN prompt_snippet TEXT NULL,
    ADD COLUMN error_type VARCHAR(32) NULL,
    ADD COLUMN state_snapshot_json LONGTEXT NULL;
