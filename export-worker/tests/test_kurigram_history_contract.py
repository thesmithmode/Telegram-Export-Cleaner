"""Contracts against the pinned Kurigram history iterator implementation."""

from datetime import datetime, timezone
from types import SimpleNamespace

import pytest
from pyrogram import Client
from pyrogram.errors import FloodWait
from pyrogram.types import Message

import pyrogram.methods.messages.get_chat_history as history_method
from pyrogram_client import TelegramClient, _history_request_args, _history_retry_wait


def test_history_request_keeps_bounds_and_remaining_limit_after_resume():
    to_date = datetime(2025, 1, 31, 23, 59, 59, tzinfo=timezone.utc)
    assert _history_request_args(123, 5, 2, 10, 501, 501, to_date) == {
        "chat_id": 123, "limit": 3, "min_id": 11, "max_id": 500,
        "offset_date": datetime(2025, 2, 1, tzinfo=timezone.utc),
    }
    assert _history_request_args(123, 5, 2, 10, 501, 400, to_date)["max_id"] == 399
    assert _history_request_args(123, 0, 2, 0, 0, 0, None) == {
        "chat_id": 123, "limit": 0, "min_id": 0,
    }


def test_history_floodwait_retry_never_underestimates_server_delay():
    assert _history_retry_wait(FloodWait(value=30), 0, 2) == 30
    assert _history_retry_wait(FloodWait(value=1), 3, 2) == 16


@pytest.mark.asyncio
async def test_worker_history_ceiling_and_min_id_survive_kurigram_translation(monkeypatch):
    """The worker's exclusive offset maps to Kurigram's inclusive max_id."""
    captured = []

    rows = [
        Message(id=501, date=datetime(2025, 1, 31, tzinfo=timezone.utc)),
        Message(id=500, date=datetime(2025, 1, 31, 23, 59, 59, tzinfo=timezone.utc)),
        Message(id=11, date=datetime(2025, 1, 2, tzinfo=timezone.utc)),
        Message(id=10, date=datetime(2025, 1, 2, tzinfo=timezone.utc)),
        Message(id=500, date=datetime(2025, 2, 1, tzinfo=timezone.utc)),
    ]

    async def get_chunk(**kwargs):
        captured.append(kwargs)
        if len(captured) > 1:
            return []
        return [
            row for row in rows
            if row.id < kwargs["max_id"]
            and row.id > kwargs["min_id"]
            and row.date < kwargs["from_date"]
        ]

    monkeypatch.setattr(history_method, "get_chunk", get_chunk)

    worker = TelegramClient()
    worker.is_connected = True
    worker.client = Client("kurigram-contract", api_id=1, api_hash="contract")

    async def convert(message):
        from models import ExportedMessage

        return ExportedMessage(id=message.id, date=message.date.isoformat(), text="ok")

    worker._convert_message = convert
    to_date = datetime(2025, 1, 31, 23, 59, 59, tzinfo=timezone.utc)
    from_date = datetime(2025, 1, 1, tzinfo=timezone.utc)

    result = [
        message async for message in worker.get_chat_history(
            123,
            offset_id=501,  # gap_high + 1; include 500 and nothing newer
            min_id=10,
            from_date=from_date,
            to_date=to_date,
            require_complete=True,
        )
    ]

    assert [message.id for message in result] == [500, 11]
    assert len(captured) == 2  # one populated chunk and the exhaustion probe
    # Kurigram shifts inclusive API bounds by one before calling get_chunk.
    assert captured[0]["max_id"] == 501
    assert captured[0]["min_id"] == 10
    assert captured[0]["from_date"] == datetime(
        2025, 2, 1, tzinfo=timezone.utc
    )


@pytest.mark.asyncio
async def test_pinned_kurigram_iterator_forwards_both_id_bounds(monkeypatch):
    """Guard the pinned package contract: max_id does not erase min_id."""
    captured = []

    async def get_chunk(**kwargs):
        captured.append(kwargs)
        return []

    monkeypatch.setattr(history_method, "get_chunk", get_chunk)
    client = Client("kurigram-contract-direct", api_id=1, api_hash="contract")

    result = [
        message async for message in client.get_chat_history(
            123, max_id=500, min_id=10,
        )
    ]

    assert result == []
    assert captured[0]["max_id"] == 501
    assert captured[0]["min_id"] == 9


@pytest.mark.asyncio
async def test_worker_tightens_max_id_after_floodwait_resume(monkeypatch):
    captured = []
    message = Message(id=400, date=datetime(2025, 1, 15, tzinfo=timezone.utc))

    async def get_chunk(**kwargs):
        captured.append(kwargs)
        if len(captured) == 1:
            return [message]
        if len(captured) == 2:
            raise FloodWait(1)
        if len(captured) == 3:
            return [message]
        return []

    async def no_wait(*args, **kwargs):
        return None

    monkeypatch.setattr(history_method, "get_chunk", get_chunk)
    monkeypatch.setattr("pyrogram_client.cancellable_floodwait_sleep", no_wait)

    worker = TelegramClient()
    worker.is_connected = True
    worker.client = Client("kurigram-resume-contract", api_id=1, api_hash="contract")
    worker._convert_message = lambda *_: _resolved_export()

    result = [
        item async for item in worker.get_chat_history(
            123, offset_id=501, require_complete=True,
        )
    ]

    assert len(result) == 1
    # The first iterator saw an unfinalized row before FloodWait. The retry
    # replays that row from the original ceiling, then finishes the iterator.
    assert [call["max_id"] for call in captured] == [501, 501, 501, 501]


@pytest.mark.asyncio
async def test_normal_history_replays_unfinalized_window_after_floodwait(monkeypatch):
    captured = []
    rows = [
        Message(id=400, date=datetime(2025, 1, 15, tzinfo=timezone.utc)),
        Message(id=399, date=datetime(2025, 1, 14, tzinfo=timezone.utc)),
        Message(id=398, date=datetime(2025, 1, 13, tzinfo=timezone.utc)),
    ]

    async def get_chunk(**kwargs):
        captured.append(kwargs)
        if len(captured) == 1:
            return rows[:1]
        if len(captured) == 2:
            raise FloodWait(1)
        if len(captured) == 3:
            return rows[:kwargs["limit"]]
        return []

    async def no_wait(*args, **kwargs):
        return None

    monkeypatch.setattr(history_method, "get_chunk", get_chunk)
    monkeypatch.setattr("pyrogram_client.cancellable_floodwait_sleep", no_wait)
    worker = TelegramClient()
    worker.is_connected = True
    worker.client = Client("kurigram-limit-contract", api_id=1, api_hash="contract")

    async def convert(message):
        from models import ExportedMessage

        return ExportedMessage(id=message.id, date=message.date.isoformat(), text="ok")

    worker._convert_message = convert
    result = [
        message async for message in worker.get_chat_history(
            123, limit=2, offset_id=501, require_complete=True,
        )
    ]

    assert [message.id for message in result] == [400, 399]
    # Neither candidate in the interrupted first iterator was finalized, so
    # the retry keeps the full remaining limit and the original ceiling.
    assert [call["limit"] for call in captured] == [2, 2, 2]
    assert captured[-1]["max_id"] == 501


@pytest.mark.asyncio
async def test_topic_history_requests_only_remaining_limit_after_floodwait(monkeypatch):
    from unittest.mock import AsyncMock, MagicMock

    topic_messages = [
        Message(id=500, date=datetime(2025, 1, 15, tzinfo=timezone.utc)),
        Message(id=499, date=datetime(2025, 1, 14, tzinfo=timezone.utc)),
    ]

    def page(message):
        return SimpleNamespace(messages=[message], users=[], chats=[])

    async def no_wait(*args, **kwargs):
        return None

    monkeypatch.setattr("pyrogram_client.cancellable_floodwait_sleep", no_wait)
    worker = TelegramClient()
    worker.is_connected = True
    worker.client = MagicMock()
    worker.client.resolve_peer = AsyncMock(return_value=MagicMock())
    worker.client.invoke = AsyncMock(
        side_effect=[page(topic_messages[0]), FloodWait(1), page(topic_messages[1])]
    )

    async def parse(_client, raw, _users, _chats, *, replies):
        assert replies == 0
        return raw

    async def convert(message):
        from models import ExportedMessage

        return ExportedMessage(id=message.id, date=message.date.isoformat(), text="ok")

    monkeypatch.setattr("pyrogram_client.pyrogram_types.Message._parse", parse)
    worker._convert_message = convert
    result = [
        message async for message in worker._get_topic_history(
            chat_id=123, topic_id=42, limit=2,
        )
    ]

    assert [message.id for message in result] == [500, 499]
    requests = [call.args[0] for call in worker.client.invoke.await_args_list]
    assert [request.limit for request in requests] == [2, 1, 1]


@pytest.mark.asyncio
async def test_worker_offset_one_is_empty_instead_of_unbounded():
    worker = TelegramClient()
    worker.is_connected = True
    worker.client = Client("kurigram-empty-contract", api_id=1, api_hash="contract")
    worker.client.get_chat_history = pytest.fail

    result = [message async for message in worker.get_chat_history(123, offset_id=1)]

    assert result == []


async def _resolved_export():
    from models import ExportedMessage

    return ExportedMessage(id=400, date="2025-01-15", text="ok")
