#!/usr/bin/env bash
# Jenkins에서 운영 호스트로 배포 파일을 보내고 deploy.sh를 부른다. 값은 Jenkins credentials에서 온다.
#   bash scripts/ci/remote-deploy.sh <태그>
set -euo pipefail
TAG=$1
[[ "$TAG" =~ ^[0-9a-zA-Z._-]+$ ]] || { echo "태그 형식이 아니다: $TAG"; exit 1; }
: "${EC2_HOST:?}" "${EC2_USERNAME:?}" "${EC2_SSH_KEY_B64:?}" "${DOCKER_USER:?}"
[ -n "${EC2_HOST_KEY:-}" ] || { echo "EC2_HOST_KEY가 없다 — 처음 본 호스트 키를 믿지 않는다"; exit 1; }
DEPLOY_DIR=${DEPLOY_DIR:-/home/ubuntu/DOCKin-spring}

ssh_dir=$(mktemp -d)
trap 'rm -rf "$ssh_dir"' EXIT
printf '%s' "$EC2_SSH_KEY_B64" | base64 -d > "$ssh_dir/key"
chmod 600 "$ssh_dir/key"
printf '%s\n' "$EC2_HOST_KEY" > "$ssh_dir/known_hosts"
remote() { ssh -i "$ssh_dir/key" -o "UserKnownHostsFile=$ssh_dir/known_hosts" "$EC2_USERNAME@$EC2_HOST" "$@"; }

# .env는 보내지 않는다 — 비밀값은 호스트에만 있다.
tar -czf - compose.yaml compose.rerank.yaml nginx scripts/deploy/deploy.sh scripts/backup \
  | remote "mkdir -p '$DEPLOY_DIR' && tar -xzf - -C '$DEPLOY_DIR'"
remote "cd '$DEPLOY_DIR' && DOCKIN_IMAGE='$DOCKER_USER/dockin-app' bash scripts/deploy/deploy.sh '$TAG'"
# 백업 상태는 배포할 때마다 보인다. cron이 안 깔린 호스트는 cron 쪽 검사도 돌지 않기 때문이다(#272).
# 백업 문제로 배포를 실패시키지는 않는다.
remote "cd '$DEPLOY_DIR' && { crontab -l 2>/dev/null | grep -q dockin-db-backup || echo '경고: 백업 cron이 없다 — bash scripts/backup/install-cron.sh'; bash scripts/backup/check-backup.sh || true; }"
