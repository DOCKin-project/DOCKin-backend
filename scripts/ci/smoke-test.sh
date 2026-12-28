#!/usr/bin/env bash
# 빌드한 이미지를 빈 DB·Redis 옆에 prod 프로파일로 띄워 health가 UP인지 본다 (#250).
#   bash scripts/ci/smoke-test.sh <이미지>
set -euo pipefail
IMAGE=$1
NAME=smoke-${BUILD_TAG:-local}
NAME=$(printf '%s' "$NAME" | tr -c 'a-zA-Z0-9_.-' '-')

cleanup() {
  docker rm -f "$NAME-app" "$NAME-db" "$NAME-redis" >/dev/null 2>&1 || true
  docker network rm "$NAME" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker network create "$NAME" >/dev/null
# 아래 값은 이 일회용 컨테이너에서만 쓰는 가짜 값이다.
docker run -d --name "$NAME-db" --network "$NAME" --network-alias db \
  -e POSTGRES_USER=smoke -e POSTGRES_PASSWORD=smoke -e POSTGRES_DB=dockindb pgvector/pgvector:pg17 >/dev/null
docker run -d --name "$NAME-redis" --network "$NAME" --network-alias redis redis:7-alpine >/dev/null
for _ in $(seq 30); do
  docker exec "$NAME-db" pg_isready -h 127.0.0.1 -U smoke -d dockindb >/dev/null 2>&1 && break
  sleep 1
done

docker run -d --name "$NAME-app" --network "$NAME" \
  -e SPRING_PROFILES_ACTIVE=prod -e CORS_ALLOWED_ORIGINS=http://localhost \
  -e DB_HOST=db -e DB_USERNAME=smoke -e DB_PASSWORD=smoke -e REDIS_HOST=redis \
  -e JWT_SECRET=c21va2UtdGVzdC1vbmx5LXNtb2tlLXRlc3Qtb25seS1zbW9rZS10ZXN0LW9ubHk= \
  -e JWT_EXPIRATION=60000 -e JWT_REFRESH_EXPIRATION=60000 \
  -e AI_SERVER_URL=http://localhost:9999 \
  -e cloud.aws.credentials.access-key=smoke -e cloud.aws.credentials.secret-key=smoke \
  -e cloud.aws.region.static=ap-northeast-2 -e cloud.aws.s3.bucket=smoke \
  "$IMAGE" >/dev/null

for i in $(seq 60); do
  if docker exec "$NAME-app" wget -qO- http://localhost:8080/actuator/health 2>/dev/null | grep -q '"status":"UP"'; then
    echo "스모크 통과 ($((i * 2))초 안)"; exit 0
  fi
  [ "$(docker inspect -f '{{.State.Running}}' "$NAME-app")" = true ] || break
  sleep 2
done
echo "스모크 실패. 앱 로그 마지막 100줄:"
docker logs --tail 100 "$NAME-app"
exit 1
