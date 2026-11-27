# ADR 0018 保持期間による自動削除と録音の削除

## 状態

採用（MGT-04）。

## 決定の要点

- 録音の削除は `DELETE_RECORDING` ジョブで非同期に行う。API は要求を受け付けて `202` を返し、削除は worker が行う。
- 削除順序は **S3 → DB**。S3 の削除が成功してから DB の行を消す。
- 削除対象は音声（`recording_segments`・`recording_exports` の `object_key`）と派生データ（文字起こし・議事録）を含む。
- 保持期間は `VORELIS_RETENTION_DAYS` で指定し、既定は `0`（無効）。有効にすると worker の sweeper が定期的に期限切れ録音を
  キューへ入れる。
- 削除は冪等。既に消えた録音は成功扱いで、監査も二重に書かない。
- 削除は取り消せない。

## 削除の流れ

1. `DeleteRecordingHandler` が payload の `sessionId` を読む。payload は `{"sessionId": "...", "source": "api" | "retention"}`。
   `source` を省略した場合は `api` として扱う。
2. スプール（`LocalSpool`）に残っている、そのセッションのセグメントを削除する。
3. `RecordingDeletionRepository.findTargets` で guild と `object_key` の一覧を読む。セッションが無ければ何もせず成功する。
4. 一覧のキーを S3 から削除する（セグメントは `ObjectKey`、エクスポートは `ExportKey`）。
   存在しないキーの削除は S3 では成功するため、再実行で失敗しない。S3 のエラーはそのままジョブの失敗として再試行される。
5. `RecordingDeletionRepository.deleteSession` が 1 トランザクションで行を削除する。順序は子から親:
   `transcript_segments` → `summaries` → `transcripts` → `recording_exports` → `recording_segments` → `recording_gaps` →
   `recording_tracks` → `recording_consents` → `recording_participants` → `recording_leases` → `recording_sessions`。
   セッション行は `FOR UPDATE` で読み、存在しなければ `null` を返す。
6. 削除件数付きで `audit_logs` に `recording.delete` を記録する（後述）。

S3 を先に消すのは、DB の行を先に消すと孤立した音声の位置が分からなくなるためである。
S3 が失敗したら DB は残り、ジョブは通常の再試行に入る。

## 保持期間と sweeper

- `RetentionSweeper` は worker 内の独立したコルーチンで動く。起動直後に 1 回、その後は
  `VORELIS_RETENTION_SWEEP_SECONDS`（既定 `3600`）ごとに実行する。`WorkerLoop` とは別に、終了時は shutdown hook から止める。
- 対象は `status = COMPLETED` かつ `ended_at` が `now - 保持日数` より前のセッション。`ended_at` の索引は V7 で追加した
  `(status, ended_at)`。1 回の sweep で最大 100 件を見る。
- 各セッションに `DELETE_RECORDING` を、冪等キー `DELETE_RECORDING:<sessionId>` で enqueue する。API の要求と同じキーなので
  二重に登録されない。payload の `source` は `retention`。先に API の要求が入っていれば、既存ジョブの payload が優先される。
- 保持期間 `0` の場合は sweep しない（何も enqueue しない）。
- 保持期間は録音の終了時刻（`ended_at`）から数える。進行中の録音（`RECORDING` など）は対象外。

## API

- `DELETE /api/v1/recordings/{id}`
  - 認可は既存の読み取り API と同じ。所属 Guild 外、または存在しない録音は `404`（所属外は `access.denied` を記録する）。
  - 状態が `COMPLETED` または `FAILED` 以外（録音・終了処理・文字起こし中など）は `409`（`recording_in_progress`）。
    処理中のセッションを消すと worker の後続ジョブが失敗するため、ここで止める。
  - 受け付けた場合は `202` と `{"status":"accepted"}` を返す。削除の完了は待たない。
  - 同じ録音への再要求は同じジョブに統合される。ただし、既に永続的に失敗したジョブは `reviveFailed` により再キューされる。
  - Cookie 認証の場合は `POST /auth/logout` と同じ `Sec-Fetch-Site` / `Origin` の検査を行う（クロスサイトは `403`）。
  - レート制限は他の認証済み API と同じ（`429`）。

## 監査

| action | 契機 | guild_id | actor_user_id | details |
| --- | --- | --- | --- | --- |
| `recording.delete_requested` | API が削除を受け付けた | 録音の Guild | 要求者 | `recordingId` |
| `recording.delete` | DB 削除の成功後（worker） | 録音の Guild | なし（システム） | `sessionId`、`segments`（件数）、`exports`（件数）、`source`（`api` / `retention`） |

- `details` には音声・トークン・議事録の本文を入れない。件数と ID だけを記録する。
- 監査の書き込みは DB 削除の後に行う。書き込みが失敗すると、ジョブは再試行される。再試行時には録音が既に無く、
  `recording.delete` は記録されないまま成功する（既知の制約）。

## 派生データ

- 文字起こし（`transcripts`、`transcript_segments`）と議事録（`summaries`）は DB 上のデータとして同じトランザクションで消す。
  S3 上の派生データは持たないため、S3 の削除対象には含めない。
- `recording_consents`、`recording_leases` は現状のコードでは書かれていないが、スキーマに存在するためセッション単位で消す。
- ユーザーの同意設定（`user_consents`）は録音単位ではなく guild 単位なので削除しない。

## 冪等性

- `deleteSession` は、セッションが無ければ `null` を返す。ジョブはそれを成功として扱い、監査は書かない。
- S3 の削除は存在しないキーでも成功する。
- 冪等キーにより、API と sweeper が同じセッションのジョブを二重に作ることはない。

## 既知の制約

- **S3 の孤立オブジェクト**: 削除は DB の `object_key` 一覧を起点にする。S3 に書かれたが DB に登録されなかったオブジェクト
  （`UPLOAD_SEGMENT` が S3 への書き込み後、登録前に失敗した場合など）は追跡せず、削除もしない。
  削除の開始後に新しいセグメントが登録される競合も防いでいない。`COMPLETED` / `FAILED` のセッションには
  新しいセグメントが入らない前提で、実用上は起きにくいと判断している。
- **削除は取り消せない**: 誤って削除した録音を戻す手段は無い。API は `DELETE` を即座に実行キューへ入れる（確認画面は無い）。
- **sweeper は単一インスタンス前提**: 複数の worker が同時に sweep しても冪等キーで重複は防げるが、
  保持期間の判定と enqueue は並列に行われる。sweeper を worker の一部として 1 レプリカだけ動かすことを推奨する。
- **監査の欠落**: 上記のとおり、DB 削除後に監査の書き込みだけが失敗すると `recording.delete` は残らない。
- **バッチ上限**: 1 回の sweep は 100 件まで。大量に期限切れがある初期は、複数回の sweep で少しずつ処理される。
- **保持期間の変更**: 保持期間を短くすると、次の sweep で過去の録音がまとめて削除対象になる。
