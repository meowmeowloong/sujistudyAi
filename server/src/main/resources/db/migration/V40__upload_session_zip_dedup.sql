ALTER TABLE upload_session
    ADD INDEX idx_upload_session_zip_dedup (status, file_hash, file_size);
