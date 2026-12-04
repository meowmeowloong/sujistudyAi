ALTER TABLE user_llm_config
    ADD COLUMN capability VARCHAR(16) NOT NULL DEFAULT 'CHAT' AFTER user_id,
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (user_id, capability);
