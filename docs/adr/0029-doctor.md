# ADR 0029: 自己診断 `--check`（doctor）

## 状況

実環境（実 Discord・実 DB・実 S3）に持っていく前に、設定ミスや環境不備を Discord に接続せずに洗い出したい。
手順は [first-connection runbook](../operations/first-connection.md) にまとめる。

## 決定

bot に `--check` を追加する（`apps/bot` の `Doctor.kt`）。`./gradlew :apps:bot:run --args=--check`、
または `docker compose run --rm bot --check`（bot プロファイル）で実行する。

### チェック項目（この順に実行。1 つ失敗しても続行）

| 名前 | 内容 | 結果 |
| --- | --- | --- |
| `config` | `BotConfig.fromEnvironment`（必須 env・形式） | 不正なら FAIL |
| `dave-native` | `LibDave.getMaxSupportedProtocolVersion() > 0` | ロード失敗・0 なら FAIL |
| `database-migrations` | DB へ接続し Flyway `info()` を読む。**適用はしない** | 未適用・失敗があれば FAIL |
| `s3-bucket` | `HeadBucket`。`VORELIS_S3_BUCKET` 未設定なら SKIP | 失敗なら FAIL |
| `spool-directory` | `VORELIS_SPOOL_DIR` に小さなファイルを作成 → fsync → 削除 | 失敗なら FAIL |
| `database-read` | `processing_jobs`（ジョブ）と `audit_logs` に `SELECT 1 ... LIMIT 1` | 失敗なら FAIL |
| `discord-token` | `VORELIS_CHECK_DISCORD=1` のときだけ `GET /users/@me`。既定は SKIP | 401 は FAIL、200 以外の想定外は WARN |

出力は `[OK|WARN|FAIL|SKIP] 名前 - 詳細` の行と、最後の集計 `OK n / WARN n / FAIL n / SKIP n`。

### 読み取り専用

- DB は読み取り専用のプールで開き、`migrate` を呼ばない（`DatabaseDoctor`）。テーブル名は許可リストのみ。
- S3 は `HeadBucket` のみ（書き込みなし）。Discord ゲートウェイには接続しない。
- 唯一の書き込みはスプール上の一時ファイル（作成後に削除）。スプールのルートが無ければ作成する（bot の通常動作と同じ）。

### 終了コード

FAIL が 1 つでもあれば `1`。OK / WARN / SKIP のみなら `0`。

### 秘密の扱い

トークン・DB パスワード・AWS 秘密鍵・セッショントークンの値、および URL 中の `user:pass@` は出力から伏せる
（例外メッセージも同じ経路で伏せる）。`config` の詳細は Guild ID・セグメント長・スプールのパスのみ。

### テスト容易性

各チェックは `Check`（`name`, `run()`）で、`Doctor` は差し替えた `Check` のリストで動く。
例外を投げたチェックは FAIL として扱い、後続を止めない。

## 未実装

- 自動修復（バケット作成、マイグレーション適用、権限修正など）。
- メトリクス公開（診断結果の Prometheus 露出）。
- worker / api 向けの `--check`、Discord 権限・Intent の自動検査（実接続が必要なため、runbook の手動確認）。
- `VORELIS_CHECK_DISCORD=1` の実通信は実装済みだが、実トークンでの動作は未検証。
