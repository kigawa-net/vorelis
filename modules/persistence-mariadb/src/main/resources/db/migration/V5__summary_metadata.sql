DELETE older
FROM summaries AS older
JOIN summaries AS newer ON newer.transcript_id = older.transcript_id
    AND (newer.created_at > older.created_at OR (newer.created_at = older.created_at AND newer.id > older.id));

ALTER TABLE summaries
    ADD COLUMN model TEXT NULL,
    ADD COLUMN updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    ADD CONSTRAINT uq_summaries_transcript UNIQUE (transcript_id);

UPDATE summaries SET updated_at = created_at;
