import json, os, subprocess, sys, threading, time
from pathlib import Path
import cache_migration as m
os.umask(0o077)
path = Path("/data/cache/messages.db")

def seed(target):
    import sqlite3
    from contextlib import closing
    from cache_snapshot import CACHE_SCHEMA, VERSIONS, space

    space(path, target << 20, 6)
    with closing(sqlite3.connect(path)) as db:
        db.executescript("PRAGMA page_size=8192; PRAGMA auto_vacuum=NONE;" + CACHE_SCHEMA)
        db.executemany("INSERT INTO cache_metadata(key,value) VALUES (?,?)",
                       [(key, max(values)) for key, values in VERSIONS.items()])
        db.execute("""
            WITH RECURSIVE seq(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM seq WHERE i<?)
            INSERT INTO messages(chat_id, topic_id, msg_id, msg_ts, data)
            SELECT -2-(i%15),0,i,1,zeroblob(800) FROM seq
        """, (target * 300,))
        db.commit()
        pages = db.execute("PRAGMA page_count").fetchone()[0]
        db.execute("CREATE TABLE scratch(data BLOB)")
        db.executemany("INSERT INTO scratch VALUES(zeroblob(1048576))",
                       (() for _ in range(target - pages // 128)))
        db.commit()
        db.execute("DROP TABLE scratch")
        db.commit()


if len(sys.argv) == 3:
    import tempfile
    sandbox = tempfile.TemporaryDirectory(dir=path.parent)
    path = Path(sandbox.name) / path.name
    os.environ["SQLITE_TMPDIR"] = str(path.parent)
    seed(int(sys.argv[2]))
before = path.stat().st_size
command = [sys.executable, "-B", "cache_migration.py", sys.argv[1], "c"*64, "180"]
if len(sys.argv) == 3:
    command[2:3] = ["-c", "import sys, cache_migration as m; raise SystemExit(m.main(m.Path(sys.argv.pop(1))))",
                    str(path)]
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
