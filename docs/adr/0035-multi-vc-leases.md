# ADR 0035: 複数 VC の同時録音（チャンネル単位の分散リース）

## 状況

同一 Guild の複数の VC を同時に録音したい。Discord の制約として、**1 つの Bot アカウントは 1 Guild で 1 つの VC にしか接続できない**。
したがって同時録音には Bot アカウントが VC の数だけ必要で、それぞれが別プロセスになる。プロセス同士が同じ VC を
二重に録音しない（コマンドと自動録音が競合しても、再起動直後でも）ことを保証する仕組みが必要。

## 決定

### 運用モデル

- **Bot アカウントごとに 1 プロセス・1 VC**。プロセス内の録音は従来どおり 1 つ（`RecordingControl` は変えない）。
- 調整は DB の `recording_leases`（チャンネル単位のリース）だけで行う。プロセス間の通信は無い。

### スキーマ（V10）

`recording_leases` に `channel_id`（`channels(id)` への FK）を追加し、`UNIQUE(guild_id)` を `UNIQUE(channel_id)` に置き換えた
（1 チャンネル 1 録音）。既存行は `recording_sessions` から埋めてから NOT NULL にする。`(guild_id, session_id)` の複合 FK が
`guild_id` の索引に依存していたため、先に `ix_recording_lease_guild_session` を作ってから `UNIQUE(guild_id)` を落とす。
`owner` は大文字小文字を区別する照合順序（`utf8mb4_nopad_bin`）にする。

### リースの仕様（`LeaseRepository`）

時刻はすべて DB の `UTC_TIMESTAMP(3)`（プロセス間の時計ずれに影響されない）。

| 操作 | 動作 |
| --- | --- |
| `acquire(guildId, channelId, sessionId, owner, ttl)` | `INSERT ... ON DUPLICATE KEY UPDATE` を 1 トランザクションで実行。行が無い、期限切れ（`lease_until < now`）、または同じ owner のときだけ奪取/更新する。成功は行の owner と session_id が自分であることを同トランザクション内で確認して返す。 |
| `renew(sessionId, owner, ttl)` | owner が一致し、かつ期限内（`lease_until >= now`）の行だけ `now + ttl` に延長。期限切れ後は延長できない。 |
| `release(sessionId, owner)` | owner が一致する行を削除。 |
| `holder(channelId)` | `{owner, sessionId, leaseUntil}`（期限切れでも行があれば返す）。 |
| `heldByOthers(channelIds, owner)` | 他 owner の期限内のリースがあるチャンネル（自動録音の除外判定用）。 |

`INSERT ... ON DUPLICATE KEY UPDATE` の代入は左から順に評価されるため、owner を最初に決め、以降の列は更新後の owner に従う。

### bot の動作

- `RecordingControl.start`（コマンド・自動録音の両方がここを通る）は、セッション行を作った後、**接続の前** にリースを取る。
  取れなければ作成したセッション行を削除し、`LeasedElsewhere`（コマンドは「他のインスタンスが録音中」）を返す。
  自動録音は `Failed` と同様に扱われ、そのチャンネルは条件を再び満たすまで再試行しない。
- 録音中は TTL/3 ごとに `renew` する（ハートビート）。拒否されたら即座に録音を停止し、通常どおり FINALIZE を投入する（二重録音を避ける）。
  DB エラーで更新できない間は、最後の成功から TTL が経つまで続行し、経過したら停止する（一時的な DB 断では止めない）。
- 停止時（正常終了・異常終了とも）は `release` する。失敗しても致命的にしない（TTL で自然に失効する）。
- 自動録音は、条件を満たすチャンネルのうち **他のインスタンスがリースを持つものを除外** してから最多人数の 1 つを選ぶ。
  除外したチャンネルがある間は、他インスタンスの停止を拾うため `pollMillis` ごとに再評価する。リース状態が読めない（DB エラー）場合は除外せず、
  `start` 時のリース取得が最終防衛線になる。
- `RecordingRun` / `ReconnectController` は変更しない。リースは外側（`RecordingControl`）で管理する。

### 設定

- `VORELIS_INSTANCE_ID`: owner ID（既定: ホスト名 + PID + 乱数）。同じ ID のプロセスは同じ owner として扱われ、同一チャンネルを
  奪取できてしまうため、複数の bot で重複させない。
- `VORELIS_LEASE_TTL_SECONDS`: 既定 30、範囲 3〜3600。

## 既知の制約

- 所有インスタンスが異常終了（SIGKILL・ノード障害）すると、リースは最大 TTL 残り、その間その VC は録音されない（欠損は最大 TTL）。
  再起動した同じ `VORELIS_INSTANCE_ID` は同じ owner なので即座に取り直せるが、既定（PID・乱数入り）では取り直せない。
- リース喪失の検知は TTL/3 刻みなので、奪取された側が停止するまでに最大 TTL/3 の二重録音の窓がある（奪取は期限切れ後にしか起きず、
  更新は期限内にしか通らないため、通常は所有側が先に停止する）。
- 単一 Guild 前提: bot は `VORELIS_GUILD_ID` の 1 Guild だけを扱う。リースのキーは `channel_id`（Discord のチャンネル ID は全 Guild で一意）なので
  スキーマは複数 Guild に耐えるが、1 プロセスが複数 Guild を扱う実装は無い。
- Bot アカウントのシャーディングは未対応。1 つの Bot アカウントを複数プロセスに分ける運用はできない。
- 自動録音の除外は DB 上のリースだけを見る。`recording_leases` を直接編集した場合などの整合は保証しない。
- 実際の Discord 接続での検証はしていない（リースの調整は DB とフェイクで検証）。
