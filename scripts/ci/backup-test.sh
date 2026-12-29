#!/usr/bin/env bash
# 백업 최신성 검사(check-backup.sh)와 cron 설치(install-cron.sh)의 시험. 도커 없이 몇 초 (#272).
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# 저장소를 흉내 낸 디렉터리 — 실제 .env·backups/를 건드리지 않는다
mkdir -p "$tmp/repo/scripts" "$tmp/bin"
cp -r scripts/backup "$tmp/repo/scripts/"
chmod -R a-x "$tmp/repo/scripts" 2>/dev/null || true
chmod a+X "$tmp/repo/scripts" "$tmp/repo/scripts/backup"

# 가짜 crontab·curl
cat > "$tmp/bin/crontab" <<'EOF'
#!/bin/sh
case "$1" in
  -l) cat "$CRONTAB_FILE" 2>/dev/null ;;
  -)  cat > "$CRONTAB_FILE.new" && mv "$CRONTAB_FILE.new" "$CRONTAB_FILE" ;;   # 진짜 crontab처럼 다 읽고 바꾼다
esac
EOF
cat > "$tmp/bin/curl" <<'EOF'
#!/bin/sh
printf '%s\n' "$*" >> "$CURL_LOG"
EOF
chmod +x "$tmp/bin/crontab" "$tmp/bin/curl"
export PATH="$tmp/bin:$PATH" CRONTAB_FILE="$tmp/crontab" CURL_LOG="$tmp/curl.log"
unset ALERT_WEBHOOK_URL S3_BACKUP_URI BACKUP_DIR MAX_AGE_HOURS || true

LOG="$tmp/repo/backups/db/backup.log"
at() { date -d "@$(($(date +%s) - $1 * 3600))" +%FT%T; }   # $1시간 전
line() { mkdir -p "$(dirname "$LOG")"; printf '%s %s\n' "$(at "$1")" "$2" >> "$LOG"; }
reset() { rm -rf "$tmp/repo/backups" "$CURL_LOG" "$tmp/repo/.env"; }
failed=0
expect() { # 설명, 기대 종료코드, 출력에 있어야 할 말
  local out code=0
  out=$(bash "$tmp/repo/scripts/backup/check-backup.sh" 2>&1) || code=$?
  if [ "$code" = "$2" ] && grep -q "$3" <<< "$out"; then echo "  ok   $1"; else echo "  FAIL $1 (exit=$code) $out"; failed=1; fi
}
OK_S3="OK backups/db/x.dump bytes=1 s3=s3://b/db"

echo "== check-backup.sh"
reset; expect "기록이 없으면 실패" 1 "기록이 없다"
reset; line 1 "FAIL pg_dump 실패"; expect "FAIL만 있으면 실패" 1 "기록이 없다"
reset; line 25 "$OK_S3"; expect "25시간 전 성공은 통과" 0 "정상"
reset; line 27 "$OK_S3"; expect "27시간 전 성공은 실패" 1 "27시간"
reset; line 30 "$OK_S3"; line 6 "FAIL S3 복사 실패"; expect "그 뒤의 FAIL은 성공으로 치지 않는다" 1 "30시간"
reset; line 1 "OK backups/db/x.dump bytes=1 s3=없음"; expect "오프사이트 없는 성공은 경고" 0 "같은 디스크"
reset; line 27 "$OK_S3"; printf 'ALERT_WEBHOOK_URL=http://hook.invalid/x\n' > "$tmp/repo/.env"
expect ".env의 웹훅으로 알린다" 1 "27시간"
if grep -q 'http://hook.invalid/x' "$CURL_LOG" 2>/dev/null; then echo "  ok   웹훅 호출됨"; else echo "  FAIL 웹훅이 안 불렸다"; failed=1; fi
reset; line 1 "$OK_S3"; printf 'ALERT_WEBHOOK_URL=http://hook.invalid/x\n' > "$tmp/repo/.env"
expect "정상이면 통과" 0 "정상"
if [ ! -f "$CURL_LOG" ]; then echo "  ok   정상이면 알리지 않는다"; else echo "  FAIL 정상인데 알렸다"; failed=1; fi

echo "== install-cron.sh"
printf '0 0 * * * other-job\n' > "$CRONTAB_FILE"
bash "$tmp/repo/scripts/backup/install-cron.sh" >/dev/null
bash "$tmp/repo/scripts/backup/install-cron.sh" >/dev/null
count() { grep -c -- "$1" "$CRONTAB_FILE" || true; }
check() { if [ "$2" = "$3" ]; then echo "  ok   $1"; else echo "  FAIL $1 ($2 != $3)"; failed=1; fi; }
check "두 번 설치해도 백업 한 줄" "$(count 'db-backup.sh')" 1
check "두 번 설치해도 검사 한 줄" "$(count 'check-backup.sh')" 1
check "남의 항목은 남는다" "$(count other-job)" 1
# git에 실행 권한이 없으므로 cron이 ./x.sh 로 부르면 Permission denied다
check "스크립트를 bash로 부른다" "$(count '&& .*bash scripts/backup/')" 2

exit $failed
