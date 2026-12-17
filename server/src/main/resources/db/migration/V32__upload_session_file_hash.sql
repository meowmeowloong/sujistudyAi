ALTER TABLE upload_session
    ADD COLUMN file_hash VARCHAR(128) NULL,
    ADD COLUMN file_size BIGINT NULL;
