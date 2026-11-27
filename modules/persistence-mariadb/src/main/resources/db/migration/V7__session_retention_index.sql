SET SESSION time_zone = '+00:00';

-- Retention sweeps look up COMPLETED sessions by ended_at; keep that lookup off a full table scan.
ALTER TABLE recording_sessions
    ADD KEY ix_session_status_ended (status, ended_at);
