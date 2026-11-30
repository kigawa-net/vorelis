# 監視とアラート（SLO）

メトリクスは Micrometer / Prometheus で公開している（[ADR 0015](../adr/0015-metrics.md)）。
このページは取得方法、SLO、アラートの意味と一次対応をまとめる。

## 取得

| コンポーネント | エンドポイント | 認可 |
|---|---|---|
| api | `GET /metrics`（`VORELIS_API_PORT`） | `VORELIS_METRICS_TOKEN` 未設定なら 404。設定時は `Authorization: Bearer <token>` または `X-Metrics-Token` |
| worker / bot | `GET /metrics`（`VORELIS_METRICS_PORT`、既定 9101） | 同上。トークン未設定ならサーバ自体を起動しない |

`/metrics` は**公開 Ingress に載せない**。クラスタ内のスクレイプ専用にする。

Prometheus の最小設定（Kubernetes の Pod スクレイプ例。トークンは Secret から読む）:

```yaml
scrape_configs:
  - job_name: vorelis-api
    metrics_path: /metrics
    authorization:
      credentials_file: /etc/prometheus/vorelis-metrics-token
    static_configs:
      - targets: ["vorelis-api.vorelis.svc:8080"]
  - job_name: vorelis-worker
    metrics_path: /metrics
    authorization:
      credentials_file: /etc/prometheus/vorelis-metrics-token
    static_configs:
      - targets: ["vorelis-worker.vorelis.svc:9101"]
```

`vorelis_jobs_pending` は api と worker の両方が公開する。集計では `max()` を使う（同じ DB を見ているため）。

## SLO（初期目標）

| 項目 | 目標 | 計測 |
|---|---|---|
| メタデータ API のレイテンシ | p95 500ms 以内 | `ktor_http_server_requests_seconds` |
| API の可用性 | 5xx 率 1% 未満 | 同上 |
| 録音の継続 | 24 時間の連続録音でセッションが継続する | `vorelis_active_sessions`、再起動回数 |
| 受信パケットの欠損 | 5% 未満（回線由来を除く） | `vorelis_audio_packet_loss_total / vorelis_audio_packets_total` |
| アップロード | 転送済みデータの消失なし | `vorelis_upload_failures_total`、スプール残量 |
| ジョブ処理 | p95 5 分以内（ミックス・文字起こしを除く） | `vorelis_job_duration_seconds` |

いずれも初期設計値で、実機の負荷試験で調整する。

## アラート（`deploy/prometheus/alerts.yaml`）

| アラート | 条件 | 意味 / 一次対応 |
|---|---|---|
| `VorelisPacketLossHigh` | 欠損率 > 5%（10 分） | 回線・VC 負荷・バッファ飽和を確認。`gaps` に記録が残る |
| `VorelisBufferSaturated` | バッファ使用率 > 80%（2 分） | 消費が追いついていない。スプール I/O と CPU を確認（ADR 0031） |
| `VorelisReconnectStorm` | 15 分で 1.5 回超の再接続 | Discord 側障害かネットワーク。`voice_reconnects_total` を確認 |
| `VorelisVoiceConnectionLost` | セッションあり・VC 接続なし（5 分） | bot の状態を確認。再接続の上限に達した可能性 |
| `VorelisJobBacklog` | 待機ジョブ > 50（10 分） | ワーカー不足か失敗の滞留。種別ごとの失敗を確認 |
| `VorelisJobFailures` | 種別ごとの失敗 > 0.1/s（10 分） | `last_error` と依存サービスを確認 |
| `VorelisUploadFailures` | 失敗 > 0.2/s（10 分） | バケット・認証・エンドポイント・ネットワーク。スプールは消えないのでデータは残る |
| `VorelisJobDurationSlow` | p95 > 300 秒（15 分） | ffmpeg・STT の待ち・DB 遅延 |
| `VorelisApi5xx` | 5xx 率 > 1%（10 分） | 依存と直近デプロイ。ログの trace_id で追う |
| `VorelisApiLatencyHigh` | p95 > 500ms（15 分） | 設計目標の超過。DB のインデックスと N+1 を確認 |
| `VorelisMetricsMissing` | `vorelis_jobs_pending` が 10 分無い | スクレイプ設定・トークン・ポート |

ルールは `promtool check rules deploy/prometheus/alerts.yaml` で検証する（CI でも実行）。
