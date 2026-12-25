CREATE INDEX IF NOT EXISTS idx_upload_session_zip_dedup
    ON upload_session (status, file_hash, file_size);
