-- Marks which speakers' tracks have been transcribed, so a silent track (no segments) still counts as done.
CREATE TABLE transcript_tracks (
    transcript_id BINARY(16) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (transcript_id, user_id),
    FOREIGN KEY (transcript_id) REFERENCES transcripts (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
