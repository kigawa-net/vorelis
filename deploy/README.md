# Vorelis の起動と配備

## Docker Compose でローカル起動

リポジトリのルートで実行する。Docker Compose と BuildKit を使用する。アプリのイメージは
`linux/amd64` 向け。bot の JDAVE native は Linux x86-64 用を同梱する。

```sh
cp .env.example .env
docker compose config --quiet
docker compose up --build --wait
curl --fail --include http://localhost:8080/healthz
curl --fail --include http://localhost:8081/healthz
```

### スモークテスト

配線（環境変数・ポート・マイグレーション・S3 バケット・起動）をまとめて確認するには、
専用のスクリプトを使う。Discord トークンは不要。

```sh
bash scripts/compose-smoke.sh
```

一時プロジェクト名と専用 `.env`（`.env.example` ベース）で起動し、mariadb / localstack の
healthcheck、api の `/healthz`、worker の起動、`bot --check`（FAIL 0）、Flyway 履歴 10 件、
web の `/` を確認してから `down -v` する。CI でも同じスクリプトを実行する
（[ADR 0037](../docs/adr/0037-compose-smoke.md)）。

MariaDB 11.8、LocalStack の S3、API、worker、Web が起動する。管理画面は
`http://localhost:8081` で開ける。ダミーの OAuth 設定のまま
`/healthz` の HTTP 200 を確認できる。ホストの 8080 が使用中なら `.env` の `VORELIS_API_HOST_PORT` を変更し、
変更先のポートにリクエストする。Web のポートは `VORELIS_WEB_HOST_PORT` で変更できる。
OAuth を使う環境では `VORELIS_PUBLIC_BASE_URL` をブラウザーで開く Web のオリジンに設定し、
対応するコールバック URI を Discord に登録する。既定のオリジンは `http://localhost:8081`。
MariaDB は UTF-8（`utf8mb4`）と UTC を使い、データを
名前付きボリュームに保存する。初回起動で DB とユーザーを作る。既存ボリュームでパスワードを
変更する場合は DB 側でも変更する。LocalStack は起動フックで S3 バケットを作る。API は
`http://localhost:4566` 向けにダウンロード URL を署名し、ホストのブラウザーが公開ポートに接続する。
ポートは `VORELIS_S3_HOST_PORT` で変更できる。worker の S3 転送は Compose 内部のエンドポイントを使う。
LocalStack の公開はループバックに限られ、データはコンテナの再作成で失われる。

文字起こしを有効にする場合は、worker から到達可能な外部 STT が必要です。既定では無効です。
同じキューを処理する worker には共通の STT 設定を渡してください。[環境変数の設定例](../README.md#文字起こしphase-05)

AI 議事録も既定では無効です。新しい録音から自動生成するには、文字起こしを有効にしたうえで、
Compose の `.env` または worker の環境に以下を設定します。同じキューを処理する worker で設定を揃えてください。

```dotenv
VORELIS_SUMMARY_ENABLED=true
VORELIS_LLM_BASE_URL=https://llm.example.test/v1
VORELIS_LLM_MODEL=your-chat-model
VORELIS_LLM_TIMEOUT_SECONDS=120
VORELIS_LLM_MAX_INPUT_CHARS=60000
```

認証が必要なら `VORELIS_LLM_API_KEY` を worker の環境へ渡します。Kubernetes では worker の
Deployment に上記の環境変数を設定し、キーは Secret の `secretKeyRef` で参照します。
MCP を起動する前に API または worker で Flyway V5 を適用してください。

保持期間による自動削除は既定で無効です。有効にする場合は worker の環境に以下を設定します。
期限切れ（録音の終了から保持日数を超えたもの）の録音は、音声と文字起こし・議事録を含めて削除されます。取り消しはできません。

```dotenv
VORELIS_RETENTION_DAYS=90
VORELIS_RETENTION_SWEEP_SECONDS=3600
```

sweeper は worker の 1 レプリカだけで動かしてください（複数でも二重登録は防がれますが、判定は 1 つで行う想定です）。
起動時に 1 回、その後は `VORELIS_RETENTION_SWEEP_SECONDS` ごとに判定します。
Flyway V7 で `recording_sessions` に `(status, ended_at)` の索引が追加されます。
詳細は [ADR 0018](../docs/adr/0018-retention-and-deletion.md)。

Webhook 通知は既定で無効です。有効にする場合は worker の環境に以下を設定します。
鍵は Secret の `secretKeyRef` で渡してください（32 バイト以上、ログには出力されません）。

```dotenv
VORELIS_WEBHOOK_URL=https://example.com/vorelis/hook
VORELIS_WEBHOOK_SECRET=<32 バイト以上のランダム文字列>
VORELIS_WEBHOOK_TIMEOUT_SECONDS=10
```

送信先は `https` のみです（開発用に `localhost` の `http` を許可）。リダイレクトは追いません。
配送は at-least-once のため、受信側は `X-Vorelis-Delivery` で重複を除いてください。
詳細は [ADR 0019](../docs/adr/0019-webhooks.md)。


録音する場合は `.env` に `VORELIS_TOKEN`、`VORELIS_GUILD_ID`、`VORELIS_CHANNEL_ID` を設定し、
`docker compose --profile bot up --build --wait` を実行する。bot と worker は同じ `spool`
ボリュームを UID/GID `10001:10001` で読み書きする。`docker compose --profile bot down` で停止する。
bot は既定では録音を始めず、Discord の `/record start`（サーバー管理権限が必要）で開始する。
自動録音は `/record auto enable`（または `VORELIS_AUTO_START=true` / Helm `bot.autoStart=true` で初期ポリシーを作成）で有効にする。対象チャンネルに人がいる間だけ録音する（[ADR 0020](../docs/adr/0020-auto-recording-policy.md)）。
録音中に VC が切断されると指数バックオフで再接続する（Helm `bot.reconnectAttempts` / `bot.reconnectInitialMs`、[ADR 0022](../docs/adr/0022-reconnect-and-gaps.md)）。切断中の音声は復元できず、欠損区間として記録される。
複数 VC を同時に録音するには Bot アカウントごとに別プロセスを起動する（compose は `--profile bot --profile bot2`、`VORELIS_TOKEN_2` / `VORELIS_CHANNEL_ID_2` を設定）。
VC 単位の録音リースで二重録音を防ぐ（環境変数 `VORELIS_INSTANCE_ID`、`VORELIS_LEASE_TTL_SECONDS`。Helm `bot.leaseTtlSeconds`。[ADR 0035](../docs/adr/0035-multi-vc-leases.md)）。
Helm では `bot.additional` に 2 つ目以降の Bot アカウントを並べると、1 アカウント 1 Deployment で複数 VC を同時に録音できる。
各要素に `name`（Deployment 名の接尾辞。`bot-` で始まる必要がある）、`channelId`、`secretName`（キー `VORELIS_TOKEN` を持つ Secret）を指定する。
`guildId`、`autoStart`、`image`、`segmentSeconds` などは省略すると `bot` の値を継承する。1 アカウント 1 VC の制約は変わらない。
同意したユーザーの音声だけが保存される（[ADR 0017](../docs/adr/0017-consent-and-commands.md)）。
`down --volumes` は MariaDB とスプールのデータを削除する。

個別にイメージをビルドする場合は次を実行する。

```sh
for app in bot worker api; do
  docker build --platform linux/amd64 -f deploy/docker/Dockerfile \
    --build-arg "APP=$app" -t "vorelis-$app:local" .
done
docker build -f deploy/docker/web.Dockerfile -t vorelis-web:local .
```

### Vite 開発サーバー

ルートの `.env` で `VORELIS_PUBLIC_BASE_URL=http://localhost:5173` を指定する。
`docker compose up --build --wait api` で API とその依存サービスを起動し、`web/` で
`npm ci` と `npm run dev` を実行する。Vite は `/api` と `/healthz` を
`http://localhost:8080` に転送する。ブラウザーでは `http://localhost:5173` を開く。

`VITE_API_BASE_URL` はビルド時の API URL プレフィックスで、空なら同一オリジンにリクエストする。
開発では `web/.env.local`、Docker ビルドでは `--build-arg VITE_API_BASE_URL=...` で指定できる。
同一オリジンのプロキシを使う構成では空のまま利用できる。別オリジンで利用するには、配備側で
資格情報付き CORS と Cookie の有効範囲、OAuth コールバックの経路を調整する必要がある。

## Helm で配備

1. 対象 namespace から接続できる MariaDB データベースと S3 バケットを用意する。
   DB ユーザーにはアプリの読み書き権限と Flyway がスキーマを更新する権限を付与する。
   API と worker に必要な S3 権限を用意する。S3 互換サービスを使う場合は
   `s3.endpoint` を Pod とダウンロードクライアントの双方が到達できる URL にする。
2. 同じ namespace に下表の Secret を用意し、`secrets.*` にその名前を設定する。
3. `values-production.yaml` に `database`、`s3`、`api.publicBaseUrl`、ストレージの設定と
   各 `*.image` にクラスタから取得できるイメージ参照を指定する。必要に応じて `imagePullSecrets`
   を設定する。bot を起動する場合は `bot.enabled=true` とし、`bot.guildId` と `bot.channelId` を
   YAML の文字列で指定する。API を外部公開する場合は ClusterIP Service の前段に
   HTTPS の Ingress または Gateway を用意し、Discord OAuth2 のリダイレクト URI に
   `<api.publicBaseUrl>/api/v1/auth/discord/callback` を登録する。
   同じ Guild の複数 VC を同時に録音する場合は、2 つ目以降の Bot アカウントを `bot.additional` に並べる。

   ```yaml
   bot:
     enabled: true
     guildId: "123456789012345678"
     channelId: "111111111111111111"
     additional:
       - name: bot-2
         channelId: "222222222222222222"
         secretName: vorelis-bot-2   # キー VORELIS_TOKEN
       - name: bot-3
         channelId: "333333333333333333"
         secretName: vorelis-bot-3
   ```

   追加の Bot はそれぞれ `vorelis-bot-2`、`vorelis-bot-3` という Deployment になる。Pod の
   `app.kubernetes.io/component` は `bot-2` などになるため、メトリクスのスクレイプは
   `vorelis.kigawa.net/role: bot` で全 Bot をまとめて選択できる。
4. レンダリングで設定を確認してから、配備先のコンテキストを `KUBE_CONTEXT` に設定し、namespace を指定して Helm を実行する。

```sh
helm lint deploy/helm/vorelis -f values-production.yaml
helm template vorelis deploy/helm/vorelis -n vorelis -f values-production.yaml
helm upgrade --install vorelis deploy/helm/vorelis --kube-context "$KUBE_CONTEXT" --namespace vorelis \
  --create-namespace -f values-production.yaml --wait --timeout 10m
```

| values の項目 | 既存 Secret のキー | 使用するアプリ |
| --- | --- | --- |
| `secrets.database` | `VORELIS_DB_PASSWORD` | bot、worker、API |
| `secrets.api` | `VORELIS_SESSION_SECRET`、`VORELIS_DISCORD_CLIENT_ID`、`VORELIS_DISCORD_CLIENT_SECRET` | API |
| `secrets.bot` | `VORELIS_TOKEN` | bot（`bot.additional[].secretName` は各追加 Bot 用） |
| `secrets.metrics` | `VORELIS_METRICS_TOKEN`（`metrics.enabled` のとき必須） | bot、worker、API |
| `secrets.s3` | `AWS_ACCESS_KEY_ID`、`AWS_SECRET_ACCESS_KEY`、任意の `AWS_SESSION_TOKEN` | worker、API |

`metrics.enabled=true` にすると、各 Pod に `VORELIS_METRICS_TOKEN` と `VORELIS_METRICS_PORT` を渡し、
bot と worker の Pod に `metrics` ポート（既定 9101）を公開する。API は `api.port` の `/metrics` を使う。
Service と ServiceMonitor は作らないため、Pod スクレイプは利用者側の Prometheus 設定で行う
（[ADR 0015](../docs/adr/0015-metrics.md)）。

`otel.endpoint` を設定すると、bot・worker・API に `VORELIS_OTEL_ENDPOINT` と `VORELIS_OTEL_SAMPLE_RATIO`（`otel.sampleRatio`、既定 `1.0`）を渡し、
OTLP（http/protobuf）でトレースを送る。空のままなら無効（no-op）。コレクタ自体はこの chart に含まれない
（[ADR 0033](../docs/adr/0033-tracing.md)）。

セッションの秘密値には UTF-8 で 32 バイト以上のランダムな値を使い、API レプリカ間で共有する。
AWS SDK の既定の認証チェーンを使う場合は `secrets.s3` を空欄にできる。ワークロード ID を使う環境
では、既存の ServiceAccount を `serviceAccountName` に指定できる。
Secret の値を更新したときは参照先の Deployment を再起動する。

### Web 管理画面

`web.enabled=true` と `web.image` を設定すると、Web の Deployment と ClusterIP Service が追加される。
Web はリリース内の API Service に `/api` と `/healthz` を転送するため、`api.enabled=true` を使う。
Web Service を HTTPS の Ingress または Gateway で公開し、`api.publicBaseUrl` にその公開オリジンを指定する。
チャートで Ingress を作る場合は `web.ingress.enabled=true` と `web.ingress.host` を指定し、必要に応じて
`web.ingress.className` と `web.ingress.tls` を設定する。Ingress の作成は既定で無効。
`helm template` で Web を含めて確認するには `--set web.enabled=true` を指定する。

### スプール共有

- `ReadWriteMany` が既定。複数ノードから共有マウントできる StorageClass を選ぶ。
- `ReadWriteOnce` では `spool.nodeHostname` にノードの `kubernetes.io/hostname` ラベル値を指定する。
  必須の node affinity により bot と worker が同じノードに配置される。使用するストレージは同じノードの
  複数 Pod による同時マウントに対応している必要がある。指定ノードが利用できない間はスプールを使う Pod を配置できない。
- どちらも Pod の UID/GID `10001:10001` で書き込めるようにする。CSI ドライバーや NFS の設定によって
  `fsGroup` が反映されない場合は、事前にボリューム側の権限を設定する。
  スプールには未転送データが残るため、リリースを削除する前に転送完了と PVC の保全を確認する。
  PVC の access mode や StorageClass を変更する場合は、データ移行と PVC の作り直しを計画する。
- bot は 1 レプリカで、更新時は旧 Pod を停止してから新 Pod を起動する。
  1 つの録音先を複数リリースで共有すると重複録音が起きる。

### Flyway と起動順

bot、worker、API はそれぞれ起動時に Flyway を実行する。同じ DB へのマイグレーションは
Flyway のロックで直列化される。Compose は MariaDB が healthy になってからアプリを起動し、
API と worker は S3 バケットの作成も待つ。Helm で配備する場合は初回配備とスキーマを変更する更新で、
先に DB の到達性と権限を確認し、API を 1 レプリカで起動して `/healthz` を確認してから worker と
bot を有効にできる。初回は `worker.enabled=false` と `bot.enabled=false` で API だけを起動できる。
既存リリースから非互換なスキーマに更新する場合は、先に旧バージョンの全プロセスを停止するか、
旧バージョンでも動く段階的なマイグレーションを用意する。`/healthz` はプロセスの稼働を確認する。

## MCP クライアントとの接続

`vorelis-mcp` は stdio 専用で、MCP クライアントが配布スクリプトを子プロセスとして直接起動する。
このため Compose サービスの追加は不要。クライアントを実行するマシンから到達可能な
MariaDB を用意する。既定の Compose 設定では MariaDB のポートはホストへ公開されない。
Compose の LocalStack を使う場合、S3 エンドポイントにはダウンロード側から到達可能な公開 URL
（ホスト上のクライアントなら既定で `http://localhost:4566`）を指定する。
[ビルドと MCP クライアント設定](../README.md#mcp-サーバーphase-05)
