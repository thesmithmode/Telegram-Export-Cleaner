from unittest.mock import AsyncMock, MagicMock

import pytest

from main import ExportWorker
from models import ExportRequest, ExportedMessage


def make_msg(msg_id: int) -> ExportedMessage:
    return ExportedMessage(id=msg_id, date="2025-01-01T12:00:00+00:00", text="partial")


def make_job() -> ExportRequest:
    return ExportRequest(task_id="incomplete_id_cache", user_id=42, user_chat_id=42,
                         chat_id=100, limit=0)


@pytest.mark.parametrize(
    ("failed_stage", "expected_id", "missing_ranges", "coverage_ranges", "unchecked_range"),
    [
        ("new", 201, [], [(1, 200)], (201, 201)),
        ("gap", 155, [(150, 159)], [(100, 100), (160, 200)], (150, 159)),
        ("old", 50, [], [(100, 200)], (1, 99)),
    ],
    ids=["new", "gap", "old"],
)
@pytest.mark.asyncio
async def test_id_cache_history_timeout_persists_batch_but_never_returns_partial_export(
    failed_stage, expected_id, missing_ranges, coverage_ranges, unchecked_range
):
    worker = ExportWorker()
    worker.control_redis = AsyncMock()
    worker.control_redis.get = AsyncMock(return_value=None)
    worker.telegram_client = MagicMock()
    worker.telegram_client.get_messages_count = AsyncMock(return_value=100)
    worker.message_cache = MagicMock()
    worker.message_cache.enabled = True
    worker.message_cache.get_cached_ranges = AsyncMock(return_value=[(100, 200)])
    worker.message_cache.get_coverage_ranges = AsyncMock(return_value=coverage_ranges)
    worker.message_cache.get_missing_ranges = AsyncMock(return_value=missing_ranges)
    worker.message_cache.count_messages = AsyncMock(return_value=2)
    worker.message_cache.store_messages = AsyncMock()
    worker.message_cache.mark_id_range_checked = AsyncMock()
    worker.message_cache.evict_if_needed = AsyncMock()

    async def iter_messages(*args, **kwargs):
        if False:
            yield

    worker.message_cache.iter_messages = MagicMock(side_effect=iter_messages)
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

    worker.message_cache.store_messages.assert_awaited_once()
    stored = worker.message_cache.store_messages.await_args.args[1]
    assert [message.id for message in stored] == [expected_id]
    assert all(
        call.args[1:3] != unchecked_range
        for call in worker.message_cache.mark_id_range_checked.await_args_list
    )
    assert history_calls
    assert all(call["require_complete"] is True for call in history_calls)
    worker.message_cache.iter_messages.assert_not_called()
