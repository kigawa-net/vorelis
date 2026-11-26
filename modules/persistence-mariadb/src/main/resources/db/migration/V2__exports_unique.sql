ALTER TABLE recording_exports
    MODIFY object_key VARCHAR(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_nopad_bin NOT NULL,
    ADD CONSTRAINT uq_recording_exports_session_format_key UNIQUE (session_id, format, object_key);
