ALTER TABLE processing_jobs
    ADD COLUMN session_id BINARY(16) NULL,
    ADD INDEX idx_processing_jobs_session_type_status (session_id, type, status);
