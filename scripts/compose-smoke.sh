#!/usr/bin/env bash
# docker compose でスタックを実際に起動し、配線（env・ポート・マイグレーション・S3）を検証する。ADR 0037。
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PROJECT="${SMOKE_PROJECT:-vorelis-smoke}"
API_PORT="${SMOKE_API_PORT:-18080}"
WEB_PORT="${SMOKE_WEB_PORT:-18081}"
S3_PORT="${SMOKE_S3_PORT:-18566}"
WAIT_SECONDS="${SMOKE_WAIT_SECONDS:-120}"
# マイグレーションを足したときに手で直さなくて済むよう、SQL ファイル数から数える。
MIGRATION_COUNT="$(find modules/persistence-mariadb/src/main/resources/db/migration -maxdepth 1 -name 'V*__*.sql' | wc -l | tr -d ' ')"
EXPECTED_MIGRATIONS="${SMOKE_EXPECTED_MIGRATIONS:-$MIGRATION_COUNT}"
ENV_FILE="$(mktemp "${TMPDIR:-/tmp}/vorelis-smoke-env.XXXXXX")"
START=$SECONDS

dc() { docker compose -p "$PROJECT" --env-file "$ENV_FILE" "$@"; }
log() { printf '\n==> %s\n' "$*"; }
ok() { printf '  OK   %s\n' "$*"; }

# ホストに公開したポートへ curl する。
# Forgejo の CI は dind 上で動くため、ジョブコンテナの 127.0.0.1 は
# dind 容器自身のループバックになり、公開ポートに届かない。ホストの
# ネットワーク名前空間を共有するコンテナ経由なら両環境で届く。
CURL_IMAGE="${SMOKE_CURL_IMAGE:-localstack/localstack:4.9.2}"
hcurl() { docker run --rm --network host --entrypoint curl "$CURL_IMAGE" "$@"; }

cleanup() {
  local code=$?
  if [ "$code" -ne 0 ]; then
    printf '\n!! スモークテスト失敗 (exit %s)。各サービスのログ末尾:\n' "$code" >&2
    for s in mariadb localstack api worker web; do
      printf '\n--- %s ---\n' "$s" >&2
      dc logs --no-color --tail 40 "$s" >&2 2>&1 || true
    done
    dc ps -a >&2 2>&1 || true
  fi
  log "後片付け (docker compose down -v)"
  dc down -v --remove-orphans >/dev/null 2>&1 || true
  rm -f "$ENV_FILE"
  printf '所要時間: %ss\n' "$((SECONDS - START))"
  if [ "$code" -eq 0 ]; then echo "SMOKE PASSED"; else echo "SMOKE FAILED"; fi
}
trap cleanup EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

# 指定秒数まで cmd を繰り返す。
wait_for() {
  local desc=$1; shift
  local deadline=$((SECONDS + WAIT_SECONDS))
  until "$@" >/dev/null 2>&1; do
    [ "$SECONDS" -lt "$deadline" ] || fail "${WAIT_SECONDS}s 以内に満たされなかった: $desc"
    sleep 2
  done
  ok "$desc"
}

health_of() { docker inspect -f '{{.State.Health.Status}}' "$(dc ps -q "$1")" 2>/dev/null | grep -qx healthy; }

command -v docker >/dev/null || fail "docker が見つからない"
docker compose version >/dev/null || fail "docker compose が使えない"

log "a. 専用 .env を生成 (project=$PROJECT, api=$API_PORT, web=$WEB_PORT, s3=$S3_PORT)"
cp .env.example "$ENV_FILE"
{
  echo
  echo "MARIADB_ROOT_PASSWORD=smoke-root-password"
  echo "VORELIS_DB_PASSWORD=smoke-app-password"
  echo "VORELIS_API_HOST_PORT=$API_PORT"
  echo "VORELIS_WEB_HOST_PORT=$WEB_PORT"
  echo "VORELIS_S3_HOST_PORT=$S3_PORT"
  # ダミー値: bot は常駐させず `--check` だけを実行する。config チェックは形だけを見る。
  echo "VORELIS_TOKEN=smoke-dummy-token"
  echo "VORELIS_GUILD_ID=123456789012345678"
  echo "VORELIS_CHANNEL_ID=123456789012345679"
} >> "$ENV_FILE"
# 後勝ちで上書きされる(.env の重複キーは最後が有効)。

log "b. ビルドして起動 (bot は起動しない)"
dc up -d --build mariadb localstack api worker web

log "c. mariadb / localstack の healthcheck"
wait_for "mariadb healthy" health_of mariadb
wait_for "localstack healthy (バケット作成済み)" health_of localstack

log "d. api /healthz"
wait_for "api /healthz が 200" hcurl -fsS "http://127.0.0.1:$API_PORT/healthz"
body="$(hcurl -fsS "http://127.0.0.1:$API_PORT/healthz")"
echo "$body" | grep -Eq '"status"[[:space:]]*:[[:space:]]*"ok"' || fail "/healthz の本文が想定外: $body"
ok "/healthz 本文: $body"

log "e. worker の状態"
sleep 5
state="$(docker inspect -f '{{.State.Status}}' "$(dc ps -q worker)")"
[ "$state" = running ] || fail "worker の状態が running ではない: $state"
if dc logs --no-color worker 2>&1 | grep -Eq 'Exception|FATAL|Fatal|Caused by'; then
  dc logs --no-color --tail 40 worker >&2 || true
  fail "worker のログに致命的エラーがある"
fi
ok "worker running・致命的エラーなし"

log "f. bot --check (doctor)"
check_out="$(dc run --rm -T bot --check 2>&1)" || { echo "$check_out"; fail "bot --check が非 0 で終了"; }
echo "$check_out"
echo "$check_out" | grep -Eq '(^|[^0-9])0 FAIL|FAIL[: =]+0' || {
  echo "$check_out" | grep -q 'FAIL' && echo "$check_out" | grep -E '^\s*\[?FAIL' >&2 || true
}
if echo "$check_out" | grep -Eq '^\s*\[?FAIL\]?\b'; then fail "bot --check に FAIL がある"; fi
ok "bot --check: FAIL なし"

log "g. Flyway 履歴"
count="$(dc exec -T mariadb sh -c 'mariadb -N -B -u"$MARIADB_USER" -p"$MARIADB_PASSWORD" "$MARIADB_DATABASE" -e "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1"' | tr -d '[:space:]')"
[ "$count" = "$EXPECTED_MIGRATIONS" ] || fail "Flyway 履歴が $count 件 (期待 $EXPECTED_MIGRATIONS)"
ok "Flyway 履歴 $count 件"

log "h. web /"
# 出力先ファイルはホスト側の一時ファイルに置く。-o は curl 実行中の
# コンテナ内に書かれてしまうため、本文とステータスを別々に取得する。
code="$(hcurl -sS -o /dev/null -w '%{http_code}' "http://127.0.0.1:$WEB_PORT/")"
[ "$code" = 200 ] || fail "web / が $code"
web_body="$(hcurl -fsS "http://127.0.0.1:$WEB_PORT/")"
echo "$web_body" | grep -qi '<html' || fail "web / が HTML ではない"
ok "web / 200 (HTML)"

log "i. ジョブ実行（spool → S3 → DB）"
SESSION_ID="33333333-3333-3333-3333-333333333333"
TRACK_ID="44444444-4444-4444-4444-444444444444"
JOB_ID="55555555-5555-5555-5555-555555555555"
OBJECT_KEY="900000000000000001/900000000000000002/$SESSION_ID/tracks/900000000000000003/000001.opuspack"
BUCKET="$(grep -E '^VORELIS_S3_BUCKET=' "$ENV_FILE" | tail -1 | cut -d= -f2-)"
BUCKET="${BUCKET:-vorelis}"

sql() {
  dc exec -T mariadb sh -c 'mariadb -N -B -u"$MARIADB_USER" -p"$MARIADB_PASSWORD" "$MARIADB_DATABASE" -e "$1"' _ "$1"
}

# スプールにセグメントを置く（worker と同じ named volume）。
# ジョブ投入より先に置くこと。逆順だと worker がファイルの無いジョブを拾い、
# 仕様どおり恒久失敗（MissingSpooledSegmentException）にしてしまう（CI が稀に失敗した）。
LS_IMAGE="$(docker inspect -f '{{.Config.Image}}' "$(dc ps -q localstack)")"
[ -n "$LS_IMAGE" ] || fail "localstack のイメージ名が取れない"
# worker と同じ UID で書く（root で書くと worker が読めず AccessDenied になる）。
docker run --rm --user 10001:10001 -v "${PROJECT}_spool:/spool" --entrypoint /bin/sh "$LS_IMAGE" -c \
  "mkdir -p \"/spool/\$(dirname '$OBJECT_KEY')\" && printf 'VOPK-smoke' > \"/spool/$OBJECT_KEY\"" \
  || fail "スプールへの書き込みに失敗した"
ok "スプールにセグメントを配置"

# 前提行と UPLOAD_SEGMENT ジョブを投入する（API にはジョブ投入の口が無いため直接入れる）。
dc exec -T mariadb sh -c 'mariadb -u"$MARIADB_USER" -p"$MARIADB_PASSWORD" "$MARIADB_DATABASE"' <<SQL
INSERT INTO guilds (id, discord_id, name) VALUES (UNHEX('11111111111111111111111111111111'), 900000000000000001, 'smoke');
INSERT INTO channels (id, guild_id, discord_id, name) VALUES (UNHEX('22222222222222222222222222222222'), UNHEX('11111111111111111111111111111111'), 900000000000000002, 'smoke-vc');
INSERT INTO recording_sessions (id, guild_id, channel_id, status, started_at)
  VALUES (UNHEX('33333333333333333333333333333333'), UNHEX('11111111111111111111111111111111'), UNHEX('22222222222222222222222222222222'), 'RECORDING', UTC_TIMESTAMP(3));
INSERT INTO recording_tracks (id, session_id, user_id, ssrc)
  VALUES (UNHEX('44444444444444444444444444444444'), UNHEX('33333333333333333333333333333333'), 900000000000000003, 1);
INSERT INTO processing_jobs (id, type, payload, idempotency_key, status, run_at, attempts, max_attempts, session_id)
  VALUES (UNHEX('55555555555555555555555555555555'), 'UPLOAD_SEGMENT',
          '{"objectKey":"900000000000000001/900000000000000002/33333333-3333-3333-3333-333333333333/tracks/900000000000000003/000001.opuspack","trackId":"44444444-4444-4444-4444-444444444444","startMillis":0,"endMillis":1000,"packetCount":50}',
          'smoke:upload:1', 'PENDING', UTC_TIMESTAMP(3), 0, 5, UNHEX('33333333333333333333333333333333'));
SQL
ok "セッション・トラック・ジョブを投入"

deadline=$((SECONDS + WAIT_SECONDS))
job_status=""
while [ "$SECONDS" -lt "$deadline" ]; do
  job_status="$(sql "SELECT status FROM processing_jobs WHERE idempotency_key='smoke:upload:1'" | tr -d '[:space:]')"
  [ "$job_status" = COMPLETED ] && break
  [ "$job_status" = FAILED ] && fail "UPLOAD_SEGMENT が FAILED になった"
  sleep 2
done
[ "$job_status" = COMPLETED ] || fail "UPLOAD_SEGMENT が完了しない (status=$job_status)"
ok "UPLOAD_SEGMENT が COMPLETED"

segments="$(sql "SELECT COUNT(*) FROM recording_segments WHERE track_id=UNHEX('44444444444444444444444444444444')" | tr -d '[:space:]')"
[ "$segments" = 1 ] || fail "recording_segments が $segments 行 (期待 1)"
ok "recording_segments 1 行"

s3_object="$(dc exec -T localstack awslocal s3 ls "s3://$BUCKET/$OBJECT_KEY" 2>/dev/null | wc -l | tr -d '[:space:]')"
[ "$s3_object" = 1 ] || fail "S3 にオブジェクトが無い: s3://$BUCKET/$OBJECT_KEY"
ok "S3 にオブジェクトあり"

spool_left="$(docker run --rm -v "${PROJECT}_spool:/spool" --entrypoint /bin/sh "$LS_IMAGE" -c "test -f \"/spool/$OBJECT_KEY\" && echo yes || echo no")"
[ "$spool_left" = no ] || fail "アップロード後にスプールが残っている"
ok "スプールから削除済み"
