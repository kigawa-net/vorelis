# ADR 0010 Web 管理画面

## 技術選定

録音を閲覧する管理画面を `web/` の独立した npm パッケージとして実装する。
Vite、React、TypeScript、React Router と通常の CSS を使う。読み取りの開始、キャンセル、
エラー表示はルートローダーを使い、録音一覧の Guild とページ位置は URL のクエリで管理する。
エクスポート操作中の状態はコンポーネント内に保持する。

## 認証と API 接続

セッションは API の HttpOnly、SameSite=Lax Cookie に任せ、ブラウザーのリクエストは
`credentials: "include"` を指定する。401 では元のパスとクエリを保持してログイン画面へ遷移し、
Discord OAuth の開始 URL の `redirect` に渡す。403 と 404 は画面内のエラーとして表示する。

既定で Web と API を同一オリジンに置く。Vite の開発プロキシと配信イメージの nginx は
`/api`、`/healthz` を API に転送する。`VITE_API_BASE_URL` で API の URL プレフィックスを
ビルド時に指定できる。Ktor API は `/api/v1/me` に内部 UUID、Discord ID、名前を含む `guilds` を返し、
従来の `guildIds` も維持する。録音一覧とチャンネル名の取得には内部 Guild UUID を使用する。

## 音声のダウンロードと再生

エクスポートのボタン操作で API に署名付き URL を要求する。ダウンロード時は
`disposition=attachment` を指定し、S3 が `Content-Disposition: attachment` を返す URL に
`window.location.assign` で遷移する。再生準備時は通常の署名付き URL を取得し、
`preload="none"` の `audio` に設定する。取得や再生に失敗した場合は画面で通知し、
再度ボタンを押すと新しい URL を取得できる。URL の有効期間は API が決め、ブラウザーから到達できる
S3 または S3 互換サービスのオリジンが必要。再生の可否はブラウザーのコーデック対応に依存する。

## 対象範囲

利用できる画面は録音一覧と詳細。Live sessions、Channels、Transcripts、Settings は準備中と表示する。
録音の開始・停止・削除、SSR、i18n、ブラウザー E2E はこの段階の対象外。時刻はブラウザーの
ロケールとタイムゾーンで表示する。

Vitest と Testing Library で API クライアントをモックし、一覧・詳細、ページング、エラー、
401 のログイン誘導、エクスポート URL の使用を検証する。API 側では Ktor のルートテストと
MariaDB・LocalStack との統合テストで契約を検証する。OAuth クライアントはテスト用の実装を使う。

## 追記（2026-12-02）: API 中継と Range 要求

ブラウザーから S3 に到達できない環境では、署名付き URL の代わりに API が
`/api/v1/recordings/{id}/exports/{exportId}/content` で音声を中継する。
`download=1` を付けると `Content-Disposition: attachment` を返す。

音声プレイヤーのシークに必要な `Range: bytes=...` を受け付け、S3 から該当範囲だけを取得して
`206 Partial Content` と `Content-Range` を返す。範囲指定がなければ従来どおり全体を返し、
`Accept-Ranges: bytes` を付ける。複数範囲と不正な範囲は `416` と `Content-Range: bytes */<size>` を返す。
これにより 1 時間の録音でも全体を API のメモリに載せずにシークできる。
