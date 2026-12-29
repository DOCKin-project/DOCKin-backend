#!/usr/bin/env bash
#
# 최근에 성공한 백업이 있는가. 없으면 0이 아닌 코드로 끝나고, ALERT_WEBHOOK_URL이 있으면 알린다.
# (docs/OPERATIONS-BACKUP.md, #272)
#
#   bash scripts/backup/check-backup.sh
#
# [FAIL 줄이 아니라 성공의 부재를 본다]
#   cron이 안 깔렸거나, 지워졌거나, 호스트가 02:00에 꺼져 있었으면 FAIL 줄도 안 남는다.
#
# 알림은 {"text": "..."} JSON POST다(Slack 호환). Discord는 URL 끝에 /slack을 붙인다.
#
set -euo pipefail

cd "$(dirname "$0")/../.."

BACKUP_DIR=${BACKUP_DIR:-backups/db}
LOG="$BACKUP_DIR/backup.log"
MAX_AGE_HOURS=${MAX_AGE_HOURS:-26}   # 하루 한 번 + 여유 2시간
# .env는 source하지 않고 필요한 한 줄만 읽는다
if [[ -z "${ALERT_WEBHOOK_URL:-}" && -f .env ]]; then
    ALERT_WEBHOOK_URL=$(grep -E '^ALERT_WEBHOOK_URL=' .env | tail -1 | cut -d= -f2- || true)
fi

fail() {
    echo "백업 검사 실패: $*" >&2
    if [[ -n "${ALERT_WEBHOOK_URL:-}" ]]; then
        curl -fsS -m 10 -H 'Content-Type: application/json' \
            -d "{\"text\":\"[DOCKin $(hostname)] 백업 검사 실패: $*\"}" "$ALERT_WEBHOOK_URL" >/dev/null \
            || echo "알림 전송 실패" >&2
    fi
    exit 1
}

last=$( { grep -E '^[0-9T:-]+ OK ' "$LOG" 2>/dev/null || true; } | tail -1)
[[ -n "$last" ]] || fail "성공한 백업 기록이 없다 ($LOG)"

age=$(( ($(date +%s) - $(date -d "${last%% *}" +%s)) / 3600 ))
(( age < MAX_AGE_HOURS )) || fail "마지막 성공이 ${age}시간 전이다 (기준 ${MAX_AGE_HOURS}시간)"

[[ "$last" != *"s3=없음"* ]] || echo "경고: 오프사이트 복사가 없다 — 덤프가 DB와 같은 디스크에만 있다 (S3_BACKUP_URI)" >&2
echo "백업 정상: ${age}시간 전"
