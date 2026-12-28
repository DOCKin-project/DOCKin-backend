#!/usr/bin/env bash
# main 빌드가 빨개지면 이슈를 열고, 다시 통과하면 닫는다 (P2-16-1).
#   GITHUB_TOKEN=… bash scripts/ci/notify-issue.sh success|failure <빌드 URL>
set -euo pipefail
[ -n "${GITHUB_TOKEN:-}" ] || { echo "GITHUB_TOKEN이 없어 이슈 알림을 건너뛴다"; exit 0; }
API=https://api.github.com/repos/DOCKin-project/DOCKin-backend
TITLE="CI 빨간불 — main"
api() { curl -fsS --retry 3 --retry-all-errors -H "Authorization: Bearer $GITHUB_TOKEN" -H 'Accept: application/vnd.github+json' "$@"; }

open=$(api --get "$API/issues" --data-urlencode 'labels=🚨 CI' -d state=open -d per_page=100 \
  | jq -r --arg t "$TITLE" 'map(select(.title == $t)) | .[0].number // empty')
body="main 빌드 결과: $1 — $2"

if [ "$1" = failure ]; then
  if [ -n "$open" ]; then
    api "$API/issues/$open/comments" -d "$(jq -n --arg b "$body" '{body:$b}')" >/dev/null
  else
    api "$API/issues" -d "$(jq -n --arg t "$TITLE" --arg b "$body" '{title:$t,body:$b,labels:["🚨 CI"]}')" >/dev/null
  fi
elif [ -n "$open" ]; then
  api "$API/issues/$open/comments" -d "$(jq -n --arg b "$body" '{body:$b}')" >/dev/null
  api -X PATCH "$API/issues/$open" -d '{"state":"closed"}' >/dev/null
fi
