# ADR 0024: 録音経路の負荷試験

## 状況

録音 bot は 20 話者程度を同時に受ける。ADR 0007・0023 で受信 Channel（容量 1024、満杯なら破棄）と
60 秒ローテーションを実装したが、スループット・欠損・メモリを継続的に測る手段が無かった。

## 決定

`apps/bot` のテストに JUnit タグ `load` のハーネス（`RecordingLoadTest`）を追加し、
Gradle タスク `:apps:bot:loadTest` からのみ実行する。`test` / `build` は `load` を除外する。本番コードは変更しない。

### 構成

```
生成スレッド(JDA 受信スレッド相当) → RecordingReceiveHandler.offer（容量 1024、満杯で破棄）
   → 消費スレッド → SegmentRecorder.append（60 秒ローテーション、OpusPack 書き込み、gap 検出）
   → spoolAndEnqueue（実 LocalSpool: 一時ファイル + fsync + rename）→ enqueue は in-memory カウンタ
```

Channel・SegmentRecorder・SequenceTracker・LocalSpool・OpusPackWriter は本番クラスそのもの。
gap の保存先と job enqueue のみフェイク（DB を使わない）。出力先は JUnit の一時ディレクトリ。

### 加速方法と限界

- パケットの `sessionMillis` は合成（20ms × tick）。壁時計ではなく合成時刻でセグメントが回るため、加速しても境界は本番と同じ。
- 生成側は `-Pspeedup`（既定 20）倍速で壁時計に合わせて送出する。`-Pspeedup=0` は無制限（最大スループット測定用。消費が追いつかず破棄が出るのは正常で、合否には使わない）。
- 加速すると Channel の時間バッファが縮む（1024 パケット ≒ 実時間 1 秒 → 20 倍速で 50ms）。
  よって加速試験が合格なら実時間ではより余裕がある（消費側の停止が実時間 1 秒以内なら破棄されない）。
- 含まない: 実ネットワーク、JDA / UDP / 復号（DAVE）のスレッド、Opus 実データ（ペイロードは固定の 120 バイト）、
  DB、スプールの別ノード I/O。ペイロードサイズは実機の Opus（約 100〜200 バイト/20ms）の目安。

### 実行

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew :apps:bot:loadTest -Pspeakers=20 -Pminutes=10
# 任意: -Pspeedup=20 -Pheap=512m
```

結果は標準出力と `apps/bot/build/reports/loadtest/result.txt`。

### 合格基準

1. ドロップ 0（速度を指定したとき。Channel 容量に収まる範囲）
2. セグメント数 = 話者数 × ceil(分 / 1)（20 話者 × 10 分 = 200、話者あたり 10）で、enqueue 数と一致
3. 消費 + ドロップ = 生成した総パケット数、gap 0（欠損を入れていないため）
4. ピークヒープが `-Xmx`（loadTest の既定 512m）の 80% 未満

## 結果（2026-11-28、20 コア / tmpfs の /tmp、speedup=20、Xmx=512m）

| 条件 | パケット | 所要 | packets/sec | ドロップ | セグメント | 総バイト | ピークヒープ | 最大 append | gap |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 20 話者 × 10 分 | 600,000 | 30.0s | 19,990 | 0 | 200/200 | 96.0 MB | 68 MB | 10.8 ms | 0 |
| 20 話者 × 60 分 | 3,600,000 | 180.0s | 19,999 | 0 | 1200/1200 | 576 MB | 79 MB | 11.1 ms | 0 |

どちらも合格。参考（20×10 分、speedup 別）: 100 倍速 = 3,484 ドロップ（実測 約 10 万 pps、gap 99 件）、
50 倍速 = 254 ドロップ、25 倍速 = 0、無制限 = 消費が追いつかず大半破棄（生成のみで約 660 万 pps）。
ドロップは gap として検出されることも確認できた。

### ボトルネック所見

- ローテーション時は全話者が同時に境界を迎え、fsync 付きの spool 書き込みが連続する。消費スレッドの停止は最大約 11ms で、
  これが 50 倍速以上でドロップが出る原因（バッファ 20ms 以下）。実時間なら 1 秒のバッファに対し約 90 分の 1。
- ヒープは 60 分でも約 80MB で頭打ち（セグメントは 60 秒分だけ保持）。GC は問題にならなかった（JFR 未取得）。
- 消費は単一スレッドで、逐次の file I/O が支配的。話者数・ペイロードが増えると、まずここと Channel 容量が効く。

## 今後

- 実機（実 Discord VC、実 SSD / 共有ボリューム、MariaDB）での負荷試験
- JFR を取得し、GC・fsync・ロック待ちを定量化（`-XX:+FlightRecorder` を loadTest に追加）
- 欠損注入（パケット損失率・ジッタ）と再接続を含むシナリオ、話者数・ペイロードのスイープ
