#!/usr/bin/env bash
# Disposable CI volume. No production credentials, mounts, or Telegram requests.
set -euo pipefail
source ops/production-compose.sh
source ops/cache-deploy.sh
: "${RUNNER_TEMP:?}" "${WORKER_IMAGE:?}" "${GITHUB_SHA:?}"
old=$(mktemp -d)
if [[ $GITHUB_REF != refs/heads/main ]]; then
  OLD_REVISION=$(git rev-parse refs/remotes/origin/main)
elif [[ ! $OLD_REVISION =~ ^[0-9a-f]{40}$ || $OLD_REVISION =~ ^0+$ ]]; then
  OLD_REVISION=$(git rev-parse HEAD^)
fi
git archive "$OLD_REVISION" export-worker src/main/resources/redis | tar -x -C "$old"
docker buildx build --load --build-context "redis-scripts=$old/src/main/resources/redis" \
  -t cache-previous:ci "$old/export-worker"
PREV_WORKER_ID=$(docker image inspect --format '{{.Id}}' cache-previous:ci)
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
sudo chmod 700 "$CACHE_VOLUME"
expect_preflight_failure "CACHE_TRIALS requires at least three measurements"
docker run "${flags[@]}" "$WORKER_IMAGE" -B - "$GITHUB_SHA" <<'PY' | tee "$RUNNER_TEMP/cache-rehearsal.jsonl"
import json, os, subprocess, sys, threading, time
from pathlib import Path
import cache_migration as m
os.umask(0o077)
path = Path("/data/cache/messages.db")
before = path.stat().st_size
command = [sys.executable, "-B", "cache_migration.py", sys.argv[1], "c"*64, "180"]
def preflight():
    return subprocess.check_output([*command, "--preflight"], text=True).strip()
assert preflight() == "legacy"
save = m.record
def fail(state, phase):
    global restore_start
    if phase == "verified":
        restore_start = time.monotonic()
        raise RuntimeError("simulate failure before worker")
    save(state, phase)
m.record = fail
# Sample allocated blocks on this bind mount only, including temporary SQLite files.
child = None
def allocated():
    blocks = {}
    def count(file):
        info = file.stat()
        blocks[info.st_dev, info.st_ino] = info.st_blocks

    for file in path.parent.rglob("*"):
        try:
            count(file)
        except FileNotFoundError:
            pass
    # VACUUM unlinks its temporary file while the blocks are still in use.
    # Inspect only this rehearsal and its child, never unrelated processes.
    active = child
    for pid in [os.getpid()] + ([active.pid] if active is not None else []):
        try:
            descriptors = list(Path(f"/proc/{pid}/fd").iterdir())
        except FileNotFoundError:
            continue
        for fd in descriptors:
            try:
                target = fd.readlink()
                if target.parent == path.parent and target.name.endswith(" (deleted)"):
                    count(fd)
            except FileNotFoundError:
                pass
    return sum(blocks.values()) * 512
baseline = allocated()
samples = [baseline]
stop = threading.Event()
def monitor():
    while not stop.wait(0.1):
        samples.append(allocated())
watcher = threading.Thread(target=monitor, daemon=True)
watcher.start()
start = time.monotonic()
try:
    m.migrate(path, sys.argv[1], "b"*64)
except RuntimeError as err:
    assert str(err) == "simulate failure before worker"
else:
    raise AssertionError("restore was not exercised")
assert m.load(path).phase == "restored"
restored = time.monotonic()
m.record = save
assert preflight() == "pending"
start_success = time.monotonic()
with subprocess.Popen(command, stdout=subprocess.PIPE, text=True) as process:
    child = process
    output, _ = process.communicate()
    child = None
    assert process.returncode == 0, output
end = time.monotonic()
assert watcher.is_alive(), "disk monitor stopped unexpectedly"
stop.set()
watcher.join()
print(output, end="")
assert json.loads(output.splitlines()[-1])["result"] == "migrated"
assert path.stat().st_size < before / 2
assert preflight() == "incremental"
assert json.loads(subprocess.check_output(command, text=True))["result"] == "incremental"
print(json.dumps(dict(before=before, after=path.stat().st_size, failed_run_with_restore=restored-start,
                      restore_seconds=restored-restore_start, peak_extra_bytes=max(samples)-baseline,
                      migration=end-start_success)))
PY
deployment_cache_preflight
[[ $CACHE_MODE == incremental && $CACHE_IMAGE == "$(docker image inspect --format '{{.Id}}' "$WORKER_IMAGE")" ]]
worker "$WORKER_IMAGE" 1
cache_previous_compatible installed
worker "$PREV_WORKER_ID" 2
