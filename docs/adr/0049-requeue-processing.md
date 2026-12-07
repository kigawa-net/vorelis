# ADR 0049 停滞した後処理を画面から再投入する

## 状態

採用。

## 背景

[ADR 0048](0048-stuck-filter.md) で止まった録音は一覧から探せるようになったが、直し方が無かった。
`VorelisSessionsStuckProcessing` の一次対応は「`processing_jobs` を確認して MIX_AUDIO を再投入する」で、
DB を触るかワーカーを再起動する必要があった。恒久失敗（`VorelisJobPermanentlyFailed`）も同じ。

## 決定

- `POST /api/v1/recordings/{id}/requeue` を追加する。202 と `{ "status": "accepted", "queued": ["MIX_AUDIO"] }`。
- 再投入の対象は `reads.jobs()` が返す後処理 4 種（確定 / ミックス / 文字起こし / 議事録）だけ。
  セグメントのアップロードや webhook は対象外。
- 判定順序（`JobRecordingRequeue`）:
  1. 状態が `FINALIZING` / `PROCESSING` / `COMPLETED` 以外なら何もしない（録音中・失敗済みは対象外）。
  2. `PENDING` / `RUNNING` のジョブが 1 件でもあれば何もしない。実行中の作業と重複させるため。
  3. 恒久失敗（`FAILED`）のジョブがあれば、**同じ冪等キー**で `reviveFailed = true` により再キューする。
     冪等キーが同じなのでジョブは増えず、`attempts` と `last_error` がリセットされる。
  4. 失敗も実行中も無ければ、次に始まる工程を新規に作る:
     `FINALIZING` → `FINALIZE_RECORDING`、`PROCESSING` → `MIX_AUDIO`。
     既に同種のジョブが在れば何もしない。
- 何もできなかった場合は `409 nothing_to_requeue`。UI は成功（202）と 409 を同じ場所で表示する。
- 認可は既存の読み取り API と同じ（Guild メンバー）。書き込みなので `Origin` / `Sec-Fetch-Site` を検証する（CSRF）。
  監査は `recording.requeued`（details: `recordingId`, `jobTypes`）。
- Web の録音詳細に「処理を再投入」ボタンを出し、停滞バナーと失敗表示のときだけ出す。
  押すと再取得し、並んだ工程が 待機中／実行中 に変わることで結果が分かる。

## 影響

- 再投入は音声の再ミックス・再文字起こしを**実際に走らせる**ため、ボタンは停滞／失敗のときだけ表示する。
  実行中ジョブがある場合は API 側でも拒否する（二重実行の防止は API に任せる）。
- 冪等キーを変えると同一ジョブが二重に走るため、必ず既存ジョブの `idempotencyKey` を再利用する。
- 失敗の原因（音声が長すぎる等）が直っていなければ再投入しても再度失敗する。UI は成功しても
  原因の調査を促す文言を消さない。
