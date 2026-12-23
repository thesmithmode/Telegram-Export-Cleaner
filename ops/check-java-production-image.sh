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
worker_mode=${2:-}
if [[ "$worker_mode" == with-worker ]]; then
  docker image inspect "ghcr.io/thesmithmode/telegram-export-python-worker:$tag" >/dev/null
elif [[ -n "$worker_mode" ]]; then
  exit 2
fi

# Compose uses fixed container and network names. Never run this against a live stack.
[[ -z "$(docker ps -aq --filter name=telegram-export-)" &&
   -z "$(docker network ls -q --filter name=traefik-proxy)" ]] || {
  echo "An existing TEC stack/network is present; refusing the smoke test." >&2
  exit 2
}

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
tmp=$(mktemp -d)
# The fixture is inaccessible outside its parent except through the bind mount.
mkdir -m 0777 "$tmp/dashboard" "$tmp/cache"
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
RECAP_STARS_CONFIG=
RECAP_OPENAI_API_KEY=
AI_MASTER_KEY=
AI_PREVIOUS_MASTER_KEY=
TELEGRAM_BOT_TOKEN=
TELEGRAM_BOT_USERNAME=TecSmokeBot
TELEGRAM_API_ID=12345
TELEGRAM_API_HASH=ci-hash
TELEGRAM_SESSION_STRING=ci-session
TELEGRAM_FALLBACK_API_ID=
TELEGRAM_FALLBACK_API_HASH=
TELEGRAM_FALLBACK_SESSION_STRING=
EOF
compose=(docker compose --project-name tec-ci-smoke --project-directory "$root"
         -f "$root/docker-compose.prod.yml" --env-file "$env_file")
if [[ "$worker_mode" == with-worker ]]; then
  override="$tmp/worker-smoke.yml"
  cat > "$override" <<'YAML'
services:
  python-worker:
    restart: "no"
    command:
      - python
      - -u
      - -c
      - |
        import redis
        from config import settings

        if (settings.TELEGRAM_API_ID, settings.TELEGRAM_API_HASH,
            settings.TELEGRAM_SESSION_STRING) != (12345, "ci-hash", "ci-session"):
            raise SystemExit("Synthetic Telegram secrets not received")
        if not settings.JAVA_API_KEY or not settings.REDIS_PASSWORD:
            raise SystemExit("Internal runtime secrets not received")
        if not redis.Redis(host=settings.REDIS_HOST, port=settings.REDIS_PORT,
                           password=settings.REDIS_PASSWORD).ping():
            raise SystemExit("Redis authentication failed")
        print("Production worker secret smoke passed.")
YAML
  compose+=(-f "$override")
fi
network_id=""
cleanup() {
  local result=$?
  trap - EXIT
  if ((result != 0)); then
    "${compose[@]}" logs --no-color --tail 100 java-bot redis python-worker || true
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

source "$root/ops/production-compose.sh"
if [[ "$worker_mode" == with-worker ]]; then
  "${compose[@]}" up -d --no-deps --no-start --pull never python-worker
  worker_id=$(docker inspect --format '{{.Id}}' telegram-export-worker)
  deployment_start_candidate_worker "$worker_id" "${compose[@]}"
  [[ "$(timeout 45s docker wait "$worker_id")" == 0 ]]
  docker logs "$worker_id" | grep -Fx "Production worker secret smoke passed."
fi

# Exercise the same stopped-Java compatibility check as rollback, including
# the real image's unzip implementation. Only modify the disposable CI fixture.
"${compose[@]}" stop java-bot
mkdir "$tmp/rollback"
docker cp telegram-export-java-bot:/data/stats/. "$tmp/rollback/"
db="$tmp/rollback/dashboard.db"
python3 - "$db" <<'PY'
import sqlite3, sys
with sqlite3.connect(sys.argv[1]) as db:
    if not db.execute("SELECT 1 FROM DATABASECHANGELOG WHERE ID='named-connections' AND AUTHOR='app'").fetchone():
        raise SystemExit("Missing named connections migration")
    db.execute("INSERT INTO recap_job_allocations(job_id,order_id,points,revoked) VALUES('hold','paid',2,1)")
    db.execute("""INSERT INTO recap_jobs(owner,order_id,id,export_id,question,bonus,ceiling,plan_id,bytes,
                   period,screen,schedule_revision,schedule_run)
                  VALUES(42,'daily','job','file',1,0,1,'free',1024,0,0,'revision',123)""")
PY
touch "$db.receipt-00000000-0000-0000-0000-000000000001"
REQUIRE_DASHBOARD_DB=1 deployment_check_java_compatibility "$db" "$image"
echo "Candidate image supports the migrated database and outstanding deliveries."
