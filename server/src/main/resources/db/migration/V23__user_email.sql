ALTER TABLE `user`
    ADD COLUMN email VARCHAR(255) NULL,
    ADD UNIQUE INDEX uk_user_email (email);
