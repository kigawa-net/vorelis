-- A NULL track_id marks a session-level gap (e.g. the bot lost its voice connection); the track cannot be identified.
ALTER TABLE recording_gaps MODIFY track_id BINARY(16) NULL;
ALTER TABLE recording_gaps ADD COLUMN reason VARCHAR(64) NOT NULL DEFAULT 'unknown';
-- The composite (session_id, track_id) foreign key is not enforced when track_id is NULL, so tie session_id itself.
ALTER TABLE recording_gaps ADD CONSTRAINT fk_gap_session FOREIGN KEY (session_id) REFERENCES recording_sessions (id);
