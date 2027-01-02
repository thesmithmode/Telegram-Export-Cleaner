#!/usr/bin/env bash
# Sourced by the production workflow after it holds the deploy lock.
candidate_compose() {
  docker compose --project-directory "$DEPLOY_ROOT" \
    -f "$DEPLOY_CANDIDATE/docker-compose.prod.yml" --env-file "$DEPLOY_CANDIDATE/.env" "$@"
}

previous_compose() {
  docker compose --project-directory "$DEPLOY_ROOT" \
    -f "$DEPLOY_PREVIOUS/docker-compose.prod.yml" --env-file "$DEPLOY_PREVIOUS/.env" "$@"
}

# Java may have rewrapped the shared vault before the first health check.
# Compare the generated dotenv lines without evaluating or logging either key.
deployment_check_rollback_key() {
  local previous candidate
  if ! previous=$(grep '^AI_MASTER_KEY=' "$DEPLOY_PREVIOUS/.env") ||
     ! candidate=$(grep '^AI_MASTER_KEY=' "$DEPLOY_CANDIDATE/.env") ||
     [[ "$previous" != "$candidate" ]]; then
    echo "FAIL: cannot prove vault key compatibility; manual recovery required" >&2
    return 1
  fi
}

deployment_compose_version_supported() {
  local version=${1#v}
  local minimum=2.39.4
  # Ubuntu appends package metadata, e.g. +ds1-0ubuntu1~24.04.1.
  [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+([+][A-Za-z0-9.~-]+)?$ ]] &&
    [[ "$(printf '%s\n' "$minimum" "${version%%+*}" | sort -V | head -n 1)" == "$minimum" ]]
}

deployment_preflight() {
  local version
  local minimum=2.39.4
  chmod 700 "$DEPLOY_CANDIDATE" || return 1
  chmod 600 "$DEPLOY_CANDIDATE/.env" || return 1
  if ! version=$(docker compose version --short 2>/dev/null); then
    echo "FAIL: Docker Compose $minimum or newer is required" >&2
    return 1
  fi
  if ! deployment_compose_version_supported "$version"; then
    echo "FAIL: Docker Compose $minimum or newer is required" >&2
    return 1
  fi

  DEPLOY_PREVIOUS=$DEPLOY_ROOT
  if [[ -L "$DEPLOY_ROOT/.production-current" ]]; then
    if ! DEPLOY_PREVIOUS=$(cd "$DEPLOY_ROOT/.production-current" && pwd -P); then
      echo "FAIL: previous release pointer is invalid" >&2
      return 1
    fi
  fi
  if ! candidate_compose config --quiet >/dev/null 2>&1; then
    echo "FAIL: candidate Compose configuration did not validate" >&2
    return 1
  fi
}

previous_image_matches() {
  local service=$1 running_id=$2 image expected_id
  image=$(previous_compose config --format json 2>/dev/null |
    python3 -c 'import json, sys; print(json.load(sys.stdin)["services"][sys.argv[1]]["image"])' \
      "$service" 2>/dev/null) || return 1
  [[ -n "$image" && "$image" != *$'\n'* ]] || return 1
  expected_id=$(docker image inspect --format='{{.Id}}' "$image" 2>/dev/null) || return 1
  [[ -n "$running_id" && "$expected_id" == "$running_id" ]]
}

# Compose supplies environment-backed secrets at start, not at create.
deployment_start_candidate_worker() {
  local expected=$1
  shift
  [[ "$expected" =~ ^[0-9a-f]{64}$ ]] || return 1
  [[ "$(docker inspect --format '{{.Id}}' telegram-export-worker)" == "$expected" ]] || return 1
  "$@" start python-worker || return 1
  [[ "$(docker inspect --format '{{.Id}}' telegram-export-worker)" == "$expected" ]]
}

deployment_worker_never_started() {
  [[ ${1:-} == 'created 0001-01-01T00:00:00Z' ]]
}

deployment_promote() {
  # Rename a symlink atomically. The resolved Compose/env pair is never mixed
  # with files from another release, including if this process is interrupted.
  local pending
  pending=$(mktemp -d "$DEPLOY_ROOT/.production-promote.XXXXXX") || return 1
  if ! ln -s "$DEPLOY_CANDIDATE" "$pending/current" ||
     ! mv -Tf "$pending/current" "$DEPLOY_ROOT/.production-current"; then
    rm -f -- "$pending/current"
    rmdir -- "$pending"
    return 1
  fi
  rmdir -- "$pending" || true
}

# Invoked on the Actions runner under the production concurrency lock.
deployment_require_head() {
  local expected=$1 remote
  remote=$(git ls-remote --exit-code origin refs/heads/main) || return 1
  if [[ ! "$expected" =~ ^[0-9a-f]{40}$ || "${remote%%[[:space:]]*}" != "$expected" ]]; then
    echo "Refusing to release a superseded main revision" >&2
    return 1
  fi
}

# A redirect on port 80 only checks the global HTTP -> HTTPS rule.
deployment_check_dashboard() (
  local domain=$1 body status
  body=$(mktemp) || return 1
  trap 'rm -f -- "$body"' EXIT
  for attempt in {1..10}; do
    if status=$(curl --silent --show-error --noproxy '*' --connect-timeout 3 --max-time 6 \
        --resolve "$domain:443:127.0.0.1" -o "$body" -w '%{http_code}' \
        "https://$domain/dashboard/login") &&
        [[ "$status" == 200 ]] && grep -Fq 'class="login-form__title">Telegram Export Cleaner</h1>' "$body"; then
      return 0
    fi
    sleep 3
  done
  return 1
)

# Check the actual bind mounts, including stopped containers. No previous
# containers is the first-install case. Docker errors must not look like it.
deployment_check_data_mounts() {
  local base=$1 containers
  containers=$(docker ps -a --format '{{.Names}}') || return 1
  deployment_check_data_mounts_inventory "$base" "$containers"
}

deployment_check_data_mounts_inventory() {
  local base=$1 containers=$2 name directory destination source
  # Only an actual first install may start with a missing ledger.
  if grep -Fxq telegram-export-java-bot <<< "$containers"; then
    local previous_path
    previous_path=$(docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' telegram-export-java-bot |
      sed -n 's/^DASHBOARD_DB_PATH=//p') || return 1
    if [[ "$previous_path" != /data/stats/dashboard.db ]]; then
      echo "FAIL: migrate the existing dashboard path before deployment" >&2
      return 1
    fi
    export REQUIRE_DASHBOARD_DB=1
  elif [[ -e "$base/dashboard/dashboard.db" || -L "$base/dashboard/dashboard.db" ||
          -e "$base/dashboard/dashboard.db-wal" || -e "$base/dashboard/dashboard.db-shm" ||
          -e "$base/dashboard/dashboard.db-journal" || -L "${DEPLOY_ROOT:-.}/.production-current" ||
          -d "$base/dashboard/checkpoints" || -d "$base/dashboard/finance" ]] ||
       compgen -G "$base/dashboard/dashboard.db.receipt-*" >/dev/null ||
       compgen -G "$base/backups/dashboard-*.db.gz" >/dev/null; then
    export REQUIRE_DASHBOARD_DB=1
  else
    export REQUIRE_DASHBOARD_DB="${REQUIRE_DASHBOARD_DB:-0}"
  fi
  deployment_check_data_mount_bindings "$base" "$containers"
}

deployment_check_data_mount_bindings() {
  local base=$1 containers=$2 name directory destination source
  while read -r name directory destination; do
    if ! grep -Fxq "$name" <<< "$containers"; then
      continue
    fi
    source=$(docker inspect --format \
      "{{range .Mounts}}{{if and (eq .Destination \"$destination\") (eq .Type \"bind\")}}{{.Source}}{{end}}{{end}}" \
      "$name") || return 1
    if [[ -z "$source" || ! "$source" -ef "$base/$directory" ]]; then
      echo "FAIL: HOST_DATA_PATH does not match the previous $name data mount" >&2
      return 1
    fi
  done <<'MOUNTS'
telegram-export-java-bot dashboard /data/stats
telegram-export-worker cache /data/cache
MOUNTS
}

# Inspect live state (including WAL) and the actual image. Additive columns
# alone don't prevent rollback, but a legacy bot must not resume work it
# cannot interpret. Only fixed capability names leave the database check.
deployment_check_java_compatibility() {
  local db=$1 image=$2 state
  if [[ ! -f "$db" ]]; then
    [[ "${REQUIRE_DASHBOARD_DB:-0}" != 1 ]] && return 0
    echo "FAIL: dashboard database is missing; refusing image start" >&2
    return 1
  fi
  if ! state=$(python3 - "$db" <<'PYCODE'
import pathlib, sqlite3, sys
try:
    path = pathlib.Path(sys.argv[1]).resolve()
    uri = path.as_uri() + "?mode=ro"
    with sqlite3.connect(uri, uri=True, timeout=5) as db:
        db.execute("BEGIN")
        if db.execute("SELECT 1 FROM DATABASECHANGELOG WHERE ID='named-connections' AND AUTHOR='app'").fetchone():
            print("ai-analysis.sql:named-connections")
        if any(c[1] == "god_mode" for c in db.execute("PRAGMA table_info(export_premium)")):
            if db.execute("SELECT 1 FROM export_premium WHERE god_mode=0 AND history_access=0 LIMIT 1").fetchone():
                print("god-mode.sql:god-mode-from-lifetime-premium")
        if any(c[1] == "restore_run_at" for c in db.execute("PRAGMA table_info(chat_subscriptions)")):
            if db.execute("SELECT 1 FROM chat_subscriptions WHERE restore_run_at IS NOT NULL AND status IS NOT 'ARCHIVED' LIMIT 1").fetchone():
                print("subscription-restore-run-at")
        if any(c[1] == "dispatch_revoked" for c in db.execute("PRAGMA table_info(chat_subscriptions)")):
            if db.execute("SELECT 1 FROM chat_subscriptions WHERE dispatch_revoked<>0 AND status IS NOT 'ARCHIVED' LIMIT 1").fetchone():
                print("subscription-resume-revokes-dispatch")
        if any(c[1] == "revoked" for c in db.execute("PRAGMA table_info(recap_job_allocations)")):
            if db.execute("SELECT 1 FROM recap_job_allocations WHERE revoked>0 LIMIT 1").fetchone():
                print("recap-recurring.sql:recap-revoked-holds")
        if any(c[1] == "schedule_revision" for c in db.execute("PRAGMA table_info(recap_jobs)")):
            if db.execute("SELECT 1 FROM recap_jobs WHERE stage='queued' AND schedule_revision IS NOT NULL LIMIT 1").fetchone():
                print("recap-quota.sql:recap-job-schedule")
    if any(p.name.startswith(path.name + ".receipt-") and not p.name.endswith(".tmp")
           for p in path.parent.iterdir()):
        print("ReceiptFallback.class")
except (OSError, sqlite3.Error, ValueError):
    sys.exit(1)
PYCODE
  ); then
    echo "FAIL: cannot verify dashboard migration state; refusing image start" >&2
    return 1
  fi
  if [[ -n "$state" ]] && ! docker run --rm --pull=never --network none --read-only \
      --entrypoint sh "$image" -ec '
        for capability in $1; do
          if [ "$capability" = ReceiptFallback.class ]; then
            unzip -l /app/app.jar | grep -Fq "BOOT-INF/classes/com/tcleaner/ai/$capability"
          elif [ "$capability" = subscription-resume-revokes-dispatch ] || [ "$capability" = subscription-restore-run-at ]; then
            unzip -p /app/app.jar BOOT-INF/classes/db/changelog/db.changelog-root.yaml |
              grep -Eq "^[[:space:]]*id:[[:space:]]*$capability$"
          else
            unzip -p /app/app.jar "BOOT-INF/classes/db/changelog/${capability%:*}" |
              grep -Fxq -- "--changeset app:${capability#*:}"
          fi
        done
      ' sh "$state"; then
    echo "FAIL: image cannot safely resume the dashboard state; refusing image start" >&2
    return 1
  fi
}

deployment_cache_idle() {
  local inventory
  inventory=$(docker ps -a --format '{{.Names}}') || return 1
  [[ $'\n'"$inventory"$'\n' != *$'\ntelegram-export-cache-migration\n'* ]]
}

deployment_cache_budget() {
  local available=$1 ttl=$2 java=$3 elapsed=${4:-0}
  [[ $ttl =~ ^[0-9]{1,5}$ && ${CACHE_MIGRATION_SECONDS:-} =~ ^[1-9][0-9]{0,2}$ &&
     ${CACHE_RESTORE_SECONDS:-} =~ ^[1-9][0-9]{0,2}$ ]] || return 1
  if (( available > ttl )); then available=$ttl; fi
  # Health, rollback, stop/dispatch overhead and time for queued work.
  (( CACHE_MIGRATION_SECONDS <= 180 && elapsed >= 0 && elapsed < CACHE_MIGRATION_SECONDS &&
     available >= java + 600 + 300 + 60 + 60 + CACHE_RESTORE_SECONDS + CACHE_MIGRATION_SECONDS - elapsed ))
}
