# ADR 0027: Allowed Roles

## 状況

設計書 7.2 の Allowed Roles が未実装だった（[ADR 0020](0020-auto-recording-policy.md)）。

## 決定

- 設定 `allowedRoleIds`（Discord ロール ID の配列、既定は空）を `recording_policies.settings` に追加する。キーが無い既存行は空として読む。
- **空は全員を許可**する。空でないとき、VC 参加者のうち**指定ロールのいずれかを持つ人だけ**を人数に数える。
- 判定は VC 参加者が持つロールで行う（チャンネルの権限や参加者の役職の上下は見ない）。Bot 自身と `excludedUsers` は従来どおり数えない。
- 開始条件（`minimumMembers`、開始遅延）・停止条件（無人遅延）は「数えた人数」で判定する。最大時間・除外チャンネル等の挙動は変えない。
- ロールは参加時（`VoiceStateUpdate` のメンバー）と起動時のスナップショットで取得し、エンジンが保持する。
- ロール変更（`updateRoles`）は保持中のロールを置き換え、人数が変われば次の評価でタイマーを再計算する。
  増えれば開始カウントダウンが始まり、減って 0 になれば停止カウントダウンが始まる。
- 検証は他の ID 配列と同じ（正の Discord ID、最大 1000 件、不正値は 400 `validation_failed`、キーは `settings.allowedRoleIds`）。
  API の `PUT /guilds/{id}/policies` で設定でき、レスポンスにも `allowedRoleIds` を含める。

## 残る制約

- Web からは編集できない。Web は設定全体を PUT するため、Web で保存すると `allowedRoleIds` が消える。Web 対応は別途。
- ロール変更イベント（`GuildMemberRoleAdd/Remove`）は privileged な GUILD_MEMBERS intent が必要。現状の Bot は `GUILD_VOICE_STATES` のみのため、
  intent を足さない限りロール変更は届かず、次にその人が VC に入り直したときに反映される。
- Discord のロール階層・権限は考慮しない（ID の一致だけを見る）。
- ロール情報が取れないときは空として扱うので、`allowedRoleIds` を指定していると数えられない。
- 稼働中ボットへの設定反映は [ADR 0026](0026-policy-editing.md) のとおり。
