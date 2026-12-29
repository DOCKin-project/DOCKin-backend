#!/usr/bin/env bash
# 테스트보다 먼저, 몇 초 안에 실패할 수 있는 검사 (#250).
set -euo pipefail
cd "$(dirname "$0")/../.."

echo "== Flyway 버전 중복 (#138)"
dup=$(ls src/main/resources/db/migration | sed -nE 's/^(V[0-9]+)__.*/\1/p' | sort | uniq -d)
[ -z "$dup" ] || { echo "겹치는 마이그레이션 버전: $dup"; exit 1; }

echo "== 셸 스크립트 문법"
for f in scripts/deploy/*.sh scripts/ci/*.sh scripts/backup/*.sh; do bash -n "$f"; done

echo "== 스크립트의 컨테이너 이름 (#269)"
# 없는 이름을 docker inspect 하면 "안 떠 있다"로 읽혀 가드가 조용히 통과한다.
for name in $(grep -rhoE '(APP|DB)_CONTAINER=(\$\{[A-Z_]+:-)?[A-Za-z0-9_-]+' scripts --include='*.sh' | sed 's/.*:-//; s/.*=//' | sort -u); do
  grep -qE "container_name: $name[[:space:]]*$" compose.yaml || { echo "compose.yaml에 없는 컨테이너 이름: $name"; exit 1; }
done

echo "== compose 설정"
made_env=
if [ ! -f .env ]; then cp .env.example .env; made_env=1; fi
trap '[ -z "$made_env" ] || rm -f .env' EXIT
docker compose -f compose.yaml config -q
docker compose -f compose.yaml -f compose.rerank.yaml config -q

echo "== nginx 설정"
# 워크스페이스는 Jenkins 컨테이너 안이라 호스트 데몬에 마운트할 수 없다. 파일을 복사해 넣는다.
cid=$(docker create --add-host dockin-app:127.0.0.1 nginx:latest nginx -t)
trap 'docker rm -f "$cid" >/dev/null; [ -z "$made_env" ] || rm -f .env' EXIT
docker cp nginx/nginx.conf "$cid:/etc/nginx/nginx.conf"
docker cp nginx/conf.d/. "$cid:/etc/nginx/conf.d"
docker start -a "$cid"

echo "== 백업 검사·cron (#272)"
bash scripts/ci/backup-test.sh
