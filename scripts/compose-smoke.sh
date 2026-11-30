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
EXPECTED_MIGRATIONS="${SMOKE_EXPECTED_MIGRATIONS:-10}"
ENV_FILE="$(mktemp "${TMPDIR:-/tmp}/vorelis-smoke-env.XXXXXX")"
START=$SECONDS

dc() { docker compose -p "$PROJECT" --env-file "$ENV_FILE" "$@"; }
log() { printf '\n==> %s\n' "$*"; }
ok() { printf '  OK   %s\n' "$*"; }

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
wait_for "api /healthz が 200" curl -fsS "http://127.0.0.1:$API_PORT/healthz"
body="$(curl -fsS "http://127.0.0.1:$API_PORT/healthz")"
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
code="$(curl -sS -o /tmp/vorelis-smoke-web.$$ -w '%{http_code}' "http://127.0.0.1:$WEB_PORT/")"
[ "$code" = 200 ] || { rm -f /tmp/vorelis-smoke-web.$$; fail "web / が $code"; }
grep -qi '<html' /tmp/vorelis-smoke-web.$$ || { rm -f /tmp/vorelis-smoke-web.$$; fail "web / が HTML ではない"; }
rm -f /tmp/vorelis-smoke-web.$$
ok "web / 200 (HTML)"
