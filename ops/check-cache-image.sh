#!/usr/bin/env bash
# Disposable CI volume. No production credentials, mounts, or Telegram requests.
set -euo pipefail
source ops/cache-deploy.sh
: "${RUNNER_TEMP:?}" "${WORKER_IMAGE:?}" "${GITHUB_SHA:?}"
old=$(mktemp -d)
if [[ ! $OLD_REVISION =~ ^[0-9a-f]{40}$ || $OLD_REVISION =~ ^0+$ ]]; then
  OLD_REVISION=$(git rev-parse HEAD^)
fi
git archive "$OLD_REVISION" export-worker src/main/resources/redis | tar -x -C "$old"
docker buildx build --load --build-context "redis-scripts=$old/src/main/resources/redis" \
  -t cache-previous:ci "$old/export-worker"
PREV_WORKER_ID=$(docker image inspect --format '{{.Id}}' cache-previous:ci)
CACHE_SCHEMA=$(cache_image_schema "$WORKER_IMAGE")
cache_previous_compatible
CACHE_VOLUME=$(mktemp -d)
sudo chown 999:999 "$CACHE_VOLUME"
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
docker run "${flags[@]}" "$WORKER_IMAGE" -B - "$GITHUB_SHA" <<'PY' | tee "$RUNNER_TEMP/cache-rehearsal.jsonl"
import json, os, sys, time
from pathlib import Path
import cache_migration as m
os.umask(0o077)
path = Path("/data/cache/messages.db")
before = path.stat().st_size
assert m.preflight(path, False) == "legacy"
save = m.record
def fail(state, phase):
    if phase == "verified":
        raise RuntimeError("simulate failure before worker")
    save(state, phase)
m.record = fail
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
assert m.migrate(path, sys.argv[1], "c"*64) == "migrated"
end = time.monotonic()
assert path.stat().st_size < before / 2
assert m.preflight(path, False) == "incremental"
assert m.migrate(path, sys.argv[1], "d"*64) == "incremental"
print(json.dumps(dict(before=before, after=path.stat().st_size, failed_run_with_restore=restored-start,
                      migration=end-restored)))
PY
worker "$WORKER_IMAGE" 1
cache_previous_compatible installed
worker "$PREV_WORKER_ID" 2
