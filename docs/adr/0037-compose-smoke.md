# ADR 0037 compose スモークテスト

## 目的

`docker compose` で実際にスタックを起動し、**配線**（環境変数・ポート・マイグレーション・S3 バケット・
サービスの起動）が正しいことを確認する。ユニットテストや Testcontainers では見つからない、
`compose.yaml` / `Dockerfile` / `.env.example` の取り違えを検出するのが狙い。

## 検証項目（`scripts/compose-smoke.sh`）

1. 一時的なプロジェクト名と専用 `.env`（`.env.example` を基にダミー値を設定）で起動する
2. `mariadb` と `localstack` の healthcheck が通る
3. `api` の `/healthz` が 200 で `{"status":"ok"}` を返す
4. `worker` が running で、ログに致命的エラーが無い
5. `bot --check`（doctor）の FAIL が 0（設定・DAVE native・DB マイグレーション・S3・スプール・DB 読み取り）
6. `flyway_schema_history` の成功件数が期待どおり（現在 10 件）
7. `web` の `/` が 200 で HTML を返す
8. **ジョブ実行**: セッション・トラック・`UPLOAD_SEGMENT` を直接 DB に投入し、スプールにセグメントを置くと、
   worker が S3 へアップロードして `recording_segments` を登録し、スプールから削除する（DB → スプール → S3 の往復）
8. 成否にかかわらず `docker compose down -v` で後片付けする（`trap`）

Discord トークンは使わない（`bot` は常駐させず、`--check` の一度きり実行のみ）。

## CI

`.github/workflows/ci.yml` の `compose-smoke` ジョブで `bash scripts/compose-smoke.sh` を実行する
（`ubuntu-latest`、`timeout-minutes: 20`）。イメージは Dockerfile の BuildKit キャッシュ mount で
2 回目以降は短時間で済む。

## 限界

- **Discord 実接続・実音声・実 STT/LLM は対象外**。それらは `docs/operations/first-connection.md` の手動手順。
- 起動と読み取りのみで、録音ジョブの実行やミックス成果物の生成は確認しない（ユニット/統合テストが担当）。
- ビルドを含むため CI では数分かかる。依存キャッシュが無い初回は特に長い。

## 失敗時の切り分け

スクリプトは失敗時に各サービスのログ末尾 40 行と `docker compose ps -a` を出す。よくある原因:

- `mariadb` の healthcheck 失敗: パスワードの不一致、既存ボリュームの残骸（`down -v` で解消）
- `/healthz` が 200 にならない: `api` の起動失敗（DB 接続・必須 env の欠落）。`dc logs api` を見る
- `bot --check` の FAIL: マイグレーション未適用（api/worker の起動順）、S3 バケット未作成、スプール権限
- `web` が 200 にならない: nginx の起動失敗、`api` への proxy 設定
