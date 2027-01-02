
import errno
import os
import sqlite3
import time
import pytest
import asyncio
from functools import partial
from .redis_fixture import redis_client

import aiosqlite

from models import ExportedMessage, MessageEntity
from message_cache import MessageCache, _CHAT_META_SIZE_SELECT_SQL
from text_format import EXPORT_TEXT_FORMAT_VERSION

def _make_msg(msg_id: int, text: str = "", date: str = "2025-01-01T00:00:00") -> ExportedMessage:
    return ExportedMessage(id=msg_id, type="message", date=date, text=text or f"msg_{msg_id}")

def _make_messages(ids) -> list[ExportedMessage]:
    return [_make_msg(i) for i in ids]

@pytest.fixture
async def cache(tmp_path):
    c = MessageCache(
        db_path=str(tmp_path / "test_cache.db"),
        max_disk_bytes=10 * 1024 * 1024,  # 10 MB — won't evict during normal tests
        max_messages_per_chat=1000,
        ttl_seconds=3600,
    )


    await c.initialize()
    yield c
    await c.close()


@pytest.mark.asyncio
async def test_slow_redis_publish_does_not_block_another_write_to_same_chat(cache, monkeypatch, redis_client):
    publishing = asyncio.Event()
    release = asyncio.Event()

    cache.redis_client = redis_client
    publish_ranges = cache._publish_cache_ranges_to_redis

    async def publish(chat_id):
        if not publishing.is_set():
            publishing.set()
            await release.wait()
        await publish_ranges(chat_id)

    monkeypatch.setattr(cache, "_publish_cache_ranges_to_redis", publish)
    first = asyncio.create_task(cache.store_messages(123, _make_messages([1])))
    try:
        await asyncio.wait_for(publishing.wait(), timeout=3)
        assert await asyncio.wait_for(cache.store_messages(123, _make_messages([2])), timeout=3) == 1
        assert [m.id for m in await cache.get_messages(123, 1, 2)] == [1, 2]
        assert not first.done()
    finally:
        release.set()
        await first
    assert await redis_client.get("cache:ranges:123") == "[[1,2]]"


@pytest.mark.asyncio
async def test_writer_and_read_pool_have_30_second_busy_timeout(tmp_path, monkeypatch):
    monkeypatch.setattr("message_cache.settings.CACHE_READ_POOL_SIZE", 2)
    monkeypatch.setattr("message_cache.settings.CACHE_VACUUM_PAGE_SIZE_ON_START", False)
    cache = MessageCache(db_path=str(tmp_path / "busy-timeout.db"))
    await cache.initialize()
    try:
        async with cache._db.execute("PRAGMA busy_timeout") as cursor:
            assert (await cursor.fetchone())[0] >= 30000
        assert len(cache._read_conns) == 2
        for conn in cache._read_conns:
            async with conn.execute("PRAGMA busy_timeout") as cursor:
                assert (await cursor.fetchone())[0] >= 30000
    finally:
        await cache.close()


@pytest.mark.asyncio
async def test_cache_connection_closes_when_busy_timeout_setup_fails(monkeypatch):
    import message_cache as cache_module

    opened = []

    def guarded_connection(*args, **kwargs):
        connection = sqlite3.Connection(*args, check_same_thread=False, **kwargs)
        connection.set_authorizer(
            lambda action, name, *_: sqlite3.SQLITE_DENY
            if action == sqlite3.SQLITE_PRAGMA and name == "busy_timeout" else sqlite3.SQLITE_OK
        )
        opened.append(connection)
        return connection

    monkeypatch.setattr(aiosqlite, "connect", partial(aiosqlite.connect, factory=guarded_connection))
    with pytest.raises(sqlite3.DatabaseError, match="not authorized"):
        await cache_module._connect_cache_db(":memory:")
    [connection] = opened
    with pytest.raises(sqlite3.ProgrammingError, match="closed"):
        connection.execute("SELECT 1")


@pytest.mark.asyncio
async def test_cache_round_trip_preserves_pre_and_custom_emoji_metadata(tmp_path, monkeypatch):
    monkeypatch.setattr("message_cache.settings.CACHE_VACUUM_PAGE_SIZE_ON_START", False)
    cache = MessageCache(db_path=str(tmp_path / "entity-metadata.db"))
    await cache.initialize()
    try:
        message = _make_msg(1, text="code🙂")
        message.text_entities = [
            MessageEntity(type="pre", offset=0, length=4, language="python"),
            MessageEntity(type="custom_emoji", offset=4, length=2, custom_emoji_id=987654321),
        ]
        await cache.store_messages(123, [message])
        restored = (await cache.get_messages(123, 1, 1))[0]
        assert restored.text_entities[0].language == "python"
        assert restored.text_entities[1].custom_emoji_id == 987654321
    finally:
        await cache.close()


@pytest.mark.asyncio
async def test_old_entity_rows_remain_readable_and_normal_update_adds_metadata(tmp_path, monkeypatch):
    monkeypatch.setattr("message_cache.settings.CACHE_VACUUM_PAGE_SIZE_ON_START", False)
    db_path = str(tmp_path / "old-entity-metadata.db")
    first = MessageCache(db_path=db_path)
    await first.initialize()
    try:
        legacy = _make_msg(1, text="code🙂")
        legacy.text_entities = [
            MessageEntity(type="pre", offset=0, length=4),
            MessageEntity(type="custom_emoji", offset=4, length=2),
        ]
        await first.store_messages(123, [legacy])
    finally:
        await first.close()

    reopened = MessageCache(db_path=db_path)
    await reopened.initialize()
    try:
        old_row = (await reopened.get_messages(123, 1, 1))[0]
        assert old_row.text_entities[0].language is None
        assert old_row.text_entities[1].custom_emoji_id is None

        updated = _make_msg(1, text="code🙂")
        updated.text_entities = [
            MessageEntity(type="pre", offset=0, length=4, language="python"),
            MessageEntity(type="custom_emoji", offset=4, length=2, custom_emoji_id=987654321),
        ]
        await reopened.store_messages(123, [updated])
        current = (await reopened.get_messages(123, 1, 1))[0]
        assert current.text_entities[0].language == "python"
        assert current.text_entities[1].custom_emoji_id == 987654321
    finally:
        await reopened.close()

class TestStoreAndRetrieve:

    @pytest.mark.asyncio
    async def test_incremental_size_for_new_batches_and_exact_recount_for_edits(self, cache):
        async def check_totals():
            async with cache._db.execute(_CHAT_META_SIZE_SELECT_SQL, (123, 7)) as cur:
                expected = await cur.fetchone()
            async with cache._db.execute(
                "SELECT msg_count, size_bytes FROM chat_meta WHERE chat_id=123 AND topic_id=7"
            ) as cur:
                assert await cur.fetchone() == expected

        await cache.store_messages(123, _make_messages([51, 52]), topic_id=8)
        await cache.store_messages(123, _make_messages([100, 101]), topic_id=7)
        statements = []
        await cache._db.set_trace_callback(statements.append)
        try:
            for start in range(90, 0, -10):
                await cache.store_messages(123, [_make_msg(i, "Текст 🌍") for i in range(start, start + 10)],
                                           topic_id=7)
            await cache.store_messages(123, _make_messages([103, 102]), topic_id=7)
        finally:
            await cache._db.set_trace_callback(None)
        assert any("INSERT" in sql.upper() for sql in statements)
        recount = _CHAT_META_SIZE_SELECT_SQL.split("WHERE")[0].strip()
        assert not any(recount in sql for sql in statements)
        await check_totals()
        await cache.store_messages(123, [_make_msg(52, "edited"), _make_msg(104)], topic_id=7)
        await check_totals()
        await cache.store_messages(123, [_make_msg(105), _make_msg(105, "آخر")], topic_id=7)
        await check_totals()
        await cache._db.execute("DELETE FROM chat_meta WHERE chat_id=123 AND topic_id=7")
        await cache._db.commit()
        await cache.store_messages(123, [_make_msg(106)], topic_id=7)
        await check_totals()

    @pytest.mark.asyncio
    async def test_store_and_retrieve_messages(self, cache):
        messages = _make_messages([1, 2, 3, 4, 5])
        stored = await cache.store_messages(123, messages)
        assert stored == 5

        retrieved = await cache.get_messages(123, 1, 5)
        assert len(retrieved) == 5
        assert [m.id for m in retrieved] == [1, 2, 3, 4, 5]
        assert retrieved[0].text == "msg_1"

    @pytest.mark.asyncio
    async def test_retrieve_partial_range(self, cache):
        await cache.store_messages(123, _make_messages([1, 2, 3, 4, 5]))
        retrieved = await cache.get_messages(123, 2, 4)
        assert [m.id for m in retrieved] == [2, 3, 4]

    @pytest.mark.asyncio
    async def test_retrieve_empty_chat(self, cache):
        retrieved = await cache.get_messages(999, 1, 100)
        assert retrieved == []

    @pytest.mark.asyncio
    async def test_store_overwrites_duplicates(self, cache):
        msg_v1 = _make_msg(1, text="version 1")
        msg_v2 = _make_msg(1, text="version 2")
        await cache.store_messages(123, [msg_v1])
        await cache.store_messages(123, [msg_v2])

        retrieved = await cache.get_messages(123, 1, 1)
        assert len(retrieved) == 1
        assert retrieved[0].text == "version 2"

    @pytest.mark.asyncio
    @pytest.mark.parametrize("old_version", ["1", "unknown"])
    async def test_legacy_canonical_cache_is_invalidated_once(self, tmp_path, old_version):
        db_path = str(tmp_path / "legacy_content.db")
        first = MessageCache(db_path=db_path)
        await first.initialize()
        await first.store_messages(123, [_make_msg(1, text="legacy")])
        await first._db.execute(
            "UPDATE cache_metadata SET value=? WHERE key='canonical_content_version'", (old_version,)
        )
        await first._db.commit()
        await first.close()

        migrated = MessageCache(db_path=db_path)
        await migrated.initialize()
        try:
            assert await migrated.get_messages(123, 1, 1) == []
            assert await migrated.get_cached_ranges(123) == []
            assert await migrated.get_coverage_ranges(123) == []
            assert await migrated.get_missing_ranges(123, 1, 1) == [(1, 1)]
        finally:
            await migrated.close()

        reopened = MessageCache(db_path=db_path)
        await reopened.initialize()
        try:
            await reopened.store_messages(123, [_make_msg(2, text="new")])
        finally:
            await reopened.close()

        final = MessageCache(db_path=db_path)
        await final.initialize()
        try:
            assert [msg.id for msg in await final.get_messages(123, 1, 2)] == [2]
        finally:
            await final.close()

    @pytest.mark.asyncio
    @pytest.mark.parametrize("version", ["2", "3"])
    async def test_optional_metadata_preserves_text_and_checked_gaps(self, tmp_path, version, redis_client):
        db_path = str(tmp_path / "metadata.db")
        first = MessageCache(db_path=db_path)
        await first.initialize()
        try:
            await first.store_messages(123, [_make_msg(1, text="cached")])
            await first.mark_id_range_checked(123, 2, 5)
            await first._db.execute(
                "UPDATE cache_metadata SET value=? WHERE key='canonical_content_version'", (version,)
            )
            await first._db.commit()
        finally:
            await first.close()

        reopened = MessageCache(db_path=db_path)
        reopened.redis_client = redis_client
        await redis_client.set("cache:ranges:123", "[[1,1]]")
        await reopened.initialize()
        try:
            assert [msg.text for msg in await reopened.get_messages(123, 1, 5)] == ["cached"]
            assert await reopened.get_cached_ranges(123) == [[1, 1]]
            assert await reopened.get_missing_ranges(123, 1, 5) == []
            assert await redis_client.get("cache:ranges:123") == "[[1,1]]"
            assert not any(cmd[0] == "DEL" for cmd in redis_client.commands)
        finally:
            await reopened.close()

    @pytest.mark.asyncio
    @pytest.mark.parametrize("version,keep", [
        ("1", False), ("2", True), ("3", True),
    ])
    async def test_version_migration_handles_artifact_only_partial_state(self, tmp_path, version, keep):
        from pathlib import Path

        options = dict(
            db_path=str(tmp_path / "partial_content.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_enabled=True,
            artifact_min_bytes=1,
        )
        source = tmp_path / "export.txt"
        source.write_bytes(b"cached")
        first = MessageCache(**options)
        await first.initialize()
        try:
            saved = await first.save_full_export_artifact(123, 0, 1, 1, str(source))
            assert saved is not None
            artifact_path = Path(saved[0])
            assert artifact_path.read_bytes() == b"cached"
            await first._db.execute(
                "UPDATE cache_metadata SET value=? WHERE key='canonical_content_version'", (version,)
            )
            await first._db.commit()
        finally:
            await first.close()

        migrated = MessageCache(**options)
        await migrated.initialize()
        try:
            async with migrated._db.execute("SELECT COUNT(*) FROM export_artifacts") as cur:
                assert (await cur.fetchone())[0] == int(keep)
            assert artifact_path.exists() == keep
            assert await migrated.get_full_export_artifact(123, 0, 1, 1) == (saved if keep else None)
            if keep:
                assert artifact_path.read_bytes() == b"cached"
        finally:
            await migrated.close()

    @pytest.mark.asyncio
    async def test_version_migration_invalidates_redis_range_hints(self, tmp_path, redis_client):
        db_path = str(tmp_path / "redis_hint_content.db")
        first = MessageCache(db_path=db_path)
        await first.initialize()
        await first.store_messages(-100123, [_make_msg(1, text="legacy")])
        await first._db.execute(
            "UPDATE cache_metadata SET value='1' WHERE key='canonical_content_version'"
        )
        await first._db.commit()
        await first.close()

        await redis_client.set("canonical:-100123", "public_chat")
        keys = ("cache:ranges:-100123", "cache:ranges:public_chat")
        await redis_client.mset(dict.fromkeys(keys, "[[1,1]]"))
        migrated = MessageCache(db_path=db_path)
        migrated.redis_client = redis_client
        await migrated.initialize()
        try:
            assert redis_client.only_command("DEL") == keys
            assert await redis_client.exists(*keys) == 0
        finally:
            await migrated.close()

class TestCachedRanges:

    @pytest.mark.asyncio
    async def test_get_cached_ranges_empty(self, cache):
        ranges = await cache.get_cached_ranges(999)
        assert ranges == []

    @pytest.mark.asyncio
    async def test_get_cached_ranges_after_store(self, cache):
        await cache.store_messages(123, _make_messages([1, 2, 3, 4, 5]))
        ranges = await cache.get_cached_ranges(123)
        assert ranges == [[1, 5]]

    @pytest.mark.asyncio
    async def test_get_cached_ranges_disjoint(self, cache):
        await cache.store_messages(123, _make_messages([1, 2, 3]))
        await cache.store_messages(123, _make_messages([10, 11, 12]))
        ranges = await cache.get_cached_ranges(123)
        assert ranges == [[1, 3], [10, 12]]

    @pytest.mark.asyncio
    async def test_ranges_merge_adjacent(self, cache):
        await cache.store_messages(123, _make_messages([1, 2, 3]))
        await cache.store_messages(123, _make_messages([4, 5, 6]))
        ranges = await cache.get_cached_ranges(123)
        assert ranges == [[1, 6]]

    @pytest.mark.asyncio
    async def test_ranges_merge_overlapping(self, cache):
        await cache.store_messages(123, _make_messages([1, 2, 3, 4, 5]))
        await cache.store_messages(123, _make_messages([3, 4, 5, 6, 7, 8]))
        ranges = await cache.get_cached_ranges(123)
        assert ranges == [[1, 8]]

class TestMissingRanges:

    @pytest.mark.asyncio
    async def test_get_missing_ranges_no_cache(self, cache):
        missing = await cache.get_missing_ranges(999, 1, 1000)
        assert missing == [(1, 1000)]

    @pytest.mark.asyncio
    async def test_get_missing_ranges_partial(self, cache):
        await cache.store_messages(123, _make_messages(range(300, 501)))
        missing = await cache.get_missing_ranges(123, 1, 1000)
        assert missing == [(1, 299), (501, 1000)]

    @pytest.mark.asyncio
    async def test_get_missing_ranges_full_cache(self, cache):
        await cache.store_messages(123, _make_messages(range(1, 101)))
        missing = await cache.get_missing_ranges(123, 1, 100)
        assert missing == []

    @pytest.mark.asyncio
    async def test_get_missing_ranges_multiple_gaps(self, cache):
        await cache.store_messages(123, _make_messages(range(10, 21)))
        await cache.store_messages(123, _make_messages(range(50, 61)))
        missing = await cache.get_missing_ranges(123, 1, 100)
        assert missing == [(1, 9), (21, 49), (61, 100)]

    @pytest.mark.asyncio
    async def test_checked_empty_gap_is_not_reported_again(self, cache):
        await cache.store_messages(123, _make_messages(range(10, 21)))
        await cache.mark_id_range_checked(123, 21, 49)
        await cache.store_messages(123, _make_messages(range(50, 61)))

        missing = await cache.get_missing_ranges(123, 10, 60)

        assert missing == []
        assert await cache.get_cached_ranges(123) == [[10, 20], [50, 60]]
        assert await cache.get_coverage_ranges(123) == [[10, 60]]

    @pytest.mark.asyncio
    async def test_checked_sparse_gap_keeps_visible_ranges_separate(self, cache):
        await cache.store_messages(123, _make_messages(range(10, 21)))
        await cache.store_messages(123, [_make_msg(35)])
        await cache.mark_id_range_checked(123, 21, 49)
        await cache.store_messages(123, _make_messages(range(50, 61)))

        missing = await cache.get_missing_ranges(123, 10, 60)

        assert missing == []
        assert await cache.get_cached_ranges(123) == [[10, 20], [35, 35], [50, 60]]
        assert await cache.get_coverage_ranges(123) == [[10, 60]]


@pytest.mark.asyncio
class TestExportLines:

    async def test_iter_export_lines_matches_existing_txt_shape(self, cache):
        await cache.store_messages(
            123,
            [
                _make_msg(1, text="Keep\r\nline", date="2026-06-09T12:00:00"),
                _make_msg(2, text="Drop", date="2026-06-09T12:01:00"),
            ],
        )

        lines = [
            line async for line in cache.iter_export_lines(
                123, 1, 2, include_keywords=["keep"], exclude_keywords=[]
            )
        ]

        assert lines == ["20260609 Keep line"]

    async def test_concurrent_edit_wins_over_legacy_format_backfill(self, cache):
        # A read cursor can outlive a second transaction replacing the same row.
        await cache.store_messages(123, [_make_msg(1, text="First draft")], topic_id=7)
        await cache._db.execute("UPDATE messages SET format_version=0, formatted_line=NULL, filter_text=NULL")
        await cache._db.commit()
        async def wait_for_writer():
            while not cache._write_lock._waiters:
                await asyncio.sleep(0)

        async def read(**kwargs):
            return [line async for line in cache.iter_export_lines(123, 1, 1, topic_id=7, **kwargs)]

        async with cache._write_transaction():
            first = asyncio.create_task(read())
            await asyncio.wait_for(wait_for_writer(), 5)  # _touch is first in the FIFO.
        # Reacquire behind _touch, before the reader can write its derived fields.
        async with cache._write_transaction():
            await asyncio.wait_for(wait_for_writer(), 5)  # Now blocked in backfill.
            await cache.store_messages(123, [_make_msg(1, text="Final revision")], topic_id=7)
        assert await asyncio.wait_for(first, 5) == ["20250101 First draft"]
        # The first stream can validly serve its earlier snapshot. Future ones must agree
        # with the new canonical message, including inclusion and exclusion filters.
        assert (await cache.get_messages(123, 1, 1, topic_id=7))[0].text == "Final revision"
        assert await read() == ["20250101 Final revision"]
        assert await read(include_keywords=["revision"]) == ["20250101 Final revision"]
        assert await read(include_keywords=["draft"]) == []

    async def test_older_export_lines_are_rebuilt_from_canonical_telegram_entities(self, cache):
        from models import MessageEntity

        msg = _make_msg(7, text="Code example")
        msg.text_entities = [MessageEntity(type="bank_card", offset=5, length=7)]
        await cache.store_messages(123, [msg])
        await cache._db.execute(
            "UPDATE messages SET formatted_line=?, filter_text=?, format_version=1",
            ("20250101 Code example", "code example"),
        )
        await cache._db.commit()
        assert [line async for line in cache.iter_export_lines(123)] == ["20250101 Code [CARD]"]
        assert [line async for line in cache.iter_export_lines(123, include_keywords=["example"])] == []
        assert (await cache.get_messages(123, 7, 7))[0].text == "Code example"

    async def test_reopening_keeps_canonical_rows_but_retires_old_format_artifact(self, tmp_path):
        from pathlib import Path

        opts = dict(db_path=str(tmp_path / "cache.db"), artifact_dir=str(tmp_path / "artifacts"),
                    artifact_enabled=True, artifact_min_bytes=1)
        old = MessageCache(**opts)
        source = tmp_path / "source.txt"
        source.write_text("legacy-formatted fixture")
        await old.initialize()
        try:
            await old.store_messages(123, [_make_msg(7, text="canonical")])
            saved = await old.save_full_export_artifact(123, 0, 7, 1, str(source))
            assert saved and Path(saved[0]).is_file()
            await old._db.execute("UPDATE export_artifacts SET format_version=1")
            await old._db.commit()
        finally:
            await old.close()

        current = MessageCache(**opts)
        await current.initialize()
        try:
            assert await current.get_full_export_artifact(123, 0, 7, 1) is None
            assert not Path(saved[0]).exists()
            assert await current._artifact_total_bytes() == 0
            assert [m.text for m in await current.get_messages(123, 7, 7)] == ["canonical"]
        finally:
            await current.close()

    async def test_iter_export_lines_backfills_legacy_rows(self, tmp_path):
        db_path = str(tmp_path / "legacy_lines.db")
        c = MessageCache(db_path=db_path)
        await c.initialize()
        try:
            await c.store_messages(123, [_make_msg(1, text="Legacy")])
            await c._db.execute(
                "UPDATE messages SET formatted_line=NULL, filter_text=NULL, format_version=0"
            )
            await c._db.commit()

            lines = [line async for line in c.iter_export_lines(123, 1, 1)]

            assert lines == ["20250101 Legacy"]
            async with c._db.execute(
                "SELECT formatted_line, filter_text, format_version FROM messages"
            ) as cur:
                row = await cur.fetchone()
            assert row[0] == "20250101 Legacy"
            assert row[1] == "legacy"
            assert row[2] == EXPORT_TEXT_FORMAT_VERSION
        finally:
            await c.close()

    async def test_iter_export_lines_date_path_rejects_corrupt_legacy_row(
        self, cache, caplog
    ):
        await cache._db.execute(
            """
            INSERT INTO messages(
                chat_id, topic_id, msg_id, msg_ts, data,
                formatted_line, filter_text, format_version
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (123, 0, 1, 1735689600, b"not-msgpack", None, None, 0),
        )
        await cache._db.commit()

        with pytest.raises(RuntimeError, match="corrupt cached message"):
            [
                line async for line in cache.iter_export_lines(
                    123,
                    from_date="2025-01-01",
                    to_date="2025-01-01",
                )
            ]

        async with cache._db.execute(
            "SELECT format_version FROM messages WHERE chat_id=? AND msg_id=?",
            (123, 1),
        ) as cur:
            row = await cur.fetchone()
        assert row[0] == 0

    async def test_schema_migration_adds_legacy_export_columns(self, tmp_path):
        db_path = str(tmp_path / "legacy_schema.db")
        c = MessageCache(db_path=db_path)
        c._db = await aiosqlite.connect(db_path)
        try:
            await c._db.executescript(
                """
                CREATE TABLE messages (
                    chat_id INTEGER NOT NULL,
                    topic_id INTEGER NOT NULL DEFAULT 0,
                    msg_id INTEGER NOT NULL,
                    msg_ts INTEGER NOT NULL,
                    data BLOB NOT NULL,
                    PRIMARY KEY (chat_id, topic_id, msg_id)
                );
                CREATE TABLE chat_id_ranges (
                    chat_id INTEGER NOT NULL,
                    topic_id INTEGER NOT NULL DEFAULT 0,
                    min_id INTEGER NOT NULL,
                    max_id INTEGER NOT NULL,
                    PRIMARY KEY (chat_id, topic_id, min_id)
                );
                CREATE TABLE chat_id_coverage_ranges (
                    chat_id INTEGER NOT NULL,
                    topic_id INTEGER NOT NULL DEFAULT 0,
                    min_id INTEGER NOT NULL,
                    max_id INTEGER NOT NULL,
                    checked_at REAL NOT NULL DEFAULT 0,
                    PRIMARY KEY (chat_id, topic_id, min_id)
                );
                """
            )
            await c._db.execute(
                "INSERT INTO chat_id_ranges(chat_id, topic_id, min_id, max_id) VALUES (?,?,?,?)",
                (123, 0, 1, 3),
            )
            await c._db.commit()

            await c._migrate_schema_if_needed()
            await c._db.commit()

            async with c._db.execute("PRAGMA table_info(messages)") as cur:
                columns = {row[1] for row in await cur.fetchall()}
            assert {"formatted_line", "filter_text", "format_version"}.issubset(columns)

            async with c._db.execute(
                "SELECT min_id, max_id FROM chat_id_coverage_ranges WHERE chat_id=?",
                (123,),
            ) as cur:
                row = await cur.fetchone()
            assert row == (1, 3)
        finally:
            await c.close()

    async def test_schema_migration_without_db_is_noop(self):
        c = MessageCache(enabled=False)

        await c._migrate_schema_if_needed()


@pytest.mark.asyncio
class TestExportArtifacts:

    async def test_uninitialized_artifact_and_eviction_paths_are_noops(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "noop.db"),
            enabled=False,
            artifact_enabled=True,
        )

        assert await c._artifact_total_bytes() == 0
        assert await c.get_full_export_artifact(1, 0, 1, 1) is None
        assert await c.save_full_export_artifact(1, 0, 1, 1, str(tmp_path / "missing")) is None
        assert await c.evict_artifacts_if_needed() == 0
        await c._refresh_chat_meta(1, 0)
        await c._touch(1, 0)
        assert await c._evict_impl() == 0

    async def test_artifact_path_safety_and_unlink_edges(self, tmp_path, caplog):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_paths.db"),
            artifact_dir=str(tmp_path / "artifacts"),
        )
        await c.initialize()
        try:
            root = c._artifact_root()
            root.mkdir(parents=True, exist_ok=True)
            safe_path = root / "safe.txt"
            outside_path = tmp_path / "outside.txt"

            assert c._is_artifact_path_safe(str(safe_path)) is True
            assert c._is_artifact_path_safe(str(outside_path)) is False

            with caplog.at_level("WARNING"):
                c._unlink_artifact_file(str(outside_path))
            assert outside_path.exists() is False
            assert any("outside root" in r.message for r in caplog.records)

            c._unlink_artifact_file(str(safe_path))

            safe_path.mkdir()
            with caplog.at_level("WARNING"):
                assert c._unlink_artifact_file(str(safe_path)) is False
            assert safe_path.is_dir()
            assert any("Failed to unlink export artifact" in r.message for r in caplog.records)
        finally:
            await c.close()

    async def test_orphan_artifact_cleanup_edges(self, tmp_path, monkeypatch, caplog):
        disabled = MessageCache(enabled=False)
        assert await disabled._cleanup_orphan_artifacts() == 0

        missing_root = MessageCache(
            db_path=str(tmp_path / "missing_root.db"),
            artifact_dir=str(tmp_path / "missing_artifacts"),
        )
        await missing_root.initialize()
        try:
            assert await missing_root._cleanup_orphan_artifacts() == 0
        finally:
            await missing_root.close()

        c = MessageCache(
            db_path=str(tmp_path / "orphan_cleanup.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        try:
            root = c._artifact_root()
            root.mkdir(parents=True, exist_ok=True)

            active = root / "active.txt"
            active.write_text("active artifact", encoding="utf-8")
            await c._db.execute(
                """
                INSERT INTO export_artifacts(
                    chat_id, topic_id, scope, format_version,
                    coverage_max_id, message_count, file_size, file_path,
                    last_accessed, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (1, 0, "full", 1, 1, 1, active.stat().st_size, str(active), 1.0, 1.0),
            )
            await c._db.commit()
            assert await c._cleanup_orphan_artifacts() == 0
            assert active.exists()

            orphan = root / "orphan.txt"
            orphan.write_text("orphan artifact", encoding="utf-8")
            original_artifact_dir = c.artifact_dir
            c.artifact_dir = str(active)
            with caplog.at_level("WARNING"):
                assert await c._cleanup_orphan_artifacts() == 0
            assert any("Failed to scan artifact root" in r.message for r in caplog.records)
            c.artifact_dir = original_artifact_dir

            path_cls = type(root)
            original_resolve = path_cls.resolve

            def fail_orphan_resolve(self, *args, **kwargs):
                if self == orphan:
                    raise OSError("resolve failed")
                return original_resolve(self, *args, **kwargs)

            monkeypatch.setattr(path_cls, "resolve", fail_orphan_resolve)
            assert await c._cleanup_orphan_artifacts() == 0
            assert orphan.exists()
            monkeypatch.setattr(path_cls, "resolve", original_resolve)

            original_unlink = os.unlink

            def fail_orphan_unlink(path):
                if str(path) == str(orphan):
                    raise OSError("busy")
                return original_unlink(path)

            monkeypatch.setattr(os, "unlink", fail_orphan_unlink)
            assert await c._cleanup_orphan_artifacts() == 0
            assert orphan.exists()
            monkeypatch.setattr(os, "unlink", original_unlink)

            assert await c._cleanup_orphan_artifacts() == 1
            assert not orphan.exists()
        finally:
            if "original_artifact_dir" in locals():
                c.artifact_dir = original_artifact_dir
            await c.close()

    async def test_small_file_does_not_create_artifact(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_small.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1024,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "small.txt"
        source.write_text("tiny", encoding="utf-8")
        try:
            saved = await c.save_full_export_artifact(
                chat_id=1,
                topic_id=0,
                coverage_max_id=10,
                message_count=2,
                source_path=str(source),
            )

            assert saved is None
            assert await c.get_full_export_artifact(1, 0, 10, 2) is None
        finally:
            await c.close()

    async def test_missing_and_oversized_artifact_sources_are_skipped(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_bounds.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=4,
        )
        await c.initialize()
        try:
            assert await c.save_full_export_artifact(1, 0, 1, 1, str(tmp_path / "missing.txt")) is None

            large = tmp_path / "large.txt"
            large.write_text("12345", encoding="utf-8")

            assert await c.save_full_export_artifact(1, 0, 1, 1, str(large)) is None
        finally:
            await c.close()

    async def test_replacing_artifact_unlinks_old_file_and_ignores_dir_fsync_error(
        self, tmp_path, monkeypatch
    ):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_replace.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        first = tmp_path / "first.txt"
        second = tmp_path / "second.txt"
        first.write_text("first artifact", encoding="utf-8")
        second.write_text("second artifact", encoding="utf-8")
        monkeypatch.setattr(os, "open", lambda *args, **kwargs: (_ for _ in ()).throw(OSError("fsync unavailable")))
        try:
            saved_first = await c.save_full_export_artifact(1, 0, 10, 1, str(first))
            assert saved_first is not None
            first_path, _ = saved_first
            assert os.path.exists(first_path)

            saved_second = await c.save_full_export_artifact(1, 0, 11, 1, str(second))
            assert saved_second is not None
            second_path, _ = saved_second

            assert not os.path.exists(first_path)
            assert os.path.exists(second_path)
            assert await c.get_full_export_artifact(1, 0, 11, 1) == saved_second
        finally:
            await c.close()

    async def test_mismatched_artifact_remains_available_as_incremental_base(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_incremental.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "source.txt"
        source.write_text("old artifact", encoding="utf-8")
        try:
            saved = await c.save_full_export_artifact(1, 0, 10, 1, str(source))
            assert saved is not None

            assert await c.get_full_export_artifact(1, 0, 12, 2) is None
            latest = await c.get_latest_full_export_artifact(1, 0, 12, 2)

            assert latest is not None
            assert latest[0] == saved[0]
            assert latest[2:] == (10, 1)
            assert os.path.exists(saved[0])
        finally:
            await c.close()

    async def test_save_artifact_fsyncs_artifact_directory(self, tmp_path, monkeypatch):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_dir_fsync.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "source.txt"
        source.write_text("content", encoding="utf-8")
        synced = []
        fsync = os.fsync

        def record_sync(fd):
            fsync(fd)
            synced.append((fd, os.fstat(fd).st_ino))

        monkeypatch.setattr(os, "fsync", record_sync)
        try:
            saved = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
            assert saved is not None
            assert [inode for _, inode in synced] == [
                os.stat(saved[0]).st_ino, os.stat(c.artifact_dir).st_ino,
            ]
            with pytest.raises(OSError) as closed:
                os.fstat(synced[-1][0])
            assert closed.value.errno == errno.EBADF
        finally:
            await c.close()

    async def test_artifact_copy_failure_removes_tmp_file(self, tmp_path):
        import subprocess
        import sys
        from pathlib import Path

        source = tmp_path / "source.txt"
        source.write_bytes(b"x" * 8192)
        script = """
import asyncio
import errno
import resource
import sys
from pathlib import Path
from message_cache import MessageCache

async def main():
    root, source = map(Path, sys.argv[1:])
    cache = MessageCache(db_path=str(root / 'cache.db'), artifact_enabled=True,
                         artifact_dir=str(root / 'artifacts'), artifact_min_bytes=1,
                         artifact_max_bytes=10240)
    await cache.initialize()
    old_limit = resource.getrlimit(resource.RLIMIT_FSIZE)
    try:
        resource.setrlimit(resource.RLIMIT_FSIZE, (1024, old_limit[1]))
        try:
            await cache.save_full_export_artifact(1, 0, 1, 1, str(source))
        except OSError as exc:
            assert exc.errno == errno.EFBIG, exc
        else:
            raise AssertionError('copy unexpectedly succeeded')
        assert not list((root / 'artifacts').glob('*.tmp'))
    finally:
        resource.setrlimit(resource.RLIMIT_FSIZE, old_limit)
        await cache.close()

asyncio.run(main())
"""
        result = subprocess.run(
            [sys.executable, "-c", script, str(tmp_path), str(source)],
            cwd=Path(__file__).resolve().parents[1], capture_output=True, text=True, timeout=30,
        )
        assert result.returncode == 0, result.stderr

    async def test_latest_artifact_metadata_is_dropped_when_file_missing(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_latest_missing.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "source.txt"
        source.write_text("old artifact", encoding="utf-8")
        try:
            saved = await c.save_full_export_artifact(1, 0, 10, 1, str(source))
            assert saved is not None
            os.unlink(saved[0])

            assert await c.get_latest_full_export_artifact(1, 0, 12, 2) is None
            async with c._db.execute("SELECT COUNT(*) FROM export_artifacts") as cur:
                row = await cur.fetchone()
            assert row[0] == 0
        finally:
            await c.close()

    async def test_artifact_copy_failure_ignores_missing_tmp_file(
        self, tmp_path, monkeypatch
    ):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_copy_missing_tmp.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "source.txt"
        source.write_text("content", encoding="utf-8")

        def fail_copy(*args, **kwargs):
            raise RuntimeError("copy failed")

        original_unlink = os.unlink

        def missing_tmp(path):
            if str(path).endswith(".tmp"):
                raise FileNotFoundError(path)
            return original_unlink(path)

        monkeypatch.setattr("message_cache._copy_artifact_block", fail_copy)
        monkeypatch.setattr(os, "unlink", missing_tmp)
        try:
            with pytest.raises(RuntimeError, match="copy failed"):
                await c.save_full_export_artifact(1, 0, 1, 1, str(source))
        finally:
            monkeypatch.setattr(os, "unlink", original_unlink)
            await c.close()

    async def test_missing_artifact_file_is_treated_as_cache_miss(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_missing.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "full.txt"
        source.write_text("full export", encoding="utf-8")
        try:
            saved = await c.save_full_export_artifact(1, 0, 10, 2, str(source))
            assert saved is not None
            saved_path, _ = saved
            assert await c.get_full_export_artifact(1, 0, 10, 2) is not None

            import os
            os.unlink(saved_path)

            assert await c.get_full_export_artifact(1, 0, 10, 2) is None
            async with c._db.execute("SELECT COUNT(*) FROM export_artifacts") as cur:
                row = await cur.fetchone()
            assert row[0] == 0
        finally:
            await c.close()

    async def test_mismatched_artifact_exact_lookup_keeps_incremental_base(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_stale.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "full.txt"
        source.write_text("stale export", encoding="utf-8")
        try:
            saved = await c.save_full_export_artifact(1, 0, 10, 2, str(source))
            assert saved is not None
            saved_path, _ = saved
            assert os.path.exists(saved_path)

            assert await c.get_full_export_artifact(1, 0, 11, 2) is None

            assert os.path.exists(saved_path)
            async with c._db.execute("SELECT COUNT(*) FROM export_artifacts") as cur:
                row = await cur.fetchone()
            assert row[0] == 1
        finally:
            await c.close()

    async def test_missing_artifact_metadata_is_dropped(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_stale_unlink_fail.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "full.txt"
        source.write_text("stale export", encoding="utf-8")
        try:
            saved = await c.save_full_export_artifact(1, 0, 10, 2, str(source))
            assert saved is not None
            saved_path, _ = saved
            os.unlink(saved_path)

            assert await c.get_full_export_artifact(1, 0, 10, 2) is None

            assert not os.path.exists(saved_path)
            assert await c._artifact_total_bytes() == 0
            async with c._db.execute("SELECT COUNT(*) FROM export_artifacts") as cur:
                row = await cur.fetchone()
            assert row[0] == 0
        finally:
            await c.close()


@pytest.mark.asyncio
class TestArtifactEviction:

    async def test_artifact_lru_eviction_does_not_delete_message_cache(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_lru.db"),
            max_disk_bytes=10 * 1024 * 1024,
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=18,
        )
        await c.initialize()
        first = tmp_path / "first.txt"
        second = tmp_path / "second.txt"
        first.write_text("first artifact", encoding="utf-8")
        second.write_text("second artifact", encoding="utf-8")
        try:
            await c.store_messages(1, [_make_msg(1)])
            one = await c.save_full_export_artifact(1, 0, 1, 1, str(first))
            assert one is not None
            two = await c.save_full_export_artifact(2, 0, 1, 1, str(second))
            assert two is not None

            assert await c.get_full_export_artifact(1, 0, 1, 1) is None
            assert await c.get_full_export_artifact(2, 0, 1, 1) is not None
            assert [m.id for m in await c.get_messages(1, 1, 1)] == [1]
        finally:
            await c.close()

    async def test_chat_eviction_drops_metadata_when_artifact_unlink_fails(
        self, tmp_path
    ):
        c = MessageCache(
            db_path=str(tmp_path / "chat_evict_artifact_unlink_fail.db"),
            max_disk_bytes=10 * 1024 * 1024,
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "artifact.txt"
        source.write_text("artifact data", encoding="utf-8")
        try:
            await c.store_messages(1, [_make_msg(1, text="message large enough")])
            saved = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
            assert saved is not None
            saved_path, _ = saved

            os.unlink(saved_path)
            os.mkdir(saved_path)
            c.max_disk_bytes = 10
            assert await c.evict_if_needed() == 1

            assert os.path.isdir(saved_path)
            assert await c._artifact_total_bytes() == 0
            assert await c.get_messages(1, 1, 1) == []
            async with c._db.execute("SELECT COUNT(*) FROM export_artifacts") as cur:
                row = await cur.fetchone()
            assert row[0] == 0

            os.rmdir(saved_path)
            with open(saved_path, "w", encoding="utf-8") as orphan:
                orphan.write("orphan artifact")
            assert await c._cleanup_orphan_artifacts() == 1
            assert not os.path.exists(saved_path)
        finally:
            await c.close()

    async def test_chat_eviction_keeps_messages_when_db_delete_fails_after_artifact_cleanup(
        self, tmp_path
    ):
        c = MessageCache(
            db_path=str(tmp_path / "chat_evict_db_fail_after_artifact.db"),
            max_disk_bytes=10 * 1024 * 1024,
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "artifact.txt"
        source.write_text("artifact data", encoding="utf-8")
        try:
            await c.store_messages(1, [_make_msg(1, text="message large enough")])
            saved = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
            assert saved is not None
            saved_path, _ = saved

            await c._db.execute(
                "CREATE TRIGGER protect_messages BEFORE DELETE ON messages "
                "BEGIN SELECT RAISE(ABORT, 'message delete failed'); END"
            )
            c.max_disk_bytes = 10
            with pytest.raises(sqlite3.IntegrityError, match="message delete failed"):
                await c.evict_if_needed()

            assert not os.path.exists(saved_path)
            assert [m.id for m in await c.get_messages(1, 1, 1)] == [1]
            async with c._db.execute("SELECT COUNT(*) FROM export_artifacts") as cur:
                row = await cur.fetchone()
            assert row[0] == 0
        finally:
            await c.close()

    @pytest.mark.parametrize("policy", ["ttl", "budget"])
    async def test_chat_eviction_removes_artifact_in_the_correct_phase(
        self, tmp_path, policy
    ):
        c = MessageCache(
            db_path=str(tmp_path / "chat_evict_artifact_inside_lru.db"),
            max_disk_bytes=10 * 1024 * 1024,
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "artifact.txt"
        source.write_text("artifact data", encoding="utf-8")
        try:
            await c.store_messages(1, [_make_msg(1, text="message large enough")])
            saved = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
            assert saved is not None
            saved_path, _ = saved

            if policy == "ttl":
                await c._db.execute("UPDATE chat_meta SET last_accessed=0")
                await c._db.commit()
            else:
                c.max_disk_bytes = source.stat().st_size + 1
            assert await c._artifact_total_bytes() == source.stat().st_size

            statements = []
            await c._db.set_trace_callback(statements.append)
            try:
                assert await c.evict_if_needed() == 1
            finally:
                await c._db.set_trace_callback(None)
            deletes = [sql for sql in statements if sql.startswith("DELETE FROM export_artifacts")]
            assert len(deletes) == 1
            assert (" AND scope=" in deletes[0]) == (policy == "budget")
            chat_lookup = next(sql for sql in statements if sql.startswith(
                "SELECT file_path, file_size FROM export_artifacts"
            ))
            assert (statements.index(deletes[0]) < statements.index(chat_lookup)) == (policy == "budget")
            assert not os.path.exists(saved_path)
            assert await c._artifact_total_bytes() == 0
            assert await c.get_messages(1, 1, 1) == []
            async with c._db.execute("SELECT COUNT(*) FROM export_artifacts") as cur:
                row = await cur.fetchone()
            assert row[0] == 0
        finally:
            await c.close()

    async def test_artifact_eviction_drops_metadata_when_unlink_fails(
        self, tmp_path, caplog
    ):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_unlink_retry.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "artifact.txt"
        source.write_text("artifact data", encoding="utf-8")
        try:
            saved = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
            assert saved is not None
            saved_path, _ = saved

            os.unlink(saved_path)
            os.mkdir(saved_path)
            with caplog.at_level("WARNING"):
                assert await c.evict_artifacts_if_needed(max_bytes=0) == 1

            assert os.path.isdir(saved_path)
            assert await c._artifact_total_bytes() == 0
            async with c._db.execute("SELECT COUNT(*) FROM export_artifacts") as cur:
                row = await cur.fetchone()
            assert row[0] == 0
            assert any("Failed to unlink export artifact" in r.message for r in caplog.records)

            os.rmdir(saved_path)
            with open(saved_path, "w", encoding="utf-8") as orphan:
                orphan.write("orphan artifact")
            assert await c._cleanup_orphan_artifacts() == 1

            assert not os.path.exists(saved_path)
        finally:
            await c.close()

    async def test_artifact_eviction_drops_all_metadata_before_unlinking_files(
        self, tmp_path
    ):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_partial_unlink.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        first = c._artifact_root() / "first.txt"
        second = c._artifact_root() / "second.txt"
        first.parent.mkdir(parents=True, exist_ok=True)
        first.write_text("first artifact", encoding="utf-8")
        second.write_text("second artifact", encoding="utf-8")
        try:
            await c._db.executemany(
                """
                INSERT INTO export_artifacts(
                    chat_id, topic_id, scope, format_version,
                    coverage_max_id, message_count, file_size, file_path,
                    last_accessed, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                [
                    (1, 0, "full", 1, 1, 1, first.stat().st_size, str(first), 1.0, 1.0),
                    (1, 0, "extra", 1, 1, 1, second.stat().st_size, str(second), 1.0, 1.0),
                ],
            )
            await c._db.commit()

            second.unlink()
            second.mkdir()
            assert await c.evict_artifacts_if_needed(max_bytes=0) == 2

            assert not first.exists()
            assert second.is_dir()
            async with c._db.execute(
                "SELECT scope FROM export_artifacts ORDER BY scope"
            ) as cur:
                rows = await cur.fetchall()
            assert rows == []
        finally:
            await c.close()

    async def test_artifact_eviction_commits_deleted_rows_once(
        self, tmp_path
    ):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_single_commit.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        first = tmp_path / "first.txt"
        second = tmp_path / "second.txt"
        first.write_text("first artifact", encoding="utf-8")
        second.write_text("second artifact", encoding="utf-8")
        try:
            assert await c.save_full_export_artifact(1, 0, 1, 1, str(first)) is not None
            assert await c.save_full_export_artifact(2, 0, 1, 1, str(second)) is not None
            statements = []
            await c._db.set_trace_callback(statements.append)
            assert await c.evict_artifacts_if_needed(max_bytes=0) == 2
            await c._db.set_trace_callback(None)
            assert sum(statement.strip().upper() == "COMMIT" for statement in statements) == 1
        finally:
            await c.close()

    async def test_replacing_artifact_commits_new_metadata_when_old_unlink_fails(
        self, tmp_path
    ):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_replace_unlink_fail.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        first = tmp_path / "first.txt"
        second = tmp_path / "second.txt"
        first.write_text("first artifact", encoding="utf-8")
        second.write_text("second artifact", encoding="utf-8")
        try:
            saved_first = await c.save_full_export_artifact(1, 0, 10, 1, str(first))
            assert saved_first is not None
            old_path, _ = saved_first

            os.unlink(old_path)
            os.mkdir(old_path)
            saved_second = await c.save_full_export_artifact(1, 0, 11, 1, str(second))
            assert saved_second is not None

            assert os.path.isdir(old_path)
            assert await c.get_full_export_artifact(1, 0, 11, 1) == saved_second

            os.rmdir(old_path)
            with open(old_path, "w", encoding="utf-8") as orphan:
                orphan.write("orphan artifact")
            assert await c._cleanup_orphan_artifacts() == 1
            assert not os.path.exists(old_path)
        finally:
            await c.close()

    async def test_save_artifact_removes_new_file_when_metadata_commit_fails(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_save_commit_fail.db"),
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "source.txt"
        source.write_text("artifact data", encoding="utf-8")
        try:
            await c._db.execute(
                "CREATE TRIGGER fail_artifact BEFORE INSERT ON export_artifacts "
                "BEGIN SELECT RAISE(ABORT, 'metadata write failed'); END"
            )
            await c._db.commit()
            with pytest.raises(aiosqlite.IntegrityError, match="metadata write failed"):
                await c.save_full_export_artifact(1, 0, 1, 1, str(source))

            artifact_root = c._artifact_root()
            leftovers = list(artifact_root.glob("*.txt")) if artifact_root.exists() else []
            assert leftovers == []
        finally:
            await c.close()

    async def test_artifacts_count_inside_global_cache_budget(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "artifact_budget.db"),
            max_disk_bytes=400,
            artifact_dir=str(tmp_path / "artifacts"),
            artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await c.initialize()
        source = tmp_path / "large_artifact.txt"
        source.write_text("x" * 500, encoding="utf-8")
        try:
            await c.store_messages(1, [_make_msg(1, text="small")])
            saved = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
            assert saved is not None
            saved_path, _ = saved
            assert os.path.exists(saved_path)

            await c.evict_if_needed()

            assert await c.get_full_export_artifact(1, 0, 1, 1) is None
            assert not os.path.exists(saved_path)
            assert [m.id for m in await c.get_messages(1, 1, 1)] == [1]
        finally:
            await c.close()

class TestMergeAndSort:

    @pytest.mark.asyncio
    async def test_merge_and_sort_dedup(self, cache):
        cached = _make_messages([1, 3, 5])
        fresh = _make_messages([2, 3, 4])  # id=3 is duplicate
        merged = cache.merge_and_sort(cached, fresh)
        assert [m.id for m in merged] == [1, 2, 3, 4, 5]

    @pytest.mark.asyncio
    async def test_merge_empty_cached(self, cache):
        merged = cache.merge_and_sort([], _make_messages([5, 3, 1]))
        assert [m.id for m in merged] == [1, 3, 5]

    @pytest.mark.asyncio
    async def test_merge_empty_fresh(self, cache):
        merged = cache.merge_and_sort(_make_messages([3, 1, 2]), [])
        assert [m.id for m in merged] == [1, 2, 3]

class TestMsgpackSerialization:

    @pytest.mark.asyncio
    async def test_msgpack_roundtrip(self, cache):
        msg = ExportedMessage(
            id=42,
            type="message",
            date="2025-06-24T15:29:46",
            text="Hello with entities",
            from_user="John Doe",
            from_id={"peer_type": "user", "peer_id": 456},
        )
        await cache.store_messages(123, [msg])
        retrieved = await cache.get_messages(123, 42, 42)

        assert len(retrieved) == 1
        r = retrieved[0]
        assert r.id == 42
        assert r.text == "Hello with entities"
        assert r.from_user == "John Doe"
        assert r.from_id == {"peer_type": "user", "peer_id": 456}
        assert r.date == "2025-06-24T15:29:46"

    @pytest.mark.asyncio
    async def test_msgpack_roundtrip_unicode(self, cache):
        msg = _make_msg(1, text="Привет мир 🎉🔥")
        await cache.store_messages(123, [msg])
        retrieved = await cache.get_messages(123, 1, 1)
        assert retrieved[0].text == "Привет мир 🎉🔥"

class TestLRUTracking:

    @pytest.mark.asyncio
    async def test_last_accessed_set_on_store(self, cache):
        before = time.time()
        await cache.store_messages(123, _make_messages([1, 2, 3]))

        async with cache._db.execute(
            "SELECT last_accessed FROM chat_meta WHERE chat_id=?", (123,)
        ) as cur:
            row = await cur.fetchone()
        assert row is not None
        assert row[0] >= before

    @pytest.mark.asyncio
    async def test_size_bytes_counts_formatted_text_as_utf8_bytes(self, cache):
        await cache.store_messages(123, [_make_msg(1, text="Привет 😀")])

        async with cache._db.execute(
            """
            SELECT
                m.formatted_line,
                m.filter_text,
                cm.size_bytes,
                LENGTH(m.data)
            FROM messages m
            JOIN chat_meta cm
              ON cm.chat_id = m.chat_id AND cm.topic_id = m.topic_id
            WHERE m.chat_id=?
            """,
            (123,),
        ) as cur:
            formatted_line, filter_text, size_bytes, data_bytes = await cur.fetchone()

        expected = (
            data_bytes
            + len(formatted_line.encode("utf-8"))
            + len(filter_text.encode("utf-8"))
        )
        character_counted = data_bytes + len(formatted_line) + len(filter_text)

        assert size_bytes == expected
        assert size_bytes > character_counted

    @pytest.mark.asyncio
    async def test_refresh_chat_meta_counts_multibyte_backfill_as_utf8_bytes(self, cache):
        await cache.store_messages(123, [_make_msg(1, text="До связи 🚀")])
        await cache._db.execute(
            "UPDATE messages SET formatted_line=NULL, filter_text=NULL, format_version=0"
        )
        await cache._db.commit()

        lines = [line async for line in cache.iter_export_lines(123, 1, 1)]
        assert lines == ["20250101 До связи 🚀"]

        async with cache._db.execute(
            """
            SELECT
                m.formatted_line,
                m.filter_text,
                cm.size_bytes,
                LENGTH(m.data)
            FROM messages m
            JOIN chat_meta cm
              ON cm.chat_id = m.chat_id AND cm.topic_id = m.topic_id
            WHERE m.chat_id=?
            """,
            (123,),
        ) as cur:
            formatted_line, filter_text, size_bytes, data_bytes = await cur.fetchone()

        assert size_bytes == (
            data_bytes
            + len(formatted_line.encode("utf-8"))
            + len(filter_text.encode("utf-8"))
        )

    @pytest.mark.asyncio
    async def test_last_accessed_refresh_on_read(self, cache):
        await cache.store_messages(123, _make_messages([1, 2, 3]))

        async with cache._db.execute(
            "SELECT last_accessed FROM chat_meta WHERE chat_id=?", (123,)
        ) as cur:
            row = await cur.fetchone()
        initial_ts = row[0]

        # Small delay so the new timestamp is strictly greater
        await asyncio.sleep(0.02)

        await cache.get_messages(123, 1, 3)

        async with cache._db.execute(
            "SELECT last_accessed FROM chat_meta WHERE chat_id=?", (123,)
        ) as cur:
            row = await cur.fetchone()
        assert row[0] > initial_ts

class TestEviction:

    @pytest.mark.asyncio
    async def test_idle_vacuum_drains_free_pages_in_bounded_batches(self, tmp_path):
        cache = MessageCache(str(tmp_path / "incremental.db"))
        await cache.initialize()
        try:
            await cache._db.execute("CREATE TABLE fixture_blob (data BLOB)")
            await cache._db.execute("INSERT INTO fixture_blob VALUES (zeroblob(5000000))")
            await cache._db.commit()
            await cache._db.execute("DROP TABLE fixture_blob")
            await cache._db.commit()
            async with cache._db.execute("PRAGMA wal_checkpoint(PASSIVE)") as cursor:
                await cursor.fetchone()
            size_before = os.stat(cache.db_path).st_size

            async with cache.protect_export(42, 0):
                assert await cache.reclaim_idle_pages() == 0
            await cache._db.execute("BEGIN IMMEDIATE")
            try:
                assert await cache.reclaim_idle_pages() == 0
            finally:
                await cache._db.rollback()

            pages = await cache.reclaim_idle_pages()
            assert 0 < pages <= 256
            assert os.stat(cache.db_path).st_size < size_before
            assert await cache.reclaim_idle_pages() > 0
            for _ in range(20):
                if await cache.reclaim_idle_pages() == 0:
                    break
            async with cache._db.execute("PRAGMA freelist_count") as cursor:
                assert await cursor.fetchone() == (0,)
        finally:
            await cache.close()

    @pytest.mark.asyncio
    async def test_idle_vacuum_does_not_convert_legacy_database(self, tmp_path):
        db_path = str(tmp_path / "legacy.db")
        async with aiosqlite.connect(db_path) as db:
            await db.execute("PRAGMA auto_vacuum=NONE")
            await db.execute("CREATE TABLE legacy_data (data BLOB)")
            await db.commit()
        cache = MessageCache(db_path)
        assert await cache.reclaim_idle_pages() == 0
        await cache.initialize()
        try:
            assert await cache.reclaim_idle_pages() == 0
            async with cache._db.execute("PRAGMA auto_vacuum") as cur:
                assert await cur.fetchone() == (0,)
        finally:
            await cache.close()

    @pytest.mark.asyncio
    async def test_policy_evicts_expired_topics_and_trims_oversized_topics(self, tmp_path):
        cache = MessageCache(
            db_path=str(tmp_path / "policy.db"), ttl_seconds=3600, max_messages_per_chat=1000,
        )
        await cache.initialize()
        try:
            now = time.time()
            await cache.store_messages(43, _make_messages(range(1, 22)))
            await cache.store_messages(44, _make_messages(range(1, 21)))
            await cache._db.execute(
                "INSERT INTO chat_meta(chat_id, topic_id, last_accessed, msg_count, size_bytes)"
                " VALUES (?, 0, ?, ?, 1)",
                (42, now - 7200, 1),
            )
            await cache._db.execute(
                "UPDATE chat_meta SET last_accessed=? WHERE chat_id=43", (now,)
            )
            await cache._db.commit()
            cache.max_messages_per_chat = 20
            assert await cache.evict_if_needed() == 2
            async with cache._db.execute("SELECT chat_id FROM chat_meta ORDER BY chat_id") as cursor:
                assert await cursor.fetchall() == [(43,), (44,)]
            async with cache._db.execute(
                "SELECT msg_id FROM messages WHERE chat_id=43 ORDER BY msg_id"
            ) as cursor:
                assert await cursor.fetchall() == [(i,) for i in range(2, 22)]
            async with cache._db.execute(
                "SELECT msg_count FROM chat_meta WHERE chat_id=43"
            ) as cursor:
                assert await cursor.fetchone() == (20,)
        finally:
            await cache.close()

    @pytest.mark.asyncio
    async def test_row_cap_trims_old_rows_and_clips_coverage(self, tmp_path, redis_client):

        cache = MessageCache(
            db_path=str(tmp_path / "trim_coverage.db"), max_messages_per_chat=1000,
            max_disk_bytes=10 * 1024 * 1024, artifact_min_bytes=1,
            artifact_max_bytes=10 * 1024,
        )
        await cache.initialize()
        source = tmp_path / "full.txt"
        source.write_text("complete cached export", encoding="utf-8")
        try:
            await cache.store_messages(123, _make_messages(range(1, 6)))
            await cache.mark_id_range_checked(123, 1, 8)
            await cache.mark_date_range_checked(123, "2025-01-01", "2025-01-02")
            artifact = await cache.save_full_export_artifact(123, 0, 8, 8, str(source))
            assert artifact is not None
            cache.max_messages_per_chat = 3

            await redis_client.set("canonical:123", "mychat")
            await redis_client.mset({"cache:ranges:123": "[[1,5]]", "cache:ranges:mychat": "[[1,5]]"})
            cache.redis_client = redis_client
            assert await cache.evict_if_needed() == 1

            assert [m.id for m in await cache.get_messages(123, 1, 8)] == [3, 4, 5]
            assert await cache.get_cached_ranges(123) == [[3, 5]]
            assert await cache.get_coverage_ranges(123) == [[3, 8]]
            assert await cache.get_cached_date_ranges(123) == []
            async with cache._db.execute(
                "SELECT msg_count, size_bytes FROM chat_meta WHERE chat_id=123 AND topic_id=0"
            ) as cursor:
                count, size = await cursor.fetchone()
            async with cache._db.execute(
                "SELECT COUNT(*), COALESCE(SUM(LENGTH(data) +"
                " COALESCE(LENGTH(CAST(formatted_line AS BLOB)),0) +"
                " COALESCE(LENGTH(CAST(filter_text AS BLOB)),0)),0)"
                " FROM messages WHERE chat_id=123 AND topic_id=0"
            ) as cursor:
                assert await cursor.fetchone() == (count, size)

            assert await cache.get_full_export_artifact(123, 0, 8, 8) == artifact
            assert os.path.exists(artifact[0])
            keys = ("cache:ranges:123", "cache:ranges:mychat")
            assert redis_client.only_command("DEL") == keys
            assert await redis_client.exists(*keys) == 0
        finally:
            await cache.close()

    @pytest.mark.asyncio
    async def test_row_cap_coalesces_legacy_overlaps_at_the_retained_boundary(self, tmp_path):
        cache = MessageCache(
            db_path=str(tmp_path / "overlapping_coverage.db"), max_messages_per_chat=1000,
        )
        await cache.initialize()
        try:
            chat_id = 123
            await cache.store_messages(chat_id, _make_messages(range(1, 7)))
            # Startup used to seed visible intervals into already checked coverage,
            # so distinct primary keys can legitimately overlap in a legacy cache.
            await cache._db.execute("DELETE FROM chat_id_coverage_ranges WHERE chat_id=?", (chat_id,))
            await cache._db.executemany(
                "INSERT INTO chat_id_coverage_ranges"
                "(chat_id, topic_id, min_id, max_id, checked_at) VALUES (?,0,?,?,?)",
                [(chat_id, 1, 8, 100.0), (chat_id, 2, 6, 200.0),
                 (chat_id, 4, 7, 300.0), (chat_id, 11, 12, 400.0)],
            )
            await cache._db.commit()
            cache.max_messages_per_chat = 3

            assert await cache.evict_if_needed() == 1
            assert await cache.get_cached_ranges(chat_id) == [[4, 6]]
            assert await cache.get_coverage_ranges(chat_id) == [[4, 8], [11, 12]]
            assert await cache.get_missing_ranges(chat_id, 1, 12) == [(1, 3), (9, 10)]
            assert [m.id for m in await cache.get_messages(chat_id, 1, 12)] == [4, 5, 6]
            assert await cache.evict_if_needed() == 0
            assert await cache.get_coverage_ranges(chat_id) == [[4, 8], [11, 12]]
        finally:
            await cache.close()

    @pytest.mark.asyncio
    async def test_byte_pressure_uses_lru_after_row_cap_trimming(self, tmp_path, monkeypatch):
        cache = MessageCache(
            db_path=str(tmp_path / "trim_lru.db"), max_messages_per_chat=1000,
            max_disk_bytes=10 * 1024 * 1024,
        )
        await cache.initialize()
        try:
            await cache.store_messages(100, _make_messages(range(1, 4)))
            await cache.store_messages(200, _make_messages(range(1, 5)))
            now = time.time()
            await cache._db.execute(
                "UPDATE chat_meta SET last_accessed=? WHERE chat_id=100", (now - 2,)
            )
            await cache._db.execute(
                "UPDATE chat_meta SET last_accessed=? WHERE chat_id=200", (now - 1,)
            )
            await cache._db.commit()
            cache.max_messages_per_chat = 3
            async with cache._db.execute(
                "SELECT SUM(size_bytes) FROM chat_meta WHERE chat_id=100"
            ) as cursor:
                old_topic_size = int((await cursor.fetchone())[0])
            async with cache._db.execute(
                "SELECT size_bytes FROM chat_meta WHERE chat_id=200"
            ) as cursor:
                new_topic_size = int((await cursor.fetchone())[0])
            # The resulting target fits the newer capped topic, but not both.
            target_bytes = new_topic_size + old_topic_size // 2
            monkeypatch.setattr("message_cache.settings.EXPORT_MIN_FREE_DISK_MB", 0)
            cache.max_disk_bytes = (target_bytes * 10 + 8) // 9
            assert cache._effective_cache_target(old_topic_size + new_topic_size) == target_bytes

            assert await cache.evict_if_needed() == 2
            assert await cache.get_cached_ranges(100) == []
            assert await cache.get_cached_ranges(200) == [[2, 4]]
            assert [m.id for m in await cache.get_messages(200, 1, 4)] == [2, 3, 4]
        finally:
            await cache.close()


    @pytest.mark.asyncio
    async def test_eviction_oldest_chat(self, tmp_path):
        cache = MessageCache(
            db_path=str(tmp_path / "evict.db"),
            max_disk_bytes=10 * 1024 * 1024,  # large enough to store both
        )
        await cache.initialize()
        try:
            await cache.store_messages(1001, _make_messages([1, 2, 3]))
            await cache.store_messages(1002, _make_messages([1, 2, 3]))

            # Touch chat 1002 to make it newer; 1001 becomes LRU
            await cache.get_messages(1002, 1, 3)

            # Force eviction by setting budget to 0
            cache.max_disk_bytes = 0
            evicted = await cache.evict_if_needed()
            assert evicted >= 1

            # chat 1001 (LRU) should be evicted
            ranges_old = await cache.get_cached_ranges(1001)
            assert ranges_old == []
        finally:
            await cache.close()

    @pytest.mark.asyncio
    async def test_count_messages(self, cache):
        await cache.store_messages(123, _make_messages(range(1, 16)))
        assert await cache.count_messages(123, 1, 15) == 15
        assert await cache.count_messages(123, 5, 10) == 6

    @pytest.mark.asyncio
    @pytest.mark.parametrize("release_on_third", [True, False])
    async def test_eviction_retries_real_writer_lock(self, cache, caplog, release_on_third):
        await cache.store_messages(123, [_make_msg(1)])
        await cache._db.execute("UPDATE chat_meta SET last_accessed=0")
        await cache._db.commit()
        await cache._db.execute("PRAGMA busy_timeout=0")
        writer = sqlite3.connect(cache.db_path, check_same_thread=False)
        attempts = []

        def trace(sql):
            if sql.strip().startswith("SELECT COALESCE(SUM(size_bytes), 0) FROM chat_meta"):
                attempts.append(sql)
                if release_on_third and len(attempts) == 3:
                    writer.rollback()

        try:
            writer.execute("BEGIN IMMEDIATE")
            await cache._db.set_trace_callback(trace)
            with caplog.at_level("WARNING"):
                result = await cache.evict_if_needed(max_retries=3)
        finally:
            await cache._db.set_trace_callback(None)
            writer.close()
        assert len(attempts) == 3
        assert result == int(release_on_third)
        assert await cache.count_messages(123, 1, 1) == int(not release_on_third)
        warnings = [r for r in caplog.records if "database busy after 3 retries" in r.message]
        assert len(warnings) == int(not release_on_third)

    @pytest.mark.asyncio
    async def test_evict_reraises_other_errors(self, tmp_path):
        cache = MessageCache(db_path=str(tmp_path / "err.db"), max_disk_bytes=0)
        await cache.initialize()
        try:
            await cache._db.execute("DROP TABLE chat_meta")
            await cache._db.commit()
            with pytest.raises(aiosqlite.OperationalError, match="no such table: chat_meta"):
                await cache.evict_if_needed(max_retries=3)
        finally:
            await cache.close()

class TestCacheDisabled:

    @pytest.mark.asyncio
    async def test_disabled_cache_returns_empty(self):
        cache = MessageCache(enabled=False)
        # No initialize() needed — disabled cache never opens SQLite

        stored = await cache.store_messages(123, _make_messages([1, 2, 3]))
        assert stored == 0
        assert await cache.get_cached_ranges(123) == []
        assert await cache.get_messages(123, 1, 3) == []
        assert await cache.get_missing_ranges(123, 1, 100) == [(1, 100)]
        assert await cache.get_cached_date_ranges(123) == []
        assert await cache.get_messages_by_date(123, "2025-01-01", "2025-01-31") == []

    @pytest.mark.asyncio
    async def test_disabled_iter_export_lines_and_coverage_helpers_are_noops(self):
        cache = MessageCache(enabled=False)

        lines = [line async for line in cache.iter_export_lines(123, 1, 10)]

        assert lines == []
        assert await cache.get_coverage_ranges(123) == []
        await cache.mark_id_range_checked(123, 10, 9)

class TestDateIndex:

    @pytest.mark.asyncio
    async def test_store_populates_date_index(self, cache):
        msgs = [
            _make_msg(1, date="2025-01-05T10:00:00"),
            _make_msg(2, date="2025-01-05T12:00:00"),
            _make_msg(3, date="2025-01-06T09:00:00"),
        ]
        await cache.store_messages(123, msgs)

        # Verify via count_messages_by_date (covers idx_msg_ts)
        count = await cache.count_messages_by_date(123, "2025-01-05", "2025-01-06")
        assert count == 3

    @pytest.mark.asyncio
    async def test_get_messages_by_date_range(self, cache):
        msgs = [
            _make_msg(1, date="2025-01-01T10:00:00"),
            _make_msg(2, date="2025-01-03T10:00:00"),
            _make_msg(3, date="2025-01-05T10:00:00"),
            _make_msg(4, date="2025-01-07T10:00:00"),
            _make_msg(5, date="2025-01-09T10:00:00"),
        ]
        await cache.store_messages(123, msgs)

        # Get Jan 3 - Jan 7
        retrieved = await cache.get_messages_by_date(123, "2025-01-03", "2025-01-07")
        assert [m.id for m in retrieved] == [2, 3, 4]

    @pytest.mark.asyncio
    async def test_get_messages_by_date_empty(self, cache):
        msgs = [_make_msg(1, date="2025-01-01T10:00:00")]
        await cache.store_messages(123, msgs)

        retrieved = await cache.get_messages_by_date(123, "2025-02-01", "2025-02-28")
        assert retrieved == []

    @pytest.mark.asyncio
    async def test_count_messages_by_date(self, cache):
        msgs = [
            _make_msg(1, date="2025-01-01T10:00:00"),
            _make_msg(2, date="2025-01-03T10:00:00"),
            _make_msg(3, date="2025-01-05T10:00:00"),
            _make_msg(4, date="2025-01-07T10:00:00"),
        ]
        await cache.store_messages(123, msgs)

        count = await cache.count_messages_by_date(123, "2025-01-03", "2025-01-07")
        assert count == 3

    @pytest.mark.asyncio
    async def test_count_messages_by_date_empty(self, cache):
        msgs = [_make_msg(1, date="2025-01-01T10:00:00")]
        await cache.store_messages(123, msgs)

        count = await cache.count_messages_by_date(123, "2025-02-01", "2025-02-28")
        assert count == 0

    @pytest.mark.asyncio
    async def test_iter_messages_by_date(self, cache):
        msgs = [
            _make_msg(1, date="2025-01-01T10:00:00"),
            _make_msg(2, date="2025-01-03T10:00:00"),
            _make_msg(3, date="2025-01-05T10:00:00"),
            _make_msg(4, date="2025-01-07T10:00:00"),
            _make_msg(5, date="2025-01-09T10:00:00"),
        ]
        await cache.store_messages(123, msgs)

        result = []
        async for msg in cache.iter_messages_by_date(123, "2025-01-03", "2025-01-07"):
            result.append(msg.id)

        assert result == [2, 3, 4]

    @pytest.mark.asyncio
    async def test_iter_messages_by_date_empty(self, cache):
        msgs = [_make_msg(1, date="2025-01-01T10:00:00")]
        await cache.store_messages(123, msgs)

        result = []
        async for msg in cache.iter_messages_by_date(123, "2025-02-01", "2025-02-28"):
            result.append(msg)

        assert result == []

class TestDateRanges:

    @pytest.mark.asyncio
    async def test_get_cached_date_ranges_empty(self, cache):
        ranges = await cache.get_cached_date_ranges(999)
        assert ranges == []

    @pytest.mark.asyncio
    async def test_store_does_not_prove_date_coverage(self, cache):
        msgs = [
            _make_msg(1, date="2025-01-05T10:00:00"),
            _make_msg(2, date="2025-01-06T15:00:00"),
        ]
        await cache.store_messages(123, msgs)
        ranges = await cache.get_cached_date_ranges(123)
        assert ranges == []

    @pytest.mark.asyncio
    async def test_date_ranges_merge_adjacent(self, cache):
        await cache.mark_date_range_checked(123, "2025-01-05", "2025-01-06")
        await cache.mark_date_range_checked(123, "2025-01-07", "2025-01-08")
        ranges = await cache.get_cached_date_ranges(123)
        assert ranges == [["2025-01-05", "2025-01-08"]]

    @pytest.mark.asyncio
    async def test_date_ranges_disjoint(self, cache):
        await cache.mark_date_range_checked(123, "2025-01-01", "2025-01-03")
        await cache.mark_date_range_checked(123, "2025-01-10", "2025-01-12")
        ranges = await cache.get_cached_date_ranges(123)
        assert ranges == [["2025-01-01", "2025-01-03"], ["2025-01-10", "2025-01-12"]]

    @pytest.mark.asyncio
    async def test_date_ranges_overlapping(self, cache):
        await cache.mark_date_range_checked(123, "2025-01-01", "2025-01-08")
        await cache.mark_date_range_checked(123, "2025-01-05", "2025-01-12")
        ranges = await cache.get_cached_date_ranges(123)
        assert ranges == [["2025-01-01", "2025-01-12"]]

class TestMissingDateRanges:

    @pytest.mark.asyncio
    async def test_get_missing_date_ranges_no_cache(self, cache):
        missing = await cache.get_missing_date_ranges(999, "2025-01-01", "2025-01-15")
        assert missing == [("2025-01-01", "2025-01-15")]

    @pytest.mark.asyncio
    async def test_get_missing_date_ranges_partial(self, cache):
        await cache.mark_date_range_checked(123, "2025-01-01", "2025-01-08")
        missing = await cache.get_missing_date_ranges(123, "2025-01-01", "2025-01-15")
        assert missing == [("2025-01-09", "2025-01-15")]

    @pytest.mark.asyncio
    async def test_get_missing_date_ranges_full_cache(self, cache):
        await cache.mark_date_range_checked(123, "2025-01-01", "2025-01-15")
        missing = await cache.get_missing_date_ranges(123, "2025-01-01", "2025-01-15")
        assert missing == []

    @pytest.mark.asyncio
    async def test_get_missing_date_ranges_multiple_gaps(self, cache):
        await cache.mark_date_range_checked(123, "2025-01-01", "2025-01-08")
        await cache.mark_date_range_checked(123, "2025-01-11", "2025-01-13")
        missing = await cache.get_missing_date_ranges(123, "2025-01-01", "2025-01-15")
        assert missing == [("2025-01-09", "2025-01-10"), ("2025-01-14", "2025-01-15")]

class TestVasyaPetyaKolyaScenario:

    @pytest.mark.asyncio
    async def test_kolya_gets_full_range_from_partial_caches(self, cache):
        CHAT_A = 100500

        # Vasya: Jan 11-13
        vasya_msgs = [
            _make_msg(11, date="2025-01-11T10:00:00"),
            _make_msg(12, date="2025-01-12T10:00:00"),
            _make_msg(13, date="2025-01-13T10:00:00"),
        ]
        await cache.store_messages(CHAT_A, vasya_msgs)
        await cache.mark_date_range_checked(CHAT_A, "2025-01-11", "2025-01-13")

        # Petya: Jan 1-8
        petya_msgs = [
            _make_msg(i, date=f"2025-01-{i:02d}T10:00:00")
            for i in range(1, 9)
        ]
        await cache.store_messages(CHAT_A, petya_msgs)
        await cache.mark_date_range_checked(CHAT_A, "2025-01-01", "2025-01-08")

        # Verify cached date ranges: [Jan 1-8] and [Jan 11-13]
        date_ranges = await cache.get_cached_date_ranges(CHAT_A)
        assert date_ranges == [["2025-01-01", "2025-01-08"], ["2025-01-11", "2025-01-13"]]

        # Kolya requests Jan 1-15 — find missing date ranges
        missing = await cache.get_missing_date_ranges(CHAT_A, "2025-01-01", "2025-01-15")
        assert missing == [("2025-01-09", "2025-01-10"), ("2025-01-14", "2025-01-15")]

        # Simulate fetching missing ranges from Telegram
        kolya_fresh = [
            _make_msg(9, date="2025-01-09T10:00:00"),
            _make_msg(10, date="2025-01-10T10:00:00"),
            _make_msg(14, date="2025-01-14T10:00:00"),
            _make_msg(15, date="2025-01-15T10:00:00"),
        ]
        await cache.store_messages(CHAT_A, kolya_fresh)
        for start, end in missing:
            await cache.mark_date_range_checked(CHAT_A, start, end)

        # Get cached messages for full range
        cached = await cache.get_messages_by_date(CHAT_A, "2025-01-01", "2025-01-15")
        all_msgs = cache.merge_and_sort(cached, [])

        # Kolya gets all 15 messages as one monolithic result
        assert [m.id for m in all_msgs] == list(range(1, 16))

        # Cache now has complete Jan 1-15
        date_ranges = await cache.get_cached_date_ranges(CHAT_A)
        assert date_ranges == [["2025-01-01", "2025-01-15"]]

        # Future user requesting Jan 1-15 → nothing missing
        missing = await cache.get_missing_date_ranges(CHAT_A, "2025-01-01", "2025-01-15")
        assert missing == []

        # Future user requesting Jan 1-20 → only Jan 16-20 missing
        missing = await cache.get_missing_date_ranges(CHAT_A, "2025-01-01", "2025-01-20")
        assert missing == [("2025-01-16", "2025-01-20")]

class TestStoreMessagesAtomicity:

    @pytest.mark.asyncio
    async def test_failure_after_insert_rolls_back_messages(self, cache):
        CHAT = 777
        messages = _make_messages([1, 2, 3])

        await cache._db.execute(
            "CREATE TRIGGER fail_range BEFORE INSERT ON chat_id_ranges "
            "BEGIN SELECT RAISE(ABORT, 'range insert failed'); END"
        )
        await cache._db.commit()

        with pytest.raises(aiosqlite.IntegrityError, match="range insert failed"):
            await cache.store_messages(CHAT, messages)

        # КЛЮЧЕВОЕ: сообщения НЕ должны остаться в БД — транзакция откатилась.
        retrieved = await cache.get_messages(CHAT, 0, 1_000_000)
        assert retrieved == [], (
            "Сообщения остались в БД после отката. Либо commit() вызван до "
            "_add_range (старый баг), либо rollback() не сработал."
        )

        # Ranges тоже не должны появиться
        id_ranges = await cache.get_cached_ranges(CHAT)
        assert id_ranges == []

        date_ranges = await cache.get_cached_date_ranges(CHAT)
        assert date_ranges == []

    @pytest.mark.asyncio
    async def test_successful_store_commits_everything_in_one_transaction(
        self, cache
    ):
        CHAT = 999
        messages = [
            _make_msg(1, date="2025-03-01T10:00:00"),
            _make_msg(2, date="2025-03-02T10:00:00"),
            _make_msg(3, date="2025-03-03T10:00:00"),
        ]
        count = await cache.store_messages(CHAT, messages)
        assert count == 3

        # Messages
        assert len(await cache.get_messages(CHAT, 1, 3)) == 3
        # ID ranges
        assert await cache.get_cached_ranges(CHAT) == [[1, 3]]
        # Coverage is explicitly separate from batch storage.
        assert await cache.get_cached_date_ranges(CHAT) == []
        # Meta populated (LRU tracking)
        async with cache._db.execute(
            "SELECT msg_count, size_bytes FROM chat_meta WHERE chat_id=?", (CHAT,)
        ) as cur:
            row = await cur.fetchone()
        assert row is not None
        assert row[0] == 3  # msg_count
        assert row[1] > 0   # size_bytes

    @pytest.mark.asyncio
    async def test_rollback_leaves_previously_stored_data_intact(self, cache):
        CHAT = 1111
        # Первый успешный батч
        first = _make_messages([1, 2, 3])
        await cache.store_messages(CHAT, first)

        second = _make_messages([100, 101, 102])
        await cache._db.execute(
            "CREATE TRIGGER fail_range BEFORE INSERT ON chat_id_ranges "
            "BEGIN SELECT RAISE(ABORT, 'range insert failed'); END"
        )
        await cache._db.commit()

        with pytest.raises(aiosqlite.IntegrityError, match="range insert failed"):
            await cache.store_messages(CHAT, second)

        # Первый батч остался
        retrieved = await cache.get_messages(CHAT, 1, 1_000_000)
        ids = sorted(m.id for m in retrieved)
        assert ids == [1, 2, 3], (
            f"Откат второго батча снёс первый. Получено: {ids}. "
            "Это значит rollback слишком широкий — либо первый батч тоже был "
            "в ещё-не-закоммиченной транзакции, что невозможно после фикса."
        )
        assert await cache.get_cached_ranges(CHAT) == [[1, 3]]

        async with cache._db.execute("SELECT msg_count, size_bytes FROM chat_meta WHERE chat_id=?", (CHAT,)) as cur:
            meta = await cur.fetchone()
        async with cache._db.execute(_CHAT_META_SIZE_SELECT_SQL, (CHAT, 0)) as cur:
            assert meta == await cur.fetchone()

class TestMarkDateRangeChecked:

    @pytest.mark.asyncio
    async def test_marks_empty_range_as_covered(self, cache):
        await cache.mark_date_range_checked(123, "2025-04-05", "2025-04-08")
        missing = await cache.get_missing_date_ranges(123, "2025-04-05", "2025-04-08")
        assert missing == []

    @pytest.mark.asyncio
    async def test_merges_with_existing_date_ranges(self, cache):
        await cache.mark_date_range_checked(123, "2025-01-01", "2025-01-03")

        # mark смежный диапазон Jan 4-6
        await cache.mark_date_range_checked(123, "2025-01-04", "2025-01-06")

        # Они должны слиться в [Jan 1, Jan 6]
        ranges = await cache.get_cached_date_ranges(123)
        assert len(ranges) == 1
        assert ranges[0] == ["2025-01-01", "2025-01-06"]

    @pytest.mark.asyncio
    async def test_noop_when_disabled(self):
        cache = MessageCache(enabled=False)
        await cache.mark_date_range_checked(123, "2025-01-01", "2025-01-07")
        # Нет исключения — тест пройден


class TestTopicIsolation:
    """Тесты изоляции данных между topic_id=0 (весь чат) и конкретными топиками."""

    @pytest.mark.asyncio
    async def test_messages_isolated_by_topic_id(self, cache):
        msg_chat = _make_msg(1, text="whole chat")
        msg_topic = _make_msg(1, text="topic msg")

        await cache.store_messages(100, [msg_chat], topic_id=0)
        await cache.store_messages(100, [msg_topic], topic_id=42)

        chat_msgs = await cache.get_messages(100, 0, 10, topic_id=0)
        topic_msgs = await cache.get_messages(100, 0, 10, topic_id=42)

        assert len(chat_msgs) == 1
        assert chat_msgs[0].text == "whole chat"
        assert len(topic_msgs) == 1
        assert topic_msgs[0].text == "topic msg"

    @pytest.mark.asyncio
    async def test_count_messages_isolated_by_topic(self, cache):
        msgs_chat = [_make_msg(i, text=f"c{i}") for i in range(1, 6)]
        msgs_topic = [_make_msg(i, text=f"t{i}") for i in range(1, 4)]

        await cache.store_messages(100, msgs_chat, topic_id=0)
        await cache.store_messages(100, msgs_topic, topic_id=42)

        assert await cache.count_messages(100, 0, 100, topic_id=0) == 5
        assert await cache.count_messages(100, 0, 100, topic_id=42) == 3

    @pytest.mark.asyncio
    async def test_id_ranges_isolated_by_topic(self, cache):
        await cache.store_messages(100, _make_messages([1, 2, 3]), topic_id=0)
        await cache.store_messages(100, _make_messages([10, 11, 12]), topic_id=42)

        assert await cache.get_cached_ranges(100, topic_id=0) == [[1, 3]]
        assert await cache.get_cached_ranges(100, topic_id=42) == [[10, 12]]

    @pytest.mark.asyncio
    async def test_date_ranges_isolated_by_topic(self, cache):
        msg = _make_msg(1, date="2025-01-15T12:00:00")
        await cache.store_messages(100, [msg], topic_id=0)
        await cache.mark_date_range_checked(100, "2025-01-01", "2025-01-31", topic_id=0)

        # topic_id=0 — диапазон покрыт
        missing_chat = await cache.get_missing_date_ranges(
            100, "2025-01-01", "2025-01-31", topic_id=0
        )
        # topic_id=42 — ничего нет
        missing_topic = await cache.get_missing_date_ranges(
            100, "2025-01-01", "2025-01-31", topic_id=42
        )

        assert missing_chat == []
        assert missing_topic == [("2025-01-01", "2025-01-31")]

    @pytest.mark.asyncio
    async def test_iter_messages_by_date_isolated(self, cache):
        msg_chat = _make_msg(1, date="2025-01-15T12:00:00", text="chat")
        msg_topic = _make_msg(2, date="2025-01-15T12:00:00", text="topic")

        await cache.store_messages(100, [msg_chat], topic_id=0)
        await cache.store_messages(100, [msg_topic], topic_id=99)

        chat_result = await cache.get_messages_by_date(100, "2025-01-15", "2025-01-15", topic_id=0)
        topic_result = await cache.get_messages_by_date(100, "2025-01-15", "2025-01-15", topic_id=99)

        assert len(chat_result) == 1 and chat_result[0].text == "chat"
        assert len(topic_result) == 1 and topic_result[0].text == "topic"

    @pytest.mark.asyncio
    async def test_default_topic_id_zero(self, cache):
        """Без указания topic_id используется 0 (обратная совместимость)."""
        await cache.store_messages(100, _make_messages([1, 2, 3]))
        msgs = await cache.get_messages(100, 0, 10)
        assert len(msgs) == 3

        # Явно запросить topic_id=0 — тот же результат
        msgs_explicit = await cache.get_messages(100, 0, 10, topic_id=0)
        assert len(msgs_explicit) == 3


class TestReopenPersistence:
    # Кэш лежит на хосте (bind mount). После рестарта/редеплоя контейнера
    # SQLite-файл тот же — данные и id-ranges должны сохраниться,
    # повторный initialize() на тот же путь не сбрасывает схему.

    def _make_cache(self, db_path: str) -> MessageCache:
        return MessageCache(db_path=db_path, max_disk_bytes=10 * 1024 * 1024,
                            max_messages_per_chat=1000, ttl_seconds=3600)

    @pytest.mark.asyncio
    async def test_reopen_existing_db_preserves_data(self, tmp_path):
        db_path = str(tmp_path / "reopen.db")

        first = self._make_cache(db_path)
        await first.initialize()
        await first.store_messages(555, _make_messages([1, 2, 3]))
        await first.close()

        second = self._make_cache(db_path)
        await second.initialize()
        try:
            msgs = await second.get_messages(555, 1, 3)
            assert [m.id for m in msgs] == [1, 2, 3]
            assert msgs[0].text == "msg_1"

            ranges = await second.get_cached_ranges(555)
            assert ranges == [[1, 3]]
        finally:
            await second.close()

    @pytest.mark.asyncio
    async def test_reopen_after_full_export_workflow(self, tmp_path):
        # Эмуляция цикла: воркер поднялся, закэшировал чат, упал/был рестартнут,
        # воркер поднялся снова — повторный экспорт того же диапазона должен
        # быть cache HIT (get_missing_ranges → []), никаких запросов к Telegram.
        db_path = str(tmp_path / "workflow.db")

        first = self._make_cache(db_path)
        await first.initialize()
        await first.store_messages(777, _make_messages(list(range(100, 201))))
        await first.close()

        second = self._make_cache(db_path)
        await second.initialize()
        try:
            missing = await second.get_missing_ranges(777, 100, 200)
            assert missing == []

            count = await second.count_messages(777, 100, 200)
            assert count == 101
        finally:
            await second.close()


# ===== Sentinel: read pool, per-chat lock, page_size migration =====


class TestReadPool:

    @pytest.mark.asyncio
    async def test_pool_initialized_with_configured_size(self, cache):
        # Read pool создаётся в initialize() и содержит N read-only conn
        assert cache._read_pool is not None
        assert cache._read_pool.qsize() == cache._read_pool_size
        assert len(cache._read_conns) == cache._read_pool_size

    @pytest.mark.asyncio
    async def test_pool_conn_is_query_only(self, cache):
        # Read conn должны быть в query_only режиме — попытка INSERT падает
        await cache.store_messages(1, _make_messages([1, 2]))
        rc = cache._read_conns[0]
        with pytest.raises(aiosqlite.OperationalError):
            await rc.execute(
                "INSERT INTO messages(chat_id, topic_id, msg_id, msg_ts, data) "
                "VALUES (?,?,?,?,?)",
                (999, 0, 999, 0, b""),
            )

    @pytest.mark.asyncio
    async def test_acquire_read_returns_to_pool(self, cache):
        # Acquire → use → release: после async with размер пула восстановлен
        size_before = cache._read_pool.qsize()
        async with cache._acquire_read() as rc:
            assert rc is not None
            assert cache._read_pool.qsize() == size_before - 1
        assert cache._read_pool.qsize() == size_before

    @pytest.mark.asyncio
    async def test_acquire_read_fallback_when_pool_disabled(self, tmp_path):
        # При CACHE_READ_POOL_SIZE=0 pool=None → fallback на main conn
        c = MessageCache(db_path=str(tmp_path / "no_pool.db"))
        c._read_pool_size = 0
        await c.initialize()
        try:
            assert c._read_pool is None
            async with c._acquire_read() as rc:
                assert rc is c._db
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_concurrent_iter_messages_uses_different_conns(self, cache):
        # Параллельные iter_messages должны брать разные conn из пула
        await cache.store_messages(1, _make_messages(list(range(1, 21))))
        seen_conns = set()

        async def reader():
            async with cache._acquire_read() as rc:
                seen_conns.add(id(rc))
                # Hold conn до сигнала
                await asyncio.sleep(0.05)

        await asyncio.gather(reader(), reader(), reader(), reader())
        assert len(seen_conns) == cache._read_pool_size

    @pytest.mark.asyncio
    async def test_iter_messages_reads_via_pool(self, cache):
        # iter_messages должен использовать _acquire_read (не main conn)
        await cache.store_messages(42, _make_messages([1, 2, 3]))
        result = await cache.get_messages(42, 1, 3)
        assert [m.id for m in result] == [1, 2, 3]

    @pytest.mark.asyncio
    async def test_iter_messages_by_date_reads_via_pool(self, cache):
        await cache.store_messages(42, _make_messages([1, 2, 3]))
        result = await cache.get_messages_by_date(42, "2025-01-01", "2025-01-01")
        assert len(result) == 3

    @pytest.mark.asyncio
    async def test_close_closes_all_read_conns(self, tmp_path):
        c = MessageCache(db_path=str(tmp_path / "close.db"))
        await c.initialize()
        conns = list(c._read_conns)
        assert len(conns) == c._read_pool_size
        await c.close()
        assert c._read_conns == []
        assert c._read_pool is None
        # После close попытка execute на закрытом conn падает с любой Exception
        for rc in conns:
            with pytest.raises(Exception):
                await rc.execute("SELECT 1")


class TestPerChatLock:

    @pytest.mark.asyncio
    async def test_lock_created_per_chat(self, cache):
        # Каждый chat_id получает свой Lock; повторный store не создаёт новый
        await cache.store_messages(1, _make_messages([1]))
        await cache.store_messages(2, _make_messages([1]))
        await cache.store_messages(1, _make_messages([2]))
        assert 1 in cache._chat_locks
        assert 2 in cache._chat_locks
        assert cache._chat_locks[1] is not cache._chat_locks[2]

    @pytest.mark.asyncio
    async def test_lock_serializes_same_chat(self, cache):
        # Два concurrent store на один chat_id — последовательны
        order = []

        async def store(msg_id, delay):
            async with cache._chat_locks.setdefault(99, asyncio.Lock()):
                order.append(f"start_{msg_id}")
                await asyncio.sleep(delay)
                order.append(f"end_{msg_id}")

        await asyncio.gather(store(1, 0.02), store(2, 0.01))
        # start/end чередуются, не пересекаются — lock работает
        assert order == ["start_1", "end_1", "start_2", "end_2"] or \
               order == ["start_2", "end_2", "start_1", "end_1"]

    @pytest.mark.asyncio
    async def test_different_chats_dont_block_each_other(self, cache):
        # Разные chat_id блокируются независимо
        order = []

        async def store(chat_id, msg_id, delay):
            await cache.store_messages(chat_id, [_make_msg(msg_id)])
            order.append((chat_id, msg_id))

        # Запускаем два разных чата параллельно
        await asyncio.gather(store(10, 1, 0), store(20, 1, 0))
        assert (10, 1) in order
        assert (20, 1) in order

    @pytest.mark.asyncio
    async def test_close_clears_chat_locks(self, tmp_path):
        # close() должен очистить _chat_locks (привязка к event loop)
        c = MessageCache(db_path=str(tmp_path / "lock_close.db"))
        await c.initialize()
        await c.store_messages(1, _make_messages([1]))
        assert 1 in c._chat_locks
        await c.close()
        assert c._chat_locks == {}

    @pytest.mark.asyncio
    async def test_lock_removed_on_eviction(self, tmp_path):
        # Eviction удаляет lock из dict — иначе unbounded growth
        c = MessageCache(
            db_path=str(tmp_path / "lock_evict.db"),
            max_disk_bytes=10 * 1024 * 1024,
        )
        await c.initialize()
        try:
            await c.store_messages(555, _make_messages([1, 2, 3]))
            await c.store_messages(666, _make_messages([1, 2, 3]))
            await c.get_messages(666, 1, 3)  # touch 666 → 555 = LRU
            assert 555 in c._chat_locks

            c.max_disk_bytes = 0
            await c.evict_if_needed()
            assert 555 not in c._chat_locks
        finally:
            await c.close()


class TestPageSizeMigration:

    @pytest.mark.asyncio
    async def test_migration_skipped_when_disabled(self, tmp_path, monkeypatch):
        # CACHE_VACUUM_PAGE_SIZE_ON_START=False → миграция skipped, page_size остаётся default
        from config import settings
        monkeypatch.setattr(settings, "CACHE_VACUUM_PAGE_SIZE_ON_START", False)
        c = MessageCache(db_path=str(tmp_path / "no_migrate.db"))
        await c.initialize()
        try:
            async with c._db.execute("PRAGMA page_size") as cur:
                row = await cur.fetchone()
            # SQLite default 4096 — миграция не сработала
            assert row[0] == 4096
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_migration_runs_when_enabled(self, tmp_path, monkeypatch):
        from config import settings
        monkeypatch.setattr(settings, "CACHE_VACUUM_PAGE_SIZE_ON_START", True)
        monkeypatch.setattr(settings, "CACHE_TARGET_PAGE_SIZE", 8192)
        c = MessageCache(db_path=str(tmp_path / "migrate.db"))
        await c.initialize()
        try:
            async with c._db.execute("PRAGMA page_size") as cur:
                row = await cur.fetchone()
            assert row[0] == 8192
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_migration_skipped_when_already_target(
        self, tmp_path, monkeypatch, caplog
    ):
        # Повторная инициализация на уже-мигрированной БД → skip без VACUUM
        from config import settings
        monkeypatch.setattr(settings, "CACHE_VACUUM_PAGE_SIZE_ON_START", True)
        monkeypatch.setattr(settings, "CACHE_TARGET_PAGE_SIZE", 8192)
        db_path = str(tmp_path / "skip.db")

        first = MessageCache(db_path=db_path)
        await first.initialize()
        await first.close()

        with caplog.at_level("INFO"):
            second = MessageCache(db_path=db_path)
            await second.initialize()
        try:
            # Не должно быть второй migration log line
            migrate_logs = [r for r in caplog.records if "migrated page_size" in r.message]
            assert len(migrate_logs) == 0
        finally:
            await second.close()

    @pytest.mark.asyncio
    async def test_migration_preserves_data(self, tmp_path, monkeypatch):
        # VACUUM не теряет данные при смене page_size
        from config import settings
        # Шаг 1: создать БД на default page_size (4096), записать данные
        monkeypatch.setattr(settings, "CACHE_VACUUM_PAGE_SIZE_ON_START", False)
        db_path = str(tmp_path / "preserve.db")
        first = MessageCache(db_path=db_path)
        await first.initialize()
        await first.store_messages(777, _make_messages(list(range(1, 51))))
        await first.close()

        # Шаг 2: включить миграцию, открыть ту же БД
        monkeypatch.setattr(settings, "CACHE_VACUUM_PAGE_SIZE_ON_START", True)
        monkeypatch.setattr(settings, "CACHE_TARGET_PAGE_SIZE", 8192)
        second = MessageCache(db_path=db_path)
        await second.initialize()
        try:
            # page_size мигрировал
            async with second._db.execute("PRAGMA page_size") as cur:
                row = await cur.fetchone()
            assert row[0] == 8192
            # Данные не потеряны
            count = await second.count_messages(777, 1, 50)
            assert count == 50
        finally:
            await second.close()

    @pytest.mark.asyncio
    async def test_publish_cache_ranges_to_redis_on_store(self, tmp_path, redis_client):
        """T22: после store_messages MessageCache публикует cache:ranges:{chat_id}
        в Redis, чтобы Java ExportJobProducer.isLikelyCached() мог направить
        повторный экспорт в Express queue. Без этого ключа Express ветка мертва."""
        c = MessageCache(db_path=str(tmp_path / "ranges_redis.db"))
        await c.initialize()
        try:
            # canonical lookup → None (нет username), значит один publish — numeric
            c.redis_client = redis_client

            await c.store_messages(424242, _make_messages([10, 11, 12]))

            key = "cache:ranges:424242"
            assert await redis_client.get(key) == "[[10,12]]"
            assert redis_client.only_command("SET") == (key, "[[10,12]]", "EX", 30 * 86400)
            assert 30 * 86400 - 10 <= await redis_client.ttl(key) <= 30 * 86400
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_publish_cache_ranges_dual_write_with_username(self, tmp_path, redis_client):
        """T22 regression: для numeric input юзера обратный canonical маппинг
        `canonical:{numeric}→username` ломает Java lookup — Java получит
        username и будет искать cache:ranges:{username}. Поэтому publish
        дублируется под username, если он известен в Redis."""
        c = MessageCache(db_path=str(tmp_path / "ranges_dual.db"))
        await c.initialize()
        try:
            await redis_client.set("canonical:-100123", "mychat")
            c.redis_client = redis_client

            await c.store_messages(-100123, _make_messages([1, 2, 3]))

            keys = await redis_client.keys("cache:ranges:*")
            assert "cache:ranges:-100123" in keys
            assert "cache:ranges:mychat" in keys
            # canonical lookup был сделан
            assert redis_client.only_command("GET") == ("canonical:-100123",)
            assert await redis_client.mget(keys) == ["[[1,3]]", "[[1,3]]"]
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_publish_cache_ranges_skipped_for_topic(self, tmp_path, redis_client):
        """T22: Java логика isLikelyCached без topic-awareness — Express ветка
        для топиков нерелевантна. Публикация ограничена topic_id=0."""
        c = MessageCache(db_path=str(tmp_path / "ranges_topic.db"))
        await c.initialize()
        try:
            c.redis_client = redis_client
            await c.store_messages(100, _make_messages([1, 2]), topic_id=42)
            assert await redis_client.dbsize() == 0
            assert not any(cmd[0] == "SET" for cmd in redis_client.commands)
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_publish_cache_ranges_merges_after_second_store(self, tmp_path, redis_client):
        """T22 regression: после двух store с непересекающимися интервалами в Redis
        ложится JSON с обоими диапазонами. Без этого Java увидит ranges от первого
        store и считает кэшем только его, недо-роутит express в реальности с двух."""
        c = MessageCache(db_path=str(tmp_path / "ranges_merge.db"))
        await c.initialize()
        try:
            c.redis_client = redis_client

            await c.store_messages(700, _make_messages([1, 2, 3]))
            await c.store_messages(700, _make_messages([100, 101]))

            # Последний set должен содержать ОБА диапазона
            import json as _json
            ranges = _json.loads(await redis_client.get("cache:ranges:700"))
            assert [1, 3] in ranges
            assert [100, 101] in ranges
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_publish_cache_ranges_username_with_special_chars(self, tmp_path, redis_client):
        """T22 regression: username может содержать точки/дефисы (Telegram редко,
        но возможно через канонические переадресации). Не должно ронять publish."""
        c = MessageCache(db_path=str(tmp_path / "ranges_unicode.db"))
        await c.initialize()
        try:
            await redis_client.set("canonical:-100999", "my-chat.name")
            c.redis_client = redis_client
            await c.store_messages(-100999, _make_messages([1]))
            keys = await redis_client.keys("cache:ranges:*")
            assert "cache:ranges:-100999" in keys
            assert "cache:ranges:my-chat.name" in keys
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_evict_invalidates_cache_ranges_in_redis(self, tmp_path, redis_client):
        """Eviction must remove Redis cache:ranges hints used for express routing."""
        c = MessageCache(db_path=str(tmp_path / "ranges_evict.db"))
        await c.initialize()
        try:
            await redis_client.set("canonical:-100123", "mychat")
            c.redis_client = redis_client

            await c.store_messages(-100123, _make_messages([1, 2, 3]))
            c.max_disk_bytes = 1

            assert await c.evict_if_needed() == 1
            keys = ("cache:ranges:-100123", "cache:ranges:mychat")
            assert redis_client.only_command("DEL") == keys
            assert await redis_client.exists(*keys) == 0
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_evict_cache_range_invalidation_without_redis_is_noop(self, tmp_path):
        c = MessageCache(db_path=str(tmp_path / "ranges_no_redis.db"))
        await c.initialize()
        try:
            await c._invalidate_cache_ranges_in_redis(-100123)
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_evict_cache_range_invalidation_swallows_redis_errors(self, tmp_path, redis_client):
        c = MessageCache(db_path=str(tmp_path / "ranges_redis_error.db"))
        await c.initialize()
        try:
            await redis_client.aclose()
            redis_client.socket_path.unlink()
            c.redis_client = redis_client

            await c._invalidate_cache_ranges_in_redis(-100123)

            assert redis_client.only_command("DEL") == ("cache:ranges:-100123",)
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_publish_cache_ranges_swallows_redis_errors(self, tmp_path, redis_client):
        """T22: Redis down не должен ронять ingestion — SQLite уже зафиксирован."""
        c = MessageCache(db_path=str(tmp_path / "ranges_err.db"))
        await c.initialize()
        try:
            await redis_client.aclose()
            redis_client.socket_path.unlink()
            c.redis_client = redis_client
            # Не должно бросать — best-effort publish
            stored = await c.store_messages(999, _make_messages([1, 2, 3]))
            assert stored == 3
            assert await c.get_cached_ranges(999) == [[1, 3]]
            assert redis_client.only_command("SET")[0] == "cache:ranges:999"
        finally:
            await c.close()

    @pytest.mark.asyncio
    async def test_migration_skipped_low_disk_space(
        self, tmp_path, monkeypatch, caplog
    ):
        # Если free space < 2x db_size → skip миграции с warning
        from config import settings
        import shutil
        monkeypatch.setattr(settings, "CACHE_VACUUM_PAGE_SIZE_ON_START", False)
        db_path = str(tmp_path / "low_disk.db")
        first = MessageCache(db_path=db_path)
        await first.initialize()
        await first.store_messages(1, _make_messages(list(range(1, 11))))
        await first.close()

        # A sparse extension changes the real file size without consuming free space.
        free_bytes = shutil.disk_usage(tmp_path).free
        os.truncate(db_path, free_bytes)
        assert os.path.getsize(db_path) == free_bytes
        assert os.stat(db_path).st_blocks * 512 < free_bytes

        monkeypatch.setattr(settings, "CACHE_VACUUM_PAGE_SIZE_ON_START", True)
        monkeypatch.setattr(settings, "CACHE_TARGET_PAGE_SIZE", 8192)
        second = MessageCache(db_path=db_path)
        with caplog.at_level("WARNING"):
            await second.initialize()
        try:
            # page_size остался default — миграция skipped
            async with second._db.execute("PRAGMA page_size") as cur:
                row = await cur.fetchone()
            assert row[0] == 4096
            # Warning об skip
            assert any(
                "page_size migration skipped" in r.message for r in caplog.records
            )
        finally:
            await second.close()


class TestCacheSizePragma:

    @pytest.mark.asyncio
    async def test_cache_size_is_8mb(self, cache):
        # cache_size=-8192 = 8 MB на main conn
        async with cache._db.execute("PRAGMA cache_size") as cur:
            row = await cur.fetchone()
        # Negative value = KB; -8192 = 8 MB
        assert row[0] == -8192


@pytest.mark.asyncio
async def test_exact_cache_window_is_inclusive_and_supports_open_edges(cache):
    from datetime import datetime, timezone

    await cache.store_messages(123, [
        _make_msg(i, date=f"2025-01-01T{i:02}:00:00") for i in range(1, 5)
    ])
    low = datetime(2025, 1, 1, 2, tzinfo=timezone.utc)
    high = datetime(2025, 1, 1, 3, tzinfo=timezone.utc)
    for bounds, ids in (
        ((low, high), [2, 3]),
        ((None, high), [1, 2, 3]),
        ((low, None), [2, 3, 4]),
    ):
        assert [msg.id async for msg in cache.iter_messages_by_date(
            123, None, None, exact_bounds=bounds,
        )] == ids
    assert await cache.count_messages_by_date(
        123, "2025-01-01", "2025-01-01", exact_bounds=(low, high),
    ) == 2


@pytest.mark.parametrize("logical,free,reserve,expected", [
    (64, 12, 32, 44),
    (64, 31, 32, 63),
    (64, 32, 32, 64),
    (64, 0, 80, 0),
    (64, 480, 32, 256),
])
def test_cache_budget_keeps_space_for_exports(logical, free, reserve, expected):
    from message_cache import _cache_target_bytes

    unit = 1024 * 1024
    assert _cache_target_bytes(400 * unit, logical * unit, 512 * unit,
                               free * unit, reserve * unit) == expected * unit


def test_cache_budget_respects_configured_limit_and_real_filesystem(tmp_path):
    import shutil
    from tests.worker_settings import worker_settings

    unit = 1024 * 1024
    capacity = shutil.disk_usage(tmp_path).total // unit
    cache = MessageCache(str(tmp_path / "cache.db"), max_disk_bytes=10 * unit)
    with worker_settings(EXPORT_MIN_FREE_DISK_MB=0):
        assert cache._effective_cache_target(10 * unit) == 9 * unit
    with worker_settings(EXPORT_MIN_FREE_DISK_MB=capacity + 11):
        assert cache._effective_cache_target(10 * unit) == 0


def test_legacy_rebuild_keeps_rows_and_a_recoverable_backup(tmp_path):
    import sqlite3
    from compact_legacy_cache import compact

    db = tmp_path / "cache.db"
    backup = tmp_path / "backup.db"
    with sqlite3.connect(db) as conn:
        conn.executescript(
            "CREATE TABLE messages(body TEXT); CREATE TABLE chat_meta(id);"
            "CREATE TABLE chat_id_ranges(id); INSERT INTO messages VALUES ('fixture');"
        )
    assert compact(db, backup)
    assert backup.stat().st_mode & 0o777 == 0o600
    for path, mode in [(db, 2), (backup, 0)]:
        with sqlite3.connect(path) as conn:
            assert conn.execute("PRAGMA auto_vacuum").fetchone() == (mode,)
            assert conn.execute("SELECT body FROM messages").fetchall() == [("fixture",)]
    assert not compact(db, backup)


def test_refuses_unrelated_database_without_creating_backup(tmp_path):
    import sqlite3
    from compact_legacy_cache import compact

    db = tmp_path / "unrelated.db"
    with sqlite3.connect(db) as conn:
        conn.execute("CREATE TABLE unrelated(id)")
    backup = tmp_path / "backup.db"
    with pytest.raises(ValueError, match="Not a Telegram message cache"):
        compact(db, backup)
    assert not backup.exists()


def test_legacy_rebuild_does_not_modify_a_locked_wal_cache(tmp_path):
    import sqlite3
    from contextlib import closing
    from compact_legacy_cache import compact

    db = tmp_path / "cache.db"
    backup = tmp_path / "backup.db"
    with closing(sqlite3.connect(db)) as conn:
        conn.executescript(
            "PRAGMA journal_mode=WAL;"
            "CREATE TABLE messages(body TEXT); CREATE TABLE chat_meta(id);"
            "CREATE TABLE chat_id_ranges(id);"
        )
        conn.execute("BEGIN IMMEDIATE")
        conn.execute("INSERT INTO messages VALUES ('fixture')")
        with pytest.raises(sqlite3.OperationalError, match="locked"):
            compact(db, backup)
        assert not backup.exists()
        conn.commit()
    assert compact(db, backup)
    with sqlite3.connect(db) as rebuilt:
        assert rebuilt.execute("SELECT body FROM messages").fetchall() == [("fixture",)]


def test_legacy_rebuild_checks_disk_budget_before_making_a_backup(tmp_path, monkeypatch):
    import sqlite3
    from types import SimpleNamespace
    import compact_legacy_cache as maintenance

    db = tmp_path / "cache.db"
    backup = tmp_path / "backup.db"
    with sqlite3.connect(db) as conn:
        conn.executescript("CREATE TABLE messages(body); CREATE TABLE chat_meta(id); CREATE TABLE chat_id_ranges(id);")
    with pytest.raises(ValueError, match="different files"):
        maintenance.compact(db, db)
    monkeypatch.setattr(maintenance.shutil, "disk_usage", lambda _: SimpleNamespace(free=0))
    with pytest.raises(OSError, match="Not enough free space"):
        maintenance.compact(db, backup)
    assert not backup.exists()


def test_legacy_cache_command_reports_rebuild_and_noop(tmp_path):
    import sqlite3
    import subprocess
    import sys
    from pathlib import Path

    db = tmp_path / "cache.db"
    backup = tmp_path / "backup.db"
    with sqlite3.connect(db) as conn:
        conn.executescript("CREATE TABLE messages(body); CREATE TABLE chat_meta(id); CREATE TABLE chat_id_ranges(id);")
    command = [sys.executable, str(Path(__file__).resolve().parents[1] / "compact_legacy_cache.py"), str(db), str(backup)]
    first = subprocess.run(command, check=True, capture_output=True, text=True)
    assert "backup retained" in first.stdout
    second = subprocess.run(command, check=True, capture_output=True, text=True)
    assert "Already incremental" in second.stdout


def test_legacy_rebuild_removes_an_incomplete_backup_and_leaves_original(tmp_path, monkeypatch):
    import sqlite3
    import compact_legacy_cache as maintenance

    db = tmp_path / "cache.db"
    backup = tmp_path / "backup.db"
    with sqlite3.connect(db) as conn:
        conn.executescript("CREATE TABLE messages(body); CREATE TABLE chat_meta(id); CREATE TABLE chat_id_ranges(id);")
    original_connect = sqlite3.connect

    class BrokenBackupTarget(sqlite3.Connection):
        def execute(self, sql, *args, **kwargs):
            if sql == "PRAGMA quick_check":
                raise sqlite3.DatabaseError("fixture")
            return super().execute(sql, *args, **kwargs)

    def connect(path, *args, **kwargs):
        if path == backup:
            kwargs["factory"] = BrokenBackupTarget
        return original_connect(path, *args, **kwargs)

    monkeypatch.setattr(maintenance.sqlite3, "connect", connect)
    with pytest.raises(sqlite3.DatabaseError, match="fixture"):
        maintenance.compact(db, backup)
    assert not backup.exists()
    with original_connect(db) as conn:
        assert conn.execute("PRAGMA auto_vacuum").fetchone() == (0,)

async def test_edit_invalidates_full_and_incremental_artifact(cache, tmp_path):
    cache.artifact_min_bytes = 1
    cache.artifact_enabled = True
    await cache.store_messages(123, _make_messages([1, 2]))
    source = tmp_path / "source.txt"
    source.write_text("msg_1\nmsg_2\n")
    assert await cache.save_full_export_artifact(123, 0, 2, 2, str(source))
    await cache.store_messages(123, [_make_msg(3)])
    assert await cache.get_latest_full_export_artifact(123, 0, 3, 3)
    await cache.store_messages(123, [_make_msg(1, "edited")])
    assert await cache.get_full_export_artifact(123, 0, 2, 2) is None
    assert await cache.get_latest_full_export_artifact(123, 0, 3, 3) is None


@pytest.mark.asyncio
@pytest.mark.parametrize("lookup", ["get_full_export_artifact", "get_latest_full_export_artifact"])
@pytest.mark.parametrize("damage", ["truncated", "same_size"])
async def test_corrupted_artifact_is_not_reused_for_delivery_or_extension(tmp_path, lookup, damage):
    from pathlib import Path

    source = tmp_path / "source.txt"
    source.write_bytes(b"0123456789")
    cache = MessageCache(db_path=str(tmp_path / "messages.db"), artifact_enabled=True,
                         artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
                         artifact_max_bytes=1024)
    await cache.initialize()
    try:
        await cache.store_messages(123, [_make_msg(1)])
        path, _ = await cache.save_full_export_artifact(123, 0, 1, 1, str(source))
        Path(path).write_bytes(b"01234" if damage == "truncated" else b"abcdefghij")
        if damage == "same_size":
            os.utime(path, (100, 100))  # deterministic even on low-resolution filesystems
        assert await getattr(cache, lookup)(123, 0, 1, 1) is None
        assert await cache._artifact_total_bytes() == 0
        assert await cache.get_messages(123, 1, 1) == [_make_msg(1)]
    finally:
        await cache.close()


@pytest.mark.asyncio
async def test_cache_hit_persists_last_access_and_releases_writer_without_another_job(cache):
    await cache.store_messages(123, [_make_msg(1)])
    await cache._db.execute("UPDATE chat_meta SET last_accessed=0")
    await cache._db.commit()
    assert await cache.get_messages(123, 1, 1) == [_make_msg(1)]
    async with aiosqlite.connect(cache.db_path, timeout=0) as other:
        async with other.execute("SELECT last_accessed FROM chat_meta WHERE chat_id=123") as cursor:
            assert (await cursor.fetchone())[0] > 0
        await other.execute("BEGIN IMMEDIATE")
        await other.rollback()


@pytest.mark.parametrize("unavailable", [True, False])
async def test_artifact_copy_failure_preserves_existing_snapshot(cache, tmp_path, unavailable, monkeypatch, caplog):
    import shutil
    from config import settings
    from pathlib import Path

    cache.artifact_enabled = True
    cache.artifact_min_bytes = 1
    cache.artifact_dir = str(tmp_path / "snapshots")
    source = tmp_path / "ready.txt"
    source.write_text("original")
    saved, size = await cache.save_full_export_artifact(100, 0, 1, 1, str(source))
    source.write_text("replacement")
    if unavailable:
        # Lose the directory between mkdir and statvfs. Keep the original for inspection.
        mkdir = Path.mkdir
        root = Path(cache.artifact_dir).resolve()
        moved = tmp_path / "offline"

        def detach_after_mkdir(path, *args, **kwargs):
            mkdir(path, *args, **kwargs)
            if path == root:
                root.rename(moved)

        monkeypatch.setattr(Path, "mkdir", detach_after_mkdir)
    else:
        reserve = shutil.disk_usage(tmp_path).free // (1024 * 1024) + 1024
        monkeypatch.setattr(settings, "EXPORT_MIN_FREE_DISK_MB", reserve)
    assert await cache.save_full_export_artifact(100, 0, 2, 2, str(source)) is None
    if unavailable:
        assert "cannot check free space" in caplog.text
        moved.rename(root)
    assert Path(saved).read_text() == "original"
    assert size == 8
    assert source.read_text() == "replacement"
    assert not list(tmp_path.rglob("*.tmp"))

@pytest.mark.asyncio
async def test_protected_artifact_survives_eviction_and_replacement_on_cancel(tmp_path):
    c = MessageCache(db_path=str(tmp_path / "cache.db"), artifact_enabled=True,
                     artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
                     artifact_max_bytes=1024 * 1024)
    await c.initialize()
    source = tmp_path / "source.txt"
    source.write_text("first", encoding="utf-8")
    entered = asyncio.Event()
    release = asyncio.Event()
    try:
        first = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
        async def hold():
            async with c.protect_export(1, 0):
                entered.set()
                await release.wait()
        task = asyncio.create_task(hold())
        await entered.wait()
        assert await c.evict_artifacts_if_needed(max_bytes=0) == 0
        assert os.path.exists(first[0])
        source.write_text("second", encoding="utf-8")
        second = await c.save_full_export_artifact(1, 0, 2, 2, str(source))
        assert os.path.exists(first[0])
        assert os.path.exists(second[0])
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert not os.path.exists(first[0])
        assert not c._active_exports
        assert await c.evict_artifacts_if_needed(max_bytes=0) == 1
        assert not os.path.exists(second[0])
    finally:
        release.set()
        await c.close()

@pytest.mark.asyncio
async def test_nested_protection_keeps_only_matching_artifacts(tmp_path):
    c = MessageCache(db_path=str(tmp_path / "cache.db"), artifact_enabled=True,
                     artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
                     artifact_max_bytes=1024 * 1024)
    await c.initialize()
    source = tmp_path / "source.txt"
    source.write_text("data", encoding="utf-8")
    try:
        protected = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
        other = await c.save_full_export_artifact(2, 0, 1, 1, str(source))
        async with c.protect_export(1, 0):
            async with c.protect_export(1, 0):
                assert await c.evict_artifacts_if_needed(max_bytes=0) == 1
                assert not os.path.exists(other[0])
            assert os.path.exists(protected[0])
            assert await c.evict_artifacts_if_needed(max_bytes=0) == 0
        assert await c.evict_artifacts_if_needed(max_bytes=0) == 1
        assert not os.path.exists(protected[0])
    finally:
        await c.close()

@pytest.mark.asyncio
async def test_concurrent_artifact_saves_and_eviction_keep_protected_paths(tmp_path):
    c = MessageCache(db_path=str(tmp_path / "cache.db"), artifact_enabled=True,
                     artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
                     artifact_max_bytes=1024 * 1024)
    await c.initialize()
    source = tmp_path / "source.txt"
    source.write_text("data", encoding="utf-8")
    try:
        async with c.protect_export(1, 0):
            initial = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
            results = await asyncio.gather(
                c.save_full_export_artifact(1, 0, 2, 2, str(source)),
                c.save_full_export_artifact(1, 0, 3, 3, str(source)),
                c.evict_artifacts_if_needed(max_bytes=0),
            )
            assert results[2] == 0
            assert all(os.path.exists(item[0]) for item in [initial, *results[:2]])
        async with c._db.execute("SELECT file_path FROM export_artifacts") as cursor:
            rows = await cursor.fetchall()
        assert len(rows) == 1
        assert set(str(path) for path in c._artifact_root().glob("*.txt")) == {rows[0][0]}
    finally:
        await c.close()

@pytest.mark.asyncio
async def test_cross_chat_writer_failure_cannot_rollback_other_chat(cache):
    async with cache._db.execute(
        "CREATE TRIGGER fail_chat_two BEFORE INSERT ON chat_id_ranges "
        "WHEN NEW.chat_id = 2 BEGIN SELECT RAISE(ABORT, 'range rejected'); END"
    ):
        pass
    await cache._db.commit()
    with sqlite3.connect(cache.db_path) as blocker:
        blocker.execute("BEGIN IMMEDIATE")
        first = asyncio.create_task(cache.store_messages(1, _make_messages([1])))
        async with asyncio.timeout(3):
            while not cache._write_lock.locked():
                await asyncio.sleep(0.01)
        second = asyncio.create_task(cache.store_messages(2, _make_messages([1])))
        await asyncio.sleep(0.05)
        assert not first.done() and not second.done()
        blocker.rollback()
        assert await first == 1
        with pytest.raises(sqlite3.IntegrityError, match="range rejected"):
            await second
    assert await cache.count_messages(1, 0, 10) == 1
    assert await cache.count_messages(2, 0, 10) == 0

@pytest.mark.asyncio
async def test_cancelled_writer_rolls_back_before_next_writer(cache):
    with sqlite3.connect(cache.db_path) as blocker:
        blocker.execute("BEGIN IMMEDIATE")
        first = asyncio.create_task(cache.store_messages(1, _make_messages([1])))
        async with asyncio.timeout(3):
            while not cache._write_lock.locked():
                await asyncio.sleep(0.01)
        second = asyncio.create_task(cache.store_messages(2, _make_messages([1])))
        await asyncio.sleep(0.05)
        assert not first.done() and not second.done()
        first.cancel()
        blocker.rollback()
        with pytest.raises(asyncio.CancelledError):
            await first
        assert await second == 1
    assert await cache.count_messages(1, 0, 10) == 0
    assert await cache.count_messages(2, 0, 10) == 1

@pytest.mark.asyncio
async def test_cancelled_artifact_save_waiting_for_eviction_removes_new_copy(tmp_path):
    c = MessageCache(db_path=str(tmp_path / "cache.db"), artifact_enabled=True,
                     artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
                     artifact_max_bytes=1024 * 1024)
    await c.initialize()
    source = tmp_path / "source.txt"
    source.write_text("data", encoding="utf-8")
    try:
        initial = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
        async with c._eviction_lock:
            task = asyncio.create_task(c.save_full_export_artifact(1, 0, 2, 2, str(source)))
            async with asyncio.timeout(3):
                while not c._eviction_lock._waiters:
                    await asyncio.sleep(0.01)
            assert not task.done()
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
        assert set(map(str, c._artifact_root().glob("*.txt"))) == {initial[0]}
        assert await c.get_full_export_artifact(1, 0, 1, 1) == initial
    finally:
        await c.close()


@pytest.mark.asyncio
@pytest.mark.parametrize("operation", ["replace", "evict", "invalidate"])
async def test_cancelled_artifact_commit_keeps_only_referenced_files(tmp_path, monkeypatch, operation):
    c = MessageCache(db_path=str(tmp_path / "cache.db"), artifact_enabled=True,
                     artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
                     artifact_max_bytes=1024 * 1024)
    await c.initialize()
    source = tmp_path / "source.txt"
    source.write_text("data", encoding="utf-8")
    entered, resume = asyncio.Event(), asyncio.Event()
    commit = c._db.commit
    async def delayed_commit():
        await commit()
        entered.set()
        await resume.wait()
    try:
        initial = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
        monkeypatch.setattr(c._db, "commit", delayed_commit)
        if operation == "replace":
            action = c.save_full_export_artifact(1, 0, 2, 2, str(source))
        elif operation == "evict":
            action = c.evict_artifacts_if_needed(max_bytes=0)
        else:
            action = c.mark_id_range_checked(1, 1, 2)
        task = asyncio.create_task(action)
        await asyncio.wait_for(entered.wait(), 3)
        task.cancel()
        resume.set()
        with pytest.raises(asyncio.CancelledError):
            await task
        monkeypatch.setattr(c._db, "commit", commit)
        if operation != "replace":
            assert not os.path.exists(initial[0])
            assert await c.get_full_export_artifact(1, 0, 1, 1) is None
            return
        artifact = await c.get_full_export_artifact(1, 0, 2, 2)
        assert artifact is not None
        assert os.path.isfile(artifact[0])
        assert not os.path.exists(initial[0])
        assert len(list(c._artifact_root().glob("*.txt"))) == 1
    finally:
        resume.set()
        await c.close()


@pytest.mark.asyncio
async def test_failed_artifact_commit_preserves_previous_file(tmp_path):
    c = MessageCache(db_path=str(tmp_path / "cache.db"), artifact_enabled=True,
                     artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
                     artifact_max_bytes=1024 * 1024)
    await c.initialize()
    source = tmp_path / "source.txt"
    source.write_text("data", encoding="utf-8")
    try:
        initial = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
        await c._db.execute("PRAGMA foreign_keys=ON")
        await c._db.execute("CREATE TABLE commit_parent (id INTEGER PRIMARY KEY)")
        await c._db.execute("""
            CREATE TABLE commit_child (
                parent_id INTEGER REFERENCES commit_parent(id)
                DEFERRABLE INITIALLY DEFERRED
            )
        """)
        await c._db.execute("""
            CREATE TRIGGER fail_artifact_commit BEFORE INSERT ON export_artifacts
            BEGIN
                INSERT INTO commit_child(parent_id) VALUES (1);
            END
        """)
        await c._db.commit()
        with pytest.raises(aiosqlite.IntegrityError, match="FOREIGN KEY constraint failed"):
            await c.save_full_export_artifact(1, 0, 2, 2, str(source))
        assert await c.get_full_export_artifact(1, 0, 1, 1) == initial
        assert set(map(str, c._artifact_root().glob("*.txt"))) == {initial[0]}
    finally:
        await c.close()


@pytest.mark.asyncio
async def test_artifact_filename_collision_preserves_existing_file(tmp_path, monkeypatch):
    c = MessageCache(db_path=str(tmp_path / "cache.db"), artifact_enabled=True,
                     artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
                     artifact_max_bytes=1024 * 1024)
    await c.initialize()
    source = tmp_path / "source.txt"
    source.write_text("data", encoding="utf-8")
    try:
        initial = await c.save_full_export_artifact(1, 0, 1, 1, str(source))
        timestamp = os.stat(initial[0]).st_mtime_ns
        from message_cache import _copy_artifact_block

        def copy_with_same_timestamp(src, dst):
            more = _copy_artifact_block(src, dst)
            dst.flush()
            os.utime(dst.fileno(), ns=(timestamp, timestamp))
            return more

        monkeypatch.setattr("message_cache._copy_artifact_block", copy_with_same_timestamp)
        assert await c.save_full_export_artifact(1, 0, 1, 1, str(source)) is None
        assert await c.get_full_export_artifact(1, 0, 1, 1) == initial
        assert len(list(c._artifact_root().glob("*.txt"))) == 1
        assert not list(c._artifact_root().glob("*.tmp"))
    finally:
        await c.close()


@pytest.mark.parametrize("phase", ["copy", "file", "directory"])
async def test_cancelling_slow_artifact_sync_keeps_other_jobs_running_and_old_copy(tmp_path, monkeypatch, phase):
    import stat
    import threading

    cache = MessageCache(db_path=str(tmp_path / "cache.db"), artifact_enabled=True,
                         artifact_dir=str(tmp_path / "files"), artifact_min_bytes=1, artifact_max_bytes=2**23)
    await cache.initialize()
    src = tmp_path / "export.txt"
    src.write_bytes(b"a" * (1024 * 1024 + 1))
    loop = asyncio.get_running_loop()
    loop_thread = threading.get_ident()
    entered, release = asyncio.Event(), threading.Event()
    seen = []
    task = None
    try:
        initial = await cache.save_full_export_artifact(1, 0, 1, 1, str(src))
        assert initial

        def stall(kind):
            if kind == phase:
                same_thread = threading.get_ident() == loop_thread
                seen.append(same_thread)
                loop.call_soon_threadsafe(entered.set)
                # Never block the runner on a faulty synchronous implementation.
                if not same_thread:
                    assert release.wait(5)

        def slow_sync(fd):
            stall("directory" if stat.S_ISDIR(os.fstat(fd).st_mode) else "file")

        from message_cache import _copy_artifact_block

        def slow_copy(source, dest):
            stall("copy")
            return _copy_artifact_block(source, dest)

        monkeypatch.setattr("message_cache._copy_artifact_block", slow_copy)
        monkeypatch.setattr(os, "fsync", slow_sync)
        task = asyncio.create_task(cache.save_full_export_artifact(1, 0, 2, 2, str(src)))
        await asyncio.wait_for(entered.wait(), 3)
        assert seen == [False], "cache I/O blocked every export, heartbeat and cancellation handler"
        task.cancel()
        await asyncio.sleep(0)
        task.cancel()
        await asyncio.sleep(0)
        assert not task.done(), "a filesystem operation must not outlive cleanup of its files"
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert seen == [False], "cancellation continued copying later blocks"
        assert {str(p) for p in cache._artifact_root().iterdir()} == {initial[0]}
        assert await cache.get_full_export_artifact(1, 0, 1, 1) == initial
        assert await cache.get_full_export_artifact(1, 0, 2, 2) is None
    finally:
        release.set()
        if task is not None:
            await asyncio.gather(task, return_exceptions=True)
        await cache.close()
