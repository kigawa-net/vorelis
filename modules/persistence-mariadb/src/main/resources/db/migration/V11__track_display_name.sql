-- 話者名（Discord の表示名）を録音時点のスナップショットとして保持する。
-- 既存の録音は NULL のままで、API/Web は従来どおりユーザー ID を表示する。
ALTER TABLE recording_tracks ADD COLUMN display_name VARCHAR(255) NULL;
