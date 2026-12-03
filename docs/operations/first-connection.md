# 初回の実接続 runbook

実際の Discord サーバーに bot を初めて接続するときの手順。事前に `--check`（[ADR 0029](../adr/0029-doctor.md)）で
環境を自己診断し、問題のない状態で接続する。**Discord 実接続は未検証**で、この手順が初回の検証になる。

## 1. compose の起動

```bash
cp .env.example .env     # パスワード等を実値に変更する（.env は commit しない）
docker compose up -d mariadb localstack
docker compose ps        # mariadb / localstack が healthy になるまで待つ
```

## 2. マイグレーション

スキーマは Flyway で、API / worker / bot の起動時に適用される。`--check` は**適用しない**ので、
先に API か worker を一度起動して適用する。

```bash
docker compose up -d api worker
docker compose logs api | grep -i flyway   # 例: Successfully applied N migrations
```

## 3. S3 バケット

LocalStack ではバケットは起動時に自動作成される（`deploy/localstack/init-s3.sh`）。実 S3 では事前に作成する。

```bash
aws s3api head-bucket --bucket "$VORELIS_S3_BUCKET" --region "$VORELIS_S3_REGION" \
  ${VORELIS_S3_ENDPOINT:+--endpoint-url "$VORELIS_S3_ENDPOINT"}
```

## 4. bot の環境変数

| 変数 | 内容 |
| --- | --- |
| `VORELIS_TOKEN` | Discord bot トークン（必須。ログやチャットに貼らない） |
| `VORELIS_GUILD_ID` | 対象サーバーの ID（開発者モードで右クリック → ID をコピー） |
| `VORELIS_CHANNEL_ID` | 省略可。既定の VC。未設定なら `/record start` を実行した人の VC を使う |
| `VORELIS_DB_*` | DB 接続（compose では設定済み） |
| `VORELIS_SPOOL_DIR` | スプール。bot と worker で同じボリュームを共有する |
| `VORELIS_AUTO_START` | 初回は `false`（`/record start` で手動開始） |

`.env` に設定する。compose の bot サービスには S3 の変数を渡していないため、bot 側の `--check` の S3 は SKIP になる
（S3 に触るのは worker）。S3 も検証したいときは `VORELIS_S3_*` を一時的に渡す。

## 5. Discord アプリの設定

Developer Portal で次を確認する。

- **Bot**: トークンを発行（再発行すると旧トークンは失効）。
- **Privileged Gateway Intents**: 録音とコマンドだけなら不要。許可ロール（Allowed Roles）をリアルタイムに反映するときだけ
  Server Members Intent を有効化（[ADR 0027](../adr/0027-allowed-roles.md)）。録音中のテキストチャットを議事録に含めるときは
  Message Content Intent を有効化（[ADR 0044](../adr/0044-chat-in-minutes.md)）。bot が使う Intent は
  `GUILD_VOICE_STATES`、`GUILD_MESSAGES`、`MESSAGE_CONTENT`。
- **招待 URL（OAuth2 → URL Generator）**: スコープ `bot` と `applications.commands`。Bot 権限は
  View Channels / Connect / Speak（録音する VC に対して。Speak が無いと `InsufficientPermissionException` で接続できないことがある）。スラッシュコマンドの登録に `applications.commands` が必要。
- **Web ログイン用 OAuth**（Web を使う場合）: リダイレクト URI に `<VORELIS_PUBLIC_BASE_URL>/api/v1/auth/discord/callback` を登録し、
  `VORELIS_DISCORD_CLIENT_ID` / `VORELIS_DISCORD_CLIENT_SECRET` を設定する（README の管理 API の節）。
- 録音対象の VC に bot が Connect できる権限があること。

## 6. `--check`

```bash
set -a; . ./.env; set +a
./gradlew :apps:bot:run --args=--check          # JAVA_HOME は Java 25
# または: docker compose run --rm bot --check
```

出力例:

```
[OK] config - guild=123 segment=60s spool=./spool
[OK] dave-native - max protocol version 1
[OK] database-migrations - 9 applied, none pending
[SKIP] s3-bucket - VORELIS_S3_BUCKET is not set
[OK] spool-directory - write/fsync/delete succeeded in ./spool
[OK] database-read - processing_jobs (jobs), audit_logs readable
[SKIP] discord-token - set VORELIS_CHECK_DISCORD=1 to call GET /users/@me
OK 5 / WARN 0 / FAIL 0 / SKIP 2
```

FAIL が 0（終了コード 0）になるまで次へ進まない。トークンだけ先に確認したいときは `VORELIS_CHECK_DISCORD=1` を付ける
（`GET /users/@me` を 1 回呼ぶ。ゲートウェイには接続しない）。

## 7. 実接続での確認項目

### 自動で確認する（推奨）

```sh
bash scripts/first-connection.sh
```

`.env` を読み、スタック起動 → VC 参加待ち → 発話待ち → bot 停止 → ミックス完了 →
S3 から `mixed.ogg` 取得 → `ffprobe` で Opus と長さを確認、までを実行する。
途中で人が必要なのは「対象 VC に参加して話す」ことだけ（詳細は [ADR 0040](../adr/0040-first-connection-script.md)）。
既にポリシーが設定済みの Guild では、`VORELIS_AUTO_START` では上書きされない。
Web の Channels 画面か `/record auto enable` で有効にしてから実行する。

### 手動で確認する

テスト用の VC・同意済みの参加者 2 名程度で行う。`docker compose --profile bot up -d bot` で起動する。

| 項目 | 期待 |
| --- | --- |
| 起動 | ログに「Bot stopped with an error」が出ない。スラッシュコマンド `/record` が表示される |
| `/record start` | 応答が返り、bot が VC に参加する。`recording_sessions.status` が `RECORDING` |
| 発話 | 参加者の発話中にエラーが出ない（DAVE の復号に失敗しない）。同意前の音声は保存されない |
| 60 秒 | セグメント長（既定 60 秒）の経過後、`recording_segments` に行が増える |
| spool | `VORELIS_SPOOL_DIR` にセグメントが書かれ、worker のアップロード後に消える。S3 にオブジェクトが現れる |
| ジョブ | `processing_jobs` が `PENDING` → 完了へ進み、失敗が溜まらない |
| `/record stop` | 状態が `FINALIZING` → `PROCESSING` → `COMPLETED` に遷移する |
| ミックス | エクスポートが生成され、Ogg Opus として再生できる（ダウンロード URL で確認） |
| 文字起こし | STT を有効にしている場合、transcripts が作成される |
| Web | 一覧・詳細・再生・文字起こしが表示される（OAuth ログインができる） |
| 監査 | `audit_logs` に consent / ログイン / ダウンロードが記録され、Web の監査画面に出る |

## 8. 切り分け

| 症状 | 確認 |
| --- | --- |
| `--check` の `config` が FAIL | メッセージの変数名を確認（ID は正の整数、秒数は範囲内） |
| `dave-native` が FAIL | Java 25 と `--enable-native-access=ALL-UNNAMED`、CPU アーキテクチャ（Docker は linux/amd64） |
| `database-migrations` が FAIL | 「pending」→ 手順 2。「failed」→ `flyway_schema_history` を確認し手動で対処（自動修復はしない） |
| DB に接続できない | `VORELIS_DB_HOST`（compose 内は `mariadb`）、ポート、パスワード、healthy か |
| `s3-bucket` が FAIL | バケット名・リージョン・エンドポイント・`AWS_*` 資格情報。403 は権限、404 はバケット無し |
| `spool-directory` が FAIL | ディレクトリの所有者（コンテナのユーザー 10001）、容量、読み取り専用マウント |
| `discord-token` が FAIL（401） | トークンの再発行・コピー漏れ（前後の空白） |
| VC に入れない / 音声が来ない | bot の Connect 権限、チャンネル ID、ゲートウェイの接続ログ。DAVE のネゴシエーション失敗は `dave-native` では検出できない |
| セグメントが増えない | 同意（`/record consent`）の有無、`/record status` |
| spool が溜まる | worker の起動・S3 の疎通・`processing_jobs` の失敗 |

## 9. ロールバック

- 録音を止める: `/record stop` か `docker compose --profile bot stop bot`（猶予 45 秒で確定処理）。
- 自動録音を止める: `/record auto disable`、`VORELIS_AUTO_START=false`。
- 録音データを消す: Web / API の録音削除（S3 と DB を削除）。spool の残りは worker のアップロード後に消えるか、手動で削除する。
- トークンが漏れた疑い: Developer Portal で直ちに再発行する。
- スキーマの自動ロールバックは無い。必要なら起動前にバックアップ（`mariadb-dump`）を取っておく。
