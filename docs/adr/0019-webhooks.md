# ADR 0019 Webhook 通知

## 状態

採用（MGT-09）。

## 決定の要点

- 録音の完了と削除を、`SEND_WEBHOOK` ジョブで署名付き HTTP POST として通知する。
- `VORELIS_WEBHOOK_URL` が未設定なら無効。ジョブも登録されず、`SendWebhookHandler` も worker に登録されない。
- 配送は **at-least-once**。受信側は `deliveryId` で重複を除くこと。
- 送信先は運用者が設定した 1 か所のみ。ユーザー入力は URL に反映されない。

## 設定

| 環境変数 | 内容 |
| --- | --- |
| `VORELIS_WEBHOOK_URL` | 送信先。`https` のみ。`localhost` / `127.0.0.1` / `[::1]` に限り `http` を許可 |
| `VORELIS_WEBHOOK_SECRET` | 署名鍵。UTF-8 で 32 バイト以上。URL を設定したのに未設定なら起動に失敗する |
| `VORELIS_WEBHOOK_TIMEOUT_SECONDS` | 接続・応答のタイムアウト（秒）。既定 `10`、範囲 `1..120` |

ループバックの `http` を許すのは、受信側をローカルで開発・テストできるようにするため。ループバックは外部へ出ないので、
平文で送っても盗聴される経路がない。それ以外の `http`、URL 内のユーザー情報（`user:pw@`）、フラグメントは起動時に拒否する。
`WebhookConfig.toString()` と例外は秘密鍵を出さない。

## リクエスト

`POST <url>`、本文は JSON（`Content-Type: application/json`）。

| ヘッダ | 内容 |
| --- | --- |
| `X-Vorelis-Event` | `recording.completed` または `recording.deleted` |
| `X-Vorelis-Delivery` | 配送 ID（UUID）。ジョブ ID と同じ。同じジョブの再試行では変わらない |
| `X-Vorelis-Timestamp` | 送信時刻（UNIX 秒）。再試行のたびに更新される |
| `X-Vorelis-Signature` | `sha256=<小文字 hex>` |

## 署名

`HMAC-SHA256(secret, "<timestamp>.<raw body>")` を小文字 hex で表す。`timestamp` は `X-Vorelis-Timestamp` の文字列そのもの、
`raw body` は受信したバイト列（再シリアライズしない）。

timestamp を署名に含めるのは、本文だけの署名だと盗聴した配送をいつでも再送できてしまうため。受信側は
`|now - timestamp|` が許容範囲（推奨 5 分）を超えるものを拒否し、署名は定数時間で比較すること。

## ペイロード

```json
{
  "event": "recording.completed",
  "deliveryId": "7d1b3a52-9a52-4c3b-8f60-2d9a3f1e0c11",
  "sentAt": "2026-01-02T03:06:10.123456Z",
  "recording": {
    "id": "5f0a3c3e-6c1f-4b8e-a0f7-1f2f6d9d2b10",
    "guildId": "701",
    "channelId": "1701",
    "status": "COMPLETED",
    "startedAt": "2026-01-02T03:04:05Z",
    "endedAt": "2026-01-02T03:05:35Z",
    "participantCount": 2,
    "durationSeconds": 90,
    "exports": [{"id": "0c8f1d9e-1d0b-4c45-b8a4-6b0c0f6c7a21", "format": "ogg", "bytes": 1234}],
    "hasTranscript": true,
    "hasSummary": false
  }
}
```

- `guildId` / `channelId` は Discord の ID（10 進文字列）。内部の UUID ではない。
- 音声そのもの、エクスポートの保存先キー、文字起こし本文、ユーザー ID の一覧は含めない。人数と件数だけを送る。
- `recording.completed` は DB の現在の状態から組み立てる。`MIX_AUDIO` の完了直後に送るため、文字起こしと議事録は
  まだ無いことが多く、`hasTranscript` / `hasSummary` はその時点の値になる（後から変わっても再通知しない）。
- `recording.deleted` は削除後に DB から読めないため、`DELETE_RECORDING` が **削除前に** `SEND_WEBHOOK` を登録し、
  必要最小限（`sessionId`・Discord の guild / channel ID・`endedAt`）をジョブの payload に入れる。`status` は `DELETED`、
  `startedAt`・`participantCount`・`durationSeconds` は `null`、`exports` は空、`hasTranscript` / `hasSummary` は `false`。

## ジョブ

- `recording.completed`: `MixAudioHandler` が成功（または既に完了済みのセッションで再実行）したときに登録する。
  冪等キーは `SEND_WEBHOOK:recording.completed:<sessionId>`。
- `recording.deleted`: `DeleteRecordingHandler` が S3 を消す前に登録する。冪等キーは
  `SEND_WEBHOOK:recording.deleted:<sessionId>`。DELETE の再実行や、既に消えたセッションでは登録されない。
- ジョブ payload は `{"sessionId", "event"}`、deleted は加えて `guildDiscordId` / `channelDiscordId` / `endedAt`。

## リトライ方針

通常のジョブキューの再試行（既定で最大 5 回、バックオフあり）に任せる。送信側に独自のループは持たない。

| 結果 | 扱い |
| --- | --- |
| 2xx | 成功 |
| 429、5xx、接続エラー、タイムアウト | 通常の失敗（再試行） |
| 上記以外の 4xx、3xx | 恒久的な失敗（`failPermanently`）。URL・鍵の誤設定が主な原因で、再試行しても直らない |
| `recording.completed` の時点でセッションが無い | 恒久的な失敗（送れる内容が無い） |

失敗のメッセージには、URL（`scheme://host:port/path`。ユーザー情報・クエリ・フラグメントは落とす）と HTTP ステータスを含める。
鍵と本文は含めない。

## SSRF 対策

- `https` のみ（開発用のループバックを除く）。
- `followRedirects = false`。リダイレクトされても追わず、3xx は恒久的な失敗にする。
  送信先が `Location` で内部アドレス（メタデータサービスなど）へ誘導しても、リクエストは飛ばない。
- URL は運用者の設定だけで決まり、録音の内容やユーザー入力は影響しない。
- 送信先 IP がプライベート帯かどうかの検査はしていない（DNS rebinding 対策なし）。ネットワーク側のエグレス制限で補うこと。

## at-least-once と受信側の冪等性

- worker が応答を受ける前に落ちる、応答が遅れてタイムアウトする、といった場合に同じ通知が再送される。
- 受信側は `X-Vorelis-Delivery`（本文の `deliveryId` と同じ）を記録し、既に処理したものは 2xx を返して無視する。
- 同じ録音の `recording.completed` は冪等キーで 1 ジョブに絞られるが、`deliveryId` が異なる重複はありうる
  （例: 完了済みジョブの削除後の再登録）。副作用は `recording.id` + `event` でも冪等にしておくのが安全。

## 既知の制約

- 受信側の実装はない。署名検証のサンプルも未提供。
- 秘密鍵のローテーションは未対応（複数鍵の同時有効化や `kid` はない）。変更は worker の再起動が必要で、受信側の切り替えと
  同時に行う必要がある。
- 順序は保証しない。`recording.deleted` が `recording.completed` より先に届くことがありうる。
- 送信先は 1 か所、イベントは 2 種類のみ。イベントの絞り込みや再送の手動実行はできない。
- `recording.deleted` は削除前に登録するため、削除が失敗して再試行されても通知は 1 回だけ送られ、削除が完了する前に届くことがある。
- 文字起こし・議事録の完了は通知しない。
