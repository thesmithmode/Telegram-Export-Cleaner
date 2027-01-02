"""Offline deployment only. The worker never imports this command."""
import argparse
from contextlib import closing
import json
import os
import shutil
import sqlite3
import sys
import time
import uuid
from pathlib import Path

from cache_journal import (State, create, event, fingerprint, install, load, locked,
                           private, record, sidecars, sync)
from cache_snapshot import (DEADLINE, Refused, check_time, checkpoint, compare, database,
                            inspect_cache, integrity, pragma, rebuild, require, space)


APPROVAL_DIR = Path("/tmp")


def database_size(path: Path, db: sqlite3.Connection) -> int:
    return max(path.stat().st_size, pragma(db, "page_count") * pragma(db, "page_size"))


def live_size(path: Path) -> int:
    journals = sidecars(path)
    for extra in journals:
        private(extra)
    wal = Path(f"{path}-wal")
    if wal not in journals or not wal.stat().st_size:
        # A read-only mount cannot create SQLite sidecars.
        with database(path, immutable=True) as db:
            return database_size(path, db)
    # immutable=1 would ignore pages committed only to the active worker's WAL.
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True, timeout=0)) as db:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("BEGIN")
        return database_size(path, db)


def inspect_source(path: Path) -> tuple[int, dict]:
    private(path)
    require(path.stat().st_size > 0, "empty")
    for extra in sidecars(path):
        private(extra)
    with database(path) as db:
        mode = inspect_cache(db)
        size = database_size(path, db)
        stats = dict(mode=mode, size=size, pages=pragma(db, "page_count"),
                     free_pages=pragma(db, "freelist_count"), page_size=pragma(db, "page_size"),
                     wal=sum(p.stat().st_size for p in sidecars(path) if p.name.endswith("-wal")))
        if mode == 0:
            space(path, size, 0)
            integrity(db)
        checkpoint(db)
    require(not sidecars(path), "source journals")
    return mode, stats


def copy_closed(src: Path, dst: Path) -> None:
    private(src)
    require(not sidecars(src), "open copy")
    create(dst)
    with src.open("rb") as reader, dst.open("wb") as writer:
        while chunk := reader.read(1024 * 1024):
            check_time()
            writer.write(chunk)
    sync(dst)


def verify(state: State, path: Path, mode: int) -> None:
    backup = state.work / "backup.db"
    require(fingerprint(backup) == state.backup, "backup digest")
    # Never create WAL/SHM files on the sealed backup, even if killed mid-scan.
    with database(backup, immutable=True) as left, database(path) as right:
        counts = compare(left, right, mode)
        checkpoint(right)
    require(not sidecars(path) and not sidecars(backup), "verification journals")
    event(state, counts=counts, bytes=path.stat().st_size, mode=mode,
          free_bytes=shutil.disk_usage(path.parent).free)


def prepare(state: State, stats: dict) -> Path:
    state.work.mkdir(mode=0o700)
    sync(state.root)
    record(state, "preparing")
    # Keep a rollback certificate if the volume grew between preflight and drain.
    if "CACHE_TRIAL_MAX_BYTES" in os.environ:
        require(stats["size"] <= int(os.environ["CACHE_TRIAL_MAX_BYTES"]), "trial size")
    stats["free_bytes"] = space(state.path, stats["size"], 4)
    event(state, **stats)
    backup, candidate = state.work / "backup.db", state.work / "candidate.db"
    create(backup)
    with database(state.path) as source:
        require(inspect_cache(source) == 0, "source mode")
        with closing(sqlite3.connect(backup, timeout=0)) as dest:
            dest.execute("PRAGMA page_size=8192")
            source.backup(dest, pages=512, progress=check_time, sleep=0.01)
            dest.execute("PRAGMA journal_mode=WAL").fetchone()
        with database(backup) as copy:
            counts = compare(source, copy, 0)
            checkpoint(copy)
        checkpoint(source)
    sync(backup)
    state.backup = fingerprint(backup)
    event(state, counts=counts, step="backup")
    space(state.path, stats["size"], 3)
    copy_closed(backup, candidate)
    rebuild(candidate)
    verify(state, candidate, 2)
    sync(candidate)
    sync(state.work)
    state.candidate = fingerprint(candidate)
    record(state, "ready")
    return candidate


def restore(state: State) -> None:
    current = load(state.path)
    require(current is not None and current.operation == state.operation, "unknown operation")
    require(current.phase in {"ready", "installed", "verified"}, "unsafe restore")
    require(fingerprint(state.path) == current.candidate, "unrecognized database")
    target = state.work / "restore.db"
    copy_closed(state.path, state.work / "failed.db")
    copy_closed(state.work / "backup.db", target)
    verify(current, target, 0)
    install(target, state.path)
    verify(current, state.path, 0)
    record(current, "restored")


def finish(state: State) -> None:
    try:
        record(state, "installed")
        verify(state, state.path, 2)
        require(fingerprint(state.path) == state.candidate, "installed digest")
        record(state, "verified")
    except Exception:
        recovery = DEADLINE.set(time.monotonic() + int(os.getenv("CACHE_RESTORE_SECONDS", "60")))
        try:
            restore(state)
        finally:
            DEADLINE.reset(recovery)
        raise
    record(state, "armed")


def release_staging(state: State) -> None:
    """Only retire copies once the original or restored database is confirmed."""
    if state.phase != "released":
        record(state, "released")
    # Keep the journal and its directory for re-entry, including after a partial cleanup.
    for name in ("backup.db", "candidate.db", "restore.db", "failed.db"):
        path = state.work / name
        for file in [*sidecars(path), path]:
            if os.path.lexists(file):
                private(file)
                file.unlink()
    sync(state.work)


def resume(state: State, mode: int) -> None:
    if state.phase in {"armed", "released"}:
        return
    actual = fingerprint(state.path)
    if mode == 2:
        require(actual == state.candidate, "unknown candidate")
        # A failed verification must still be able to save the candidate and restore the backup.
        space(state.path, state.path.stat().st_size + (state.work / "backup.db").stat().st_size, 1)
        finish(state)
    elif actual == state.backup:
        verify(state, state.path, 0)
    else:
        require(state.phase in {"preparing", "ready"} and actual == state.source, "unknown source")


def authorize(state: State, stats: dict, candidate: Path) -> None:
    original = state.path.stat().st_size
    size = candidate.stat().st_size
    saved = round(100 * (original - size) / original, 3)
    event(state, step="estimate", before=original, after=size, saved_percent=saved)
    if stats["free_pages"] * 100 >= stats["pages"]:
        require(size < original, "no savings")
    if os.getenv("CACHE_APPROVAL"):
        event(state, step="await_host")
        while not (APPROVAL_DIR / "approved").exists():
            require(not (APPROVAL_DIR / "denied").exists(), "approval denied")
            check_time()
            time.sleep(0.1)
    require(fingerprint(state.work / "backup.db") == state.backup, "backup changed during approval")
    require(fingerprint(state.path) == state.source, "source changed during approval")
    require(fingerprint(candidate) == state.candidate, "candidate changed during approval")
    check_time()


def can_preserve(state: State | None) -> bool:
    return state is None or (state.phase == "released" and not any(state.work.iterdir()))


def verify_preserved(path: Path) -> str:
    require(can_preserve(load(path)), "unexpected legacy state")
    mode, _ = inspect_source(path)
    require(mode == 0, "unexpected legacy state")
    return "preserved"


def switch(path: Path, sha: str, worker: str, budget: int) -> str:
    if os.getenv("CACHE_KEEP_LEGACY") == "1":
        return verify_preserved(path)
    previous = load(path)
    mode, stats = inspect_source(path)
    if previous:
        resume(previous, mode)
        if mode == 0 and previous.phase != "armed":
            release_staging(previous)
    if mode == 2:
        return "incremental"
    require(budget > 0 and not os.getenv("CACHE_CHECK_ONLY"), "unmeasured migration")
    state = State(path, sha, worker, uuid.uuid4().hex, fingerprint(path))
    candidate = prepare(state, stats)
    require(fingerprint(path) == state.source, "source changed")
    require(fingerprint(candidate) == state.candidate, "candidate changed")
    space(path, stats["size"], 2)
    authorize(state, stats, candidate)
    install(candidate, path)
    finish(state)
    return "migrated"


def migrate(path: Path, sha: str, worker: str, *, fresh=False, budget=180) -> str:
    require(path.is_absolute() and path.resolve() == path, "path")
    root = path.parent / ".cache-migration"
    if fresh and not path.exists():
        require(not sidecars(path) and not root.exists(), "incomplete installation")
        return "fresh"
    private(path)
    root.mkdir(mode=0o700, exist_ok=True)
    private(root, directory=True)
    sync(path.parent)
    lock = root / "lock"
    if not os.path.lexists(lock):
        create(lock)
    private(lock)
    token = DEADLINE.set(time.monotonic() + budget)
    try:
        with locked(lock), locked(path):
            return switch(path, sha, worker, budget)
    finally:
        DEADLINE.reset(token)


def preflight(path: Path, fresh: bool) -> str:
    """Estimate mode and required space before drain. The offline check is authoritative."""
    root = path.parent / ".cache-migration"
    if fresh and not os.path.lexists(path):
        require(not sidecars(path) and not os.path.lexists(root), "incomplete installation")
        return "fresh"
    private(path)
    if os.path.lexists(root):
        private(root, directory=True)
    state = load(path)
    with path.open("rb") as stream:
        header = stream.read(100)
    require(len(header) == 100 and header[:16] == b"SQLite format 3\0", "header")
    require(int.from_bytes(header[16:18], "big") == 8192 and header[18:20] == b"\x02\x02", "format")
    if state and state.phase != "armed" and not can_preserve(state):
        # Keep the reserve and WAL headroom while verifying the interrupted attempt.
        space(path, path.stat().st_size, 0)
        return "pending"
    if int.from_bytes(header[52:56], "big"):
        require(int.from_bytes(header[64:68], "big"), "unsupported mode")
        return "incremental"
    if os.getenv("CACHE_KEEP_LEGACY") == "1":
        require(can_preserve(state), "unexpected legacy journal")
        space(path, live_size(path), 0)
        return "preserve"
    space(path, live_size(path), 4)
    return "legacy"


def confirm_previous(path: Path, sha: str, worker: str) -> str:
    root = path.parent / ".cache-migration"
    private(root, directory=True)
    private(root / "lock")
    with locked(root / "lock"), locked(path):
        if os.getenv("CACHE_KEEP_LEGACY") == "1":
            return verify_preserved(path)
        state = load(path)
        require(state and state.sha == sha and state.worker == worker, "different operation")
        require(state.phase in {"preparing", "ready", "restored"}, "unsafe phase")
        expected = state.backup if state.phase == "restored" else state.source
        require(fingerprint(path) == expected, "rollback digest")
        with database(path) as db:
            require(inspect_cache(db) == 0, "rollback mode")
            integrity(db)
        require(fingerprint(path) == expected, "rollback changed")
        release_staging(state)
        return "released"


def main(path: Path = Path("/data/cache/messages.db")) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sha")
    parser.add_argument("worker")
    parser.add_argument("budget", type=int)
    parser.add_argument("--fresh", action="store_true")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--preflight", action="store_true")
    group.add_argument("--confirm-previous", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        private_volume = path.parent.stat()
        require(private_volume.st_uid == os.geteuid() and private_volume.st_gid == os.getegid()
                and private_volume.st_mode & 0o077 == 0, "volume permissions")
        DEADLINE.set(time.monotonic() + args.budget)
        if args.preflight:
            print(preflight(path, args.fresh))
            return 0
        if args.confirm_previous:
            result = confirm_previous(path, args.sha, args.worker)
        else:
            result = migrate(path, args.sha, args.worker, fresh=args.fresh, budget=args.budget)
    except Exception as error:
        print(json.dumps({"result": "blocked", "error": type(error).__name__,
                          "reason": str(error) if type(error) is Refused
                          else getattr(error, "sqlite_errorname", getattr(error, "errno", None))}),
              file=sys.stderr if args.preflight else sys.stdout)
        return 1
    print(json.dumps({"result": result, "sqlite": sqlite3.sqlite_version}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
