# バックアップとリストア

Vorelis のデータは 2 箇所にある。**両方を揃えて取得しないと復元できない**。

| 対象 | 内容 | 手段 |
|---|---|---|
| MariaDB | Guild / セッション / トラック / セグメント / ジョブ / 文字起こし / 議事録 / 監査 | `mariadb-dump`（論理ダンプ） |
| S3 | OpusPack セグメント、エクスポート（mixed.ogg）、将来の派生データ | `aws s3 sync`（LocalStack では `awslocal`） |

## バックアップ

```sh
cp .env.example .env   # 接続情報を設定
scripts/backup.sh                   # ./backups/<UTC タイムスタンプ>/ に取得
scripts/backup.sh /path/to/backups/2026-12-01
```

出力:

```
<dir>/db.sql          mariadb-dump（CREATE DATABASE を含む）
<dir>/s3/             s3 sync したオブジェクト
<dir>/manifest.json   日時・Flyway バージョン・DB の sha256・S3 の件数と合計バイト
```

- DB は `--single-transaction` で取得する（InnoDB の一貫性スナップショット）。
- **録音中に取得すると DB と S3 がずれる**ことがある。厳密に揃えたい場合は bot を停止してから取得する
  （ずれても、失われるのは直近 60 秒のセグメントか、DB 行だけの孤児オブジェクト程度）。
- パスワードはダンプに含まれる（ユーザー定義による）。**保存先の暗号化とアクセス制御は利用側の責任**。

## リストア

```sh
scripts/restore.sh ./backups/2026-12-01 --yes
scripts/restore.sh ./backups/2026-12-01 --yes --s3-delete   # バックアップに無い S3 を削除
```

- `--yes` が無いと何もしない（DB を作り直す破壊的操作のため）。
- MariaDB は**データベースを削除してから**ダンプを流し込む。実行前にアプリ（bot / worker / api）を止めること。
- S3 は既定で**上書きのみ**（`--delete` を付けたときだけ余分なオブジェクトを消す）。
- 終了時に件数（guilds / sessions / segments / transcripts / transcript_segments）を表示する。

### 手順（本番を想定）

1. bot / worker / api を停止する（新規書き込みを止める）
2. `scripts/restore.sh <dir> --yes`
3. Flyway の履歴が復元先で一致していることを確認（スクリプトが最新 version を表示）
4. アプリを起動する。起動時に Flyway が走るが、履歴が揃っていれば何も適用されない
5. `/healthz` と Web で録音一覧・再生を確認する

### 部分復元

1 セッションだけ戻す場合は、ダンプから該当行を抽出する必要がある。`recording_sessions` を親に
`participants / consents / tracks / segments / gaps / exports / transcripts / summaries` がぶら下がるため、
**親子を揃えて投入**しないと外部キーで失敗する。S3 のオブジェクトも同じキーで戻すこと。

## Kubernetes の日次バックアップ

本番クラスタでは `vorelis-db-backup` CronJob が毎日 03:17 JST に DB をダンプし、
`s3://vorelis-backups/db/YYYY/MM/DD/vorelis-<UTC timestamp>.sql` に置く
（音声は S3 側のバージョニング / レプリケーションに任せる）。

- dump は **initContainer** で完了させてから upload する。以前は同じ Pod の
  通常コンテナとして同時起動しており、upload が書き込み途中の `db.sql` を読んで
  **0 バイトのまま成功**することがあった（2026-12-02 に 3 件）。
- upload は空ファイルと `MariaDB dump` ヘッダの欠落を検出すると失敗する。
- 復元に使う前に、選んだオブジェクトが非空でヘッダを含むことを確認する:

```sh
aws --endpoint-url "$VORELIS_S3_ENDPOINT" s3 cp "s3://$VORELIS_S3_BACKUP_BUCKET/$KEY" db.sql
test -s db.sql && head -c 4096 db.sql | grep -q "MariaDB dump"
```

- `db/2026/12/02/` には修正前の 0 バイトオブジェクトが残っている。復元に使わないこと。

### 復元ドリル（2026-12-03 実施）

`s3://vorelis-backups/db/2026/12/03/vorelis-20261203T051416Z.sql`（750,062 バイト）を
スクラッチのスキーマ `vorelis_restore_test` に流し込み、本番と行数を突き合わせた。

| 項目 | 結果 |
|---|---|
| テーブル数 | 20 / 20 |
| 合計行数 | 4,022 / 4,022（不一致 0） |
| 主要テーブル | sessions 14、tracks 42、segments 555、transcript_segments 2,687、processing_jobs 594 |

ダンプは `CREATE DATABASE` / `USE` の 2 箇所だけスキーマ名を置換すれば別スキーマへ復元できる。
検証後は `DROP DATABASE vorelis_restore_test` で削除した。本番データには触れていない。

**注意**: この検証は primary で実行したため、`CREATE TABLE` と `DROP DATABASE` が binlog で
レプリカにも流れ、レプリカ（特に遅いノード上のもの）が一時的に数百秒遅れた。
次回以降は復元の前後で `SET sql_log_bin=0;` を実行し（root 権限が必要）、
検証用の書き込みをレプリカへ流さないこと。ストレージが混雑している間は特に避ける。



## 検証

`scripts/backup-restore-test.sh` が compose 上で「データ投入 → バックアップ → 破壊 → リストア → 一致確認」を行う。
CI でも実行している（[ADR 0039](../adr/0039-backup-restore.md)）。

```sh
bash scripts/backup-restore-test.sh
```

## 運用の推奨

- 取得頻度: 日次 + 大きな変更の前。保持は運用ポリシーに合わせる。
- S3 バケットの**バージョニング**を有効にすると、誤削除からの復旧が容易になる。
- リストア手順は定期的にリハーサルする（テストスクリプトがその土台）。
