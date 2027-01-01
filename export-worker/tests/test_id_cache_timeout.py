from unittest.mock import AsyncMock, MagicMock

import pytest

from main import ExportWorker
from message_cache import MessageCache
from models import ExportRequest, ExportedMessage
from .redis_fixture import redis_client


def make_msg(msg_id: int) -> ExportedMessage:
    return ExportedMessage(id=msg_id, date="2025-01-01T12:00:00+00:00", text="partial")


def make_job() -> ExportRequest:
    return ExportRequest(task_id="incomplete_id_cache", user_id=42, user_chat_id=42,
                         chat_id=100, limit=0)


class RecordingMessageCache(MessageCache):
    """Record calls while executing the real SQLite and Redis operations."""

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.stored_batches = []
        self.checked_ranges = []
        self.iter_calls = []

    async def store_messages(self, chat_id, messages, topic_id=0):
        self.stored_batches.append([message.id for message in messages])
        return await super().store_messages(chat_id, messages, topic_id=topic_id)

    async def mark_id_range_checked(self, chat_id, low_id, high_id, topic_id=0):
        self.checked_ranges.append((low_id, high_id))
        return await super().mark_id_range_checked(chat_id, low_id, high_id, topic_id=topic_id)

    def iter_messages(self, *args, **kwargs):
        self.iter_calls.append((args, kwargs))
        return super().iter_messages(*args, **kwargs)



@pytest.mark.parametrize(
    ("failed_stage", "expected_id", "missing_ranges", "coverage_ranges", "unchecked_range"),
    [
        ("new", 205, [], [(1, 200)], (201, 205)),
        ("gap", 155, [(150, 159)], [(100, 149), (160, 200)], (150, 159)),
        ("old", 50, [], [(100, 200)], (1, 99)),
    ],
    ids=["new", "gap", "old"],
)
@pytest.mark.asyncio
async def test_id_cache_history_timeout_persists_batch_but_never_returns_partial_export(
    failed_stage, expected_id, missing_ranges, coverage_ranges, unchecked_range, tmp_path, redis_client
):
    cache = RecordingMessageCache(db_path=str(tmp_path / "messages.db"))
    await cache.initialize()
    cache.redis_client = redis_client
    try:
        # Separate batches leave the coverage gap real, rather than marking the
        # entire interval between the two messages as checked.
        await cache.store_messages(100, [make_msg(100)])
        await cache.store_messages(100, [make_msg(200)])
        for low, high in coverage_ranges:
            await cache.mark_id_range_checked(100, low, high)
        assert await cache.get_missing_ranges(100, 100, 200) == missing_ranges
        cache.stored_batches.clear()
        cache.checked_ranges.clear()
        cache.iter_calls.clear()

        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.telegram_client = MagicMock()
        worker.telegram_client.get_messages_count = AsyncMock(return_value=100)
        worker.message_cache = cache
        worker.java_client = None

        history_calls = []

        async def history(**kwargs):
            history_calls.append(kwargs)
            offset_id, min_id = kwargs["offset_id"], kwargs["min_id"]
            is_target_stage = (
                (failed_stage == "new" and offset_id == 0 and min_id == 200)
                or (failed_stage == "gap" and offset_id == 160 and min_id == 149)
                or (failed_stage == "old" and offset_id == 100 and min_id == 0)
            )
            if is_target_stage:
                yield make_msg(expected_id)
                raise TimeoutError(f"{failed_stage} history timed out")

        worker.telegram_client.get_chat_history = history

        with pytest.raises(TimeoutError, match=f"{failed_stage} history timed out"):
            await worker._export_with_id_cache(make_job())

        assert cache.stored_batches == [[expected_id]]
        assert await cache.count_messages(100, expected_id, expected_id) == 1
        assert cache.checked_ranges == []
        remaining = {
            "new": [(201, 204)],
            "gap": [(150, 154), (156, 159)],
            "old": [(1, 49), (51, 99)],
        }
        assert await cache.get_missing_ranges(100, *unchecked_range) == remaining[failed_stage]
        assert history_calls
        assert all(call["require_complete"] is True for call in history_calls)
        assert not cache.iter_calls
    finally:
        await cache.close()
