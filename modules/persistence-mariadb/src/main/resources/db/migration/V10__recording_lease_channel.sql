-- Leases become per voice channel (one recording per channel) so several channels of a guild can be recorded
-- by different bot processes at once.
ALTER TABLE recording_leases ADD COLUMN channel_id BINARY(16) NULL AFTER guild_id;

-- Existing rows are filled from their session before the column becomes NOT NULL.
UPDATE recording_leases l JOIN recording_sessions s ON s.id = l.session_id SET l.channel_id = s.channel_id;
DELETE FROM recording_leases WHERE channel_id IS NULL;

-- The composite FK (guild_id, session_id) relied on the guild_id unique key; give it its own index first.
ALTER TABLE recording_leases ADD KEY ix_recording_lease_guild_session (guild_id, session_id);

ALTER TABLE recording_leases
    MODIFY channel_id BINARY(16) NOT NULL,
    MODIFY owner VARCHAR(255) COLLATE utf8mb4_nopad_bin NOT NULL,
    DROP INDEX uq_recording_lease_guild,
    ADD UNIQUE KEY uq_recording_lease_channel (channel_id),
    ADD CONSTRAINT fk_recording_lease_channel FOREIGN KEY (channel_id) REFERENCES channels (id);
