ALTER TABLE material
    ADD COLUMN preprocess_stage VARCHAR(32) NULL,
    ADD COLUMN preprocess_error VARCHAR(500) NULL;
