# アーキテクチャ概要

Vorelis は Discord のボイスチャンネル会話を録音・保存・検索するセルフホスト型システム。
このページは実装済みの構成を俯瞰する。個々の設計判断は [ADR](../adr/) を参照。

## コンポーネント

| コンポーネント | モジュール | 責務 |
|---|---|---|
| Bot | `apps/bot` | Discord 接続（JDA + JDAVE）、Opus 受信、60 秒セグメント化、スプール確定、ジョブ投入、コマンド、自動録音、再接続 |
| API | `apps/api` | Ktor。Discord OAuth2、読み取り API、ポリシー編集、削除受付、監査ログ閲覧、`/metrics` |
| Worker | `apps/worker` | ジョブ実行（アップロード / メント確定 / ミックス / 文字起こし / 議事録 / Webhook / 削除）、保持期間 sweeper |
| MCP | `apps/mcp` | stdio の MCP サーバー。録音・文字起こし・議事録を AI エージェントへ公開 |
| Web | `web/` | React + TypeScript。録音一覧・詳細・再生、検索、監査、ポリシー、設定 |
| Spike | `apps/spike-bot` | Phase 01 の受信検証（履歴として保持） |

共通モジュール:

| モジュール | 内容 |
|---|---|
| `audio-codec` | OpusPack の読み書き、Ogg Opus 出力 |
| `audio-ffmpeg` | FFmpeg によるデコード・ミックス・エンコード |
| `persistence-mariadb` | Exposed + Flyway。リポジトリとジョブキュー |
| `storage-api` / `storage-local` / `storage-s3` | オブジェクトキー、スプール、S3 |
| `authentication` | HMAC セッション、PKCE/state、Discord OAuth クライアント |
| `transcription` / `summarization` / `webhook` | 外部サービス連携 |
| `metrics` / `observability` | Prometheus メトリクス、OpenTelemetry |

## データフロー

```
Discord VC
  │ Opus パケット（DAVE 復号済み）
  ▼
Bot: AudioReceiveHandler ──► 容量付き Channel ──► SegmentRecorder
                                                   │ 60 秒で確定（話者別）
                                                   ▼
                                          LocalSpool（fsync + rename）
                                                   │
                                                   │ UPLOAD_SEGMENT を enqueue
                                                   ▼
Worker: S3 putIfAbsent ──► recording_segments 登録 ──► スプール削除
                                                   │
Bot 停止時: FINALIZING + FINALIZE_RECORDING ───────┘
                                                   ▼
Worker: FINALIZE_RECORDING（未完了アップロードを待つ）
        └─► MIX_AUDIO: recording_segments ─► S3 から取得 ─► FFmpeg ミックス
                                                          ─► exports/mixed.ogg
                                                          ─► session COMPLETED
              ├─►（任意）TRANSCRIBE_AUDIO: OpenAI 互換 STT（話者別 or ミックス）
              │        └─►（任意）GENERATE_SUMMARY: OpenAI 互換 LLM
              └─►（任意）SEND_WEBHOOK: 署名付き POST
```

保持期間を過ぎた録音は Worker の sweeper が `DELETE_RECORDING` を投入し、
S3 → DB（派生データ含む）の順に削除する。

## ストレージ

S3 のキー（[ADR 0004](../adr/0004-storage-layout.md)）:

```
{guild-id}/{channel-id}/{session-id}/tracks/{user-id}/000001.opuspack   # 録音セグメント
{guild-id}/{channel-id}/{session-id}/exports/mixed.ogg                   # ミックス
```

録音セグメントは独自コンテナ **OpusPack v0**（[仕様](../specs/opuspack-v0.md)）。
RTP シーケンス・受信時刻・セッション相対時刻を保持し、後から再処理できる。

DB（MariaDB）の主要テーブル:

| 領域 | テーブル |
|---|---|
| カタログ | `guilds`, `channels` |
| 録音 | `recording_sessions`, `recording_participants`, `recording_consents`, `recording_tracks`, `recording_segments`, `recording_gaps`, `recording_leases` |
| ポリシー | `recording_policies`, `user_consents` |
| 処理 | `processing_jobs`（永続キュー）, `recording_exports` |
| AI | `transcripts`, `transcript_segments`, `transcript_tracks`, `summaries` |
| 運用 | `audit_logs` |

## ジョブと順序保証

| ジョブ | 内容 |
|---|---|
| `UPLOAD_SEGMENT` | スプール → S3 → セグメント登録 → スプール削除 |
| `FINALIZE_RECORDING` | `FINALIZING` へ遷移し、未完了のアップロードが無くなってから `MIX_AUDIO` を投入 |
| `MIX_AUDIO` | セグメント（S3 + DB）からミックスを作り、`COMPLETED` へ |
| `TRANSCRIBE_AUDIO` | 文字起こし（トラック別 or ミックス）。話者を `user_id` で保持 |
| `GENERATE_SUMMARY` | 文字起こしから議事録（Markdown） |
| `SEND_WEBHOOK` | 完了・削除の通知 |
| `DELETE_RECORDING` | 保持期間・手動削除 |
| `EXPORT_TRACK` | 予約（未実装） |

- 取得は `SELECT ... FOR UPDATE SKIP LOCKED` + リース（[ADR 0003](../adr/0003-persistence-and-job-queue.md)）。
- 完了・失敗は所有者と試行番号が一致する場合のみ受け付ける（at-least-once）。
- 順序は `processing_jobs.session_id` と `hasOutstanding` で保証する（[ADR 0007](../adr/0007-bot-recording-pipeline.md)）。

## 録音の正しさを守る仕組み

| 仕組み | 内容 |
|---|---|
| 同意 | Guild×ユーザー単位で永続。未同意の音声は保存せず、撤回時はバッファ済みも破棄（[ADR 0017](../adr/0017-consent-and-commands.md)） |
| 欠損 | 切断（セッションレベル）とパケット欠損（`packet.loss`）を `recording_gaps` に記録（[0022](../adr/0022-reconnect-and-gaps.md), [0023](../adr/0023-packet-loss-gaps.md)） |
| 再接続 | 指数バックオフ（2 秒〜60 秒）。尽きたら録音済みデータを捨てないよう `FINALIZING` へ |
| 二重録音の防止 | チャンネル単位の DB リース。1 Bot = 1 VC で複数 VC を並行運用（[0035](../adr/0035-multi-vc-leases.md)） |
| スプール | 有界キュー + 専用スレッド。fsync をパケット消費から切り離す（[0031](../adr/0031-async-segment-sink.md)） |
| 冪等性 | ジョブの冪等キー、S3 の条件付き PUT、upsert、transcript の部分置換 |

## セキュリティ

- **認証**: Discord OAuth2（PKCE + state）。8 時間の HMAC 署名セッション（HttpOnly Cookie / Bearer）。
- **認可**: Guild 単位。`manageGuildIds` でサーバー管理操作を制限。権限外は一覧 403 / ID 参照 404。
- **テナント分離**: `guild_id` でクエリを絞る。MCP は allowlist 必須。
- **レート制限**: ユーザー / IP 単位のトークンバケット（[0016](../adr/0016-rate-limit-and-audit.md)）。
- **監査**: ログイン・ダウンロード・拒否・同意・ポリシー・削除を `audit_logs` に記録。
- **秘密**: 環境変数 / Secret。ログ・例外にトークンやパスワードを出さない。

## 配備

- **Compose**（開発・小規模）: MariaDB + LocalStack(S3) + api/worker/web。bot は profile。
- **Helm**（Kubernetes）: bot/api/worker/web の Deployment、api/web の Service、スプール PVC（RWX 既定、RWO 時は同居）、
  外部の MariaDB / S3 を前提（[ADR 0009](../adr/0009-container-and-deployment.md)）。
- 監視は Prometheus の pull。`/metrics` はトークン必須で Ingress に載せない（[0015](../adr/0015-metrics.md), [0038](../adr/0038-monitoring-alerts.md)）。

## 運用手順

- 初回接続: [docs/operations/first-connection.md](../operations/first-connection.md)
- 監視・SLO: [docs/operations/monitoring.md](../operations/monitoring.md)
- バックアップ / リストア: [docs/operations/backup-restore.md](../operations/backup-restore.md)

## 検証

| 種別 | 内容 |
|---|---|
| ユニット / 統合 | Kotlin 346 + Web 64（Testcontainers で MariaDB 11.8 と LocalStack を使用） |
| compose スモーク | 実イメージで起動し、healthz・doctor・Flyway・web・**ジョブ往復（spool → S3 → DB）** を確認（[0037](../adr/0037-compose-smoke.md)） |
| バックアップ復元 | 投入 → バックアップ → 破壊 → リストア → 一致確認（[0039](../adr/0039-backup-restore.md)） |
| 負荷 | 20 話者 × 長時間相当を加速実行（[0024](../adr/0024-load-testing.md)） |
| 未検証 | **実 Discord 接続・実 OAuth・実 STT/LLM**（資格情報が必要） |

## 既知の制約

- 実環境での Discord / DAVE / OAuth は未検証。
- 複数 VC は Bot アカウントごとに 1 プロセスが必要（Bot シャーディングは未対応）。
- 文字起こしは話者別にすると STT 呼び出しが話者数倍になる。
- 全文検索は `LIKE` ベースで索引が効かない（日本語のため FULLTEXT を使えない）。
- レート制限と sweeper は単一インスタンス前提の部分がある。
