# ADR 0046 文字起こしの精度改善（GPU + 日本語特化モデル + VAD）

## 背景

当初は CPU の `Systran/faster-whisper-small`（int8）でミックス音声を転写していた。
日本語では句読点が付かず、話者名や固有名詞の誤認識、無音区間での幻覚（同じ語の繰り返し）が多く、
議事録の材料として読みづらかった。

## 決定

- STT（Speaches）を GPU に移す。クラスタには空き GPU（k8s-worker3 の RTX 3060 12GB）があり、
  ここに `nvidia.com/gpu: 1` で配置する。推論は `float16`。
- モデルを日本語特化の `kotoba-tech/kotoba-whisper-v2.0-faster`（Whisper large-v3 ベース、
  CTranslate2 形式）に変更する。句読点付きで出力され、日本語の認識精度が上がる。
- `VORELIS_STT_VAD_FILTER=true` を既定の配備で有効にし、無音区間を Silero VAD で落としてから
  転写する。無音での幻覚と無駄な推論を減らす。モジュールの既定は `false`（他の OpenAI 互換
  STT に余計なパラメータを送らないため）。
- ミックス音声の全体転写は維持する。話者分離が必要な場合は `VORELIS_STT_PER_TRACK=true`
  （ADR 0034）を使うが、GPU でも呼び出し回数が話者数倍になるため既定は `false` のまま。

## 影響

- GPU ノード（worker3）が 1 台専有になる。ノード障害時は STT が止まるため、CPU 版への
  フォールバックは別途検討する。
- モデルの初回ダウンロードは約 1.5GB（PVC 8Gi に収まる）。GPU イメージの pull も初回のみ大きい。
- 長い録音でも large モデルを実用的な時間で処理できる。既存の録音を再転写すると精度が上がる。
