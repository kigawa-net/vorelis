# 0001 DAVE 音声受信スパイク

## 目的

Phase 01 では、Discord VC の DAVE 音声を Kotlin/JVM で受信し、JDA が渡す Opus パケットを話者別にローカル保存できる構成を検証する。VC 参加を録音開始とする。

## 選定

JDA 6.7.0 と JDAVE 0.1.8 を採用する。JDA の `AudioModuleConfig` に `JDaveSessionFactory` を指定し、Linux x86-64 用の JDAVE native を実行時依存に追加する。JDAVE の FFM 呼び出しに Java 25 と `--enable-native-access=ALL-UNNAMED` を使う。Kotlin 2.2 のコンパイル出力は JVM 24 を対象とする。

代替候補は libdave-jvm。今回の検証は JDA 用のセッションファクトリを提供する JDAVE で行い、libdave-jvm との統合は未検証。

## 受信と保存

受信コールバックで時刻と RTP シーケンス番号を記録し、容量 1,024 のチャネルに `trySend` する。容量に達した場合は到着パケットを捨てる。消費コルーチンがユーザー別に [OpusPack v0](../specs/opuspack-v0.md) を追記し、ファイル内の経過時間が 60 秒に達したパケットでローテーションする。

シーケンス番号は `(userId, ssrc)` ごとに観測する。最後に前進した番号からの差を 16 ビットで計算し、1〜32,767 を前進と判定する。前進時に飛び越した番号を欠損として累積し、遅着があっても累計は戻さない。既出の番号は重複、未観測の後方番号は順序逆転として数える。5 秒ごとのログの `missing` は RTP シーケンス欠損とキュー満杯時のドロップの合計。 `bytesWritten` はファイルヘッダーを含め、ライターが受け付けたバイト数。

## 検証結果

Linux x86-64 と Ubuntu OpenJDK 25.0.5.1 で `./gradlew build` と `./gradlew test` が成功した。ユニットテスト 5 件で OpusPack v0 のバイト列と CRC、RTP シーケンスの欠損・重複・順序逆転・周回・ストリーム分離、60 秒境界のファイル分割を確認した。`VORELIS_TOKEN` 未設定で起動すると usage を表示して終了コード 0 を返した。

`./gradlew :apps:spike-bot:run --args=--check-dave` は Discord に接続せず、`LibDave.getMaxSupportedProtocolVersion()` を FFM 経由で呼び出した。native のロードと呼び出しに成功し、`DAVE native loaded (max protocol version: 1)` が出力された。

## 未検証事項

- Bot の認証・権限と対象 VC への参加、DAVE のネゴシエーション、再接続時や参加者の増減時の鍵更新。
- 実際の Opus コールバック、話者と SSRC の対応、複数話者のファイル出力と保存パケットのデコード。
- 実トラフィックでのキュー飽和時のドロップ率と長時間録音の挙動。

## 追記（2026-12）

JDAVE 0.1.8 は受信パケットの復号が全て失敗する不具合（MinnDevelopment/jdave#32）があったため、
実装は libdave-jvm 0.2.0（JNI 実装）に切り替えた。本文の JDAVE は当時の検証内容として残す。
