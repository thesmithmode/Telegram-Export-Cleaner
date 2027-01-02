
"""Тесты снапшота статистики кэша для админ-дашборда."""

import json
import time
import pytest
from .redis_fixture import redis_client

from message_cache import MessageCache
from cache_stats import (
    REDIS_SNAPSHOT_KEY,
    REDIS_SNAPSHOT_TTL,
    build_snapshot,
    publish_snapshot,
)


@pytest.fixture
async def cache(tmp_path):
    c = MessageCache(
        db_path=str(tmp_path / "stats_cache.db"),
        max_disk_bytes=10 * 1024 * 1024,  # 10 MB для предсказуемого pct
        max_messages_per_chat=1000,
        ttl_seconds=3600,
    )
    await c.initialize()
    yield c
    await c.close()


async def _insert_meta(cache, chat_id, topic_id, msg_count, size_bytes, last_accessed):
    await cache._db.execute(
        "INSERT INTO chat_meta(chat_id, topic_id, last_accessed, msg_count, size_bytes) "
        "VALUES (?, ?, ?, ?, ?)",
        (chat_id, topic_id, last_accessed, msg_count, size_bytes),
    )
    await cache._db.commit()


class TestBuildSnapshotTotals:

    @pytest.mark.asyncio
    async def test_empty_cache_returns_zero_totals(self, cache):
        snap = await build_snapshot(cache)
        assert snap.used_bytes == 0
        assert snap.total_chats == 0
        assert snap.total_messages == 0
        assert snap.pct == 0.0
        assert snap.limit_bytes == 10 * 1024 * 1024
        assert snap.top_chats == []

    @pytest.mark.asyncio
    async def test_totals_sum_from_chat_meta(self, cache):
        now = time.time()
        await _insert_meta(cache, 100, 0, 50, 1_000_000, now)
        await _insert_meta(cache, 200, 0, 30, 500_000, now)
        await _insert_meta(cache, 200, 42, 10, 100_000, now)  # topic

        snap = await build_snapshot(cache)
        assert snap.used_bytes == 1_600_000
        assert snap.total_messages == 90
        assert snap.total_chats == 2  # DISTINCT chat_id

    @pytest.mark.asyncio
    async def test_pct_computed_from_limit(self, cache):
        now = time.time()
        # 2 MB из 10 MB = 20%
        await _insert_meta(cache, 1, 0, 1, 2 * 1024 * 1024, now)
        snap = await build_snapshot(cache)
        assert snap.pct == pytest.approx(20.0, abs=0.01)

    @pytest.mark.asyncio
    async def test_pct_zero_when_limit_zero(self, tmp_path):
        c = MessageCache(
            db_path=str(tmp_path / "z.db"),
            max_disk_bytes=0,
        )
        await c.initialize()
        try:
            await _insert_meta(c, 1, 0, 1, 1000, time.time())
            snap = await build_snapshot(c)
            assert snap.pct == 0.0
            assert snap.limit_bytes == 0
        finally:
            await c.close()


class TestTopChats:

    @pytest.mark.asyncio
    async def test_top_chats_sorted_desc_by_size(self, cache):
        now = time.time()
        await _insert_meta(cache, 1, 0, 10, 100, now)
        await _insert_meta(cache, 2, 0, 10, 500, now)
        await _insert_meta(cache, 3, 0, 10, 300, now)

        snap = await build_snapshot(cache)
        assert [e.chat_id for e in snap.top_chats] == [2, 3, 1]

    @pytest.mark.asyncio
    async def test_top_chats_limited_to_top_n(self, cache):
        now = time.time()
        for i in range(60):
            await _insert_meta(cache, i + 1, 0, 1, i + 1, now)

        snap = await build_snapshot(cache, top_n=50)
        assert len(snap.top_chats) == 50
        # Самый большой size_bytes первым
        assert snap.top_chats[0].size_bytes == 60
        assert snap.top_chats[-1].size_bytes == 11

    @pytest.mark.asyncio
    async def test_top_chat_pct_relative_to_used(self, cache):
        now = time.time()
        await _insert_meta(cache, 1, 0, 5, 750, now)
        await _insert_meta(cache, 2, 0, 5, 250, now)

        snap = await build_snapshot(cache)
        # used=1000; chat 1 = 75%, chat 2 = 25%
        pct_by_id = {e.chat_id: e.pct for e in snap.top_chats}
        assert pct_by_id[1] == pytest.approx(75.0, abs=0.01)
        assert pct_by_id[2] == pytest.approx(25.0, abs=0.01)

    @pytest.mark.asyncio
    async def test_top_chat_includes_topic_id(self, cache):
        now = time.time()
        await _insert_meta(cache, 100, 42, 5, 500, now)

        snap = await build_snapshot(cache)
        assert snap.top_chats[0].chat_id == 100
        assert snap.top_chats[0].topic_id == 42
        assert snap.top_chats[0].msg_count == 5


class TestHeatmap:

    @pytest.mark.asyncio
    async def test_heatmap_bucketing_by_last_accessed(self, cache):
        now = time.time()
        # hot: <7d
        await _insert_meta(cache, 1, 0, 10, 100, now - 3 * 86400)
        # warm: 7-30d
        await _insert_meta(cache, 2, 0, 10, 200, now - 15 * 86400)
        # cold: >30d
        await _insert_meta(cache, 3, 0, 10, 400, now - 60 * 86400)

        snap = await build_snapshot(cache, now=now)
        hm = snap.heatmap
        assert hm["hot"]["chat_count"] == 1
        assert hm["hot"]["size_bytes"] == 100
        assert hm["warm"]["chat_count"] == 1
        assert hm["warm"]["size_bytes"] == 200
        assert hm["cold"]["chat_count"] == 1
        assert hm["cold"]["size_bytes"] == 400

    @pytest.mark.asyncio
    async def test_heatmap_always_has_three_buckets(self, cache):
        # Пустой кэш — все три бакета с нулями (UI чарт не падает)
        snap = await build_snapshot(cache)
        assert set(snap.heatmap.keys()) == {"hot", "warm", "cold"}
        for data in snap.heatmap.values():
            assert data["chat_count"] == 0
            assert data["size_bytes"] == 0

    @pytest.mark.asyncio
    async def test_heatmap_boundary_is_hot(self, cache):
        now = time.time()
        # ровно 7 дней назад = hot (inclusive)
        await _insert_meta(cache, 1, 0, 1, 100, now - 7 * 86400)
        snap = await build_snapshot(cache, now=now)
        assert snap.heatmap["hot"]["chat_count"] == 1
        assert snap.heatmap["warm"]["chat_count"] == 0


class TestSerialization:

    @pytest.mark.asyncio
    async def test_snapshot_serializes_to_json(self, cache):
        now = time.time()
        await _insert_meta(cache, 1, 0, 5, 100, now)

        snap = await build_snapshot(cache, now=now)
        payload = snap.to_json()
        parsed = json.loads(payload)

        assert parsed["used_bytes"] == 100
        assert parsed["total_chats"] == 1
        assert parsed["top_chats"][0]["chat_id"] == 1
        assert len(parsed["heatmap"]) == 3
        assert "generated_at" in parsed

    @pytest.mark.asyncio
    async def test_publish_snapshot_writes_to_redis_with_ttl(self, cache, redis_client):
        snap = await build_snapshot(cache)
        await publish_snapshot(redis_client, snap)
        assert json.loads(await redis_client.get(REDIS_SNAPSHOT_KEY)) == json.loads(snap.to_json())
        assert 0 < await redis_client.ttl(REDIS_SNAPSHOT_KEY) <= REDIS_SNAPSHOT_TTL
        args = redis_client.only_command("SET")
        assert args[0] == REDIS_SNAPSHOT_KEY
        assert args[-2:] == ("EX", REDIS_SNAPSHOT_TTL)

    def test_redis_ttl_is_five_minutes(self):
        assert REDIS_SNAPSHOT_TTL == 300

    def test_redis_key_is_namespaced(self):
        assert REDIS_SNAPSHOT_KEY == "cache:stats:snapshot"


@pytest.mark.parametrize("pool_size", [0, 1])
async def test_dashboard_never_counts_provisional_cache_rows(tmp_path, pool_size):
    import asyncio
    c = MessageCache(db_path=str(tmp_path / "data.db"))
    c._read_pool_size = pool_size
    await c.initialize()
    read_started = asyncio.Event()
    async def read():
        read_started.set()
        return await build_snapshot(c)
    try:
        await _insert_meta(c, 7, 0, 2, 100, 1)
        async with c._write_transaction():
            await c._db.execute("UPDATE chat_meta SET msg_count=30, size_bytes=300 WHERE chat_id=7")
            task = asyncio.create_task(read())
            await read_started.wait()
            # Drain earlier statements from this SQLite connection. A concurrent
            # metrics read on the writer would already have seen the dirty rows.
            async with c._db.execute("SELECT 1") as cur:
                await cur.fetchone()
            await c._db.rollback()
        snap = await asyncio.wait_for(task, 3)
        assert (snap.total_messages, snap.used_bytes) == (2, 100)
        assert [(r.msg_count, r.size_bytes) for r in snap.top_chats] == [(2, 100)]
        assert sum(b["size_bytes"] for b in snap.heatmap.values()) == 100
    finally:
        await c.close()


async def test_chart_rows_and_totals_share_one_snapshot_while_another_connection_commits(tmp_path):
    import sqlite3

    cache = MessageCache(db_path=str(tmp_path / "snapshot.db"))
    cache._read_pool_size = 0
    await cache.initialize()
    try:
        await _insert_meta(cache, 7, 0, 2, 100, 1)
        started = False
        steps = 0
        committed = False
        errors = []

        def trace(sql):
            nonlocal started
            if "WITH largest AS" in sql:
                started = True

        def progress():
            nonlocal steps, committed
            if started and not committed and not errors:
                steps += 1
                if steps == 100:
                    try:
                        with sqlite3.connect(cache.db_path) as writer:
                            writer.execute("UPDATE chat_meta SET msg_count=30, size_bytes=300 WHERE chat_id=7")
                        committed = True
                    except Exception as exc:
                        errors.append(exc)
            return 0

        await cache._db.set_trace_callback(trace)
        await cache._db.set_progress_handler(progress, 1)
        try:
            before = await build_snapshot(cache)
        finally:
            await cache._db.set_progress_handler(None, 0)
            await cache._db.set_trace_callback(None)
        assert not errors
        assert committed
        after = await build_snapshot(cache)
        for snapshot, messages, size in [(before, 2, 100), (after, 30, 300)]:
            assert (snapshot.total_messages, snapshot.used_bytes) == (messages, size)
            assert [(r.msg_count, r.size_bytes, r.pct) for r in snapshot.top_chats] == [(messages, size, 100.0)]
            assert sum(b["size_bytes"] for b in snapshot.heatmap.values()) == size
    finally:
        await cache.close()
