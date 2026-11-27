SET SESSION time_zone = '+00:00';

-- Standing, per-guild consent to be recorded. A missing row means "not consented".
CREATE TABLE user_consents (
    guild_id BINARY(16) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    granted BOOLEAN NOT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    PRIMARY KEY (guild_id, user_id),
    FOREIGN KEY (guild_id) REFERENCES guilds (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
