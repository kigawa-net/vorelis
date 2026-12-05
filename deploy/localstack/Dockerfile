# LocalStack に初期化スクリプトを同梱する。
#
# compose.yaml からスクリプトを bind mount すると、CI (dind) ではジョブコンテナ内の
# パスをホストの docker デーモンが見られず、空ディレクトリがマウントされて
# バケットが作られない（= localstack が永遠に unhealthy）。
# イメージに COPY すればビルドコンテキスト経由で確実に届く。
FROM localstack/localstack:4.9.2

COPY init-s3.sh /etc/localstack/init/ready.d/init-s3.sh
RUN chmod +x /etc/localstack/init/ready.d/init-s3.sh
