# ADR 0047 録音詳細に後処理の進行状況を出す

## 状態

採用。

## 背景

録音終了後の後処理（確定 → ミックス → 文字起こし → 議事録）は worker のジョブとして非同期に進む。
状態は `recording_sessions.status` の `FINALIZING` / `PROCESSING` / `COMPLETED` / `FAILED` にしか出ないため、
「処理中」のままどこで止まっているのか、失敗したのか、まだ待ちなのかが画面から分からなかった。
調査のたびに `processing_jobs` を DB で直接見る必要があり、`VorelisSessionsStuckProcessing` の一次対応もしづらかった。

## 決定

- `GET /api/v1/recordings/{id}` のレスポンスに `jobs` を**追加**する（既存フィールドは変えない）。
- 対象は後処理の 4 種 `FINALIZE_RECORDING` / `MIX_AUDIO` / `TRANSCRIBE_AUDIO` / `GENERATE_SUMMARY` のみ。
  `UPLOAD_SEGMENT`（録音中に大量に出る）や `SEND_WEBHOOK` / `DELETE_RECORDING` は含めない。
- 各要素は `{ type, status, attempts, maxAttempts, runAt, failed }`。`failed` は試行上限に達した恒久失敗。
  `last_error` は返さない（内部のスタックや URL を含みうるため。ログと `/metrics` で見る）。
- 並びは `run_at` 昇順で、パイプラインの実行順にほぼ一致する。
- Web の録音詳細は「処理の進行状況」として各工程を 完了 / 実行中 / 再試行待ち / 失敗 で表示する。
  既存の 10 秒ポーリング（`FINALIZING` / `PROCESSING` の間継続）で自動的に更新され、
  恒久失敗があれば `role="alert"` で運用手順への導線を出す。
- 録音詳細の読み取りは既存の認可（Guild メンバー）に従う。ジョブの `sessionId` は録音と同じなので追加の露出はない。

## 影響

- 録音詳細のクエリが 1 本増える（`processing_jobs` を `session_id` で引く。索引あり）。
- MCP の `get_recording` も同じ DTO を使うため `jobs` が増えるが、未知フィールドは無視できる。
- ジョブの `payload` は返さないため、録音の内容や内部キーは増えない。
