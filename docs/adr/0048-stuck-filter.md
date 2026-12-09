# ADR 0048 録音一覧で停滞した後処理を絞り込む

## 状態

採用。

## 背景

`VorelisSessionsStuckProcessing`（後処理のまま処理ジョブが無い。2026-12-09 に `FINALIZING` も数えるよう修正し、下の定義と一致させた）は Prometheus では検知できるが、
「どの録音が止まっているか」は `processing_jobs` を DB で見るまで分からなかった。
録音詳細の「処理が止まった」警告（ADR 0047 の後続）は 1 件ずつ開く必要があり、
複数あると探しづらい。

## 決定

- `GET /api/v1/recordings` にクエリ `stuck=true|false` を追加する。`hasTranscript` と同じ形式（`true` で該当のみ、
  `false` で補集合、省略時はフィルタなし）。不正値は `400`。
- 判定は 15 分という時間閾値を伴う:
  - 状態が `FINALIZING` または `PROCESSING`
  - `ended_at` が **15 分より前**
  - そのセッションの `PENDING` / `RUNNING` ジョブが 1 件も無い
- 15 分を足すのは、直後にジョブが enqueue される通常の遷移を「止まった」と誤検知しないため。
  閾値は Prometheus の `for: 15m` と揃えている。
- レスポンスの各行に `stuck: boolean` を付ける。フィルタしていなくても、止まっている行に「停滞」バッジを出すため
  （`stuck=false` のときは常に `false`）。
- 負の条件は `NOT` で丸ごと反転しない。`ended_at` が `NULL`（録音中・未開始）の行は三値論理で `NOT NULL` になり
  裏目に出てしまうため、`status NOT IN (...) OR ended_at IS NULL OR ended_at >= cutoff OR ジョブあり` と明示的に書き分ける。
- 認可は既存の `/recordings` と同じ（Guild メンバー）。新しい露出は増えない。

## 影響

- `listByGuild` に `stuck` / `stuckCutoff` を追加（既定 `null` で従来どおり）。クエリは `processing_jobs` を
  `session_id` で反復サブクエリするが、インデックスがあり一覧の行数（最大 100）に比例する。
- Web の録音一覧に「処理が止まった」フィルターチップと、行の「停滞」バッジを追加する。
- 閾値を変える場合はこの ADR と `deploy/prometheus/alerts.yaml` の `for: 15m`、
  Web の警告（`stuckProcessingMillis`）の 3 箇所を同時に直す。
