import pytest
import pytest_asyncio

from .redis_fixture import redis_client
from java_client import JavaBotClient, ProgressTracker
from main import ExportWorker
from message_cache import MessageCache
from models import ExportRequest, ExportedMessage
from pyrogram_client import ExportCancelled


def make_job(chat_id=12345, topic_id=None, user_id=999, task_id="t1"):
    return ExportRequest(task_id=task_id, user_id=user_id, chat_id=chat_id, topic_id=topic_id)


def make_msg(msg_id):
    return ExportedMessage(id=msg_id, type="message", date="2025-01-01T00:00:00", text=f"m{msg_id}")


async def aiter(items):
    for item in items:
        yield item


@pytest_asyncio.fixture
async def worker(tmp_path, redis_client):
    worker = ExportWorker()
    worker.control_redis = redis_client
    worker.message_cache = MessageCache(db_path=str(tmp_path / "batch.db"))
    await worker.message_cache.initialize()
    try:
        yield worker
    finally:
        await worker.message_cache.close()


async def saved_ids(worker):
    return [msg.id for msg in await worker.message_cache.get_messages(12345, 0, 100)]


def cancel_checks(worker):
    return [command for command in worker.control_redis.commands if command == ("GET", "cancel_export:t1")]


@pytest.mark.asyncio
async def test_run_batch_loop_no_messages_returns_initial_count(worker):
    worker._CACHE_BATCH_SIZE = 3
    result = await worker._run_batch_loop(make_job(), aiter([]), tracker=None, initial_count=0)
    assert result == 0
    assert await saved_ids(worker) == []
    assert cancel_checks(worker) == []


@pytest.mark.asyncio
async def test_run_batch_loop_small_batch_flushed_at_end(worker):
    worker._CACHE_BATCH_SIZE = 100
    result = await worker._run_batch_loop(make_job(), aiter([make_msg(i) for i in range(5)]), tracker=None)
    assert result == 5
    assert await saved_ids(worker) == list(range(5))
    assert cancel_checks(worker) == []


@pytest.mark.asyncio
async def test_run_batch_loop_full_batch_triggers_intermediate_flush(worker):
    worker._CACHE_BATCH_SIZE = 3

    async def history():
        for i in range(7):
            assert await saved_ids(worker) == list(range((i // 3) * 3))
            assert len(cancel_checks(worker)) == i // 3
            yield make_msg(i)

    result = await worker._run_batch_loop(make_job(), history(), tracker=None)
    assert result == 7
    assert await saved_ids(worker) == list(range(7))
    assert len(cancel_checks(worker)) == 2


@pytest.mark.asyncio
async def test_run_batch_loop_cancel_during_flush_returns_none(worker):
    worker._CACHE_BATCH_SIZE = 2
    await worker.control_redis.set("cancel_export:t1", "1")
    result = await worker._run_batch_loop(make_job(), aiter([make_msg(i) for i in range(5)]), tracker=None)
    assert result is None
    assert await saved_ids(worker) == [0, 1]
    assert len(cancel_checks(worker)) == 1


@pytest.mark.asyncio
async def test_run_batch_loop_tracker_called_per_message(worker):
    worker._CACHE_BATCH_SIZE = 100
    client = JavaBotClient()
    tracker = ProgressTracker(client, 999, "t1")

    async def history():
        for i in range(3):
            yield make_msg(i)
            assert tracker._last_count == 11 + i

    try:
        result = await worker._run_batch_loop(make_job(), history(), tracker=tracker, initial_count=10)
    finally:
        await client.aclose()
    assert result == 13
    assert tracker._last_count == 13
    assert await saved_ids(worker) == [0, 1, 2]


@pytest.mark.asyncio
async def test_run_batch_loop_on_each_msg_callback_invoked(worker):
    worker._CACHE_BATCH_SIZE = 100
    seen_ids = []
    await worker._run_batch_loop(
        make_job(), aiter([make_msg(i) for i in range(4)]), tracker=None,
        on_each_msg=lambda message: seen_ids.append(message.id),
    )
    assert seen_ids == [0, 1, 2, 3]
    assert await saved_ids(worker) == [0, 1, 2, 3]


@pytest.mark.asyncio
async def test_run_batch_loop_export_cancelled_flushes_partial_and_raises(worker):
    worker._CACHE_BATCH_SIZE = 100

    async def cancelled_iter():
        yield make_msg(1)
        yield make_msg(2)
        raise ExportCancelled("user cancelled")

    with pytest.raises(ExportCancelled, match="user cancelled"):
        await worker._run_batch_loop(make_job(), cancelled_iter(), tracker=None)
    assert await saved_ids(worker) == [1, 2]
    assert cancel_checks(worker) == []
