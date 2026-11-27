# ADR 0016 API のレート制限と監査ログ

## 状態

採用（MGT-06）。

## レート制限

- **アルゴリズム**: インメモリのトークンバケット。容量は 1 分あたりの上限、補充は連続的（上限/60 トークン/秒）。
  1 リクエストで 1 トークンを消費し、足りなければ `429`、`Retry-After`（次に 1 トークン貯まるまでの秒数、最小 1）、
  既存形式のエラー本文 `{"error":{"code":"rate_limited","message":...}}` を返す。時計は注入でき（既定は `System.nanoTime`）、
  テストでは時間経過による回復を検証する。
- **キー**: セッショントークン（Cookie または Bearer）の署名検証に成功した場合は `userId`、それ以外は
  クライアント IP。未認証と認証済みは別バケットで、偽造・無効なトークンは未認証（IP）として数える。
- **上限（既定）**: 認証済み 60 req/分、未認証 120 req/分。`VORELIS_RATE_LIMIT_PER_MINUTE`、
  `VORELIS_RATE_LIMIT_ANON_PER_MINUTE` で変更できる。`/healthz` と `/metrics` は対象外。
- **プロキシ信頼**: 既定は直接の接続元アドレス。`X-Forwarded-For` は無条件には信用しない。
  `VORELIS_TRUSTED_PROXY_HOPS=N`（N>0）のとき、ヘッダ値を `,` で分割した **右から N 番目** のエントリだけを
  クライアント IP とする（信頼できるプロキシが追記した値）。エントリが足りない、または IP リテラルとして不正な場合は
  接続元アドレスに戻す。左側の値はクライアントが自由に付けられるため使わない。
- **単一インスタンス前提**: カウンターはプロセス内にあり、複数レプリカでは **合算されない**
  （実効上限はレプリカ数倍になる）。分散レート制限（Redis 等）は対象外。
- **メモリ**: 最終アクセスから 5 分でバケットを削除する（補充済みのバケットは新規作成と同じなので失われる情報はない）。
  掃除はバックグラウンドスレッドを使わず、1 分間隔でリクエスト処理中に行う。バケット数の上限は 10 万で、
  超えた新規キーは種別ごとの共有オーバーフローバケットで制限する。

## 監査ログ

- 保存先は既存の `audit_logs` テーブル（`guild_id`、`actor_user_id`、`action`、`details` JSON、`created_at`）。
  書き込みは `AuditLogRepository.record(guildId, actorUserId, action, details)`、
  録音セッション単位の一覧は `listBySession`（`details.recordingId` で絞り込み、新しい順、limit/offset）。
- **記録する操作**

| action | 契機 | guild_id | details |
| --- | --- | --- | --- |
| `auth.login` | Discord ログイン成功 | なし | `guildCount`（件数のみ） |
| `export.download` | ダウンロード URL の発行 | 録音の Guild | `recordingId`、`exportId` |
| `access.denied` | 権限外アクセス（所属外 Guild への 403、他 Guild の録音への 404） | 録音の Guild（録音が実在する場合のみ） | `path`（ルートのテンプレート。例 `/api/v1/recordings/{id}`）、`reason`（`guild_not_member` / `recording_other_guild`）、録音の場合のみ `recordingId` |

  存在しない録音 ID や不正入力による 404/400 は「権限外」と判定できないため記録しない。
- **入れないもの**: 音声内容、トークン、Cookie、Discord のアクセストークン、リクエストされた生の Guild ID。
  生の ID を含めてよいのは `recordingId`（と `exportId`）のみ。`details` は 2048 文字、`action` は 64 文字までで、
  超える場合はリポジトリが拒否する（切り詰めない）。
- **失敗の扱い**: 監査の書き込みが失敗してもリクエストは失敗させない。警告ログに action と例外クラス名のみを出す。
  このため DB 障害時は監査が欠落しうる（トランザクション内の厳密な保証はしない）。
- **未実装**: 保持期間（削除・アーカイブ）は未実装でテーブルは増え続ける。**閲覧 UI / API は未実装**
  （DB に貯まるだけ）。リポジトリの `listBySession` は将来の参照 API 用。
