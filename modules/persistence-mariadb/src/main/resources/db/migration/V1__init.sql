SET SESSION time_zone = '+00:00';

CREATE TABLE guilds (
    id BINARY(16) PRIMARY KEY,
    discord_id BIGINT UNSIGNED NOT NULL,
    name VARCHAR(255) NOT NULL,
    UNIQUE KEY uq_guild_discord (discord_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE channels (
    id BINARY(16) PRIMARY KEY,
    guild_id BINARY(16) NOT NULL,
    discord_id BIGINT UNSIGNED NOT NULL,
    name VARCHAR(255) NOT NULL,
    UNIQUE KEY uq_channel_discord (discord_id),
    UNIQUE KEY uq_channel_guild (guild_id, id),
    FOREIGN KEY (guild_id) REFERENCES guilds (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recording_policies (
    id BINARY(16) PRIMARY KEY,
    guild_id BINARY(16) NOT NULL,
    channel_id BINARY(16) NULL,
    settings JSON NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    FOREIGN KEY (guild_id) REFERENCES guilds (id),
    FOREIGN KEY (guild_id, channel_id) REFERENCES channels (guild_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recording_sessions (
    id BINARY(16) PRIMARY KEY,
    guild_id BINARY(16) NOT NULL,
    channel_id BINARY(16) NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'IDLE',
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    started_at DATETIME(3) NULL,
    ended_at DATETIME(3) NULL,
    UNIQUE KEY uq_session_guild (guild_id, id),
    KEY ix_session_guild_started (guild_id, started_at, id),
    FOREIGN KEY (guild_id, channel_id) REFERENCES channels (guild_id, id),
    CHECK (status IN ('IDLE', 'CONNECTING', 'RECORDING', 'RECONNECTING',
                      'FINALIZING', 'PROCESSING', 'COMPLETED', 'FAILED')),
    CHECK (ended_at IS NULL OR (started_at IS NOT NULL AND started_at <= ended_at))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recording_participants (
    id BINARY(16) PRIMARY KEY,
    session_id BINARY(16) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    joined_at DATETIME(3) NOT NULL,
    left_at DATETIME(3) NULL,
    KEY ix_participant_session_user (session_id, user_id, joined_at),
    FOREIGN KEY (session_id) REFERENCES recording_sessions (id),
    CHECK (left_at IS NULL OR joined_at <= left_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recording_consents (
    id BINARY(16) PRIMARY KEY,
    session_id BINARY(16) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    granted BOOLEAN NOT NULL,
    recorded_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    KEY ix_consent_session_user (session_id, user_id, recorded_at),
    FOREIGN KEY (session_id) REFERENCES recording_sessions (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recording_tracks (
    id BINARY(16) PRIMARY KEY,
    session_id BINARY(16) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    ssrc INT UNSIGNED NOT NULL,
    last_seq_no BIGINT NULL,
    UNIQUE KEY uq_track_source (session_id, user_id, ssrc),
    UNIQUE KEY uq_track_session (session_id, id),
    FOREIGN KEY (session_id) REFERENCES recording_sessions (id),
    CHECK (last_seq_no IS NULL OR last_seq_no >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recording_segments (
    id BINARY(16) PRIMARY KEY,
    session_id BINARY(16) NOT NULL,
    track_id BINARY(16) NOT NULL,
    seq_no BIGINT NOT NULL,
    object_key VARCHAR(1024) NOT NULL,
    packet_count BIGINT NOT NULL,
    bytes BIGINT NOT NULL,
    start_millis BIGINT NOT NULL,
    end_millis BIGINT NOT NULL,
    UNIQUE KEY uq_segment_sequence (session_id, track_id, seq_no),
    FOREIGN KEY (session_id, track_id) REFERENCES recording_tracks (session_id, id),
    CHECK (seq_no >= 0 AND packet_count >= 0 AND bytes >= 0),
    CHECK (start_millis >= 0 AND end_millis >= start_millis)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recording_gaps (
    id BINARY(16) PRIMARY KEY,
    session_id BINARY(16) NOT NULL,
    track_id BINARY(16) NOT NULL,
    start_millis BIGINT NOT NULL,
    end_millis BIGINT NOT NULL,
    KEY ix_gap_start (session_id, track_id, start_millis),
    FOREIGN KEY (session_id, track_id) REFERENCES recording_tracks (session_id, id),
    CHECK (start_millis >= 0 AND end_millis > start_millis)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recording_exports (
    id BINARY(16) PRIMARY KEY,
    session_id BINARY(16) NOT NULL,
    track_id BINARY(16) NULL,
    format VARCHAR(32) NOT NULL,
    object_key VARCHAR(1024) NOT NULL,
    bytes BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    FOREIGN KEY (session_id) REFERENCES recording_sessions (id),
    FOREIGN KEY (session_id, track_id) REFERENCES recording_tracks (session_id, id),
    CHECK (bytes >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE processing_jobs (
    id BINARY(16) PRIMARY KEY,
    type VARCHAR(64) NOT NULL,
    payload JSON NOT NULL,
    idempotency_key VARBINARY(512) NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    run_at DATETIME(3) NOT NULL,
    owner VARCHAR(255) COLLATE utf8mb4_nopad_bin NULL,
    lease_until DATETIME(3) NULL,
    attempts INT NOT NULL,
    max_attempts INT NOT NULL,
    last_error TEXT NULL,
    UNIQUE KEY uq_job_idempotency (idempotency_key),
    KEY ix_job_status_run (status, run_at),
    KEY ix_job_claim_order (run_at, id),
    CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED')),
    CHECK (attempts >= 0 AND max_attempts > 0 AND attempts <= max_attempts),
    CHECK ((status = 'RUNNING' AND owner IS NOT NULL AND lease_until IS NOT NULL) OR
           (status <> 'RUNNING' AND owner IS NULL AND lease_until IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE recording_leases (
    id BINARY(16) PRIMARY KEY,
    guild_id BINARY(16) NOT NULL,
    session_id BINARY(16) NOT NULL,
    owner VARCHAR(255) NOT NULL,
    lease_until DATETIME(3) NOT NULL,
    UNIQUE KEY uq_recording_lease_guild (guild_id),
    UNIQUE KEY uq_recording_lease_session (session_id),
    FOREIGN KEY (guild_id, session_id) REFERENCES recording_sessions (guild_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE transcripts (
    id BINARY(16) PRIMARY KEY,
    session_id BINARY(16) NOT NULL,
    language VARCHAR(35) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    FOREIGN KEY (session_id) REFERENCES recording_sessions (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE transcript_segments (
    id BINARY(16) PRIMARY KEY,
    transcript_id BINARY(16) NOT NULL,
    user_id BIGINT UNSIGNED NULL,
    start_millis BIGINT NOT NULL,
    end_millis BIGINT NOT NULL,
    text LONGTEXT NOT NULL,
    KEY ix_transcript_segment_start (transcript_id, start_millis),
    FOREIGN KEY (transcript_id) REFERENCES transcripts (id),
    CHECK (start_millis >= 0 AND end_millis >= start_millis)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE summaries (
    id BINARY(16) PRIMARY KEY,
    transcript_id BINARY(16) NOT NULL,
    text LONGTEXT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    FOREIGN KEY (transcript_id) REFERENCES transcripts (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE audit_logs (
    id BINARY(16) PRIMARY KEY,
    guild_id BINARY(16) NULL,
    actor_user_id BIGINT UNSIGNED NULL,
    action VARCHAR(64) NOT NULL,
    details JSON NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    KEY ix_audit_guild_time (guild_id, created_at),
    FOREIGN KEY (guild_id) REFERENCES guilds (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
