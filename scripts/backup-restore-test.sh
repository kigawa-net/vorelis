#!/usr/bin/env bash
# バックアップ → 破壊 → リストア を compose 上で実行し、データが戻ることを検証する。ADR 0039。
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PROJECT="${BACKUP_TEST_PROJECT:-vorelis-backup-test}"
API_PORT="${BACKUP_TEST_API_PORT:-18082}"
WAIT_SECONDS="${BACKUP_TEST_WAIT_SECONDS:-180}"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/vorelis-backup-test.XXXXXX")"
ENV_FILE="$WORK/env"
BK="$WORK/backup"
START=$SECONDS

dc() { docker compose -p "$PROJECT" --env-file "$ENV_FILE" "$@"; }
log() { printf '\n==> %s\n' "$*"; }
ok() { printf '  OK   %s\n' "$*"; }
fail() { echo "FAIL: $*" >&2; exit 1; }

# ホストに公開したポートへ curl する。
# Forgejo の CI は dind 上で動くため、ジョブコンテナの 127.0.0.1 は
# dind 容器自身のループバックになり、公開ポートに届かない。ホストの
# ネットワーク名前空間を共有するコンテナ経由なら両環境で届く。
CURL_IMAGE="${SMOKE_CURL_IMAGE:-localstack/localstack:4.9.2}"
hcurl() { docker run --rm --network host --entrypoint curl "$CURL_IMAGE" "$@"; }

cleanup() {
  local code=$?
  if [ "$code" -ne 0 ]; then
    printf '\n!! 失敗 (exit %s)。ログ末尾:\n' "$code" >&2
    for s in mariadb localstack api; do
      printf '\n--- %s ---\n' "$s" >&2
      dc logs --no-color --tail 30 "$s" >&2 2>&1 || true
    done
  fi
  dc down -v --remove-orphans >/dev/null 2>&1 || true
  rm -rf "$WORK"
  printf '所要時間: %ss\n' "$((SECONDS - START))"
  if [ "$code" -eq 0 ]; then echo "BACKUP TEST PASSED"; else echo "BACKUP TEST FAILED"; fi
}
trap cleanup EXIT

wait_healthy() {
  local desc=$1 svc=$2
  local deadline=$((SECONDS + WAIT_SECONDS))
  until [ "$(docker inspect -f '{{.State.Health.Status}}' "$(dc ps -q "$svc")" 2>/dev/null)" = healthy ]; do
    [ "$SECONDS" -lt "$deadline" ] || fail "${desc} が healthy にならない"
    sleep 2
  done
  ok "$desc healthy"
}

mysql_root() { dc exec -T mariadb mariadb -uroot -p"$ROOT_PW" "$@" ; }
s3() { dc exec -T localstack awslocal "$@" ; }

ROOT_PW="backup-test-root"
APP_PW="backup-test-app"

log "a. 環境を用意 (project=$PROJECT)"
cp .env.example "$ENV_FILE"
{
  echo
  echo "MARIADB_ROOT_PASSWORD=$ROOT_PW"
  echo "VORELIS_DB_PASSWORD=$APP_PW"
  echo "VORELIS_API_HOST_PORT=$API_PORT"
  echo "VORELIS_WEB_HOST_PORT=$((API_PORT + 1))"
  echo "VORELIS_S3_HOST_PORT=$((API_PORT + 2))"
  echo "VORELIS_TOKEN="
} >> "$ENV_FILE"
mkdir -p "$BK"

log "b. mariadb / localstack / api を起動（api がマイグレーションを流す）"
dc up -d --build mariadb localstack api
wait_healthy mariadb mariadb
wait_healthy localstack localstack
deadline=$((SECONDS + WAIT_SECONDS))
until hcurl -fsS "http://127.0.0.1:$API_PORT/healthz" >/dev/null 2>&1; do
  [ "$SECONDS" -lt "$deadline" ] || fail "api /healthz が 200 にならない"
  sleep 2
done
ok "api /healthz"

log "c. テストデータを投入"
DB_NAME="$(grep -E '^VORELIS_DB_NAME=' "$ENV_FILE" | tail -1 | cut -d= -f2-)"
DB_NAME="${DB_NAME:-vorelis}"
mysql_root "$DB_NAME" <<'SQL'
INSERT INTO guilds (id, discord_id, name) VALUES (UNHEX('11111111111111111111111111111111'), 900000000000000001, 'test-guild');
INSERT INTO channels (id, guild_id, discord_id, name) VALUES (UNHEX('22222222222222222222222222222222'), UNHEX('11111111111111111111111111111111'), 900000000000000002, 'general');
INSERT INTO recording_sessions (id, guild_id, channel_id, status, started_at, ended_at)
  VALUES (UNHEX('33333333333333333333333333333333'), UNHEX('11111111111111111111111111111111'), UNHEX('22222222222222222222222222222222'), 'COMPLETED', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));
INSERT INTO recording_tracks (id, session_id, user_id, ssrc, last_seq_no)
  VALUES (UNHEX('44444444444444444444444444444444'), UNHEX('33333333333333333333333333333333'), 900000000000000003, 1234, 10);
INSERT INTO recording_segments (id, session_id, track_id, seq_no, object_key, packet_count, bytes, start_millis, end_millis)
  VALUES (UNHEX('55555555555555555555555555555555'), UNHEX('33333333333333333333333333333333'), UNHEX('44444444444444444444444444444444'), 1,
          '900000000000000001/900000000000000002/33333333-3333-3333-3333-333333333333/tracks/900000000000000003/000001.opuspack', 50, 6000, 0, 1000);
INSERT INTO transcripts (id, session_id, language, model, text, duration_seconds)
  VALUES (UNHEX('66666666666666666666666666666666'), UNHEX('33333333333333333333333333333333'), 'ja', 'test-model', 'こんにちは', 1.5);
INSERT INTO transcript_segments (id, transcript_id, user_id, start_millis, end_millis, text)
  VALUES (UNHEX('77777777777777777777777777777777'), UNHEX('66666666666666666666666666666666'), 900000000000000003, 0, 1500, 'こんにちは');
INSERT INTO summaries (id, transcript_id, text, model)
  VALUES (UNHEX('88888888888888888888888888888888'), UNHEX('66666666666666666666666666666666'), '# 議事録', 'test-model');
INSERT INTO chat_messages (id, session_id, message_id, user_id, display_name, offset_millis, message_text)
  VALUES (UNHEX('99999999999999999999999999999999'), UNHEX('33333333333333333333333333333333'), 900000000000000004, 900000000000000003, '投稿者', 61000, '資料を貼ります');
SQL
ok "DB に 9 行"

BUCKET="$(grep -E '^VORELIS_S3_BUCKET=' "$ENV_FILE" | tail -1 | cut -d= -f2-)"
BUCKET="${BUCKET:-vorelis-recordings}"
dc exec -T localstack sh -c "mkdir -p /tmp/seed && printf 'alpha' > /tmp/seed/a.ogg && printf 'beta' > /tmp/seed/b.ogg && awslocal s3 cp /tmp/seed/a.ogg 's3://$BUCKET/prefix/a.ogg' >/dev/null && awslocal s3 cp /tmp/seed/b.ogg 's3://$BUCKET/prefix/b.ogg' >/dev/null"
ok "S3 に 2 オブジェクト"

log "d. バックアップ"
COMPOSE_PROJECT="$PROJECT" COMPOSE_ENV_FILE="$ENV_FILE" "$ROOT/scripts/backup.sh" "$BK" || fail "backup.sh が失敗した"
[ -s "$BK/db.sql" ] || fail "db.sql が空"
[ -f "$BK/manifest.json" ] || fail "manifest.json が無い"
ok "バックアップ取得"
COUNT_BEFORE="$(mysql_root -N -B "$DB_NAME" -e "SELECT CONCAT((SELECT COUNT(*) FROM guilds),'/',(SELECT COUNT(*) FROM recording_sessions),'/',(SELECT COUNT(*) FROM recording_segments),'/',(SELECT COUNT(*) FROM transcripts),'/',(SELECT COUNT(*) FROM transcript_segments),'/',(SELECT COUNT(*) FROM summaries),'/',(SELECT COUNT(*) FROM chat_messages))")"
OBJ_BEFORE="$(s3 s3 ls --recursive "s3://$BUCKET" | awk '{print $4}' | sort | tr '\n' ' ')"
ok "before: rows=$COUNT_BEFORE objects=$OBJ_BEFORE"

log "e. 破壊（DB を削除、S3 を空にする）"
mysql_root -e "DROP DATABASE \`$DB_NAME\`" || fail "DB の削除に失敗"
s3 s3 rm --recursive "s3://$BUCKET" >/dev/null || fail "S3 の削除に失敗"
ok "DB と S3 を空にした"

log "f. リストア"
COMPOSE_PROJECT="$PROJECT" COMPOSE_ENV_FILE="$ENV_FILE" "$ROOT/scripts/restore.sh" "$BK" --yes || fail "restore.sh が失敗した"

log "g. 一致を確認"
COUNT_AFTER="$(mysql_root -N -B "$DB_NAME" -e "SELECT CONCAT((SELECT COUNT(*) FROM guilds),'/',(SELECT COUNT(*) FROM recording_sessions),'/',(SELECT COUNT(*) FROM recording_segments),'/',(SELECT COUNT(*) FROM transcripts),'/',(SELECT COUNT(*) FROM transcript_segments),'/',(SELECT COUNT(*) FROM summaries),'/',(SELECT COUNT(*) FROM chat_messages))")"
[ "$COUNT_BEFORE" = "$COUNT_AFTER" ] || fail "行数が一致しない: before=$COUNT_BEFORE after=$COUNT_AFTER"
ok "行数一致: $COUNT_AFTER"

OBJ_AFTER="$(s3 s3 ls --recursive "s3://$BUCKET" | awk '{print $4}' | sort | tr '\n' ' ')"
[ "$OBJ_BEFORE" = "$OBJ_AFTER" ] || fail "S3 の一覧が一致しない: before=[$OBJ_BEFORE] after=[$OBJ_AFTER]"
ok "S3 一覧一致: $OBJ_AFTER"

A_CONTENT="$(dc exec -T localstack sh -c "awslocal s3 cp 's3://$BUCKET/prefix/a.ogg' - 2>/dev/null")"
[ "$A_CONTENT" = "alpha" ] || fail "復元したオブジェクトの内容が違う: [$A_CONTENT]"
ok "オブジェクト内容一致"

VER="$(mysql_root -N -B "$DB_NAME" -e "SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1" | tr -d '[:space:]')"
[ -n "$VER" ] || fail "Flyway 履歴が無い"
ok "Flyway version: $VER"
