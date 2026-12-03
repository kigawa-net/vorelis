-- 録音中のテキストチャット（VC チャットの投稿）を保存する。
-- 録音セッションに紐づき、保持期間・削除は音声や文字起こしと同じ扱いにする。
-- message_id は Discord のメッセージ ID で、再送・再試行時の重複を無視するために (session_id, message_id) を一意にする。
CREATE TABLE chat_messages (
    id BINARY(16) PRIMARY KEY,
    session_id BINARY(16) NOT NULL,
    message_id BIGINT UNSIGNED NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    display_name VARCHAR(255) NULL,
    offset_millis BIGINT NOT NULL,
    message_text LONGTEXT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    UNIQUE KEY uq_chat_session_message (session_id, message_id),
    KEY ix_chat_session_offset (session_id, offset_millis),
    FOREIGN KEY (session_id) REFERENCES recording_sessions (id),
    CHECK (offset_millis >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
