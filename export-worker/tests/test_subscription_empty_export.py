
import httpx
import pytest
import pytest_asyncio
from unittest.mock import AsyncMock, MagicMock, patch

from java_client import JavaBotClient, ScheduleCancelled
from main import ExportWorker
from message_cache import MessageCache
from delivery_journal import DeliveryJournal
from models import ExportRequest, ExportedMessage
from scheduled_delivery import DeliveryCheckUnavailable


def _make_subscription_job() -> ExportRequest:
    return ExportRequest(
        task_id="sub_export_001",
        user_id=123456789,
        user_chat_id=123456789,
        chat_id=-1001234567890,
        limit=0,
        offset_id=0,
        from_date="2026-04-01T00:00:00",
        to_date="2026-04-23T23:59:59",
        source="subscription",
        subscription_id=42,
    )


def _make_worker() -> ExportWorker:
    worker = ExportWorker()
    worker.queue_consumer = AsyncMock()
    worker.queue_consumer.mark_job_completed = AsyncMock(return_value=True)
    worker.queue_consumer.mark_job_failed = AsyncMock(return_value=True)
    worker.queue_consumer.mark_job_processing = AsyncMock(return_value=True)
    worker.telegram_client = AsyncMock()
    worker.telegram_client.verify_and_get_info = AsyncMock(
        return_value=(True, {"title": "Test Channel", "type": "channel", "id": -1001234567890}, None)
    )
    worker.telegram_client.get_messages_count = AsyncMock(return_value=0)
    with patch("java_client.httpx.AsyncClient"):
        worker.java_client = JavaBotClient()
    worker.java_client.check_schedule = AsyncMock()
    worker.java_client.notify_subscription_empty = AsyncMock(return_value=True)
    worker.java_client.send_response = AsyncMock(return_value=True)
    worker.control_redis = AsyncMock()
    worker.control_redis.get = AsyncMock(return_value=None)
    worker.control_redis.set = AsyncMock()
    worker.control_redis.pipeline = MagicMock(return_value=MagicMock(execute=AsyncMock()))
    worker.message_cache = MessageCache(enabled=False)
    return worker


class TestSubscriptionEmptyExport:

    @pytest.mark.asyncio
    async def test_empty_export_for_subscription_sends_text_not_file(self):
        """Подписка + 0 сообщений → send_message (notify_subscription_empty),
        NOT send_response/send_document."""
        worker = _make_worker()
        job = _make_subscription_job()

        chat_info = {"title": "Test Channel", "type": "channel"}

        await worker._send_completed_result(
            job=job,
            msg_count=0,
            messages_for_send=[],
            chat_info=chat_info,
        )

        # Должен вызваться notify_subscription_empty
        worker.java_client.notify_subscription_empty.assert_called_once()
        call_args = worker.java_client.notify_subscription_empty.call_args
        assert call_args.args[0] == job.user_chat_id  # chat_id
        assert "Test Channel" in call_args.args[1]     # chat_label содержит название чата

        # send_response (отправка файла) НЕ должен вызываться
        worker.java_client.send_response.assert_not_called()

        # Задача должна быть помечена как завершённая, со subscription_id для recordSuccess
        worker.queue_consumer.mark_job_completed.assert_called_once_with(
            job.task_id, bot_user_id=job.user_id, subscription_id=job.subscription_id,
            messages_count=0, bytes_count=0, retry_existing=True, job=job,
        )

    @pytest.mark.asyncio
    async def test_non_empty_export_for_subscription_sends_file(self):
        """Подписка + 5+ сообщений → send_response (файл), НЕ notify_subscription_empty."""
        worker = _make_worker()
        job = _make_subscription_job()

        messages = [
            ExportedMessage(id=i, date=f"2026-04-0{i}T10:00:00", text=f"Message {i}")
            for i in range(1, 6)
        ]
        chat_info = {"title": "Test Channel", "type": "channel"}

        await worker._send_completed_result(
            job=job,
            msg_count=5,
            messages_for_send=messages,
            chat_info=chat_info,
        )

        # send_response должен вызваться (отправка файла)
        worker.java_client.send_response.assert_called_once()

        # notify_subscription_empty НЕ должен вызываться
        worker.java_client.notify_subscription_empty.assert_not_called()

    @pytest.mark.asyncio
    async def test_bot_source_zero_messages_uses_regular_path(self):
        """source=bot + 0 сообщений → стандартный путь через send_response,
        notify_subscription_empty НЕ вызывается."""
        worker = _make_worker()
        job = ExportRequest(
            task_id="bot_export_001",
            user_id=123456789,
            user_chat_id=123456789,
            chat_id=-1001234567890,
            limit=0,
            offset_id=0,
            from_date="2026-04-01T00:00:00",
            to_date="2026-04-23T23:59:59",
            source="bot",
        )
        chat_info = {"title": "Test Channel", "type": "channel"}

        await worker._send_completed_result(
            job=job,
            msg_count=0,
            messages_for_send=[],
            chat_info=chat_info,
        )

        # notify_subscription_empty НЕ должен вызываться для source=bot
        worker.java_client.notify_subscription_empty.assert_not_called()

        # send_response должен вызваться (стандартный путь)
        worker.java_client.send_response.assert_called_once()

    @pytest.mark.asyncio
    async def test_subscription_empty_includes_date_range_in_notification(self):
        """Уведомление об итерации подписки должно отправляться с правильными датами."""
        worker = _make_worker()
        job = _make_subscription_job()
        chat_info = {"title": "МойКанал", "type": "channel"}

        await worker._send_completed_result(
            job=job,
            msg_count=0,
            messages_for_send=[],
            chat_info=chat_info,
        )

        worker.java_client.notify_subscription_empty.assert_called_once()
        call_args = worker.java_client.notify_subscription_empty.call_args
        # Передаём from_date и to_date из job
        assert call_args.args[2] == job.from_date
        assert call_args.args[3] == job.to_date


@pytest_asyncio.fixture
async def subscription_client():
    client = JavaBotClient()
    client.bot_token = "test-token"
    yield client
    await client.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("outcome", [200, 429, "transport"])
async def test_empty_subscription_records_actual_telegram_outcome(
    subscription_client, outcome, monkeypatch,
):
    worker = _make_worker()
    worker.java_client = subscription_client
    job = _make_subscription_job()
    post = AsyncMock()
    if outcome == "transport":
        post.side_effect = httpx.ReadError("Telegram connection dropped")
    else:
        body = {"ok": True, "result": {"message_id": 42}} if outcome == 200 else {"ok": False}
        post.return_value = httpx.Response(outcome, json=body)
    monkeypatch.setattr(subscription_client._http_client, "post", post)
    current = httpx.Response(200, json={"current": True}, request=httpx.Request("GET", "http://java/current"))
    monkeypatch.setattr(subscription_client._http_client, "get", AsyncMock(return_value=current))
    worker._run_cache_aware_export = AsyncMock(return_value=(0, []))

    await worker.process_job(job)

    if outcome == 200:
        worker.queue_consumer.mark_job_completed.assert_awaited_once()
        worker.queue_consumer.mark_job_failed.assert_not_awaited()
    else:
        worker.queue_consumer.mark_job_completed.assert_not_awaited()
        worker.queue_consumer.mark_job_failed.assert_awaited_once()
    post.assert_awaited_once()


@pytest.mark.asyncio
@pytest.mark.parametrize("route", ["empty", "converted", "direct-none", "direct-empty-file"])
@pytest.mark.parametrize("outcome", [200, 429, "transport"])
async def test_manual_empty_export_records_actual_telegram_outcome(
    tmp_path, monkeypatch, route, outcome,
):
    """A text notification for an empty export must be accepted by Telegram
    before the worker records delivery or completes the job.
    """
    worker = _make_worker()
    client = JavaBotClient()
    client.bot_token = "test-token"
    worker.java_client = client
    worker._delivery_journal = DeliveryJournal(tmp_path / "delivery.sqlite")
    job = ExportRequest(
        task_id=f"manual_empty_{route}",
        user_id=123456789,
        user_chat_id=123456789,
        chat_id=-1001234567890,
        limit=0,
        offset_id=0,
        source="bot",
    )
    messages = [] if route == "empty" else [
        ExportedMessage(id=1, date="2026-04-23T12:00:00", text="row")
    ]
    worker._run_cache_aware_export = AsyncMock(return_value=(len(messages), messages))

    post = AsyncMock()
    if outcome == "transport":
        post.side_effect = TimeoutError("synthetic Telegram timeout")
    else:
        body = {"ok": True, "result": {"message_id": 42}} if outcome == 200 else {"ok": False}
        post.return_value = httpx.Response(outcome, json=body)
    monkeypatch.setattr(client._http_client, "post", post)

    if route == "converted":
        empty_path = tmp_path / "converted-empty.txt"
        empty_path.touch()
        monkeypatch.setattr(client, "_upload_file_to_java", AsyncMock(return_value=str(empty_path)))
    elif route.startswith("direct-"):
        monkeypatch.setattr("main.settings.WORKER_DIRECT_CACHE_EXPORT", True)
        worker.message_cache = MessageCache(db_path=str(tmp_path / "cache.sqlite"), enabled=True)
        worker._job.direct = True
        if route == "direct-none":
            monkeypatch.setattr(client, "_stream_messages_to_cleaned_text", AsyncMock(return_value=None))
        else:
            empty_path = tmp_path / "direct-empty.txt"
            empty_path.write_text("\u200b", encoding="utf-8")
            monkeypatch.setattr(
                client, "_stream_messages_to_cleaned_text", AsyncMock(return_value=str(empty_path))
            )

    try:
        await worker.process_job(job)
    finally:
        await client.aclose()

    post.assert_awaited_once()
    if outcome == 200:
        worker.queue_consumer.mark_job_completed.assert_awaited_once()
        worker.queue_consumer.mark_job_failed.assert_not_awaited()
    else:
        worker.queue_consumer.mark_job_completed.assert_not_awaited()
        worker.queue_consumer.mark_job_failed.assert_awaited_once()
    assert worker._pending_deliveries == {}
    assert worker._delivery_journal.pending() == {}


@pytest.mark.asyncio
async def test_paused_empty_schedule_is_finalized_without_notification():
    worker = _make_worker()
    job = _make_subscription_job()
    worker.java_client.check_schedule.side_effect = ScheduleCancelled()

    await worker._send_completed_result(job, 0, [], {})

    worker.java_client.notify_subscription_empty.assert_not_awaited()
    worker.queue_consumer.mark_job_cancelled.assert_awaited_once_with(job.task_id, job.user_id)
    worker.queue_consumer.mark_job_failed.assert_not_awaited()


@pytest.mark.asyncio
async def test_empty_schedule_check_precedes_delivery_fence():
    worker = _make_worker()
    job = _make_subscription_job()
    worker._claim_result_send = AsyncMock(return_value=True)
    worker.java_client.check_schedule.side_effect = ScheduleCancelled()
    await worker._send_completed_result(job, 0, [], {})
    worker._claim_result_send.assert_not_awaited()
    worker.java_client.notify_subscription_empty.assert_not_awaited()


@pytest.mark.asyncio
async def test_unavailable_schedule_check_preserves_staging():
    worker = _make_worker()
    job = _make_subscription_job()
    worker.java_client.send_response.side_effect = DeliveryCheckUnavailable()
    worker._record_delivery_failure = AsyncMock()
    worker._cleanup_job = AsyncMock()
    worker._claim_result_send = AsyncMock(return_value=True)

    assert not await worker._send_completed_result(job, 1, [], {})
    assert worker.queue_consumer.recovery_pending is True
    worker._record_delivery_failure.assert_not_awaited()
    worker._cleanup_job.assert_not_awaited()


@pytest.mark.asyncio
async def test_empty_schedule_network_failure_can_recover(subscription_client, monkeypatch):
    worker = _make_worker()
    worker.java_client = subscription_client
    job = _make_subscription_job()
    worker._claim_result_send = AsyncMock(return_value=True)
    worker._send_unexpected_failure = AsyncMock()
    worker._record_delivery_failure = AsyncMock()
    current = httpx.Response(200, json={"current": True}, request=httpx.Request("GET", "http://java/current"))
    monkeypatch.setattr(subscription_client._http_client, "get",
                        AsyncMock(side_effect=[httpx.ConnectError("offline"), current]))
    notify = AsyncMock(return_value=True)
    monkeypatch.setattr(subscription_client, "notify_subscription_empty", notify)

    assert not await worker._send_completed_result(job, 0, [], {})
    assert worker.queue_consumer.recovery_pending is True
    worker._claim_result_send.assert_not_awaited()
    worker._send_unexpected_failure.assert_not_awaited()
    worker._record_delivery_failure.assert_not_awaited()
    notify.assert_not_awaited()
    assert await worker._send_completed_result(job, 0, [], {})
    worker._claim_result_send.assert_awaited_once()
    notify.assert_awaited_once()
    worker.queue_consumer.mark_job_completed.assert_awaited_once()


@pytest_asyncio.fixture
async def recovery_redis():
    import os
    from pathlib import Path
    from tempfile import TemporaryDirectory
    import redis.asyncio as aioredis
    from .redis_fixture import _server

    url = os.environ.get("TEST_RECOVERY_REDIS_URL")
    if url:
        async with aioredis.from_url(url, decode_responses=True) as client:
            yield client
    else:
        with TemporaryDirectory(prefix="tec-") as directory:
            async with _server(Path(directory)) as client:
                yield client


@pytest.mark.asyncio
async def test_empty_schedule_network_failure_requeues_staging(subscription_client, recovery_redis, tmp_path, monkeypatch):
    import json
    import uuid
    import queue_consumer
    from queue_consumer import QueueConsumer

    requests = []

    async def record(request):
        requests.append((request.method, request.url.path, dict(request.url.params)))

    await subscription_client._http_client.aclose()
    subscription_client.base_url = "http://localhost"
    subscription_client._http_client = httpx.AsyncClient(
        transport=httpx.AsyncHTTPTransport(uds=str(tmp_path / "absent.sock")),
        event_hooks={"request": [record]},
    )
    unique = "test_recovery_" + uuid.uuid4().hex
    monkeypatch.setattr(queue_consumer.settings, "REDIS_QUEUE_NAME", unique)
    redis = recovery_redis
    consumer = QueueConsumer()
    consumer.redis_client = redis
    worker = ExportWorker()
    worker.queue_consumer = consumer
    worker.control_redis = redis
    worker.java_client = subscription_client
    job = _make_subscription_job().model_copy(update={"task_id": unique})
    payload = json.dumps(job.model_dump())
    meta = f"staging:meta:{unique}"
    try:
        await redis.rpush(consumer.staging_subscription_name, payload)
        await redis.sadd("staging:jobs", unique)
        await redis.set(meta, json.dumps({"queue": consumer.staging_subscription_name, "payload": payload}))
        assert not await worker._send_completed_result(job, 0, [], {})
        assert consumer.recovery_pending
        assert requests == [("GET", f"/api/internal/scheduled-recaps/{unique}/current",
                             {"owner": str(job.user_id), "subscriptionId": str(job.subscription_id)})]
        assert not await redis.exists(*(f"job:{state}:{unique}" for state in
                                        ("delivery-started", "sending", "failed", "completed")))
        assert await redis.lrange(consumer.staging_subscription_name, 0, -1) == [payload]
        assert await consumer.recover_staging_jobs() == 1
        assert await redis.lpop(consumer.subscription_queue_name) == payload
        assert await redis.llen(consumer.subscription_queue_name) == 0
        assert await redis.llen(consumer.staging_subscription_name) == 0
    finally:
        await worker.clear_heartbeat(unique)
        await worker.clear_active_processing_job(unique)
        await redis.delete(meta, consumer.staging_subscription_name, consumer.subscription_queue_name,
                           f"staging:recovery-attempts:{unique}", f"job:processing:{unique}")
        await redis.srem("staging:jobs", unique)
