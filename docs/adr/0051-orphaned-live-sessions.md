# ADR 0051: 保持者のいない録音中セッション（orphaned）の検出

- Status: accepted
- Date: 2026-12-07
- Deciders: kigawa

## Context

`RECORDING` のまま残るセッションが本番で見つかった（HAL鯖で同一チャンネルに2件、
片方は35分以上セグメントが増えず、チャンネルリースの行自体が無い）。
bot プロセスの消失・追い出しでは `RecordingControl.shutdown()` が走らず、
セッション行だけが `RECORDING` のまま残る。

既存の検出では拾えない:

- `VorelisVoiceConnectionLost` は `sum(vorelis_active_sessions) > 0 unless sum(vorelis_voice_connections) > 0`
  の全体判定で、健全な1件があればゾンビが隠れる。
- `VorelisSessionsStuckProcessing`（[ADR 0048](0048-stuck-filter.md)）は
  `FINALIZING` / `PROCESSING` が対象で、`RECORDING` は見ない。
- Web の受信停止表示は lastSeqNo の比較で、無音の正規セッションと死んだ recorder を
  区別できない（どちらも進まない）。

## Decision

`RECORDING` / `RECONNECTING` / `CONNECTING` かつ、そのセッションのチャンネルリースに
有効期限内（`lease_until >= cutoff`）の行が無いものを **orphaned** と定義する。
生きている保持者は TTL（既定30秒、本番60秒）の3分の1ごとに renew するので、
期限切れはプロセス消失とみなせる。`cutoff` は呼び出し側が渡す（API は `Instant.now()`、
アラートは `for: 15m` で一過性を吸収）。

- 永続層: `RecordingSessionRepository.orphanedSessions(ids, cutoff)`（行単位フラグ、
  `stuckProcessing` と同形）と `countOrphanedSessions(statuses, cutoff)`（ゲージ用）。
- メトリクス: `vorelis.sessions.orphaned` を worker が登録（`registerOrphanedSessions`）。
- アラート: `VorelisOrphanedRecording`（`max(...) > 0`、`for: 15m`）。
  runbook は `docs/operations/monitoring.md` の表に記載。
- API: `GET /live` の `LiveSessionResponse` と `GET /recordings` の `RecordingSummary` に
  `orphaned: boolean`（既定 `false`）を追加。live 行のみ判定する。
- Web: Live 一覧の受信状況に「保持なし」、停止バナーに内数を出す。
  録音詳細にも `orphaned` を返し、`RECORDING`＋保持なしのとき「保持者がいません」と
  「後処理を開始」ボタンを出す（`POST /recordings/{id}/finish`）。
  ボタンは再投入とは別枠（`aria-label="後処理の開始"`）。
  タイトルは停止表示がすでに出るので変えない。
  全ページ共通の Shell バナーにも「保持者のいない録音中セッション」を出し、
  Guild 別リンクで `/live` へ誘導する（`api.live` の既存ポーリングを再利用し、
  タブタイトルには `⚠ N 保持なし` を付ける）。

## Consequences

- ゾンビは「停止」だけでなく「保持なし」として区別でき、自然回復しないことが伝わる。
- 復旧手段: `POST /recordings/{id}/finish` が orphaned の `RECORDING` を手動で
  `FINALIZING` に進め、finalize ジョブを投入する（冪等: 同時実行は片方だけ成功し、
  もう片方は `409 not_orphaned`）。受付条件は live 状態＋リクエスト時点の orphan 再判定＋
  PENDING/RUNNING ジョブなし（`409 not_orphaned` / `409 jobs_running`）。
  監査は `recording.finish_requested`。UI の削除は `COMPLETED` / `FAILED` のみのまま（409）。
- リース行は正常終了時に消えるが、死んだプロセスは残骸を残すことがある
  （`COMPLETED` にリース行が残る例を実測）。判定は行の有無ではなく `lease_until` で行う。
