# ADR 0050 ダッシュボードの閲覧を Discord の管理権限で制御する

## 状態

採用。

## 背景

vorelis の運用メトリクスは Prometheus にあり、ダッシュボード `vorelis-overview`
（ConfigMap `grafana-dashboard-vorelis`）も既にある。しかし Grafana 本体は
`prometheus.kigawa.net` の共有インスタンスで、そこに Discord の認証を掛けることはできない。
一方、要件は「ダッシュボードの閲覧を各ギルドの管理権限保持者だけに限定し、
追加のログイン画面は出したくない」というもの。

## 決定

- **vorelis 専用 Grafana を新設する**（namespace `kigawa-net-vorelis`、
  `https://vorelis.kigawa.net/grafana/`）。既存の prometheus.kigawa.net の Grafana は無改変。
- **認可は nginx の `auth_request` で行う**。サブリクエストは
  `GET /api/v1/grafana/auth` で、セッション Cookie だけで判定する
  （auth_request のサブリクエストは GET 固定・Cookie 継承）。
  - `401` → Discord ログインへリダイレクト（`error_page 401 = @grafana_login`）
  - `403` → 権限なし（`403` のときだけエラーページ）
  - `204` → 許可。`X-WEBAUTH-USER` にユーザー ID を載せて返す
- nginx は **204 のときだけ** `X-WEBAUTH-USER` を Grafana へ渡す。Grafana 側は
  auth proxy（`GF_AUTH_PROXY_ENABLED=true`、`GF_AUTH_PROXY_AUTO_SIGN_UP=true`、
  `GF_USERS_DEFAULT_ORG_ROLE=Viewer`）でユーザーを自動作成する。**追加ログインは不要**。
- 許可条件は「Bot が知る Guild のいずれかで `MANAGE_GUILD` / `ADMINISTRATOR` を持つ」
  = 既存の `resolveMembership` → `manageGuildIds`。固定ロール ID は使わない。
- `/grafana/` の proxy 先は **リクエストごとに名前解決する**（`resolver` + 変数 `proxy_pass`）。
  Grafana の Service が存在しなくても web は起動でき、影響は `/grafana/` の 502 のみに閉じる。
- ダッシュボードは既存 ConfigMap `grafana-dashboard-vorelis` を file provisioning で読み込み、
  datasource は uid `prometheus` の専用プロビジョニング（prometheus-helm の Service を直接参照）。
- 二重防御として NetworkPolicy（ingress は `vorelis-web` Podのみ）と
  auth proxy の `GF_AUTH_PROXY_WHITELIST`（pod CIDR）を掛ける。

## 影響

- Grafana のロールは Viewer（閲覧のみ）。ダッシュボードの編集は管理者が
  `kubectl exec` + `grafana-cli` で行う。
- `/api/v1/grafana/auth` はレート制限の対象外。Grafana はアセット1件ごとに
  auth_request を叩くためで、コストは HMAC 検証 1 回（権限ありの場合のみ DB 1 クエリ）。
- `/grafana/` の CSP はアプリ用とは別に上書きする（Grafana がインラインの
  スタイル/スクリプトを使うため）。
- 未ログイン時のログイン後戻り先は `$uri`（クエリなし）。ダッシュボードの
  時間範囲などのクエリは引き継がれない。
