# ADR 0041 MariaDB の高可用性（提案・未実施）

## 背景

2026-12-01、`k8s-worker5` と `k8s-worker3` が相次いで NotReady になり、その都度 Vorelis 全体が停止した。
メタデータは単一の MariaDB Pod（`vorelis-db-0`）にあり、RWO の `rook-ceph-rbd` を使うため、
Pod が載っているノードが落ちると DB に到達できず、API・worker・bot が連鎖的に止まる。

現状の緩和策は次のとおり。

- 日次バックアップ（`vorelis-db-backup` CronJob → `s3://vorelis-backups/db/...`）。
  2026-12-01 18:17 のダンプ（48KB）を確認済み。
- 障害時の手順を [node-failure.md](../operations/node-failure.md) に記録。
- ノード復旧後は Pod が自動で再スケジュールされ、データは保持される（実際に復旧済み）。

## 選択肢

| 案 | 内容 | 長所 | 短所 |
|---|---|---|---|
| A. Galera | `galera.enabled: true`, `replicas: 3` | 同期レプリケーション、自動フェイルオーバー | 既存 DB のブートストラップが必要。3 ノード分のリソース。クラスタが不安定だと再同期が難しい |
| B. 非同期レプリケーション | `replication.enabled: true`, `replicas: 3` | operator の標準機能。読み取りスケール | operator のドキュメント上 alpha。昇格は自動でない |
| C. 現状維持 + 復旧手順とバックアップ | 単一 Pod のまま | 変更リスクなし | ノード障害で毎回停止（数分〜数十分） |
| D. 外部マネージド DB | クラスタ外の MariaDB を使う | ノード障害の影響を受けない | 別途インフラが必要 |

## 推奨

**まず C を維持し、クラスタの安定性を回復してから A（Galera）へ移行する。**

理由:

- 現在の停止原因は DB の構成ではなく**ノードの再起動**。Galera にしても 3 ノードのうち 2 台が同時に落ちれば止まる。
  ノードが 15 日で 5 回落ちる状況では、HA の効果より再同期の失敗リスクが上回る。
- Galera への移行は既存データのブートストラップ（ダンプ→新規クラスタへ投入）を伴い、
  失敗すると全録音メタデータを失う。メンテナンス時間とロールバック計画が必要。

## 移行する場合の手順（案）

1. 停止時間を確保し、bot / worker / api を 0 レプリカに
2. `scripts/backup.sh` 相当で DB ダンプを取得（S3 へ）
3. 新しい MariaDB CR（`galera.enabled: true`, `replicas: 3`, `podAntiAffinity`）を作成
4. ダンプを新クラスタへリストアし、Flyway 履歴と件数を照合
5. `VORELIS_DB_HOST` を新 Service へ切り替え、アプリを 1 レプリカずつ起動
6. 問題があれば旧 CR に戻す（旧データは残す）

## 実測結果（2026-12-02、Galera の試行）

本番 DB には触れず、別 CR `vorelis-db-ha`（3 レプリカ、各 2Gi、`rook-ceph-rbd`）で Galera を試した。

- `mariadb:11` は事前に全ノードへ配布し、イメージ取得待ちは解消した（DaemonSet で 1 分）。
- クラスタ初期化は成功したが、**各ノードの初回 InnoDB 初期化に約 10 分**かかった。
- 3 台目の参加時に 44MB の SST が発生し、**転送に約 18 分**（実効 40KB/s 程度）。
  その間にブートストラップノードが
  `It may not be safe to bootstrap the cluster from this node ... set safe_to_bootstrap to 1`
  で再ブートストラップを拒否し、残り 2 台も quorum を失って CrashLoopBackOff になった。
- データ投入前の空クラスタでこの状態のため、実データでの再同期はさらに時間がかかる。

## 決定

**A（Galera）は `rook-ceph-rbd` 上では採用しない。** C（現状維持 + バックアップ/復旧手順）を継続する。
`vorelis-db-ha` は `replicas: 0` / `galera.enabled: false` にして停止させ、未使用のまま残している。

次に HA を試すなら、quorum を持たない B（非同期レプリケーション）を候補にする。
ただし operator 上 alpha で自動昇格がないため、切り替えは手動になる。

Galera をどうしても使う場合は、次のいずれかが前提になる。

- Ceph 側の IO を改善する（別プール、NVMe、`replicated`→`erasure` ではなく性能調整）
- 初期同期だけでもローカルディスク（`local-path`）を使い、レプリケーションは Galera に任せる
- 3 ノードを同時に初期化できるよう `galera.recovery.clusterBootstrapTimeout` を延ばす
