# ADR 0052 無音のまま完了した録音の検出

## 状態

採用。

## 背景

2026-12-09 に 9 件の録音が「正常完了」したが、セグメントが 0 件で文字起こしも無かった。
トラックは残り `last_seq_no` も進んでいた（パケットは届いた）が、音声が 1 件も保存されず、
無音ミックスだけが作られた。`COMPLETED` は成功扱いのため、アラートも UI も何も出さず、
録音詳細を開くまで気づけなかった。

調査では bot の `SegmentRecorder.append` までは到達していた（トラック作成と
`last_seq_no` 更新は `observeGap` 経由でパケットごとに起きる）が、その後の
`AsyncSegmentSink`（spool 書き込み＋`UPLOAD_SEGMENT` 投入）が全滅していた。
永続化は `last_seq_no` 更新も同じ DB プールで行うため、DB ではなく spool 側の
一時故障（当時の bot Pod は同日 17:03 に作り直され、旧 Pod のログは残っていない）が
有力だが、確定には至っていない。確定できない分、再発を即検知する側に寄せる。

なおトラックはパケット到着ごとに作られるため、「トラックあり＋セグメント無し」は
正当な無音（誰も話さなかった）では起こり得ない。空チャンネルの録音はトラック自体が無い。

## 決定

- 無音の定義: `status == COMPLETED` かつトラックが 1 件以上あり、セグメントが 0 件。
- `RecordingSessionRepository.countSilentSessions()` を追加し、worker がゲージ
  `vorelis_sessions_silent`（`Completed sessions with received tracks but no stored audio`）で出す。
  `VorelisSilentRecording`（`max(...) > 0`、`for: 15m`、warning）を両アラートファイルに追加。
- `GET /recordings` に `silent=true|false` フィルタと行フラグ `silent` を追加
  （`stuck` と同じ形式。一覧にはセグメント数・トラック数のバッチ取得で付ける）。
  録音詳細にも `silent` を返し、Web は一覧に「無音」チップ＋行バッジ、詳細に警告を出す。
- 終端状態なので Shell バナーやタブタイトルには出さない（アラートが paging を担う）。

## Consequences

- パケット到着から保存までの取りこぼし（spool 故障・DB 投入失敗・sink スレッド死など）が
  15 分＋スクレイプ間隔で検知できる。失われた音声自体は戻らない。
- 空チャンネルの完了録音（トラック無し）は数えないため、誤検知で起こされることは無い。
  該当セッションを削除すればゲージは下がる。
  再発時はアラート発火中に bot Pod のログ（`Could not store a segment`）と
  spool マウント・DB プールの状態を残すこと。
- 2026-12-11 に orphaned セッション（bot Pod 作り直しで recorder 喪失）の
  force-finish を実践し、RECORDING→FINALIZING→PROCESSING と監査
  `recording.finish_requested` を確認。実行中ジョブがある間は `409 jobs_running`
  で正しく拒否された。完了はプラットフォーム DB 劣化（ExposedSQLException 連発）
  の回復待ち。
  増えていれば spool 書き込み／DB 投入の側が壊れている。
- sink スレッド死亡時は `flush()` に加え `close()` も待たずに返す（キューが詰まったまま
  `close()` が止まると finalize まで届かず、どの検知にも掛からない `RECORDING` ゾンビに
  なる）。死んだ sink のセッションは無音 `COMPLETED` として silent 検知に乗る。
  sink スレッド死亡時の `flush()` は警告ログを出す（以前は無言で捨てていた）。
