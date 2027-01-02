import asyncio
import base64
import json
import struct
import time
from contextlib import nullcontext
from unittest.mock import AsyncMock, MagicMock

import pytest
import pytest_asyncio
import redis.asyncio as redis
from pyrogram.errors import AuthKeyUnregistered, FloodWait
from pyrogram.storage import Storage

from account_router import AccountRouter, fallback_configured
from config import settings
from main import ExportWorker
from pyrogram_client import InvalidTelegramSession, TelegramClient
from queue_consumer import QueueConsumer
from .redis_fixture import redis_client


@pytest_asyncio.fixture
async def router(redis_client):
    client = redis.Redis(unix_socket_path=str(redis_client.socket_path))
    r = AccountRouter(client, AsyncMock())
    r.enabled = True
    r.clients = [AsyncMock(account_index=i) for i in range(2)]
    try:
        yield r
    finally:
        await r.close()
        await client.aclose()


def session(user, app):
    raw = struct.pack(Storage.SESSION_STRING_FORMAT, 2, app, False, bytes([user]) * 256, user, False)
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


@pytest_asyncio.fixture
async def real_router(redis_client, monkeypatch, tmp_path):
    monkeypatch.setattr(settings, "TELEGRAM_SESSION_STRING", session(1, 1))
    monkeypatch.setattr(settings, "TELEGRAM_FALLBACK_SESSION_STRING", session(2, 2))
    monkeypatch.setattr(settings, "TELEGRAM_FALLBACK_API_ID", "2")
    monkeypatch.setattr(settings, "TELEGRAM_FALLBACK_API_HASH", "test")
    monkeypatch.setattr(settings, "ADMIN_TG_ID", None)
    monkeypatch.setattr(settings, "CACHE_DB_PATH", str(tmp_path / "messages.db"))
    client = redis.Redis(unix_socket_path=str(redis_client.socket_path))
    worker = ExportWorker()
    router = AccountRouter(client, worker._alert_account_mode)
    router.clients = [TelegramClient(), TelegramClient(fallback=True)]
    try:
        yield router
    finally:
        await router.close()
        await client.aclose()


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
    assert first > 119000 and 20000 < second == wait <= 22000
    assert not await router.redis.exists("tg:maintenance_until")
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
    assert [c.args[0] for c in router.alert.await_args_list] == ["fallback", "primary"]


async def test_legacy_wait_without_reserve_blocks_startup(real_router):
    router = real_router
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
            FloodWait(6), FloodWait(10), valid] if stage == "both" else [FloodWait(6), valid]
    elif stage == "history":
        worker._run_cache_aware_export.side_effect = [FloodWait(60), (1, [])]
    else:
        worker._send_completed_result.side_effect = FloodWait(10)
    await worker.process_job(job)
    worker._setup_processing.assert_awaited_once()
    assert worker._send_completed_result.await_count == int(stage != "cancel")
    assert worker._handle_unexpected_error.await_count == int(stage == "send")
    assert worker._finalize_cancelled_job.await_count == int(stage == "cancel")
    assert worker.java_client.send_response.await_count == 0
    if stage in ("verify", "history"):
        assert worker._reader is router.clients[1]
    await router.close()


async def test_schedule_deferred_exactly_once(real_router):
    router = real_router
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
        backup.connect.side_effect = InvalidTelegramSession("revoked")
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


async def test_check_uses_local_deadline_when_redis_key_is_missing(real_router):
    router = real_router
    router.local[0] = time.monotonic() + 4.2
    await router.redis.delete("tg:account:primary:flood_until")
    with pytest.raises(FloodWait) as error:
        await router.check(0)
    assert error.value.value >= 4


async def test_expired_maintenance_mode_does_not_turn_a_new_short_wait_into_an_outage(real_router):
    router = real_router
    # The mode key outlives both deadlines if the worker was stopped.
    router.enabled = False
    await router.redis.set("tg:account:mode", "maintenance")
    await router.pause(0, 2)
    assert not await router.redis.exists("tg:maintenance_until")
    assert await router.redis.get("tg:account:mode") == b"primary"
    await router.close()


async def test_revocation_during_guarded_fallback_start_is_not_a_network_backoff(router, monkeypatch):
    client = TelegramClient()
    client.account_index = 1
    client.client = AsyncMock()
    client.client.is_connected = False
    client.client.invoke.side_effect = AuthKeyUnregistered("test")

    async def verify_identity():
        return await client.client.invoke("me")

    client.client.get_me = verify_identity
    router.clients[1] = None
    monkeypatch.setattr("account_router.TelegramClient", MagicMock(return_value=client))
    await router.prepare()
    assert not router.enabled and router.fallback_invalid
    assert router.retry_at == 0 and router.clients[1] is None
    assert not client.is_connected
    router.alert.assert_awaited_once_with("fallback_invalid", 0, 0)
    await router.close()


async def test_shorter_wait_switches_to_the_first_available_reader_before_resuming(
        router, sample_export_request, monkeypatch):
    worker = ExportWorker()
    worker.router = router
    primary, backup = router.clients
    worker._job.reader = primary
    worker.is_cancelled = AsyncMock(return_value=False)
    worker._verify_and_normalize_chat = AsyncMock(return_value=(True, sample_export_request, {}, None))
    await router.pause(1, 3)
    calls = 0

    async def initial(**kwargs):
        nonlocal calls
        calls += 1
        assert calls == 1, "primary must not be used while still blocked"
        yield MagicMock(id=15)
        raise FloodWait(120)

    async def continued(**kwargs):
        assert kwargs["offset_id"] == 15 and kwargs["limit"] == 1
        yield MagicMock(id=14)

    async def expire_reserve(delay, **kwargs):
        assert 3 <= delay <= 4
        router.local[1] = 0
        await router.redis.delete("tg:account:fallback:flood_until")

    monkeypatch.setattr("main.cancellable_floodwait_sleep", expire_reserve)
    primary.get_chat_history = initial
    backup.get_chat_history = continued
    rows = worker._read_history(sample_export_request, chat_id=sample_export_request.chat_id, limit=2)
    assert [row.id async for row in rows] == [15, 14]
    worker._verify_and_normalize_chat.assert_awaited_once()
    await router.close()


async def test_invalidate_connected_fallback_closes_disables_and_alerts(router):
    backup = router.clients[1]
    router.status = AsyncMock(return_value=(0, 0, 0))
    await router.invalidate(1)
    assert router.clients[1] is None
    assert router.enabled is False
    backup.disconnect.assert_awaited_once()
    router.alert.assert_awaited()


async def test_invalid_fallback_does_not_report_primary_recovery_before_cooldown(router):
    await router.status()
    await router.pause(0, 5)
    await asyncio.sleep(0)
    await router.invalidate(1)
    await asyncio.sleep(0)
    assert [call.args[0] for call in router.alert.await_args_list] == [
        "fallback", "fallback_invalid"
    ]
    assert await router.redis.get("tg:account:mode") == b"fallback"

    router.local[0] = 0
    await router.redis.delete("tg:account:primary:flood_until")
    await router.status()
    await router.close()
    assert [call.args[0] for call in router.alert.await_args_list] == [
        "fallback", "fallback_invalid", "primary"
    ]


async def test_close_continues_after_one_client_disconnect_fails(router):
    first, second = router.clients
    first.disconnect.side_effect = RuntimeError("dead socket")
    await router.close()
    first.disconnect.assert_awaited_once()
    second.disconnect.assert_awaited_once()


async def test_short_floodwait_resumes_without_global_maintenance(router, sample_export_request, monkeypatch):
    router.enabled = False
    router.clients[1] = None
    worker = ExportWorker()
    worker.router = router
    worker._job.reader = router.clients[0]
    worker.is_cancelled = AsyncMock(return_value=False)
    async def expire_primary(*args, **kwargs):
        router.local[0] = 0
        await router.redis.delete("tg:account:primary:flood_until")

    monkeypatch.setattr("main.cancellable_floodwait_sleep", AsyncMock(side_effect=expire_primary))
    calls = 0

    async def history(**params):
        nonlocal calls
        calls += 1
        if calls == 1:
            yield MagicMock(id=15)
            raise FloodWait(3)
        assert params["offset_id"] == 15
        yield MagicMock(id=12)

    router.clients[0].get_chat_history = history
    rows = worker._read_history(sample_export_request, chat_id=sample_export_request.chat_id,
                                limit=0, offset_id=20)
    assert [row.id async for row in rows] == [15, 12]
    assert calls == 2
    sleep = __import__("main").cancellable_floodwait_sleep
    sleep.assert_awaited_once()
    assert 3.9 <= sleep.await_args.args[0] <= 4
    assert callable(sleep.await_args.kwargs["is_cancelled_fn"])
    assert not await router.redis.exists("tg:maintenance_until")
    assert [call.args[0] for call in worker.router.alert.await_args_list] == []
    await router.close()


async def test_short_floodwait_wait_is_cancelled_with_export(router, sample_export_request):
    from pyrogram_client import ExportCancelled

    router.enabled = False
    router.clients[1] = None
    worker = ExportWorker()
    worker.router = router
    worker._job.reader = router.clients[0]
    worker.is_cancelled = AsyncMock(side_effect=[False, True])

    async def history(**_params):
        raise FloodWait(5)
        yield  # Make this an async generator.

    router.clients[0].get_chat_history = history
    rows = worker._read_history(sample_export_request, chat_id=sample_export_request.chat_id, limit=0)
    with pytest.raises(ExportCancelled):
        await anext(rows)
    assert worker.is_cancelled.await_count == 2
    assert not await router.redis.exists("tg:maintenance_until")
    await router.close()


@pytest.mark.parametrize("seconds,expected_wait,maintenance", [
    (3, 4, False), (30, 31, False), (31, 32, True),
])
async def test_lua_floodwait_boundary_includes_router_extra_second(
        router, seconds, expected_wait, maintenance):
    router.enabled = False
    router.clients = [None, None]
    await router.pause(0, seconds)
    _, _, wait = await router.status()
    assert expected_wait * 1000 - 250 <= wait <= expected_wait * 1000 + 250
    assert bool(await router.redis.exists("tg:maintenance_until")) is maintenance
    await router.close()
    maintenance_alerts = [call for call in router.alert.await_args_list
                          if call.args[0] == "maintenance"]
    assert bool(maintenance_alerts) is maintenance


async def test_lua_uses_earliest_account_and_keeps_existing_maintenance_until_expiry(real_router):
    router = real_router
    await router.pause(0, 120)
    await router.pause(1, 3)
    primary, fallback, wait = await router.status()
    assert primary > 120000 and 3000 < fallback == wait <= 5000
    assert not await router.redis.exists("tg:maintenance_until")
    selected, wait = await router.select()
    assert selected is None and wait <= 5000

    router.local = [0.0, 0.0]
    seconds, micros = await router.redis.time()
    now_ms = seconds * 1000 + micros // 1000
    await router.redis.set("tg:account:primary:flood_until", now_ms + 32000, px=32000)
    await router.redis.set("tg:account:fallback:flood_until", now_ms + 32000, px=32000)
    await router.redis.set("tg:maintenance_until", now_ms + 32000, px=32000)
    await router.redis.set("tg:account:mode", "maintenance")
    _, _, wait = await router.status()
    assert 31000 < wait <= 32000
    assert await router.redis.pttl("tg:maintenance_until") > 31000

    await router.redis.delete("tg:account:primary:flood_until", "tg:account:fallback:flood_until")
    assert (await router.status())[2] == 0
    assert not await router.redis.exists("tg:maintenance_until")
    assert await router.redis.get("tg:account:mode") == b"primary"
    await router.close()


async def test_invalid_fallback_retries_export_with_healthy_primary(router, sample_export_request):
    worker = ExportWorker()
    worker.router = router
    worker._setup_processing = AsyncMock(return_value=False)
    worker._verify_and_normalize_chat = AsyncMock(side_effect=[
        InvalidTelegramSession("revoked"),
        (True, sample_export_request, {}, None),
    ])
    worker._run_cache_aware_export = AsyncMock(return_value=(1, []))
    worker._send_completed_result = AsyncMock()
    router.status = AsyncMock(return_value=(0, 0, 0))
    primary, reserve = router.clients
    router.select = AsyncMock(side_effect=[(reserve, 0), (primary, 0)])

    assert await worker.process_job(sample_export_request)
    assert router.fallback_invalid is True
    assert router.enabled is False
    reserve.disconnect.assert_awaited_once()
    primary.disconnect.assert_not_awaited()
    assert worker._verify_and_normalize_chat.await_count == 2
    worker._send_completed_result.assert_awaited_once()
    router.alert.assert_awaited_with("fallback_invalid", 0, 0)


async def test_revoked_fallback_is_never_selected_after_primary_wait(router):
    primary, reserve = router.clients
    router.status = AsyncMock(return_value=(60000, 0, 60000))
    await router.invalidate(1)

    selected, wait = await AccountRouter.select(router)
    assert selected is None and wait == 60000
    reserve.disconnect.assert_awaited_once()
    assert router.clients == [primary, None]


async def test_concurrent_fallback_invalidation_sends_one_invalid_session_alert(router):
    reserve = router.clients[1]
    router.status = AsyncMock(return_value=(0, 0, 0))

    await asyncio.gather(router.invalidate(1), router.invalidate(1))

    assert router.fallback_invalid is True
    assert router.clients[1] is None
    reserve.disconnect.assert_awaited_once()
    invalid_alerts = [call for call in router.alert.await_args_list
                      if call.args[0] == "fallback_invalid"]
    assert len(invalid_alerts) == 1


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
    from pyrogram import Client, utils
    channel = utils.get_channel_id(42)
    primary_session, reserve_session = session(1, 1), session(2, 2)
    first = PersistentPeerStorageAdapter(
        Client("primary", session_string=primary_session, api_id=1, api_hash="test").storage,
        primary_session, str(tmp_path / "messages.db"))
    second = PersistentPeerStorageAdapter(
        Client("reserve", session_string=reserve_session, api_id=2, api_hash="test").storage,
        reserve_session, str(tmp_path / "messages.db"), fallback=True)
    for reader, access in ((first, 123), (second, 456)):
        await reader.open()
        await reader.update_peers([(channel, access, "channel", None)])
        await reader.update_usernames([(channel, ["example"])])
        await reader.close()
        await reader.open()
    try:
        assert (await first.get_peer_by_id(channel)).access_hash == 123
        assert (await second.get_peer_by_username("example")).access_hash == 456
        await second.update_usernames([(channel, [])])
        with pytest.raises(KeyError):
            await second.get_peer_by_username("example")
        assert (await first.get_peer_by_username("example")).access_hash == 123
    finally:
        await first.close()
        await second.close()


async def test_reserve_timeout_recovers_without_restart(router, monkeypatch):
    primary, backup = router.clients
    router.clients[1] = None
    backup._install_global_floodwait_guard = MagicMock()
    backup.client.is_connected = False
    backup.connect.side_effect = [TimeoutError(), True]
    monkeypatch.setattr("account_router.TelegramClient", MagicMock(return_value=backup))
    await router.prepare()
    assert (await router.select())[0] is primary
    await router.pause(0, 120)
    assert 0 < (await router.select())[1] <= 5000
    backup.connect.assert_awaited_once()
    router.retry_at = 0
    await asyncio.gather(router.prepare(), router.prepare())
    assert (await router.select())[0] is backup
    assert backup.connect.await_count == 2
    assert not await router.redis.exists("tg:maintenance_until")
    await router.close()


@pytest.mark.parametrize("limit", [0, 4])
async def test_history_keeps_cursor_when_reader_changes(router, sample_export_request, limit):
    worker = ExportWorker()
    worker.router = router
    primary, reserve = router.clients
    worker._job.reader = primary
    job = sample_export_request
    worker._verify_and_normalize_chat = AsyncMock(return_value=(True, job, {}, None))

    async def initial(**kwargs):
        yield MagicMock(id=12)
        yield MagicMock(id=9)
        raise FloodWait(60)

    async def continued(**kwargs):
        assert kwargs["offset_id"] == 9
        assert kwargs["limit"] == (2 if limit else 0)
        assert kwargs["min_id"] == 3 and kwargs["topic_id"] == 2
        for mid in (9, 8, 5):
            yield MagicMock(id=mid)

    primary.get_chat_history = initial
    reserve.get_chat_history = continued
    rows = worker._read_history(job, chat_id=job.chat_id, limit=limit, offset_id=14, min_id=3, topic_id=2)
    assert [m.id async for m in rows] == [12, 9, 8, 5]
    worker._verify_and_normalize_chat.assert_awaited_once_with(job)
    await router.close()


async def test_background_retry_respects_backoff_and_primary_preference(router, monkeypatch):
    primary, backup = router.clients
    router.clients[1] = None
    backup._install_global_floodwait_guard = MagicMock()
    backup.client.is_connected = False
    backup.connect.side_effect = [False, TimeoutError(), True]
    monkeypatch.setattr("account_router.TelegramClient", MagicMock(return_value=backup))
    await router.prepare()
    router.rewarm()
    assert router.reconnecting is None
    for expected in (20, 5):
        router.retry_at = 0.001
        router.rewarm()
        router.rewarm()
        await router.reconnecting
        assert router.retry_delay == expected
        assert (await router.select())[0] is primary
    assert backup.connect.await_count == 3
    assert router.clients[1] is backup
    await router.close()


@pytest.mark.parametrize("stage", ["blocked", "cancel", "denied", "changed"])
async def test_partial_history_never_delivered_after_failed_switch(router, sample_export_request, stage):
    worker = ExportWorker()
    worker.router = router
    worker._setup_processing = AsyncMock(return_value=False)
    worker._maintenance = AsyncMock(return_value=True)
    worker._finalize_cancelled_job = AsyncMock()
    worker._handle_unexpected_error = AsyncMock()
    worker._send_completed_result = AsyncMock()
    worker.is_cancelled = AsyncMock(return_value=stage == "cancel")
    job = sample_export_request
    valid = (True, job, {}, None)
    changed = job.model_copy(update={"chat_id": -1001111111111})
    worker._verify_and_normalize_chat = AsyncMock(side_effect=[
        valid, (stage != "denied", changed if stage == "changed" else job, {}, None)])

    async def partial(**params):
        yield MagicMock(id=10)
        raise FloodWait(60 if stage == "blocked" else 20)

    async def fetch(job, topic):
        rows = worker._read_history(job, chat_id=job.chat_id, limit=0, offset_id=0)
        return 1, [msg async for msg in rows]

    router.clients[0].get_chat_history = partial
    router.clients[1].get_chat_history = partial
    worker._run_cache_aware_export = fetch
    assert await worker.process_job(job)
    worker._send_completed_result.assert_not_awaited()
    assert worker._maintenance.await_count == int(stage == "blocked")
    assert worker._finalize_cancelled_job.await_count == int(stage == "cancel")
    assert worker._handle_unexpected_error.await_count == int(stage == "changed")
    await router.close()


async def test_spooled_export_after_flood_keeps_first_batch_and_does_not_repeat_count(
        router, sample_export_request, tmp_path, monkeypatch):
    from models import ExportedMessage
    monkeypatch.setattr(settings, "EXPORT_TEMP_DIR", str(tmp_path))
    worker = ExportWorker()
    worker.router = router
    primary, backup = router.clients
    job = sample_export_request.model_copy(update={"limit": 3})
    worker._job.reader = primary
    worker._create_tracker = AsyncMock(return_value=None)
    worker.heartbeat = AsyncMock()
    worker._verify_and_normalize_chat = AsyncMock(return_value=(True, job, {}, None))
    primary.get_messages_count.return_value = 3
    rows = [ExportedMessage(id=i, date="2025-05-01T00:00:00", text=str(i)) for i in (10, 7, 5)]

    async def initial(**params):
        yield rows[0]
        yield rows[1]
        raise FloodWait(30)

    async def rest(**params):
        assert params["offset_id"] == 7 and params["limit"] == 1
        assert params["from_date"] and params["to_date"]
        yield rows[2]

    primary.get_chat_history = initial
    backup.get_chat_history = rest
    count, iterator = await worker._fetch_all_messages(job)
    assert count == 3
    assert [row async for row in iterator] == rows
    assert not iterator.path.exists()
    primary.get_messages_count.assert_awaited_once()
    backup.get_messages_count.assert_not_called()
    await router.close()


@pytest.fixture
def revoked_reserve(router):
    reserve = TelegramClient()
    reserve.account_index = 1
    reserve.router = router
    reserve.client = AsyncMock()
    reserve.is_connected = reserve.client.is_connected = True
    reserve.client.invoke.side_effect = AuthKeyUnregistered("test")
    reserve._install_global_floodwait_guard()
    reserve.client.get_chat_history_count = reserve.client.invoke
    router.clients[1] = reserve
    router.status = AsyncMock(return_value=(0, 0, 0))
    return reserve


@pytest.mark.parametrize("stage", ["count", "numeric_lookup", "history"])
async def test_guarded_revocation_restarts_read_only(router, revoked_reserve, sample_export_request, stage):
    worker = ExportWorker()
    worker.router = router
    primary = router.clients[0]
    router.select = AsyncMock(side_effect=[(revoked_reserve, 0), (primary, 0)])
    worker._setup_processing = AsyncMock(return_value=False)
    primary.verify_and_get_info.return_value = (True, {}, None)
    if stage == "numeric_lookup":
        revoked_reserve.client.get_chat = AsyncMock(side_effect=ValueError("Peer id invalid"))
        revoked_reserve._reserve_dialog_sync = lambda: False
    else:
        revoked_reserve.verify_and_get_info = AsyncMock(return_value=(True, {}, None))

    if stage == "history":
        revoked_reserve.client.get_chat_history_count = AsyncMock(return_value=1)

        async def history(*args, **kwargs):
            yield await revoked_reserve.client.invoke("history")

        revoked_reserve.client.get_chat_history = history

    async def read(job, topic):
        await worker._reader.get_messages_count(job.chat_id)
        if stage == "history" and worker._reader is revoked_reserve:
            async for _ in worker._reader.get_chat_history(job.chat_id):
                pytest.fail("Revoked history must not produce messages")
        return 1, []

    worker._run_cache_aware_export = read
    worker._send_completed_result = AsyncMock()
    assert await worker.process_job(sample_export_request)
    primary.get_messages_count.assert_awaited_once()
    primary.verify_and_get_info.assert_awaited_once()
    if stage == "numeric_lookup":
        revoked_reserve.client.get_chat.assert_awaited_once()
    worker._setup_processing.assert_awaited_once()
    worker._send_completed_result.assert_awaited_once()
    assert router.clients == [primary, None] and not router.enabled
    revoked_reserve.client.stop.assert_awaited_once()
    router.alert.assert_awaited_once_with("fallback_invalid", 0, 0)
    assert not worker.session_invalid


async def test_guarded_boundary_probe_revocation_keeps_completed_export(router, revoked_reserve, sample_export_request):
    worker = ExportWorker()
    worker.router = router
    worker._job.reader = revoked_reserve
    job = sample_export_request.model_copy(update={"limit": 0, "source": "bot"})
    assert await worker._covers_history(job) is False
    assert router.clients[1] is None and not router.enabled
    router.alert.assert_awaited_once_with("fallback_invalid", 0, 0)
    assert not worker.session_invalid
