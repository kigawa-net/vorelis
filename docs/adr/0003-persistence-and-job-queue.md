# ADR 0003 MariaDB による永続化とジョブキュー

## スキーマ

`modules/persistence-mariadb` を開くと HikariCP の接続プールを作成し、Flyway で
`V1__init.sql` を適用する。Flyway がスキーマを管理し、処理で使うテーブルを Exposed DSL で操作する。

- 16 テーブルに InnoDB と utf8mb4 を使う。内部 ID はアプリで生成した UUID を
  `BINARY(16)` で保存する。Discord ID は `BIGINT UNSIGNED` とし、Kotlin では `ULong` で扱う。
- 時刻は UTC の `DATETIME(3)` に統一する。接続時のタイムゾーンを UTC に設定し、
  リポジトリの境界では `Instant` をミリ秒精度にそろえる。相対時刻で指定するリースと再試行には DB の時計を使う。
- 外部キーで録音セッションとチャンネルの guild、セグメントとトラックのセッションをそろえる。
  録音一覧を `(guild_id, started_at, id)`、欠損の探索を `(session_id, track_id, start_millis)` で索引付けする。
- セッション作成時は `IDLE` とし、遷移は期待した現在状態と一致するときだけ更新する。
  遷移先の選択は呼び出し側が担う。参加履歴は参加ごとに行を追加する。トラックの最終シーケンスは単調増加とする。
- 音声の参照先とサイズを `object_key` と `bytes` に保存する。セグメントの
  `(session_id, track_id, seq_no)`、ジョブの `idempotency_key` をそれぞれ一意にし、再送時は最初の行を返す。
  冪等性キーは UTF-8 のバイト列で比較する。ジョブ種別は文字列、ペイロードは JSON とする。

## 取得とリース

`READ COMMITTED` のトランザクションを開始し、次の SQL で取得する行をロックする。

```sql
SELECT id FROM processing_jobs
WHERE run_at <= UTC_TIMESTAMP(3)
  AND (status = 'PENDING' OR (status = 'RUNNING' AND lease_until < UTC_TIMESTAMP(3)))
ORDER BY run_at, id
LIMIT ? FOR UPDATE SKIP LOCKED
```

同じトランザクション内で `RUNNING`、`owner`、`lease_until` を設定し、`attempts` を
1 増やしてコミットする。索引は `(status, run_at)` と取得順用の `(run_at, id)` を置く。
ワーカーが停止した場合、リースの期限切れ後に別の取得が可能になる。最後の試行のリースが切れた場合は、
次の取得処理で `FAILED` にする。

完了と失敗の更新は、ID、所有者、試行番号が一致し、リースが有効な間だけ受け付ける。
失敗時に試行回数が上限に達していれば `FAILED` にする。再試行できる場合は `PENDING` に戻し、
`5 秒 × 2^(attempts - 1)`（上限 1 時間）を DB の現在時刻に加えた値を `run_at` に設定する。

## MariaDB をキューに使う理由

録音メタデータとジョブの永続化先を MariaDB に集約する。InnoDB の一意制約と行ロックで冪等登録と
複数ワーカーによる取得を扱える。Redis を追加すると、二つのデータストアのバックアップ、復旧、
整合性管理が必要になる。今回のポーリング型キューは MariaDB で運用する。

## 既知の制約

- `SKIP LOCKED` をサポートする MariaDB 10.6 以降を前提に、11.8 で検証する。
  ロック中の行を飛ばすため、ワーカー間の厳密な FIFO は保証しない。
- ジョブ処理は at-least-once であり、リース切れによって実行が重複し得る。ジョブの外部副作用には
  処理側の冪等性が必要になる。リース延長、ワーカーループ、完了ジョブの保持期間と削除処理は今後の実装とする。
  冪等性キーは対象の行を保持している間有効。
- 録音メタデータとジョブのリポジトリ呼び出しは個別にコミットする。メタデータ更新と enqueue を
  組み合わせるトランザクション境界は、呼び出し側の実装時に決める。
- 録音ポリシー、同意、エクスポート、録音リース、文字起こし、要約、監査ログはこの段階ではテーブルを用意する。
- Flyway の起動時マイグレーションには、事前に作成した DB とスキーマを更新できる接続ユーザーが必要。
