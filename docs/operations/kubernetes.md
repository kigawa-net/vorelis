# Kubernetes への配備

マニフェストはインフラ用リポジトリ [kigawa-net/kigawa-net-k8s](https://github.com/kigawa-net/kigawa-net-k8s) の
`vorelis/` にあり、ArgoCD で同期する。このページはアプリ側から見た前提と手順をまとめる。

## 構成（k8s リポジトリ側）

| リソース | 内容 |
|---|---|
| `vorelis/ns.yaml` | Namespace `kigawa-net-vorelis` |
| `vorelis/vorelis-db.yaml` | MariaDB（operator）+ Database / User / Grant |
| `vorelis/vorelis-spool-pvc.yaml` | bot と worker が共有するスプール（RWX rook-cephfs 20Gi） |
| `vorelis/vorelis-config-cm.yaml` | 非秘密の環境変数（DB host、S3 endpoint、機能フラグ） |
| `vorelis/vorelis-secrets-bws.yaml` | Bitwarden SM → Secret（DB / アプリ / S3） |
| `vorelis/vorelis-api.yaml` | API（2 レプリカ、`/healthz` プローブ） |
| `vorelis/vorelis-worker.yaml` | ジョブ実行（1 レプリカ、ffmpeg 同梱） |
| `vorelis/vorelis-bot.yaml` | 録音 bot 1（全 Guild を処理。1 レプリカ） |
| `vorelis/vorelis-bot-2.yaml` | 2 つ目の録音 bot（複数 VC 用、初期 0 レプリカ） |
| `vorelis/vorelis-stt.yaml` | 自前の文字起こし（Speaches / faster-whisper、CPU）とモデル用 PVC |
| `vorelis/vorelis-web.yaml` | Web（nginx、`/api` を api へプロキシ） |
| `vorelis/vorelis-ingress.yaml` | `vorelis.kigawa.net` → web |
| `vorelis/vorelis-backup-cronjob.yaml` | 日次 DB ダンプと S3 へのバックアップ |
| `vorelis/vorelis-servicemonitor.yaml` / `vorelis-prometheusrule.yaml` | 監視とアラート |
| `vorelis/vorelis-pdb.yaml` / `vorelis-*-svc.yaml` | 可用性とメトリクス用 Service |
| `apps/vorelis-app.yml` | ArgoCD Application |

## 前提

1. **イメージ**: main への push で `.github/workflows/release.yml` が
   `harbor.kigawa.net/library/vorelis-{api,worker,bot,web}:main` と `:<コミットの完全な SHA>` を push する。
   masnifest は **完全な SHA の不変タグ**を参照する（`:main` は巻き戻しで古いビルドを指すことがある）。
   配備は k8s リポジトリの `vorelis/vorelis-*.yaml` の `image` を新しい SHA に書き換えて main へ push する。
   GitHub の Secrets の `HARBOR_USERNAME` / `HARBOR_PASSWORD` には、Harbor のプロジェクト限定ロボット
   （`robot$library+vorelis-ci`、repository の push/pull のみ）を設定している。
2. **S3**: Ceph RGW のバケット `vorelis-recordings` と `vorelis-backups`、およびユーザー。
   作成手順は k8s リポジトリの `vorelis/README.md`。ブラウザーから RGW へは到達できないため、
   音声の再生・ダウンロードは API が中継する（[ADR 0010](../adr/0010-web-ui.md)）。
3. **Bitwarden SM**: `vorelis-secrets-bws.yaml` の `REPLACE_ME_*` を実 ID に置き換える。
4. **Discord アプリ**: リダイレクト `https://vorelis.kigawa.net/api/v1/auth/discord/callback`、
   Bot 権限（View Channels / Connect / Speak / Send Messages）、Intent `GUILD_VOICE_STATES`。
   **VC のチャンネル上書き**で拒否されていないことも確認する（招待時の権限はロールに付く）。
5. **DNS**: `vorelis.kigawa.net` を Cloudflare からクラスタへ。

## 手順

1. 上の前提を満たす
2. `kigawa-net-k8s` の `main` にマージ（ArgoCD が同期）
3. `kubectl -n kigawa-net-vorelis get pods` で api / worker / web が Running
4. `curl https://vorelis.kigawa.net/healthz` → `{"status":"ok"}`
5. Bot は既定で招待されている全 Guild を処理する（`VORELIS_GUILD_ID` / `VORELIS_CHANNEL_ID` は任意。
   設定すると対象を絞る）。有効化は `kubectl -n kigawa-net-vorelis scale deploy/vorelis-bot --replicas=1`
6. 実音声の確認は [first-connection.md](first-connection.md) の手順（`scripts/first-connection.sh` は
   compose 前提なので、k8s では手動手順または同等の確認を行う）

## 注意

- **1 Bot = 1 VC**。複数 VC は Bot アカウントごとに Deployment を分ける（[ADR 0035](../adr/0035-multi-vc-leases.md)）。
  `vorelis-bot-2.yaml` は 2 つ目用で、既定は `replicas: 0`。有効化するには Bitwarden の
  `vorelis-app` に `bot-token-2` を追加し、`VORELIS_CHANNEL_ID` を必要に応じて設定してから
  `kubectl -n kigawa-net-vorelis scale deploy/vorelis-bot-2 --replicas=1` を実行する。
  bot の Service は `vorelis.kigawa.net/role: bot` で全 Bot のメトリクスをまとめて拾う。
- bot と worker は同じスプール（RWX）を見る。RWO のみの場合は同一ノードに固定する。
- `/metrics` は Ingress に載せない（トークン必須、クラスタ内スクレイプ専用）。
- 保持期間は既定 0（無効）。有効化すると録音が自動削除される（[ADR 0018](../adr/0018-retention-and-deletion.md)）。
- バックアップは `vorelis-backup-cronjob.yaml` が日次で実行する（[backup-restore.md](backup-restore.md)）。
- 文字起こしは自前の `vorelis-stt`（Speaches / faster-whisper、CPU 推論）を使う。モデルは PVC に保存され、
  初回だけダウンロードする。話者別文字起こし（`VORELIS_STT_PER_TRACK`）は話者数だけ推論するため遅い。
- 議事録は litellm 経由で `production-llm` を呼ぶ。上流は同時要求を FIFO で待たせるため、
  `VORELIS_LLM_TIMEOUT_SECONDS` を短くしすぎると再試行で待ちが伸びる。

## リポジトリへの反映

vorelis と kigawa-net-k8s は **GitHub と Forgejo（git.kigawa.net）の両方**に remote がある。
自動同期はないため、変更は両方へ push する（片方だけに push すると、もう片方の履歴から消える）。
GitHub への push は repo admin 権限のあるアカウントで行う。
