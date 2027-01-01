import pytest

from main import ExportWorker
from message_cache import MessageCache
from models import ExportRequest, ExportedMessage
from .redis_fixture import redis_client


def make_msg(msg_id: int) -> ExportedMessage:
    return ExportedMessage(id=msg_id, date="2025-01-01T12:00:00+00:00", text="partial")


class TimedOutHistory:
    def __init__(self, failed_stage, expected_id):
        self.failed_stage = failed_stage
        self.expected_id = expected_id
        self.calls = []

    async def get_messages_count(self, *args, **kwargs):
        return 100

    async def get_chat_history(self, **kwargs):
        self.calls.append(kwargs)
        target = {"new": (0, 200), "gap": (160, 149), "old": (100, 0)}
        if (kwargs["offset_id"], kwargs["min_id"]) == target[self.failed_stage]:
            yield make_msg(self.expected_id)
            raise TimeoutError(f"{self.failed_stage} history timed out")


@pytest.mark.parametrize(
    ("failed_stage", "expected_id", "coverage", "expected_coverage"),
    [
        ("new", 201, [(1, 200)], [[1, 201]]),
        ("gap", 155, [(100, 149), (160, 200)], [[100, 149], [155, 155], [160, 200]]),
        ("old", 50, [(100, 200)], [[50, 50], [100, 200]]),
    ],
    ids=["new", "gap", "old"],
)
@pytest.mark.asyncio
async def test_id_cache_history_timeout_persists_batch_but_never_returns_partial_export(
    tmp_path, redis_client, failed_stage, expected_id, coverage, expected_coverage
):
    cache = MessageCache(db_path=str(tmp_path / "cache.db"))
    await cache.initialize()
    try:
        await cache.store_messages(100, [make_msg(100)])
        await cache.store_messages(100, [make_msg(200)])
        for low, high in coverage:
            await cache.mark_id_range_checked(100, low, high)
        reader = TimedOutHistory(failed_stage, expected_id)
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.telegram_client = reader
        worker.message_cache = cache
        worker.java_client = None
        job = ExportRequest(task_id="incomplete_id_cache", user_id=42, user_chat_id=42,
                            chat_id=100, limit=0)

        with pytest.raises(TimeoutError, match=f"{failed_stage} history timed out"):
            await worker._export_with_id_cache(job)

        messages = [message async for message in cache.iter_messages(100, 0, 201)]
        assert {message.id for message in messages} == {100, 200, expected_id}
        assert await cache.get_coverage_ranges(100) == expected_coverage
        assert reader.calls
        assert all(call["require_complete"] is True for call in reader.calls)
    finally:
        await cache.close()
