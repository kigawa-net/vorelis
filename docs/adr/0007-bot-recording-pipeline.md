# ADR 0007 bot の録音パイプライン

**状態** 採用

## bot の責務

`apps/bot` は JDA と JDAVE を使い、設定で指定した 1 つの VC を録音する。
Ready を受け取ったら Discord の guild と channel を upsert し、内部 ID で
`IDLE` のセッションを作る。接続要求の前に `CONNECTING` へ遷移し、
音声接続の `CONNECTED` を受けて開始時刻を記録し、`RECORDING` に移る。
セッション作成後に接続や録音処理が失敗した場合は `FAILED` へ遷移して終了コード 1 を返す。
S3 転送、確定処理、ミックスは worker が担当する。

## 受信とセグメント境界

JDA のエンコード済み音声コールバックは容量 1,024 の Channel に `trySend` する。
キューが満杯のときは新着パケットを落とし、停止時に件数をログに記録する。
`sessionMillis` は録音開始からの単調時計の経過ミリ秒とする。

消費側は `(userId, ssrc)` ごとに OpusPack をメモリに保持する。ストリームの先頭パケットから
設定秒数（既定 60 秒）以上が経過したパケットが届いたら、前のセグメントを確定し、そのパケットで
次のセグメントを開く。無送信中のセグメントは次のパケットまたは停止時に確定する。空の
セグメントは作成しない。メタデータの `startMillis` と `endMillis` は実際に格納したパケットの
最小・最大の `sessionMillis` とし、`packetCount` はそのセグメント内の件数とする。

保存キーは `<guild Discord ID>/<channel Discord ID>/<session UUID>/tracks/<user Discord ID>/<連番>.opuspack`。
連番は話者ごとに 1 から始め、同一話者の複数 SSRC で共有する。トラック ID は
`TrackRepository.upsert` で取得する。セグメント全体を `LocalSpool.write` で確定してから
`UPLOAD_SEGMENT` を投入する。ジョブの冪等キーは `UPLOAD_SEGMENT:<objectKey>`。

## 停止と確定処理

SIGTERM または SIGINT を受けると、受信ハンドラを外し、Channel に残っているパケットを
消費して全ストリームをフラッシュする。最後のアップロードジョブ投入後、終了時刻の記録、
`FINALIZING` への遷移、`FINALIZE_RECORDING` の投入を同じ DB トランザクションで行う。
冪等キーは `FINALIZE_RECORDING:<sessionId>`。接続前の停止ではセッションを `FAILED` にする。

V3 は `processing_jobs.session_id`（NULL 許容）と `(session_id, type, status)` のインデックスを
追加する。bot が投入するジョブは同じセッション ID を持つ。確定ハンドラは
`hasOutstanding(sessionId, UPLOAD_SEGMENT)` で `PENDING` または `RUNNING` の転送を調べる。
該当ジョブがあれば通常の失敗として扱い、キューのバックオフで再試行する。該当ジョブが
なくなれば `PROCESSING` に遷移し、同じセッション ID で `MIX_AUDIO` を投入する。
bot が投入する確定ジョブは最大 12 試行とする。

## 既知の制約

- VC への再接続、録音の再開、同意管理、複数 VC、スラッシュコマンドは未実装。録音中に
  VC が切断された場合は、受信済みのデータをスプールに出してセッションを `FAILED` にする。
- bot と worker は同じスプールディレクトリを読み書きできる必要がある。スプール確定と DB への
  アップロード投入の間に障害が起きると、未投入のファイルが残る場合がある。自動回収は未実装。
  強制終了した場合、メモリ上の未確定セグメントは失われる。
- `session_id` が NULL の旧ジョブは待機対象外となる。恒久失敗した転送も待機対象外となり、
  ミックスの入力は登録済みセグメントに限られる。確定ジョブが試行上限に達した場合は
  セッションが `FINALIZING` に残る。
- 自動検証では直接注入したパケットを使う。Discord への接続と実音声の受信は未検証。
