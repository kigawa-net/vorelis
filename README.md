# Vorelis

Preserve every conversation.

Discord のボイスチャンネル会話を録音・保存するセルフホスト型システム。
Phase 01 では DAVE 音声の受信、話者別の Opus パケット保存、保存済みセッションの Ogg Opus ミックスを実装した。
Phase 02 では MariaDB の永続化基盤とジョブキュー、音声セグメントのローカルスプールと S3 保存を実装している。

- 要件・基本設計: 別途管理（このリポジトリには未収録）
- 検証結果: [docs/adr/0001-dave-receive-spike.md](docs/adr/0001-dave-receive-spike.md)
- 音声結合の設計: [docs/adr/0002-audio-mixing.md](docs/adr/0002-audio-mixing.md)
- 永続化とジョブキューの設計: [docs/adr/0003-persistence-and-job-queue.md](docs/adr/0003-persistence-and-job-queue.md)
- セグメントの保存と転送の設計: [docs/adr/0004-storage-layout.md](docs/adr/0004-storage-layout.md)
- ジョブワーカーの設計: [docs/adr/0005-worker-loop.md](docs/adr/0005-worker-loop.md)
- Docker Compose と Helm による配備: [配備ガイド](deploy/README.md)
- Web 管理画面の設計: [docs/adr/0010-web-ui.md](docs/adr/0010-web-ui.md)
- 録音コマンドと同意管理: [docs/adr/0017-consent-and-commands.md](docs/adr/0017-consent-and-commands.md)
- 保存形式: [docs/specs/opuspack-v0.md](docs/specs/opuspack-v0.md)

## ドキュメント

- [アーキテクチャ概要](docs/architecture/overview.md) — 構成・データフロー・検証・制約
- [実環境の検証](docs/operations/first-connection.md) — `scripts/first-connection.sh` で VC 参加から再生確認まで
- [Kubernetes への配備](docs/operations/kubernetes.md) — kigawa-net-k8s の `vorelis/`（ArgoCD）
- [ドキュメント一覧](docs/README.md) — ADR 40 件と運用手順
- [初回の実接続](docs/operations/first-connection.md) / [監視と SLO](docs/operations/monitoring.md) / [バックアップ](docs/operations/backup-restore.md)

## 構成

```
apps/api/         Guild 単位で録音を閲覧する管理 API（Ktor）
apps/bot/         指定した VC を録音し、転送と確定のジョブを投入
apps/spike-bot/   受信スパイク（JDA + JDAVE）
apps/worker/      セグメント転送、録音の確定、ミックスのジョブを処理
web/              録音の一覧・詳細・音声ダウンロードを提供する管理画面
modules/audio-codec/  OpusPack の読み書きと Ogg Opus 出力
modules/audio-ffmpeg/ FFmpeg を使った話者別音声のミックス
modules/authentication/ Discord OAuth2 と署名付きセッション
modules/persistence-mariadb/  MariaDB の録音メタデータ永続化とジョブキュー
modules/storage-api/    ローカルと S3 が共有する ObjectKey
modules/storage-local/  再起動から復旧できる音声セグメントの一時保存
modules/storage-s3/     S3 ストレージとローカルスプールからの転送
docs/adr/         設計判断の記録
docs/specs/       保存形式などの仕様
```

## 必要なもの

- JDK 25（libdave-jvm が FFM を使うため）
- Kotlin 2.2 は JVM 24 までのバイトコードしか出力しないため、コンパイルターゲットは 24、
  実行は JDK 25。Gradle の依存解決は Java 25 の variant を選ぶ。
- `--mux` には `libopus` エンコーダー付きの `ffmpeg` が PATH 上に必要。
  E2E テストには `ffprobe` も必要。

## 検証

```bash
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
./gradlew build        # コンパイルとテスト
./gradlew :apps:spike-bot:run --args=--check-dave
# => DAVE native loaded (max protocol version: 1)
```

`--check-dave` は Discord に接続せず、libdave のネイティブライブラリのロードと
プロトコルバージョンの取得だけを行う。

### 自己診断 `--check`（bot）

```bash
./gradlew :apps:bot:run --args=--check
```

Discord に接続せず、設定・DAVE native・DB（Flyway の未適用検出、適用はしない）・S3・スプール書き込み・
`processing_jobs` / `audit_logs` の読み取りを順に検証し、OK / WARN / FAIL / SKIP と集計を表示する。
FAIL があれば終了コード 1。秘密は出力しない。`VORELIS_CHECK_DISCORD=1` のときだけ `GET /users/@me` でトークンを検証する。
詳細は [ADR 0029](docs/adr/0029-doctor.md)、実接続の手順は [初回接続 runbook](docs/operations/first-connection.md)。

## 録音コマンドと同意

bot は Guild にスラッシュコマンド `/record` を登録する。応答は本人にだけ見える（ephemeral）。

| コマンド | 内容 | 権限 |
| --- | --- | --- |
| `/record start [channel]` | 録音を開始する。`channel` 省略時は**実行者の参加している VC**、それが無ければ `VORELIS_CHANNEL_ID`。録音中なら状態を返すだけ | **サーバー管理、または VC に在室していること** |
| `/record stop` | 録音を停止して確定処理を開始する | **サーバー管理、または VC に在室していること** |
| `/record status` | 録音状態と同意済み人数を表示する | サーバー管理（管理者も可） |
| `/record consent` | 自分の音声の録音・保存に同意する | 誰でも（本人のみ） |
| `/record revoke` | 同意を取り消す。以降の音声は保存されない | 誰でも（本人のみ） |
| `/record auto enable [channel]` | 自動録音を有効にする。`channel` を指定すると対象をそのチャンネルだけにする | サーバー管理（管理者も可） |
| `/record auto disable` | 自動録音を無効にする | サーバー管理（管理者も可） |
| `/record auto status` | 自動録音の設定（有効/対象/最小人数/遅延/最大時間）を表示する | サーバー管理（管理者も可） |

**同意していないユーザーの音声は保存しない。** 同意は Guild とユーザーごとに永続し、撤回は次のパケットから有効になる。

| 環境変数 | 既定 | 内容 |
| --- | --- | --- |
| `VORELIS_CONSENT_DEFAULT` | `required` | `granted` にすると**全員同意**とみなし、`/record revoke` で拒否した人だけ除外する（オプトアウト）。既定は明示同意が必要 |
| `VORELIS_AUTO_START` | `false` | `true` のとき、Guild の自動録音ポリシーが未設定なら有効な既定ポリシーを作る（`VORELIS_CHANNEL_ID` があればその VC、無ければ全 VC が対象）。それ以外はコマンドで開始する |

### 自動録音ポリシー

VC に人が来たら自動で録音を開始し、無人になったら停止する（[ADR 0020](docs/adr/0020-auto-recording-policy.md)）。
**既定は無効**で、ポリシーが無い Guild は手動コマンドのみ。ポリシーは `recording_policies.settings`（JSON）に保存する。
`channel_id` が NULL の行が Guild 既定、チャンネルの行は上書きするキーだけを持つ。

| キー | 既定 | 内容 |
| --- | --- | --- |
| `enabled` | `false` | 自動録音の有効化 |
| `targetChannels` | `[]` | 対象チャンネル（空は除外以外のすべて） |
| `minimumMembers` | `1` | 開始に必要な人数（bot と `excludedUsers` は数えない） |
| `startDelaySeconds` | `10` | 人数条件を満たし続けてから開始するまでの秒数 |
| `stopDelaySeconds` | `30` | 無人が続いてから停止するまでの秒数 |
| `excludedChannels` | `[]` | 除外チャンネル |
| `excludedUsers` | `[]` | 人数に数えないユーザー |
| `maximumDurationSeconds` | 無制限 | 1 回の録音の最大秒数 |
| `allowedRoleIds` | `[]` | 人数に数える Discord ロール ID（空は全員。指定すると、いずれかのロールを持つ参加者だけ数える） |

退出と参加を繰り返すとタイマーはリセットされる。VC は同時に 1 つだけ録音する。

ポリシーの対象外（無効・対象外・除外チャンネル）で手動録音している場合も、その VC の人数が 0 の状態が
`stopDelaySeconds` 続けば自動で停止する。`maximumDurationSeconds` は自動録音の対象チャンネルだけに適用する
（[ADR 0042](docs/adr/0042-empty-channel-auto-stop.md)）。


Allowed Roles の設定例（ロール `111…` または `222…` を持つ人だけで開始・停止を判定する。API の `PUT /guilds/{id}/policies` で設定できる。Web 画面では未対応）:

```json
{ "settings": { "enabled": true, "allowedRoleIds": ["111111111111111111", "222222222222222222"] } }
```

ロール変更をリアルタイムに反映するには Bot の Developer Portal で Server Members Intent を有効にし、`GUILD_MEMBERS` を要求する必要がある（[ADR 0027](docs/adr/0027-allowed-roles.md)）。
再起動時に状態は復元せず、起動時の人数から数え直す。

## Web 管理画面

- `/live`（Live sessions）: 録音中・接続中のセッションを 10 秒ごとに自動更新で表示（経過時間は 1 秒ごと、手動更新あり）。タブタイトルには受信停止（`⚠ N 停止`）と後処理の停滞（`⚠ N 処理停止`、両方あれば `・` で連結）を出す。チャンネルリースを持つ bot がいない録音は「保持なし」と表示する（自然回復しない。運用は [ADR 0051](docs/adr/0051-orphaned-live-sessions.md)）。録音詳細では「後処理を開始」で手動で仕上げに進められる
- 停滞バナー: どのページでも後処理が止まった録音があれば画面上部に警告を出し、Guild 別の件数リンク（最大 3 Guild＋残り Guild 数）で `?status=stuck` の録音一覧へ移動する。保持者のいない録音中セッションがあれば別の警告を出し、Guild 別の件数リンクで `/live` へ移動する（どちらも 30 秒ごとの `/api/v1/stuck` と `/api/v1/live` の確認結果で、追加リクエストは無い）。Recordings ナビにも件数バッジ、タブタイトルにも `⚠ N 処理停止` や `⚠ N 保持なし` が付く（`/live` のタイトルは Live 画面が所有）。失敗しても表示は消えるだけでナビゲーションは壊れない
- `/transcripts`（Transcripts）: 文字起こしのある録音の一覧と録音詳細へのリンク
- `/settings`（Settings）: バージョン・保持期間・文字起こし・議事録・Webhook・メトリクス・録音パラメータの**読み取り専用**表示。値は環境変数で設定し、画面からは変更できない（API プロセスの環境変数を表示。[ADR 0032](docs/adr/0032-settings-view.md)）


Docker Compose で起動する場合は、作業ツリーのルートで次を実行してブラウザーで
`http://localhost:8081` を開く。API の直接アクセスは `http://localhost:8080`。

```sh
cp .env.example .env
docker compose up --build --wait
```

Web を開発する場合は Node.js 22.13 以上の 22 系または Node.js 24 以上を用意する。
ポート 8080 で API が稼働している状態で、作業ツリーのルートから次を実行して
`http://localhost:5173` を開く。

```sh
cd web
npm ci
npm run dev
```

Vite は `/api` と `/healthz` を API に転送する。Cookie 認証に使う公開 URL の設定は
[配備ガイド](deploy/README.md#vite-開発サーバー)を参照。実サービスへの接続を伴わない
Web の検証は `web/` で `npm run typecheck && npm test && npm run build` を実行する。

## MariaDB 永続化

`MariaDbPersistence.open()` は `VORELIS_DB_HOST`（既定値 `localhost`）、`VORELIS_DB_PORT`（既定値 `3306`）、
`VORELIS_DB_NAME`、`VORELIS_DB_USER`、`VORELIS_DB_PASSWORD` を読み込み、起動時に Flyway を実行する。
接続先の DB を事前に作成し、スキーマ更新権限を持つユーザーを指定する。

MariaDB 統合テストには Docker が必須。Testcontainers が MariaDB 11.8 を起動する。
Docker が利用できない環境では統合テストをスキップする。

```bash
docker info
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :modules:persistence-mariadb:test
```

既存データがある DB へのアップグレード（V5 / V8 / V10）は `MigrationUpgradeTest` が検証する
（Flyway `target` で旧スキーマを作ってデータを入れ、最新へ migrate して validate。ADR 0036）。
`./gradlew :modules:persistence-mariadb:test --tests '*MigrationUpgradeTest*'` で単独実行できる。

## 音声セグメントのストレージ

`LocalSpool(root)` は確定したセグメントを再起動後の `list()` で復元する。
`S3SegmentStorage.open()` は `VORELIS_S3_BUCKET`、`VORELIS_S3_REGION`（または `AWS_REGION`）、
任意の `VORELIS_S3_ENDPOINT` を読み込む。エンドポイントを指定すると、既定でパス形式の URL を使う。
認証情報は AWS SDK の既定チェーンで解決する。環境変数で渡す場合は `AWS_ACCESS_KEY_ID` と
`AWS_SECRET_ACCESS_KEY`、一時資格情報の場合は `AWS_SESSION_TOKEN` も設定する。
接続先のバケットは事前に作成する。

`SpoolUploader.uploadPending()` は S3 への保存を確認したセグメントをスプールから削除する。
失敗した転送はスプールに残り、次回の呼び出しで再試行できる。
録音ワーカー用のスプールでは、S3 保存と DB 登録をまとめて行う `UPLOAD_SEGMENT` を使う。

S3 統合テストには Docker が必要。Testcontainers が `localstack/localstack:4.9.2` を起動し、
実ファイルの転送、署名付き URL の HTTP GET、条件付き PUT、部分失敗後の再試行を検証する。
Docker が利用できない環境では S3 統合テストをスキップする。

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :modules:storage-api:test :modules:storage-local:test :modules:storage-s3:test
```

## 録音 bot

MariaDB と、ワーカーが読み書きできる共有スプールを用意する。Discord 側では bot を対象サーバーに
招待し、対象ボイスチャンネルの閲覧と接続を許可する。起動後に指定した VC に参加して録音を開始する。

| 環境変数 | 用途・既定値 |
| --- | --- |
| `VORELIS_TOKEN` | 必須。Discord bot トークン |
| `VORELIS_GUILD_ID` | 省略可。指定すると**その Guild だけ**を扱う。未設定なら Bot が参加している**全 Guild** を扱う（Guild ごとに 1 録音まで） |
| `VORELIS_CHANNEL_ID` | 省略可。既定の VC の ID（未設定ならコマンド実行者の VC を使う） |
| `VORELIS_DB_NAME`, `VORELIS_DB_USER`, `VORELIS_DB_PASSWORD` | 必須。DB 名、ユーザー、パスワード |
| `VORELIS_DB_HOST`, `VORELIS_DB_PORT` | DB 接続先。既定は `localhost`、`3306` |
| `VORELIS_SPOOL_DIR` | スプールのルート。既定は `./spool`。bot と worker で同じディレクトリを指定 |
| `VORELIS_SEGMENT_SECONDS` | セグメントの長さ（正の整数秒）。既定は `60` |
| `VORELIS_RECONNECT_ATTEMPTS` | 録音中に VC が切断されたときの再接続の試行回数（0〜1000）。既定は `10`。使い切ると録音済み分を確定して終了 |
| `VORELIS_RECONNECT_INITIAL_MS` | 再接続の初回待機（ミリ秒）。以後 2 倍、上限 60 秒。既定は `2000`。詳細は [ADR 0022](docs/adr/0022-reconnect-and-gaps.md) |
| `VORELIS_GAP_MIN_MILLIS` | RTP シーケンスの飛びを欠損（gap）として記録する最小の長さ（ミリ秒、0〜3600000）。既定は `100`。これ未満は記録しない。詳細は [ADR 0023](docs/adr/0023-packet-loss-gaps.md) |
| `VORELIS_INSTANCE_ID` | 録音リースの所有者 ID（1〜200 文字）。既定はホスト名 + PID + 乱数。複数の bot で重複させない。詳細は [ADR 0035](docs/adr/0035-multi-vc-leases.md) |
| `VORELIS_LEASE_TTL_SECONDS` | 録音リースの有効期間（3〜3600 秒）。既定は `30`。TTL/3 ごとに更新する |
| `VORELIS_SPOOL_QUEUE` | 完成セグメントの書き込み待ちキュー容量（1〜100000）。既定は `64`。満杯なら受信側が待つ（破棄しない）。詳細は [ADR 0031](docs/adr/0031-async-segment-sink.md) |

環境変数を設定してリポジトリのルートから起動する。

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :apps:bot:run
```

サービスとして起動する場合は、配布用スクリプトで JVM が直接 SIGTERM・SIGINT を受け取れる。
停止時は受信を止め、残りの音声をスプールへ保存してから確定ジョブを投入する。

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :apps:bot:installDist
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 apps/bot/build/install/bot/bin/bot
```

録音パイプラインは Discord に接続せず、テストパケットと Docker 上の MariaDB 11.8 で検証できる。
セグメント境界と運用上の制約は [ADR 0007](docs/adr/0007-bot-recording-pipeline.md) を参照。

### 複数 VC

同一 Guild の複数 VC を同時に録音するには、**Bot アカウントごとに 1 プロセス・1 VC** で起動する
（同じ Bot アカウントは 1 Guild で 1 つの VC にしか接続できない）。プロセス同士は DB のチャンネル単位のリース
（`recording_leases`）で調整し、同じ VC を二重に録音しない。リースを取れない VC は、コマンドでは
「他のインスタンスが録音中」と拒否され、自動録音ではスキップされる（他に条件を満たす VC があればそちらを選ぶ）。

compose の例（bot を 2 つ、別トークン・別 VC。DB・スプールは共有）:

```bash
# .env
VORELIS_GUILD_ID=<サーバー ID>
VORELIS_TOKEN=<Bot A のトークン>      VORELIS_CHANNEL_ID=<VC 1 の ID>
VORELIS_TOKEN_2=<Bot B のトークン>    VORELIS_CHANNEL_ID_2=<VC 2 の ID>
# 任意: VORELIS_INSTANCE_ID=bot-1  VORELIS_INSTANCE_ID_2=bot-2  VORELIS_LEASE_TTL_SECONDS=30

docker compose --profile bot --profile bot2 up -d
```

Helm では `bot.additional` に 2 つ目以降を並べる。各要素は `name`、`channelId`、`secretName`
（キー `VORELIS_TOKEN` を持つ Secret）を指定する。1 アカウント 1 Deployment で起動し、
`guildId` や録音パラメータは省略すると `bot` の値を継承する。

```yaml
bot:
  enabled: true
  guildId: "<サーバー ID>"
  channelId: "<VC 1 の ID>"
  additional:
    - name: bot-2
      channelId: "<VC 2 の ID>"
      secretName: vorelis-bot-2
```

両方の Bot を対象サーバーに招待し、それぞれの VC の閲覧と接続を許可する。`/record start` は押したコマンドを受けた
Bot が自分で録音する。所有インスタンスが異常終了すると、そのリースは最大 `VORELIS_LEASE_TTL_SECONDS` 秒残り、
その間その VC は別インスタンスからも録音できない。

### 負荷試験

録音経路（受信 Channel → SegmentRecorder → spool 書き込み）の合成負荷試験。通常の `./gradlew build` には含まれない。
詳細・合格基準・結果は [ADR 0024](docs/adr/0024-load-testing.md)。

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :apps:bot:loadTest -Pspeakers=20 -Pminutes=10
# 任意: -Pspeedup=20（実時間の何倍で送るか。0 で無制限） -Pheap=512m
#       -Pqueue=64（書き込みキュー容量） -Pasync=false（ADR 0031 以前の同期書き込みと比較）
```

結果は標準出力と `apps/bot/build/reports/loadtest/result.txt`。

## ジョブワーカー

作成済みの MariaDB データベースと S3 バケットを指定し、スプールを書き込むプロセスと
同じディレクトリを参照できる状態で起動する。キューにはスプールへの保存が完了した
セグメントを `UPLOAD_SEGMENT` として登録する。ペイロードの 5 項目はすべて必須。

```json
{"objectKey":"<key>","trackId":"<uuid>","startMillis":0,"endMillis":0,"packetCount":0}
```

ワーカーは S3 に条件付き PUT を行い、`recording_segments` に登録してから
スプールファイルを削除する。

録音終了後、bot は最後の `UPLOAD_SEGMENT` を投入し、セッションを `FINALIZING` にして
`FINALIZE_RECORDING` を投入する。ペイロードは `{"sessionId":"<uuid>"}`。
ワーカーは同じセッションのアップロードが `PENDING` または `RUNNING` の間はバックオフし、
該当ジョブがなくなるとセッションを `PROCESSING` に移して `MIX_AUDIO` を投入する。
`MIX_AUDIO` は `recording_segments` を基に S3 から全話者の OpusPack を取得し、
FFmpeg で 1 本の Ogg Opus にまとめる。
出力を S3 の `<guild>/<channel>/<session>/exports/mixed.ogg` に保存し、DB の
`recording_exports` に登録してからセッションを `COMPLETED` にする。

ミックスを担当するワーカーでは `ffmpeg` を PATH に置く。
再試行時の動作と制約は [ADR 0006](docs/adr/0006-finalize-and-mix.md) を参照。

| 環境変数 | 用途・既定値 |
| --- | --- |
| `VORELIS_DB_NAME`, `VORELIS_DB_USER`, `VORELIS_DB_PASSWORD` | 必須。DB 名、ユーザー、パスワード |
| `VORELIS_DB_HOST`, `VORELIS_DB_PORT` | DB 接続先。既定は `localhost`、`3306` |
| `VORELIS_S3_BUCKET` | 必須。保存先のバケット |
| `VORELIS_S3_REGION` または `AWS_REGION` | いずれか必須。S3 リージョン |
| `VORELIS_S3_ENDPOINT` | 任意。S3 互換サービスのエンドポイント |
| `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN` | 環境変数で AWS 認証情報を指定する場合。トークンは一時資格情報で使用 |
| `VORELIS_SPOOL_DIR` | スプールのルート。既定は `./spool` |
| `VORELIS_WORKER_PARALLELISM` | ワーカーあたりの同時実行数。既定は `4` |
| `VORELIS_WORKER_CLAIM_LIMIT` | 1 回に取得する上限。既定は `4` |
| `VORELIS_WORKER_LEASE_MS` | リース期間（ミリ秒）。既定は `30000` |
| `VORELIS_WORKER_POLL_MS` | キューが空のときのポーリング間隔（ミリ秒）。既定は `1000` |
| `VORELIS_WORKER_SHUTDOWN_MS` | 終了時に実行中の処理を待つ時間（ミリ秒）。既定は `30000` |
| `VORELIS_RETENTION_DAYS` | 任意。録音を終了から何日残すか。既定は `0`（自動削除しない）。正の値で、期限切れの録音を削除するジョブを定期的に登録する |
| `VORELIS_RETENTION_SWEEP_SECONDS` | 任意。保持期間の判定を行う間隔（秒）。既定は `3600`。`VORELIS_RETENTION_DAYS` が `0` のときは使われない |
| `VORELIS_WEBHOOK_URL` | 任意。録音の完了・削除を署名付き POST で通知する送信先。未設定なら無効。`https` のみ（`localhost` は `http` 可） |
| `VORELIS_WEBHOOK_SECRET` | `VORELIS_WEBHOOK_URL` を設定する場合は必須。署名鍵（32 バイト以上） |
| `VORELIS_WEBHOOK_TIMEOUT_SECONDS` | 任意。Webhook のタイムアウト（秒）。既定は `10`、範囲は `1`〜`120` |

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :apps:worker:run
```

サービスとして実行する場合は、配布用スクリプトを使うとワーカーの JVM が直接
SIGTERM・SIGINT を受け取れる。

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :apps:worker:installDist
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 apps/worker/build/install/worker/bin/worker
```

ワーカーの統合テストは Docker 上で MariaDB 11.8 と LocalStack 4.9.2 を同時に起動する。
ミックスの統合テストには `ffmpeg` と `ffprobe` も必要。

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :apps:worker:test
```

## 受信スパイクの実接続（未検証）

```bash
VORELIS_TOKEN=... VORELIS_GUILD_ID=123 VORELIS_CHANNEL_ID=456 \
  ./gradlew :apps:spike-bot:run
```

VC に参加して録音を開始し、`recordings/session-*/<user-id>/000001.opuspack` に保存する。
Ctrl-C で停止する。Discord への実接続、DAVE のネゴシエーション、実音声のデコードは
まだ検証していない。

## Ogg Opus への音声結合

```bash
./gradlew :apps:spike-bot:run --args="--mux recordings/session-xxx out.ogg"
```

話者ごとの音声を 48 kHz ステレオ PCM にデコードし、各話者の先頭パケットの
`sessionMillis` に合わせて重ね、1 本の Ogg Opus に書き出す。同時発話は同じ時間に再生される。
PCM の加算結果が ±1.0 を超えたサンプルはクリップする。

出力には `users`（入力話者数）、`packets`（有効パケット数）、`samples`（ステレオフレーム数）、
`clipped`（クリップしたチャンネル単位のサンプル数）、`silent`（ミックスが無音か）を表示する。
有効パケットが 0 件のセッションは 20 ms の無音を出力する。

## 既知の制約

- 入力は 20 ms の Opus パケットを前提とする。話者ごとのセッション開始時刻を基準に、
  無送信区間は無音で埋める（`preserveGaps`）。パケット欠損・重複・順序逆転はカウントのみで、
  欠損した音声そのものは復元できない。話者間の時刻合わせは記録した `sessionMillis` に依存する。
- `--mux` は話者単位のパケットを一時ファイルに展開し、ミックス用 PCM は 256 MiB まで
  メモリ、それを超えるとディスク（`mmap`）に置く。長時間セッションでは一時ディスクの消費が大きい
  （PCM と ffmpeg 入力で録音時間あたり約 2 倍）。RIFF WAV の 4 GiB 上限はなくした。
- 欠損・重複・順序逆転はカウントのみで、OpusPack には欠損レコードを書いていない。
- 録音は 1 プロセス 1 VC。複数 VC は Bot アカウントごとに別プロセスで運用する（[複数 VC](#複数-vc)、[ADR 0035](docs/adr/0035-multi-vc-leases.md)）。Helm では `bot.additional` で複数 Deployment をまとめて配備できる。Bot アカウントのシャーディングは未対応。
- DAVE 実装は libdave-jvm 0.2.0。JDAVE は受信パケットの復号が失敗する不具合があるため採用していない。

## 管理 API（Phase 04）

MariaDB とエクスポート用の S3 バケットを用意し、環境変数を設定して Ktor API を起動する。
Discord アプリのリダイレクト URI には
`<VORELIS_PUBLIC_BASE_URL>/api/v1/auth/discord/callback` を登録する。

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :apps:api:run
curl -i http://localhost:8080/healthz
```

| 環境変数 | 説明 |
| --- | --- |
| `VORELIS_API_PORT` | 待ち受けポート。既定は `8080` |
| `VORELIS_PUBLIC_BASE_URL` | 必須。例 `https://api.example.com`。公開オリジンを指定 |
| `VORELIS_API_SECURE_COOKIES` | 任意。既定は公開 URL が HTTPS なら `true`、HTTP なら `false` |
| `VORELIS_DISCORD_CLIENT_ID`, `VORELIS_DISCORD_CLIENT_SECRET` | 必須。Discord OAuth2 アプリの資格情報 |
| `VORELIS_SESSION_SECRET` | 必須。UTF-8 で 32 バイト以上のランダムな秘密値。複数インスタンスで同じ値を使用 |
| `VORELIS_DB_NAME`, `VORELIS_DB_USER`, `VORELIS_DB_PASSWORD` | 必須。MariaDB 接続情報 |
| `VORELIS_DB_HOST`, `VORELIS_DB_PORT` | 既定は `localhost`、`3306` |
| `VORELIS_S3_BUCKET` | 必須。エクスポートが保存される既存のバケット |
| `VORELIS_S3_REGION` または `AWS_REGION` | いずれか必須。S3 リージョン |
| `VORELIS_S3_ENDPOINT` | 任意。S3 互換サービスの URL。ダウンロードするクライアントから到達可能な URL を指定 |
| `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN` | AWS SDK の既定の認証チェーンを使用。環境変数で渡す場合は必要な値を設定 |
| `VORELIS_RATE_LIMIT_PER_MINUTE` | 任意。認証済みセッションユーザーごとの上限（req/分）。既定は `60` |
| `VORELIS_RATE_LIMIT_ANON_PER_MINUTE` | 任意。未認証クライアント（IP ごと）の上限（req/分）。既定は `120` |
| `VORELIS_TRUSTED_PROXY_HOPS` | 任意。API の前段にある信頼できるリバースプロキシの段数。既定は `0`（`X-Forwarded-For` を信用せず直接の接続元 IP を使う） |

`/healthz` と `/metrics` 以外はレート制限の対象で、超過すると `429` と `Retry-After`（秒）、
`{"error":{"code":"rate_limited",...}}` を返す。カウンターはプロセス内のみ（単一インスタンス前提）。
ログイン成功・ダウンロード URL 発行・権限外アクセスは `audit_logs` に記録される。サーバー管理権限のあるユーザーは `GET /api/v1/guilds/{guildId}/audit-logs` と Web の `/audit-logs` 画面で閲覧できる（[ADR 0021](docs/adr/0021-audit-log-view.md)）。
詳細は [ADR 0016](docs/adr/0016-rate-limit-and-audit.md)。

`GET /api/v1/auth/discord/login?redirect=/` で Discord ログインを開始する。
`redirect` は公開オリジン内のルート相対 URL で、既定は `/`。ログイン後に発行される
Cookie、または同じセッショントークンを入れた `Authorization: Bearer` で読み取り API を呼び出す。
ブラウザからは `POST /api/v1/auth/logout` で Cookie を削除する。

| GET | 取得内容 |
| --- | --- |
| `/healthz` | プロセスの稼働状況（認証不要） |
| `/metrics` | Prometheus 形式のメトリクス。`VORELIS_METRICS_TOKEN` が未設定なら 404。設定時は `Authorization: Bearer <token>` または `X-Metrics-Token` が必要（不一致は 401） |
| `/api/v1/me` | Discord の `userId`、サーバー管理権限のある Guild の `manageGuildIds`、登録済み所属 Guild の `guilds`（内部 UUID、Discord ID、名前）、従来の `guildIds`（内部 UUID） |
| `/api/v1/recordings?guildId=...&limit=...&offset=...&status=...&hasTranscript=...&stuck=...&silent=...` | 録音一覧。limit は 1–100（既定 100）、offset は 0 以上（既定 0）。任意の `status` はカンマ区切りの録音状態（例 `RECORDING,PROCESSING`、大文字小文字不問）、`hasTranscript=true\|false` は文字起こしの有無、`stuck=true\\|false` は後処理が停滞した録音（終了から 15 分超で実行待ちジョブが無い `FINALIZING` / `PROCESSING`）の有無で絞り込み（[ADR 0048](docs/adr/0048-stuck-filter.md)）、`silent=true\\|false` はトラックがあるのにセグメントが無い完了録音（音声の取りこぼし）の有無で絞り込む（[ADR 0052](docs/adr/0052-silent-recordings.md)）。不正値は `400`（[ADR 0028](docs/adr/0028-live-and-transcripts.md)） |
| `/api/v1/stuck` | セッション所属 Guild を横断した後処理の停滞一覧（最古の終了順、最大 100 件）。停滞の定義は `/recordings?stuck=true` と同じ（[ADR 0048](docs/adr/0048-stuck-filter.md)）。各項目は `id` / `guildId` / `guildName` / `channelId` / `channelName` / `status` / `endedAt`。Web は全ページ共通のバナー（「処理が止まった録音が N 件」）に使う |
| `/api/v1/search?guildId=&q=&limit=&offset=` | 文字起こしセグメントの全文検索（部分一致）。**Guild メンバーなら閲覧可**（管理権限は不要）で、非メンバーは `403`。`q` は前後の空白を除いて 1–100 文字（範囲外は `400`）、`limit` は 1–100（既定 50）、`offset` は 0 以上。`offset+limit` は上限 `VORELIS_SEARCH_MAX_RESULTS`（既定 200）で切り詰める。新しい録音順。返り値は `{ query, results: [{ recordingId, transcriptId, segmentId, startMillis, endMillis, text, userId }] }`。索引は効かない（[ADR 0025](docs/adr/0025-full-text-search.md)） |
| `/api/v1/search/summaries?guildId=&q=&limit=&offset=` | 保存済み議事録（`summaries.text`）の全文検索（部分一致）。権限・ページング・上限は `/search` と同じ。返り値は `{ query, results: [{ recordingId, transcriptId, summaryId, excerpt, model, createdAt }] }` で、`excerpt` は一致箇所の前後を含む抜粋（最大 300 字）。全文は `GET /recordings/{id}/summary` で取得する |
| `/api/v1/recordings/{id}` | 録音メタデータ、参加者、トラック、セグメント数、エクスポート、欠損（`gaps` / `gapSummary`、下記）、後処理ジョブの進行（`jobs`） |
| `POST /api/v1/recordings/{id}/requeue` | 停滞・恒久失敗した後処理ジョブを再投入する。202 と `{ "status": "accepted", "queued": ["MIX_AUDIO"] }`。実行中ジョブがある／状態が対象外（録音中・失敗済み）のときは `409 nothing_to_requeue`。冪等キーは既存ジョブのものを再利用するのでジョブは増えない（[ADR 0049](docs/adr/0049-requeue-processing.md)） |
| `/api/v1/recordings/{id}/exports/{exportId}/download` | 5 分間有効な署名付き URL（JSON の `url`）。`?disposition=attachment` で添付ファイルとして取得 |
| `GET /api/v1/settings` | サーバー設定の読み取り専用ビュー（**認証のみ必要**、Guild 権限は不要）。`version` / `retention`（`enabled` `days` `sweepSeconds`）/ `stt` / `summary`（`enabled`）/ `webhook`（`configured`）/ `metrics`（`enabled`）/ `recording`（`segmentSeconds` `reconnectAttempts` `gapMinMillis`、未指定は `null`）。**API プロセスの環境変数**から読み、秘密（Webhook URL / secret、API key、トークン）は返さない。書き込み API は無い。Web は `/settings` で表示する（[ADR 0032](docs/adr/0032-settings-view.md)） |
| `/api/v1/guilds/{guildId}/channels` | DB に登録されている Guild のチャンネル |
| `/api/v1/guilds/{guildId}/audit-logs?limit=&offset=&action=&from=&to=` | 監査ログ（新しい順）。**サーバー管理権限（MANAGE_GUILD / ADMINISTRATOR）が必要**で、無ければ `403`。`limit` は 1–200（既定 50）、`offset` は 0 以上。`action` は完全一致、末尾が `.` なら前方一致（例 `consent.`）。`from`（含む）/`to`（含まない）は ISO-8601。項目は `id` / `action` / `actorUserId` / `details` / `createdAt` |
| `GET /api/v1/guilds/{guildId}/policies` | 録音ポリシー（Guild 既定と、チャンネル別の上書き一覧）。**サーバー管理権限が必要**（無ければ `403`）。未設定なら既定値。チャンネルは内部 UUID と Discord ID の両方 |
| `PUT /api/v1/guilds/{guildId}/policies` | body `{ "channelId"?: 内部UUID, "settings": {...} }`。**管理権限が必要**、`Origin` / `Sec-Fetch-Site` を検証（CSRF）。不正項目は `400`（`error.fields` に項目別）。チャンネルの `settings` が空なら上書きを解除。監査は `policy.update`。Web は `/channels` で編集できる。ボットへの反映は次回のポリシー読み込み（起動時 / `/record auto` 後）で、即時ではない（[ADR 0026](docs/adr/0026-policy-editing.md)） |

録音詳細（`GET /api/v1/recordings/{id}`、MCP の `get_recording` も同じ形）には欠損が含まれる。既存フィールドは変更しておらず、
追加フィールドを知らないクライアントは無視できる。詳細は [ADR 0030](docs/adr/0030-surfacing-gaps.md)。

- `gaps`: `startMillis` 昇順の配列。要素は `{ "id", "trackId", "startMillis", "endMillis", "reason" }`。
  `trackId` は話者に結び付けられないセッションレベルの欠損で `null`。時刻は録音開始からのミリ秒。
- `gapSummary`: `{ "count", "totalMillis", "longestMillis" }`。`totalMillis` は各欠損の長さの単純合計（重なりは統合しない）。
  欠損が無ければ `gaps` は `[]`、`gapSummary` は全て `0`。
- `stuck`: 後処理が停滞しているか（`stuck=true` と同じ判定を一覧の各行にも付ける）。詳細は [ADR 0048](docs/adr/0048-stuck-filter.md)。
- `silent`: トラックがあるのにセグメントが無い完了録音か（音声の取りこぼし。`silent=true` と同じ判定を一覧の各行にも付ける）。詳細は [ADR 0052](docs/adr/0052-silent-recordings.md)。
- `jobs`: 後処理パイプライン（`FINALIZE_RECORDING` → `MIX_AUDIO` → `TRANSCRIBE_AUDIO` → `GENERATE_SUMMARY`）の
  進行状況。要素は `{ "type", "status", "attempts", "maxAttempts", "runAt", "failed" }`。`status` は
  `PENDING` / `RUNNING` / `COMPLETED` / `FAILED`、`failed` は試行上限に達した恒久失敗。ジョブが無ければ `[]`。
  エラーメッセージは返さない（内部情報を含みうるため。ログと `/metrics` で確認する）。
  録音詳細の「処理の進行状況」と、10 秒ごとの自動更新で進む様子を表示する。

録音の削除は `DELETE /api/v1/recordings/{id}` で要求する。完了を待たず `202` と `{"status":"accepted"}` を返し、
実際の削除（S3 の音声、文字起こし・議事録を含む DB の行）は worker が非同期に行う。終了していない録音は `409` を返す。
所属外・存在しない録音は `404`。要求と削除は `audit_logs` に記録される。
保持期間による自動削除は `VORELIS_RETENTION_DAYS` で有効にする。取り消しはできない。
詳細は [ADR 0018](docs/adr/0018-retention-and-deletion.md)。

Webhook 通知（`recording.completed` / `recording.deleted`）の署名方式・リトライ・ペイロードは
[ADR 0019](docs/adr/0019-webhooks.md)。

API テストは Discord のフェイクと Ktor MockEngine を使用する。統合テストには Docker と
MariaDB 11.8、LocalStack 4.9.2 のイメージが必要。
[認証と認可の設計](docs/adr/0008-api-auth-and-authorization.md)

### 全文検索

録音一覧の上の検索ボックス（Guild 選択中のみ）から `/search?guildId=&q=` へ移動し、該当セグメントを時刻（mm:ss）・検索語を強調した抜粋・録音詳細へのリンクで表示する。
検索対象は「文字起こし」と「議事録」を切り替えられる（議事録は `type=summaries` で、抜粋・モデル・作成日・録音詳細へのリンクを表示）。
MariaDB の `LIKE '%語%'` による部分一致で、索引は使えないため対象件数に上限がある。詳細は [ADR 0025](docs/adr/0025-full-text-search.md)。

## メトリクス（Prometheus）

API、worker、bot が Micrometer + Prometheus 形式のメトリクスを公開する（pull 方式。トレースは下の「トレーシング」）。
メトリクスの一覧、タグ、認可、カーディナリティ方針は [ADR 0015](docs/adr/0015-metrics.md) を参照。

SLO・アラート条件・一次対応は [docs/operations/monitoring.md](docs/operations/monitoring.md)、アラートルールは [deploy/prometheus/alerts.yaml](deploy/prometheus/alerts.yaml)（[ADR 0038](docs/adr/0038-monitoring-alerts.md)）。ルールは CI で `promtool check rules` を通す。

| 環境変数 | 内容 |
| --- | --- |
| `VORELIS_METRICS_TOKEN` | API・worker・bot 共通のスクレイプ用トークン。未設定なら無効（API は `/metrics` が 404、worker・bot は HTTP サーバーを起動しない） |
| `VORELIS_METRICS_PORT` | worker・bot の `/metrics` の待ち受けポート。既定は `9101`（API は `VORELIS_API_PORT` を使用） |

```sh
curl -H "Authorization: Bearer $VORELIS_METRICS_TOKEN" http://localhost:8080/metrics   # API
curl -H "X-Metrics-Token: $VORELIS_METRICS_TOKEN" http://localhost:9101/metrics        # worker / bot
```

## トレーシング（OpenTelemetry）

API・worker・bot が OpenTelemetry で分散トレースを送れる。**既定は無効（no-op）**で、`VORELIS_OTEL_ENDPOINT` を設定したときだけ
OTLP（http/protobuf）で送る。計装範囲、カーディナリティ方針、制約は [ADR 0033](docs/adr/0033-tracing.md) を参照。

| 環境変数 | 内容 |
| --- | --- |
| `VORELIS_OTEL_ENDPOINT` | OTLP http のベース URL（例 `http://otel-collector:4318`。`/v1/traces` を付けて送る）。未設定なら無効 |
| `VORELIS_OTEL_SAMPLE_RATIO` | サンプリング率 `0`〜`1`。既定 `1.0`。範囲外・数値以外は起動エラー |
| `VORELIS_ENV` | Resource の `deployment.environment`（任意） |
| `VORELIS_VERSION` | worker・bot の `service.version`（任意。API は同梱のバージョンを使う） |

span: API は `HTTP <method> <route template>`（`healthz` と `/metrics` は除外）、worker は `job <TYPE>`、bot は `segment.write`。

## 文字起こし（Phase 05）

文字起こしは既定で無効です。有効化すると、ワーカーはミックス完了後に録音全体の
`mixed.ogg` を外部の OpenAI 互換 STT に送信し、全文と取得できたタイムスタンプを MariaDB に保存します。
Compose には STT サービスやモデルを同梱していません。ワーカーから到達可能な接続先を用意してください。

Compose ではルートの `.env` に、直接起動する場合は worker の環境に以下を設定します。

```dotenv
VORELIS_STT_ENABLED=true
VORELIS_STT_BASE_URL=https://stt.example.test/v1
VORELIS_STT_MODEL=whisper-1
VORELIS_STT_LANGUAGE=ja
VORELIS_STT_TIMEOUT_SECONDS=120
VORELIS_STT_PER_TRACK=false
VORELIS_STT_VAD_FILTER=false
```

`VORELIS_STT_BASE_URL` は `/audio/transcriptions` を付ける前の URL です。
`VORELIS_STT_MODEL` は接続先が受け付けるモデル名を指定します。認証が必要な場合は
`VORELIS_STT_API_KEY` をワーカーに渡してください。言語指定を省略すると自動判定を接続先に委ねます。
`VORELIS_STT_PER_TRACK=true`（既定 `false`）にすると、ミックス音声ではなく話者ごとのトラックを個別に
文字起こしし、セグメントに話者（Discord ユーザー ID）を付けます。STT の呼び出しは話者数倍になります（ADR 0034）。
話者名は録音時点の Discord 表示名をトラックに保存し、Web では名前で表示します（取得できない場合は ID の下 4 桁）。
タイムアウトの既定は 120 秒です。設計と制約は [ADR 0012](docs/adr/0012-transcription.md) を参照してください。

日本語の精度を上げるには、日本語特化の faster-whisper モデル（例 `kotoba-tech/kotoba-whisper-v2.0-faster`）を
GPU で動かすのが効果的です。`VORELIS_STT_VAD_FILTER=true` で無音区間を落とし、無音での幻覚を減らせます
（[ADR 0046](docs/adr/0046-stt-accuracy.md)）。

録音中のリアルタイム転写は STT 有効時に既定で入ります。セグメントの S3 登録直後に
`TRANSCRIBE_SEGMENT` を投入し、話者別の暫定セグメントを蓄積します。完了後の全体転写が最終結果で上書きします。
無音セグメントは STT に送りません。止める場合は `VORELIS_STT_LIVE_ENABLED=false` を設定します（ADR 0043）。

## AI 議事録（Phase 05）

AI 議事録は既定で無効です。新しい録音から自動生成するには、文字起こしの設定に加えて、
Compose のルート `.env` または worker の環境に次を設定します。LLM は worker から到達可能な
OpenAI 互換の接続先を用意してください。

```dotenv
VORELIS_SUMMARY_ENABLED=true
VORELIS_LLM_BASE_URL=https://llm.example.test/v1
VORELIS_LLM_MODEL=your-chat-model
VORELIS_LLM_TIMEOUT_SECONDS=120
VORELIS_LLM_MAX_INPUT_CHARS=60000
```

`VORELIS_LLM_BASE_URL` は `/chat/completions` を付ける前の URL です。認証が必要な接続先では
`VORELIS_LLM_API_KEY` を worker に渡してください。タイムアウトの既定は 120 秒で、文字起こし本文の
入力上限は 60,000 文字です。文字起こし完了後に worker が議事録生成をキューへ登録します。
録音中の VC のテキストチャット（同じ VC への投稿）も保存し、議事録の材料に含めます。
この機能は既定で無効です。bot の Developer Portal で Message Content Intent を有効にし、
bot に `VORELIS_MESSAGE_CONTENT_INTENT=true` を設定してください（未設定だと Intent を要求せず起動する）。
同意のない投稿者のメッセージは保存しません。空の文字起こしでもチャットがあれば議事録を生成します。
`GET /api/v1/recordings/{id}/chat` で投稿一覧を取得できます。
設計と制約は [ADR 0013](docs/adr/0013-summarization.md) と [ADR 0044](docs/adr/0044-chat-in-minutes.md) を参照してください。
録音中は暫定の文字起こしから最大 1 件の `GENERATE_SUMMARY` が同時実行され、Web の録音詳細は 10 秒ごとに更新されます。
止める場合は `VORELIS_SUMMARY_LIVE_ENABLED=false` を設定します（ADR 0043）。

対象 Guild のセッションで、次の API から保存済みの結果を取得できます。

- `GET /api/v1/recordings/{id}/transcript` は全文、言語、STT モデル、録音の長さ（秒）、時刻付きセグメントを返す。
- `GET /api/v1/recordings/{id}/summary` はモデル、Markdown の議事録、初回の作成日時を返す。
- `GET /api/v1/recordings/{id}/chat` は録音中のテキストチャット（投稿時刻のオフセット、表示名、本文）を返す。

結果が未作成の場合や、対象 Guild の録音へのアクセス権がない場合は HTTP 404 が返ります。

## MCP サーバー（Phase 05）

`vorelis-mcp` は録音一覧・詳細、文字起こし、文字起こしの全文検索（`search_transcripts { guildId, query, limit? }`。許可リスト外の Guild は `forbidden`）、議事録の全文検索（`search_summaries { guildId, query, limit? }`。抜粋を返し、全文は `get_summary` で取得）、議事録、S3 エクスポートの署名付き GET URL を公開する stdio サーバー。
事前に既存アプリで MariaDB スキーマを初期化し、MCP 用の SELECT 権限を持つ DB アカウントと
エクスポートの GetObject 権限を持つ S3 資格情報を用意する。

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :apps:mcp:installDist
```

以下の環境変数を設定し、クライアントから
`apps/mcp/build/install/vorelis-mcp/bin/vorelis-mcp` を直接起動する。JDK 25 を使用する。
stdout はプロトコル専用で、監査ログは stderr に出る。クライアントが stdin を閉じると終了する。

| 環境変数 | 用途・既定値 |
| --- | --- |
| `VORELIS_MCP_GUILD_IDS` | 必須。許可する Discord Guild ID をカンマ区切りで指定 |
| `VORELIS_DB_NAME`, `VORELIS_DB_USER`, `VORELIS_DB_PASSWORD` | 必須。MariaDB 接続情報 |
| `VORELIS_DB_HOST`, `VORELIS_DB_PORT` | 既定は `localhost`、`3306` |
| `VORELIS_S3_BUCKET` | 必須。既存のエクスポート用バケット |
| `VORELIS_S3_REGION` または `AWS_REGION` | いずれか必須。S3 リージョン |
| `VORELIS_S3_ENDPOINT` | 任意。S3 互換サービスの URL。ダウンロードするクライアントから到達可能な URL を指定 |
| `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN` | AWS SDK の既定の認証チェーンを使用。環境変数で渡す場合に指定 |

Claude Desktop の `claude_desktop_config.json` に次のエントリーを追加して再起動する。
コマンドと `JAVA_HOME` はクライアントを実行するマシンの絶対パスに変更する。ほかの MCP クライアントでも同じ
コマンド・引数・環境変数を stdio サーバーとして設定できる。
[Claude Desktop の設定ファイル](https://py.sdk.modelcontextprotocol.io/get-started/real-host/#claude-desktop)

```json
{
  "mcpServers": {
    "vorelis": {
      "command": "/path/to/vorelis/apps/mcp/build/install/vorelis-mcp/bin/vorelis-mcp",
      "args": [],
      "env": {
        "JAVA_HOME": "/path/to/jdk-25",
        "VORELIS_MCP_GUILD_IDS": "123456789012345678,234567890123456789",
        "VORELIS_DB_HOST": "db.example.net",
        "VORELIS_DB_PORT": "3306",
        "VORELIS_DB_NAME": "vorelis",
        "VORELIS_DB_USER": "vorelis_mcp",
        "VORELIS_DB_PASSWORD": "<DB password>",
        "VORELIS_S3_BUCKET": "vorelis-exports",
        "VORELIS_S3_REGION": "us-east-1"
      }
    }
  }
}
```

- `list_recordings` は Discord Guild ID を文字列で受け取る。`limit` は 1–100（既定 100）、
  `offset` は 0 以上（既定 0）。
- `get_recording` は録音の UUID を受け取り、参加者・トラック・セグメント数・エクスポート・欠損（`gaps` / `gapSummary`）を含む詳細を返す。
  `vorelis://guilds/{discordGuildId}/recordings/{recordingId}` を読むと同じ JSON を取得できる。
- `get_transcript` と `get_summary` は録音の UUID を `recordingId` で受け取り、保存済みの結果を全文返す。
  許可外の録音と未作成の結果には `not_found` が返る。
- `search_summaries` は `search_transcripts` と同じ入力・権限で、議事録（`summaries.text`）を部分一致で探し、
  `{ recordingId, transcriptId, summaryId, excerpt, model, createdAt }` の配列を返す。全文は `get_summary` で取得する。
- `download_export` は録音とエクスポートの UUID を受け取り、**MCP サーバー自身が S3 から取得して
  ローカルに保存**し、パスとサイズを返す（署名付き URL がクラスタ内 S3 を指し、クライアントから
  到達できない構成のため）。保存先は `VORELIS_MCP_DOWNLOAD_DIR`（既定 `./downloads`）。

[DB 直参照と Guild 制限の設計](docs/adr/0011-mcp-server.md)

## スモークテスト（compose）

`docker compose` で実際にスタックを起動し、配線（環境変数・ポート・マイグレーション・S3 バケット）を
確認する。Discord トークンは不要。

```sh
bash scripts/compose-smoke.sh
```

mariadb / localstack の healthcheck、api の `/healthz`、worker の起動、`bot --check`（FAIL 0）、
Flyway 履歴 10 件、web の `/` を確認し、最後に `down -v` する。CI でも実行する。
設計と限界は [ADR 0037](docs/adr/0037-compose-smoke.md)、個別の手順は
[deploy/README.md](deploy/README.md) を参照。

## バックアップとリストア

データは MariaDB と S3 の 2 箇所にある。両方を 1 つのディレクトリに取得し、manifest で対応を残す。

```sh
scripts/backup.sh                 # ./backups/<timestamp>/
scripts/restore.sh <dir> --yes    # DB を作り直して復元
```

録音中は DB と S3 の時点がずれ得るため、厳密に揃えるときは bot を止めて取得する。
手順は [docs/operations/backup-restore.md](docs/operations/backup-restore.md)、設計は [ADR 0039](docs/adr/0039-backup-restore.md)。CI で復元テストを実行している。
