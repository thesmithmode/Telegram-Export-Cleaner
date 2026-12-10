#!/usr/bin/env bash
# Start the exact candidate with production Compose and synthetic CI-only data.
set -euo pipefail

[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_ENVIRONMENT:-}" == github-hosted &&
   -z "${DOCKER_HOST:-}" && -z "${DOCKER_CONTEXT:-}" ]] || {
  echo "This smoke test requires an isolated GitHub-hosted Docker runner." >&2
  exit 2
}

tag=${1:?pass the locally built Java image tag}
[[ "$tag" =~ ^[a-zA-Z0-9._-]+$ ]] || exit 2
image="ghcr.io/thesmithmode/telegram-export-cleaner:$tag"
docker image inspect "$image" >/dev/null

# Compose uses fixed container and network names. Never run this against a live stack.
[[ -z "$(docker ps -aq --filter name=telegram-export-)" &&
   -z "$(docker network ls -q --filter name=traefik-proxy)" ]] || {
  echo "An existing TEC stack/network is present; refusing the smoke test." >&2
  exit 2
}

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
tmp=$(mktemp -d)
# The fixture is inaccessible outside its parent except through the bind mount.
mkdir -m 0777 "$tmp/dashboard"
env_file="$tmp/smoke.env"
cat > "$env_file" <<EOF
IMAGE_TAG=$tag
HOST_DATA_PATH=$tmp
JAVA_API_KEY=$(openssl rand -hex 32)
REDIS_PASSWORD=$(openssl rand -hex 24)
TRAEFIK_DASHBOARD_DOMAIN=tec-smoke.invalid
TRAEFIK_ACME_EMAIL=smoke@example.invalid
DASHBOARD_ENABLE_BOOTSTRAP=false
DASHBOARD_ADMIN_TG_ID=1
AI_ANALYSIS_ENABLED=false
AI_MASTER_KEY=
AI_PREVIOUS_MASTER_KEY=
TELEGRAM_BOT_TOKEN=
TELEGRAM_BOT_USERNAME=TecSmokeBot
TELEGRAM_API_ID=
TELEGRAM_API_HASH=
TELEGRAM_SESSION_STRING=
EOF
compose=(docker compose --project-name tec-ci-smoke --project-directory "$root"
         -f "$root/docker-compose.prod.yml" --env-file "$env_file")
network_id=""
cleanup() {
  local result=$?
  trap - EXIT
  if ((result != 0)); then
    "${compose[@]}" logs --no-color --tail 100 java-bot redis || true
  fi
  "${compose[@]}" down -v || true
  if [[ -n "$network_id" ]]; then docker network rm "$network_id" >/dev/null || true; fi
  rm -rf -- "$tmp"
  exit "$result"
}
trap cleanup EXIT
network_id=$(docker network create traefik-proxy)

# Pull only the public Redis fixture, then prevent Compose pulling a different Java image.
docker pull redis:7-alpine
"${compose[@]}" up -d --wait --wait-timeout 240 --pull never redis java-bot
"${compose[@]}" exec -T java-bot wget -q -T 5 -O /dev/null http://localhost:8080/api/health
"${compose[@]}" exec -T java-bot sh -ec 'test -s /data/stats/dashboard.db'
echo "Production image started with Compose; Java health and migrated SQLite are ready."
