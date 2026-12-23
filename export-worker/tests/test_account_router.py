import asyncio
import base64
import json
import struct
from contextlib import nullcontext
from unittest.mock import AsyncMock, MagicMock

import fakeredis.aioredis
import pytest
from pyrogram.errors import FloodWait
from pyrogram.storage import Storage

from account_router import AccountRouter, fallback_configured
from config import settings
from main import ExportWorker
from pyrogram_client import TelegramClient
from queue_consumer import QueueConsumer


@pytest.fixture
def router(monkeypatch):
    monkeypatch.setattr(fakeredis.aioredis.FakeReader, "at_eof", lambda _: False, raising=False)
    r = AccountRouter(fakeredis.aioredis.FakeRedis(server=fakeredis.FakeServer()), AsyncMock())
    r.enabled = True
    r.clients = [AsyncMock(account_index=i) for i in range(2)]
    return r


def session(user, app):
    raw = struct.pack(Storage.SESSION_STRING_FORMAT, 2, app, False, bytes([user]) * 256, user, False)
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


async def test_requires_distinct_session_and_peer_database(monkeypatch, tmp_path):
    monkeypatch.setattr(settings, "TELEGRAM_SESSION_STRING", session(1, 1))
    monkeypatch.setattr(settings, "TELEGRAM_FALLBACK_API_ID", "2")
    monkeypatch.setattr(settings, "TELEGRAM_FALLBACK_API_HASH", "test")
    for invalid in ("", "broken", session(1, 2), session(2, 3)):
        monkeypatch.setattr(settings, "TELEGRAM_FALLBACK_SESSION_STRING", invalid)
        assert not fallback_configured()
    monkeypatch.setattr(settings, "TELEGRAM_FALLBACK_SESSION_STRING", session(2, 2))
    assert fallback_configured()
    monkeypatch.setattr(settings, "CACHE_DB_PATH", str(tmp_path / "messages.db"))
    primary, fallback = TelegramClient(), TelegramClient(fallback=True)
    assert primary.client.storage._peer_cache_path != fallback.client.storage._peer_cache_path
    assert primary.client.api_id != fallback.client.api_id


async def test_deadlines_restart_concurrent_extension_and_recovery(router):
    assert await router.select() == (router.clients[0], 0)
    await asyncio.gather(router.pause(0, 120), router.pause(0, 5))
    assert await router.select() == (router.clients[1], 0)
    await router.pause(1, 20)
    first, second, wait = await router.status()
    assert first > 119000 and 19000 < second == wait <= 21000
    assert await router.redis.pttl("tg:maintenance_until") > 19000
    restarted = AccountRouter(router.redis, router.alert)
    restarted.enabled = True
    assert (await restarted.select())[0] is None
    assert restarted.clients == [None, None]
    restarted.clients = router.clients
    await restarted.redis.delete("tg:account:fallback:flood_until")
    assert await restarted.select() == (router.clients[1], 0)
    await restarted.redis.delete("tg:account:primary:flood_until")
    assert await restarted.select() == (router.clients[0], 0)
    await restarted.close()
    assert [c.args[0] for c in router.alert.await_args_list] == [
        "fallback", "maintenance", "fallback", "primary"]


async def test_legacy_wait_without_reserve_blocks_startup(router):
    router.enabled = False
    router.clients = [None, None]
    seconds, micros = await router.redis.time()
    await router.redis.set("tg:flood_until", seconds * 1000 + micros // 1000 + 60000, px=60000)
    assert (await router.select())[1] > 58000
    assert await router.redis.exists("tg:account:primary:flood_until")
    await router.close()


async def test_rpc_guard_never_repeats_blocked_request(router):
    client = TelegramClient()
    client.router = router
    client.client = AsyncMock()
    invoke = client.client.invoke
    invoke.side_effect = FloodWait(30)
    client._install_global_floodwait_guard()
    for _ in range(2):
        with pytest.raises(FloodWait):
            await client.client.invoke("query")
    invoke.assert_awaited_once_with("query", sleep_threshold=0)
    assert (await router.select())[0] is router.clients[1]
    await router.close()


@pytest.mark.parametrize("stage", ["verify", "history", "send", "cancel", "both"])
async def test_one_admission_one_delivery_or_one_notice(router, sample_export_request, stage):
    worker = ExportWorker()
    worker.router = router
    worker._setup_processing = AsyncMock(return_value=False)
    worker._handle_unexpected_error = AsyncMock()
    worker._send_completed_result = AsyncMock()
    worker._finalize_cancelled_job = AsyncMock()
    worker.is_cancelled = AsyncMock(return_value=stage == "cancel")
    worker._failure_notice_guard = MagicMock(return_value=nullcontext(True))
    worker._record_delivery_failure = AsyncMock(return_value=True)
    worker.java_client = AsyncMock()
    job = sample_export_request
    valid = (True, job, {}, None)
    worker._verify_and_normalize_chat = AsyncMock(return_value=valid)
    worker._run_cache_aware_export = AsyncMock(return_value=(1, []))
    if stage in ("verify", "cancel", "both"):
        worker._verify_and_normalize_chat.side_effect = [
            FloodWait(6), FloodWait(10) if stage == "both" else valid]
    elif stage == "history":
        worker._run_cache_aware_export.side_effect = [FloodWait(60), (1, [])]
    else:
        worker._send_completed_result.side_effect = FloodWait(10)
    await worker.process_job(job)
    worker._setup_processing.assert_awaited_once()
    assert worker._send_completed_result.await_count == int(stage not in ("cancel", "both"))
    assert worker._handle_unexpected_error.await_count == int(stage == "send")
    assert worker._finalize_cancelled_job.await_count == int(stage == "cancel")
    assert worker.java_client.send_response.await_count == int(stage == "both")
    if stage == "both":
        assert worker.java_client.send_response.await_args.args[0].error_code == "MAINTENANCE"
    if stage in ("verify", "history"):
        assert worker._reader is router.clients[1]
    await router.close()


async def test_schedule_deferred_exactly_once(router):
    q = QueueConsumer()
    q.redis_client = router.redis
    task = "scheduled"
    payload = json.dumps({"task_id": task})
    await router.redis.rpush(q.staging_subscription_name, payload)
    await router.redis.set("staging:meta:" + task, json.dumps({
        "queue": q.staging_subscription_name, "payload": payload}))
    await q.defer_subscription(task)
    with pytest.raises(RuntimeError):
        await q.defer_subscription(task)
    assert await router.redis.lrange(q.subscription_queue_name, 0, -1) == [payload.encode()]


@pytest.mark.parametrize("reserve", ["healthy", "invalid", "wait"])
async def test_warmup_single_connection_per_account(router, monkeypatch, reserve):
    primary, backup = router.clients
    router.clients = [None, None]
    for client in (primary, backup):
        client._install_global_floodwait_guard = MagicMock()
        client.client.is_connected = False
        client.connect.return_value = True
    if reserve == "invalid":
        backup.connect.return_value = False
    if reserve == "wait":
        backup.connect.side_effect = FloodWait(60)
    factory = MagicMock(side_effect=[primary, backup])
    monkeypatch.setattr("account_router.TelegramClient", factory)
    await asyncio.gather(router.prepare(), router.prepare())
    assert factory.call_count == 2
    assert (await router.select())[0] is primary
    await router.pause(0, 120)
    selected, wait = await router.select()
    if reserve == "healthy":
        assert selected is backup and not wait
    else:
        assert selected is None and wait > 59000
    await router.close()


async def test_ready_only_after_cooldown_without_reconnecting_blocked_account(router, monkeypatch):
    primary, reserve = router.clients
    router.clients = [None, reserve]
    await router.pause(0, 10)
    factory = MagicMock(return_value=primary)
    primary._install_global_floodwait_guard = MagicMock()
    monkeypatch.setattr("account_router.TelegramClient", factory)
    await router.prepare()
    factory.assert_not_called()
    assert (await router.select())[0] is reserve
    router.local[0] = 0
    await router.redis.delete("tg:account:primary:flood_until")
    assert (await router.select())[0] is primary
    factory.assert_called_once_with(fallback=False)
    await router.close()


async def test_managed_short_wait_surfaces_before_retry(router):
    reader = TelegramClient()
    reader.is_connected = True
    reader.router = router
    reader.client = AsyncMock()
    reader.client.get_chat.side_effect = FloodWait(2)
    with pytest.raises(FloodWait):
        await reader.verify_and_get_info("@example")
    reader.client.get_chat.assert_awaited_once()
    reader.client.get_chat_history_count.side_effect = FloodWait(2)
    with pytest.raises(FloodWait):
        await reader.get_messages_count(123)
    with pytest.raises(FloodWait):
        await reader._sleep_for_resolve_floodwait("test", 123, FloodWait(2), None)


async def test_localized_maintenance_notice():
    from java_client import JavaBotClient
    client = JavaBotClient()
    client._post_notice = AsyncMock(return_value=None)
    client._confirmed_message_id = MagicMock(return_value=1)
    try:
        await client.notify_user_failure(42, "test", "3662", "MAINTENANCE", language="ru")
        text = client._post_notice.await_args.args[1]["text"]
        assert "01:01:02" in text and "технические работы" in text
    finally:
        await client.aclose()


async def test_notice_does_not_expose_secret_or_suppress_recovery(monkeypatch):
    import httpx
    worker = ExportWorker()
    monkeypatch.setattr(settings, "ADMIN_TG_ID", 123)
    monkeypatch.setattr(settings, "TELEGRAM_BOT_TOKEN", "test")
    transport = AsyncMock()
    transport.post.return_value = MagicMock()
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: nullcontext(transport))
    await worker._alert_account_mode("maintenance", 60000, 70000)
    assert "МСК" in transport.post.await_args.kwargs["json"]["text"]
    transport.post.side_effect = TimeoutError()
    await worker._alert_account_mode("primary", 0, 0)


@pytest.mark.parametrize("managed", [True, False])
async def test_count_and_topic_lookups_preserve_managed_wait(router, managed):
    from datetime import datetime, timezone
    client = TelegramClient()
    client.router = router if managed else None
    client.client = AsyncMock()
    client.client.resolve_peer.side_effect = FloodWait(17)
    client.client.get_chat_history_count.side_effect = FloodWait(17)
    now = datetime.now(timezone.utc)
    for request in (client.get_topic_name(42, 1), client.get_topic_messages_count(42, 1),
                    client.get_date_range_count(42, now, now), client.get_chat_messages_count(42)):
        if managed:
            with pytest.raises(FloodWait):
                await request
        else:
            assert await request is None


async def test_numeric_fallback_and_dialog_wait_never_turn_into_a_negative_cache_entry(router):
    client = TelegramClient()
    client.router = router
    client.client = MagicMock()
    client.client.invoke = AsyncMock(side_effect=FloodWait(1))
    client.client.get_dialogs.side_effect = FloodWait(10)
    client.client.get_chat = AsyncMock(side_effect=FloodWait(20))
    client.redis_client = router.redis
    chat = -1000000000001
    await router.redis.set(f"canonical:{chat}", "example")
    with pytest.raises(FloodWait):
        await client._resolve_via_raw_channel(chat, None)
    with pytest.raises(FloodWait):
        await client._resolve_after_dialog_sync(chat, None)
    with pytest.raises(FloodWait):
        await client._resolve_via_canonical_mapping(chat)
    assert not await router.redis.keys("tg:numeric_miss:*")


@pytest.mark.parametrize("initialized", [False, True])
async def test_primary_startup_wait_closes_partial_transport_and_selects_reserve(
        router, monkeypatch, initialized):
    primary, reserve = router.clients
    primary._install_global_floodwait_guard = MagicMock()
    primary.client.is_connected = True
    primary.client.is_initialized = initialized
    primary.connect.side_effect = FloodWait(13)
    router.clients[0] = None
    monkeypatch.setattr("account_router.TelegramClient", MagicMock(return_value=primary))
    assert (await router.select())[0] is reserve
    assert primary.client.stop.await_count == int(initialized)
    assert primary.client.disconnect.await_count == int(not initialized)
    await router.close()


async def test_scheduled_maintenance_is_not_reported_as_failure(sample_export_request):
    worker = ExportWorker()
    worker.queue_consumer = AsyncMock()
    worker._cleanup_job = AsyncMock()
    worker._record_delivery_failure = AsyncMock()
    job = sample_export_request.model_copy(update={"source": "subscription"})
    assert await worker._maintenance(job, 30000)
    worker.queue_consumer.defer_subscription.assert_awaited_once_with(job.task_id)
    worker._cleanup_job.assert_awaited_once_with(job)
    worker._record_delivery_failure.assert_not_awaited()


async def test_healthy_and_paused_accounts_retain_independent_peer_hashes(tmp_path):
    from pyrogram_client import PersistentPeerStorageAdapter
    from pyrogram import utils
    channel = utils.get_channel_id(42)
    first = PersistentPeerStorageAdapter(AsyncMock(), "primary", str(tmp_path / "messages.db"))
    second = PersistentPeerStorageAdapter(AsyncMock(), "reserve", str(tmp_path / "messages.db"), fallback=True)
    for reader, access in ((first, 123), (second, 456)):
        await reader.open()
        reader._storage.get_peer_by_id.return_value = None
        reader._storage.get_peer_by_username.return_value = None
        await reader.update_peers([(channel, access, "channel", "example", None)])
    try:
        assert (await first.get_peer_by_id(channel)).access_hash == 123
        assert (await second.get_peer_by_username("example")).access_hash == 456
        await second.update_peers([(channel, 456, "channel", None, None)])
        with pytest.raises(KeyError):
            await second.get_peer_by_username("example")
        assert (await first.get_peer_by_username("example")).access_hash == 123
    finally:
        await first.close()
        await second.close()
