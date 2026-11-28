# ADR 0022 VC 切断からの復旧と欠損区間の記録

## 状態

採用（REC-09 / REC-12 の Bot 接続切断分）。パケット単位の欠損検出は次回。

## 状態遷移

```
CONNECTING → RECORDING ──切断──▶ RECONNECTING ──再接続成功──▶ RECORDING
                 │                    │
                 │                    ├─ 試行上限 / 停止要求 ─▶ FINALIZING（FINALIZE_RECORDING 投入）
                 └─ 停止要求 ─▶ FINALIZING
```

- 切断検知は JDA の接続状態（CONNECTED 以外）またはゲートウェイ停止。RECORDING 中のみ再接続する（接続確立中の失敗は従来どおり FAILED）。
- 遷移はすべて `RecordingRun` の `transition` を通す。遷移が拒否された場合は例外になり、既存の仕組みで FAILED になる。
- **試行を使い切った場合は FAILED ではなく FINALIZING にする。** ワーカーの `FINALIZE_RECORDING` は FINALIZING / PROCESSING の
  セッションしか処理しないため、FAILED にすると投入したジョブが必ず失敗し、録音済みデータが処理されない。
  録音済みのデータは通常どおりアップロード・ミックスされ、欠損区間だけが gap として残る。
  `finalizeRecording` は遷移元状態（RECORDING / RECONNECTING）を指定できる。

## 再接続とバックオフ

- 待ち時間は 初回 `VORELIS_RECONNECT_INITIAL_MS`（既定 2000ms）、以後 2 倍、上限 60 秒。待ってから試行する（初回も待つ）。
- 試行回数の上限は `VORELIS_RECONNECT_ATTEMPTS`（既定 10、0 で再接続しない）。既定値では待機の合計は約 4 分。
- 1 回の試行は 30 秒でタイムアウトする。試行中・待機中に停止要求（SIGTERM / `/record stop`）が来たら即座に中断し、
  gap を記録して FINALIZING に進む。
- 再接続ロジックは `ReconnectController`（Discord 非依存）。時刻とスリープは `ReconnectPolicy` で注入でき、テストは実時間で待たない。
- 成功のたびに `vorelis.voice.reconnects` を加算する。

## 録音の継続

- 受信ハンドラ・`SegmentRecorder`・セッション経過時計は切断中も保持する。再接続後は同じセッション・同じ話者連番で続く。
  SSRC が変わっても `SegmentRecorder` のキーは userId 基準の連番なので衝突しない。

## 欠損区間（gap）

- `recording_gaps.track_id` を NULL 許容にした（V8）。NULL は「Bot 切断など、トラックを特定できない欠損」＝**セッション全体の欠損**。
  `reason`（VARCHAR(64)、既定 `unknown`）に原因を入れる。Bot 切断は `voice.disconnected`。
- 範囲はセッション経過ミリ秒の [切断検知, 復旧（または諦め・停止）]。`start < end` の CHECK は維持し、
  同一ミリ秒なら end を 1ms 進める。切断のたびに 1 行。
- 切断が解消されないまま終わった場合も、切断検知から終了時点までを 1 行記録する。
- NULL の `track_id` では (session_id, track_id) の外部キーが効かないため、`session_id` 単体の外部キーを追加した。

## 失われる音声

- 切断中の音声は Discord から再取得できないため **復元できない**。gap はその事実を記録するだけで、補完はしない。
- 切断検知までの遅延（ハートビート等）で、実際に欠けた区間は gap より長いことがある。gap は「確実に録れていないと分かっている区間」の下限。
- 切断と同時にメモリ上で未フラッシュの音声は失われない（セグメントは終了時に flush される）。

## 前提と制約

- Bot は単一インスタンス前提。再接続中に別プロセスが同じ VC へ入る協調は行わない。
- gap の再生・ミックス側での扱い（無音挿入など）は未実装。タイムライン上は録音時刻がそのまま保たれる。
- パケット単位の欠損（RTP シーケンスの欠け）は `vorelis.audio.packet.loss` のメトリクスのみで、gap にはまだ記録しない（次回）。
