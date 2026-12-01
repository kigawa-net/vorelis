# ADR 0017 録音同意管理と録音コマンド

## 状態

採用（REC-01、REC-06）。Discord への実接続は検証していない。コマンド処理は Discord 型に依存しない
`RecordingControl` / `RecordCommandHandler` / `ConsentService` に分け、JDA 側は薄いアダプター
（`RecordCommandListener`、`recordCommandData()`）だけにした。

## 同意モデル

- **単位**: Guild × ユーザー。`user_consents(guild_id, user_id, granted, updated_at)`（V6、主キーは
  `(guild_id, user_id)`、`guilds` への FK）。既存の `recording_consents` は `session_id` 必須のセッション単位の
  記録で、永続的な同意には使えないため残したまま使わない。
- **既定は未同意**。行が無い、または `granted=false` なら保存しない。同意は明示的な `/record consent` のみ。
- **本人のみ**: `consent` / `revoke` はユーザー引数を持たず、呼び出したユーザー自身にだけ作用する。
  権限は不要（誰でも自分の同意を変えられる）。
- **撤回の即時性**: `ConsentService` はプロセス内の集合を持ち、DB 書き込みと同じ呼び出しで更新する。
  録音側はパケットごとにこの集合を参照するため、撤回後の **次のパケットから** 保存されない。
  さらに撤回時点でメモリに溜まっている未フラッシュの音声（そのユーザー分のセグメント）は破棄する。
  すでにスプール／S3 に書いたセグメントは削除しない（過去の記録の削除は別機能。`consent.revoke` は将来の
  削除要求の根拠として監査に残る）。
- **評価時点**: セッション開始時（`/record start`）に DB から再読み込みし、以後はコマンドで即時更新する。
  途中参加者も同じ判定で、同意が無ければ最初のパケットから破棄され、後から同意すれば **その時点以降** を保存する。

## 未同意音声の扱い

- `SegmentRecorder` が入口でパケットを破棄する。バッファ、OpusPack、スプール、`recording_tracks`、
  UPLOAD_SEGMENT ジョブのいずれにも未同意ユーザーのデータは入らない（統合テストで確認）。
- 統計: 破棄パケット数と破棄ユーザー数（異なる話者数）を保持し、セッション終了時に件数だけログに出す。
- ログにユーザー ID は出さない。初めて破棄したときに、レコーダーごとのランダムソルト付き SHA-256 の先頭 4 バイト
  （ハッシュ）だけを 1 回出す。ソルトは記録しないため、ログから ID は逆引きできない。
- 受信キュー（`RecordingReceiveHandler`）より後段で破棄するため、メモリ上には一時的に未同意のパケットが存在する。
  永続化はされない。

## コマンド権限

| コマンド | 権限 |
| --- | --- |
| `/record start [channel]` / `stop` / `status` | サーバー管理（`MANAGE_SERVER`。`ADMINISTRATOR` は JDA の判定で満たす） |
| `/record consent` / `revoke` | 誰でも、本人のみ |

- Discord の既定権限（`default_member_permissions`）はトップレベルコマンド単位で、サブコマンド単位にできない。
  `consent` を一般ユーザーに開くため既定権限は設定せず、**サービス層（`RecordingControl`）で必ず検査する**。
  コマンドは Guild 限定（`InteractionContextType.GUILD`）で、設定した Guild 以外からの実行は拒否する。
  サーバー側でロールを制限したい場合は Discord の連携設定で上書きできる。
- 応答はすべて ephemeral。`start` はチャンネルオプション（ボイスのみ、省略可）、省略時は `VORELIS_CHANNEL_ID`。
- 録音は同時に 1 つ。録音中の `start` は状態を返すだけで二重開始しない。`stop` は録音中のみ有効。
- DB との整合: `RecordingRun` が従来どおり `IDLE→CONNECTING→RECORDING→FINALIZING`（失敗は `FAILED`）を
  DB 上で遷移させる。`status` は DB のセッション状態を読む。`stop` は終了まで最大 30 秒待ち、
  超えたら「確定処理は継続」と返す。コマンド登録は起動時に `updateCommands` で上書き（既存があれば更新）する。

## 追記（2026-12-02）

`VORELIS_CONSENT_DEFAULT=granted` で**オプトアウト方式**を選べるようにした。未設定（`required`）は従来どおり明示同意が必要。
オプトアウトでは未決定のユーザーを同意とみなし、`/record revoke` で拒否した人だけを保存対象から外す（撤回は次のパケットから有効）。
同意の取得方法はサーバーの運用判断であり、録音通知（開始・途中参加）は引き続き行う。

## 追記（2026-12-01）

`/record start` は「サーバー管理」に加えて、**VC に在室している一般ユーザー**も実行できるようにした。
停止・状態確認・ポリシー変更は従来どおり「サーバー管理」のみ。開始は自分の VC に限られ、`channel` オプションで他 VC を指定できるのは管理者だけである。

## 自動開始の変更

従来は起動直後に環境変数の VC を録音した。同意前に録音が始まらないよう、既定をコマンド駆動に変更した。
`VORELIS_AUTO_START=true` のときだけ起動直後に開始する（既定 `false`）。この場合でも同意フィルタは適用される。
のちに自動録音ポリシー (ADR 0020) を導入し、`VORELIS_AUTO_START` は「Guild のポリシーが未設定なら
既定ポリシーを作る」シードとして扱うようになった。現在の挙動は ADR 0020 を参照。
SIGTERM は録音中のセッションを停止して `FINALIZE_RECORDING` を投入する（従来どおり）。

## 複数インスタンス非対応

同意の集合と録音状態はプロセス内にあり、同一 Guild を複数の bot プロセスで扱うことは想定しない。
別プロセスで同意を変更しても、実行中のプロセスには次の `/record start` まで反映されない。
同時に複数の VC を録音する、再接続、録音ポリシーによる自動録音はスコープ外。

## 監査

`consent.grant` / `consent.revoke` を `audit_logs` に記録する（`guild_id`、`actor_user_id` に本人、
`details` は `{"source":"discord-command"}`）。同意は法的・信頼上の根拠になり得るため記録する。
状態が変わらない操作（すでに同意済みの再実行など）も記録する。監査の書き込みに失敗しても同意の変更は
取り消さない（エラーはクラス名だけログに出す）。録音の開始・停止の監査は今回は対象外。
