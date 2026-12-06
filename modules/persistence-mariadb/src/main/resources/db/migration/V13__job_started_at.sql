-- 実行中の停滞（LLM/STT の上流が無応答でハンドラが返らない）を検知するため、
-- claim した時刻を保持する。run_at は投入時刻（再試行は再開予定時刻）で claim では変わらず、
-- 順番待ちの長さに引きずられるため、しきい値判定には使えない。
ALTER TABLE processing_jobs
    ADD COLUMN started_at DATETIME(3) NULL;
