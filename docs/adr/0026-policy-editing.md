# ADR 0026: 録音ポリシーの編集（API と Web）

## 状況

MGT-05。自動録音の設定は `recording_policies`（Guild 既定 + チャンネル別上書き）に保存され、これまでは Discord の `/record auto` コマンドでしか変更できなかった。
ブラウザから変更できるようにする。スキーマは変更しない。

## 決定

### API

- `GET /api/v1/guilds/{guildId}/policies`
  - サーバー管理権限（`session.manageGuildIds`）が必要。無ければ `403`。
  - `{ guildId, configured, default, overrides[] }` を返す。`configured` は Guild 既定が一度も保存されていないとき `false`（`default` は組み込みの既定値）。
  - `overrides[]` は `{ channelId（内部 UUID）, discordChannelId, overrides（そのチャンネルが上書きするキーのみ）, settings（既定と合成した実効値） }`。
  - Discord ID（チャンネル・ユーザー）は JSON 上で文字列。
- `PUT /api/v1/guilds/{guildId}/policies`
  - body: `{ "channelId"?: 内部UUID, "settings": {...} }`。`channelId` 省略時は Guild 既定。更新後の `GET` と同じ内容を返す。
  - 保存は `RecordingPolicyRepository.upsert`（行を置き換える）。Guild 既定は全キーを送る前提、チャンネルは上書きするキーだけを送る。
  - チャンネルの `settings` が空 `{}` の場合は上書き行を削除する（＝既定に従う。Web の「リセット」）。
  - `channelId` は同一 Guild のチャンネルのみ。他 Guild・存在しない ID は `400`。

### 検証

- 既存の `RecordingPolicySettings.sanitize` の規則をそのまま使う（`minimumMembers` 1–1000、秒数 0–7日、`maximumDurationSeconds` は null か 1–7日、ID 配列は最大 1000 件で正の整数）。
- API は項目ごとに検証して**全ての不正項目**を返す: `400 { error: { code: "validation_failed", message, fields: { "settings.minimumMembers": "...", "channelId": "..." } } }`。
- 未知のキー（トップレベル・`settings` 内）は黙って捨てず `400`（`unknown field` / `unknown setting`）。JSON 構文エラーや本文が大きすぎる場合は `400 bad_request`。
- Allowed Roles は未対応（モデルに存在しない）。

### 監査

`action = "policy.update"`。`details` は `channelId`（チャンネル別のときのみ）と `enabled`（送信された場合のみ）だけ。設定全体は入れない。リセットも `channelId` 付きで記録する。
監査書き込みの失敗はリクエストを失敗させない（既存の `SafeAuditSink` と同じ）。

### CSRF

認証は Cookie（`SameSite=Lax`）なので、状態変更 API（`PUT policies`・`DELETE recordings`・`POST logout`）は共通の `requireSameOrigin` で
`Sec-Fetch-Site: cross-site` と、`Origin` が `VORELIS_PUBLIC_BASE_URL` と異なるリクエストを `403` にする。`Origin` が無い非ブラウザのクライアント（Bearer 利用）は許可する。

### 反映タイミング

**ボットは起動時と、`/record auto` コマンド実行後にだけポリシーを読み込む**（`resolveAll`）。Web で保存した内容は DB に即座に入るが、
稼働中のボットには、再起動か次の `/record auto` 実行まで反映されない。画面にその旨を注記している。
ボットへの再読み込み通知（ポーリング・ジョブ）は今回のスコープ外で、必要になれば別 ADR で扱う。
注意: `/record auto` は `update`（キーのマージ）でその時点の DB を読むため、Web の変更は失われずに合成される。

### 既存コマンドとの関係

`/record auto` と併存する。どちらも同じ `recording_policies` を書く（コマンドは Guild 既定の `enabled` 等、Web は全項目）。後勝ち。

### Web

`/channels`。管理権限のある Guild のみ選択可。既定のフォームと、VC ごとの上書きフォーム（既定との差分のみ送信し、差が無ければ空＝上書き解除）。
`excludedUsers` は画面から編集せず、既存値を保持して送る。

## 残る制約

- 稼働中ボットへの即時反映なし（上記）。
- `excludedUsers` と Allowed Roles は画面から編集できない。
- 競合する同時編集の検出（楽観ロック）なし。後勝ち。
