# ADR 0036: 既存データがある DB へのマイグレーション検証

## 状況

マイグレーションのテストは空 DB に全件適用するものだけだった。V5（summaries の重複削除）、V8（gaps の NULL 許容）、
V10（リースのチャンネル単位化）は既存行があると失敗しうるが、空 DB では検出できない。

## 決定

### アップグレードテスト

`MigrationUpgradeTest`（Testcontainers の MariaDB 11.8）が、テストごとに新しい DB を作り、
Flyway の `target(...)` で旧スキーマを再現する。

1. `target(N)` まで適用 → 旧スキーマ相当のデータを SQL で投入
2. 最新まで `migrate()` → `validate()` が成功し、pending が 0 であること
3. データが残っていること・移行後の制約が効くことを検証

| テスト | 旧スキーマ | 検証 |
| --- | --- | --- |
| V5 | target=4（summaries に同一 transcript の重複 2 行） | `created_at` の新しい 1 行だけ残る / 以後 UNIQUE が効く |
| V8 | target=7（gaps の track_id は NOT NULL） | 既存 gap が残り reason=`unknown` / NULL の track_id を入れられる |
| V10 | target=9（リースに channel_id 無し） | リースが残り channel_id がセッションのチャンネルで埋まる / UNIQUE(channel_id) / 同一 Guild の別チャンネルは可 / 他テーブルの件数が不変 |

### V10 のデータ移行

V10 は当初から安全な順序になっていたため、SQL は変更していない:
`channel_id` を NULL 許容で追加 → セッションから UPDATE で埋める → 埋まらない行を削除 → NOT NULL 化 → UNIQUE 追加。
複合 FK `(guild_id, session_id)` が旧 `UNIQUE(guild_id)` を索引に使っていたため、先に専用索引を作ってから旧キーを落とす。

### 孤児行

`recording_leases.session_id` は NOT NULL かつ FK のため、セッションが無いリース（= channel_id を埋められない行）は
通常存在しない。万一あっても、リースは短命（TTL 切れで失効する）かつ復元可能な情報しか持たないので、
**失敗させず削除する**（マイグレーション失敗で起動不能になるより安全）。

## 今後のルール

- 適用済みマイグレーションは変更しない。変更は新しい Vn を**追加**する（開発中で未適用だった V10 のみ例外）。
- 破壊的変更（NOT NULL 追加、列・キー削除、データ削除）は段階的に行う: NULL 許容で追加 → 埋める → 制約を締める、
  旧列の削除は参照するコードが無くなった後の別マイグレーションで。
- データを書き換える・消すマイグレーションには、`target` 指定のアップグレードテストを同時に追加する。
