ALTER TABLE transcripts
    ADD COLUMN model TEXT NULL,
    ADD COLUMN text LONGTEXT NULL,
    ADD COLUMN duration_seconds DOUBLE NULL,
    ADD UNIQUE KEY uq_transcripts_session (session_id);
