# ADR 0053: 終端録音の恒久失敗ジョブ残存（incomplete）の検知

ステータス: 採用

## 背景

2026-12-11、LiteLLM 上流の HTTP 500 で `GENERATE_SUMMARY` が attempts 上限（5/5）まで失敗し、
`TRANSCRIBE_AUDIO` は成功したままセッションが `COMPLETED` になった（議事録欠け）。
`VorelisJobPermanentlyFailed` は発火したが `increase(...[1h])` のため 1 時間で消火し、
欠けたままの `COMPLETED` はその後どのアラートにも一覧にも現れなかった。

録音一覧は `stuck`（処理停止）と `silent`（無音）に印を付けるが、
「終わったのに工程失敗が残っている」行を見分ける手段が無かった。

## 決定

- 永続層: `failedJobsCondition()`（`processing_jobs.status = FAILED` の存在）を追加。
  一覧フィルタ `listByGuild(..., failedJobs)`、一括判定 `failedJobs(sessionIds)`、
  件数 `countIncompleteSessions()`（対象は `COMPLETED`/`FAILED` のみ。
  `FINALIZING`/`PROCESSING` は stuck 側の守備範囲で二重計数を避ける）。
- API: `RecordingSummary` に `failedJobs` を追加、`?failedJobs=true` フィルタと
  通常一覧での自動付与（終端行があるときだけ一括判定）。
- Web: 録音一覧に「工程失敗」チップとフィルタを追加。
  詳細の失敗表示と再投入ボタンは既存のまま（ADR 0049）。
- 監視: ワーカーゲージ `vorelis.sessions.incomplete` と
  アラート `VorelisIncompleteRecording`（`max > 0`、`for: 15m`、
  stuck/silent と同じ状態型で消火後も残存を追う）。

## 限定 (2026-12-18)

実運用で 12/05-08 の録音 5 件が「成果物（transcript/summary）完成済み」なのに
per-segment ジョブ（TRANSCRIBE_SEGMENT/UPLOAD_SEGMENT）の履歴失敗で incomplete 扱いに
なった。flag/gauge/filter を工程ジョブ（FINALIZE_RECORDING/MIX_AUDIO/TRANSCRIBE_AUDIO/
GENERATE_SUMMARY）の恒久失敗のみに限定する。per-segment の失敗は最終工程が成功していれば
成果物は完成しており、requeue も対象外（ADR 0049 の 409 と整合）。

## 限定 (2026-12-21)

さらに「FAILED 行の存在」だけでは false positive が出る。2026-12-20 の d5f22472 は
議事録（summary）が DB に生成済みだったが、同キーの GENERATE_SUMMARY の 1 行が
FAILED のまま残り、incomplete に数えられていた。失敗した工程の**成果物が実際に欠いている**
場合だけ incomplete とする:

- `GENERATE_SUMMARY` FAILED → summary が無い
- `TRANSCRIBE_AUDIO` FAILED → transcript が無い
- `MIX_AUDIO` / `FINALIZE_RECORDING` FAILED → export（ミックス ogg）が無い

成果物が揃っていれば、古い FAILED 行は requeue 履歴（ADR 0049 の詳細表示）としてのみ残る。

## 影響

- `requeue`（ADR 0049）は終端録音の FAILED ジョブを同キーで復活できるため、
  上流（LLM 等）の復旧後に再投入すれば成果物は後から揃う。
- `FAILED` 状態のセッションは API が再投入を拒否する（409）まま。
  一覧の印は「再投入できる工程失敗」と「できない」の区別をしない。
  詳細を開けば再投入可否が分かるため、一覧は気付きに専念する。
