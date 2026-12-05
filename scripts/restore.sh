#!/usr/bin/env bash
# バックアップから MariaDB と S3 を復元する。ADR 0039。
#
# 使い方:
#   scripts/restore.sh <バックアップディレクトリ> --yes [--s3-delete]
#
# --yes       必須。付けないと何もせず終了する（誤操作防止）
# --s3-delete S3 側でバックアップに無いオブジェクトを削除する（既定は削除しない）
#
# 環境変数:
#   COMPOSE_PROJECT   docker compose のプロジェクト名（既定 vorelis）
#   COMPOSE_ENV_FILE  compose の env ファイル（既定 .env）
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PROJECT="${COMPOSE_PROJECT:-vorelis}"
ENV_FILE="${COMPOSE_ENV_FILE:-.env}"

dc() { docker compose -p "$PROJECT" --env-file "$ENV_FILE" "$@"; }
log() { printf '\n==> %s\n' "$*"; }
ok() { printf '  OK   %s\n' "$*"; }
fail() { echo "FAIL: $*" >&2; exit 1; }

BACKUP=""
CONFIRMED=0
S3_DELETE=0
for arg in "$@"; do
  case "$arg" in
    --yes) CONFIRMED=1 ;;
    --s3-delete) S3_DELETE=1 ;;
    -*) fail "不明なオプション: $arg" ;;
    *) [ -z "$BACKUP" ] && BACKUP="$arg" || fail "引数が多すぎる" ;;
  esac
done

[ -n "$BACKUP" ] || fail "使い方: scripts/restore.sh <バックアップディレクトリ> --yes [--s3-delete]"
[ -d "$BACKUP" ] || fail "バックアップディレクトリが無い: $BACKUP"
[ -s "$BACKUP/db.sql" ] || fail "db.sql が無い: $BACKUP/db.sql"
[ "$CONFIRMED" -eq 1 ] || fail "--yes が必要（DB を作り直す破壊的操作）"

BACKUP="$(cd "$BACKUP" && pwd)"

env_value() {
  local key=$1
  grep -E "^${key}=" "$ENV_FILE" | tail -1 | cut -d= -f2- || true
}
DB_NAME="$(env_value VORELIS_DB_NAME)"; DB_NAME="${DB_NAME:-vorelis}"
BUCKET="$(env_value VORELIS_S3_BUCKET)"; BUCKET="${BUCKET:-vorelis-recordings}"

log "a. $DB_NAME を作り直してダンプを流し込む"
# ホストのパスを -v でマウントしない。CI の dind ではジョブコンテナ内のパスが
# デーモン側に無く、空ディレクトリがマウントされるだけになる（stdin 経由で渡す）。
dc run --rm -T --entrypoint sh mariadb -c \
  "mariadb -h mariadb -uroot -p\"\$MARIADB_ROOT_PASSWORD\" -e 'DROP DATABASE IF EXISTS \`$DB_NAME\`'" \
  || fail "DB の削除に失敗した"
dc run --rm -T --entrypoint sh mariadb -c \
  'mariadb -h mariadb -uroot -p"$MARIADB_ROOT_PASSWORD"' < "$BACKUP/db.sql" \
  || fail "ダンプの流し込みに失敗した"
ok "復元した"

log "b. Flyway の整合性"
VER="$(dc run --rm -T --entrypoint sh mariadb -c \
  'mariadb -h mariadb -uroot -p"$MARIADB_ROOT_PASSWORD" -N -B "$MARIADB_DATABASE" -e "SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1"' \
  2>/dev/null | tr -d '[:space:]' || true)"
[ -n "$VER" ] || fail "Flyway 履歴が読めない"
ok "最新の Flyway version: $VER"

log "c. S3 を同期 ($BACKUP/s3 → s3://$BUCKET)"
LS_ID="$(dc ps -q localstack 2>/dev/null || true)"
[ -n "$LS_ID" ] || fail "localstack が起動していない（docker compose up -d localstack が必要）"
docker cp "$BACKUP/s3/." "$LS_ID:/tmp/vorelis-restore" || fail "S3 のコピーに失敗した"
if [ "$S3_DELETE" -eq 1 ]; then
  dc exec -T localstack sh -c 'awslocal s3 sync --delete /tmp/vorelis-restore "s3://$VORELIS_S3_BUCKET"' \
    || fail "S3 の同期に失敗した"
  ok "S3 を同期（バックアップに無いオブジェクトは削除）"
else
  dc exec -T localstack sh -c 'awslocal s3 sync /tmp/vorelis-restore "s3://$VORELIS_S3_BUCKET"' \
    || fail "S3 の同期に失敗した"
  ok "S3 を同期（既存オブジェクトは残す）"
fi
dc exec -T localstack rm -rf /tmp/vorelis-restore >/dev/null 2>&1 || true

log "d. 件数"
dc run --rm -T --entrypoint sh mariadb -c \
  'mariadb -h mariadb -uroot -p"$MARIADB_ROOT_PASSWORD" -t "$MARIADB_DATABASE" -e "
     SELECT (SELECT COUNT(*) FROM guilds) AS guilds,
            (SELECT COUNT(*) FROM recording_sessions) AS sessions,
            (SELECT COUNT(*) FROM recording_segments) AS segments,
            (SELECT COUNT(*) FROM transcripts) AS transcripts,
            (SELECT COUNT(*) FROM transcripts t JOIN transcript_segments s ON s.transcript_id = t.id) AS transcript_segments"'

echo
echo "復元完了。アプリを起動する前に、DB と S3 の内容が期待どおりか確認すること。"
