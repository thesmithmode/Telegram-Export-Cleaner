"""Cold cache fetches must fail closed and keep successful rows durable."""
from datetime import datetime, timezone
from types import SimpleNamespace

import pytest

from main import ExportWorker
from message_cache import MessageCache
from models import ExportRequest, ExportedMessage


@pytest.mark.asyncio
async def test_cold_fetch_persists_partial_rows_and_retry_recovers_them(tmp_path):
    cache = MessageCache(db_path=str(tmp_path / "cold-cache.db"))
    await cache.initialize()
    worker = ExportWorker()
    worker.message_cache = cache
    worker.java_client = None
    worker.telegram_client = SimpleNamespace(get_messages_count=_count)
    calls = 0

    async def history(**kwargs):
        nonlocal calls
        calls += 1
        assert kwargs["require_complete"] is True
        assert kwargs["from_date"] == datetime(2025, 1, 1, 12, 30, tzinfo=timezone.utc)
        assert kwargs["to_date"] == datetime(2025, 1, 1, 13, 45, tzinfo=timezone.utc)
        yield ExportedMessage(id=2, date="2025-01-01T13:00:00", text="second")
        if calls == 1:
            # Conversion of the next message fails after ID 2 was already read.
            raise ValueError("could not convert message 1")
        yield ExportedMessage(id=1, date="2025-01-01T12:45:00", text="first")

    worker.telegram_client.get_chat_history = history
    job = ExportRequest(
        task_id="cold-retry", user_id=1, chat_id=789, user_chat_id=1,
        from_date="2025-01-01T12:30:00", to_date="2025-01-01T13:45:00",
    )
    worker._CACHE_BATCH_SIZE = 100

    try:
        with pytest.raises(ValueError, match="could not convert message 1"):
            await worker._run_cache_aware_export(job, None)

        # A failed cold read keeps successful rows, but never claims a complete range.
        assert [m.id for m in await cache.get_messages(789, 1, 2)] == [2]
        assert await cache.get_missing_ranges(789, 1, 2) == [(1, 1)]
        assert await cache.get_cached_date_ranges(789) == []

        count, stream = await worker._run_cache_aware_export(job, None)
        assert count == 2
        assert {m.id async for m in stream} == {1, 2}
        assert [m.id for m in await cache.get_messages(789, 1, 2)] == [1, 2]
        assert await cache.get_missing_ranges(789, 1, 2) == []
    finally:
        await cache.close()


async def _count(*args, **kwargs):
    return 2


@pytest.mark.asyncio
async def test_cold_id_fetch_does_not_skip_conversion_failure_or_mark_gap_checked(tmp_path):
    cache = MessageCache(db_path=str(tmp_path / "cold-id-cache.db"))
    await cache.initialize()
    worker = ExportWorker()
    worker.message_cache = cache
    worker.java_client = None
    worker.telegram_client = SimpleNamespace(get_messages_count=_count)
    calls = 0

    async def history(**kwargs):
        nonlocal calls
        calls += 1
        yield ExportedMessage(id=2, date="2025-01-01T13:00:00", text="second")
        if calls == 1:
            # Match TelegramClient's old best-effort behavior: it swallowed this
            # conversion error when require_complete was absent or false.
            try:
                raise ValueError("could not convert message 1")
            except ValueError:
                if not kwargs.get("require_complete", False):
                    return
                raise
        yield ExportedMessage(id=1, date="2025-01-01T12:45:00", text="first")

    worker.telegram_client.get_chat_history = history
    job = ExportRequest(task_id="cold-id-retry", user_id=1, chat_id=789, user_chat_id=1)
    worker._CACHE_BATCH_SIZE = 100

    try:
        with pytest.raises(ValueError, match="could not convert message 1"):
            await worker._run_cache_aware_export(job, None)

        assert [m.id for m in await cache.get_messages(789, 1, 2)] == [2]
        assert await cache.get_missing_ranges(789, 1, 2) == [(1, 1)]

        count, stream = await worker._run_cache_aware_export(job, None)
        assert count == 2
        assert {m.id async for m in stream} == {1, 2}
        assert [m.id for m in await cache.get_messages(789, 1, 2)] == [1, 2]
        assert await cache.get_missing_ranges(789, 1, 2) == []
    finally:
        await cache.close()
