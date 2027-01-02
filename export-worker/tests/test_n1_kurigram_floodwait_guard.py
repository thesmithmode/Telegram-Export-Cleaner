"""Regression tests for the pinned Kurigram FloodWait threshold behavior."""

from collections import OrderedDict
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from pyrogram.errors import FloodWait
from pyrogram.raw.functions import Ping
from pyrogram.raw.functions.messages import GetHistory
from pyrogram.session import Session

from export_timing import measure_export
from main import ExportWorker
from .redis_fixture import redis_client
from pyrogram_client import (
    ExportCancelled,
    TelegramClient,
    _ACTIVE_CANCEL_CHECK,
    _iterate_with_cancel_check,
    _flood_seconds,
)


def test_flood_seconds_uses_real_kurigram_error():
    assert _flood_seconds(FloodWait(value=30)) == 30


@pytest.mark.asyncio
async def test_kurigram_session_invoke_threshold_zero_surfaces_floodwait(monkeypatch, caplog):
    """Exercise the installed Kurigram Session.invoke without a network transport."""
    session = Session(
        client=SimpleNamespace(name="test"),
        dc_id=1,
        server_address="127.0.0.1",
        port=443,
        auth_key=bytes(256),
        test_mode=True,
    )
    session.is_started.set()
    session.send = AsyncMock(side_effect=FloodWait(value=30))
    worker = TelegramClient.__new__(TelegramClient)
    worker.client = SimpleNamespace(invoke=session.invoke)
    worker.redis_client = AsyncMock()
    worker.redis_client.get.return_value = None
    worker._invoke_wrapped = False
    monkeypatch.setattr(TelegramClient, "_global_flood_until", 0)
    worker._install_global_floodwait_guard()

    async def unexpected_sleep(_seconds):
        raise AssertionError("Session.invoke must not auto-sleep at threshold zero")

    monkeypatch.setattr("pyrogram.session.session.asyncio.sleep", unexpected_sleep)
    with caplog.at_level("INFO", logger="export_timing"):
        with measure_export(SimpleNamespace(task_id="guard", source="bot")), pytest.raises(FloodWait):
            await worker.client.invoke(Ping(ping_id=1), retries=1, sleep_threshold=60)
    assert "floodwait_count=1 floodwait_seconds=30" in caplog.text

    session.send.assert_awaited_once()
    worker.redis_client.eval.assert_awaited_once()
    assert worker.redis_client.eval.await_args.args[2] == "tg:flood_until"


@pytest.mark.asyncio
async def test_global_invoke_guard_forces_zero_threshold():
    client = TelegramClient.__new__(TelegramClient)
    client.client = AsyncMock()
    client.client.invoke.return_value = "ok"
    original_invoke = client.client.invoke
    client._invoke_wrapped = False
    client._wait_for_global_floodwait = AsyncMock()

    client._install_global_floodwait_guard()
    assert await client.client.invoke("query", sleep_threshold=60) == "ok"

    original_invoke.assert_awaited_once_with("query", sleep_threshold=0)


@pytest.mark.asyncio
async def test_shared_cooldown_wait_observes_export_cancellation(redis_client):
    client = TelegramClient()
    client.redis_client = redis_client
    worker = ExportWorker()
    worker.control_redis = redis_client
    await client._record_global_floodwait(60)
    await redis_client.set("cancel_export:guard", "1")

    async def cancelled():
        return await worker.is_cancelled("guard")

    try:
        with pytest.raises(ExportCancelled):
            await client._wait_for_global_floodwait(is_cancelled_fn=cancelled)
    finally:
        TelegramClient._global_flood_until = 0


@pytest.mark.asyncio
async def test_cancel_context_is_reset_before_yield_and_on_early_close():
    async def cancelled():
        return False

    observed_during_advance = []

    async def source():
        observed_during_advance.append(_ACTIVE_CANCEL_CHECK.get())
        yield "message"

    iterator = _iterate_with_cancel_check(source(), cancelled)
    assert await anext(iterator) == "message"
    assert observed_during_advance == [cancelled]
    assert _ACTIVE_CANCEL_CHECK.get() is None
    await iterator.aclose()
    assert _ACTIVE_CANCEL_CHECK.get() is None


@pytest.mark.asyncio
async def test_history_pages_are_paced_only_after_first_thirty(monkeypatch):
    client = TelegramClient.__new__(TelegramClient)
    call_times = []
    fake_clock = [0.0]

    async def send_page(*args, **kwargs):
        call_times.append(fake_clock[0])

    original_invoke = AsyncMock(side_effect=send_page)
    client.client = SimpleNamespace(invoke=original_invoke)
    client.redis_client = None
    client._invoke_wrapped = False
    client._wait_for_global_floodwait = AsyncMock()
    client._install_global_floodwait_guard()
    waits = []

    async def record_wait(seconds, **kwargs):
        waits.append(seconds)
        fake_clock[0] += seconds

    monkeypatch.setattr("pyrogram_client.cancellable_floodwait_sleep", record_wait)
    query = GetHistory(peer=None, offset_id=0, offset_date=0, add_offset=0,
                       limit=100, max_id=0, min_id=0, hash=0)

    async def pages():
        for _ in range(50):
            await client.client.invoke(query)
            yield None

    async for _ in _iterate_with_cancel_check(pages(), None):
        pass

    assert waits == [1.0] * 20
    assert call_times == [0.0] * 30 + list(range(1, 21))
    assert original_invoke.await_count == 50


@pytest.mark.asyncio
async def test_rich_page_retries_one_short_floodwait():
    client = TelegramClient.__new__(TelegramClient)
    client.client = AsyncMock()
    client._RICH_PAGE_CACHE_MAX = 8
    client._rich_page_text_cache = OrderedDict()
    client.client.invoke.side_effect = [
        FloodWait(value=5),
        SimpleNamespace(webpage=SimpleNamespace(cached_page=None)),
    ]
    message = SimpleNamespace(
        id=1, text=None, caption=None, web_page=SimpleNamespace(url="https://example.test")
    )

    assert await client._get_rich_page_text(message) is None
    assert client.client.invoke.await_count == 2
    assert all(
        call.kwargs["sleep_threshold"] == 0
        for call in client.client.invoke.await_args_list
    )


@pytest.mark.asyncio
async def test_rich_page_preserves_long_floodwait():
    client = TelegramClient.__new__(TelegramClient)
    client.client = AsyncMock()
    client._RICH_PAGE_CACHE_MAX = 8
    client._rich_page_text_cache = OrderedDict()
    client.client.invoke.side_effect = FloodWait(value=11)
    message = SimpleNamespace(
        id=1, text=None, caption=None, web_page=SimpleNamespace(url="https://example.test")
    )

    with pytest.raises(FloodWait):
        await client._get_rich_page_text(message)
    assert client.client.invoke.await_count == 1


@pytest.mark.asyncio
@pytest.mark.parametrize("error, calls", [
    (FloodWait(value=5), 2),
    (FloodWait(value=30), 1),
    (ExportCancelled(), 1),
])
async def test_chat_verification_does_not_hide_rate_limiting_or_cancellation(error, calls):
    worker = TelegramClient.__new__(TelegramClient)
    worker.is_connected = True
    worker.client = SimpleNamespace(get_chat=AsyncMock(side_effect=error))

    with pytest.raises(type(error)):
        await worker.verify_and_get_info("@fixture")
    assert worker.client.get_chat.await_count == calls
