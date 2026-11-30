# ADR 0040 実環境の検証スクリプト

## 決定

実 Discord 環境でのエンドツーエンド検証を `scripts/first-connection.sh` にまとめる。
手順書（[first-connection.md](../operations/first-connection.md)）は判断の理由と切り分けを、
スクリプトは**同じ手順を再現可能に実行して合否を出す**役割にする。

## スクリプトが行うこと

1. `.env` の必須項目（トークン・Guild・VC・DB）を確認する
2. `docker compose --profile bot up -d --build` でスタックを起動する
3. **自動録音**（`VORELIS_AUTO_START=true`）で VC への参加を待つ（既定 300 秒）
4. `recording_segments` が 1 件以上になる（= 音声を受信し S3 へ転送できた）まで待つ
5. `docker compose stop bot` で正常停止し、確定処理を走らせる
6. セッションが `COMPLETED` になるまで待つ（既定 600 秒）
7. `recording_exports` の `mixed.ogg` を S3 から取得し、worker の `ffprobe` で
   `codec_name=opus` と `duration > 0.2s` を確認する
8. 文字起こし・議事録・欠損の件数を表示する（無効なら 0）

## 設計上の判断

- **自動録音を使う**: スクリプトからスラッシュコマンドは打てない。`VORELIS_AUTO_START=true` で
  「対象 VC に人がいれば録音を開始する」ポリシーを作る。既にポリシーがある Guild では
  その設定が優先される（手動で有効化する必要がある）。
- **人の操作を 1 箇所に限定**: VC への参加と発話だけを人間に任せ、それ以外は自動で待つ・確認する。
- **失敗時にログを出す**: 待機がタイムアウトしたら bot / worker のログ末尾を表示して終了する。
- **CI では実行しない**: 実トークンと人間の参加が必要なため。CI は compose スモーク（ADR 0037）まで。

## 既知の制約

- 録音の開始は「参加から既定 10 秒」なので、待機中に VC から離れると開始しない。
- 同意していないユーザーの音声は保存されない（同意コマンドが必要）。自分の音声が入らない場合は
  `/record consent` を実行してから再試行する。
- STT / LLM / Webhook は環境変数で有効化した場合のみ確認される（件数を表示するだけ）。
- スクリプトは対象 VC の録音を 1 回行うだけで、複数 VC・長時間・再接続は対象外。
