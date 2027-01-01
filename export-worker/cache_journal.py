"""Durable state for the single offline installer on the cache volume."""
import fcntl
import hashlib
import json
import os
import re
import sqlite3
import time
import uuid
from contextlib import contextmanager
from dataclasses import asdict, dataclass
from pathlib import Path

from cache_snapshot import check_time, remaining, require

PHASES = {"preparing", "ready", "installed", "verified", "armed", "restored", "released"}


def sync(path: Path) -> None:
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def sidecars(path: Path):
    return [p for suffix in ("-shm", "-wal", "-journal")
            if os.path.lexists(p := Path(str(path) + suffix))]


def private(path: Path, directory=False) -> None:
    info = path.lstat()
    require(not path.is_symlink() and (path.is_dir() if directory else path.is_file()), "file type")
    require(info.st_uid == os.geteuid() and info.st_gid == os.getegid(), "owner")
    require(info.st_mode & 0o077 == 0 and (directory or info.st_nlink == 1), "permissions")
    require(info.st_dev == path.parent.stat().st_dev, "volume")


def create(path: Path) -> None:
    os.close(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))


@contextmanager
def locked(path: Path):
    with path.open("rb") as stream:
        fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def fingerprint(path: Path) -> str:
    private(path)
    require(not sidecars(path), "sidecars")
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            check_time()
            digest.update(chunk)
    return digest.hexdigest()


def install(src: Path, dst: Path) -> None:
    require(not sidecars(src) and not sidecars(dst), "sidecars")
    sync(src)
    os.replace(src, dst)
    sync(dst.parent)
    sync(src.parent)


@dataclass
class State:
    path: Path
    sha: str
    worker: str
    operation: str
    source: str
    backup: str = ""
    candidate: str = ""
    phase: str = "preparing"

    @property
    def root(self):
        return self.path.parent / ".cache-migration"

    @property
    def work(self):
        return self.root / self.operation


def event(state: State, **details) -> None:
    print(json.dumps(dict(operation=state.operation, sha=state.sha, worker=state.worker,
                          phase=state.phase, sqlite=sqlite3.sqlite_version,
                          monotonic=round(time.monotonic(), 3), remaining=round(remaining(), 3),
                          **details)), flush=True)


def validate(state: State) -> None:
    require(state.phase in PHASES, "phase")
    for value, size in [(state.operation, 32), (state.sha, 40), (state.worker, 64), (state.source, 64)]:
        require(re.fullmatch(f"[0-9a-f]{{{size}}}", value), "identity")
    if state.phase not in {"preparing", "released"}:
        require(all(re.fullmatch("[0-9a-f]{64}", s) for s in (state.backup, state.candidate)), "hash")


def checksum(data: dict) -> str:
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


def record(state: State, phase: str) -> None:
    state.phase = phase
    validate(state)
    data = {**asdict(state), "path": str(state.path)}
    data["checksum"] = checksum(data)
    tmp = state.root / (uuid.uuid4().hex + ".tmp")
    create(tmp)
    tmp.write_text(json.dumps(data))
    install(tmp, state.root / "state.json")
    event(state)


def load(path: Path) -> State | None:
    journal = path.parent / ".cache-migration/state.json"
    if not os.path.lexists(journal):
        # The private UUID directory is synced before the first journal rename.
        # An empty one cannot contain a backup or candidate from a lost operation.
        if journal.parent.exists():
            for child in journal.parent.iterdir():
                if child.is_dir():
                    private(child, directory=True)
                    require(re.fullmatch("[0-9a-f]{32}", child.name) and not any(child.iterdir()),
                            "missing journal")
        return None
    private(journal)
    data = json.loads(journal.read_text())
    require(isinstance(data, dict) and data.get("path") == str(path), "journal path")
    require(data.pop("checksum", None) == checksum(data), "journal checksum")
    state = State(**{**data, "path": path})
    validate(state)
    private(state.work, directory=True)
    return state
