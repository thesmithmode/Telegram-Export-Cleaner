"""Offline cutover contract against a real, populated worker database."""
import json
import os
import shutil
import sqlite3
import subprocess
import sys
from contextlib import closing
from pathlib import Path

import pytest

from message_cache import MessageCache
from models import ExportedMessage


def run_migration(path, **kwargs):
    from cache_migration import migrate
    return migrate(path, "a" * 40, "b" * 64, **kwargs)


def mode(path):
    with closing(sqlite3.connect(path)) as db:
        return db.execute("PRAGMA auto_vacuum").fetchone()[0]


@pytest.fixture
async def legacy(tmp_path):
    path = tmp_path / "messages.db"
    cache = MessageCache(str(path), artifact_enabled=False)
    await cache.initialize()
    try:
        for topic in (0, 7):
            items = [ExportedMessage(id=i, date="2026-03-01T12:00:00", text=f"строка {i}")
                     for i in [3, 5, 6]]
            await cache.store_messages(-1, items, topic)
        await cache.mark_id_range_checked(-1, 7, 9)
    finally:
        await cache.close()
    artifact = tmp_path / "fixture.txt"
    artifact.write_bytes(b"untouched")
    with closing(sqlite3.connect(path)) as db:
        db.executescript("""
            PRAGMA auto_vacuum=NONE;
            VACUUM;
            INSERT INTO chat_date_ranges VALUES(-1,7,'2026-02-01','2026-02-03');
            UPDATE messages SET filter_text=NULL WHERE msg_id=3;
            CREATE TABLE scratch(data BLOB);
            INSERT INTO scratch VALUES(zeroblob(1048576));
            DROP TABLE scratch;
        """)
        db.execute("INSERT INTO export_artifacts VALUES(-1,7,'full',123,6,3,9,?,1.5,2)", (str(artifact),))
        db.commit()
        assert db.execute("PRAGMA freelist_count").fetchone()[0] > 100
        assert db.execute("PRAGMA page_size").fetchone() == (8192,)
    path.chmod(0o600)
    assert mode(path) == 0
    return path


def rows(path):
    with closing(sqlite3.connect(path)) as db:
        tables = db.execute("SELECT name FROM sqlite_schema WHERE type='table' ORDER BY name").fetchall()
        assert len(tables) == 7
        return {name: sorted(db.execute(f"SELECT * FROM {name}")) for name, in tables}


def test_keep_legacy_checks_without_replacing_or_rebuilding(legacy, monkeypatch):
    import cache_migration as migration
    before, inode = rows(legacy), legacy.stat().st_ino
    monkeypatch.setenv("CACHE_KEEP_LEGACY", "1")
    assert migration.preflight(legacy, False) == "preserve"
    assert run_migration(legacy) == "preserved"
    assert legacy.stat().st_ino == inode and rows(legacy) == before and mode(legacy) == 0
    assert migration.load(legacy) is None
    with closing(sqlite3.connect(legacy)) as db:
        db.execute("CREATE TABLE unexpected(x)")
    with pytest.raises(migration.Refused, match="schema objects"):
        run_migration(legacy)


def test_keep_legacy_after_completed_rollback(legacy, monkeypatch):
    import cache_migration as migration
    with monkeypatch.context() as fault:
        fault.setenv("CACHE_TRIAL_MAX_BYTES", "1")
        with pytest.raises(migration.Refused, match="trial size"):
            run_migration(legacy)
    assert migration.confirm_previous(legacy, "a"*40, "b"*64) == "released"
    with closing(sqlite3.connect(legacy)) as db:
        db.execute("INSERT INTO cache_metadata VALUES('after_rollback','new')")
        db.commit()
    before = rows(legacy)
    monkeypatch.setenv("CACHE_KEEP_LEGACY", "1")
    assert migration.preflight(legacy, False) == "preserve"
    assert run_migration(legacy) == "preserved"
    assert rows(legacy) == before and mode(legacy) == 0
    (migration.load(legacy).work / "backup.db").touch(mode=0o600)
    assert migration.preflight(legacy, False) == "pending"
    with pytest.raises(migration.Refused, match="unexpected legacy state"):
        run_migration(legacy)


def test_keep_legacy_rollback_rechecks_source(legacy, monkeypatch):
    import cache_migration as migration

    def timeout(db):
        raise TimeoutError

    before = rows(legacy)
    monkeypatch.setenv("CACHE_KEEP_LEGACY", "1")
    with monkeypatch.context() as fault:
        fault.setattr(migration, "integrity", timeout)
        with pytest.raises(TimeoutError):
            run_migration(legacy)
        with pytest.raises(TimeoutError):
            migration.confirm_previous(legacy, "a"*40, "b"*64)
    assert migration.confirm_previous(legacy, "a"*40, "b"*64) == "preserved"
    assert migration.load(legacy) is None and rows(legacy) == before
    with closing(sqlite3.connect(legacy)) as db:
        db.execute("CREATE TABLE unexpected(x)")
    with pytest.raises(migration.Refused, match="schema objects"):
        migration.confirm_previous(legacy, "a"*40, "b"*64)


async def test_cutover_preserves_every_row_and_repeat_skips(legacy, capsys):
    before, size = rows(legacy), legacy.stat().st_size
    assert run_migration(legacy) == "migrated"
    assert mode(legacy) == 2 and legacy.stat().st_size < size
    assert rows(legacy) == before
    assert (legacy.parent / "fixture.txt").read_bytes() == b"untouched"
    backup, = legacy.parent.glob(".cache-migration/*/backup.db")
    assert rows(backup) == before and mode(backup) == 0
    assert backup.stat().st_mode & 0o777 == 0o600
    inode = legacy.stat().st_ino
    assert run_migration(legacy) == "incremental"
    assert legacy.stat().st_ino == inode
    log = capsys.readouterr().out
    assert "armed" in log and "fixture.txt" not in log and "строка" not in log
    cache = MessageCache(str(legacy), artifact_enabled=False)
    await cache.initialize()
    try:
        assert await cache.get_missing_ranges(-1, 7, 10) == [(10, 10)]
        assert await cache.get_missing_ranges(-1, 7, 10, 7) == [(7, 10)]
        assert await cache.get_cached_date_ranges(-1, 7) == [["2026-02-01", "2026-02-03"]]
    finally:
        await cache.close()


MUTATIONS = {
    "messages": "UPDATE messages SET data=x'0001'",
    "visible": "UPDATE chat_id_ranges SET max_id=max_id+1",
    "coverage": "UPDATE chat_id_coverage_ranges SET checked_at=0",
    "dates": "UPDATE chat_date_ranges SET to_date='2026-02-04'",
    "meta": "UPDATE chat_meta SET last_accessed=0",
    "artifacts": "UPDATE export_artifacts SET file_size=10",
    "version": "INSERT INTO cache_metadata VALUES('extra','value')",
    "index": "DROP INDEX idx_msg_ts",
    "short": "DELETE FROM messages WHERE msg_id=3",
}


@pytest.mark.parametrize("change", MUTATIONS)
def test_candidate_drift_blocks_replace(legacy, change, monkeypatch):
    import cache_migration as migration
    before, inode = rows(legacy), legacy.stat().st_ino
    rebuild = migration.rebuild

    def corrupt(path):
        rebuild(path)
        with closing(sqlite3.connect(path)) as db:
            db.execute(MUTATIONS[change])
            db.commit()
            assert db.execute("PRAGMA integrity_check").fetchall() == [("ok",)]

    monkeypatch.setattr(migration, "rebuild", corrupt)
    with pytest.raises(ValueError):
        run_migration(legacy)
    assert legacy.stat().st_ino == inode and rows(legacy) == before


def stop_traced_process(script, *args):
    import select
    import signal

    process = subprocess.Popen([sys.executable, "-c", script, *map(str, args)],
                               cwd=Path(__file__).resolve().parents[1],
                               stderr=subprocess.PIPE)
    try:
        ready, _, _ = select.select([process.stderr], [], [], 30)
        assert ready and process.stderr.readline() == b"ready\n"
        process.kill()
        assert process.wait(timeout=10) == -signal.SIGKILL
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=10)
        process.stderr.close()


@pytest.mark.parametrize("phase", ["preparing", "ready", "installed", "verified", "armed"])
def test_crash_reentry_never_discards_worker_writes(legacy, phase):
    original = rows(legacy)
    script = """
import os, signal, sys, pathlib, cache_migration as m, cache_journal
def trace(frame, event, arg):
    if (frame.f_code is cache_journal.record.__code__ and event == "return"
            and frame.f_locals["phase"] == sys.argv[2]):
        sys.stderr.write("ready\\n")
        sys.stderr.flush()
        os.kill(os.getpid(), signal.SIGSTOP)
    return trace
sys.settrace(trace)
m.migrate(pathlib.Path(sys.argv[1]), "a"*40, "b"*64)
"""
    stop_traced_process(script, legacy, phase)
    if phase == "armed":
        with closing(sqlite3.connect(legacy)) as db:
            db.execute("INSERT INTO cache_metadata VALUES('new','write')")
            db.commit()
        original = rows(legacy)
    assert run_migration(legacy) in ("migrated", "incremental")
    assert rows(legacy) == original and mode(legacy) == 2


def test_before_start_failure_restores_verified_source(legacy, monkeypatch):
    import cache_migration as migration
    before = rows(legacy)
    save = migration.record

    def fail(state, phase):
        if phase == "verified":
            raise OSError("failure after replace")
        save(state, phase)

    with monkeypatch.context() as fault:
        fault.setattr(migration, "record", fail)
        with pytest.raises(OSError, match="failure after replace"):
            run_migration(legacy)
    assert migration.load(legacy).phase == "restored"
    assert rows(legacy) == before and mode(legacy) == 0
    assert run_migration(legacy) == "migrated"


@pytest.mark.parametrize("case", ["missing", "journal", "empty", "wrong", "link", "unknown", "broken"])
def test_refuse_ambiguous_source(legacy, case):
    path = legacy.parent / "absent.db"
    if case == "journal":
        Path(str(path) + "-wal").touch()
    elif case == "link":
        path.symlink_to(legacy)
    elif case == "empty":
        path.touch()
    elif case == "wrong":
        with closing(sqlite3.connect(path)) as db:
            db.execute("CREATE TABLE unrelated(x)")
    elif case == "unknown":
        path = legacy
        with closing(sqlite3.connect(path)) as db:
            db.execute("UPDATE cache_metadata SET value='999'")
            db.commit()
    elif case == "broken":
        path.write_bytes(b"bad sqlite header")
    with pytest.raises((ValueError, OSError, sqlite3.Error)):
        run_migration(path, fresh=case == "journal")


def test_first_install_does_not_create_database(tmp_path):
    path = tmp_path / "messages.db"
    assert run_migration(path, fresh=True) == "fresh" and not path.exists()


@pytest.mark.parametrize("case", ["disk", "writer", "reader", "time", "lock", "sync"])
def test_unavailable_source_cannot_switch(legacy, monkeypatch, case):
    import fcntl
    inode = legacy.stat().st_ino
    with closing(sqlite3.connect(legacy)) as db, open(legacy, "rb") as lock:
        if case == "disk":
            free_mb = shutil.disk_usage(legacy.parent).free // (1024 * 1024)
            monkeypatch.setenv("EXPORT_MIN_FREE_DISK_MB", str(free_mb + 1))
        if case == "writer":
            db.execute("BEGIN IMMEDIATE")
        if case == "reader":
            db.execute("BEGIN")
            db.execute("SELECT * FROM messages").fetchall()
        if case == "lock":
            fcntl.flock(lock, fcntl.LOCK_EX)
        if case == "sync":
            monkeypatch.setattr(os, "fsync", lambda _: (_ for _ in ()).throw(OSError("sync")))
        with pytest.raises((ValueError, OSError, sqlite3.Error)):
            run_migration(legacy, budget=0 if case == "time" else 180)
    assert legacy.stat().st_ino == inode and mode(legacy) == 0


def test_wal_commit_is_not_lost(legacy):
    script = """
import os, sqlite3, sys
conn = sqlite3.connect(sys.argv[1])
conn.execute("INSERT INTO cache_metadata VALUES('wal','durable')")
conn.commit()
os._exit(0)
"""
    subprocess.run([sys.executable, "-c", script, str(legacy)], check=True)
    assert Path(str(legacy) + "-wal").stat().st_size > 32
    assert run_migration(legacy) == "migrated"
    assert ("wal", "durable") in rows(legacy)["cache_metadata"]


def test_bad_journal_refuses_even_incremental(legacy):
    run_migration(legacy)
    state = legacy.parent / ".cache-migration/state.json"
    assert json.loads(state.read_text())["phase"] == "armed"
    state.write_text("{}")
    with pytest.raises(ValueError):
        run_migration(legacy)


@pytest.mark.parametrize("case", ["replace", "restore", "checkpoint", "late", "backup", "unknown_phase"])
def test_failed_io_and_uncertain_reentry(legacy, monkeypatch, case):
    import cache_migration as migration
    before = rows(legacy)
    journal = legacy.parent / ".cache-migration/state.json"
    save, replace = migration.record, os.replace

    def fail(state, phase):
        save(state, phase)
        if phase == "ready" and case == "late":
            raise TimeoutError()
        if phase == "installed" and case in ("restore", "backup", "unknown_phase"):
            if case == "backup":
                next(legacy.parent.glob(".cache-migration/*/backup.db")).write_bytes(b"bad")
            if case == "unknown_phase":
                journal.write_text('{"phase":"unsafe"}')
            raise OSError("install failed")

    def move(src, dst):
        if Path(dst) == legacy and (case == "replace" or (case == "restore" and mode(legacy) == 2)):
            raise OSError("I/O")
        replace(src, dst)

    def busy(*args):
        raise sqlite3.OperationalError("busy")

    monkeypatch.setattr(migration, "record", fail)
    monkeypatch.setattr(os, "replace", move)
    if case == "checkpoint":
        monkeypatch.setattr(migration, "checkpoint", busy)
    with pytest.raises((OSError, sqlite3.Error, ValueError)):
        run_migration(legacy)
    assert rows(legacy) == before
    if case in ("replace", "checkpoint", "late"):
        assert mode(legacy) == 0
    monkeypatch.undo()
    if case in ("backup", "unknown_phase"):
        with pytest.raises((OSError, ValueError, sqlite3.Error)):
            run_migration(legacy)
    else:
        assert run_migration(legacy) in ("migrated", "incremental")


async def test_migrated_history_expands_in_both_directions(legacy):
    assert run_migration(legacy) == "migrated"
    cache = MessageCache(str(legacy), artifact_enabled=False)
    await cache.initialize()
    try:
        assert await cache.get_missing_ranges(-1, 1, 11) == [(1, 2), (10, 11)]
        for ids in ((1, 2), (10, 11)):
            await cache.store_messages(-1, [
                ExportedMessage(id=i, date="2026-03-01T12:00:00", text=f"row-{i}") for i in ids
            ])
        assert await cache.get_missing_ranges(-1, 1, 11) == []
        assert await cache.count_messages(-1, 1, 11) == 7
        assert await cache.count_messages(-1, 1, 11, topic_id=7) == 3
    finally:
        await cache.close()


def test_late_change_blocks_cutover_and_rollback_certificate(legacy, monkeypatch):
    import cache_migration as migration
    save = migration.record

    def change(state, phase):
        save(state, phase)
        if phase == "ready":
            with closing(sqlite3.connect(legacy)) as db:
                db.execute("INSERT INTO cache_metadata VALUES('external','write')")
                db.commit()

    monkeypatch.setattr(migration, "record", change)
    with pytest.raises(ValueError):
        run_migration(legacy)
    with pytest.raises(ValueError):
        migration.confirm_previous(legacy, "a"*40, "b"*64)
    assert ("external", "write") in rows(legacy)["cache_metadata"]


def test_confirm_previous_requires_exact_unstarted_operation(legacy, monkeypatch):
    import cache_migration as migration
    monkeypatch.setattr(migration, "rebuild", lambda _: (_ for _ in ()).throw(OSError()))
    with pytest.raises(OSError):
        run_migration(legacy)
    with monkeypatch.context() as keep:
        keep.setenv("CACHE_KEEP_LEGACY", "1")
        with pytest.raises(migration.Refused, match="unexpected legacy state"):
            migration.confirm_previous(legacy, "a"*40, "b"*64)
    with pytest.raises(ValueError):
        migration.confirm_previous(legacy, "a"*40, "c"*64)
    assert migration.confirm_previous(legacy, "a"*40, "b"*64) == "released"
    monkeypatch.undo()
    assert run_migration(legacy) == "migrated"
    with pytest.raises(ValueError):
        migration.confirm_previous(legacy, "a"*40, "b"*64)


def test_header_estimate_never_authorizes_change(legacy, monkeypatch):
    import cache_migration as migration
    assert migration.preflight(legacy, False) == "legacy"
    monkeypatch.setenv("CACHE_CHECK_ONLY", "1")
    with pytest.raises(ValueError):
        run_migration(legacy)
    monkeypatch.delenv("CACHE_CHECK_ONLY")
    assert run_migration(legacy) == "migrated"
    assert migration.preflight(legacy, False) == "incremental"


async def test_real_row_limit_after_switch(legacy):
    cache = MessageCache(str(legacy), artifact_enabled=False)
    await cache.initialize()
    try:
        for first in range(1, 100002, 5000):
            batch = [ExportedMessage(id=i, date="2026-03-01T12:00:00", text="row")
                     for i in range(first, min(first + 5000, 100002))]
            await cache.store_messages(42, batch)
        await cache.mark_id_range_checked(42, 1, 100005)
        await cache.mark_date_range_checked(42, "2026-03-01", "2026-03-02")
    finally:
        await cache.close()
    assert run_migration(legacy) == "migrated"
    await cache.initialize()
    try:
        assert await cache.count_messages(42, 1, 100005) == 100001
        assert await cache.evict_if_needed() == 1
        assert await cache.count_messages(42, 1, 100005) == 100000
        assert await cache.get_cached_ranges(42) == [[2, 100001]]
        assert await cache.get_coverage_ranges(42) == [[2, 100005]]
        assert await cache.get_cached_date_ranges(42) == []
        assert await cache.get_missing_ranges(42, 1, 100006) == [(1, 1), (100006, 100006)]
        assert await cache.count_messages(-1, 1, 10, topic_id=7) == 3
    finally:
        await cache.close()


def test_no_savings_on_bloated_source_blocks_switch(legacy, monkeypatch):
    import cache_migration as migration
    before, inode = rows(legacy), legacy.stat().st_ino
    rebuild = migration.rebuild

    def bloat(path):
        rebuild(path)
        with closing(sqlite3.connect(path)) as db:
            db.executescript("CREATE TABLE tmp(b); INSERT INTO tmp VALUES(zeroblob(2097152)); DROP TABLE tmp;")

    monkeypatch.setattr(migration, "rebuild", bloat)
    with pytest.raises(ValueError, match="no savings"):
        run_migration(legacy)
    assert rows(legacy) == before and legacy.stat().st_ino == inode


@pytest.mark.parametrize("decision", ["approved", "denied"])
def test_offline_command_requires_host_approval(legacy, monkeypatch, capsys, decision):
    import cache_migration as migration
    from cache_snapshot import DEADLINE
    token = DEADLINE.set(float("inf"))
    previous = os.umask(0o077)
    monkeypatch.setenv("CACHE_APPROVAL", "1")
    args = ["cache_migration.py", "a" * 40, "b" * 64, "90"]
    monkeypatch.setattr(sys, "argv", args)
    monkeypatch.setattr(migration, "APPROVAL_DIR", legacy.parent)
    (legacy.parent / decision).touch()
    try:
        args.append("--preflight")
        assert migration.main(legacy) == 0
        assert capsys.readouterr().out.strip() == "legacy"
        args.pop()
        assert migration.main(legacy) == int(decision == "denied")
        log = capsys.readouterr().out
        assert '"step": "await_host"' in log and '"saved_percent":' in log
        if decision == "denied":
            assert mode(legacy) == 0 and "approval denied" in log
            args.append("--confirm-previous")
            assert migration.main(legacy) == 0 and migration.load(legacy).phase == "released"
        else:
            assert mode(legacy) == 2 and migration.load(legacy).phase == "armed"
    finally:
        DEADLINE.reset(token)
        os.umask(previous)


def test_preflight_accounts_for_uncheckpointed_growth(legacy, monkeypatch):
    import cache_migration as migration
    from cache_snapshot import Refused

    monkeypatch.setenv("EXPORT_MIN_FREE_DISK_MB", "512")
    physical = legacy.stat().st_size
    with closing(sqlite3.connect(legacy)) as writer:
        writer.execute("PRAGMA wal_autocheckpoint=0")
        writer.execute("INSERT INTO cache_metadata VALUES('growth',zeroblob(2097152))")
        writer.commit()
        logical = writer.execute("PRAGMA page_count").fetchone()[0] * 8192
        assert logical > physical == legacy.stat().st_size
        wal = Path(f"{legacy}-wal").stat().st_size
        required = 4 * logical + wal + (512 << 20)
        usage = shutil.disk_usage(legacy.parent)
        monkeypatch.setattr(shutil, "disk_usage", lambda _: usage._replace(free=required - 1))
        with pytest.raises(Refused, match="space"):
            migration.preflight(legacy, False)
        monkeypatch.setattr(shutil, "disk_usage", lambda _: usage._replace(free=required))
        assert migration.preflight(legacy, False) == "legacy"
        assert legacy.stat().st_size == physical
        assert Path(f"{legacy}-wal").stat().st_size == wal


def test_preflight_rejects_unsupported_format_before_drain(legacy):
    import cache_migration as migration
    with closing(sqlite3.connect(legacy)) as db:
        db.executescript("PRAGMA journal_mode=DELETE; PRAGMA page_size=4096; VACUUM; PRAGMA journal_mode=WAL;")
    with pytest.raises(ValueError, match="format"):
        migration.preflight(legacy, False)


def test_damaged_backup_during_approval_blocks_replace(legacy, monkeypatch):
    import cache_migration as migration
    before = legacy.stat().st_ino
    emit = migration.event

    def corrupt(state, **details):
        emit(state, **details)
        if details.get("step") == "await_host":
            (state.work / "backup.db").write_bytes(b"damaged")
            (legacy.parent / "approved").touch()

    monkeypatch.setattr(migration, "event", corrupt)
    monkeypatch.setenv("CACHE_APPROVAL", "1")
    monkeypatch.setattr(migration, "APPROVAL_DIR", legacy.parent)
    with pytest.raises(ValueError, match="backup"):
        run_migration(legacy)
    assert legacy.stat().st_ino == before and mode(legacy) == 0


def test_repeated_denials_do_not_accumulate_staging_copies(legacy, monkeypatch):
    import cache_migration as migration
    monkeypatch.setenv("CACHE_APPROVAL", "1")
    monkeypatch.setattr(migration, "APPROVAL_DIR", legacy.parent)
    (legacy.parent / "denied").touch()
    for _ in range(3):
        with pytest.raises(ValueError, match="approval denied"):
            run_migration(legacy)
        state = migration.load(legacy)
        assert (state.work / "backup.db").exists()
        assert migration.confirm_previous(legacy, state.sha, state.worker) == "released"
        assert not list(state.root.glob("*/*.db"))


def test_interrupted_installed_comparison_can_resume(legacy):
    import cache_migration as migration
    before = rows(legacy)
    script = """
import os, signal, sys, pathlib, cache_migration as m, cache_snapshot
path = pathlib.Path(sys.argv[1])
def trace(frame, event, arg):
    if (frame.f_code is cache_snapshot.compare_rows.__code__ and event == "return"
            and m.load(path).phase == "installed"):
        sys.stderr.write("ready\\n")
        sys.stderr.flush()
        os.kill(os.getpid(), signal.SIGSTOP)
    return trace
sys.settrace(trace)
m.migrate(path, "a"*40, "b"*64)
"""
    stop_traced_process(script, legacy)
    state = migration.load(legacy)
    assert state.phase == "installed"
    assert run_migration(legacy) == "incremental"
    assert migration.load(legacy).phase == "armed"
    assert rows(legacy) == before


@pytest.mark.parametrize("version", ["3", "4"])
def test_worker_content_version_compatibility(legacy, version):
    with closing(sqlite3.connect(legacy)) as db:
        db.execute("UPDATE cache_metadata SET value=? WHERE key='canonical_content_version'", (version,))
        db.commit()
    before = rows(legacy)
    if version == "3":
        assert run_migration(legacy) == "migrated"
        assert run_migration(legacy) == "incremental"
    else:
        with pytest.raises(ValueError, match="versions"):
            run_migration(legacy)
        assert mode(legacy) == 0
    assert rows(legacy) == before


@pytest.mark.parametrize("phase", ["ready", "released"])
def test_reclaim_interrupted_copies_before_rechecking_space(legacy, monkeypatch, phase):
    import cache_migration as migration
    before = rows(legacy)

    def interrupted(*args):
        raise TimeoutError()

    with monkeypatch.context() as fault:
        fault.setattr(migration, "authorize", interrupted)
        with pytest.raises(TimeoutError):
            run_migration(legacy)
    state = migration.load(legacy)
    assert state.phase == "ready"
    if phase == "released":  # Crash after certification but before unlinking the copies.
        migration.record(state, "released")
    size = legacy.stat().st_size
    reserve = 512 << 20
    capacity = reserve + 4 * size
    monkeypatch.setenv("EXPORT_MIN_FREE_DISK_MB", "512")

    def usage(_):
        used = sum(p.stat().st_size for p in state.work.glob("*.db"))
        return shutil._ntuple_diskusage(capacity, used, capacity - used)

    monkeypatch.setattr(shutil, "disk_usage", usage)
    assert migration.preflight(legacy, False) == "pending"
    assert run_migration(legacy) == "migrated"
    assert not list(state.work.glob("*.db"))
    assert rows(legacy) == before


def test_interrupted_first_journal_write_recovers_only_empty_workdir(legacy, monkeypatch):
    import cache_migration as migration
    before = rows(legacy)

    def interrupted(*args):
        raise OSError("journal interrupted")

    with monkeypatch.context() as fault:
        fault.setattr(migration, "record", interrupted)
        with pytest.raises(OSError, match="journal interrupted"):
            run_migration(legacy)
    root = legacy.parent / ".cache-migration"
    work, = (child for child in root.iterdir() if child.is_dir())
    assert migration.preflight(legacy, False) == "legacy"
    unknown = work / "backup.db"
    unknown.touch(mode=0o600)
    with pytest.raises(ValueError, match="missing journal"):
        run_migration(legacy)
    unknown.unlink()
    assert run_migration(legacy) == "migrated"
    assert rows(legacy) == before


def test_growth_after_preflight_allows_verified_rollback(legacy, monkeypatch):
    import cache_migration as migration
    assert migration.preflight(legacy, False) == "legacy"
    monkeypatch.setenv("CACHE_TRIAL_MAX_BYTES", str(legacy.stat().st_size))
    with closing(sqlite3.connect(legacy)) as db:
        db.execute("INSERT INTO cache_metadata VALUES('growth',zeroblob(2097152))")
        db.commit()
    before = rows(legacy)
    with pytest.raises(ValueError, match="trial size"):
        run_migration(legacy)
    assert not list(legacy.parent.glob(".cache-migration/*/backup.db"))
    assert migration.confirm_previous(legacy, "a"*40, "b"*64) == "released"
    assert rows(legacy) == before
