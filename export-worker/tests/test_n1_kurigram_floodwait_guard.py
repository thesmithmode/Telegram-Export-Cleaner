"""Regression tests for the pinned Kurigram FloodWait threshold behavior."""

from collections import OrderedDict
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from pyrogram.errors import FloodWait
from pyrogram.raw.functions import Ping
from pyrogram.session import Session

from pyrogram_client import (
    ExportCancelled,
    TelegramClient,
    _ACTIVE_CANCEL_CHECK,
    _iterate_with_cancel_check,
)


@pytest.mark.asyncio
async def test_kurigram_session_invoke_threshold_zero_surfaces_floodwait(monkeypatch):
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
    with pytest.raises(FloodWait):
        await worker.client.invoke(Ping(ping_id=1), retries=1, sleep_threshold=60)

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
async def test_shared_cooldown_wait_observes_export_cancellation():
    client = TelegramClient.__new__(TelegramClient)
    client.redis_client = None
    TelegramClient._global_flood_until = __import__("time").monotonic() + 60

    async def cancelled():
        return True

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
