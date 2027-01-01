"""Offline checks. Never run schema migrations against the files being compared."""
import os
import re
import shutil
import sqlite3
import time
from contextlib import closing, contextmanager
from contextvars import ContextVar
from itertools import product, zip_longest
from pathlib import Path

from cache_schema import CACHE_SCHEMA

DEADLINE = ContextVar("deadline", default=float("inf"))
# MessageCache retains v3 because it added only optional content metadata.
VERSIONS = {"canonical_content_version": {"2", "3"}, "date_coverage_semantics_version": {"2"},
            "artifact_invalidation": {"1"}}


def remaining() -> float:
    return DEADLINE.get() - time.monotonic()


def check_time(*_args) -> None:
    if remaining() <= 0:
        raise TimeoutError("budget")


class Refused(ValueError):
    """Only these fixed reason codes may be logged."""


def require(ok, reason: str) -> None:
    if not ok:
        raise Refused(reason)


@contextmanager
def database(path: Path, *, immutable=False):
    check_time()
    options = "?mode=ro&immutable=1" if immutable else "?mode=rw"
    with closing(sqlite3.connect(path.as_uri() + options, uri=True, timeout=0)) as db:
        db.set_progress_handler(lambda: remaining() <= 0, 10000)
        db.execute("PRAGMA trusted_schema=OFF")
        if not immutable:
            db.execute("PRAGMA journal_mode").fetchone()
            db.execute("PRAGMA locking_mode=EXCLUSIVE")
            db.execute("BEGIN EXCLUSIVE")
            db.commit()
        yield db


def checkpoint(db: sqlite3.Connection) -> None:
    require(db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone() == (0, 0, 0), "checkpoint")


def pragma(db: sqlite3.Connection, name: str):
    return db.execute(f"PRAGMA {name}").fetchone()[0]


def objects(db: sqlite3.Connection) -> dict:
    return {(kind, name): sql for kind, name, sql in db.execute(
        "SELECT type, name, sql FROM sqlite_schema ORDER BY name"
    )}


def columns(db: sqlite3.Connection, table: str) -> dict:
    return {name: fields for _, name, *fields in db.execute(f'PRAGMA table_xinfo("{table}")')}


def sql_tokens(sql: str) -> tuple:
    parts = re.findall(r"""'(?:''|[^'])*'|"(?:""|[^"])*"|`(?:``|[^`])*`|\[[^]]*\]|[\w$]+|[^\s]""", sql)
    return tuple(part if part.startswith(("'", '"', "`", "[")) else part.lower() for part in parts)


def message_layouts(template: str) -> set:
    # MessageCache appends whichever of the last three columns were missing,
    # in declaration order, before the table-level primary key.
    columns, key = template.rsplit("PRIMARY KEY", 1)
    prefix, *optional = columns.rstrip().removesuffix(",").rsplit(",", 3)
    layouts = set()
    for missing in product((False, True), repeat=len(optional)):
        ordered = [column for _, column in sorted(zip(missing, optional), key=lambda item: item[0])]
        layouts.add(sql_tokens(",".join([prefix, *ordered, "PRIMARY KEY" + key])))
    return layouts


with closing(sqlite3.connect(":memory:")) as model:
    model.executescript(CACHE_SCHEMA)
    SCHEMA = objects(model)
    TABLES = {name: columns(model, name) for kind, name in SCHEMA if kind == "table"}

TABLE_SQL = {key: {sql_tokens(sql)} for key, sql in SCHEMA.items() if key[0] == "table"}
TABLE_SQL[("table", "messages")] = message_layouts(SCHEMA[("table", "messages")])


def inspect_cache(db: sqlite3.Connection) -> int:
    actual = objects(db)
    require(actual.keys() == SCHEMA.keys(), "schema objects")
    for table, expected in TABLES.items():
        require(columns(db, table) == expected, "columns")
    for key, sql in SCHEMA.items():
        if key[0] == "table":
            require(sql_tokens(actual[key]) in TABLE_SQL[key], "table schema")
        if key[0] == "index":
            require(actual[key] == sql, "index")
    metadata = dict(db.execute("SELECT key,value FROM cache_metadata"))
    require(all(metadata.get(key) in allowed for key, allowed in VERSIONS.items()), "versions")
    require(pragma(db, "page_size") == 8192 and pragma(db, "journal_mode") == "wal", "format")
    mode = pragma(db, "auto_vacuum")
    require(mode in (0, 2), "vacuum mode")
    return mode


def integrity(db: sqlite3.Connection) -> None:
    require(db.execute("PRAGMA integrity_check").fetchall() == [("ok",)], "integrity")
    require(db.execute("PRAGMA foreign_key_check").fetchone() is None, "foreign keys")


def compare_rows(left, right, table: str) -> int:
    fields = TABLES[table]
    order = sorted((info[3], name) for name, info in fields.items() if info[3])
    sql = f"SELECT {','.join(fields)} FROM {table} ORDER BY " + ",".join(name for _, name in order)
    count = 0
    for a, b in zip_longest(left.execute(sql), right.execute(sql)):
        require(a == b and all(type(x) is type(y) for x, y in zip(a, b)), table)
        count += 1
    return count


def compare(left, right, target_mode: int) -> dict:
    # The source was inspected live or is its verified, digest-matched backup.
    # An immutable SQLite reader always reports DELETE, even for WAL files.
    require(pragma(left, "auto_vacuum") == 0 and inspect_cache(right) == target_mode, "mode")
    integrity(right)
    require(objects(left) == objects(right), "schema changed")
    for name in ("application_id", "user_version"):
        require(pragma(left, name) == pragma(right, name), name)
    return {table: compare_rows(left, right, table) for table in TABLES}


def space(path: Path, size: int, copies: int) -> int:
    reserve = max(512, int(os.environ.get("EXPORT_MIN_FREE_DISK_MB", 512))) << 20
    wal = Path(f"{path}-wal")
    required = size * copies + reserve + (wal.stat().st_size if wal.exists() else 0)
    free = shutil.disk_usage(path.parent).free
    require(free >= required and os.statvfs(path.parent).f_favail >= 16, "space")
    return free


def rebuild(path: Path) -> None:
    with database(path) as db:
        db.execute("PRAGMA auto_vacuum=INCREMENTAL")
        db.execute("VACUUM")
        checkpoint(db)
