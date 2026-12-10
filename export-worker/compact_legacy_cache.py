"""Offline maintenance for legacy message caches. Never called by the worker."""

import argparse
import os
import shutil
import sqlite3
from pathlib import Path


def compact(cache: Path, backup: Path) -> bool:
    if cache.resolve() == backup.resolve():
        raise ValueError("Cache and backup must be different files")
    source = sqlite3.connect(cache.resolve().as_uri() + "?mode=rw", uri=True, timeout=0)
    try:
        # Keep the database locked across the backup and VACUUM. Fail if another
        # process holds a conflicting lock rather than waiting on a live worker.
        source.execute("PRAGMA locking_mode=EXCLUSIVE")
        source.execute("BEGIN EXCLUSIVE")
        source.commit()
        tables = {row[0] for row in source.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        if not {"messages", "chat_meta", "chat_id_ranges"} <= tables:
            raise ValueError("Not a Telegram message cache")
        mode = source.execute("PRAGMA auto_vacuum").fetchone()[0]
        if mode == 2:
            return False
        pages = source.execute("PRAGMA page_count").fetchone()[0]
        page_size = source.execute("PRAGMA page_size").fetchone()[0]
        size = pages * page_size
        reserve = 64 * 1024 * 1024
        same_disk = cache.parent.stat().st_dev == backup.parent.stat().st_dev
        if shutil.disk_usage(cache.parent).free < (3 if same_disk else 2) * size + reserve:
            raise OSError("Not enough free space for SQLite rebuild")
        if not same_disk and shutil.disk_usage(backup.parent).free < size + reserve:
            raise OSError("Not enough free space for a backup and rebuild")

        # Never overwrite an existing backup or make cached text world-readable.
        fd = os.open(backup, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        os.close(fd)
        try:
            target = sqlite3.connect(backup)
            try:
                source.backup(target)
                if target.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
                    raise sqlite3.DatabaseError("Backup is not readable")
            finally:
                target.close()
        except BaseException:
            backup.unlink(missing_ok=True)
            raise
        source.execute("PRAGMA auto_vacuum=INCREMENTAL")
        source.execute("VACUUM")
        if source.execute("PRAGMA auto_vacuum").fetchone()[0] != 2:
            raise sqlite3.DatabaseError("Incremental vacuum was not enabled")
        if source.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise sqlite3.DatabaseError("Cache failed the integrity check; backup preserved")
        return True
    finally:
        source.close()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cache", type=Path)
    parser.add_argument("backup", type=Path)
    args = parser.parse_args()
    print("Cache compacted; backup retained" if compact(args.cache, args.backup) else "Already incremental")


if __name__ == "__main__":
    main()
