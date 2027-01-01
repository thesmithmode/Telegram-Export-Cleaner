#!/usr/bin/env bash
# Disposable CI volume. No production credentials, mounts, or Telegram requests.
set -euo pipefail
source ops/production-compose.sh
source ops/cache-deploy.sh
: "${RUNNER_TEMP:?}" "${WORKER_IMAGE:?}" "${GITHUB_SHA:?}"
build_baseline() {
  local old
  old=$(mktemp -d) || return 1
  git archive "$1" export-worker src/main/resources/redis | tar -x -C "$old" || return 1
  docker buildx build --load --build-context "redis-scripts=$old/src/main/resources/redis" \
    -t "cache-previous:$1" "$old/export-worker" >&2 || return 1
  docker image inspect --format '{{.Id}}' "cache-previous:$1"
}
if [[ $GITHUB_REF != refs/heads/main ]]; then
  OLD_REVISION=$(git rev-parse refs/remotes/origin/main)
elif [[ ! $OLD_REVISION =~ ^[0-9a-f]{40}$ || $OLD_REVISION =~ ^0+$ ]]; then
  OLD_REVISION=$(git rev-parse HEAD^)
fi
# The first main release with the migration failed before cutover.
legacy_revision=0dacd7928985a60da6ce6bd8767843f57433fa79
PREV_WORKER_ID=$(build_baseline "$legacy_revision")
previous_main=$PREV_WORKER_ID
if [[ $OLD_REVISION != "$legacy_revision" ]]; then
  previous_main=$(build_baseline "$OLD_REVISION")
fi
DEPLOY_ROOT=$(mktemp -d)
DEPLOY_CANDIDATE=$DEPLOY_ROOT
HOST_DATA_PATH=$DEPLOY_ROOT
CACHE_VOLUME="$HOST_DATA_PATH/cache"
BACKUP_LOCKFILE="$DEPLOY_ROOT/backup.lock"
CACHE_SHA=$GITHUB_SHA
CACHE_JOB_LEFT=1800
CACHE_BEGIN=$(cache_now)
CACHE_TRIALS=
cp docker-compose.prod.yml "$DEPLOY_CANDIDATE/"
printf 'HOST_DATA_PATH=%s\nIMAGE_TAG=%s\n' "$HOST_DATA_PATH" "${WORKER_IMAGE##*:}" > "$DEPLOY_CANDIDATE/.env"
sudo install -d -o 999 -g 999 -m 700 "$CACHE_VOLUME"
expect_preflight_failure() {
  local output
  if output=$(deployment_cache_preflight 2>&1); then
    echo "Expected cache preflight to refuse $1" >&2
    exit 1
  fi
  printf '%s\n' "$output"
  [[ $output == *"$1"* ]]
}
flags=(--rm -i --read-only --network none --no-healthcheck --user 999:999 --cpus 0.5
  --memory 768m --tmpfs /tmp:size=32m -e SQLITE_TMPDIR=/data/cache --entrypoint python
  -e TELEGRAM_API_ID=1 -e TELEGRAM_API_HASH=test_hash_for_ci -e TELEGRAM_PHONE_NUMBER=+1234567890
  -e TELEGRAM_BOT_TOKEN=000000000:AAAAAA -e REDIS_HOST=localhost -e JAVA_API_BASE_URL=http://localhost:8080
  --mount "type=bind,src=$CACHE_VOLUME,dst=/data/cache")
worker() {
  docker run "${flags[@]}" "$1" -B - "$2" <<'PY'
import os, asyncio, sys, sqlite3
from message_cache import MessageCache
from models import ExportedMessage
from contextlib import closing
os.umask(0o077)
path = "/data/cache/messages.db"
async def run():
    cache = MessageCache(path, artifact_enabled=False)
    await cache.initialize()
    try:
        index = int(sys.argv[1])
        if index:
            assert await cache.count_messages(-1, 1, index) == index
        await cache.store_messages(-1, [ExportedMessage(id=index+1, date="2026-03-01T12:00:00", text="row")])
        assert await cache.count_messages(-1, 1, index+1) == index+1
    finally:
        await cache.close()
asyncio.run(run())
if sys.argv[1] == "0":
    with closing(sqlite3.connect(path)) as db:
        db.executescript("""
        PRAGMA auto_vacuum=NONE;
        VACUUM;
        WITH RECURSIVE seq(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM seq WHERE i<292180)
        INSERT INTO messages(chat_id, topic_id, msg_id, msg_ts, data)
        SELECT -2-(i%15),0,i,1,zeroblob(800) FROM seq;
        CREATE TABLE scratch(data BLOB);
        WITH RECURSIVE seq(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM seq WHERE i<694)
        INSERT INTO scratch SELECT zeroblob(1048576) FROM seq;
        DROP TABLE scratch;
        """)
        assert db.execute("PRAGMA freelist_count").fetchone()[0] >= 88000
PY
}
worker "$PREV_WORKER_ID" 0
sudo chmod 750 "$CACHE_VOLUME"
expect_preflight_failure "volume permissions"
prepare_legacy_cache() {
  docker run "${flags[@]}" "$PREV_WORKER_ID" -IB - < ops/prepare-legacy-cache.py
}
sudo chmod 640 "$CACHE_VOLUME/messages.db"
sudo ln "$CACHE_VOLUME/messages.db" "$CACHE_VOLUME/messages.db-wal"
if prepare_legacy_cache; then
  echo "Unexpected acceptance of a linked database" >&2
  exit 1
fi
[[ $(sudo stat -c %a "$CACHE_VOLUME") == 750 ]]
sudo unlink "$CACHE_VOLUME/messages.db-wal"
sudo ln -s messages.db "$CACHE_VOLUME/messages.db-shm"
if prepare_legacy_cache; then
  echo "Unexpected acceptance of a symlink" >&2
  exit 1
fi
sudo unlink "$CACHE_VOLUME/messages.db-shm"
sudo chown 0:0 "$CACHE_VOLUME"
if owner_output=$(prepare_legacy_cache 2>&1); then
  echo "Unexpected acceptance of a foreign volume" >&2
  exit 1
fi
[[ $owner_output == *"uid=0 gid=0 mode=0750"* ]]
sudo chown 999:999 "$CACHE_VOLUME"
prepare_legacy_cache
prepare_legacy_cache
[[ $(sudo stat -c %a "$CACHE_VOLUME") == 700 ]]
[[ $(sudo stat -c %a "$CACHE_VOLUME/messages.db") == 600 ]]
CACHE_POLICY=migrate expect_preflight_failure "CACHE_TRIALS requires at least three measurements"
(
  unset CACHE_POLICY
  RELEASE_GUARD=queue_ttl
  queue_ttl() { [[ $1 == --cache-ttl ]] && echo 3600; }
  CACHE_BEGIN=$(( $(cache_now) - 120 ))
  deployment_cache_preflight
  [[ $CACHE_MODE == preserve && $CACHE_MIGRATION_SECONDS == 180 ]]
  docker run "${CACHE_FLAGS[@]}" "$CACHE_IMAGE" -B cache_migration.py "$CACHE_SHA" "worker" "$CACHE_MIGRATION_SECONDS" |
    grep -F '"result": "preserved"'
)
worker "$WORKER_IMAGE" 1
worker "$PREV_WORKER_ID" 2
docker run "${flags[@]}" "$WORKER_IMAGE" -B -c '
import sqlite3
with sqlite3.connect("file:/data/cache/messages.db?mode=ro", uri=True) as db:
    assert db.execute("PRAGMA auto_vacuum").fetchone() == (0,)
    assert db.execute("SELECT msg_id FROM messages WHERE chat_id=-1 ORDER BY msg_id").fetchall() == [(1,), (2,), (3,)]
'
(
  source ops/cache-trials.sh
  CACHE_IMAGE=$(docker image inspect --format '{{.Id}}' "$WORKER_IMAGE")
  CACHE_RESERVE=512
  DEPLOY_CANDIDATE=$PWD
  cache_run_trials 16 > "$RUNNER_TEMP/trials"
  grep -Ex '[1-9][0-9]*:[1-9][0-9]*:1[6-9](,[1-9][0-9]*:[1-9][0-9]*:1[6-9]){2}' "$RUNNER_TEMP/trials"
)
docker run "${flags[@]}" "$WORKER_IMAGE" -B - "$GITHUB_SHA" < ops/cache-trial.py | tee "$RUNNER_TEMP/cache-rehearsal.jsonl"
deployment_cache_preflight
[[ $CACHE_MODE == incremental && $CACHE_IMAGE == "$(docker image inspect --format '{{.Id}}' "$WORKER_IMAGE")" ]]
worker "$WORKER_IMAGE" 3
check_rollback() {
  sudo -n bash -euc '
    source ops/cache-deploy.sh
    CACHE_VOLUME=$1 PREV_WORKER_ID=$2 CACHE_SCHEMA=$3
    cache_previous_compatible installed
  ' bash "$CACHE_VOLUME" "$1" "$CACHE_SCHEMA"
  worker "$1" "$2"
}
check_rollback "$PREV_WORKER_ID" 4
if [[ $previous_main != "$PREV_WORKER_ID" ]]; then
  check_rollback "$previous_main" 5
fi
