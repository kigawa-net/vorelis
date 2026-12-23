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
| `VorelisVoiceConnectFailures` | 15 分で接続失敗 > 0 | セッションは作られたが VC に繋がらないまま終了（タイムアウト・切断）し、録音が残っていない。bot ログの `Voice connection status` と 30 秒タイムアウトを確認する |
| `VorelisJobBacklog` | 待機ジョブ > 50（10 分） | ワーカー不足か失敗の滞留。種別ごとの失敗を確認 |
| `VorelisJobFailures` | 種別ごとの失敗 > 0.1/s（10 分） | `last_error` と依存サービスを確認 |
| `VorelisJobPermanentlyFailed` | 恒久失敗 > 0（1 時間） | 再試行で直らない失敗。録音の出力が欠けるため `last_error` を確認して原因を直す。原因が直ったら録音詳細の「処理を再投入」で再実行する |
| `VorelisJobPermanentlyFailed{type="MIX_AUDIO"}` | ミックスだけが極端に短い | 話者ごとの無音区間が詰められ、録音の一部しか保存されない（ADR 0002）。`RecordingTruncatedException` は再試行で直らないので、保存は行わず FAILED にする |
| `VorelisSessionsStuckProcessing` | FINALIZING/PROCESSING で処理ジョブ無し > 0（15 分） | ワーカー停止や finalize 失敗で取り残されたセッション。Web の録音一覧で「処理が止まった」を選び、録音詳細の「処理を再投入」ボタンを押す（[ADR 0049](../adr/0049-requeue-processing.md)）。直らなければ `processing_jobs` を確認する |
| `VorelisOrphanedRecording` | 保持者なし RECORDING > 0（15 分） | 録音中なのにチャンネルリースを持つ bot がいない。プロセス消失で取り残され、自然回復しない。Web の Live sessions で停止＋保持なしを確認し、`recording_sessions` と `recording_leases` を突き合わせる（[ADR 0051](../adr/0051-orphaned-live-sessions.md)）。録音詳細の「後処理を開始」で仕上げに進められる（保持なしのままの `RECORDING` のみ受付、監査 `recording.finish_requested`）。UI からの削除はできない（409）まま |
| `VorelisLeaseRenewFailures` | リース更新失敗 > 0.03/s（10 分） | bot が DB にリースを更新できない。プール枯渇やフェイルオーバー直後の旧 primary 固定を疑う。更新できないまま TTL（60 秒）を過ぎると録音が止まり orphaned になる。直らなければ bot を再起動する |
| `VorelisSilentRecording` | トラック有・セグメント無の COMPLETED > 0（15 分） | パケットは届いたのに音声が保存されなかった取りこぼしで、自然回復しない。Web の録音一覧で「無音」を選び、該当を確認する。原因は bot の spool 書き込み失敗か DB 投入失敗（AsyncSegmentSink の Could not store a segment が手がかり。`vorelis_segments_skipped_total` が増えていれば保存側、0 のままなら受信側）。直っても失われた音声は戻らない（[ADR 0052](../adr/0052-silent-recordings.md)） |
| `VorelisIncompleteRecording` | 終端状態＋工程（finalize/mix/transcribe/summary）の恒久失敗 > 0（15 分） | 処理は終わったが工程（finalize/mix/transcribe/summary。per-segment は対象外）の恒久失敗が残り、成果物（ミックス・文字起こし・議事録）が欠けている可能性。再投入しないと直らない。Web の録音一覧で「工程失敗」を選び、該当の `last_error` と依存サービス（S3/DB/STT/LLM）を直してから録音詳細の「処理を再投入」で再実行する（[ADR 0053](../adr/0053-incomplete-sessions.md)） |
| `VorelisJobRunningTooLong` | 1 時間超 RUNNING のジョブ > 0（15 分） | LLM/STT の上流が無応答でハンドラが返っていない。LiteLLM(vLLM)・STT の稼働と `last_error` / `attempts` を確認。上流復旧後に再試行で完了するが、必要なら新キーで再投入する（同一キーは再実行されない） |
| `VorelisUploadFailures` | 失敗 > 0.2/s（10 分） | バケット・認証・エンドポイント・ネットワーク。スプールは消えないのでデータは残る |
| `VorelisJobLeaseLost` | 実行中ジョブのリース喪失 > 0.01/s（10 分） | ハンドラ実行中にリース更新が失敗/横取りされ中断・再試行されている。再試行で直るが無駄と遅延が出る。DB（プール枯渇・フェイルオーバー直後の旧 primary 固定）を疑い、直らなければワーカーを再起動する。長時間ハンドラと短いリースの組み合わせも見直す |
| `VorelisJobDurationSlow` | p95 > 300 秒（15 分） | ffmpeg・STT の待ち・DB 遅延 |
| `VorelisApi5xx` | 5xx 率 > 1%（10 分） | 依存と直近デプロイ。ログの trace_id で追う |
| `VorelisApiLatencyHigh` | p95 > 500ms（15 分） | 設計目標の超過。DB のインデックスと N+1 を確認 |
| `VorelisMetricsMissing` | `vorelis_jobs_pending` が 10 分無い | スクレイプ設定・トークン・ポート |

ルールは `promtool check rules deploy/prometheus/alerts.yaml` で検証する（CI でも実行）。

### Kubernetes 側のアラート（`kigawa-net/k8s` の `vorelis/`）

Pod・エンドポイント・外形など、アプリのメトリクスでは拾えない異常はマニフェスト側で管理する
（`vorelis-prometheusrule.yaml`）。重症度はすべて warning で Alertmanager の `discord` に届く。

| アラート | 条件 | 意味 / 一次対応 |
|---|---|---|
| `VorelisHealthCheckFailed` | 外形 `/healthz` が 3 分失敗 | Cloudflare〜Ingress〜web〜api の経路、TLS、Pod を確認 |
| `VorelisEndpointsEmpty` | api/web の Ready が 1 分 0 | 502/503 の直接原因。Pod の状態とイメージ取得を確認 |
| `VorelisSttHealthCheckFailed` | STT `/health` が 5 分失敗 | 文字起こしが失敗し続ける。OOMKilled とモデルのロードを確認 |
| `VorelisContainerRestarted` | 15 分以内に再起動 | `kubectl describe pod` の Last State が OOMKilled か liveness かを確認 |
| `VorelisWorkerMemoryHigh` | worker が limit の 85% 超（10 分） | 長い録音のミックス中。OOM 前に処理状況を確認 |
| `VorelisSttMemoryHigh` | STT が limit の 85% 超（10 分） | チャンクサイズ・同時リクエスト・OOMKilled を確認 |
| `VorelisDbBackupStale` | 36 時間バックアップ成功なし | CronJob `vorelis-db-backup`、S3 バケット、認証情報を確認 |
| `VorelisDbMetricsDown` | exporter の `up` が 0（10 分） | exporter Pod、Secret `vorelis-db-metrics`、DB ユーザーを確認 |
| `VorelisDbReplicationLag` | レプリカ遅延 > 120 秒（10 分） | I/O/SQL スレッド、primary の書き込み量を確認。遅延中のフェイルオーバーはデータ欠損につながる |
| `VorelisDbReplicaNotRunning` | I/O または SQL スレッド停止（5 分） | `SHOW SLAVE STATUS` の `Last_Error` / `Last_IO_Error` を確認 |
| `VorelisDbConnectionsHigh` | 接続数が上限の 80% 超（10 分） | プール枯渇・接続リークを疑い、`max_connections` と HikariCP を確認 |

STT は `/metrics` を持たないため、blackbox-exporter で `/health` を直接見ている
（Probe `vorelis-stt-health`）。

### DB メトリクス（mysqld-exporter）

MariaDB のレプリケーション遅延と接続数は、`vorelis-db-metrics` Deployment の
mysqld-exporter が各 DB Pod（`vorelis-db-repl-0/1/2`）から取得する。
MariaDB CR の `spec.metrics` は exporter 追加のために DB Pod をローリング再起動するため、
独立した Deployment にしている。

- `replica` ラベルが Pod の番号（`0` / `1` / `2`）を表す。遅延とスレッド状態は
  レプリカにだけ存在する（primary では `mysql_slave_status_*` が出ない）。
- exporter 用の Secret `vorelis-db-metrics`（`username` / `password`）と DB ユーザー
  `vorelis_metrics` は Git 管理外。クラスタ再構築時は
  `GRANT SELECT, PROCESS, BINLOG MONITOR, SLAVE MONITOR ON *.*` で作り直す。
- mysqld-exporter v0.16 は `DATA_SOURCE_NAME` を廃止し、`--mysqld.username` と
  `MYSQLD_EXPORTER_PASSWORD` を使う。`SLAVE MONITOR` が無いと `SHOW SLAVE STATUS` が
  拒否される（2026-12-03 実測）。

