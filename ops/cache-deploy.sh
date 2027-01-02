# Sourced by the locked deploy shell. No access to bot or Redis secrets in the image.
cache_now() {
  local uptime
  read -r uptime _ < /proc/uptime || return 1
  echo "${uptime%%.*}"
}

cache_time_left() {
  local now ttl
  ttl=$("$RELEASE_GUARD" --cache-ttl) || return 1
  now=$(cache_now) || return 1
  deployment_cache_budget "$((CACHE_END - now))" "$ttl" "$1" "$((now - ${CACHE_COPY_START:-now}))"
}

cache_refusal() {
  printf 'FAIL: cache preflight: %s\n' "$1" >&2
}

cache_calibrate() {
  local run elapsed restore size actual
  local -a trials
  local sha image measurements="$CACHE_TRIALS"
  if [[ -z $measurements && -n ${DEPLOY_CANDIDATE:-} && -f $DEPLOY_CANDIDATE/.cache-trials ]]; then
    read -r sha image measurements < "$DEPLOY_CANDIDATE/.cache-trials" || return 1
    [[ $sha == "$CACHE_SHA" && $image == "$CACHE_IMAGE" ]] ||
      { cache_refusal "trial release mismatch"; return 1; }
  fi
  IFS=, read -ra trials <<< "$measurements"
  (( ${#trials[@]} >= 3 )) || { cache_refusal "CACHE_TRIALS requires at least three measurements"; return 1; }
  cache_measure_bytes || return 1
  actual=$CACHE_LIVE_BYTES
  CACHE_TRIAL_MAX_BYTES=0
  CACHE_MIGRATION_SECONDS=0
  CACHE_RESTORE_SECONDS=0
  for run in "${trials[@]}"; do
    [[ $run =~ ^([1-9][0-9]{0,2}):([1-9][0-9]{0,2}):([1-9][0-9]{0,6})$ ]] ||
      { cache_refusal "invalid CACHE_TRIALS format"; return 1; }
    elapsed=$(( (BASH_REMATCH[1] * 13 + 9) / 10 ))
    restore=$(( (BASH_REMATCH[2] * 13 + 9) / 10 ))
    size=$((BASH_REMATCH[3] * 1048576))
    (( size >= actual )) || { cache_refusal "trial smaller than database and WAL"; return 1; }
    if (( ! CACHE_TRIAL_MAX_BYTES || size < CACHE_TRIAL_MAX_BYTES )); then CACHE_TRIAL_MAX_BYTES=$size; fi
    if (( elapsed > CACHE_MIGRATION_SECONDS )); then CACHE_MIGRATION_SECONDS=$elapsed; fi
    if (( restore > CACHE_RESTORE_SECONDS )); then CACHE_RESTORE_SECONDS=$restore; fi
  done
  cache_time_left 180 || { cache_refusal "migration or recovery time budget"; return 1; }
}

cache_no_owners() {
  python3 - "$CACHE_VOLUME/messages.db" "${1:-}" <<'PY'
import sys
from pathlib import Path

def identity(path):
    stat = path.stat()
    return stat.st_dev, stat.st_ino

files = [Path(sys.argv[1] + suffix) for suffix in ("", "-wal", "-shm", "-journal")]
wanted = {identity(path) for path in files if path.exists()}
for directory in Path("/proc").glob("[0-9]*/fd"):
    if directory.parent.name == sys.argv[2]:
        continue
    try:
        for fd in directory.iterdir():
            try:
                if identity(fd) in wanted:
                    sys.exit("Cache still open")
            except FileNotFoundError:
                pass
    except FileNotFoundError:
        pass
PY
}

cache_image_schema() {
  docker run --rm -i --network none --read-only --no-healthcheck --user 999:999 \
    --entrypoint python "$1" -B - <<'PY'
import ast, hashlib, pathlib, sqlite3
worker = pathlib.Path("message_cache.py").read_text()
schema = pathlib.Path("cache_schema.py")
tree = ast.parse(schema.read_text() if schema.exists() else worker)
sql, = [v.value for v in ast.walk(tree) if isinstance(v, ast.Constant)
        and isinstance(v.value, str) and "CREATE TABLE IF NOT EXISTS messages (" in v.value]
db = sqlite3.connect(":memory:")
db.execute("PRAGMA auto_vacuum=INCREMENTAL")
db.executescript(sql)
assert db.execute("PRAGMA auto_vacuum").fetchone() == (2,)
assert "PRAGMA auto_vacuum=INCREMENTAL" in worker
print(hashlib.sha256(sql.encode()).hexdigest())
PY
}

cache_previous_compatible() {
  local schema
  schema=$(cache_image_schema "$PREV_WORKER_ID") || return 1
  [[ $schema == "$CACHE_SCHEMA" ]] || return 1
  if [[ ${1:-} == installed ]]; then
    cache_no_owners || return 1
    docker run --rm --network none --read-only --no-healthcheck --user 999:999 \
      --mount "type=bind,src=$CACHE_VOLUME,dst=/data/cache" \
      --entrypoint python "$PREV_WORKER_ID" -B -c '
import pathlib, sqlite3
path = pathlib.Path("/data/cache/messages.db")
files = [pathlib.Path(str(path)+suffix) for suffix in ("", "-wal", "-shm", "-journal")]
assert all(not p.is_symlink() for p in files)
assert not files[3].exists()
db = sqlite3.connect(path.as_uri()+"?mode=rw", uri=True, timeout=0)
try:
    db.execute("PRAGMA trusted_schema=OFF")
    assert db.execute("PRAGMA auto_vacuum").fetchone() in [(0,), (2,)]
    assert db.execute("PRAGMA quick_check").fetchall() == [("ok",)]
    db.execute("SELECT data, format_version FROM messages LIMIT 1").fetchone()
    busy, _, _ = db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
    assert busy == 0
finally:
    db.close()
assert not any(p.exists() for p in files[1:])
'
  fi
}

cache_prepare() {
  local image config
  CACHE_VOLUME="$HOST_DATA_PATH/cache"
  [[ -d $CACHE_VOLUME && $(realpath "$CACHE_VOLUME") == "$CACHE_VOLUME" ]] ||
    { cache_refusal "cache path"; return 1; }
  exec 8>"${BACKUP_LOCKFILE:-/var/run/telegram-cleaner-backup.lock}" ||
    { cache_refusal "cannot open backup lock"; return 1; }
  flock -n 8 || { cache_refusal "backup lock busy"; return 1; }
  config=$(candidate_compose config --format json | python3 -c '
import json, sys
worker=json.load(sys.stdin)["services"]["python-worker"]
env=worker["environment"]
assert env["CACHE_DB_PATH"] == "/data/cache/messages.db"
volume, = [v for v in worker["volumes"] if v["target"] == "/data/cache"]
assert volume["type"]=="bind" and volume["source"]==sys.argv[1]
print(worker["image"], int(env["EXPORT_MIN_FREE_DISK_MB"]))
' "$CACHE_VOLUME") || { cache_refusal "candidate compose configuration"; return 1; }
  read -r image CACHE_RESERVE <<< "$config"
  CACHE_IMAGE=$(docker image inspect --format '{{.Id}}' "$image") &&
    [[ $CACHE_IMAGE =~ ^sha256:[0-9a-f]{64}$ ]] || { cache_refusal "candidate worker image"; return 1; }
  CACHE_SCHEMA=$(cache_image_schema "$CACHE_IMAGE") &&
    [[ $CACHE_SCHEMA =~ ^[0-9a-f]{64}$ ]] || { cache_refusal "candidate worker schema"; return 1; }
  cache_container_flags
  CACHE_FRESH=()
  if [[ -z $PREV_WORKER_ID ]]; then
    CACHE_FRESH=(--fresh)
  else
    cache_previous_compatible || { cache_refusal "previous worker schema"; return 1; }
  fi
  local -a policy=()
  if [[ ${CACHE_POLICY:-keep} != migrate ]]; then policy=(-e CACHE_KEEP_LEGACY=1); fi
  CACHE_MODE=$(docker run "${CACHE_FLAGS[@]}" "${policy[@]}" --mount "type=bind,src=$CACHE_VOLUME,dst=/data/cache,readonly" \
    "$CACHE_IMAGE" -B cache_migration.py "$CACHE_SHA" preflight 30 --preflight "${CACHE_FRESH[@]}") ||
    { cache_refusal "read-only database check"; return 1; }
}

cache_set_deadline() {
  local remaining=$CACHE_JOB_LEFT
  # Count backup and pulls against the same SSH window. Reserve time for exit.
  if (( remaining > 1800 )); then remaining=1800; fi
  CACHE_END=$((CACHE_BEGIN + remaining - 30))
}

deployment_cache_preflight() {
  cache_prepare || return 1
  CACHE_FLAGS+=(--mount "type=bind,src=$CACHE_VOLUME,dst=/data/cache")
  CACHE_MIGRATION_SECONDS=30
  CACHE_RESTORE_SECONDS=60
  case $CACHE_MODE in
    fresh|incremental) CACHE_FLAGS+=(-e CACHE_CHECK_ONLY=1) ;;
    preserve)
      cache_set_deadline
      CACHE_MIGRATION_SECONDS=180
      cache_time_left 180 || { cache_refusal "cache validation time budget"; return 1; }
      CACHE_FLAGS+=(-e CACHE_KEEP_LEGACY=1 -e CACHE_CHECK_ONLY=1) ;;
    legacy|pending)
      [[ ${CACHE_POLICY:-keep} == migrate ]] || { cache_refusal "migration requires explicit release"; return 1; }
      if [[ $CACHE_MODE == pending ]]; then CACHE_START_BLOCKED=1; fi
      cache_set_deadline
      cache_calibrate || return 1
      CACHE_FLAGS+=(-e CACHE_APPROVAL=1 -e "CACHE_TRIAL_MAX_BYTES=$CACHE_TRIAL_MAX_BYTES" -e "CACHE_RESTORE_SECONDS=$CACHE_RESTORE_SECONDS") ;;
    *) cache_refusal "unknown database mode"; return 1 ;;
  esac
}

cache_authorize() {
  local line pid
  while IFS= read -r line; do
    printf '%s\n' "$line"
    if [[ $line == *'"step": "await_host"'* ]]; then
      if pid=$(docker inspect --format '{{.State.Pid}}' telegram-export-cache-migration) &&
         [[ $pid =~ ^[1-9][0-9]+$ ]] && cache_no_owners "$pid" && cache_time_left 0; then
        docker exec telegram-export-cache-migration touch /tmp/approved || return 1
      else
        echo "Cache switch withheld. Waiting for the offline command to exit."
        docker exec telegram-export-cache-migration touch /tmp/denied || return 1
      fi
    fi
  done
}

deployment_cache_migrate() {
  local status expected_image=${1:-$CACHE_IMAGE}
  status=$(docker inspect --format '{{.Image}} {{.State.Status}} {{.State.StartedAt}}' "$CANDIDATE_WORKER_ID") || return 1
  [[ $status == "$expected_image created 0001-01-01T00:00:00Z" ]] || return 1
  cache_no_owners || return 1
  if [[ $CACHE_MODE == legacy || $CACHE_MODE == pending || $CACHE_MODE == preserve ]]; then
    if ! cache_time_left 0; then
      if [[ $CACHE_MODE != pending ]] && deployment_cache_idle && cache_previous_compatible installed; then
        CACHE_START_BLOCKED=0
      fi
      return 1
    fi
    CACHE_COPY_START=$(cache_now) || return 1
  fi
  if docker run "${CACHE_FLAGS[@]}" "$CACHE_IMAGE" -B cache_migration.py \
      "$CACHE_SHA" "$CANDIDATE_WORKER_ID" "$CACHE_MIGRATION_SECONDS" "${CACHE_FRESH[@]}" | cache_authorize; then
    deployment_cache_idle || return 1
    return 0
  fi
  deployment_cache_idle || return 1
  cache_no_owners || return 1
  if docker run "${CACHE_FLAGS[@]}" "$CACHE_IMAGE" -B cache_migration.py \
      "$CACHE_SHA" "$CANDIDATE_WORKER_ID" "$CACHE_RESTORE_SECONDS" --confirm-previous; then
    CACHE_START_BLOCKED=0
  fi
  return 1
}

# Preserve the promoted images across SSH loss while the new worker is offline.
# A container ID is immutable. A started or replaced worker invalidates this handoff.
cache_stage_checkpoint() {
  local java worker pending
  java=$(docker inspect --format '{{.Id}}' telegram-export-java-bot) || return 1
  worker=$(docker inspect --format '{{.Id}} {{.Image}} {{.State.Status}} {{.State.StartedAt}}' telegram-export-worker) || return 1
  [[ $java =~ ^[0-9a-f]{64}$ && $worker == "$CANDIDATE_WORKER_ID $CACHE_IMAGE created 0001-01-01T00:00:00Z" ]] || return 1
  pending=$(mktemp "$DEPLOY_ROOT/.cache-cutover.XXXXXX") || return 1
  printf '%s\n' "${DEPLOY_CANDIDATE##*/}" "$java" "$worker" "$PREV_JAVA_ID" "$PREV_WORKER_ID" > "$pending" || return 1
  mv -Tf "$pending" "$DEPLOY_ROOT/.cache-cutover"
}

cache_recover_checkpoint() {
  local java worker release
  local -a saved
  mapfile -t saved < "$DEPLOY_ROOT/.cache-cutover" || return 1
  [[ ${#saved[@]} == 5 && ${saved[0]} =~ ^\.deploy-[0-9]+-[0-9]+$ ]] || return 1
  release="$DEPLOY_ROOT/${saved[0]}"
  [[ -d $release && ! $release -ef "$DEPLOY_PREVIOUS" ]] || return 1
  # The interrupted Java may already have rewrapped the vault.
  DEPLOY_PREVIOUS="$release" deployment_check_rollback_key || return 1
  java=$(docker inspect --format '{{.Id}}' telegram-export-java-bot) || return 1
  worker=$(docker inspect --format '{{.Id}} {{.Image}} {{.State.Status}} {{.State.StartedAt}}' telegram-export-worker) || return 1
  [[ $java == "${saved[1]}" && $worker == "${saved[2]}" &&
     $worker =~ ^([0-9a-f]{64})\ sha256:[0-9a-f]{64}\ created\ 0001-01-01T00:00:00Z$ ]] || return 1
  read -r CACHE_RECOVERY_WORKER CACHE_RECOVERY_IMAGE _ <<< "$worker"
  PREV_JAVA_ID=${saved[3]}
  PREV_WORKER_ID=${saved[4]}
  if [[ -z $PREV_JAVA_ID && -z $PREV_WORKER_ID ]]; then
    [[ ! -L "$DEPLOY_ROOT/.production-current" ]] || return 1
  else
    previous_image_matches java-bot "$PREV_JAVA_ID" &&
      previous_image_matches python-worker "$PREV_WORKER_ID" || return 1
  fi
  CACHE_START_BLOCKED=1
}

# Resolve the interrupted cutover while its exact containers are still present.
# A later Compose/health failure can then safely use the normal rollback path.
cache_finish_interrupted() {
  [[ -n ${CACHE_RECOVERY_WORKER:-} ]] || return 0
  CANDIDATE_WORKER_ID="$CACHE_RECOVERY_WORKER" deployment_cache_migrate "$CACHE_RECOVERY_IMAGE" || return 1
  unset CACHE_COPY_START
  CACHE_START_BLOCKED=0
  if [[ $CACHE_MODE != fresh && $CACHE_MODE != preserve ]]; then CACHE_MODE=incremental; fi
  CACHE_FLAGS+=(-e CACHE_CHECK_ONLY=1)
}

cache_measure_bytes() {
  local actual wal
  actual=$(stat -c %s "$CACHE_VOLUME/messages.db") || { cache_refusal "database size"; return 1; }
  # Use a conservative upper bound while the old worker is still writing.
  if [[ -e $CACHE_VOLUME/messages.db-wal ]]; then
    wal=$(stat -c %s "$CACHE_VOLUME/messages.db-wal") || { cache_refusal "WAL size"; return 1; }
    actual=$((actual + wal))
  fi
  CACHE_LIVE_BYTES=$actual
}

cache_container_flags() {
  CACHE_FLAGS=(--rm --name telegram-export-cache-migration --read-only --user 999:999
    --network none --no-healthcheck --cpus 0.5 --memory 768m --tmpfs /tmp:size=32m
    -e SQLITE_TMPDIR=/data/cache -e "EXPORT_MIN_FREE_DISK_MB=$CACHE_RESERVE" --entrypoint python)
}
