# ADR 0009 配布イメージと配備構成

## 状態

採用。Phase 06 の配備基盤。

## 決定

- 単一のマルチステージ Dockerfile の `APP` 引数で bot、worker、API を選択する。
  Eclipse Temurin JDK 25 で Gradle の `installDist` を実行し、依存取得とソースのビルドを
  別レイヤーにする。実行イメージは Temurin JRE 25 と対象の配布物で構成する。
  ミックス処理に必要な FFmpeg は worker に入れる。`mwader/static-ffmpeg:7.1.1-amd64` から
  静的な `ffmpeg` / `ffprobe` をコピーする（Ubuntu の apt アーカイブが落ちているとビルドできないため。
  2026-11-30 に apt 失敗で CI が落ちた）。API の healthcheck は bash の `/dev/tcp` でポート接続だけを見る。
- 3 アプリは `/app` に配置し、UID/GID `10001:10001` で配布用スクリプトを実行する。
  JVM が停止シグナルを直接受け取る。bot の JDAVE 用 JVM 引数は Gradle の既存設定を引き継ぐ。
- 既存の環境変数を設定インターフェースとする。Compose は `.env` の値をコンテナの起動時に渡す。
  Helm は ConfigMap と既存 Secret のキー参照を使用する。実行時の秘密値はイメージのビルドに渡さない。
- bot が書き込むローカルスプールを worker と共有する。Compose は名前付きボリュームを使う。
  Helm は既定で ReadWriteMany の PVC を使い、ReadWriteOnce を選ぶ場合は bot と worker を
  同じノードに固定する。スプールのデータは S3 への転送が完了するまで保持する。
- Helm では MariaDB と S3 を外部サービスとして扱う。スキーマとバケットに蓄積したデータを
  アプリの配備ライフサイクルから切り離し、既存のバックアップ、ストレージの冗長化、権限管理を
  利用できるようにする。ローカル開発では Compose が MariaDB と S3 互換の LocalStack を起動する。
  Flyway は従来どおり各アプリの起動時に実行する。

## 既知の制約

- Phase 06 の配布対象は `linux/amd64`。JDAVE の native は Linux x86-64 用で、マルチアーキテクチャ配布は未対応。
- SBOM の発行と成果物の署名は未対応。
- シークレットマネージャ連携は未実装。Helm 配備の前に運用側で Kubernetes Secret を用意する。
- S3 の署名付き URL にはダウンロードクライアントが到達できるエンドポイントが必要。
  Compose の標準構成は Compose ネットワーク内の LocalStack を使用する。

設定と手順は [配備ガイド](../../deploy/README.md) を参照。
