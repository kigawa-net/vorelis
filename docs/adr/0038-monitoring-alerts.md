# ADR 0038 監視とアラート

## 決定

メトリクスは既存の Micrometer / Prometheus（[ADR 0015](0015-metrics.md)）をそのまま使い、
**アラートルールをリポジトリで管理**する（`deploy/prometheus/alerts.yaml`）。Prometheus Operator の
`PrometheusRule` には変換せず、素のルールファイルとして提供する（運用側の監視基盤を選ばないため）。

SLO と一次対応は [docs/operations/monitoring.md](../operations/monitoring.md) にまとめる。

## 理由

- 監視項目（設計書 15.1）は既にメトリクスとして実装済みで、足りないのは「いつ鳴らすか」の定義だけだった。
- アラートをコードとして持つことで、変更時にレビューでき、`promtool` で CI 検証できる。
- `PrometheusRule` 固定にすると Prometheus Operator を前提にしてしまう。素の YAML なら
  VictoriaMetrics / Grafana Mimir などでもほぼそのまま使える。

## ルール設計の方針

- **原因ではなく症状**に鳴らす（欠損率、失敗率、滞留、レイテンシ）。原因の切り分けは runbook に書く。
- カーディナリティを上げない（`type` 以外のラベルで集約しない）。
- `vorelis_spool_bytes` はプロセス内の累積値なので**アラートに使わない**（実際のディスク使用量ではない）。
- `for` を必ず置く（瞬間的なスパイクで鳴らさない）。
- 重症度は `critical`（録音が止まっている）と `warning`（品質・遅延）、`info`（傾向）の 3 段階。

## 検証

- ルールは `promtool check rules` で構文・式を検証する（CI の deployment-config ジョブ）。
- アラートの発火テスト（`promtool test rules`）は未実装。ルールの式は既存メトリクス名にのみ依存させている。

## 既知の制約

- ダッシュボード（Grafana JSON）は提供しない。メトリクス名と SLO から運用側で作る。
- アラートの通知先（Alertmanager 設定）はリポジトリに含めない。
- `vorelis_jobs_pending` は api と worker の両方が出すため、集約は `max()` を前提とする。
- トレーシング（ADR 0033）とは連携していない（ログの trace_id で手動追跡）。
