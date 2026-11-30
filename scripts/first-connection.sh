#!/usr/bin/env bash
# 実環境（実際の Discord VC）でのエンドツーエンド検証を行う運用者向けツール。ADR 0040。
#
# 前提:
#   - .env に VORELIS_TOKEN / VORELIS_GUILD_ID / VORELIS_CHANNEL_ID を設定済み
#   - bot が対象 Guild に招待され、VC に接続できる権限がある
#   - 操作者が対象 VC に参加して話せる
#
# 使い方:
#   scripts/first-connection.sh            # 対話式（VC に参加して話す）
#   scripts/first-connection.sh --yes      # 確認プロンプトを省略
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PROJECT="${COMPOSE_PROJECT:-vorelis}"
ENV_FILE="${COMPOSE_ENV_FILE:-.env}"
SPEAK_TIMEOUT="${SPEAK_TIMEOUT:-300}"
PROCESS_TIMEOUT="${PROCESS_TIMEOUT:-600}"
CONFIRMED=0
for arg in "$@"; do
  case "$arg" in
    --yes) CONFIRMED=1 ;;
    *) echo "不明な引数: $arg" >&2; exit 2 ;;
  esac
done

dc() { docker compose -p "$PROJECT" --env-file "$ENV_FILE" "$@"; }
sql() { dc exec -T mariadb mariadb -N -B -u"$DB_USER" -p"$DB_PASS" "$DB_NAME" -e "$1"; }
log() { printf '\n==> %s\n' "$*"; }
ok() { printf '  OK   %s\n' "$*"; }
fail() { echo "FAIL: $*" >&2; exit 1; }

env_value() { grep -E "^${1}=" "$ENV_FILE" | tail -1 | cut -d= -f2- || true; }

command -v docker >/dev/null || fail "docker が見つからない"
[ -f "$ENV_FILE" ] || fail ".env が無い（cp .env.example .env して値を設定する）"

TOKEN="$(env_value VORELIS_TOKEN)"
GUILD="$(env_value VORELIS_GUILD_ID)"
CHANNEL="$(env_value VORELIS_CHANNEL_ID)"
[ -n "$TOKEN" ] || fail "VORELIS_TOKEN が空"
[ -n "$GUILD" ] || fail "VORELIS_GUILD_ID が空"
[ -n "$CHANNEL" ] || fail "VORELIS_CHANNEL_ID が空"

DB_NAME="$(env_value VORELIS_DB_NAME)"; DB_NAME="${DB_NAME:-vorelis}"
DB_USER="$(env_value VORELIS_DB_USER)"; DB_USER="${DB_USER:-vorelis}"
DB_PASS="$(env_value VORELIS_DB_PASSWORD)"
[ -n "$DB_PASS" ] || fail "VORELIS_DB_PASSWORD が空"
BUCKET="$(env_value VORELIS_S3_BUCKET)"; BUCKET="${BUCKET:-vorelis}"

# 自動録音を有効にして起動する（スクリプトから /record start は打てないため）。
export VORELIS_AUTO_START="${VORELIS_AUTO_START:-true}"

if [ "$CONFIRMED" -ne 1 ]; then
  cat <<TXT
このスクリプトは実際の Discord に接続します。

  Guild:   $GUILD
  Voice:   $CHANNEL

開始後、$SPEAK_TIMEOUT 秒以内に対象 VC に参加して話してください
（自動録音は参加から約 10 秒で始まります）。

続行するには Enter、中止するには Ctrl-C。
TXT
  read -r _
fi

log "a. スタックを起動（build 込み）"
dc --profile bot up -d --build || fail "compose up に失敗"
LS_IMAGE="$(docker inspect -f '{{.Config.Image}}' "$(dc ps -q localstack)")"

log "b. bot が VC に接続して録音を始めるのを待つ（最大 ${SPEAK_TIMEOUT}s）"
deadline=$((SECONDS + SPEAK_TIMEOUT))
while [ "$SECONDS" -lt "$deadline" ]; do
  session="$(sql "SELECT id FROM recording_sessions WHERE status IN ('CONNECTING','RECORDING') ORDER BY created_at DESC LIMIT 1" | tr -d '[:space:]')"
  [ -n "$session" ] && break
  sleep 3
done
[ -n "${session:-}" ] || { dc logs --tail 40 bot >&2 || true; fail "録音セッションが始まらない（VC に誰かいますか？ 権限は？）"; }
ok "セッション $session"

log "c. 音声セグメントが保存されるのを待つ（最大 ${SPEAK_TIMEOUT}s）"
deadline=$((SECONDS + SPEAK_TIMEOUT))
segments=0
while [ "$SECONDS" -lt "$deadline" ]; do
  segments="$(sql "SELECT COUNT(*) FROM recording_segments WHERE session_id=UNHEX(REPLACE('$session','-',''))" | tr -d '[:space:]')"
  [ "$segments" -ge 1 ] && break
  sleep 5
done
[ "$segments" -ge 1 ] || { dc logs --tail 40 bot >&2 || true; fail "セグメントが 1 つも保存されない（発話・同意・アップロードを確認）"; }
ok "セグメント $segments 件（S3 へ転送済み）"

log "d. bot を停止して確定処理を走らせる"
dc stop -t 90 bot >/dev/null || fail "bot の停止に失敗"

log "e. ミックス完了を待つ（最大 ${PROCESS_TIMEOUT}s）"
deadline=$((SECONDS + PROCESS_TIMEOUT))
status=""
while [ "$SECONDS" -lt "$deadline" ]; do
  status="$(sql "SELECT status FROM recording_sessions WHERE id=UNHEX(REPLACE('$session','-',''))" | tr -d '[:space:]')"
  [ "$status" = COMPLETED ] && break
  [ "$status" = FAILED ] && { dc logs --tail 40 worker >&2 || true; fail "セッションが FAILED になった"; }
  sleep 5
done
[ "$status" = COMPLETED ] || { dc logs --tail 40 worker >&2 || true; fail "COMPLETED にならない (status=$status)"; }
ok "セッション COMPLETED"

log "f. エクスポートの確認"
export_key="$(sql "SELECT object_key FROM recording_exports WHERE session_id=UNHEX(REPLACE('$session','-','')) AND track_id IS NULL ORDER BY created_at DESC LIMIT 1" | tr -d '[:space:]')"
[ -n "$export_key" ] || fail "recording_exports に mixed.ogg が無い"
ok "export: $export_key"

log "g. S3 から取得して ffprobe で確認"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
docker run --rm -v "$OUT:/out" --entrypoint /bin/sh "$LS_IMAGE" -c \
  "awslocal s3 cp 's3://$BUCKET/$export_key' /out/mixed.ogg" >/dev/null || fail "S3 からの取得に失敗"
[ -s "$OUT/mixed.ogg" ] || fail "取得したファイルが空"
cp_to_worker() { docker cp "$OUT/mixed.ogg" "$(dc ps -q worker):/tmp/vorelis-check.ogg"; }
cp_to_worker
probe="$(dc exec -T worker ffprobe -v error -select_streams a:0 -show_entries format=duration,size -show_entries stream=codec_name -of default=noprint_wrappers=1 /tmp/vorelis-check.ogg)"
echo "$probe"
dc exec -T worker rm -f /tmp/vorelis-check.ogg >/dev/null 2>&1 || true
echo "$probe" | grep -q 'codec_name=opus' || fail "codec が opus ではない"
duration="$(echo "$probe" | grep '^duration=' | cut -d= -f2)"
awk -v d="$duration" 'BEGIN { exit (d > 0.2 ? 0 : 1) }' || fail "録音時間が短すぎる: $duration"
ok "Ogg Opus / duration=${duration}s"

log "h. 任意機能の状態"
stt="$(sql "SELECT COUNT(*) FROM transcripts WHERE session_id=UNHEX(REPLACE('$session','-',''))" | tr -d '[:space:]')"
sum="$(sql "SELECT COUNT(*) FROM summaries s JOIN transcripts t ON t.id = s.transcript_id WHERE t.session_id=UNHEX(REPLACE('$session','-',''))" | tr -d '[:space:]')"
gaps="$(sql "SELECT COUNT(*) FROM recording_gaps WHERE session_id=UNHEX(REPLACE('$session','-',''))" | tr -d '[:space:]')"
echo "  transcripts=$stt summaries=$sum gaps=$gaps（0 は無効または未処理）"

echo
echo "実環境の検証に成功しました。"
echo "  session: $session"
echo "  export:  $export_key (${duration}s)"
echo
echo "後片付け: docker compose -p $PROJECT --env-file $ENV_FILE down -v"
