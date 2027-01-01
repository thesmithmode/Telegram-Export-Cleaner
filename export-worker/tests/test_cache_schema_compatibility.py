import itertools
import sqlite3
from contextlib import closing
from pathlib import Path

import pytest

from cache_schema import CACHE_SCHEMA
from cache_snapshot import Refused, inspect_cache


EXTRA = {
    "formatted_line": "formatted_line TEXT",
    "filter_text": "filter_text    TEXT",
    "format_version": "format_version INTEGER NOT NULL DEFAULT 0",
}


@pytest.fixture
def schemas():
    return {"legacy": Path(__file__).with_name("cache_0dacd792.sql").read_text(encoding="utf-8"),
            "current": CACHE_SCHEMA}


def make_cache(path, schema, mode, initial=(), change=None):
    for name, definition in EXTRA.items():
        if name not in initial:
            assert definition in schema
            schema = schema.replace(f"{definition},", "")
    if change:
        assert change[0] in schema
        schema = schema.replace(*change)
    with closing(sqlite3.connect(path)) as db:
        db.execute("PRAGMA page_size=8192")
        db.execute(f"PRAGMA auto_vacuum={mode}")
        db.executescript(schema)
        for name, definition in EXTRA.items():
            if name not in initial:
                db.execute(f"ALTER TABLE messages ADD COLUMN {definition}")
        db.executemany("INSERT INTO cache_metadata VALUES(?, ?)", [
            ("canonical_content_version", "3"),
            ("date_coverage_semantics_version", "2"),
            ("artifact_invalidation", "1"),
        ])
        db.commit()
        return inspect_cache(db)


@pytest.mark.parametrize("mode", [0, 2])
@pytest.mark.parametrize("initial", [tuple(name for name, present in zip(EXTRA, bits) if present)
                                    for bits in itertools.product((False, True), repeat=3)])
def test_known_schema_and_legacy_alters(tmp_path, schemas, mode, initial):
    for name, schema in schemas.items():
        assert make_cache(tmp_path / f"{name}.db", schema, mode, initial) == mode


@pytest.mark.parametrize("mode", [0, 2])
@pytest.mark.parametrize("change", [
    ("data      BLOB    NOT NULL,", "data      BLOB    NOT NULL CHECK(length(data) > 0),"),
    ("key   TEXT PRIMARY KEY,", "key   TEXT COLLATE NOCASE PRIMARY KEY,"),
    ("PRIMARY KEY (chat_id, topic_id, msg_id)\n            );", "PRIMARY KEY (chat_id, topic_id, msg_id)\n            ) STRICT;"),
], ids=["check", "collate", "strict"])
def test_unknown_table_schema_refused(tmp_path, schemas, mode, change):
    for name, schema in schemas.items():
        with pytest.raises(Refused, match="table schema"):
            make_cache(tmp_path / f"{name}.db", schema, mode, tuple(EXTRA), change)
