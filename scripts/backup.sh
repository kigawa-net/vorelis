#!/usr/bin/env bash
# MariaDB（メタデータ）と S3（音声）のバックアップを取得する。ADR 0039。
#
# 使い方:
#   scripts/backup.sh [出力ディレクトリ]
#
# 環境変数:
#   COMPOSE_PROJECT   docker compose のプロジェクト名（既定 vorelis）
#   COMPOSE_ENV_FILE  compose の env ファイル（既定 .env）
#   BACKUP_DIR        出力先（引数が優先。既定 ./backups/<UTC タイムスタンプ>）
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PROJECT="${COMPOSE_PROJECT:-vorelis}"
ENV_FILE="${COMPOSE_ENV_FILE:-.env}"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT="${1:-${BACKUP_DIR:-$ROOT/backups/$STAMP}}"

dc() { docker compose -p "$PROJECT" --env-file "$ENV_FILE" "$@"; }
log() { printf '\n==> %s\n' "$*"; }
ok() { printf '  OK   %s\n' "$*"; }
fail() { echo "FAIL: $*" >&2; exit 1; }

command -v docker >/dev/null || fail "docker が見つからない"
[ -f "$ENV_FILE" ] || fail "env ファイルが無い: $ENV_FILE"

# compose の env から値を読む（パスワードはログに出さない）
env_value() {
  local key=$1
  grep -E "^${key}=" "$ENV_FILE" | tail -1 | cut -d= -f2- || true
}
DB_NAME="$(env_value VORELIS_DB_NAME)"; DB_NAME="${DB_NAME:-vorelis}"
BUCKET="$(env_value VORELIS_S3_BUCKET)"; BUCKET="${BUCKET:-vorelis-recordings}"

mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"

log "a. MariaDB をダンプ ($DB_NAME → $OUT/db.sql)"
dc run --rm -T --entrypoint sh mariadb -c \
  'mariadb-dump --single-transaction --routines --triggers --databases "$MARIADB_DATABASE" -h mariadb -uroot -p"$MARIADB_ROOT_PASSWORD"' \
  > "$OUT/db.sql" || fail "mariadb-dump が失敗した"
[ -s "$OUT/db.sql" ] || fail "ダンプが空"
ok "db.sql $(wc -c < "$OUT/db.sql") bytes"

log "b. S3 を同期 (s3://$BUCKET → $OUT/s3)"
mkdir -p "$OUT/s3"
LS_ID="$(dc ps -q localstack 2>/dev/null || true)"
[ -n "$LS_ID" ] || fail "localstack が起動していない（docker compose up -d localstack が必要）"
dc exec -T localstack sh -c 'rm -rf /tmp/vorelis-backup && mkdir -p /tmp/vorelis-backup && awslocal s3 sync "s3://$VORELIS_S3_BUCKET" /tmp/vorelis-backup' \
  || fail "S3 の同期が失敗した"
docker cp "$LS_ID:/tmp/vorelis-backup/." "$OUT/s3" || fail "S3 のコピーに失敗した"
dc exec -T localstack rm -rf /tmp/vorelis-backup >/dev/null 2>&1 || true
ok "S3 オブジェクト $(find "$OUT/s3" -type f | wc -l | tr -d ' ') 件"

log "c. manifest.json"
DB_VERSION="$(dc run --rm -T --entrypoint sh mariadb -c \
  'mariadb -h mariadb -uroot -p"$MARIADB_ROOT_PASSWORD" -N -B "$MARIADB_DATABASE" -e "SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1"' \
  2>/dev/null | tr -d '[:space:]' || true)"
S3_FILES="$(find "$OUT/s3" -type f | wc -l | tr -d ' ')"
S3_BYTES="$(find "$OUT/s3" -type f -exec wc -c {} + | tail -1 | awk '{print $1}')"
DB_SHA="$(sha256sum "$OUT/db.sql" | awk '{print $1}')"
cat > "$OUT/manifest.json" <<JSON
{
  "createdAt": "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
  "database": { "name": "$DB_NAME", "file": "db.sql", "bytes": $(wc -c < "$OUT/db.sql"), "sha256": "$DB_SHA", "flywayVersion": "${DB_VERSION:-unknown}" },
  "s3": { "bucket": "$BUCKET", "objects": $S3_FILES, "bytes": ${S3_BYTES:-0} },
  "scriptVersion": 1
}
JSON
ok "manifest.json"

log "完了: $OUT"
echo "  db.sql ($(wc -c < "$OUT/db.sql") bytes, sha256 $DB_SHA)"
echo "  s3/ ($S3_FILES objects, ${S3_BYTES:-0} bytes)"
echo "  Flyway version: ${DB_VERSION:-unknown}"
echo
echo "パスワードはバックアップに含まれる（ダンプ内のユーザー定義による）。保存先の暗号化は利用側の責任。"
