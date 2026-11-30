# ADR 0028: Live sessions と Transcripts 画面

## 状況

Web のサイドバーで「Live sessions」と「Transcripts」が準備中だった。どちらも既存の録音一覧の絞り込みで実現できる。

## 決定

### API の追加パラメータ

`GET /api/v1/recordings` に任意のクエリを追加する（既存の `guildId` / `limit` / `offset`、認可、レスポンス形式は不変）。

- `status`: カンマ区切りの `RecordingStatus` 名（例 `RECORDING,PROCESSING`）。大文字小文字は区別せず、前後の空白は無視する。
  不明な名前・空要素・空文字は `400 bad_request`。
- `hasTranscript`: `true` / `false`（大文字小文字不問）。`true` は transcripts が存在するセッションのみ、`false` は存在しないもののみ。それ以外は `400`。
- 両方指定すると AND。絞り込みは SQL（`status IN (...)`、`EXISTS (transcripts)`）で行い、並び順（開始時刻の降順）と `limit` / `offset` のページングを保つ。
- リポジトリは `listByGuild(guildId, limit, offset, statuses, hasTranscript)` を追加。既存の 3 引数版は残す。

### ポーリング方式

- Live sessions は 10 秒ごとに一覧 API を再取得する（react-router の revalidate）。画面を離れる（アンマウント）とタイマーを止める。手動更新ボタンもある。
- WebSocket / SSE にしない理由: 既存の API は認証付き GET のみで、接続の維持・認証の再検証・プロキシ越しの寿命管理などの運用コストが増える。
  一覧は数十件以下で 10 秒遅れが許容でき、ポーリングなら既存のレート制限・監査・Cookie 認証にそのまま乗る。

### 経過時間の計算

サーバーは経過時間を返さない。クライアントが `startedAt`（ISO 8601）と `Date.now()` から計算し、1 秒ごとに再描画する。
差が負（端末時計のずれ）の場合は 0 に丸める。`startedAt` が無い（接続中など）・不正なときは「—」。

### Transcripts 画面

`hasTranscript=true` の録音を一覧し、録音詳細へのリンク・チャンネル・開始時刻・長さを表示する。

## 残る制約（未実装）

- 参加者数のリアルタイム更新（一覧再取得の時点の値のみ。参加・退出は最大 10 秒遅れる）。
- 配信（プッシュ通知、音声のライブ配信）。
- 一覧のページング UI（Live / Transcripts は先頭 100 件のみ）。
- 端末時計がずれていると経過時間もずれる（サーバー時刻との補正はしない）。
