# ADR 0033: 分散トレーシング（OpenTelemetry）

## 状況

メトリクス（[ADR 0015](0015-metrics.md)）は集計値しか見えず、「この録音のジョブがなぜ遅いか」「API のどのルートが 5xx か」を
個別の処理単位で追えなかった。技術スタックに残っていた分散トレーシングを導入する。

## 決定

### OpenTelemetry を使う

- ベンダー中立の標準で、OTLP を受けるコレクタ / バックエンド（Tempo、Jaeger など）を後から選べる。
- Micrometer Tracing も候補だったが、Ktor / 素の JVM（worker・bot）で薄く使うには OTel API 直接の方が依存が少ない。
- 送信は OTLP **http/protobuf**（`opentelemetry-exporter-otlp`）。gRPC より設定がベース URL 1 つで済み、プロキシ越えも容易。

### 既定は no-op

- `VORELIS_OTEL_ENDPOINT` 未設定なら SDK を作らず `OpenTelemetry.noop()` を使う。送信もスレッド生成もしない。
- 設定時のみ BatchSpanProcessor で送信し、`Tracing.close()` でフラッシュする（最大 5 秒）。
- `GlobalOpenTelemetry` には登録せず、`Tracing.tracer` を明示的に渡す。テストが相互に干渉しない。
- サンプラーは `parentBased(traceIdRatioBased(VORELIS_OTEL_SAMPLE_RATIO))`。既定 1.0、範囲外は起動エラー。
- Resource: `service.name`（`vorelis-api` / `vorelis-worker` / `vorelis-bot`）、`service.version`、`deployment.environment`（`VORELIS_ENV`、任意）。

### 計装範囲

| プロセス | span | 属性 |
| --- | --- | --- |
| API | `HTTP <method> <route template>`（SERVER）。`/healthz` と `/metrics` は除外 | `http.method` `http.route`（テンプレート）`http.status_code`。5xx は ERROR |
| worker | `job <TYPE>`（ジョブ 1 実行につき 1 つ、子 span なし） | `job.type` `job.attempt` `outcome`=`success` / `failure` / `permanent_failure` |
| bot | `segment.write`（セグメント確定時のスプール書き込みと job enqueue） | `bytes` `packets` |

bot は「録音セッション全体で 1 span」ではなく `segment.write` を選んだ。セッションは数時間続き、1 本の長大な span は
バッチ送信まで保持され、途中でプロセスが落ちると失われる。セグメント単位ならサイズが小さく、書き込みの遅延・失敗（ディスク、DB）という
実際に調べたい箇所が見える。セッション単位の相関は Guild の内部 UUID があれば付けられるが、今回は付けていない。

### カーディナリティ

- span 名・属性に**生のパス、クエリ、録音 ID、ジョブ ID、Discord ID、ユーザー ID は入れない**。ルートは Ktor のテンプレート
  （`/api/v1/recordings/{id}`）だけを使う。`job.type` は固定の有限集合。
- API span は開始時は `HTTP <method>` で、レスポンス送信時にルートが分かってから名前を更新する。

### ログとの相関

- slf4j-simple は MDC を出さないため、API のアクセスログ（CallLogging）の行末に `trace_id=<id>` を付ける。トレース有効かつサンプリング対象のときのみ。
  ログからトレースを引ける。worker・bot のログには付けない。

## 既知の制約

- コンテキスト伝播は最小限。API の span は現在コンテキストにしない（コルーチン越えの伝播を避けた）。
  このため API の span から DB / S3 / 外部 HTTP の子 span は作られない。受信 `traceparent` も読まない。
- API → job → worker のトレースはつながらない（ジョブにトレースコンテキストを保存していない）。worker の span は常に新しい root。
- worker のジョブ中の子 span（STT、LLM、S3 など）は無い。
- MCP サーバー（`apps/mcp`）は対象外。
- 実コレクタへの送信はテストしていない。テストは `InMemorySpanExporter` で span 名・属性・除外・サンプリングを検証する。
