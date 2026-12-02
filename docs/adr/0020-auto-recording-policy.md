# ADR 0020 自動録音ポリシー

## 状態

採用（REC-07 / REC-08 / MGT-05）。

## 決定の要点

- VC に人が来たら自動で録音を開始し、無人になったら停止する。**既定は無効**。ポリシーが無い Guild は従来どおり手動コマンドのみ。
- 設定は `recording_policies.settings`（JSON）に保存する。`channel_id` が NULL の行が Guild 既定、値のある行がチャンネル個別の上書き。
  上書き行は上書きするキーだけを持ち、実効値は「Guild 既定のキー」に「チャンネルのキー」を重ねて解決する（`RecordingPolicyRepository.findEffective` / `resolveAll`）。
- JSON の検証: 未知のキーは無視して保存しない。既知のキーの型・範囲が不正なら `IllegalArgumentException`（何も保存しない）。
  保存済みの JSON が壊れていて読めない場合、bot は自動録音を無効のまま動かす（録音を始めない側に倒す）。

## 設定項目

| キー | 既定 | 内容 |
| --- | --- | --- |
| `enabled` | `false` | 自動録音の有効化 |
| `targetChannels` | `[]` | 対象チャンネル。空は「除外以外のすべて」 |
| `minimumMembers` | `1` | 開始に必要な対象人数（1–1000） |
| `startDelaySeconds` | `10` | 人数条件を継続して満たす時間（0–7日） |
| `stopDelaySeconds` | `30` | 対象人数 0 が続いてから停止するまでの時間 |
| `excludedChannels` | `[]` | 除外チャンネル（対象より優先） |
| `excludedUsers` | `[]` | 人数に数えないユーザー |
| `maximumDurationSeconds` | なし（無制限） | 1 回の録音の最大時間 |

Discord ID は文字列（数値も可）の配列で保存する。

## 判定モデル

`AutoRecordEngine`（`apps/bot`、Discord 非依存）は純粋な状態機械で、時計を読まず sleep もしない。
呼び出しごとに現在時刻（単調増加の nanoTime）と録音状態（停止中/接続中/録音中）を受け取り、
`Action`（`Join(channelId)` / `Stop` / `None`）と「次に評価すべき時刻」を返す。

- 対象人数 = チャンネルの人数 − bot 自身 − Excluded Users。
- 停止中: 有効かつ対象チャンネルかつ除外外で、対象人数 >= Minimum Members が Start Delay 継続したら `Join`。複数あれば人数が多いチャンネル（同数は ID が小さい方）。
- 録音中: 対象人数 0 が Stop Delay 継続で `Stop`。対象外・無効・除外チャンネルの録音も止める（[ADR 0042](0042-empty-channel-auto-stop.md)）。Maximum Duration は対象チャンネルだけに適用する。
- 条件を崩す退出/参加（往復）でタイマーはリセットされる。評価は 1 イベントごとに行う。
- 二重 `Join` / 二重 `Stop` は出さない。`Join` 後は録音状態が変わるまで、`Stop` 後は停止中に戻るまで `None`。
- 自動録音の再起動ループを避けるため、録音が終わった（自動停止・手動停止・開始失敗）チャンネルは、人数が Minimum Members を一度下回るまで自動開始しない。
  例: 最大時間で止めた後、同じ人たちが残っていても再開しない。

## タイマー

`AutoRecordDriver` が単一のコルーチンループでエンジンを評価する。エンジンが返した「次に評価すべき時刻」まで待ち（イベントで起こされる）、ビジーループにはしない。
録音が外部要因（手動停止など）で終わったことを検出するため、録音中は 5 秒ごと、接続中は 0.5 秒ごとに状態を見る。
最大時間の起点は、エンジンが「録音中」を最初に観測した時刻（最大でこの間隔ぶん遅れる）。
テストではエンジンに時刻を直接渡すので、待たずに検証できる。

## bot への配線

- JDA の `GuildVoiceUpdateEvent` を購読し、設定済み Guild だけをドライバーに渡す（移動は退出+参加）。起動時に現在の VC の人数で初期評価する。
- `Join` は `RecordingControl.start`、`Stop` は `RecordingControl.stop` を使う（システム権限）。同意フィルタは従来どおり適用される。
- ポリシーの変更（`/record auto`）は即座にエンジンへ反映される。変更は監査ログに記録する。

## `VORELIS_AUTO_START` の扱い

廃止せず互換にする。`VORELIS_AUTO_START=true` のとき、Guild 既定のポリシーが**まだ無い場合に限り**
`{enabled: true, targetChannels: [VORELIS_CHANNEL_ID]}` を保存する。
従来の「起動直後に必ず録音」ではなく、「対象チャンネルに人がいる間は録音する」に変わる。
一度ポリシーが保存された後は `/record auto disable` などの変更が優先され、環境変数では上書きしない。

## コマンド

`/record auto enable [channel]` / `disable` / `status`（サーバー管理権限）。`enable` は Guild 既定を有効にし、`channel` があれば対象をそのチャンネルだけにする。
`status` は有効/無効、対象チャンネル、最小人数、開始/停止遅延、最大時間を返す。チャンネル個別の上書きと除外は DB の JSON を直接編集する（コマンド未対応）。

## 未実装・制約

- **Allowed Roles は未実装**。ロールによる絞り込みは行わない。
- **Retention Period** は本機能では扱わない（保持期間は ADR 0018 の削除ジョブ）。
- **単一 VC 前提**。bot は同時に 1 つの VC にしか録音できず、設計書の「同一 Guild 内の複数 VC」は未対応。複数の VC が条件を満たす場合は人数が最も多い 1 つだけを録音する。
- **再起動時の状態復元なし**。タイマーと録音状態はメモリのみ。再起動後は起動時の人数から Start Delay を数え直す（録音中だったセッションは続かない）。
- 1 つの bot は 1 つの Guild（`VORELIS_GUILD_ID`）だけを扱う。
