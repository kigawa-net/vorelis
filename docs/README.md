# ドキュメント

| ディレクトリ | 内容 |
|---|---|
| [architecture/overview.md](architecture/overview.md) | 全体構成・データフロー・検証・既知の制約 |
| [specs/](specs/) | 保存形式などの仕様（[OpusPack v0](specs/opuspack-v0.md)） |
| [operations/](operations/) | 初回接続・監視・バックアップの手順書 |
| [adr/](adr/) | 設計判断の記録（下の一覧） |

## 運用手順

- [初回の実接続](operations/first-connection.md) — compose 起動から Discord 接続、確認項目、切り分け
- [監視と SLO](operations/monitoring.md) — メトリクス、SLO、アラートと一次対応
- [バックアップとリストア](operations/backup-restore.md) — DB と S3 の取得・復元
- [Kubernetes への配備](operations/kubernetes.md) — k8s マニフェストの場所と前提

## ADR 一覧

| # | 決定 |
|---|---|
| [0001](adr/0001-dave-receive-spike.md) | DAVE 音声受信の実現可能性（JDA + JDAVE） |
| [0002](adr/0002-audio-mixing.md) | 音声結合は FFmpeg に PCM デコードさせ、JVM で加算・クリップ |
| [0003](adr/0003-persistence-and-job-queue.md) | MariaDB の永続化と `SKIP LOCKED` ジョブキュー |
| [0004](adr/0004-storage-layout.md) | オブジェクトキー設計、スプールの原子的書き込み、条件付き PUT |
| [0005](adr/0005-worker-loop.md) | ワーカーのループ、リース更新、graceful shutdown |
| [0006](adr/0006-finalize-and-mix.md) | 録音確定とミックス（入力は S3 + DB） |
| [0007](adr/0007-bot-recording-pipeline.md) | bot の録音パイプラインと FINALIZE の順序保証 |
| [0008](adr/0008-api-auth-and-authorization.md) | 管理 API の認証（HMAC セッション）と Guild 単位の認可 |
| [0009](adr/0009-container-and-deployment.md) | コンテナイメージと Helm 配備 |
| [0010](adr/0010-web-ui.md) | Web 管理画面（Vite + React） |
| [0011](adr/0011-mcp-server.md) | 読み取り専用の MCP サーバー（stdio、Guild allowlist） |
| [0012](adr/0012-transcription.md) | 文字起こしは OpenAI 互換 STT に委譲 |
| [0013](adr/0013-summarization.md) | OpenAI 互換 LLM による議事録生成 |
| [0014](adr/0014-web-transcript-view.md) | 録音詳細での文字起こし・議事録表示（自前 Markdown） |
| [0015](adr/0015-metrics.md) | Micrometer / Prometheus メトリクス |
| [0016](adr/0016-rate-limit-and-audit.md) | レート制限と監査ログ |
| [0017](adr/0017-consent-and-commands.md) | 録音同意と `/record` コマンド |
| [0018](adr/0018-retention-and-deletion.md) | 保持期間による削除 |
| [0019](adr/0019-webhooks.md) | 署名付き Webhook |
| [0020](adr/0020-auto-recording-policy.md) | 自動録音ポリシー（開始・停止遅延） |
| [0021](adr/0021-audit-log-view.md) | 監査ログ閲覧と `manageGuildIds` |
| [0022](adr/0022-reconnect-and-gaps.md) | VC 切断からの復旧とセッション欠損 |
| [0023](adr/0023-packet-loss-gaps.md) | パケット欠損を gap として記録 |
| [0024](adr/0024-load-testing.md) | 負荷試験のハーネスと結果 |
| [0025](adr/0025-full-text-search.md) | 全文検索は LIKE（日本語・MariaDB の制約） |
| [0026](adr/0026-policy-editing.md) | ポリシー編集 API / Web |
| [0027](adr/0027-allowed-roles.md) | Allowed Roles |
| [0028](adr/0028-live-and-transcripts.md) | Live sessions / Transcripts 画面 |
| [0029](adr/0029-doctor.md) | 自己診断 `--check` |
| [0030](adr/0030-surfacing-gaps.md) | 欠損の可視化 |
| [0031](adr/0031-async-segment-sink.md) | セグメント書き込みの非同期化 |
| [0032](adr/0032-settings-view.md) | Settings 画面（読み取り専用） |
| [0033](adr/0033-tracing.md) | OpenTelemetry トレーシング |
| [0034](adr/0034-speaker-attribution.md) | 話者識別（トラック別 STT） |
| [0035](adr/0035-multi-vc-leases.md) | 複数 VC の同時録音とチャンネルリース |
| [0036](adr/0036-migration-upgrades.md) | マイグレーションのアップグレード検証 |
| [0037](adr/0037-compose-smoke.md) | compose スモークテスト |
| [0038](adr/0038-monitoring-alerts.md) | SLO とアラートルール |
| [0039](adr/0039-backup-restore.md) | バックアップとリストア |
| [0040](adr/0040-first-connection-script.md) | 実環境の検証スクリプト |
| [0041](adr/0041-mariadb-ha.md) | MariaDB の高可用性（提案・未実施） |
| [0042](adr/0042-empty-channel-auto-stop.md) | 手動録音も VC が無人になったら自動停止する |
| [0043](adr/0043-live-transcription.md) | 録音中のリアルタイム文字起こしと暫定議事録 |
| [0044](adr/0044-chat-in-minutes.md) | 録音中のテキストチャットを議事録に含める |
| [0045](adr/0045-session-guild-refresh.md) | セッションのギルド一覧をリクエストごとに解決する |
| [0046](adr/0046-stt-accuracy.md) | 文字起こしの精度改善（GPU + 日本語特化モデル + VAD） |
| [0047](adr/0047-processing-progress.md) | 録音詳細に後処理の進行状況を出す |
| [0048](adr/0048-stuck-filter.md) | 録音一覧で停滞した後処理を絞り込む |
| [0049](adr/0049-requeue-processing.md) | 停滞した後処理を画面から再投入する |
| [0050](adr/0050-grafana-dashboard-access.md) | ダッシュボードの閲覧を Discord の管理権限で制御する |
