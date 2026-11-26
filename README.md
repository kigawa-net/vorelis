# Vorelis

Preserve every conversation.

Discord のボイスチャンネル会話を録音・保存するセルフホスト型システム。
Phase 01 では DAVE 音声の受信、話者別の Opus パケット保存、保存済みセッションの Ogg Opus ミックスを実装した。
Phase 02 の一部として、MariaDB の永続化基盤とジョブキューを実装している。

- 要件・基本設計: 別途管理（このリポジトリには未収録）
- 検証結果: [docs/adr/0001-dave-receive-spike.md](docs/adr/0001-dave-receive-spike.md)
- 音声結合の設計: [docs/adr/0002-audio-mixing.md](docs/adr/0002-audio-mixing.md)
- 永続化とジョブキューの設計: [docs/adr/0003-persistence-and-job-queue.md](docs/adr/0003-persistence-and-job-queue.md)
- 保存形式: [docs/specs/opuspack-v0.md](docs/specs/opuspack-v0.md)

## 構成

```
apps/spike-bot/   受信スパイク（JDA + JDAVE）
modules/audio-codec/  OpusPack の読み書きと Ogg Opus 出力
modules/audio-ffmpeg/ FFmpeg を使った話者別音声のミックス
modules/persistence-mariadb/  MariaDB の録音メタデータ永続化とジョブキュー
docs/adr/         設計判断の記録
docs/specs/       保存形式などの仕様
```

## 必要なもの

- JDK 25（JDAVE が FFM を使うため）
- Kotlin 2.2 は JVM 24 までのバイトコードしか出力しないため、コンパイルターゲットは 24、
  実行は JDK 25。Gradle の依存解決は Java 25 の variant を選ぶ。
- `--mux` には `libopus` エンコーダー付きの `ffmpeg` が PATH 上に必要。
  E2E テストには `ffprobe` も必要。

## 検証

```bash
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
./gradlew build        # コンパイルとテスト
./gradlew :apps:spike-bot:run --args=--check-dave
# => DAVE native loaded (max protocol version: 1)
```

`--check-dave` は Discord に接続せず、libdave のネイティブライブラリのロードと
プロトコルバージョンの取得だけを行う。

## MariaDB 永続化

`MariaDbPersistence.open()` は `VORELIS_DB_HOST`（既定値 `localhost`）、`VORELIS_DB_PORT`（既定値 `3306`）、
`VORELIS_DB_NAME`、`VORELIS_DB_USER`、`VORELIS_DB_PASSWORD` を読み込み、起動時に Flyway を実行する。
接続先の DB を事前に作成し、スキーマ更新権限を持つユーザーを指定する。

MariaDB 統合テストには Docker が必須。Testcontainers が MariaDB 11.8 を起動する。
Docker が利用できない環境では統合テストをスキップする。

```bash
docker info
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :modules:persistence-mariadb:test
```

## 実接続（未検証）

```bash
VORELIS_TOKEN=... VORELIS_GUILD_ID=123 VORELIS_CHANNEL_ID=456 \
  ./gradlew :apps:spike-bot:run
```

VC に参加して録音を開始し、`recordings/session-*/<user-id>/000001.opuspack` に保存する。
Ctrl-C で停止する。Discord への実接続、DAVE のネゴシエーション、実音声のデコードは
まだ検証していない。

## Ogg Opus への音声結合

```bash
./gradlew :apps:spike-bot:run --args="--mux recordings/session-xxx out.ogg"
```

話者ごとの音声を 48 kHz ステレオ PCM にデコードし、各話者の先頭パケットの
`sessionMillis` に合わせて重ね、1 本の Ogg Opus に書き出す。同時発話は同じ時間に再生される。
PCM の加算結果が ±1.0 を超えたサンプルはクリップする。

出力には `users`（入力話者数）、`packets`（有効パケット数）、`samples`（ステレオフレーム数）、
`clipped`（クリップしたチャンネル単位のサンプル数）、`silent`（ミックスが無音か）を表示する。
有効パケットが 0 件のセッションは 20 ms の無音を出力する。

## 既知の制約

- 入力は 20 ms の Opus パケットを前提とする。話者ごとの先頭パケット以降は詰めてデコードするため、
  パケット欠損や無送信区間の後は元の時刻より早く再生される。話者間の時刻合わせは記録した
  `sessionMillis` に依存する。
- `--mux` は話者単位のパケットとセッション全体のミックス用 PCM をメモリに保持する。
  長時間セッションではメモリと一時ディスクの消費が大きく、RIFF WAV のサイズ上限も適用される。
- 欠損・重複・順序逆転はカウントのみで、OpusPack には欠損レコードを書いていない。
- 録音は 1 プロセス 1 VC。複数 VC や水平スケーリングは未対応。
- DAVE 実装は JDAVE のみ。libdave-jvm は未検証。
