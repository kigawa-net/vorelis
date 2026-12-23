# ADR 0015 Prometheus メトリクス

## 状態

採用。運用基盤の最初の段階。

## 決定

- 計装は Micrometer、公開形式は Prometheus テキスト（`micrometer-registry-prometheus`）とする。
  共通コードは `modules/metrics`（レジストリ生成、メトリクス名、認可判定、worker・bot 用 HTTP サーバー）に置く。
  レジストリには JVM メモリ・スレッド・クラスローダー・CPU・稼働時間の標準メトリクスも登録する。
- 収集は **pull 前提**。Prometheus が各 Pod を定期的にスクレイプする。push 送信は実装しない。
- アプリは `PrometheusMeterRegistry` を `main` で組み立てる。テストでは `SimpleMeterRegistry` を注入し、
  メトリクス名とタグを検証する。Prometheus 形式の出力は API の `/metrics` と `MetricsServer` のテストで確認する。

## 公開方法と認可

| アプリ | 公開方法 | ポート |
| --- | --- | --- |
| API | 既存の Ktor サーバーの `GET /metrics` | `VORELIS_API_PORT`（既定 8080） |
| worker | JDK 標準の `HttpServer` で `GET /metrics` のみ提供 | `VORELIS_METRICS_PORT`（既定 9101） |
| bot | 同上 | `VORELIS_METRICS_PORT`（既定 9101） |

worker と bot は HTTP サーバーを持たないため、K8s の Pod スクレイプを想定して専用の軽量サーバーを起動する。
追加の依存を避けるため JDK の `jdk.httpserver` を使う。bot と worker は別の Pod なのでポートは衝突しない。
同じホストで両方を起動する場合は `VORELIS_METRICS_PORT` を変える。

- `VORELIS_METRICS_TOKEN` が **未設定ならメトリクスは無効**。API は `/metrics` が 404 を返し、
  worker・bot は HTTP サーバーを起動しない。既定で何も公開しない方針による。
- 設定時は `Authorization: Bearer <token>` または `X-Metrics-Token: <token>` を要求する。
  不一致・欠落は 401（`WWW-Authenticate: Bearer` 付き）。比較は定数時間で行う。
  API のユーザーセッショントークンはスクレイプ用トークンとして使えない。
- 成功時は `text/plain; version=0.0.4; charset=utf-8` で Prometheus 形式を返す。
- トークンは 3 アプリで共通の 1 つ。ローテーション時は全 Pod を再起動する。
  `/metrics` は公開 Ingress に載せず、クラスター内のスクレイプだけに使うこと。

## メトリクス一覧

Prometheus 出力では `.` が `_` になり、Counter は `_total`、Timer は `_seconds_*` が付く。

| 名前（Prometheus） | 型 | タグ | アプリ | 意味 |
| --- | --- | --- | --- | --- |
| `vorelis_active_sessions` | Gauge | なし | bot | 録音セッション数（接続開始から終了まで） |
| `vorelis_voice_connections` | Gauge | なし | bot | 接続済みの VC 数 |
| `vorelis_audio_packets_total` | Counter | なし | bot | 受信した音声パケット数（バッファ溢れも含む） |
| `vorelis_audio_packets_dropped_total` | Counter | なし | bot | バッファ満杯で破棄したパケット数 |
| `vorelis_audio_packet_loss_total` | Counter | なし | bot | RTP シーケンスの欠損数（`SequenceTracker`） |
| `vorelis_recording_buffer_usage_ratio` | Gauge | なし | bot | 受信バッファ使用率（0–1）。送受信で増減するカウンターを容量 1024 で割った近似値 |
| `vorelis_spool_bytes` | Gauge | なし | bot | スプールへ書き込んだバイト数の累積（プロセス起動からの単調増加。削除では減らない） |
| `vorelis_voice_reconnects_total` | Counter | なし | bot | VC の再接続回数。再接続は未実装のため常に 0 |
| `vorelis_voice_connect_failures_total` | Counter | なし | bot | VC に接続できないまま終了した録音セッション数（タイムアウト・切断） |
| `vorelis_jobs_pending` | Gauge | なし | API、worker | `PENDING` のジョブ数（リトライ待ちを含む）。DB 集計を 10 秒 TTL でキャッシュ |
| `vorelis_jobs_total` | Counter | `type`, `result`（`success`/`failure`） | worker | 終了したジョブ数 |
| `vorelis_job_duration_seconds` | Timer（count/sum/max） | `type` | worker | ハンドラーの実行時間 |
| `vorelis_upload_failures_total` | Counter | なし | worker | 失敗した `UPLOAD_SEGMENT` ジョブ数（リトライ含む試行ごと） |
| `ktor_http_server_requests_seconds_*` | Timer | `method`, `route`, `status`, `throwable` | API | HTTP リクエスト数とレイテンシ |
| `jvm_*`, `process_*`, `system_*` | 標準 | 標準 | 全て | JVM とプロセスの標準メトリクス |

補足:

- `vorelis_jobs_pending` は API と worker の両方が公開する。複数 Pod で重複するため、集計時は `max` を使う。
- `vorelis_job_duration_seconds` は失敗も含めて記録する。タイムアウトやシャットダウンによる
  キャンセルは記録しない。未知のジョブ型は実行時間 0 の失敗として `type="unknown"` に集計する。
- HTTP の `route` は Ktor のルートテンプレート（`/api/v1/recordings/{id}`）で、生の ID は入らない。
  マッチしないパスは `route="n/a"`。Ktor 既定の `address` タグは Host ヘッダー由来で
  クライアントが操作できるため、フィルターで除去している。

## カーディナリティ方針

- タグは低カーディナリティのみ。`guild_id`・`session_id`・`user_id`・生の URL パス・
  エラーメッセージはタグにしない。`type` は固定のジョブ型集合（それ以外は `unknown`）、
  `result` は 2 値、`status` と `method` は HTTP の有限集合に限る。
- 録音単位の分析が必要なときはメトリクスではなくログと DB を使う。

## 未実装

- 分散トレーシング（OpenTelemetry）。
- アラートルールとダッシュボード。
- Helm の ServiceMonitor と Service。`metrics.enabled` で Pod にポートとトークンを渡すだけに留める。
- 再接続の実処理に伴う `vorelis_voice_reconnects_total` の増加。
- API の `jobs_pending` と worker の重複を避けるための公開元の整理。
- 複数 bot の同時稼働や Pod 再起動をまたぐ `vorelis_spool_bytes` の永続化。
