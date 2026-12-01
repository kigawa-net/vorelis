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
| `vorelis/vorelis-bot.yaml` | 録音 bot（**初期 0 レプリカ**） |
| `vorelis/vorelis-web.yaml` | Web（nginx、`/api` を api へプロキシ） |
| `vorelis/vorelis-ingress.yaml` | `vorelis.kigawa.net` → web |
| `apps/vorelis-app.yml` | ArgoCD Application |

## 前提

1. **イメージ**: main への push で `.github/workflows/release.yml` が
   `harbor.kigawa.net/library/vorelis-{api,worker,bot,web}:main` を push する。
   GitHub の Secrets に `HARBOR_USERNAME` / `HARBOR_PASSWORD` が必要。
   未設定の間はワークフローが自動でスキップする（`preflight` ジョブ）。
2. **S3**: Ceph RGW のバケット `vorelis-recordings` とユーザー。
   2026-12-01 時点で `cephobjectstore/prometheus-store` が `Failure`（`ceph versions` のタイムアウト）で、
   RGW が HEALTH_OK に戻るまでデプロイしない。復旧後に
   `radosgw-admin user create` / `bucket create` で作る（手順は k8s リポジトリの `vorelis/README.md`）。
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
5. Bot を有効化: ConfigMap の `VORELIS_GUILD_ID` を設定し（`VORELIS_CHANNEL_ID` は省略可）、
   `kubectl -n kigawa-net-vorelis scale deploy/vorelis-bot --replicas=1`
6. 実音声の確認は [first-connection.md](first-connection.md) の手順（`scripts/first-connection.sh` は
   compose 前提なので、k8s では手動手順または同等の確認を行う）

## 注意

- **1 Bot = 1 VC**。複数 VC は Bot アカウントごとに Deployment を分ける（[ADR 0035](../adr/0035-multi-vc-leases.md)）。
- bot と worker は同じスプール（RWX）を見る。RWO のみの場合は同一ノードに固定する。
- `/metrics` は Ingress に載せない（トークン必須、クラスタ内スクレイプ専用）。
- 保持期間は既定 0（無効）。有効化すると録音が自動削除される（[ADR 0018](../adr/0018-retention-and-deletion.md)）。
- バックアップは `docs/operations/backup-restore.md` の手順を CronJob 化する（未実装）。
