"""Regression tests for day-level cache coverage vs partial message batches."""
import pytest
from message_cache import MessageCache
from models import ExportedMessage
from .redis_fixture import redis_client


def _msg(msg_id: int, iso_date: str) -> ExportedMessage:
    return ExportedMessage(
        id=msg_id, type="message", date=iso_date, text=f"message-{msg_id}"
    )


@pytest.mark.asyncio
async def test_disconnected_telegram_never_marks_date_coverage(tmp_path):
    from main import ExportWorker
    from models import ExportRequest
    from pyrogram_client import TelegramClient

    worker = ExportWorker()
    worker.telegram_client = TelegramClient()
    worker.message_cache = MessageCache(db_path=str(tmp_path / "disconnected.db"))
    await worker.message_cache.initialize()
    job = ExportRequest(task_id="disconnected", user_id=1, chat_id=789,
                        from_date="2025-01-01", to_date="2025-01-02")
    try:
        with pytest.raises(RuntimeError, match="Not connected to Telegram"):
            await worker._export_with_date_cache(job)
        assert await worker.message_cache.get_cached_date_ranges(789) == []
        assert await worker.message_cache.get_missing_date_ranges(789, "2025-01-01", "2025-01-02") == [
            ("2025-01-01", "2025-01-02")
        ]
    finally:
        await worker.message_cache.close()


@pytest.mark.asyncio
async def test_partial_day_batch_does_not_hide_wider_date_request(tmp_path):
    cache = MessageCache(db_path=str(tmp_path / "dates.db"))
    await cache.initialize()
    try:
        # Last-24h batches are saved as they arrive, but they prove only the
        # messages seen so far, not completeness of either calendar day.
        await cache.store_messages(123, [
            _msg(10, "2026-12-08T23:30:00+00:00"),
            _msg(11, "2026-12-09T00:15:00+00:00"),
        ])
        assert await cache.get_cached_date_ranges(123) == []
        assert await cache.get_missing_date_ranges(123, "2026-12-07", "2026-12-09") == [
            ("2026-12-07", "2026-12-09")
        ]
        # Only the caller that exhausted a complete full-day read may mark it.
        await cache.mark_date_range_checked(123, "2026-12-08", "2026-12-08")
        assert await cache.get_missing_date_ranges(123, "2026-12-07", "2026-12-09") == [
            ("2026-12-07", "2026-12-07"), ("2026-12-09", "2026-12-09")
        ]
    finally:
        await cache.close()


@pytest.mark.asyncio
async def test_legacy_inferred_date_coverage_invalidated_once_without_deleting_messages(tmp_path):
    db_path = str(tmp_path / "legacy-dates.db")
    cache = MessageCache(db_path=db_path)
    await cache.initialize()
    await cache.store_messages(456, [_msg(1, "2026-12-08T10:00:00+00:00")])
    # Simulate the legacy bug's persisted false-positive date coverage.
    await cache.mark_date_range_checked(456, "2026-12-08", "2026-12-08")
    # Old installations predate the semantics marker.
    await cache._db.execute(
        "DELETE FROM cache_metadata WHERE key='date_coverage_semantics_version'"
    )
    await cache._db.commit()
    await cache.close()

    migrated = MessageCache(db_path=db_path)
    await migrated.initialize()
    try:
        assert await migrated.get_messages(456, 1, 1)
        assert await migrated.get_cached_date_ranges(456) == []
        assert await migrated.get_missing_date_ranges(456, "2026-12-08", "2026-12-08") == [
            ("2026-12-08", "2026-12-08")
        ]
    finally:
        await migrated.close()

    reopened = MessageCache(db_path=db_path)
    await reopened.initialize()
    try:
        # Migration is one-shot and doesn't erase coverage written by new code.
        await reopened.mark_date_range_checked(456, "2026-12-08", "2026-12-08")
        await reopened.close()
        reopened = MessageCache(db_path=db_path)
        await reopened.initialize()
        assert await reopened.get_cached_date_ranges(456) == [["2026-12-08", "2026-12-08"]]
    finally:
        await reopened.close()


@pytest.mark.asyncio
async def test_cancelled_batch_is_durable_but_never_marks_date_covered(tmp_path, redis_client):
    from main import ExportWorker
    from models import ExportRequest

    cache = MessageCache(db_path=str(tmp_path / "cancelled.db"))
    await cache.initialize()
    worker = ExportWorker()
    worker.message_cache = cache
    worker.control_redis = redis_client
    worker._CACHE_BATCH_SIZE = 1
    job = ExportRequest(task_id="cancel-test", user_id=1, chat_id=789, user_chat_id=1)
    await redis_client.set(f"cancel_export:{job.task_id}", "1")

    async def partial_history():
        yield _msg(20, "2026-12-09T01:00:00+00:00")

    try:
        result = await worker._run_batch_loop(job, partial_history(), tracker=None)
        assert result is None
        assert ("GET", f"cancel_export:{job.task_id}") in redis_client.commands
        assert [msg.id for msg in await cache.get_messages(789, 20, 20)] == [20]
        assert await cache.get_cached_date_ranges(789) == []
        assert await cache.get_missing_date_ranges(789, "2026-12-09", "2026-12-09") == [
            ("2026-12-09", "2026-12-09")
        ]
    finally:
        await cache.close()


@pytest.fixture
async def date_worker(tmp_path):
    from types import SimpleNamespace
    from unittest.mock import AsyncMock
    from main import ExportWorker
    from pyrogram_client import TelegramClient

    worker = ExportWorker()
    worker.message_cache = MessageCache(db_path=str(tmp_path / "worker-dates.db"))
    await worker.message_cache.initialize()
    # Real history iteration and SQLite; no client/session construction or network.
    client = TelegramClient.__new__(TelegramClient)
    client.is_connected = True
    client.client = SimpleNamespace()
    client.get_messages_count = AsyncMock(return_value=4)
    worker.telegram_client = client
    try:
        yield worker
    finally:
        await worker.message_cache.close()


def _job(task_id, from_date, to_date, **kwargs):
    from models import ExportRequest

    return ExportRequest(
        task_id=task_id, user_id=1, chat_id=789,
        from_date=from_date, to_date=to_date, **kwargs,
    )


@pytest.mark.asyncio
async def test_last_24h_then_3d_fetches_the_previous_days_missing_morning(date_worker):
    from datetime import datetime
    from pyrogram.types import Message

    raw_calls = []
    dates = [
        (4, "2025-01-03T11:00:00"),
        (3, "2025-01-02T18:00:00"),
        (2, "2025-01-02T08:00:00"),  # Missed by 24h, expected in 3d.
        (1, "2025-01-01T11:00:00"),
    ]

    async def history(**kwargs):
        raw_calls.append(kwargs)
        for msg_id, iso_date in dates:
            yield Message(id=msg_id, date=datetime.fromisoformat(iso_date), text="message")

    date_worker.telegram_client.client.get_chat_history = history
    short_job = _job("24h", "2025-01-02T12:00:00", "2025-01-03T12:00:00", period_preset="24h")
    count, stream = await date_worker._export_with_date_cache(short_job)
    assert count == 2
    assert {msg.id async for msg in stream} == {3, 4}
    assert await date_worker.message_cache.get_cached_date_ranges(789) == []

    wide_job = _job("3d", "2025-01-01T00:00:00", "2025-01-03T12:00:00", period_preset="3d")
    count, stream = await date_worker._export_with_date_cache(wide_job)
    assert count == 4
    assert {msg.id async for msg in stream} == {1, 2, 3, 4}
    assert await date_worker.message_cache.get_cached_date_ranges(789) == [["2025-01-01", "2025-01-02"]]

    raw_calls.clear()
    count, stream = await date_worker._export_with_date_cache(wide_job)
    assert count == 4
    assert {msg.id async for msg in stream} == {1, 2, 3, 4}
    assert len(raw_calls) == 1  # Only the still-partial upper edge is fetched again.


@pytest.mark.asyncio
@pytest.mark.parametrize("interrupt", ["cancel", "rpc_error", "parse_error"])
async def test_proof_read_aborts_on_interrupt_but_keeps_saved_messages(date_worker, interrupt):
    from datetime import datetime
    from pyrogram.types import Message
    from pyrogram_client import ExportCancelled

    async def history(**kwargs):
        if interrupt == "cancel":
            # One finalized conversion batch, then one unprocessed record.
            # Cancellation preserves the former without converting the
            # latter and potentially making more RPCs on the user's behalf.
            for mid in range(102, 2, -1):
                yield Message(id=mid, date=datetime(2025, 1, 2, 12), text="completed batch")
        yield Message(id=2, date=datetime(2025, 1, 2, 12), text="first")
        if interrupt == "cancel":
            raise ExportCancelled("aborted history")
        if interrupt == "rpc_error":
            raise RuntimeError("RPC interrupted")
        # A non-placeholder without a timestamp cannot prove day coverage.
        yield Message(id=1, text="unexpectedly undated")

    date_worker.telegram_client.client.get_chat_history = history
    job = _job("aborted", "2025-01-02", "2025-01-02")
    expected = {"cancel": ExportCancelled, "rpc_error": RuntimeError, "parse_error": ValueError}
    with pytest.raises(expected[interrupt]):
        await date_worker._export_with_date_cache(job)

    assert await date_worker.message_cache.get_cached_date_ranges(789) == []
    saved = [m.id for m in await date_worker.message_cache.get_messages(789, 1, 102)]
    assert saved == (list(range(3, 103)) if interrupt == "cancel" else [2])


@pytest.mark.asyncio
async def test_open_utc_day_is_not_complete_and_expected_empty_message_is_not_a_failure(date_worker):
    from datetime import datetime, timedelta, timezone
    from pyrogram.types import Message

    today = datetime.now(timezone.utc).date()
    # An empty Telegram placeholder has no date and should not break exports.
    async def history(**kwargs):
        yield Message(id=1, empty=True)

    date_worker.telegram_client.client.get_chat_history = history
    yesterday = (today - timedelta(days=1)).isoformat()
    job = _job("open_day", yesterday, today.isoformat())
    count, stream = await date_worker._export_with_date_cache(job)
    assert count == 0
    assert [msg async for msg in stream] == []
    assert await date_worker.message_cache.get_cached_date_ranges(789) == [[yesterday, yesterday]]


@pytest.mark.asyncio
async def test_topic_date_range_pages_past_newer_messages(date_worker, monkeypatch):
    from datetime import datetime
    from types import SimpleNamespace
    from unittest.mock import AsyncMock
    from pyrogram.raw.types import InputPeerEmpty, MessageEmpty
    from pyrogram.types import Message

    client = date_worker.telegram_client.client
    client.resolve_peer = AsyncMock(return_value=InputPeerEmpty())
    newer = [Message(id=i, date=datetime(2025, 1, 3), text="newer") for i in range(102, 3, -1)]
    wanted = Message(id=2, date=datetime(2025, 1, 2), text="wanted")
    offsets = []

    async def invoke(query):
        offsets.append(query.offset_id)
        if query.offset_id == 0:
            return SimpleNamespace(messages=[*newer, MessageEmpty(id=3)])
        if query.offset_id == 3:
            return SimpleNamespace(messages=[wanted])
        assert query.offset_id == 2
        return SimpleNamespace(messages=[])

    async def parse(client, msg, users, chats, *, replies):
        assert replies == 0
        return msg

    client.invoke = invoke
    monkeypatch.setattr(Message, "_parse", parse)
    job = _job("topic_dates", "2025-01-02", "2025-01-02", topic_id=5)
    count, stream = await date_worker._export_with_date_cache(job)
    assert count == 1
    assert [msg.id async for msg in stream] == [2]
    assert offsets == [0, 3, 2]
    assert await date_worker.message_cache.get_cached_date_ranges(789, topic_id=5) == [
        ["2025-01-02", "2025-01-02"]
    ]


@pytest.mark.asyncio
async def test_topic_parse_failure_does_not_create_date_coverage(date_worker, monkeypatch):
    from types import SimpleNamespace
    from unittest.mock import AsyncMock
    from pyrogram.raw.types import InputPeerEmpty
    from pyrogram.types import Message

    client = date_worker.telegram_client.client
    client.resolve_peer = AsyncMock(return_value=InputPeerEmpty())
    client.invoke = AsyncMock(return_value=SimpleNamespace(messages=[object()]))
    monkeypatch.setattr(Message, "_parse", AsyncMock(side_effect=ValueError("broken raw message")))
    job = _job("topic_parse_failed", "2025-01-02", "2025-01-02", topic_id=5)
    with pytest.raises(ValueError, match="broken raw message"):
        await date_worker._export_with_date_cache(job)
    assert await date_worker.message_cache.get_cached_date_ranges(789, topic_id=5) == []
