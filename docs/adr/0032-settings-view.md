# ADR 0032: Settings 画面（読み取り専用）

## 状況

Web で唯一「準備中」だった Settings を実装する。サーバー設定（保持期間、STT / 議事録の有効化、Webhook、メトリクス、録音パラメータ）は
すべて環境変数で与えられ、プロセス起動時に読まれる。運用者が「今どの機能が有効か」を確認する手段が無かった。

## 決定

### 読み取り専用にする

- `GET /api/v1/settings` と `/settings` 画面は**可視化のみ**で、設定の書き込み API は作らない。
- 理由: 値の正本は環境変数（デプロイ定義）であり、画面から変えると定義と実行状態が食い違う。
  bot / worker は起動時にしか読まないため、API で書いても反映されない。秘密を扱う書き込み経路は攻撃面も増やす。
- 録音ポリシー（Guild / チャンネル別）は DB に保存される運用データなので、従来どおり `/channels` で編集する（[ADR 0026](0026-policy-editing.md)）。
  Settings に編集 UI は**未実装**で、今後も環境変数の編集は予定しない。

### 返す情報

認証必須（Guild 権限は不要。サーバー全体の情報のため）。

| 項目 | 内容 |
|------|------|
| `version` | Gradle の `project.version`（未指定なら `0.0.0-dev`）。ビルド時に `vorelis-version.txt` として同梱 |
| `retention` | `enabled`（`VORELIS_RETENTION_DAYS` > 0）, `days`, `sweepSeconds` |
| `stt` / `summary` | `enabled`（`VORELIS_STT_ENABLED` / `VORELIS_SUMMARY_ENABLED`） |
| `webhook` | `configured`（`VORELIS_WEBHOOK_URL` の有無のみ） |
| `metrics` | `enabled`（`VORELIS_METRICS_TOKEN` の有無のみ） |
| `recording` | `segmentSeconds` / `reconnectAttempts` / `gapMinMillis`。未指定は `null`（bot の既定値は API から分からない） |

### 返さない情報

Webhook の URL と secret、STT / LLM の API key・base URL・モデル名、メトリクスのトークン、Discord トークン、セッション秘密、DB / S3 の接続情報。
レスポンスは「真偽値と数値だけ」を持つ専用の型で組み立て、環境変数の文字列をそのままコピーしない。テストで秘密が本文に出ないことを検証する。

不正な値（数値でない、範囲外）は API では既定値扱いにする。起動検証は各プロセスの責務で、画面を壊さないことを優先する。

### API と bot / worker の環境変数の差異

値は **API プロセスの環境変数**から読む。bot / worker は別プロセス（別 Pod）で、環境変数が異なる場合は表示が実際の動作と一致しない。
compose / Helm で同じ env を共有していることが前提で、画面にもその旨を注記する。
将来、bot / worker から設定を報告させる（DB やハートビート経由）構成にすれば差異を解消できるが、今回は対象外。

## 影響

- 運用者は有効な機能を一覧で確認できる。変更は従来どおりデプロイ定義の環境変数で行い、手順は [初回接続手順書](../operations/first-connection.md) に従う。
