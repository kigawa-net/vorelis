# Vorelis

Preserve every conversation.

Discord のボイスチャンネル会話を録音・保存するセルフホスト型システム。
現在は **Phase 01（録音エンジン）の実現可能性検証** の段階で、DAVE 音声の受信と
話者別の Opus パケット保存、保存済みセッションの Ogg Opus 変換を実装している。

- 要件・基本設計: 別途管理（このリポジトリには未収録）
- 検証結果: [docs/adr/0001-dave-receive-spike.md](docs/adr/0001-dave-receive-spike.md)
- 保存形式: [docs/specs/opuspack-v0.md](docs/specs/opuspack-v0.md)

## 構成

```
apps/spike-bot/   受信スパイク（JDA + JDAVE）
modules/audio-codec/  OpusPack の読み書きと Ogg Opus 出力
docs/adr/         設計判断の記録
docs/specs/       保存形式などの仕様
```

## 必要なもの

- JDK 25（JDAVE が FFM を使うため）
- Kotlin 2.2 は JVM 24 までのバイトコードしか出力しないため、コンパイルターゲットは 24、
  実行は JDK 25。Gradle の依存解決は Java 25 の variant を選ぶ。

## 検証

```bash
./gradlew build        # コンパイルとユニットテスト
./gradlew :apps:spike-bot:run --args=--check-dave
# => DAVE native loaded (max protocol version: 1)
```

`--check-dave` は Discord に接続せず、libdave のネイティブライブラリのロードと
プロトコルバージョンの取得だけを行う。

## 実接続（未検証）

```bash
VORELIS_TOKEN=... VORELIS_GUILD_ID=123 VORELIS_CHANNEL_ID=456 \
  ./gradlew :apps:spike-bot:run
```

VC に参加して録音を開始し、`recordings/session-*/<user-id>/000001.opuspack` に保存する。
Ctrl-C で停止する。Discord への実接続、DAVE のネゴシエーション、実音声のデコードは
まだ検証していない。

## Ogg Opus への変換

```bash
./gradlew :apps:spike-bot:run --args="--mux recordings/session-xxx out.ogg"
```

セッション内の話者別ファイルを読み、経過時刻順（同時刻は符号なしユーザー ID 順）に
1 本の Ogg Opus に並べる。変換したレコード数、CRC 不一致、切り詰めによるスキップ数を表示する。

## 既知の制約

- Ogg 出力は 20 ms パケット・2 チャネル出力を前提とする。話者別パケットを時系列に
  **連結** するため、同時発話は混ざらず直列化される（発話の重なり分だけ再生時間が伸びる）。
  本来の結合は Phase 01 の FFmpeg ミックスで行う。欠損時間は無音を挿入せず granule position に
  反映するため、再生時刻の扱いはプレーヤーに依存する。
- `--mux` は変換前に全パケットをメモリへ読み込む。長時間セッションではメモリ消費が大きい
  （ストリーミング変換は未実装）。
- 欠損・重複・順序逆転はカウントのみで、OpusPack には欠損レコードを書いていない。
- 録音は 1 プロセス 1 VC。複数 VC や水平スケーリングは未対応。
- DAVE 実装は JDAVE のみ。libdave-jvm は未検証。
