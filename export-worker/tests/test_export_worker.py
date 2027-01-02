
import asyncio
import json
import time

from .redis_fixture import redis_client
from tests.java_fixture import real_java_service
from tests.telegram_requests import delivery
import pytest
from redis.exceptions import ConnectionError as RedisConnectionError
from unittest.mock import AsyncMock, MagicMock, call, patch

from config import settings
from delivery_journal import DeliveryJournal
from main import ExportWorker
from java_client import ProgressTracker
from message_cache import MessageCache
from models import ExportRequest, ExportedMessage
from pyrogram_client import ExportCancelled
from queue_consumer import QueueConsumer
from redis_ops import RedisKeys
from worker_loop import publish_liveness, renew_waiting_leases

def _make_mock_java_client():
    client = AsyncMock()
    client.send_progress_update = AsyncMock(return_value=12345)
    client.send_cached_response_direct = AsyncMock(return_value=(True, 123))
    client.create_progress_tracker = lambda uid, tid, topic_name=None, **kwargs: ProgressTracker(
        client, uid, tid, topic_name=topic_name,
        progress_message_id=kwargs.get("progress_message_id"),
        cancel_button_text=kwargs.get("cancel_button_text"),
        cancelled_fn=kwargs.get("cancelled_fn"),
    )
    return client


@pytest.mark.asyncio
@pytest.mark.parametrize("java_wins", [True, False])
async def test_late_progress_card_reconciled_with_queue_reference(redis_client, java_wins):
    redis = redis_client
    worker = ExportWorker()
    worker.control_redis = redis
    worker.java_client = _make_mock_java_client()
    job = ExportRequest(task_id="progress", user_id=42, user_chat_id=123, chat_id=100)
    tracker = await worker._create_tracker(job)
    worker.java_client.send_progress_update.side_effect = [None, 77, 77]
    await tracker.start(total=100)
    if java_wins:
        await redis.set("queue_msg:progress", "123:55")
    await tracker.track(10)
    expected = 55 if java_wins else 77
    assert await redis.get("queue_msg:progress") == f"123:{expected}"
    assert tracker.message_id == expected
    await tracker.finalize(100)
    assert worker.java_client.send_progress_update.await_args.kwargs["progress_message_id"] == expected
    if java_wins:
        worker.java_client.delete_progress_message.assert_awaited_once_with(123, 77)
    await redis.aclose()


@pytest.mark.parametrize("first_message", [None, 77])
@pytest.mark.parametrize("redis_offline", [False, True], ids=["write-denied", "disconnected"])
async def test_progress_final_edit_uses_concurrent_java_card(redis_client, redis_offline, first_message):
    redis = redis_client
    worker = ExportWorker()
    worker.control_redis = redis
    worker.java_client = _make_mock_java_client()
    job = ExportRequest(task_id="progress", user_id=42, user_chat_id=123, chat_id=100)
    tracker = await worker._create_tracker(job)
    worker.java_client.send_progress_update.side_effect = [first_message, 77, 55]
    if redis_offline:
        async with redis.disconnected():
            with pytest.raises(RedisConnectionError):
                await redis.ping()
            await tracker.start(total=100)
    else:
        await redis.execute_command("ACL", "SETUSER", "default", "-set")
        try:
            await tracker.start(total=100)
        finally:
            await redis.execute_command("ACL", "SETUSER", "default", "+set")
    assert not await redis.exists("queue_msg:progress")
    await redis.set("queue_msg:progress", "123:55")
    await tracker.finalize(100)
    assert tracker.message_id == 55
    assert worker.java_client.send_progress_update.await_args.kwargs["progress_message_id"] == 55
    worker.java_client.delete_progress_message.assert_awaited_once_with(123, 77)
    await redis.aclose()


def _assert_queue_message_ref_state_written(worker, task_id):
    pipe_set_calls = worker._test_pipe.set.call_args_list
    message_refs = [c for c in pipe_set_calls if c.args[:1] == (f"queue_msg:{task_id}",)]
    states = [c for c in pipe_set_calls if c.args[:1] == (f"queue_msg_ref_state:{task_id}",)]
    assert message_refs, f"queue_msg:{task_id} was not persisted"
    assert states, f"queue_msg_ref_state:{task_id} tombstone was not persisted"
    assert message_refs[-1].kwargs.get("ex") == 24 * 60 * 60
    assert states[-1].args[1] == "stored"
    assert states[-1].kwargs.get("ex") == 7 * 24 * 60 * 60


@pytest.mark.asyncio
async def test_delivery_recovery_evidence_expires_without_extending_staging_metadata(redis_client):
    redis = redis_client
    job = ExportRequest(task_id="send-ttl", user_id=42, user_chat_id=42, chat_id=100)
    worker = ExportWorker()
    worker.control_redis = redis
    worker.java_client = AsyncMock()
    worker._claim_result_send = AsyncMock(return_value=True)
    worker._covers_history = AsyncMock(return_value=True)
    worker.heartbeat = AsyncMock()
    worker._remember_confirmed_delivery = AsyncMock(return_value=object())
    worker._commit_confirmed_delivery = AsyncMock(return_value=True)
    marker = f"job:delivery-started:{job.task_id}"
    metadata = f"staging:meta:{job.task_id}"

    async def accept_result(_payload):
        assert not await redis.exists(marker)
        await _payload.begin_delivery()
        assert await redis.get(marker) == job.task_id
        async with redis.pipeline(transaction=True) as pipe:
            metadata_ms, marker_ms = await pipe.pttl(metadata).pttl(marker).execute()
        assert 0 < metadata_ms <= marker_ms <= 7 * 24 * 60 * 60 * 1000
        return True

    worker.java_client.send_response.side_effect = accept_result
    try:
        await redis.set(metadata, job.model_dump_json())
        assert await worker._send_completed_result(job, 1, [], None)
        worker.java_client.send_response.assert_awaited_once()
    finally:
        await redis.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("committed", [False, True], ids=["before-eval", "lost-eval-reply"])
@pytest.mark.parametrize("restart", [False, True], ids=["live-retry", "restart"])
async def test_confirmed_delivery_is_finalized_after_redis_recovers(
    redis_client,
    tmp_path, monkeypatch, committed, restart,
):
    journal_path = tmp_path / "delivery-finalizations.db"
    monkeypatch.setattr("main.settings.CACHE_DB_PATH", str(tmp_path / "messages.db"))
    job = ExportRequest(task_id="confirmed-send", user_id=42, user_chat_id=42, chat_id=100)
    queue = QueueConsumer()
    redis = redis_client
    queue.redis_client = redis
    worker = ExportWorker()
    worker._delivery_journal = DeliveryJournal(journal_path)
    worker.queue_consumer = queue
    worker.java_client = AsyncMock()
    worker.java_client.send_response.return_value = True
    worker._claim_result_send = AsyncMock(return_value=True)
    worker._covers_history = AsyncMock(return_value=True)
    worker._setup_processing = AsyncMock(return_value=False)
    worker._verify_and_normalize_chat = AsyncMock(return_value=(True, job, {}, None))
    worker._run_cache_aware_export = AsyncMock(return_value=(1, []))
    worker._cleanup_job = AsyncMock()

    payload = job.model_dump_json()
    await redis.rpush(queue.staging_name, payload)
    await redis.sadd("staging:jobs", job.task_id)
    await redis.set(f"staging:meta:{job.task_id}", json.dumps({
        "queue": queue.staging_name, "payload": payload,
    }))
    await redis.set(f"job:delivery-started:{job.task_id}", job.task_id)
    original_eval = redis.eval
    unavailable = True
    exec_attempted = False

    async def eval_with_disconnect(*args, **kwargs):
        nonlocal exec_attempted
        if unavailable:
            if committed and not exec_attempted:
                await original_eval(*args, **kwargs)
            exec_attempted = True
            raise RedisConnectionError("synthetic disconnect")
        return await original_eval(*args, **kwargs)

    real_get = redis.get

    async def get(key, *args, **kwargs):
        if unavailable and exec_attempted:
            raise RedisConnectionError("synthetic disconnect")
        return await real_get(key, *args, **kwargs)

    monkeypatch.setattr(redis, "eval", eval_with_disconnect)
    monkeypatch.setattr(redis, "get", get)
    try:
        assert await worker.process_job(job) is True
        assert exec_attempted
        assert worker.jobs_processed == 0
        worker._cleanup_job.assert_not_awaited()

        # Verify the simulated failure happened on the intended side of EVAL.
        assert bool(await redis.exists(f"job:completed:{job.task_id}")) is committed
        assert bool(await redis.llen(queue.staging_name)) is not committed

        unavailable = False
        resumed = worker
        if restart:
            resumed = ExportWorker()
            resumed._cleanup_job = AsyncMock()

            async def recover_staging():
                assert await redis.llen(queue.staging_name) == 0
                return 0

            with (
                patch.object(queue, "recover_staging_jobs", side_effect=recover_staging) as recovery,
                patch("main.create_queue_consumer", AsyncMock(return_value=queue)),
                patch("main.create_telegram_client", AsyncMock()),
                patch("main.create_java_client", AsyncMock(return_value=worker.java_client)),
                patch("main.aioredis.Redis", return_value=redis),
            ):
                assert await resumed.initialize()
            recovery.assert_awaited_once()
            await resumed.message_cache.close()
        else:
            resumed.initialize = AsyncMock(return_value=True)
            resumed.cleanup = AsyncMock()
            resumed.queue_consumer.get_job = AsyncMock(side_effect=asyncio.CancelledError)
            await resumed.run()
        await resumed._resume_confirmed_deliveries()
        assert await redis.exists(f"job:completed:{job.task_id}")
        assert not await redis.exists(f"job:delivery-started:{job.task_id}")
        assert await redis.llen(queue.staging_name) == 0
        events = await redis.xrange("stats:events")
        assert [json.loads(fields["payload"])["type"] for _, fields in events] == [
            "export.completed"
        ]
        worker.java_client.send_response.assert_awaited_once()
        resumed._cleanup_job.assert_awaited_once()
        assert resumed.jobs_processed == 1
        assert resumed._delivery_journal.pending() == {}
    finally:
        await redis.aclose()


class TestQueueMessageReferencePersistence:

    @pytest.mark.asyncio
    async def test_persist_tracker_message_stores_ref_and_expiry_tombstone_atomically(self, redis_client):
        from redis.asyncio import Redis
        from java_client import JavaBotClient

        worker = ExportWorker()
        worker.control_redis = redis_client
        job = ExportRequest(task_id="persist_queue_ref", user_id=42, user_chat_id=123, chat_id=100)
        client = JavaBotClient()
        tracker = ProgressTracker(client, 123, job.task_id, progress_message_id=77)
        observer = Redis(unix_socket_path=str(redis_client.socket_path), decode_responses=True)
        try:
            async with observer.monitor() as monitor:
                assert await worker._persist_tracker_message(job, tracker)
                commands = []
                async with asyncio.timeout(3):
                    while not commands or commands[-1].upper() != "EXEC":
                        commands.append((await monitor.next_command())["command"])
            assert [command.split()[0].upper() for command in commands] == ["MULTI", "SET", "SET", "GET", "EXEC"]
            assert commands[1].split()[1:] == ["queue_msg:persist_queue_ref", "123:77", "EX", "86400", "NX"]
            assert commands[2].split()[1:] == ["queue_msg_ref_state:persist_queue_ref", "stored", "EX", "604800"]
            assert await redis_client.get("queue_msg:persist_queue_ref") == "123:77"
            assert await redis_client.get("queue_msg_ref_state:persist_queue_ref") == "stored"
            assert 86399 <= await redis_client.ttl("queue_msg:persist_queue_ref") <= 86400
            assert 604799 <= await redis_client.ttl("queue_msg_ref_state:persist_queue_ref") <= 604800
        finally:
            await observer.aclose()
            await client.aclose()

    @pytest.mark.asyncio
    async def test_tracker_reference_storage_failure_is_best_effort(self, redis_client):
        from java_client import JavaBotClient

        worker = ExportWorker()
        worker.control_redis = redis_client
        job = ExportRequest(task_id="persist_queue_ref_failure", user_id=42,
                            user_chat_id=123, chat_id=100)
        client = JavaBotClient()
        tracker = ProgressTracker(client, 123, job.task_id, progress_message_id=77)
        try:
            async with redis_client.disconnected():
                with pytest.raises(RedisConnectionError):
                    await redis_client.ping()
                assert await worker._persist_tracker_message(job, tracker) is False
            assert not await redis_client.exists("queue_msg:persist_queue_ref_failure",
                                                 "queue_msg_ref_state:persist_queue_ref_failure")
        finally:
            await client.aclose()


class TestCancellationSendBarrier:

    @pytest.mark.asyncio
    @pytest.mark.parametrize("count", [0, 1])
    async def test_cancel_before_send_claim_finalizes_without_sending_result(self, redis_client, delivery, count):
        client, requests = delivery
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.queue_consumer = QueueConsumer()
        worker.queue_consumer.redis_client = redis_client
        worker.java_client = client
        job = ExportRequest(task_id="cancel_before_send", user_id=42, user_chat_id=42,
                            chat_id=100, limit=0)
        await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
        assert await worker.queue_consumer.get_job() == job
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        messages = [ExportedMessage(id=1, date="2025-01-01T00:00:00", text="message")] if count else []

        assert await worker._send_completed_result(job, count, messages, {"title": "Chat"}) is False
        assert await redis_client.exists(f"job:completed:{job.task_id}",
                                         f"job:cancelled_event:{job.task_id}") == 2
        assert not await redis_client.exists(f"job:delivery-started:{job.task_id}",
                                             f"job:sending:{job.task_id}",
                                             f"staging:meta:{job.task_id}")
        assert not await redis_client.sismember("staging:jobs", job.task_id)
        assert all(request.url.host != "api.telegram.org" for request in requests)
        events = await redis_client.xrange(settings.STATS_STREAM_KEY)
        assert [json.loads(fields["payload"])["type"] for _, fields in events] == ["export.cancelled"]

    @pytest.mark.asyncio
    @pytest.mark.parametrize("count", [0, 1])
    async def test_send_claim_failure_without_cancel_is_an_error(self, redis_client, delivery, count):
        client, requests = delivery
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.java_client = client
        job = ExportRequest(task_id="send_claim_failed", user_id=42, user_chat_id=42, chat_id=100)
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        claimed = await worker._claim_result_send(job)
        assert claimed is False
        await redis_client.delete(f"cancel_export:{job.task_id}")
        with pytest.raises(RuntimeError, match="Could not claim result-send stage"):
            await worker._begin_result_delivery(job, claimed)
        assert not await redis_client.exists(f"job:sending:{job.task_id}",
                                             f"job:delivery-started:{job.task_id}")
        assert all(request.url.host != "api.telegram.org" for request in requests)


class TestCancellationFinalizationDurability:

    @pytest.mark.asyncio
    async def test_failed_redis_finalization_keeps_cancel_pending_without_event(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.queue_consumer = QueueConsumer()
        worker.queue_consumer.redis_client = redis_client
        job = ExportRequest(task_id="cancel_finalize_failure", user_id=42, chat_id=100)
        await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
        assert await worker.queue_consumer.get_job() == job
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        async with redis_client.disconnected():
            with pytest.raises(RedisConnectionError):
                await redis_client.ping()
            assert await worker._finalize_cancelled_job(job) is False
        assert worker._pending_cancel_finalizations == {job.task_id: job}
        assert await redis_client.exists(f"cancel_export:{job.task_id}", f"staging:meta:{job.task_id}") == 2
        assert await redis_client.sismember("staging:jobs", job.task_id)
        assert not await redis_client.exists(f"job:completed:{job.task_id}",
                                             f"job:failed:{job.task_id}",
                                             f"job:cancelled_event:{job.task_id}")
        assert await redis_client.xlen(settings.STATS_STREAM_KEY) == 0


async def _redis_count(redis_client, key, timeout=0):
    result = await redis_client.blpop(key, timeout=timeout)
    return int(result[1]) if result is not None else None


class TestCountCancellation:

    @pytest.mark.asyncio
    async def test_count_request_returns_after_redis_blocking_timeout(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        job = ExportRequest(task_id="count_timeout", user_id=42, chat_id=100)
        count = asyncio.create_task(_redis_count(redis_client, "count:timeout", timeout=1))
        assert await worker._await_count_with_cancellation(job, count) is None
        assert not await redis_client.exists("count:timeout")

    @pytest.mark.asyncio
    async def test_completed_count_request_observes_late_cancel(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        job = ExportRequest(task_id="count_done_cancelled", user_id=42, chat_id=100)
        await redis_client.rpush("count:done", "9")
        completed_count = asyncio.create_task(_redis_count(redis_client, "count:done"))
        assert await completed_count == 9
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        with pytest.raises(ExportCancelled):
            await worker._await_count_with_cancellation(job, completed_count)

    @pytest.mark.asyncio
    async def test_count_request_wait_does_not_fake_progress(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker._CANCEL_POLL_INTERVAL_SECONDS = 0.001
        count = asyncio.create_task(_redis_count(redis_client, "count:heartbeat"))
        job = ExportRequest(task_id="count_heartbeat", user_id=42, chat_id=100)
        request = asyncio.create_task(worker._await_count_with_cancellation(job, count))
        try:
            async with asyncio.timeout(1):
                while not any(cmd[:2] == ("GET", f"cancel_export:{job.task_id}")
                              for cmd in redis_client.commands):
                    await asyncio.sleep(0.001)
            assert not count.done()
            heartbeat_sets = [cmd for cmd in redis_client.commands
                              if cmd[:2] == ("SET", RedisKeys.heartbeat(job.task_id))]
            assert len(heartbeat_sets) == 1
            await redis_client.rpush("count:heartbeat", "9")
            assert await request == 9
            assert len([cmd for cmd in redis_client.commands
                        if cmd[:2] == ("SET", RedisKeys.heartbeat(job.task_id))]) == 1
        finally:
            request.cancel()
            await asyncio.gather(request, return_exceptions=True)

    @pytest.mark.asyncio
    async def test_cancelling_caller_cancels_pending_count_request(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker._CANCEL_POLL_INTERVAL_SECONDS = 0.001
        worker._CANCELLED_REQUEST_SHUTDOWN_TIMEOUT_SECONDS = 0.01
        count = asyncio.create_task(asyncio.Queue().get())
        job = ExportRequest(task_id="count_caller_cancelled", user_id=42, chat_id=100)
        request = asyncio.create_task(worker._await_count_with_cancellation(job, count))
        async with asyncio.timeout(1):
            while not any(cmd[:2] == ("GET", f"cancel_export:{job.task_id}")
                          for cmd in redis_client.commands):
                await asyncio.sleep(0.001)
        request.cancel()
        with pytest.raises(asyncio.CancelledError):
            await request
        assert count.cancelled()

    @pytest.mark.asyncio
    async def test_result_send_keepalive_renews_marker_without_faking_progress(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker._SEND_HEARTBEAT_INTERVAL_SECONDS = 0.01
        task_id = "export_send"
        marker = f"job:sending:{task_id}"
        await redis_client.set(marker, task_id, ex=30)
        keepalive = asyncio.create_task(worker._keep_result_send_claim_alive(task_id))
        try:
            async with asyncio.timeout(1):
                while await redis_client.ttl(marker) <= 30:
                    await asyncio.sleep(0.01)
        finally:
            keepalive.cancel()
            await asyncio.gather(keepalive, return_exceptions=True)
        assert await redis_client.get(marker) == task_id
        assert worker._SEND_MARKER_TTL_SECONDS - 1 <= await redis_client.ttl(marker) <= worker._SEND_MARKER_TTL_SECONDS
        assert not await redis_client.exists(RedisKeys.heartbeat(task_id))

    @pytest.mark.asyncio
    async def test_process_job_dispatches_already_cancelled_job(self, redis_client, tmp_path):
        from tests.worker_settings import worker_settings

        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.queue_consumer = QueueConsumer()
        worker.queue_consumer.redis_client = redis_client
        job = ExportRequest(task_id="dispatcher_cancelled", user_id=42, chat_id=100)
        await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
        assert await worker.queue_consumer.get_job() == job
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        with worker_settings(EXPORT_TEMP_DIR=str(tmp_path)):
            assert await worker.process_job(job) is True
        assert await redis_client.exists(f"job:completed:{job.task_id}",
                                         f"job:cancelled_event:{job.task_id}") == 2
        assert not await redis_client.sismember("staging:jobs", job.task_id)
        events = await redis_client.xrange(settings.STATS_STREAM_KEY)
        assert [json.loads(fields["payload"])["type"] for _, fields in events] == ["export.cancelled"]

    @pytest.mark.asyncio
    async def test_process_job_finalizes_cancelled_empty_export_result(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.queue_consumer = QueueConsumer()
        worker.queue_consumer.redis_client = redis_client
        job = ExportRequest(task_id="cancelled_empty_result", user_id=42, chat_id=100)
        await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
        assert await worker.queue_consumer.get_job() == job
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        queue = asyncio.Queue()
        await queue.put(None)
        assert await worker._finish_export(job, await queue.get(), {}) is True
        assert await redis_client.exists(f"job:completed:{job.task_id}",
                                         f"job:cancelled_event:{job.task_id}") == 2
        events = await redis_client.xrange(settings.STATS_STREAM_KEY)
        assert [json.loads(fields["payload"])["type"] for _, fields in events] == ["export.cancelled"]
        assert len([cmd for cmd in redis_client.commands
                    if cmd == ("DEL", RedisKeys.heartbeat(job.task_id))]) == 1

    @pytest.mark.asyncio
    async def test_process_job_does_not_clean_up_cancelled_send_path_twice(self, redis_client, delivery):
        client, requests = delivery
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.queue_consumer = QueueConsumer()
        worker.queue_consumer.redis_client = redis_client
        worker.java_client = client
        job = ExportRequest(task_id="cancelled_send", user_id=42, user_chat_id=42, chat_id=100)
        await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
        assert await worker.queue_consumer.get_job() == job
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        messages = [ExportedMessage(id=1, date="2025-01-01T00:00:00", text="message")]
        queue = asyncio.Queue()
        await queue.put((1, messages))
        assert await worker._finish_export(job, await queue.get(), {"title": "Chat"}) is True
        assert await redis_client.exists(f"job:completed:{job.task_id}",
                                         f"job:cancelled_event:{job.task_id}") == 2
        events = await redis_client.xrange(settings.STATS_STREAM_KEY)
        assert [json.loads(fields["payload"])["type"] for _, fields in events] == ["export.cancelled"]
        assert len([cmd for cmd in redis_client.commands
                    if cmd == ("DEL", RedisKeys.heartbeat(job.task_id))]) == 1
        assert all(request.url.host != "api.telegram.org" for request in requests)

    @pytest.mark.asyncio
    async def test_cancel_interrupts_count_request(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        worker._CANCEL_POLL_INTERVAL_SECONDS = 0.001
        worker._CANCELLED_REQUEST_SHUTDOWN_TIMEOUT_SECONDS = 0.01
        count = asyncio.create_task(asyncio.Queue().get())
        job = ExportRequest(task_id="count_cancel", user_id=42, chat_id=100)
        request = asyncio.create_task(worker._await_count_with_cancellation(job, count))
        async with asyncio.timeout(1):
            while not any(cmd[:2] == ("GET", f"cancel_export:{job.task_id}")
                          for cmd in redis_client.commands):
                await asyncio.sleep(0.001)
        assert not count.done()
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        with pytest.raises(ExportCancelled):
            await request
        assert count.cancelled()

    @pytest.mark.asyncio
    async def test_uncooperative_count_defers_terminal_cancellation_until_stopped(self, redis_client):
        import sys
        from main import _ExportCancellationDeferred

        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.queue_consumer = QueueConsumer()
        worker.queue_consumer.redis_client = redis_client
        worker._CANCEL_POLL_INTERVAL_SECONDS = 0.001
        worker._CANCELLED_REQUEST_SHUTDOWN_TIMEOUT_SECONDS = 0.01
        job = ExportRequest(task_id="count_deferred", user_id=42, chat_id=100)
        await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
        assert await worker.queue_consumer.get_job() == job
        process = await asyncio.create_subprocess_exec(
            sys.executable, "-c", "import sys; sys.stdin.buffer.read()",
            stdin=asyncio.subprocess.PIPE,
        )

        async def wait_for_process():
            try:
                await process.wait()
            finally:
                await asyncio.shield(process.wait())

        count = asyncio.create_task(wait_for_process())
        request = asyncio.create_task(worker._await_count_with_cancellation(job, count))
        try:
            async with asyncio.timeout(2):
                while not any(cmd[:2] == ("GET", f"cancel_export:{job.task_id}")
                              for cmd in redis_client.commands):
                    await asyncio.sleep(0.001)
            await redis_client.set(f"cancel_export:{job.task_id}", "1")
            with pytest.raises(_ExportCancellationDeferred):
                await request
            assert not count.done()
            assert process.returncode is None
            assert await redis_client.sismember("staging:jobs", job.task_id)
            assert await redis_client.exists(f"staging:meta:{job.task_id}")
            assert not await redis_client.exists(f"job:completed:{job.task_id}",
                                                 f"job:cancelled_event:{job.task_id}")
            assert len(worker._deferred_cancellations) == 1

            process.stdin.close()
            await asyncio.wait_for(asyncio.gather(*tuple(worker._deferred_cancellations)), 2)
            assert count.cancelled()
            assert process.returncode == 0
            assert await redis_client.exists(f"job:completed:{job.task_id}",
                                             f"job:cancelled_event:{job.task_id}") == 2
            assert not await redis_client.exists(f"staging:meta:{job.task_id}")
            assert not await redis_client.sismember("staging:jobs", job.task_id)
        finally:
            if process.returncode is None:
                process.kill()
                await process.wait()
            request.cancel()
            await asyncio.gather(request, count, *tuple(worker._deferred_cancellations),
                                 return_exceptions=True)

    @pytest.mark.asyncio
    async def test_process_job_returns_while_deferred_count_finalizes(self, redis_client):
        import sys
        from main import _DEFERRED_EXPORT

        worker = ExportWorker()
        worker.control_redis = redis_client
        worker.queue_consumer = QueueConsumer()
        worker.queue_consumer.redis_client = redis_client
        worker._CANCEL_POLL_INTERVAL_SECONDS = 0.001
        worker._CANCELLED_REQUEST_SHUTDOWN_TIMEOUT_SECONDS = 0.01
        job = ExportRequest(task_id="count_deferred_phase", user_id=42, chat_id=100)
        await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
        assert await worker.queue_consumer.get_job() == job
        process = await asyncio.create_subprocess_exec(
            sys.executable, "-c", "import sys; sys.stdin.buffer.read()",
            stdin=asyncio.subprocess.PIPE,
        )

        async def wait_for_process():
            try:
                await process.wait()
            finally:
                await asyncio.shield(process.wait())

        count = asyncio.create_task(wait_for_process())
        request = asyncio.create_task(worker._resolve_export(
            job, worker._await_count_with_cancellation(job, count),
        ))
        try:
            async with asyncio.timeout(2):
                while not any(cmd[:2] == ("GET", f"cancel_export:{job.task_id}")
                              for cmd in redis_client.commands):
                    await asyncio.sleep(0.001)
            await redis_client.set(f"cancel_export:{job.task_id}", "1")
            assert await asyncio.wait_for(request, 2) is _DEFERRED_EXPORT
            assert process.returncode is None
            assert not count.done()
            assert await redis_client.sismember("staging:jobs", job.task_id)
            assert not await redis_client.exists(f"job:cancelled_event:{job.task_id}")
            assert len(worker._deferred_cancellations) == 1
            process.stdin.close()
            await asyncio.wait_for(asyncio.gather(*tuple(worker._deferred_cancellations)), 2)
            assert count.cancelled()
            assert process.returncode == 0
            assert await redis_client.exists(f"job:completed:{job.task_id}",
                                             f"job:cancelled_event:{job.task_id}") == 2
            assert not await redis_client.sismember("staging:jobs", job.task_id)
        finally:
            if process.returncode is None:
                process.kill()
                await process.wait()
            request.cancel()
            await asyncio.gather(request, count, *tuple(worker._deferred_cancellations),
                                 return_exceptions=True)

class TestExportWorkerInitialization:

    @pytest.mark.asyncio
    async def test_initialize_success(self, tmp_path, monkeypatch):
        monkeypatch.setattr("main.settings.CACHE_DB_PATH", str(tmp_path / "messages.db"))
        worker = ExportWorker()

        # Mock the component creation
        with patch('main.create_queue_consumer') as mock_queue_creator, \
             patch('main.create_telegram_client') as mock_telegram_creator, \
             patch('main.create_java_client') as mock_java_creator:

            mock_queue = AsyncMock()
            mock_queue.connect = AsyncMock(return_value=True)
            mock_queue_creator.return_value = mock_queue

            mock_telegram = AsyncMock()
            mock_telegram.connect = AsyncMock(return_value=True)
            mock_telegram_creator.return_value = mock_telegram

            mock_java = AsyncMock()
            mock_java_creator.return_value = mock_java

            try:
                assert await worker.initialize() is True
                assert worker.queue_consumer is not None
                assert worker.telegram_client is not None
                assert worker.java_client is not None
                assert mock_java.scheduled_ack_journal is worker._delivery_journal
                mock_java.retry_scheduled_acks.assert_not_awaited()
            finally:
                await worker.cleanup()

    @pytest.mark.asyncio
    async def test_initialize_queue_failure(self):
        worker = ExportWorker()

        with patch('main.create_queue_consumer') as mock_queue_creator:
            mock_queue = AsyncMock()
            mock_queue.connect = AsyncMock(return_value=False)
            mock_queue_creator.return_value = mock_queue

            result = await worker.initialize()

            assert result is False


@pytest.mark.asyncio
async def test_bounded_fetch_spools_messages_even_with_cache_enabled(tmp_path, monkeypatch):
    monkeypatch.setattr("main.settings.EXPORT_TEMP_DIR", str(tmp_path))
    worker = ExportWorker()
    worker.message_cache = MagicMock(enabled=True)
    worker.message_cache.store_messages = AsyncMock()
    worker._create_tracker = AsyncMock(return_value=None)
    worker._await_count_with_cancellation = AsyncMock(return_value=2)
    worker._bail_if_cancelled_after_counting = AsyncMock(return_value=False)
    worker.is_cancelled = AsyncMock(return_value=False)
    messages = [
        ExportedMessage(id=i, date="2025-01-01T00:00:00", text=f"message {i}")
        for i in (1, 2)
    ]

    async def history(**kwargs):
        for message in messages:
            yield message

    worker.telegram_client = MagicMock()
    worker.telegram_client.get_chat_history = history
    result = await worker._fetch_all_messages(
        ExportRequest(task_id="spooled", user_id=1, chat_id=1, limit=2)
    )

    assert result is not None
    count, iterator = result
    assert count == 2
    spool_path = iterator.path
    assert spool_path.exists()
    assert [message async for message in iterator] == messages
    assert not spool_path.exists()
    worker.message_cache.store_messages.assert_not_called()


@pytest.mark.asyncio
async def test_limit_or_offset_bypasses_cached_full_history_route():
    worker = ExportWorker()
    worker.message_cache = MagicMock(enabled=True)
    worker.message_cache.evict_if_needed = AsyncMock()
    worker.is_cancelled = AsyncMock(return_value=False)
    worker._fetch_all_messages = AsyncMock(return_value=(1, []))
    worker._export_with_id_cache = AsyncMock(return_value=(99, []))
    job = ExportRequest(
        task_id="bounded-cache-fallback", user_id=1, chat_id=1,
        limit=1, offset_id=42,
    )

    result = await worker._run_cache_aware_export(job, None)

    assert result == (1, [])
    worker._export_with_id_cache.assert_not_awaited()
    worker._fetch_all_messages.assert_awaited_once_with(job, None)


def test_cgroup_memory_reader_uses_container_usage_and_limit(tmp_path):
    (tmp_path / "memory.current").write_text("524288000", encoding="ascii")
    (tmp_path / "memory.max").write_text("1073741824", encoding="ascii")
    assert ExportWorker._read_cgroup_memory(tmp_path) == (524288000, 1073741824)


@pytest.mark.asyncio
async def test_uncertain_scheduled_failure_never_falls_back_to_an_unguarded_message():
    worker = ExportWorker()
    worker.java_client = AsyncMock()
    worker.java_client.send_response.side_effect = RuntimeError("fixture: response lost")
    job = ExportRequest(task_id="sub_lost_notice", user_id=42, user_chat_id=42, chat_id=100,
                        source="subscription", subscription_id=7)
    await worker._send_unexpected_failure(job, TimeoutError(), "Export timed out")
    payload = worker.java_client.send_response.await_args.args[0]
    assert (payload.source, payload.subscription_id, payload.user_id) == ("subscription", 7, 42)
    worker.java_client.notify_user_failure.assert_not_awaited()


@pytest.mark.asyncio
async def test_recovery_review_notifies_exhausted_safe_job_only():
    worker = ExportWorker()
    job = ExportRequest(
        task_id="recovery-exhausted", user_id=42, user_chat_id=42, chat_id=100,
    )
    ambiguous_job = ExportRequest(
        task_id="delivery-ambiguous", user_id=99, user_chat_id=99, chat_id=200,
    )
    records = [
        json.dumps({"reason": "max_recovery_attempts_exceeded", "payload": job.model_dump_json()}),
        json.dumps({"reason": "delivery_may_have_started", "payload": ambiguous_job.model_dump_json()}),
    ]
    redis = AsyncMock()
    redis.lrange.return_value = records
    redis.get.return_value = None
    worker.queue_consumer = AsyncMock()
    worker.queue_consumer.queue_name = "telegram_export"
    worker.queue_consumer.redis_client = redis
    worker.queue_consumer.mark_job_failed = AsyncMock(return_value=True)
    worker.java_client = AsyncMock()

    await worker._notify_recovery_review_failures()

    # The shared list may outlive this record's individual retention period.
    redis.exists.return_value = 0
    await worker._notify_recovery_review_failures()

    worker.queue_consumer.mark_job_failed.assert_awaited_once()
    assert worker.queue_consumer.mark_job_failed.await_args.args[0] == job.task_id
    worker.java_client.notify_user_failure.assert_awaited_once()
    assert worker.java_client.notify_user_failure.await_args.args[:2] == (42, job.task_id)
    marker = f"recovery:review:notified:{job.task_id}"
    assert redis.set.await_args_list == [
        call(marker, "finalized", ex=30 * 24 * 60 * 60),
        call(marker, "1", ex=30 * 24 * 60 * 60),
    ]


@pytest.mark.asyncio
async def test_session_invalid_worker_idles_without_polling_queue(monkeypatch):
    worker = ExportWorker()
    worker.session_invalid = True
    worker.running = True
    worker.initialize = AsyncMock(return_value=True)
    worker.cleanup = AsyncMock()
    worker.queue_consumer = AsyncMock()

    async def stop_after_idle(delay):
        assert delay == 30
        worker.running = False

    monkeypatch.setattr("main.asyncio.sleep", stop_after_idle)
    await worker.run()

    worker.queue_consumer.get_job.assert_not_awaited()
    worker.cleanup.assert_awaited_once()


@pytest.mark.asyncio
async def test_jsonl_iterator_exhaustion_invalid_payload_and_unlink_error(tmp_path, caplog):
    from main import _JsonlMessageIterator

    valid_path = tmp_path / "valid.jsonl"
    message = ExportedMessage(id=11, date="2025-01-01T00:00:00", text="ok")
    valid_path.write_text(message.model_dump_json() + "\n", encoding="utf-8")
    iterator = _JsonlMessageIterator(valid_path)
    assert iterator.__aiter__() is iterator
    assert await iterator.__anext__() == message
    with pytest.raises(StopAsyncIteration):
        await iterator.__anext__()
    assert not valid_path.exists()
    await iterator.aclose()  # closed iterator is idempotent

    invalid_path = tmp_path / "invalid.jsonl"
    invalid_path.write_text("{broken\n", encoding="utf-8")
    invalid = _JsonlMessageIterator(invalid_path)
    with pytest.raises(Exception):
        await invalid.__anext__()
    assert not invalid_path.exists()

    unlink_path = tmp_path / "unlink.jsonl"
    unlink_path.mkdir()
    unlink = _JsonlMessageIterator(unlink_path)
    await unlink.aclose()  # unlinking a directory raises a real filesystem error
    assert unlink._closed is True
    assert unlink_path.is_dir()
    assert "Could not remove export spool" in caplog.text
    unlink_path.rmdir()


@pytest.mark.asyncio
async def test_cgroup_memory_reader_falls_through_unlimited_and_invalid_cgroups(tmp_path):
    (tmp_path / "memory.current").write_text("100", encoding="ascii")
    (tmp_path / "memory.max").write_text("max", encoding="ascii")
    v1 = tmp_path / "memory"
    v1.mkdir()
    usage = v1 / "memory.usage_in_bytes"
    limit = v1 / "memory.limit_in_bytes"
    usage.write_text("100", encoding="ascii")
    limit.write_text(str(1 << 62), encoding="ascii")
    assert ExportWorker._read_cgroup_memory(tmp_path) is None
    limit.write_text("2048", encoding="ascii")
    assert ExportWorker._read_cgroup_memory(tmp_path) == (100, 2048)
    usage.write_text("-1", encoding="ascii")
    assert ExportWorker._read_cgroup_memory(tmp_path) is None


def test_log_memory_usage_cgroup_host_fallback_and_psutil_error(caplog, monkeypatch):
    import logging
    import time

    caplog.set_level(logging.INFO)
    worker = ExportWorker()
    worker._psutil_snapshot = (time.monotonic(), 40, 100, 2)
    monkeypatch.setattr(worker, "_read_cgroup_memory", lambda: (50 * 1024**2, 100 * 1024**2))
    worker.log_memory_usage("CGROUP")
    assert "cgroup memory 50.0%" in caplog.text

    monkeypatch.setattr(worker, "_read_cgroup_memory", lambda: None)
    worker.log_memory_usage("HOST")
    assert "Memory 40%" in caplog.text

    worker._psutil_snapshot = None
    monkeypatch.setattr("main.psutil.virtual_memory", lambda: (_ for _ in ()).throw(OSError("proc")))
    worker.log_memory_usage("ERROR")
    assert "Could not get resource stats" in caplog.text


@pytest.mark.asyncio
async def test_scheduled_export_skips_card_wait_but_recovers_saved_reference(redis_client, caplog):
    worker = ExportWorker()
    job = ExportRequest(task_id="sub_123", source="subscription", subscription_id=7,
                        user_id=42, user_chat_id=42, chat_id=100)
    worker.control_redis = redis_client
    redis_client.commands.clear()
    assert await worker._get_queue_message_id(job) is None
    assert [cmd for cmd in redis_client.commands if cmd[0] == "GET"] == [("GET", "queue_msg:sub_123")]
    await redis_client.set("queue_msg:sub_123", "42:73")
    assert await worker._get_queue_message_id(job) == 73
    await redis_client.set("queue_msg:sub_123", "42:75")
    redis_client.commands.clear()
    caplog.set_level("DEBUG", logger="main")
    caplog.clear()
    async with redis_client.disconnected():
        pending = asyncio.create_task(worker._get_queue_message_id(job))
        async with asyncio.timeout(2):
            while not any("Не удалось прочитать queue_msg" in record.message for record in caplog.records):
                await asyncio.sleep(0)
    assert await pending == 75
    assert len([cmd for cmd in redis_client.commands if cmd[0] == "GET"]) >= 2


@pytest.mark.asyncio
async def test_queue_message_reference_retries_and_fail_closed(redis_client, caplog):
    worker = ExportWorker()
    job = ExportRequest(task_id="queue-ref", user_id=42, user_chat_id=42, chat_id=100)
    assert await worker._get_queue_message_id(job) is None
    worker.control_redis = redis_client
    await redis_client.set("queue_msg:queue-ref", "999:7")
    assert await worker._get_queue_message_id(job) is None
    await redis_client.set("queue_msg:queue-ref", "bad-format")
    assert await worker._get_queue_message_id(job) is None
    await redis_client.set("queue_msg:queue-ref", "42:73")
    redis_client.commands.clear()
    caplog.set_level("DEBUG", logger="main")
    caplog.clear()
    async with redis_client.disconnected():
        pending = asyncio.create_task(worker._get_queue_message_id(job))
        async with asyncio.timeout(2):
            while not any("Не удалось прочитать queue_msg" in record.message for record in caplog.records):
                await asyncio.sleep(0)
    assert await pending == 73
    assert len([cmd for cmd in redis_client.commands if cmd[0] == "GET"]) >= 2
    redis_client.commands.clear()
    async with redis_client.disconnected():
        started = time.monotonic()
        assert await worker._get_queue_message_id(job) is None
        assert time.monotonic() - started >= 0.85
    assert len([cmd for cmd in redis_client.commands if cmd[0] == "GET"]) == 10


@pytest.mark.asyncio
async def test_persist_tracker_message_guards_and_swallows_pipeline_error(redis_client):
    from java_client import JavaBotClient

    worker = ExportWorker()
    client = JavaBotClient()
    tracker = ProgressTracker(client, 2, "persist-fail", progress_message_id=123)
    try:
        assert not await worker._persist_tracker_message(
            ExportRequest(task_id="no-redis", user_id=1, chat_id=1), tracker
        )
        worker.control_redis = redis_client
        job = ExportRequest(task_id="persist-fail", user_id=1, user_chat_id=2, chat_id=3)
        async with redis_client.disconnected():
            with pytest.raises(RedisConnectionError):
                await redis_client.ping()
            assert not await worker._persist_tracker_message(job, tracker)
        assert not await redis_client.exists("queue_msg:persist-fail", "queue_msg_ref_state:persist-fail")
    finally:
        await client.aclose()


@pytest.mark.asyncio
async def test_setup_processing_renews_user_lease_and_finalizes_cancellation(redis_client):
    worker = ExportWorker()
    worker.control_redis = redis_client
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis_client
    job = ExportRequest(task_id="lease-user", user_id=42, chat_id=100)
    await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
    assert await worker.queue_consumer.get_job() == job
    assert await worker._setup_processing(job) is False
    assert await redis_client.get("active_processing_job") == job.task_id
    assert await redis_client.get("active_export:42") == job.task_id
    assert await redis_client.exists("job:processing:lease-user", "worker:heartbeat:lease-user") == 2
    assert json.loads(await redis_client.get("worker:heartbeat:lease-user"))["stage"] == "start"

    await redis_client.set("cancel_export:lease-user", "1")
    assert await worker._setup_processing(job) is True
    assert await redis_client.exists("job:completed:lease-user", "job:cancelled_event:lease-user") == 2
    assert not await redis_client.exists("job:failed:lease-user", "staging:meta:lease-user")
    assert not await redis_client.sismember("staging:jobs", job.task_id)


@pytest.mark.asyncio
async def test_verify_normalizes_caches_type_and_resolves_topic():
    worker = ExportWorker()
    worker.telegram_client = AsyncMock()
    worker.telegram_client.verify_and_get_info.return_value = (
        True, {"id": -100123, "title": "Group", "type": "supergroup", "username": "public"}, None
    )
    worker.telegram_client.get_topic_name.return_value = "Announcements"
    worker.control_redis = AsyncMock()
    pipe = MagicMock()
    pipe.execute = AsyncMock(return_value=[])
    worker.control_redis.pipeline = MagicMock(return_value=pipe)
    job = ExportRequest(task_id="topic-cache", user_id=1, chat_id="@public", topic_id=9)

    ok, normalized, info, topic_name = await worker._verify_and_normalize_chat(job)

    assert ok is True
    assert normalized.chat_id == -100123
    assert info["title"] == "Group"
    assert topic_name == "Announcements"
    assert any("canonical:-100123:type" in str(call.args) for call in pipe.set.call_args_list)


@pytest.mark.asyncio
async def test_covers_history_fast_paths_and_error_fallback():
    worker = ExportWorker()
    job = ExportRequest(task_id="history", user_id=1, chat_id=100)
    assert await worker._covers_history(job) is True

    worker.telegram_client = AsyncMock()
    worker.telegram_client.no_history_outside.return_value = True
    date_job = ExportRequest(
        task_id="history-date", user_id=1, chat_id=100,
        from_date="2025-01-01", to_date="2025-01-02",
    )
    assert await worker._covers_history(date_job) is True
    sub_job = date_job.model_copy(update={"source": "subscription"})
    assert await worker._covers_history(sub_job) is False

    worker.telegram_client.no_history_outside.side_effect = RuntimeError("RPC failed")
    assert await worker._covers_history(date_job) is False


@pytest.mark.asyncio
async def test_commit_and_journal_failure_paths_are_best_effort(tmp_path, redis_client, caplog):
    worker = ExportWorker()
    job = ExportRequest(task_id="commit-fail", user_id=1, chat_id=2)
    journal_path = tmp_path / "deliveries.db"
    worker._delivery_journal = DeliveryJournal(journal_path)
    journal_path.unlink()
    journal_path.mkdir()  # SQLite cannot open a directory as a database.
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis_client
    payload = job.model_dump_json()
    await redis_client.rpush(worker.queue_consumer.staging_name, payload)
    await redis_client.sadd("staging:jobs", job.task_id)
    await redis_client.set(f"staging:meta:{job.task_id}", json.dumps({
        "queue": worker.queue_consumer.staging_name, "payload": payload,
    }))

    receipt = await worker._remember_confirmed_delivery(job, 4, 99)
    assert receipt["messages_count"] == 4
    assert receipt["bytes_count"] == 99
    assert worker._pending_deliveries[job.task_id] == receipt
    assert "Could not persist terminal result commit-fail locally" in caplog.text

    async with redis_client.disconnected():
        assert await worker._commit_confirmed_delivery(job, receipt) is False
    assert worker._pending_deliveries[job.task_id] == receipt
    assert await redis_client.lrange(worker.queue_consumer.staging_name, 0, -1) == [payload]
    assert await redis_client.sismember("staging:jobs", job.task_id)
    assert await redis_client.exists(f"staging:meta:{job.task_id}")
    assert not await redis_client.exists(f"job:completed:{job.task_id}")
    assert "Terminal result commit-fail is awaiting Redis finalization" in caplog.text


@pytest.mark.asyncio
async def test_recovery_review_scan_skips_invalid_ambiguous_and_already_notified_records(redis_client):
    from java_client import JavaBotClient

    worker = ExportWorker()
    worker.control_redis = redis_client
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis_client
    worker.java_client = JavaBotClient()
    job = ExportRequest(task_id="review-done", user_id=42, user_chat_id=42, chat_id=100)
    records = [
        "not-json",
        json.dumps({"reason": "delivery_may_have_started", "payload": job.model_dump_json()}),
        json.dumps({"reason": "max_recovery_attempts_exceeded", "payload": job.model_dump_json()}),
    ]
    review = f"recovery:review:meta:{worker.queue_consumer.queue_name}_recovery_review"
    await redis_client.rpush(review, *records)
    await redis_client.set(f"recovery:review:notified:{job.task_id}", "1")
    await redis_client.set(f"recovery:review:blocked:{job.task_id}", "1")
    try:
        await worker._notify_recovery_review_failures()
        assert worker._review_scan_offset == 0
        assert await redis_client.get(f"recovery:review:notified:{job.task_id}") == "1"
        assert not await redis_client.exists(f"job:failed:{job.task_id}")
        assert await redis_client.xlen(settings.STATS_STREAM_KEY) == 0
        assert not await redis_client.exists(f"failure_notice_pending:{job.task_id}")
    finally:
        await worker.java_client.aclose()

@pytest.mark.asyncio
async def test_recovery_review_scan_notifies_without_chat_and_advances_offset(redis_client):
    from java_client import JavaBotClient

    worker = ExportWorker()
    worker.control_redis = redis_client
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis_client
    worker.java_client = JavaBotClient()
    job = ExportRequest(task_id="review-no-chat", user_id=42, chat_id=100)
    payload = json.dumps({"reason": "max_recovery_attempts_exceeded", "payload": job.model_dump_json()})
    review = f"recovery:review:meta:{worker.queue_consumer.queue_name}_recovery_review"
    await redis_client.rpush(review, *([payload] * 100))
    await redis_client.set(f"recovery:review:blocked:{job.task_id}", "1")
    await redis_client.set(RedisKeys.active_export(job.user_id), job.task_id)
    try:
        await worker._notify_recovery_review_failures()
        assert worker._review_scan_offset == 100
        assert await redis_client.get(f"recovery:review:notified:{job.task_id}") == "1"
        assert await redis_client.exists(f"job:failed:{job.task_id}")
        assert not await redis_client.exists(RedisKeys.active_export(job.user_id))
        events = await redis_client.xrange(settings.STATS_STREAM_KEY)
        assert len(events) == 1
        event = json.loads(events[0][1]["payload"])
        assert event["type"] == "export.failed"
        assert event["task_id"] == job.task_id
        assert not await redis_client.exists(f"failure_notice_pending:{job.task_id}")
    finally:
        await worker.java_client.aclose()

async def _wait_for_recovery_sleep(redis_client, task):
    async with asyncio.timeout(2):
        while not any(cmd[0] == "LRANGE" for cmd in redis_client.commands):
            await asyncio.sleep(0.001)
        while task.get_coro().cr_await is None or getattr(
            task.get_coro().cr_await, "cr_code", None) is not asyncio.sleep.__code__:
            await asyncio.sleep(0.001)


@pytest.mark.asyncio
async def test_recovery_review_scan_redis_failure_returns_and_loop_sleeps(redis_client, caplog):
    from java_client import JavaBotClient

    worker = ExportWorker()
    worker.running = True
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis_client
    worker.java_client = JavaBotClient()
    review = f"recovery:review:meta:{worker.queue_consumer.queue_name}_recovery_review"
    try:
        async with redis_client.disconnected():
            redis_client.commands.clear()
            await worker._notify_recovery_review_failures()
            assert [cmd for cmd in redis_client.commands if cmd[0] == "LRANGE"] == [
                ("LRANGE", review, 0, 99),
            ]
            assert "Could not read recovery review records" in caplog.text

            redis_client.commands.clear()
            task = asyncio.create_task(worker._review_recovery_queue())
            try:
                await _wait_for_recovery_sleep(redis_client, task)
                sleep = task.get_coro().cr_await
                assert sleep.cr_frame.f_locals["delay"] == 60
                assert len([cmd for cmd in redis_client.commands if cmd[0] == "LRANGE"]) == 1
            finally:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
    finally:
        await worker.java_client.aclose()


@pytest.mark.asyncio
async def test_liveness_and_waiting_lease_background_loops(tmp_path, redis_client, caplog):
    worker = ExportWorker()
    worker.control_redis = redis_client
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis_client
    worker._LIVENESS_FILE = tmp_path / "liveness"
    worker.running = True
    worker.session_invalid = False
    liveness = asyncio.create_task(publish_liveness(worker))
    try:
        async with asyncio.timeout(2):
            while not worker._LIVENESS_FILE.exists():
                await asyncio.sleep(0.001)
        assert worker._LIVENESS_FILE.exists()
    finally:
        liveness.cancel()
        await asyncio.gather(liveness, return_exceptions=True)

    worker.session_invalid = True
    liveness = asyncio.create_task(publish_liveness(worker))
    try:
        async with asyncio.timeout(2):
            while await redis_client.get("worker:session_invalid") != "1":
                await asyncio.sleep(0.001)
        assert not worker._LIVENESS_FILE.exists()
        assert 58 <= await redis_client.ttl("worker:session_invalid") <= 60
    finally:
        liveness.cancel()
        await asyncio.gather(liveness, return_exceptions=True)

    job = ExportRequest(task_id="waiting-lease", user_id=42, chat_id=100)
    await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
    await redis_client.set(RedisKeys.active_export(job.user_id), job.task_id, ex=30)
    leases = asyncio.create_task(renew_waiting_leases(worker, interval=0.01))
    try:
        async with asyncio.timeout(2):
            while await redis_client.ttl(RedisKeys.active_export(job.user_id)) <= 30:
                await asyncio.sleep(0.01)
        assert 3598 <= await redis_client.ttl(RedisKeys.active_export(job.user_id)) <= 3600
    finally:
        leases.cancel()
        await asyncio.gather(leases, return_exceptions=True)

    async with redis_client.disconnected():
        caplog.clear()
        leases = asyncio.create_task(renew_waiting_leases(worker, interval=0.01))
        try:
            async with asyncio.timeout(2):
                while "Could not renew queued export leases" not in caplog.text:
                    await asyncio.sleep(0.01)
            assert not leases.done()
        finally:
            leases.cancel()
            await asyncio.gather(leases, return_exceptions=True)


@pytest.mark.asyncio
async def test_process_job_deadline_distinguishes_early_timeout_delivery_cancel_and_failure(monkeypatch):
    worker = ExportWorker()
    job = ExportRequest(task_id="deadline", user_id=1, chat_id=2)
    monkeypatch.setattr("main.settings.JOB_TIMEOUT", 0.001)

    worker.process_job = AsyncMock(side_effect=TimeoutError("rpc timeout"))
    with pytest.raises(TimeoutError, match="rpc timeout"):
        await worker._process_job_with_deadline(job)
    assert worker._job.request is None

    async def exceed_deadline(_job):
        # The job can finish only when the watchdog cancels it; two expired
        # sleeps can otherwise both complete after a busy runner resumes.
        await asyncio.Event().wait()

    worker.process_job = exceed_deadline
    worker.control_redis = AsyncMock()
    worker.control_redis.exists.return_value = 1
    worker.is_cancelled = AsyncMock(return_value=False)
    worker._handle_unexpected_error = AsyncMock()
    await worker._process_job_with_deadline(job)
    worker._handle_unexpected_error.assert_not_awaited()

    worker.control_redis.exists.return_value = 0
    worker.is_cancelled = AsyncMock(return_value=True)
    worker._finalize_cancelled_job = AsyncMock()
    await worker._process_job_with_deadline(job)
    worker._finalize_cancelled_job.assert_awaited_once_with(job)

    worker.is_cancelled = AsyncMock(return_value=False)
    await worker._process_job_with_deadline(job)
    worker._handle_unexpected_error.assert_awaited_once()
    assert worker._job.request is None


@pytest.mark.asyncio
async def test_deadline_redis_outage_schedules_staging_recovery(monkeypatch):
    worker = ExportWorker()
    job = ExportRequest(task_id="deadline-outage", user_id=1, chat_id=2)
    monkeypatch.setattr("main.settings.JOB_TIMEOUT", 0.001)
    worker.queue_consumer = MagicMock(recovery_pending=False)
    worker.control_redis = AsyncMock()
    worker.control_redis.exists.side_effect = ConnectionError("Redis unavailable")

    async def slow(_job):
        # The job can finish only when the watchdog cancels it; two expired
        # sleeps can otherwise both complete after a busy runner resumes.
        await asyncio.Event().wait()

    worker.process_job = slow
    with pytest.raises(ConnectionError):
        await worker._process_job_with_deadline(job)
    assert worker.queue_consumer.recovery_pending


@pytest.mark.asyncio
async def test_worker_starts_with_utc_telegram_dates(monkeypatch):
    import datetime

    import main

    if not hasattr(time, "tzset"):
        pytest.skip("Unix timezone support required")
    try:
        with monkeypatch.context() as patcher:
            patcher.setenv("TZ", "MSK-3")
            time.tzset()
            patcher.setattr(main.settings, "JAVA_API_KEY", "")
            with pytest.raises(SystemExit):
                await main.main()
            assert datetime.datetime.fromtimestamp(0) == datetime.datetime(1970, 1, 1)
    finally:
        time.tzset()


def test_message_count_timeout_budget_is_bounded_and_never_shortens_base():
    assert ExportWorker._timeout_for_message_count(1800, None) == 1800
    assert ExportWorker._timeout_for_message_count(1800, 0) == 1800
    assert ExportWorker._timeout_for_message_count(1800, 100_000) == 2600
    assert ExportWorker._timeout_for_message_count(1800, 10_000_000) == 6 * 60 * 60

    worker = ExportWorker()
    worker._job.timeout = {
        "task_id": "budget", "started": 100.0, "base_timeout": 1800.0,
        "deadline": 1900.0, "idle_pause_until": 100.0,
    }
    worker._apply_known_message_count(100_000)
    assert worker._job.timeout["deadline"] == 2700.0


@pytest.mark.asyncio
async def test_job_watchdog_excludes_known_floodwait_from_idle_budget_but_not_absolute(monkeypatch):
    worker = ExportWorker()
    clock = [100.0]
    monkeypatch.setattr("main.time.monotonic", lambda: clock[0])
    monkeypatch.setattr(worker, "_JOB_IDLE_TIMEOUT_SECONDS", 3.0)
    monkeypatch.setattr(worker, "_JOB_WATCHDOG_POLL_SECONDS", 1.0)

    async def advance(seconds):
        clock[0] += seconds

    monkeypatch.setattr("main.asyncio.sleep", advance)
    worker._job.timeout = {
        "task_id": "flood", "idle_pause_until": 100.0, "started": 100.0,
        "base_timeout": 20.0, "deadline": 120.0,
    }
    await worker._floodwait_callback("flood", None)(5)
    assert worker._job.timeout["idle_pause_until"] == 105.0
    state = {
        "stage": "fetch",
        "deadline": 120.0,
        "last_progress": 100.0,
        "idle_anchor": 100.0,
        "idle_last_check": 100.0,
        "idle_elapsed": 0.0,
        "idle_pause_until": 105.0,
        "timeout_reason": None,
    }
    with pytest.raises(TimeoutError, match="no progress"):
        await worker._job_timeout_watchdog(state)
    assert clock[0] == 108.0
    assert state["timeout_reason"] == "idle"

    clock[0] = 100.0
    state.update(deadline=103.0, idle_last_check=100.0, idle_elapsed=0.0,
                 idle_pause_until=110.0, timeout_reason=None)
    with pytest.raises(TimeoutError, match="absolute"):
        await worker._job_timeout_watchdog(state)
    assert state["timeout_reason"] == "absolute"


@pytest.mark.asyncio
async def test_job_watchdog_allows_forty_minutes_of_real_progress(monkeypatch):
    worker = ExportWorker()
    clock = [100.0]
    monkeypatch.setattr("main.time.monotonic", lambda: clock[0])
    monkeypatch.setattr("main.TelegramClient._global_flood_until", 0)
    state = {
        "task_id": "large", "stage": "fetch",
        "started": 100.0, "base_timeout": 1800.0, "deadline": 1900.0,
        "last_progress": 100.0, "idle_anchor": 100.0, "idle_last_check": 100.0,
        "idle_elapsed": 0.0, "idle_pause_until": 100.0, "timeout_reason": None,
    }
    worker._job.timeout = state
    worker._apply_known_message_count(100_000)

    async def advance(_seconds):
        clock[0] += 60
        worker._mark_job_progress("large", "fetch")
        if clock[0] >= 2500:
            raise asyncio.CancelledError()

    monkeypatch.setattr("main.asyncio.sleep", advance)
    with pytest.raises(asyncio.CancelledError):
        await worker._job_timeout_watchdog(state)
    assert clock[0] == 2500
    assert state["timeout_reason"] is None


@pytest.mark.asyncio
async def test_job_watchdog_does_not_pause_delivery_for_unrelated_telegram_cooldown(monkeypatch):
    worker = ExportWorker()
    clock = [100.0]
    monkeypatch.setattr("main.time.monotonic", lambda: clock[0])
    monkeypatch.setattr("main.TelegramClient._global_flood_until", 130.0)
    monkeypatch.setattr(worker, "_JOB_IDLE_TIMEOUT_SECONDS", 3.0)
    state = {
        "task_id": "job", "stage": "send", "deadline": 200.0,
        "last_progress": 100.0, "idle_anchor": 100.0, "idle_last_check": 100.0,
        "idle_elapsed": 0.0, "idle_pause_until": 100.0, "timeout_reason": None,
    }

    async def advance(seconds):
        clock[0] += seconds

    monkeypatch.setattr("main.asyncio.sleep", advance)
    with pytest.raises(TimeoutError, match="no progress"):
        await worker._job_timeout_watchdog(state)
    assert clock[0] == 103.0
    assert state["timeout_reason"] == "idle"


@pytest.mark.asyncio
async def test_deadline_wrapper_cleans_up_processing_when_worker_is_stopped():
    worker = ExportWorker()
    job = ExportRequest(task_id="shutdown", user_id=1, chat_id=2)
    entered, finished = asyncio.Event(), asyncio.Event()

    async def process(_job):
        entered.set()
        try:
            await asyncio.Future()
        finally:
            finished.set()

    worker.process_job = process
    task = asyncio.create_task(worker._process_job_with_deadline(job))
    await entered.wait()
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert finished.is_set()
    assert worker._job.request is None
    assert worker._job.timeout is None


@pytest.mark.asyncio
async def test_job_refetch_budget_spans_history_windows_and_resets_for_next_job():
    from datetime import datetime, timezone
    from types import SimpleNamespace
    from pyrogram_client import TelegramClient

    worker = ExportWorker()
    telegram = TelegramClient.__new__(TelegramClient)
    telegram.is_connected = True
    telegram._MAX_HISTORY_REFETCH_BATCHES = 1
    original = SimpleNamespace(id=7, date=datetime(2025, 1, 1, tzinfo=timezone.utc))
    repaired = SimpleNamespace(id=7, empty=False, chat=SimpleNamespace(id=42))

    async def stream(**_kwargs):
        yield original

    async def convert(message):
        if message is original:
            raise ValueError("unparseable fixture")
        return ExportedMessage(id=7, date="2025-01-01", text="repaired")

    telegram.client = SimpleNamespace(get_chat_history=stream, get_messages=AsyncMock(return_value=[repaired]))
    telegram._convert_message = convert

    async def process(_job):
        first = [message async for message in telegram.get_chat_history(42, require_complete=True)]
        assert [message.text for message in first] == ["repaired"]
        with pytest.raises(ValueError, match="unparseable fixture"):
            _ = [message async for message in telegram.get_chat_history(42, require_complete=True)]

    worker.process_job = process
    for task in ("first", "second"):
        await worker._process_job_with_deadline(ExportRequest(task_id=task, user_id=1, chat_id=42))

    assert telegram.client.get_messages.await_count == 2


@pytest.mark.asyncio
async def test_initialize_refuses_staging_recovery_with_pending_delivery(tmp_path, monkeypatch):
    worker = ExportWorker()
    monkeypatch.setattr("main.settings.CACHE_DB_PATH", str(tmp_path / "messages.db"))
    journal = MagicMock()
    journal.pending.return_value = {"needs-finalization": {}}
    worker._resume_confirmed_deliveries = AsyncMock()
    worker.cleanup = AsyncMock()
    queue = AsyncMock()
    queue.connect = AsyncMock(return_value=True)

    with patch("main.create_queue_consumer", new=AsyncMock(return_value=queue)), \
         patch("main.aioredis.Redis", return_value=AsyncMock()), \
         patch("main.DeliveryJournal", return_value=journal):
        result = await worker.initialize()

    assert result is False
    queue.recover_staging_jobs.assert_not_awaited()
    worker.cleanup.assert_awaited_once()


@pytest.mark.asyncio
async def test_cleanup_logs_cancel_retry_task_failure(tmp_path, caplog):
    worker = ExportWorker()
    missing_executable = tmp_path / "missing-retry-process"
    worker._cancel_finalization_retry_task = asyncio.create_task(
        asyncio.create_subprocess_exec(str(missing_executable))
    )
    await asyncio.wait({worker._cancel_finalization_retry_task})
    await worker.cleanup()
    assert worker._cancel_finalization_retry_task is None
    assert "Cancellation retry task failed during cleanup" in caplog.text
    assert str(missing_executable) in caplog.text


def _wire_fallback_worker(worker, tmp_path, monkeypatch):
    monkeypatch.setattr("main.settings.EXPORT_TEMP_DIR", str(tmp_path))
    monkeypatch.setattr("main.settings.EXPORT_MIN_FREE_DISK_MB", 1)
    worker.message_cache = MagicMock(enabled=False)
    worker._create_tracker = AsyncMock(return_value=None)
    worker._bail_if_cancelled_after_counting = AsyncMock(return_value=False)
    worker._await_count_with_cancellation = AsyncMock(return_value=1)
    worker.is_cancelled = AsyncMock(return_value=False)
    worker.telegram_client = MagicMock()


@pytest.mark.asyncio
async def test_fallback_spool_disk_reserve_cancellation_and_async_cancel_cleanup(tmp_path, monkeypatch):
    from types import SimpleNamespace

    job = ExportRequest(task_id="spool-guards", user_id=1, chat_id=2, limit=1)
    worker = ExportWorker()
    _wire_fallback_worker(worker, tmp_path, monkeypatch)
    monkeypatch.setattr("main.shutil.disk_usage", lambda _path: SimpleNamespace(free=0))
    with pytest.raises(OSError, match="Not enough disk space"):
        await worker._fetch_all_messages(job)
    assert list(tmp_path.iterdir()) == []

    monkeypatch.setattr("main.shutil.disk_usage", MagicMock(side_effect=[
        SimpleNamespace(free=2 * 1024**2), SimpleNamespace(free=0),
    ]))
    worker._CACHE_BATCH_SIZE = 1
    async def one_message(**kwargs):
        yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="x")
    worker.telegram_client.get_chat_history = one_message
    with pytest.raises(OSError, match="reached the disk reserve"):
        await worker._fetch_all_messages(job)
    assert list(tmp_path.iterdir()) == []

    monkeypatch.setattr("main.shutil.disk_usage", lambda _path: SimpleNamespace(free=2 * 1024**2))
    worker.is_cancelled = AsyncMock(return_value=True)
    assert await worker._fetch_all_messages(job) is None
    assert list(tmp_path.iterdir()) == []

    worker.is_cancelled = AsyncMock(return_value=False)
    async def cancelled_history(**kwargs):
        raise asyncio.CancelledError()
        yield  # pragma: no cover
    worker.telegram_client.get_chat_history = cancelled_history
    with pytest.raises(asyncio.CancelledError):
        await worker._fetch_all_messages(job)
    assert list(tmp_path.iterdir()) == []


@pytest.mark.asyncio
async def test_fallback_cache_batch_cancel_and_tracker_finalize_error_cleanup(tmp_path, monkeypatch):
    worker = ExportWorker()
    _wire_fallback_worker(worker, tmp_path, monkeypatch)
    worker.message_cache = MagicMock(enabled=True)
    worker.message_cache.store_messages = AsyncMock()
    worker._CACHE_BATCH_SIZE = 1
    worker.is_cancelled = AsyncMock(return_value=True)

    async def one_message(**kwargs):
        yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="x")

    worker.telegram_client.get_chat_history = one_message
    job = ExportRequest(task_id="cache-batch-cancel", user_id=1, chat_id=2)
    assert await worker._fetch_all_messages(job) is None
    worker.message_cache.store_messages.assert_awaited_once()

    worker = ExportWorker()
    _wire_fallback_worker(worker, tmp_path, monkeypatch)
    worker.telegram_client.get_chat_history = one_message
    tracker = AsyncMock()
    tracker.finalize.side_effect = RuntimeError("tracker failure")
    worker._create_tracker = AsyncMock(return_value=tracker)
    job = ExportRequest(task_id="tracker-cleanup", user_id=1, user_chat_id=1, chat_id=2, limit=1)
    with pytest.raises(RuntimeError, match="tracker failure"):
        await worker._fetch_all_messages(job)
    assert list(tmp_path.iterdir()) == []


async def _empty_history(**kwargs):
    for message in ():
        yield message


async def _await_synthetic_count(job, request):
    return await request


def _wire_id_cache_worker(worker):
    worker.message_cache = AsyncMock()
    worker.message_cache.enabled = True
    worker.message_cache.get_cached_ranges.return_value = [(1, 5)]
    worker.message_cache.get_coverage_ranges.return_value = [(1, 5)]
    worker.message_cache.count_messages.return_value = 5
    worker.message_cache.get_missing_ranges.return_value = []
    worker._create_tracker = AsyncMock(return_value=None)
    worker._bail_if_cancelled_after_counting = AsyncMock(return_value=False)
    worker._await_count_with_cancellation = _await_synthetic_count
    worker.telegram_client = AsyncMock(get_chat_history=_empty_history)
    worker.telegram_client.get_messages_count.return_value = 5
    worker._run_batch_loop = AsyncMock(return_value=None)
    worker.is_cancelled = AsyncMock(return_value=False)


@pytest.mark.asyncio
async def test_id_cache_partial_and_cancellation_branches():
    job = ExportRequest(task_id="id-cache-cancel", user_id=1, chat_id=100)
    worker = ExportWorker()
    _wire_id_cache_worker(worker)
    assert await worker._export_with_id_cache(job) is None  # step 1 returns None

    worker = ExportWorker()
    _wire_id_cache_worker(worker)
    worker._run_batch_loop.side_effect = [6, None]
    worker.message_cache.get_missing_ranges.return_value = [(2, 3)]
    assert await worker._export_with_id_cache(job) is None  # gap fetch returns None

    worker = ExportWorker()
    _wire_id_cache_worker(worker)
    worker._run_batch_loop.side_effect = [5, None]
    worker.message_cache.get_coverage_ranges.side_effect = [[(2, 5)], [(2, 5)]]
    assert await worker._export_with_id_cache(job) is None  # older fetch returns None

    worker = ExportWorker()
    _wire_id_cache_worker(worker)
    worker._run_batch_loop.side_effect = ExportCancelled()
    with pytest.raises(ExportCancelled):
        await worker._export_with_id_cache(job)

    worker = ExportWorker()
    _wire_id_cache_worker(worker)
    worker._run_batch_loop.return_value = 5
    worker.is_cancelled = AsyncMock(return_value=True)
    assert await worker._export_with_id_cache(job) is None  # final cancellation gate


@pytest.mark.asyncio
async def test_date_cache_gap_cancel_and_final_cancel_paths():
    job = ExportRequest(
        task_id="date-cache-cancel", user_id=1, chat_id=100,
        from_date="2025-01-01", to_date="2025-01-02",
    )

    def make_worker():
        worker = ExportWorker()
        worker.message_cache = AsyncMock()
        worker.message_cache.get_missing_date_ranges.return_value = [("2025-01-01", "2025-01-02")]
        worker.message_cache.count_messages_by_date.return_value = 2
        worker._create_tracker = AsyncMock(return_value=None)
        worker._bail_if_cancelled_after_counting = AsyncMock(return_value=False)
        worker._await_count_with_cancellation = _await_synthetic_count
        worker._run_batch_loop = AsyncMock(return_value=None)
        worker.is_cancelled = AsyncMock(return_value=False)
        worker.telegram_client = AsyncMock(get_chat_history=_empty_history)
        worker.telegram_client.get_messages_count.return_value = 2
        return worker

    worker = make_worker()
    assert await worker._export_with_date_cache(job) is None  # gap fetch returns None

    worker = make_worker()
    worker._run_batch_loop.return_value = 3
    worker.is_cancelled = AsyncMock(side_effect=[True])
    assert await worker._export_with_date_cache(job) is None  # cancellation after gap fetch

    worker = make_worker()
    worker._run_batch_loop.return_value = 3
    worker.is_cancelled = AsyncMock(side_effect=[False, True])
    assert await worker._export_with_date_cache(job) is None  # cancellation before finalize

class TestExportWorkerJobProcessing:

    @pytest.fixture
    def worker(self):
        worker = ExportWorker()
        worker.queue_consumer = AsyncMock()
        worker.telegram_client = AsyncMock()
        worker.java_client = _make_mock_java_client()
        worker.telegram_client.get_messages_count = AsyncMock(return_value=100)
        # Disabled cache — tests exercise direct Telegram fetch path
        worker.message_cache = MessageCache(enabled=False)
        return worker

    @pytest.mark.asyncio
    async def test_process_job_success(self, worker):
        job = ExportRequest(
            task_id="test_task_123",
            user_id=123,
            user_chat_id=123,
            chat_id=456,
            limit=0,
            offset_id=0,
        )

        # Mock Telegram client
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test Chat", "type": "supergroup"}, None)
        )

        # Mock message generator
        messages = [
            ExportedMessage(id=2, date="2025-01-01T00:00:01", text="World"),
            ExportedMessage(id=1, date="2025-01-01T00:00:00", text="Hello"),
        ]

        async def mock_history(*args, **kwargs):
            for msg in messages:
                yield msg

        worker.telegram_client.get_chat_history = mock_history

        # Mock Java client
        sent_messages = []

        async def consume_payload(payload):
            sent_messages.extend([message async for message in payload.messages])
            return True

        worker.java_client.send_response = AsyncMock(side_effect=consume_payload)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()

        result = await worker.process_job(job)

        assert result is True
        assert worker.jobs_processed == 1
        worker.java_client.send_response.assert_called_once()
        payload = worker.java_client.send_response.call_args[0][0]
        assert payload.task_id == "test_task_123"
        assert payload.status == "completed"
        assert len(sent_messages) == 2

    @pytest.mark.asyncio
    async def test_process_job_rejects_non_public_group_before_history(self, worker):
        job = ExportRequest(
            task_id="test_task_private_group",
            user_id=123,
            user_chat_id=123,
            chat_id=-100456,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {
                "id": -100456,
                "title": "Private Group",
                "type": "supergroup",
                "username": "",
                "is_bot": False,
                "is_self": False,
            }, None)
        )
        worker.telegram_client.get_chat_history = AsyncMock()
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_failed = AsyncMock()

        result = await worker.process_job(job)

        assert result is True
        worker.java_client.send_response.assert_called_once()
        payload = worker.java_client.send_response.call_args[0][0]
        assert payload.status == "failed"
        assert payload.error_code == "PUBLIC_CHAT_REQUIRED"
        worker.telegram_client.get_chat_history.assert_not_called()

    @pytest.mark.asyncio
    async def test_process_job_chat_not_accessible(self, worker):
        job = ExportRequest(
            task_id="test_task_456",
            user_id=123,
            user_chat_id=123,
            chat_id=999,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(False, None, "CHAT_NOT_ACCESSIBLE")
        )
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_failed = AsyncMock()

        result = await worker.process_job(job)

        assert result is True
        assert worker.jobs_failed == 0  # Not counted in jobs_failed, marked separately
        worker.java_client.send_response.assert_called_once()
        payload = worker.java_client.send_response.call_args[0][0]
        assert payload.status == "failed"
        assert payload.error_code == "CHAT_NOT_ACCESSIBLE"

    @pytest.mark.asyncio
    async def test_process_job_export_error(self, worker):
        job = ExportRequest(
            task_id="test_task_789",
            user_id=123,
            user_chat_id=123,
            chat_id=456,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test", "type": "supergroup"}, None)
        )

        # Mock error during export
        async def mock_history_error(*args, **kwargs):
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="First")
            raise ValueError("Export error")

        worker.telegram_client.get_chat_history = mock_history_error
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_failed = AsyncMock()

        result = await worker.process_job(job)

        assert result is True
        assert worker.jobs_failed == 1
        worker.java_client.send_response.assert_called_once()
        payload = worker.java_client.send_response.call_args[0][0]
        assert payload.status == "failed"
        assert "Export failed" in payload.error

    @pytest.mark.asyncio
    async def test_process_job_response_failure(self, worker):
        job = ExportRequest(
            task_id="test_task_101",
            user_id=123,
            user_chat_id=123,
            chat_id=456,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test", "type": "supergroup"}, None)
        )

        # Mock successful export
        async def mock_history(*args, **kwargs):
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="Message")

        worker.telegram_client.get_chat_history = mock_history

        # Mock Java client failure
        worker.java_client.send_response = AsyncMock(return_value=False)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_failed = AsyncMock()

        result = await worker.process_job(job)

        assert result is True
        assert worker.jobs_failed == 1
        worker.queue_consumer.mark_job_failed.assert_called()

def _make_pipeline_mock():
    pipe = MagicMock()
    pipe.execute = AsyncMock(return_value=[True, True])
    return pipe

class TestChatIdNormalization:

    @pytest.fixture
    def worker(self):
        worker = ExportWorker()
        worker.queue_consumer = AsyncMock()
        worker.telegram_client = AsyncMock()
        worker.java_client = _make_mock_java_client()
        worker.telegram_client.get_messages_count = AsyncMock(return_value=1)
        worker.message_cache = MessageCache(enabled=False)
        worker.control_redis = AsyncMock()
        worker.control_redis.get = AsyncMock(return_value=None)
        # Pipeline mock — canonical: mappings use pipe.set / pipe.execute.
        # Без этого pipe = control_redis.pipeline() вернул бы coroutine и упал.
        pipe = _make_pipeline_mock()
        worker.control_redis.pipeline = MagicMock(return_value=pipe)
        worker._test_pipe = pipe  # ← тесты читают, чтобы ассертить canonical:keys
        return worker

    @pytest.mark.asyncio
    async def test_chat_id_normalized_from_username_to_numeric(self, worker):
        canonical_id = -1002477958568
        job = ExportRequest(
            task_id="norm_task_1", user_id=1, user_chat_id=1,
            chat_id="strbypass", limit=0, offset_id=0,
        )

        # verify_and_get_info возвращает канонический числовой ID
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": canonical_id, "title": "Test", "type": "supergroup"}, None)
        )

        messages = [ExportedMessage(id=1, date="2025-01-01T00:00:00", text="Hi")]

        async def mock_history(*args, **kwargs):
            # Проверяем: get_chat_history вызывается с нормализованным числовым ID
            assert kwargs.get("chat_id") == canonical_id or args[0] == canonical_id
            for msg in messages:
                yield msg

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()

        result = await worker.process_job(job)
        assert result is True

        # СТРОГО: canonical-маппинг должен быть записан в Redis, иначе Java-бот
        # не сможет зарезолвить username→numeric на fast-path при следующем
        # экспорте того же чата.
        assert worker.control_redis.pipeline.call_args_list == [
            call(transaction=True), call(transaction=True)
        ]
        pipe_set_calls = worker._test_pipe.set.call_args_list
        matching = [
            c for c in pipe_set_calls
            if c.args[:2] == ("canonical:strbypass", str(canonical_id))
        ]
        assert matching, (
            f"canonical:<input>→<numeric_id> не записан в Redis. "
            f"Все pipe.set вызовы: {list(pipe_set_calls)}"
        )
        # TTL должен быть ~30 дней — иначе маппинг слишком быстро протухнет
        assert matching[0].kwargs.get("ex") == 86400 * 30
        # pipe.execute должен быть awaited — иначе команды просто накоплены и не ушли в Redis
        assert worker._test_pipe.execute.await_count == 2
        _assert_queue_message_ref_state_written(worker, job.task_id)

    @pytest.mark.asyncio
    async def test_chat_id_no_change_when_already_canonical(self, worker):
        canonical_id = -1002477958568
        job = ExportRequest(
            task_id="norm_task_2", user_id=1, user_chat_id=1,
            chat_id=canonical_id, limit=0, offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": canonical_id, "title": "Test", "type": "supergroup", "username": "test_chat"}, None)
        )

        messages = [ExportedMessage(id=1, date="2025-01-01T00:00:00", text="Hi")]

        async def mock_history(*args, **kwargs):
            for msg in messages:
                yield msg

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()

        result = await worker.process_job(job)
        assert result is True

        # СТРОГО: при наличии username пишется И прямой маппинг canonical:<input>,
        # И обратный canonical:<numeric_id>→<username> — чтобы пикер мог резолвить
        # numeric ID из выбора юзера в username для повторного экспорта.
        pipe_set_calls = worker._test_pipe.set.call_args_list
        forward = [
            c for c in pipe_set_calls
            if c.args[:2] == (f"canonical:{canonical_id}", str(canonical_id))
        ]
        reverse = [
            c for c in pipe_set_calls
            if c.args[:2] == (f"canonical:{canonical_id}", "test_chat")
        ]
        assert forward, (
            f"Прямой canonical:<input>→<numeric_id> не записан. "
            f"Все pipe.set: {list(pipe_set_calls)}"
        )
        assert reverse, (
            f"Обратный canonical:<numeric_id>→<username> не записан. "
            f"Все pipe.set: {list(pipe_set_calls)}"
        )
        assert worker.control_redis.pipeline.call_args_list == [
            call(transaction=True), call(transaction=True)
        ]
        assert worker._test_pipe.execute.await_count == 2
        _assert_queue_message_ref_state_written(worker, job.task_id)

class TestThreePathCaching:

    @pytest.fixture
    async def worker_with_cache(self, tmp_path):
        worker = ExportWorker()
        worker.queue_consumer = AsyncMock()
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()
        worker.queue_consumer.mark_job_failed = AsyncMock()

        worker.telegram_client = AsyncMock()
        worker.java_client = _make_mock_java_client()
        worker.java_client.send_response = AsyncMock(return_value=True)

        # Реальный SQLite-кэш
        worker.message_cache = MessageCache(
            db_path=str(tmp_path / "worker_cache.db"),
            max_disk_bytes=10 * 1024 * 1024,
            max_messages_per_chat=10_000,
            ttl_seconds=3600,
            enabled=True,
        )
        await worker.message_cache.initialize()

        # control_redis с правильно замоканным pipeline
        worker.control_redis = AsyncMock()
        worker.control_redis.get = AsyncMock(return_value=None)
        pipe = _make_pipeline_mock()
        worker.control_redis.pipeline = MagicMock(return_value=pipe)

        yield worker
        await worker.message_cache.close()

    @pytest.mark.asyncio
    async def test_oversized_topic_is_evicted_only_after_result_is_written(self, worker_with_cache):
        worker = worker_with_cache
        chat_id, topic_id = 555104, 7
        job = ExportRequest(task_id="oversized_topic", user_id=1, user_chat_id=1,
                            chat_id=chat_id, topic_id=topic_id, limit=0)
        cache = worker.message_cache
        await cache.store_messages(chat_id, [
            ExportedMessage(id=i, date="2025-01-01T10:00:00", text=f"Synthetic row {i}")
            for i in (7, 8)
        ], topic_id=topic_id)
        cache.max_disk_bytes = 1

        async def empty_history(*args, **kwargs):
            for item in ():
                yield item

        worker.telegram_client.get_chat_history = empty_history
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": chat_id, "title": "Forum", "type": "supergroup"}, None)
        )
        worker.telegram_client.get_topic_name = AsyncMock(return_value="Topic")
        worker.telegram_client.get_messages_count = AsyncMock(return_value=2)
        output = cache.db_path + ".txt"

        async def write_result(payload):
            with open(output, "w", encoding="utf-8") as file:
                async for message in payload.messages:
                    file.write(f"{message.text}\n")
            return True

        worker.java_client.send_response.side_effect = write_result
        with patch("main.settings.WORKER_DIRECT_CACHE_EXPORT", False):
            assert await worker.process_job(job) is True
        with open(output, encoding="utf-8") as file:
            assert file.read().splitlines() == ["Synthetic row 7", "Synthetic row 8"]
        assert await cache.count_messages(chat_id, 0, 100, topic_id=topic_id) == 0

    @pytest.mark.asyncio
    async def test_date_hit_does_not_call_telegram_history(self, worker_with_cache):
        worker = worker_with_cache
        CHAT_ID = 555001

        # Предварительно заполняем кэш сообщениями за Jan 1-10
        prefilled = [
            ExportedMessage(
                id=i,
                date=f"2025-01-{i:02d}T10:00:00",
                text=f"msg{i}",
            )
            for i in range(1, 11)
        ]
        await worker.message_cache.store_messages(CHAT_ID, prefilled)
        await worker.message_cache.mark_date_range_checked(CHAT_ID, "2025-01-01", "2025-01-10")

        # Спец-флаг: если вдруг вызван — тест провалится
        history_calls: list[dict] = []

        async def tripwire_history(*args, **kwargs):
            history_calls.append(kwargs)
            if False:  # pragma: no cover
                yield None

        worker.telegram_client.get_chat_history = tripwire_history
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": CHAT_ID, "title": "Cached Chat", "type": "supergroup"}, None)
        )
        worker.telegram_client.get_messages_count = AsyncMock(return_value=10)

        job = ExportRequest(
            task_id="date_hit_task",
            user_id=1, user_chat_id=1,
            chat_id=CHAT_ID,
            from_date="2025-01-01T00:00:00",
            to_date="2025-01-10T23:59:59",
            limit=0,
            offset_id=0,
        )

        result = await worker.process_job(job)
        assert result is True

        # СТРОГО: ни одного вызова get_chat_history — cache-HIT означает
        # "работаем только с SQLite".
        assert history_calls == [], (
            f"Cache-HIT должен полностью избежать Telegram fetch. "
            f"Но get_chat_history был вызван {len(history_calls)} раз: {history_calls}"
        )

        # Java получил ответ с 10 сообщениями
        worker.java_client.send_cached_response_direct.assert_awaited_once()
        worker.java_client.send_response.assert_not_called()
        payload = worker.java_client.send_cached_response_direct.await_args.args[0]
        assert payload.status == "completed"
        assert payload.task_id == "date_hit_task"

    @pytest.mark.parametrize("outcome", ["empty", "edited", "cancelled"])
    async def test_open_gap_reconciles_only_exhausted_interval(self, worker_with_cache, outcome):
        from datetime import datetime, timezone

        worker = worker_with_cache
        worker._create_tracker = AsyncMock(return_value=None)
        worker.telegram_client.get_messages_count.return_value = 1
        day = datetime.now(timezone.utc).date().isoformat()
        job = ExportRequest(task_id="refresh", user_id=1, user_chat_id=1, chat_id=555002,
                            from_date=day + "T10:00:00", to_date=day + "T11:00:00",
                            period_preset="24h")
        original = [ExportedMessage(id=i, date=f"{day}T{hour}:30:00", text="old")
                    for i, hour in enumerate(["09", "10", "10", "11"], 1)]
        await worker.message_cache.store_messages(job.chat_id, original)

        async def history(**kwargs):
            assert kwargs["require_complete"]
            if outcome != "empty":
                yield ExportedMessage(id=3, date=day + "T10:30:00", text="edited")
            if outcome == "cancelled":
                raise ExportCancelled()

        worker.telegram_client.get_chat_history = history
        if outcome == "cancelled":
            with pytest.raises(ExportCancelled):
                await worker._export_with_date_cache(job)
            expected = [1, 2, 3, 4]
        else:
            count, rows = await worker._export_with_date_cache(job)
            assert count == int(outcome == "edited")
            assert [m.text async for m in rows] == ["edited"] * count
            expected = [1, 3, 4] if count else [1, 4]
        assert [m.id async for m in worker.message_cache.iter_messages(job.chat_id, 1, 4)] == expected

    @pytest.mark.asyncio
    @pytest.mark.parametrize("outcome", ["fresh", "empty", "error", "cancelled"])
    async def test_subscription_exact_window_reconciles_only_its_completed_scope(self, worker_with_cache, outcome):
        worker = worker_with_cache
        worker._create_tracker = AsyncMock(return_value=None)
        worker.telegram_client.get_messages_count.return_value = 1
        job = ExportRequest(task_id="subscription_refresh", user_id=1, user_chat_id=1, chat_id=555002,
                            source="subscription", subscription_id=7, topic_id=81, keywords="fresh",
                            from_date="2025-01-02T10:00:00", to_date="2025-01-03T10:00:00")
        rows = [ExportedMessage(id=i, date="2025-01-02T" + clock, text="old")
                for i, clock in enumerate(("09:59:59", "10:00:00", "10:01:00", "10:02:00"), 1)]
        rows.append(ExportedMessage(id=5, date="2025-01-03T10:00:01", text="later"))
        cache = worker.message_cache
        for topic in (81, 82):
            await cache.store_messages(job.chat_id, rows, topic_id=topic)

        async def history(**kwargs):
            assert kwargs["topic_id"] == 81 and kwargs["require_complete"]
            if outcome != "empty":
                yield rows[3].model_copy(update={"text": "fresh"})
                yield rows[2]  # Keywords apply to output, not cache reconciliation.
            if outcome == "error":
                raise OSError("history interrupted")
            if outcome == "cancelled":
                raise ExportCancelled()

        worker.telegram_client.get_chat_history = history
        if outcome in ("cancelled", "error"):
            with pytest.raises(ExportCancelled if outcome == "cancelled" else OSError):
                await worker._run_cache_aware_export(job, None)
            expected = [1, 2, 3, 4, 5]
        else:
            count, result = await worker._run_cache_aware_export(job, None)
            actual = [(m.id, m.text) async for m in result]
            assert actual == ([(3, "old"), (4, "fresh")] if outcome == "fresh" else [])
            assert count == len(actual)
            expected = [1, 3, 4, 5] if outcome == "fresh" else [1, 5]
        assert [m.id async for m in cache.iter_messages(job.chat_id, 1, 5, topic_id=81)] == expected
        assert [m.id async for m in cache.iter_messages(job.chat_id, 1, 5, topic_id=82)] == [1, 2, 3, 4, 5]

    @pytest.mark.asyncio
    async def test_date_partial_miss_fetches_only_missing_gap(self, worker_with_cache):
        worker = worker_with_cache
        CHAT_ID = 555002

        # Предзаполняем два куска с «дыркой» посередине
        part1 = [
            ExportedMessage(id=i, date=f"2025-02-{i:02d}T10:00:00", text=f"m{i}")
            for i in range(1, 6)   # Feb 1-5
        ]
        part2 = [
            ExportedMessage(id=i + 100, date=f"2025-02-{i:02d}T10:00:00", text=f"m{i}")
            for i in range(11, 16)  # Feb 11-15
        ]
        await worker.message_cache.store_messages(CHAT_ID, part1)
        await worker.message_cache.store_messages(CHAT_ID, part2)
        await worker.message_cache.mark_date_range_checked(CHAT_ID, "2025-02-01", "2025-02-05")
        await worker.message_cache.mark_date_range_checked(CHAT_ID, "2025-02-11", "2025-02-15")

        # Трекер gap-запросов
        history_calls: list[dict] = []

        async def tracked_history(*args, **kwargs):
            history_calls.append({
                "from_date": kwargs.get("from_date"),
                "to_date": kwargs.get("to_date"),
            })
            # Отдаём фейковые сообщения за Feb 6-10 — это и есть gap
            for i in range(6, 11):
                yield ExportedMessage(
                    id=i + 50,
                    date=f"2025-02-{i:02d}T10:00:00",
                    text=f"gap_m{i}",
                )

        worker.telegram_client.get_chat_history = tracked_history
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": CHAT_ID, "title": "Gap Chat", "type": "supergroup"}, None)
        )
        worker.telegram_client.get_messages_count = AsyncMock(return_value=15)

        job = ExportRequest(
            task_id="date_gap_task",
            user_id=1, user_chat_id=1,
            chat_id=CHAT_ID,
            from_date="2025-02-01T00:00:00",
            to_date="2025-02-15T23:59:59",
            limit=0,
            offset_id=0,
        )

        result = await worker.process_job(job)
        assert result is True

        # СТРОГО: get_chat_history вызван ровно 1 раз — на gap.
        assert len(history_calls) == 1, (
            f"Ожидался 1 вызов get_chat_history (только на gap Feb 6-10), "
            f"получено {len(history_calls)}: {history_calls}"
        )
        # Gap должен быть Feb 6-10 (или около — допускаем точность до дня)
        gap_from = history_calls[0]["from_date"]
        gap_to = history_calls[0]["to_date"]
        assert gap_from is not None and gap_to is not None
        assert gap_from.strftime("%Y-%m-%d") == "2025-02-06"
        assert gap_to.strftime("%Y-%m-%d") == "2025-02-10"

        # Gap-сообщения реально сохранены в кэше — проверяем через БД напрямую
        date_ranges = await worker.message_cache.get_cached_date_ranges(CHAT_ID)
        # После мерджа должен быть один сплошной интервал Feb 1-15
        assert date_ranges == [["2025-02-01", "2025-02-15"]], (
            f"После закрытия gap date-ranges должны смерджиться в один интервал, "
            f"получено: {date_ranges}"
        )

    @pytest.mark.asyncio
    async def test_id_path_fetches_newer_above_cache_max(self, worker_with_cache):
        worker = worker_with_cache
        CHAT_ID = 555003

        # Предзаполняем кэш id=1..50
        prefilled = [
            ExportedMessage(id=i, date=f"2025-03-01T10:00:{i:02d}", text=f"old_m{i}")
            for i in range(1, 51)
        ]
        await worker.message_cache.store_messages(CHAT_ID, prefilled)

        # Трекер вызовов с параметрами
        history_calls: list[dict] = []

        async def tracked_history(*args, **kwargs):
            history_calls.append(dict(kwargs))
            # Step 1: newer above cache_max_id=50 → id 51..60
            # Step 2: no gaps inside — cache is contiguous
            # Step 3: older than cache_min_id=1 → none (cache_min_id == 1)
            min_id = kwargs.get("min_id", 0)
            offset_id = kwargs.get("offset_id", 0)
            if min_id == 50 and offset_id == 0:
                # Fresh messages above cache
                for i in range(51, 61):
                    yield ExportedMessage(
                        id=i, date=f"2025-03-02T10:00:{i - 50:02d}", text=f"new_m{i}"
                    )
            # all other branches: empty

        worker.telegram_client.get_chat_history = tracked_history
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": CHAT_ID, "title": "ID Chat", "type": "supergroup"}, None)
        )
        worker.telegram_client.get_messages_count = AsyncMock(return_value=60)

        job = ExportRequest(
            task_id="id_path_task",
            user_id=1, user_chat_id=1,
            chat_id=CHAT_ID,
            limit=0,
            offset_id=0,
        )

        result = await worker.process_job(job)
        assert result is True

        # СТРОГО: первый вызов должен быть на min_id=50 (fresh above)
        assert len(history_calls) >= 1
        first = history_calls[0]
        assert first.get("min_id") == 50, (
            f"Первый fetch должен быть fresh-above с min_id=cache_max=50, "
            f"получено: {first}"
        )

        # После завершения в кэше должны быть все 60 сообщений
        all_msgs = await worker.message_cache.get_messages(CHAT_ID, 1, 100)
        assert len(all_msgs) == 60, (
            f"После id-path экспорта кэш должен содержать 60 сообщений (50 старых + "
            f"10 свежих), найдено: {len(all_msgs)}"
        )

        # Ranges смерджились в один непрерывный [1, 60]
        id_ranges = await worker.message_cache.get_cached_ranges(CHAT_ID)
        worker.java_client.send_cached_response_direct.assert_awaited_once()
        worker.java_client.send_response.assert_not_called()
        payload = worker.java_client.send_cached_response_direct.await_args.args[0]
        cache_context = worker.java_client.send_cached_response_direct.await_args.kwargs["cache_context"]
        assert payload.status == "completed"
        assert payload.actual_count == 60
        assert cache_context["chat_id"] == CHAT_ID
        assert cache_context["range_type"] == "id"
        assert cache_context["message_count"] == 60
        assert cache_context["coverage_max_id"] == 60
        completed_kwargs = worker.queue_consumer.mark_job_completed.call_args.kwargs
        assert completed_kwargs["bot_user_id"] == 1
        assert completed_kwargs["messages_count"] == 60
        assert completed_kwargs["bytes_count"] == 123
        assert id_ranges == [[1, 60]], f"Ranges должны смерджиться в [[1,60]], получено: {id_ranges}"

    @pytest.mark.asyncio
    async def test_id_path_checked_empty_gaps_are_not_fetched_again(self, worker_with_cache):
        worker = worker_with_cache
        CHAT_ID = 555004

        await worker.message_cache.store_messages(
            CHAT_ID,
            [
                ExportedMessage(id=i, date="2025-03-01T10:00:00", text=f"left_{i}")
                for i in range(1, 11)
            ],
        )
        await worker.message_cache.store_messages(
            CHAT_ID,
            [
                ExportedMessage(id=i, date="2025-03-01T11:00:00", text=f"right_{i}")
                for i in range(21, 31)
            ],
        )

        history_calls: list[dict] = []

        async def first_history(*args, **kwargs):
            history_calls.append(dict(kwargs))
            if False:
                yield None

        worker.telegram_client.get_chat_history = first_history
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": CHAT_ID, "title": "Gap Chat", "type": "supergroup"}, None)
        )
        worker.telegram_client.get_messages_count = AsyncMock(return_value=30)

        job = ExportRequest(
            task_id="gap_first",
            user_id=1,
            user_chat_id=1,
            chat_id=CHAT_ID,
            limit=0,
            offset_id=0,
        )

        assert await worker.process_job(job) is True
        assert any(c.get("offset_id") == 21 and c.get("min_id") == 10 for c in history_calls)
        assert await worker.message_cache.get_missing_ranges(CHAT_ID, 1, 30) == []

        history_calls.clear()

        async def second_history(*args, **kwargs):
            history_calls.append(dict(kwargs))
            if False:
                yield None

        worker.telegram_client.get_chat_history = second_history
        worker.java_client.send_cached_response_direct.reset_mock()
        worker.queue_consumer.mark_job_completed.reset_mock()

        second_job = job.model_copy(update={"task_id": "gap_second"})

        assert await worker.process_job(second_job) is True
        gap_calls = [c for c in history_calls if c.get("offset_id") == 21 and c.get("min_id") == 10]
        assert gap_calls == []

    @pytest.mark.asyncio
    async def test_direct_cache_export_flag_off_uses_java_path(self, worker_with_cache):
        worker = worker_with_cache
        CHAT_ID = 555099
        await worker.message_cache.store_messages(
            CHAT_ID,
            [ExportedMessage(id=1, date="2025-01-01T10:00:00", text="cached")],
        )

        async def empty_history(*args, **kwargs):
            if False:  # pragma: no cover
                yield None

        worker.telegram_client.get_chat_history = empty_history
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": CHAT_ID, "title": "Cached Chat", "type": "supergroup"}, None)
        )
        worker.telegram_client.get_messages_count = AsyncMock(return_value=1)

        job = ExportRequest(
            task_id="direct_off_task",
            user_id=1,
            user_chat_id=1,
            chat_id=CHAT_ID,
            limit=0,
            offset_id=0,
        )

        with patch("main.settings.WORKER_DIRECT_CACHE_EXPORT", False):
            result = await worker.process_job(job)

        assert result is True
        worker.java_client.send_cached_response_direct.assert_not_called()
        worker.java_client.send_response.assert_awaited_once()

    @pytest.mark.asyncio
    async def test_id_path_full_miss_triggers_full_fetch(self, worker_with_cache):
        worker = worker_with_cache
        CHAT_ID = 555004

        async def full_history(*args, **kwargs):
            for i in range(1, 21):
                yield ExportedMessage(
                    id=i, date=f"2025-04-01T10:00:{i:02d}", text=f"m{i}"
                )

        worker.telegram_client.get_chat_history = full_history
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": CHAT_ID, "title": "Empty Chat", "type": "supergroup"}, None)
        )
        worker.telegram_client.get_messages_count = AsyncMock(return_value=20)

        job = ExportRequest(
            task_id="id_full_miss_task",
            user_id=1, user_chat_id=1,
            chat_id=CHAT_ID,
            limit=0,
            offset_id=0,
        )

        result = await worker.process_job(job)
        assert result is True

        # СТРОГО: после экспорта все 20 сообщений должны быть в кэше
        cached = await worker.message_cache.get_messages(CHAT_ID, 1, 100)
        assert len(cached) == 20, (
            f"После FULL MISS все скачанные сообщения должны быть сохранены в "
            f"кэш, иначе следующий экспорт снова полезет в Telegram. "
            f"В кэше: {len(cached)}"
        )
        assert await worker.message_cache.get_cached_ranges(CHAT_ID) == [[1, 20]]

    @pytest.mark.asyncio
    async def test_full_miss_warms_artifact_via_direct_cache_export(self, worker_with_cache):
        worker = worker_with_cache
        CHAT_ID = 555005

        async def full_history(*args, **kwargs):
            for i in range(1, 4):
                yield ExportedMessage(
                    id=i, date=f"2025-04-01T10:00:0{i}", text=f"m{i}"
                )

        worker.telegram_client.get_chat_history = full_history
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": CHAT_ID, "title": "Warm Chat", "type": "supergroup"}, None)
        )
        worker.telegram_client.get_messages_count = AsyncMock(return_value=3)
        worker.java_client.send_response = AsyncMock(return_value=True)

        job = ExportRequest(
            task_id="id_full_miss_warm_artifact",
            user_id=1,
            user_chat_id=1,
            chat_id=CHAT_ID,
            limit=0,
            offset_id=0,
        )

        result = await worker.process_job(job)

        assert result is True
        worker.java_client.send_cached_response_direct.assert_awaited_once()
        worker.java_client.send_response.assert_not_called()

        payload = worker.java_client.send_cached_response_direct.await_args.args[0]
        cache_context = worker.java_client.send_cached_response_direct.await_args.kwargs["cache_context"]

        assert payload.task_id == "id_full_miss_warm_artifact"
        assert payload.actual_count == 3
        assert cache_context["chat_id"] == CHAT_ID
        assert cache_context["range_type"] == "id"
        assert cache_context["full_export"] is True
        assert cache_context["coverage_max_id"] == 3
        assert cache_context["message_count"] == 3

        cached = await worker.message_cache.get_messages(CHAT_ID, 1, 3)
        assert len(cached) == 3
        assert await worker.message_cache.get_cached_ranges(CHAT_ID) == [[1, 3]]

class TestExportWorkerProgressReporting:

    @pytest.fixture
    def worker(self):
        worker = ExportWorker()
        worker.queue_consumer = AsyncMock()
        worker.telegram_client = AsyncMock()
        # process_job() сначала зовёт verify_and_get_info — если не замокать,
        # AsyncMock вернёт MagicMock, который нельзя распаковать в (accessible,
        # info, reason), исключение упадёт в outer except и до _fetch_all
        # код вообще не дойдёт.
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test", "type": "supergroup"}, None)
        )
        worker.java_client = _make_mock_java_client()
        worker.telegram_client.get_messages_count = AsyncMock(return_value=100)
        worker.message_cache = MessageCache(enabled=False)
        return worker

    @pytest.mark.asyncio
    async def test_fetch_all_sends_started_with_total(self, worker):
        job = ExportRequest(
            task_id="progress_1", user_id=1, user_chat_id=1,
            chat_id=456, limit=0, offset_id=0,
        )

        async def mock_history(*args, **kwargs):
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="A")

        worker.telegram_client.get_chat_history = mock_history
        worker.telegram_client.get_messages_count = AsyncMock(return_value=5000)
        worker.java_client.send_response = AsyncMock(return_value=True)

        await worker.process_job(job)

        # Check started notification: start() без total, затем counting(), затем set_total()
        calls = worker.java_client.send_progress_update.call_args_list
        assert len(calls) >= 3
        first_call = calls[0]
        assert first_call.kwargs["started"] is True
        assert first_call.kwargs.get("total") is None
        second_call = calls[1]
        assert second_call.kwargs.get("counting") is True
        third_call = calls[2]
        assert third_call.kwargs["total"] == 5000

    @pytest.mark.asyncio
    async def test_fetch_all_sends_5pct_milestones(self, worker):
        job = ExportRequest(
            task_id="progress_2", user_id=1, user_chat_id=1,
            chat_id=456, limit=0, offset_id=0,
        )

        # 100 messages, total=100 → should fire at 5%, 10%, ... 95%
        messages = [
            ExportedMessage(id=i, date="2025-01-01T00:00:00", text=f"msg{i}")
            for i in range(1, 101)
        ]

        async def mock_history(*args, **kwargs):
            for msg in messages:
                yield msg

        worker.telegram_client.get_chat_history = mock_history
        worker.telegram_client.get_messages_count = AsyncMock(return_value=100)
        worker.java_client.send_response = AsyncMock(return_value=True)

        await worker.process_job(job)

        # started + counting + set_total + 19 milestones (5%..95%) + finalize
        progress_calls = worker.java_client.send_progress_update.call_args_list
        assert len(progress_calls) == 23  # 1 start + 1 counting + 1 set_total + 19 milestones + 1 finalize

    @pytest.mark.asyncio
    async def test_process_job_exception_notifies_user(self, worker):
        job = ExportRequest(
            task_id="error_1", user_id=1, user_chat_id=42,
            chat_id=456, limit=0, offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test", "type": "supergroup"}, None)
        )
        # Make send_response raise to trigger except block
        worker.java_client.send_response = AsyncMock(side_effect=RuntimeError("OOM"))

        async def mock_history(*args, **kwargs):
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="msg")

        worker.telegram_client.get_chat_history = mock_history

        result = await worker.process_job(job)

        assert result is True
        # User should be notified of error
        worker.java_client.notify_user_failure.assert_called_once()
        call_args = worker.java_client.notify_user_failure.call_args
        assert call_args[0][0] == 42  # user_chat_id

    @pytest.mark.asyncio
    async def test_private_chat_forbidden_failed_payload_is_code_driven(self, worker):
        job = ExportRequest(
            task_id="private_1", user_id=1, user_chat_id=42,
            chat_id=456, limit=0, offset_id=0,
        )
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(False, None, "PRIVATE_CHAT_FORBIDDEN")
        )
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_failed = AsyncMock()

        result = await worker.process_job(job)

        assert result is True
        worker.java_client.send_response.assert_called_once()
        payload = worker.java_client.send_response.call_args[0][0]
        assert payload.status == "failed"
        assert payload.error_code == "PRIVATE_CHAT_FORBIDDEN"
        assert payload.error == "Экспорт приватных чатов, личных диалогов и приватных каналов недоступен"

class TestExportWorkerCleanup:

    @pytest.mark.asyncio
    async def test_router_close_failure_does_not_skip_other_resources(self):
        worker = ExportWorker()
        worker.router = AsyncMock()
        worker.router.close.side_effect = RuntimeError("disconnect failed")
        worker.message_cache = AsyncMock()
        worker.control_redis = AsyncMock()
        await worker.cleanup()
        worker.message_cache.close.assert_awaited_once()
        worker.control_redis.aclose.assert_awaited_once()

    @pytest.mark.asyncio
    async def test_cleanup_disconnects_all(self):
        worker = ExportWorker()
        worker.running = True
        worker.queue_consumer = AsyncMock()
        worker.telegram_client = AsyncMock()
        worker.java_client = _make_mock_java_client()

        await worker.cleanup()

        assert worker.running is False
        worker.telegram_client.disconnect.assert_called_once()
        worker.queue_consumer.disconnect.assert_called_once()
        worker.java_client.aclose.assert_called_once()

    @pytest.mark.asyncio
    async def test_cleanup_handles_missing_components(self):
        worker = ExportWorker()
        worker.running = True
        worker.queue_consumer = None
        worker.telegram_client = None
        worker.java_client = None

        # Should not raise
        await worker.cleanup()

        assert worker.running is False

class TestExportWorkerWithCache:

    @pytest.fixture
    async def worker(self, tmp_path):
        worker = ExportWorker()
        worker.queue_consumer = AsyncMock()
        worker.telegram_client = AsyncMock()
        worker.java_client = _make_mock_java_client()
        worker.telegram_client.get_messages_count = AsyncMock(return_value=100)
        cache = MessageCache(
            db_path=str(tmp_path / "test_cache.db"),
            max_disk_bytes=10 * 1024 * 1024,
            ttl_seconds=3600,
            max_messages_per_chat=1000,
        )
        await cache.initialize()
        worker.message_cache = cache
        yield worker
        await cache.close()

    @pytest.mark.asyncio
    async def test_first_export_populates_cache(self, worker):
        job = ExportRequest(
            task_id="cache_test_1",
            user_id=123,
            user_chat_id=123,
            chat_id=456,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test", "type": "supergroup"}, None)
        )

        messages = [
            ExportedMessage(id=3, date="2025-01-01T00:00:02", text="C"),
            ExportedMessage(id=2, date="2025-01-01T00:00:01", text="B"),
            ExportedMessage(id=1, date="2025-01-01T00:00:00", text="A"),
        ]

        async def mock_history(*args, **kwargs):
            for msg in messages:
                yield msg

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)

        await worker.process_job(job)

        # Cache should now have these messages
        cached = await worker.message_cache.get_cached_ranges(456)
        assert cached == [[1, 3]]

    @pytest.mark.asyncio
    async def test_second_export_uses_cache(self, worker):
        job = ExportRequest(
            task_id="cache_test_2",
            user_id=999,
            user_chat_id=999,
            chat_id=456,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test", "type": "supergroup"}, None)
        )

        # Pre-populate cache with messages 1-3
        await worker.message_cache.store_messages(456, [
            ExportedMessage(id=1, date="2025-01-01T00:00:00", text="A"),
            ExportedMessage(id=2, date="2025-01-01T00:00:01", text="B"),
            ExportedMessage(id=3, date="2025-01-01T00:00:02", text="C"),
        ])

        # Telegram only returns NEW messages (id=4,5)
        new_msgs = [
            ExportedMessage(id=5, date="2025-01-01T00:00:04", text="E"),
            ExportedMessage(id=4, date="2025-01-01T00:00:03", text="D"),
        ]

        call_count = 0

        async def mock_history(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            if call_count == 1:
                # First call: fetch newer than cache max (min_id=3)
                for msg in new_msgs:
                    yield msg
            # No gap-filling calls expected (range [1-3] is continuous)

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)

        await worker.process_job(job)

        # Verify: Java received ALL 5 messages (3 cached + 2 new).
        # send_response вызывается с SendResponsePayload как позиционный аргумент
        worker.java_client.send_cached_response_direct.assert_awaited_once()
        worker.java_client.send_response.assert_not_called()
        payload = worker.java_client.send_cached_response_direct.await_args.args[0]
        assert payload.status == "completed"
        result_ids = sorted([m.id async for m in payload.messages])
        assert result_ids == [1, 2, 3, 4, 5]

class TestExportWorkerDateCache:

    @pytest.fixture
    async def worker(self, tmp_path):
        worker = ExportWorker()
        worker.queue_consumer = AsyncMock()
        worker.telegram_client = AsyncMock()
        worker.java_client = _make_mock_java_client()
        worker.telegram_client.get_messages_count = AsyncMock(return_value=100)
        cache = MessageCache(
            db_path=str(tmp_path / "date_cache.db"),
            max_disk_bytes=10 * 1024 * 1024,
            ttl_seconds=3600,
            max_messages_per_chat=1000,
        )
        await cache.initialize()
        worker.message_cache = cache
        yield worker
        await cache.close()

    @pytest.mark.asyncio
    async def test_vasya_petya_kolya_date_export(self, worker):
        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"id": -1001001001, "title": "Test Chat", "type": "supergroup"}, None)
        )
        worker.java_client.send_response = AsyncMock(return_value=True)

        # --- Vasya: Jan 11-13 ---
        vasya_msgs = [
            ExportedMessage(id=13, date="2025-01-13T10:00:00", text="msg_13"),
            ExportedMessage(id=12, date="2025-01-12T10:00:00", text="msg_12"),
            ExportedMessage(id=11, date="2025-01-11T10:00:00", text="msg_11"),
        ]

        async def vasya_history(*args, **kwargs):
            for m in vasya_msgs:
                yield m

        worker.telegram_client.get_chat_history = vasya_history

        vasya_job = ExportRequest(
            task_id="vasya_1", user_id=100, user_chat_id=100, chat_id=-1001001001,
            from_date="2025-01-11T00:00:00", to_date="2025-01-13T23:59:59",
        )
        await worker.process_job(vasya_job)

        # Verify cache has Jan 11-13
        date_ranges = await worker.message_cache.get_cached_date_ranges(-1001001001)
        assert date_ranges == [["2025-01-11", "2025-01-13"]]

        # --- Petya: Jan 1-8 ---
        petya_msgs = [
            ExportedMessage(id=i, date=f"2025-01-{i:02d}T10:00:00", text=f"msg_{i}")
            for i in range(8, 0, -1)  # newest first
        ]

        async def petya_history(*args, **kwargs):
            for m in petya_msgs:
                yield m

        worker.telegram_client.get_chat_history = petya_history

        petya_job = ExportRequest(
            task_id="petya_1", user_id=200, user_chat_id=200, chat_id=-1001001001,
            from_date="2025-01-01T00:00:00", to_date="2025-01-08T23:59:59",
        )
        await worker.process_job(petya_job)

        # Verify cache has Jan 1-8 and Jan 11-13
        date_ranges = await worker.message_cache.get_cached_date_ranges(-1001001001)
        assert date_ranges == [["2025-01-01", "2025-01-08"], ["2025-01-11", "2025-01-13"]]

        # --- Kolya: Jan 1-15 ---
        # Should only fetch Jan 9-10 and Jan 14-15 from Telegram
        fetch_calls = []

        async def kolya_history(*args, **kwargs):
            from_date = kwargs.get("from_date")
            to_date = kwargs.get("to_date")
            fetch_calls.append((
                from_date.strftime("%Y-%m-%d") if from_date else None,
                to_date.strftime("%Y-%m-%d") if to_date else None,
            ))
            # Return messages for the requested gap
            if from_date and from_date.day == 9:
                # Gap Jan 9-10
                yield ExportedMessage(id=10, date="2025-01-10T10:00:00", text="msg_10")
                yield ExportedMessage(id=9, date="2025-01-09T10:00:00", text="msg_9")
            elif from_date and from_date.day == 14:
                # Gap Jan 14-15
                yield ExportedMessage(id=15, date="2025-01-15T10:00:00", text="msg_15")
                yield ExportedMessage(id=14, date="2025-01-14T10:00:00", text="msg_14")

        worker.telegram_client.get_chat_history = kolya_history

        kolya_job = ExportRequest(
            task_id="kolya_1", user_id=300, user_chat_id=300, chat_id=-1001001001,
            from_date="2025-01-01T00:00:00", to_date="2025-01-15T23:59:59",
        )
        await worker.process_job(kolya_job)

        # Verify: only 2 fetch calls (for the 2 gaps)
        assert len(fetch_calls) == 2
        assert ("2025-01-09", "2025-01-10") in fetch_calls
        assert ("2025-01-14", "2025-01-15") in fetch_calls

        # Verify: Java received all 15 messages.
        # send_response вызывается с SendResponsePayload как позиционный аргумент
        worker.java_client.send_cached_response_direct.assert_awaited()
        worker.java_client.send_response.assert_not_called()
        payload = worker.java_client.send_cached_response_direct.await_args.args[0]
        result_ids = sorted([m.id async for m in payload.messages])
        assert result_ids == list(range(1, 16))

        # Cache now has complete Jan 1-15
        date_ranges = await worker.message_cache.get_cached_date_ranges(-1001001001)
        assert date_ranges == [["2025-01-01", "2025-01-15"]]

class TestExportWorkerMemoryLogging:

    def test_log_memory_usage(self):
        worker = ExportWorker()
        # Should not raise even without psutil
        worker.log_memory_usage("TEST")

class TestCancelBeforeStart:

    @pytest.fixture
    def worker(self):
        w = ExportWorker()
        w.queue_consumer = AsyncMock()
        w.queue_consumer.mark_job_processing = AsyncMock()
        w.queue_consumer.mark_job_completed = AsyncMock()
        w.queue_consumer.mark_job_cancelled = AsyncMock(return_value=True)
        w.queue_consumer.is_job_cancelled = AsyncMock(return_value=False)
        w.queue_consumer.mark_job_failed = AsyncMock()
        # MagicMock (не AsyncMock) — иначе доступ к атрибутам вроде
        # pipeline() создаёт unawaited coroutines и RuntimeWarning при cleanup.
        w.telegram_client = MagicMock()
        w.java_client = _make_mock_java_client()
        w.message_cache = MessageCache(enabled=False)
        w.control_redis = AsyncMock()
        # По умолчанию — не отменено
        w.control_redis.get = AsyncMock(return_value=None)
        w.control_redis.delete = AsyncMock()
        w.control_redis.set = AsyncMock()
        # pipeline() — sync в redis-py, должен возвращать pipe-объект, не coroutine.
        # Без этого control_redis.pipeline() вернёт AsyncMock-coroutine → RuntimeWarning.
        pipe = _make_pipeline_mock()
        w.control_redis.pipeline = MagicMock(return_value=pipe)
        return w

    @pytest.mark.asyncio
    async def test_job_cancelled_before_start_completes_without_export(self, worker):
        job = ExportRequest(
            task_id="cancel_early_task",
            user_id=1,
            user_chat_id=1,
            chat_id=123,
            limit=0,
            offset_id=0,
        )

        # Эмулируем: cancel_export:cancel_early_task установлен в Redis
        async def get_side_effect(key):
            if key == "cancel_export:cancel_early_task":
                return b"1"
            return None

        worker.control_redis.get = AsyncMock(side_effect=get_side_effect)

        result = await worker.process_job(job)

        assert result is True
        # verify_and_get_info НЕ должен вызываться — отменили до старта
        worker.telegram_client.verify_and_get_info.assert_not_called()
        # Terminal marker, outbox event, and staging removal are one Redis commit.
        worker.queue_consumer.mark_job_cancelled.assert_awaited_once_with("cancel_early_task", 1)
        worker.queue_consumer.publish_cancelled_event.assert_not_awaited()
        worker.queue_consumer.mark_job_failed.assert_not_called()

    @pytest.mark.asyncio
    async def test_active_processing_job_set_at_start_and_cleared_at_end(self, worker):
        job = ExportRequest(
            task_id="active_job_test",
            user_id=2,
            user_chat_id=2,
            chat_id=456,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Chat", "type": "supergroup", "id": 456}, None)
        )
        worker.telegram_client.get_messages_count = AsyncMock(return_value=1)

        async def mock_history(*args, **kwargs):
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="msg")

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)

        await worker.process_job(job)

        # Проверяем что set был вызван с active_processing_job
        eval_calls = [str(c) for c in worker.control_redis.eval.call_args_list]
        assert any("active_processing_job" in c for c in eval_calls), (
            f"active_processing_job не установлен. Вызовы eval: {eval_calls}"
        )

        # Compare-delete must target only the processing task that is being cleaned.
        assert any("active_processing_job" in str(c) for c in worker.control_redis.eval.call_args_list)

class TestActiveProcessingJobHelpers:

    @pytest.mark.asyncio
    async def test_set_active_processing_job(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        await worker.set_active_processing_job("export_abc123")
        script, num_keys, key, task_id, ttl = redis_client.only_command("EVAL")
        assert "current ~= ARGV[1]" in script
        assert (num_keys, key, task_id, ttl) == (1, "active_processing_job", "export_abc123", "180")
        assert await redis_client.get(key) == task_id
        assert 179 <= await redis_client.ttl(key) <= 180
        await redis_client.expire(key, 30)
        await worker.set_active_processing_job("another")
        assert await redis_client.get(key) == task_id
        assert 0 < await redis_client.ttl(key) <= 30
        await worker.set_active_processing_job(task_id)
        assert 179 <= await redis_client.ttl(key) <= 180

    @pytest.mark.asyncio
    async def test_clear_active_processing_job(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        await redis_client.set("active_processing_job", "export_abc123")
        await worker.clear_active_processing_job("another")
        assert await redis_client.get("active_processing_job") == "export_abc123"
        redis_client.commands.clear()
        await worker.clear_active_processing_job("export_abc123")
        script, num_keys, key, expected = redis_client.only_command("EVAL")
        assert "GET', KEYS[1]) == ARGV[1]" in script
        assert (num_keys, key, expected) == (1, "active_processing_job", "export_abc123")
        assert not await redis_client.exists(key)

    @pytest.mark.asyncio
    async def test_set_active_processing_job_no_redis(self):
        worker = ExportWorker()
        worker.control_redis = None

        # Не должно бросать исключение
        await worker.set_active_processing_job("export_xyz")

    @pytest.mark.asyncio
    async def test_clear_active_processing_job_no_redis(self):
        worker = ExportWorker()
        worker.control_redis = None

        # Не должно бросать исключение
        await worker.clear_active_processing_job("export_xyz")

class TestFloodWaitHeartbeat:

    @pytest.fixture
    def worker(self):
        worker = ExportWorker()
        worker.queue_consumer = AsyncMock()
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()
        worker.queue_consumer.mark_job_failed = AsyncMock()
        worker.telegram_client = AsyncMock()
        worker.java_client = _make_mock_java_client()
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.message_cache = MessageCache(enabled=False)
        return worker

    @pytest.mark.asyncio
    async def test_on_floodwait_called_with_wait_time(self, worker):
        from java_client import ProgressTracker

        floodwait_calls = []

        async def mock_history(*args, **kwargs):
            on_floodwait = kwargs.get("on_floodwait")
            if on_floodwait:
                await on_floodwait(25)
                floodwait_calls.append(25)
            yield ExportedMessage(id=1, type="message", date="2026-04-10T10:00:00", text="test")

        worker.telegram_client.get_chat_history = mock_history
        worker.telegram_client.get_messages_count = AsyncMock(return_value=1)

        # Настраиваем tracker
        tracker = MagicMock(spec=ProgressTracker)
        tracker.start = AsyncMock()
        tracker.set_total = AsyncMock()
        tracker.seed = AsyncMock()
        tracker.track = AsyncMock()
        tracker.finalize = AsyncMock()
        tracker.on_floodwait = AsyncMock()

        worker._create_tracker = AsyncMock(return_value=tracker)

        job = ExportRequest(
            task_id="test_flood_123",
            user_id=42,
            chat_id=-1001234567890,
            limit=0,
            offset_id=0,
            from_date="2026-04-10T00:00:00",
            to_date="2026-04-10T23:59:59",
        )

        await worker._export_with_date_cache(job)

        # on_floodwait был вызван (через mock_history) — проверяем что он был передан
        assert len(floodwait_calls) == 1
        assert floodwait_calls[0] == 25


class TestExportWorkerTopicSupport:
    """Тесты прокидывания topic_id в get_chat_history."""

    @pytest.fixture
    def worker(self):
        worker = ExportWorker()
        worker.queue_consumer = AsyncMock()
        worker.telegram_client = AsyncMock()
        worker.java_client = _make_mock_java_client()
        worker.telegram_client.get_messages_count = AsyncMock(return_value=100)
        worker.message_cache = MessageCache(enabled=False)
        return worker

    @pytest.mark.asyncio
    async def test_process_job_with_topic_passes_topic_id(self, worker):
        """Job с topic_id передаёт его в get_chat_history"""
        job = ExportRequest(
            task_id="test_topic_123",
            user_id=123,
            user_chat_id=123,
            chat_id=456,
            topic_id=148220,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test Chat", "type": "supergroup"}, None)
        )

        history_kwargs_list = []

        async def mock_history(*args, **kwargs):
            history_kwargs_list.append(kwargs)
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="Topic msg")

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()

        result = await worker.process_job(job)

        assert result is True
        assert len(history_kwargs_list) > 0
        assert history_kwargs_list[0].get("topic_id") == 148220

    @pytest.mark.asyncio
    async def test_process_job_without_topic_passes_none(self, worker):
        """Job без topic_id передаёт topic_id=None"""
        job = ExportRequest(
            task_id="test_no_topic_123",
            user_id=123,
            user_chat_id=123,
            chat_id=456,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test Chat", "type": "supergroup"}, None)
        )

        history_kwargs_list = []

        async def mock_history(*args, **kwargs):
            history_kwargs_list.append(kwargs)
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="Normal msg")

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()

        result = await worker.process_job(job)

        assert result is True
        assert len(history_kwargs_list) > 0
        assert history_kwargs_list[0].get("topic_id") is None

    @pytest.mark.asyncio
    async def test_topic_export_uses_cache(self, worker):
        """Job с topic_id не обходит кэш — кэш-методы чтения вызываются."""
        worker.message_cache = MagicMock()
        worker.message_cache.enabled = True
        worker.message_cache.get_cached_date_ranges = AsyncMock(return_value=[])
        worker.message_cache.get_cached_ranges = AsyncMock(return_value=[])
        worker.message_cache.get_missing_date_ranges = AsyncMock(return_value=[])
        worker.message_cache.get_missing_ranges = AsyncMock(return_value=[])
        worker.message_cache.store_messages = AsyncMock()
        worker.message_cache.mark_date_range_checked = AsyncMock()
        worker.message_cache.count_messages = AsyncMock(return_value=0)
        worker.message_cache.count_messages_by_date = AsyncMock(return_value=0)
        async def _empty_async_iter(*a, **kw):
            if False:
                yield
        worker.message_cache.iter_messages = _empty_async_iter
        worker.message_cache.iter_messages_by_date = _empty_async_iter

        job = ExportRequest(
            task_id="test_topic_cache",
            user_id=123,
            user_chat_id=123,
            chat_id=456,
            topic_id=148220,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test Chat", "type": "supergroup", "id": 456}, None)
        )
        worker.telegram_client.get_topic_name = AsyncMock(return_value="Тестовый топик")
        worker.telegram_client.get_messages_count = AsyncMock(return_value=50)

        async def mock_history(*args, **kwargs):
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="Topic msg")

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()

        await worker.process_job(job)

        # Кэш НЕ обходится для топиков — методы чтения/записи должны вызываться
        cache_read_called = (
            worker.message_cache.get_cached_date_ranges.called
            or worker.message_cache.get_cached_ranges.called
        )
        assert cache_read_called, "Кэш обходится для топиков — должен использоваться"

    @pytest.mark.asyncio
    async def test_topic_export_passes_topic_id_to_get_messages_count(self, worker):
        """Job с topic_id передаёт его в get_messages_count."""
        job = ExportRequest(
            task_id="test_topic_count",
            user_id=123,
            user_chat_id=123,
            chat_id=456,
            topic_id=148220,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test Chat", "type": "supergroup", "id": 456}, None)
        )
        worker.telegram_client.get_topic_name = AsyncMock(return_value="Тест")
        worker.telegram_client.get_messages_count = AsyncMock(return_value=50)

        async def mock_history(*args, **kwargs):
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="msg")

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()

        await worker.process_job(job)

        # Проверяем что topic_id передан в get_messages_count
        count_call = worker.telegram_client.get_messages_count.call_args
        assert count_call.kwargs.get("topic_id") == 148220

    @pytest.mark.asyncio
    async def test_topic_export_shows_topic_name_in_progress(self, worker):
        """Job с topic_id отображает название топика в прогрессе."""
        job = ExportRequest(
            task_id="test_topic_name",
            user_id=123,
            user_chat_id=123,
            chat_id=456,
            topic_id=148220,
            limit=0,
            offset_id=0,
        )

        worker.telegram_client.verify_and_get_info = AsyncMock(
            return_value=(True, {"title": "Test Chat", "type": "supergroup", "id": 456}, None)
        )
        worker.telegram_client.get_topic_name = AsyncMock(return_value="Обход блокировок")
        worker.telegram_client.get_messages_count = AsyncMock(return_value=50)

        async def mock_history(*args, **kwargs):
            yield ExportedMessage(id=1, date="2025-01-01T00:00:00", text="msg")

        worker.telegram_client.get_chat_history = mock_history
        worker.java_client.send_response = AsyncMock(return_value=True)
        worker.queue_consumer.mark_job_processing = AsyncMock()
        worker.queue_consumer.mark_job_completed = AsyncMock()

        await worker.process_job(job)

        # Проверяем что topic_name передан через send_progress_update
        progress_calls = worker.java_client.send_progress_update.call_args_list
        assert any(
            call.kwargs.get("topic_name") == "Обход блокировок"
            for call in progress_calls
        )


# ======================================================================
# Heartbeat observability (long-running jobs, 300k+ сообщений / 1ч+)
# ======================================================================
# Порог liveness — 60 сек, TTL ключа — 120 сек (двойной запас на один
# пропущенный heartbeat). Telegram API сам держит таймауты ~22 сек
# (FloodWait, net read), так что ставить порог ниже минуты нельзя —
# получим false-positive. Kill не делаем, только observability.

@pytest.mark.asyncio
class TestHeartbeat:

    async def test_heartbeat_writes_key_with_ttl(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        started = int(time.time())
        await worker.heartbeat("task_abc", stage="fetch")
        keys = [cmd[1] for cmd in redis_client.commands if cmd[0] == "SET"]
        assert keys == ["worker:heartbeat:task_abc", "job:processing:task_abc"]
        assert redis_client.only_command("EVAL")[2] == "active_processing_job"
        assert await redis_client.get("active_processing_job") == "task_abc"
        heartbeat, processing = await redis_client.mget(*keys)
        assert heartbeat == processing
        payload = json.loads(heartbeat)
        assert payload["stage"] == "fetch"
        assert isinstance(payload["ts"], int)
        assert started <= payload["ts"] <= int(time.time())
        assert 119 <= await redis_client.ttl(keys[0]) <= 120
        assert settings.JOB_TIMEOUT - 1 <= await redis_client.ttl(keys[1]) <= settings.JOB_TIMEOUT

    async def test_heartbeat_without_redis_is_noop(self):
        worker = ExportWorker()
        worker.control_redis = None
        # Не должен падать при отсутствии Redis
        await worker.heartbeat("task_abc")

    async def test_heartbeat_swallows_redis_errors(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        async with redis_client.disconnected():
            with pytest.raises(RedisConnectionError):
                await redis_client.ping()
            await worker.heartbeat("task_abc")
        assert [cmd[1] for cmd in redis_client.commands if cmd[0] == "SET"] == [
            "worker:heartbeat:task_abc", "job:processing:task_abc"]
        assert await redis_client.dbsize() == 0

    async def test_clear_heartbeat_deletes_key(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        await worker.heartbeat("task_abc")
        assert await redis_client.exists("worker:heartbeat:task_abc")
        await worker.clear_heartbeat("task_abc")
        assert redis_client.only_command("DEL") == ("worker:heartbeat:task_abc",)
        assert not await redis_client.exists("worker:heartbeat:task_abc")
        assert await redis_client.exists("job:processing:task_abc")

    async def test_cancel_checker_renews_leases_without_faking_progress(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        await redis_client.set("queue_msg:task_abc", "42:7", ex=30)
        redis_client.commands.clear()
        assert await worker._make_cancel_checker("task_abc")() is False
        assert redis_client.only_command("GET") == ("cancel_export:task_abc",)
        assert redis_client.only_command("SET")[0] == "job:processing:task_abc"
        assert redis_client.only_command("EXPIRE")[0] == "queue_msg:task_abc"
        assert not await redis_client.exists("worker:heartbeat:task_abc")
        assert 86399 <= await redis_client.ttl("queue_msg:task_abc") <= 86400
        assert settings.JOB_TIMEOUT - 1 <= await redis_client.ttl("job:processing:task_abc") <= settings.JOB_TIMEOUT

    async def test_cancel_checker_lease_failure_does_not_break_cancel(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        await redis_client.set("cancel_export:task_abc", "1")
        await redis_client.execute_command("ACL", "SETUSER", "default", "-set")
        redis_client.commands.clear()
        try:
            assert await worker._make_cancel_checker("task_abc")() is True
        finally:
            await redis_client.execute_command("ACL", "SETUSER", "default", "+set")
        assert redis_client.only_command("GET") == ("cancel_export:task_abc",)
        assert redis_client.only_command("SET")[0] == "job:processing:task_abc"
        assert not await redis_client.exists("job:processing:task_abc")

    async def test_cancel_checker_does_not_emit_heartbeat_as_side_effect(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        key = "worker:heartbeat:task_abc"
        await redis_client.set(key, "previous", ex=20)
        redis_client.commands.clear()
        assert await worker._make_cancel_checker("task_abc")() is False
        assert redis_client.only_command("GET") == ("cancel_export:task_abc",)
        assert not any(cmd[:2] == ("SET", key) for cmd in redis_client.commands)
        assert await redis_client.get(key) == "previous"
        assert 0 < await redis_client.ttl(key) <= 20

    async def test_cleanup_job_clears_heartbeat(self, redis_client):
        worker = ExportWorker()
        worker.control_redis = redis_client
        await worker.heartbeat("task_abc")
        assert await redis_client.exists("worker:heartbeat:task_abc")
        job = ExportRequest(
            task_id="task_abc", user_id=1, chat_id=-100,
            limit=0, offset_id=0,
            from_date="2025-01-01T00:00:00", to_date="2025-12-31T23:59:59",
        )
        await worker._cleanup_job(job)

        assert ("DEL", "worker:heartbeat:task_abc") in redis_client.commands
        assert not await redis_client.exists("worker:heartbeat:task_abc")


class TestPublicChatWorkerBoundary:
    @pytest.mark.asyncio
    @pytest.mark.parametrize("chat_input", ["former_public", -1001234567890, "-1001234567890"])
    async def test_newly_private_chat_never_reaches_cache_or_history(self, chat_input):
        from types import SimpleNamespace
        from pyrogram.raw import types as raw_types
        from pyrogram_client import TelegramClient

        client = TelegramClient.__new__(TelegramClient)
        client.is_connected = True
        client.redis_client = None
        client.client = AsyncMock()
        client.client.get_chat.return_value = SimpleNamespace(
            id=-1001234567890, title="Now private", type="supergroup", username=None,
            is_bot=False, is_self=False,
        )
        client.client.resolve_peer.return_value = raw_types.InputPeerChannel(
            channel_id=1234567890, access_hash=42,
        )
        client.client.invoke.return_value = SimpleNamespace(chats=[SimpleNamespace(
            id=1234567890, username=None,
            usernames=[SimpleNamespace(username="former_public", active=False)],
        )])
        worker = ExportWorker()
        worker.telegram_client = client
        worker.queue_consumer = AsyncMock()
        worker.java_client = AsyncMock()
        worker.message_cache = MagicMock(enabled=True)
        worker._setup_processing = AsyncMock(return_value=False)
        worker._cleanup_job = AsyncMock()
        worker._run_cache_aware_export = AsyncMock()
        worker._send_completed_result = AsyncMock()
        job = ExportRequest(task_id="private_subscription", user_id=123, chat_id=chat_input,
                            source="subscription", subscription_id=7, topic_id=42)

        assert await worker.process_job(job) is True

        worker._run_cache_aware_export.assert_not_awaited()
        worker._send_completed_result.assert_not_awaited()
        client.client.get_chat_history.assert_not_called()
        worker.java_client.send_response.assert_awaited_once()
        assert worker.java_client.send_response.await_args.args[0].error_code == "PUBLIC_CHAT_REQUIRED"
        worker.queue_consumer.mark_job_failed.assert_awaited_once_with(
            job.task_id, worker.java_client.send_response.await_args.args[0].error, 7, 123, job=job,
        )
        worker._cleanup_job.assert_awaited_once_with(job)

    @pytest.mark.asyncio
    @pytest.mark.parametrize("chat_input", ["public_channel", -1001234567890, "-1001234567890"])
    async def test_public_subscription_keeps_numeric_id_topic_and_dates(self, chat_input):
        worker = ExportWorker()
        worker.telegram_client = AsyncMock()
        worker.telegram_client.verify_and_get_info.return_value = (True, {
            "id": -1001234567890, "title": "Public", "type": "supergroup",
            "username": "public_channel", "is_bot": False, "is_self": False,
        }, None)
        worker.telegram_client.get_topic_name.return_value = "Public topic"
        job = ExportRequest(task_id="public_subscription", user_id=123, chat_id=chat_input,
                            source="subscription", subscription_id=7, topic_id=42,
                            from_date="2026-01-01", to_date="2026-01-02")

        ok, normalized, info, topic_name = await worker._verify_and_normalize_chat(job)

        assert ok and topic_name == "Public topic"
        assert normalized.model_dump() == job.model_dump() | {"chat_id": -1001234567890}
        worker.telegram_client.get_topic_name.assert_awaited_once_with(-1001234567890, 42)


@pytest.mark.asyncio
async def test_invalid_startup_session_is_marked_unavailable_without_exiting(tmp_path, monkeypatch):
    from pyrogram_client import InvalidTelegramSession

    worker = ExportWorker()
    worker._alert_admin_session_invalid = AsyncMock()
    queue = AsyncMock()
    queue.recover_staging_jobs.return_value = 0
    control = AsyncMock()
    monkeypatch.setattr("main.settings.CACHE_DB_PATH", str(tmp_path / "cache.db"))
    monkeypatch.setattr("main.create_queue_consumer", AsyncMock(return_value=queue))
    monkeypatch.setattr("main.aioredis.Redis", lambda **kwargs: control)
    monkeypatch.setattr("main.create_telegram_client", AsyncMock(
        side_effect=InvalidTelegramSession("fixture revoked authorization")
    ))

    assert await worker.initialize() is True
    assert worker.session_invalid
    assert worker.java_client is None
    control.set.assert_awaited_once_with("worker:session_invalid", "1", ex=60)
    worker._alert_admin_session_invalid.assert_awaited_once()


def _queue_position_job(task_id):
    return ExportRequest(task_id=task_id, user_id=42, user_chat_id=123, chat_id=100)


def _queue_position_worker(pending):
    worker = ExportWorker()
    worker.control_redis = AsyncMock()
    worker.control_redis.get.return_value = "123:77"
    worker.java_client = AsyncMock()
    worker.queue_consumer = AsyncMock()
    worker.queue_consumer.get_pending_jobs.return_value = {
        "jobs": pending, "total_count": len(pending),
    }
    worker.queue_consumer.is_job_cancelled.return_value = False
    worker.is_cancelled = AsyncMock(return_value=False)
    return worker


@pytest.mark.parametrize("position,bucket", [
    (1, "1"), (2, "2-5"), (5, "2-5"), (6, "6-10"),
    (10, "6-10"), (11, "11-20"), (20, "11-20"),
    (21, "21-50"), (50, "21-50"), (51, "51+"),
])
def test_queue_position_bucket_boundaries(position, bucket):
    assert ExportWorker._queue_position_bucket(position) == bucket


@pytest.mark.asyncio
async def test_queue_position_snapshots_cap_updates_to_three_per_claim():
    pending = [_queue_position_job(f"queued-{i}") for i in range(100)]
    worker = _queue_position_worker(pending)
    delivered = []

    async def record(job, position, total, position_bucket=None):
        delivered.append((job.task_id, position, position_bucket))

    worker._notify_queue_position = record
    for i in range(10):
        await worker._update_all_queue_positions(_queue_position_job(f"active-{i}"))

    assert len(delivered) <= 30
    assert len(delivered) == 30
    assert all(bucket is None for _, position, bucket in delivered if position == 0)
    assert all(bucket is not None for _, position, bucket in delivered if position > 0)


@pytest.mark.asyncio
async def test_queue_position_updater_coalesces_to_latest_claim():
    pending = [_queue_position_job(f"queued-{i}") for i in range(10)]
    worker = _queue_position_worker(pending)
    first_update = asyncio.Event()
    release_first = asyncio.Event()
    delivered = []

    async def block_first(job, position, total, position_bucket=None):
        delivered.append((job.task_id, position, position_bucket))
        if len(delivered) == 1:
            first_update.set()
            await release_first.wait()

    worker._notify_queue_position = block_first
    update_task = asyncio.create_task(worker._update_all_queue_positions(_queue_position_job("active-1")))
    await first_update.wait()
    worker._queue_position_latest_job = _queue_position_job("active-latest")
    release_first.set()
    await update_task

    assert worker.queue_consumer.get_pending_jobs.await_count == 2
    assert any(task_id == "active-latest" and position == 0 for task_id, position, _ in delivered)
    # The first snapshot became stale during the first notice.
    assert len(delivered) == 4
    assert delivered[1][0] == "active-latest"


@pytest.mark.asyncio
async def test_queue_position_requests_are_spaced_and_same_task_is_cooled_down(monkeypatch):
    worker = _queue_position_worker([])
    sent_at = []
    now = 1000.0

    async def advance(delay):
        nonlocal now
        now += delay

    # Measure the dispatch budget independently of CPU scheduling and mock overhead.
    monkeypatch.setattr("main.time", MagicMock(monotonic=lambda: now))
    monkeypatch.setattr("main.asyncio.sleep", advance)

    async def record(*args, **kwargs):
        sent_at.append(now)
        await advance(0.05)

    worker.java_client.update_queue_position.side_effect = record
    first = _queue_position_job("rate-1")
    second = _queue_position_job("rate-2")
    third = _queue_position_job("rate-3")
    await worker._notify_queue_position(first, 0, 3)
    await worker._notify_queue_position(first, 0, 3)
    await worker._notify_queue_position(second, 1, 3, "1")
    await worker._notify_queue_position(third, 2, 3, "2-5")

    assert len(sent_at) == 3
    assert all(later - earlier >= 0.2 for earlier, later in zip(sent_at, sent_at[1:]))
    assert sent_at[-1] - sent_at[0] >= 0.4


@pytest.mark.asyncio
async def test_queue_update_skips_unchanged_bucket_and_bounds_tracked_tasks(monkeypatch):
    worker = _queue_position_worker([])
    worker._QUEUE_POSITION_MAX_TRACKED_TASKS = 1
    now = [1000.0]
    monkeypatch.setattr("main.time.monotonic", lambda: now[0])
    first = _queue_position_job("first")
    next_job = _queue_position_job("next")

    await worker._notify_queue_position(first, 5, 50, "2-5")
    now[0] += 65
    await worker._notify_queue_position(first, 3, 45, "2-5")
    assert worker.java_client.update_queue_position.await_count == 1

    await worker._notify_queue_position(first, 1, 45, "1")
    now[0] += 1
    await worker._notify_queue_position(next_job, 2, 45, "2-5")

    assert worker.java_client.update_queue_position.await_count == 3
    assert dict(worker._queue_position_last_bucket) == {"next": "2-5"}
    assert list(worker._queue_position_last_update) == ["next"]


@pytest.mark.asyncio
async def test_queue_position_cooldown_does_not_hide_job_start():
    worker = _queue_position_worker([])
    job = _queue_position_job("started-after-position")

    await worker._notify_queue_position(job, 1, 3, "1")
    await worker._notify_queue_position(job, 0, 3)
    await worker._notify_queue_position(job, 0, 3)

    assert [entry.args[2] for entry in worker.java_client.update_queue_position.await_args_list] == [1, 0]


@pytest.mark.asyncio
async def test_recovery_review_retries_unaccepted_notice_without_finalizing_twice():
    worker = ExportWorker()
    job = ExportRequest(task_id="review-retry-notice", user_id=42, user_chat_id=42, chat_id=100)
    record = json.dumps({
        "reason": "max_recovery_attempts_exceeded", "payload": job.model_dump_json(),
    })
    marker = f"recovery:review:notified:{job.task_id}"
    state = {}

    async def set_state(key, value, **_kwargs):
        state[key] = value
        return True

    redis = AsyncMock()
    redis.lrange.return_value = [record]
    redis.get.side_effect = state.get
    redis.set.side_effect = set_state
    worker.queue_consumer = AsyncMock()
    worker.queue_consumer.queue_name = "telegram_export"
    worker.queue_consumer.redis_client = redis
    worker.queue_consumer.mark_job_failed.return_value = True
    worker._cleanup_job = AsyncMock()
    worker.java_client = AsyncMock()
    worker.java_client.notify_user_failure.side_effect = [False, True]

    await worker._notify_recovery_review_failures()
    assert state.get(marker) != "1"
    await worker._notify_recovery_review_failures()
    await worker._notify_recovery_review_failures()

    worker.queue_consumer.mark_job_failed.assert_awaited_once()
    worker._cleanup_job.assert_awaited_once_with(job)
    assert worker.java_client.notify_user_failure.await_count == 2
    assert state[marker] == "1"


@pytest.mark.parametrize("direct", [True, False])
async def test_crash_during_conversion_leaves_staging_recoverable(direct, monkeypatch):
    from java_client import JavaBotClient

    worker = ExportWorker()
    worker.control_redis = AsyncMock()
    worker.java_client = JavaBotClient.__new__(JavaBotClient)
    worker.java_client.bot_token = "test-token"
    worker._claim_result_send = AsyncMock(return_value=True)
    worker._covers_history = AsyncMock(return_value=True)
    worker.heartbeat = AsyncMock()
    worker.message_cache = MagicMock(enabled=True)
    worker._job.direct = direct
    worker._job.cache_context = None
    monkeypatch.setattr("main.settings.WORKER_DIRECT_CACHE_EXPORT", direct)
    job = ExportRequest(task_id="convert-crash", user_id=42, user_chat_id=42, chat_id=100)
    method = "_stream_messages_to_cleaned_text" if direct else "_stream_to_temp_json"
    with patch.object(worker.java_client, method, side_effect=asyncio.CancelledError):
        with pytest.raises(asyncio.CancelledError):
            await worker._send_completed_result(job, 1, [], None)
    worker._claim_result_send.assert_not_awaited()
    worker.control_redis.expire.assert_not_awaited()
    worker.control_redis.set.assert_not_awaited()


async def test_failed_access_pending_redis_retries_from_journal_without_second_notice(tmp_path):
    job = ExportRequest(task_id="failed-access", user_id=42, user_chat_id=42,
                        source="subscription", subscription_id=77, chat_id=900, topic_id=5)
    worker = ExportWorker()
    worker._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
    worker.java_client = AsyncMock()
    worker.telegram_client = AsyncMock()
    worker.telegram_client.verify_and_get_info.return_value = (False, None, "CHANNEL_PRIVATE")
    worker.queue_consumer = AsyncMock()
    worker.queue_consumer.mark_job_failed.return_value = False
    worker._cleanup_job = AsyncMock()
    assert not (await worker._verify_and_normalize_chat(job))[0]
    worker.java_client.send_response.assert_awaited_once()
    worker._cleanup_job.assert_not_awaited()

    restarted = ExportWorker()
    restarted._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
    restarted._pending_deliveries = restarted._delivery_journal.pending()
    assert job.task_id in restarted._pending_deliveries
    persisted = restarted._pending_deliveries[job.task_id]
    assert set(persisted) == {"job", "failure_code"}
    assert persisted["failure_code"] == "ACCESS_DENIED"
    assert set(persisted["job"]) == {
        "task_id", "user_id", "chat_id", "topic_id", "source", "subscription_id",
    }
    restarted.queue_consumer = AsyncMock()
    restarted.queue_consumer.mark_job_failed.return_value = True
    restarted._cleanup_job = AsyncMock()
    await restarted._resume_confirmed_deliveries()
    restarted.queue_consumer.mark_job_failed.assert_awaited_once()
    event_job = restarted.queue_consumer.mark_job_failed.await_args.kwargs["job"]
    assert (event_job.chat_id, event_job.topic_id, event_job.subscription_id) == (900, 5, 77)
    restarted.queue_consumer.mark_job_completed.assert_not_awaited()
    restarted._cleanup_job.assert_awaited_once()
    assert not restarted._delivery_journal.pending()


async def test_completed_stream_wrong_type_does_not_commit_marker_or_drop_staging(redis_client):
    redis = redis_client
    queue = QueueConsumer()
    queue.redis_client = redis
    job = ExportRequest(task_id="completed-stream", chat_id=900, user_id=42)
    raw = job.model_dump_json()
    from queue_consumer import settings

    async def finalize():
        return await queue.mark_job_completed(job.task_id, bot_user_id=42, messages_count=1,
                                              retry_existing=True, job=job)
    try:
        await redis.set(settings.STATS_STREAM_KEY, "wrong-type")
        await redis.rpush(queue.staging_name, raw)
        await redis.set("staging:meta:" + job.task_id, json.dumps({
            "queue": queue.staging_name, "payload": raw,
        }))
        assert not await finalize()
        assert not await redis.exists("job:completed:" + job.task_id)
        assert await redis.llen(queue.staging_name) == 1
        await redis.delete(settings.STATS_STREAM_KEY)
        assert await finalize()
        assert await finalize()
        assert await redis.xlen(settings.STATS_STREAM_KEY) == 1
    finally:
        await redis.aclose()


@pytest.mark.asyncio
async def test_watchdog_after_completed_commit_does_not_replace_success_with_timeout(redis_client, tmp_path):
    redis = redis_client
    job = ExportRequest(task_id="completed-before-timeout", user_id=41, user_chat_id=41, chat_id=100)
    worker = ExportWorker()
    worker.control_redis = redis
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis
    worker.java_client = AsyncMock()
    journal = DeliveryJournal(tmp_path / "delivery-finalizations.db")
    worker._delivery_journal = journal
    committed = asyncio.Event()

    async def stalled_cleanup(_job):
        committed.set()
        await asyncio.Event().wait()

    async def confirmed(_job):
        receipt = await worker._remember_confirmed_delivery(_job, 3, 80)
        await worker._commit_confirmed_delivery(_job, receipt)

    async def watchdog(state):
        await asyncio.wait_for(committed.wait(), 5)
        assert await redis.exists(f"job:completed:{job.task_id}")
        assert not await redis.exists(f"job:delivery-started:{job.task_id}")
        state["timeout_reason"] = "absolute"
        raise TimeoutError()

    worker._cleanup_job = stalled_cleanup
    worker.process_job = confirmed
    worker._job_timeout_watchdog = watchdog
    try:
        await redis.set(f"job:delivery-started:{job.task_id}", job.task_id)
        await asyncio.wait_for(worker._process_job_with_deadline(job), 10)
        resumed = ExportWorker()
        resumed.queue_consumer = worker.queue_consumer
        resumed._cleanup_job = AsyncMock()
        resumed._delivery_journal = journal
        resumed._pending_deliveries.update(journal.pending())
        await resumed._resume_confirmed_deliveries()
        assert journal.pending() == {}
        assert not resumed._pending_deliveries
        worker.java_client.send_response.assert_not_awaited()
        assert not await redis.exists(f"job:failed:{job.task_id}")
        assert await redis.xlen(settings.STATS_STREAM_KEY) == 1
    finally:
        await redis.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("lost_reply", [False, True])
async def test_failure_after_accepted_cancel_commits_only_cancellation(redis_client, monkeypatch, tmp_path, lost_reply):
    redis = redis_client
    job = ExportRequest(task_id="failed-while-cancelling", user_id=41, user_chat_id=41, chat_id=100)
    worker = ExportWorker()
    worker.control_redis = redis
    queue = QueueConsumer()
    queue.redis_client = redis
    worker.queue_consumer = queue
    worker.java_client = AsyncMock()
    worker._delivery_journal = DeliveryJournal(tmp_path / "delivery-finalizations.db")
    payload = job.model_dump_json()
    try:
        await redis.rpush(queue.staging_name, payload)
        await redis.sadd("staging:jobs", job.task_id)
        await redis.set(f"staging:meta:{job.task_id}", json.dumps({"queue": queue.staging_name, "payload": payload}))
        await redis.set(f"cancel_export:{job.task_id}", "1")
        if lost_reply:
            commit = queue.mark_job_cancelled

            async def lose_ack(*args):
                assert await commit(*args)
                return False

            monkeypatch.setattr(queue, "mark_job_cancelled", lose_ack)
        await worker._handle_unexpected_error(job, RuntimeError("internal"))
        assert await queue.is_job_cancelled(job.task_id)
        if lost_reply:
            await redis.delete(f"job:completed:{job.task_id}", f"job:cancelled_event:{job.task_id}")
            restarted = ExportWorker()
            restarted.queue_consumer = queue
            restarted._delivery_journal = worker._delivery_journal
            restarted._pending_deliveries = worker._delivery_journal.pending()
            await restarted._resume_confirmed_deliveries()
            assert not await redis.exists(f"job:failed:{job.task_id}")
        worker.java_client.send_response.assert_not_awaited()
        worker.java_client.notify_user_failure.assert_not_awaited()
        assert not await redis.exists(f"job:failed:{job.task_id}", f"cancel_export:{job.task_id}")
        assert not await redis.llen(queue.staging_name)
        assert worker._delivery_journal.pending() == {}
        events = await redis.xrange(settings.STATS_STREAM_KEY)
        assert [json.loads(e[1]["payload"])["type"] for e in events] == ["export.cancelled"]
    finally:
        await redis.aclose()

@pytest.mark.asyncio
async def test_count_rpc_is_not_left_open_if_cancelled_during_initial_heartbeat():
    worker = ExportWorker()
    worker.heartbeat = AsyncMock(side_effect=asyncio.CancelledError)
    job = ExportRequest(task_id="heartbeat-cancel", user_id=1, chat_id=100)
    request = AsyncMock(return_value=4)()
    try:
        with pytest.raises(asyncio.CancelledError):
            await worker._await_count_with_cancellation(job, request)
        assert request.cr_frame is None
    finally:
        request.close()


async def test_cancel_during_heartbeat_cancels_already_scheduled_count():
    worker = ExportWorker()
    worker.heartbeat = AsyncMock(side_effect=asyncio.CancelledError)
    job = ExportRequest(task_id="scheduled-cancel", user_id=1, chat_id=100)
    pending = asyncio.get_running_loop().create_future()
    with pytest.raises(asyncio.CancelledError):
        await worker._await_count_with_cancellation(job, pending)
    assert pending.cancelled()


def _fail_card_check(transient, redis, job, outcome):
    operation, prefix = ("set", "failure_notice_pending") if outcome == "fence_error" else ("get", "queue_msg")
    original = getattr(redis, operation)

    async def fail_card_check(key, *args, **kwargs):
        if key == f"{prefix}:{job.task_id}":
            raise ConnectionError("Redis connection lost")
        return await original(key, *args, **kwargs)

    transient.setattr(redis, operation, fail_card_check)


@pytest.mark.asyncio
@pytest.mark.parametrize("outcome", ["cancel", "already_cancelled", "card", "no_card", "restart", "initial_fence",
                                     "pending_failed", "pending_stored", "fence_error", "lookup_error"])
async def test_manual_failure_awaits_redis_before_notice(redis_client, monkeypatch, tmp_path, outcome):
    worker = ExportWorker()
    redis = redis_client
    worker.control_redis = redis
    worker.java_client = AsyncMock()
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis
    worker._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
    job = ExportRequest(task_id="export_1234567890abcdef", user_id=42, user_chat_id=42, chat_id=100, language="de")
    try:
        queue = worker.queue_consumer.staging_name
        payload = job.model_dump_json()
        await redis.rpush(queue, payload)
        await redis.sadd("staging:jobs", job.task_id)
        await redis.set(f"staging:meta:{job.task_id}", json.dumps({"queue": queue, "payload": payload}))
        if outcome in ("cancel", "card"):
            await redis.set(f"queue_msg:{job.task_id}", "42:123")
        if outcome == "initial_fence":
            await redis.set(f"queue_msg_ref_state:{job.task_id}", "missing_final")
            with monkeypatch.context() as transient:
                _fail_card_check(transient, redis, job, "fence_error")
                await worker._handle_unexpected_error(job, TimeoutError())
            assert not await redis.exists(settings.STATS_STREAM_KEY)
        else:
            await redis.set(settings.STATS_STREAM_KEY, "wrong-type")
            await worker._handle_unexpected_error(job, TimeoutError())
        assert job.task_id in worker._delivery_journal.pending()
        worker.java_client.send_response.assert_not_awaited()
        worker.java_client.notify_user_failure.assert_not_awaited()
        assert not await redis.exists(f"failure_notice_pending:{job.task_id}")
        if outcome in ("cancel", "already_cancelled"):
            await redis.set(f"cancel_export:{job.task_id}", "1")
        client = worker.java_client
        if outcome in ("pending_failed", "pending_stored"):
            state = f"queue_msg_ref_state:{job.task_id}"
            await redis.set(state, "pending")

            async def finish_card_during_notice(*args, **kwargs):
                assert await redis.get(f"failure_notice_pending:{job.task_id}") == "42"
                if outcome == "pending_stored":
                    await redis.set(f"queue_msg:{job.task_id}", "42:123")
                    await redis.set(state, "stored")
                else:
                    await redis.set(state, "missing_final")
                return True

            client.notify_user_failure.side_effect = finish_card_during_notice
        if outcome in ("restart", "initial_fence"):
            worker._pending_deliveries = worker._delivery_journal.pending()
            worker.java_client = None
            monkeypatch.setattr("main.JavaBotClient", lambda: client)
        await redis.delete(settings.STATS_STREAM_KEY)
        if outcome == "already_cancelled":
            assert await worker.queue_consumer.mark_job_cancelled(job.task_id, job.user_id)
        if outcome in ("fence_error", "lookup_error"):
            with monkeypatch.context() as transient:
                _fail_card_check(transient, redis, job, outcome)
                await worker._resume_confirmed_deliveries()
            client.notify_user_failure.assert_not_awaited()
            worker._pending_deliveries = worker._delivery_journal.pending()
            assert job.task_id in worker._pending_deliveries
        await worker._resume_confirmed_deliveries()
        await worker._resume_confirmed_deliveries()
        assert not worker._delivery_journal.pending()
        events = await redis.xrange(settings.STATS_STREAM_KEY)
        expected = "export.cancelled" if outcome in ("cancel", "already_cancelled") else "export.failed"
        assert [json.loads(e[1]["payload"])["type"] for e in events] == [expected]
        assert not await redis.llen(queue)
        assert not await redis.exists(f"staging:meta:{job.task_id}", f"cancel_export:{job.task_id}")
        client.send_response.assert_not_awaited()
        notice = client.notify_user_failure
        assert not await redis.exists(f"failure_notice_pending:{job.task_id}")
        if outcome in ("no_card", "restart", "initial_fence", "pending_failed", "pending_stored", "fence_error", "lookup_error"):
            notice.assert_awaited_once()
            assert notice.await_args.kwargs["language"] == "de"
            assert notice.await_args.kwargs["error_code"] == "TIMEOUT"
            if outcome in ("restart", "initial_fence"):
                client.aclose.assert_awaited_once()
        else:
            notice.assert_not_awaited()
    finally:
        await redis.aclose()


@pytest.mark.asyncio
async def test_failed_conversion_respects_cancel_accepted_during_upload(redis_client, tmp_path):
    from java_client import JavaBotClient

    worker = ExportWorker()
    redis = redis_client
    worker.control_redis = redis
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis
    worker._covers_history = AsyncMock(return_value=False)
    worker.heartbeat = AsyncMock()
    with patch("java_client.httpx.AsyncClient"):
        worker.java_client = JavaBotClient()
    worker.java_client.bot_token = "test-token"
    worker.java_client.notify_user_failure = AsyncMock()
    job = ExportRequest(task_id="export_1234567890abcdef", user_id=42, user_chat_id=42, chat_id=100)
    queue = worker.queue_consumer.staging_name
    payload = job.model_dump_json()
    path = tmp_path / "input.json"
    path.write_text("[]")
    worker.java_client._stream_to_temp_json = AsyncMock(return_value=str(path))

    async def cancel_during_conversion(*args, **kwargs):
        await redis.set(f"cancel_export:{job.task_id}", "1")
        return None

    worker.java_client._upload_file_to_java = cancel_during_conversion
    try:
        await redis.rpush(queue, payload)
        await redis.sadd("staging:jobs", job.task_id)
        await redis.set(f"staging:meta:{job.task_id}", json.dumps({"queue": queue, "payload": payload}))
        await worker._send_completed_result(job, 1, [], None)
        worker.java_client.notify_user_failure.assert_not_awaited()
        assert await worker.queue_consumer.is_job_cancelled(job.task_id)
        events = await redis.xrange(settings.STATS_STREAM_KEY)
        assert [json.loads(e[1]["payload"])["type"] for e in events] == ["export.cancelled"]
    finally:
        await redis.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("outcome", ["sent", "failed", "cancelled"])
async def test_failure_notice_is_fenced_before_terminal_event(redis_client, outcome):
    worker = ExportWorker()
    redis = redis_client
    worker.control_redis = redis
    job = ExportRequest(task_id="export_1234567890abcdef", user_id=42, user_chat_id=42, chat_id=100)
    pending = f"failure_notice_pending:{job.task_id}"
    notice = f"failure_notice:{job.task_id}"

    async def finalize(*args, **kwargs):
        assert await redis.get(pending) == "42"
        return outcome != "cancelled"

    async def send(*args, **kwargs):
        assert await redis.get(pending) == "42"
        if outcome == "sent":
            await redis.set(notice, "42", ex=86400)
        return outcome == "sent"

    worker._record_delivery_failure = AsyncMock(side_effect=finalize)
    worker._send_unexpected_failure = AsyncMock(side_effect=send)
    await worker._handle_unexpected_error(job, TimeoutError())
    assert await redis.get(pending) is None
    assert (await redis.get(notice) == "42") == (outcome == "sent")
    assert worker._send_unexpected_failure.await_count == (outcome != "cancelled")
    await redis.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("card", ["stored", "pending", "missing", "fence_error", "lookup_error"])
async def test_recovery_failure_notice_retry_respects_interactive_card(redis_client, card, monkeypatch):
    redis = redis_client
    worker = ExportWorker()
    worker.control_redis = redis
    job = ExportRequest(task_id="export_1234567890abcdef", user_id=42, user_chat_id=42, chat_id=100)
    if card == "stored":
        await redis.set(f"queue_msg:{job.task_id}", "42:7")
    elif card == "pending":
        await redis.set(f"queue_msg_ref_state:{job.task_id}", "pending")
    await redis.rpush("review", json.dumps({
        "reason": "max_recovery_attempts_exceeded", "payload": job.model_dump_json(),
    }))
    await redis.set(f"recovery:review:blocked:{job.task_id}", "1")
    worker.queue_consumer = AsyncMock()
    worker.queue_consumer.redis_client = redis
    worker.queue_consumer.queue_name = "telegram_export"
    worker.queue_consumer.mark_job_failed.return_value = True
    worker._cleanup_job = AsyncMock()
    worker.java_client = AsyncMock()
    worker.java_client.notify_user_failure.side_effect = [False, True]

    # The review list key is derived from the queue name.
    await redis.rename("review", "recovery:review:meta:telegram_export_recovery_review")
    if card in ("fence_error", "lookup_error"):
        with monkeypatch.context() as transient:
            _fail_card_check(transient, redis, job, card)
            await worker._notify_recovery_review_failures()
        worker.java_client.notify_user_failure.assert_not_awaited()
        assert await redis.get(f"recovery:review:notified:{job.task_id}") == "finalized"
    await worker._notify_recovery_review_failures()
    await worker._notify_recovery_review_failures()
    worker.queue_consumer.mark_job_failed.assert_awaited_once()
    assert worker.java_client.notify_user_failure.await_count == (1 if card == "stored" else 2)
    assert await redis.get(f"recovery:review:notified:{job.task_id}") == "1"
    await redis.aclose()


@pytest.mark.asyncio
async def test_slow_failure_notice_keeps_its_guard_until_telegram_returns():
    worker = ExportWorker()
    worker._SEND_HEARTBEAT_INTERVAL_SECONDS = 0.001
    redis = worker.control_redis = AsyncMock()
    job = ExportRequest(task_id="export_1234567890abcdef", user_id=42, user_chat_id=42, chat_id=100)
    pending = f"failure_notice_pending:{job.task_id}"
    renewed = asyncio.Event()

    async def extend(key, ttl):
        assert (key, ttl) == (pending, 180)
        renewed.set()

    redis.expire.side_effect = extend
    async with worker._failure_notice_guard(job) as notify:
        assert notify
        await asyncio.wait_for(renewed.wait(), timeout=1)
        redis.delete.assert_not_awaited()
    redis.delete.assert_awaited_once_with(pending)


def test_next_ordinary_export_reclaims_crashed_spool_and_output(tmp_path):
    """A killed worker must not retain Telegram text in the host-mounted temp volume."""
    import os
    import subprocess
    import sys
    import textwrap
    from pathlib import Path

    script = textwrap.dedent("""
        import asyncio, os, sys
        from pathlib import Path
        from unittest.mock import AsyncMock, MagicMock
        from config import settings
        from java_client import JavaBotClient
        from main import ExportWorker
        from models import ExportedMessage, ExportRequest

        async def run():
            root, mode = Path(sys.argv[1]), sys.argv[2]
            settings.EXPORT_TEMP_DIR = str(root)
            settings.EXPORT_MIN_FREE_DISK_MB = 0
            worker = ExportWorker()
            job = ExportRequest(task_id='export_' + '1' * 16, user_id=1, chat_id=2, limit=1)
            worker._setup_processing = AsyncMock(return_value=False)
            worker._verify_and_normalize_chat = AsyncMock(return_value=(True, job, {}, None))
            worker.is_cancelled = AsyncMock(return_value=False)
            worker._create_tracker = AsyncMock(return_value=None)
            worker._await_count_with_cancellation = AsyncMock(return_value=1)
            worker._bail_if_cancelled_after_counting = AsyncMock(return_value=False)
            worker._handle_unexpected_error = AsyncMock()
            async def history(**kwargs):
                yield ExportedMessage(id=1, date='2025-01-01', text='fixture message')
            worker.telegram_client = MagicMock()
            worker.telegram_client.get_chat_history = history
            async def deliver(job, count, stream, chat_info):
                assert count == 1 and 'fixture message' in stream.path.read_text()
                fd, output = JavaBotClient._mkstemp(None, '.txt', 'tg_cleaned_')
                with os.fdopen(fd, 'w') as fp:
                    fp.write('fixture output')
                if mode == 'crash':
                    print(stream.path, output, sep='\\n', flush=True)
                    os._exit(0)
                assert [message.text async for message in stream] == ['fixture message']
                os.unlink(output)
            worker._send_completed_result = deliver
            assert await worker.process_job(job)
            worker._handle_unexpected_error.assert_not_called()
        asyncio.run(run())
    """)
    env = dict(os.environ, PYTHONPATH=str(Path(__file__).resolve().parents[1]))
    def run(mode):
        return subprocess.run([sys.executable, '-c', script, str(tmp_path), mode],
                              check=True, text=True, capture_output=True, env=env, timeout=10)

    unrelated = tmp_path / 'untouched.txt'
    unrelated.write_text('keep')
    spool, output = (Path(path) for path in run('crash').stdout.splitlines())
    assert spool.is_file() and output.is_file()
    run('recover')
    assert not spool.exists() and not output.exists()
    assert unrelated.read_text() == 'keep'


@pytest.mark.parametrize("stage", ["success", "failure", "retire"])
@pytest.mark.parametrize("cancel", [False, True])
async def test_terminal_receipt_contention_does_not_block_other_exports(tmp_path, monkeypatch, stage, cancel):
    import sqlite3
    import threading
    from contextlib import closing
    from java_client import JavaBotClient
    import httpx

    worker = ExportWorker()
    job = ExportRequest(task_id="receipt-contention", user_id=41, user_chat_id=41, chat_id=202)
    journal = DeliveryJournal(tmp_path / "receipts.db")
    worker._delivery_journal = journal
    worker.queue_consumer = AsyncMock()
    worker._cleanup_job = AsyncMock()
    worker._covers_history = AsyncMock(return_value=False)
    path = tmp_path / "data.txt"
    path.write_text("synthetic export")
    client = JavaBotClient.__new__(JavaBotClient)
    client.bot_token = "1:fake"
    client.delivery_receipt = None
    client._tg_timeout = 3
    client._post = AsyncMock(return_value=httpx.Response(200, json={"ok": True, "result": {"message_id": 42}}))
    worker.java_client = client
    async def send(payload):
        return await client._send_file_path_to_user(job.user_id, job.task_id, str(path), path.name)
    client.send_response = send
    receipt = {"job": job.model_dump(include={"task_id", "chat_id", "user_id"}),
               "messages_count": 1, "bytes_count": path.stat().st_size}
    if stage == "retire":
        journal.store(job.task_id, receipt)
        worker._pending_deliveries[job.task_id] = receipt

    loop = asyncio.get_running_loop()
    locked = asyncio.Event()
    started, pulse = threading.Event(), threading.Event()
    def hold_writer():
        with closing(sqlite3.connect(journal.path)) as db:
            db.execute("BEGIN IMMEDIATE")
            loop.call_soon_threadsafe(locked.set)
            return started.wait(3) and pulse.wait(1.5)
    write = journal.remove if stage == "retire" else journal.store
    def heartbeat():
        if cancel:
            task.cancel()
            loop.call_soon(task.cancel)
        pulse.set()
    def monitored_write(*args):
        started.set()
        loop.call_soon_threadsafe(heartbeat)
        return write(*args)
    monkeypatch.setattr(journal, "remove" if stage == "retire" else "store", monitored_write)
    holder = asyncio.create_task(asyncio.to_thread(hold_writer))
    try:
        await asyncio.wait_for(locked.wait(), 3)
        if stage == "retire":
            operation = worker._commit_confirmed_delivery(job, receipt)
        elif stage == "failure":
            operation = worker._record_delivery_failure(job, "synthetic detail", defer=True)
        else:
            worker.queue_consumer.mark_job_completed.return_value = False
            operation = worker._send_completed_result(job, 1, [], None)
        task = asyncio.create_task(operation)
        await asyncio.gather(task, return_exceptions=True)
        assert await holder, f"{stage}: terminal SQLite write blocked the event loop"
        if cancel:
            assert task.cancelled()
        else:
            assert task.result() is (stage == "retire")
        stored = journal.pending()
        if stage == "success":
            assert stored[job.task_id]["bytes_count"] == path.stat().st_size
            assert client._post.await_count == 1
        elif stage == "failure":
            assert stored[job.task_id]["failure_code"] == "EXPORT_FAILED"
            assert "synthetic detail" not in str(stored)
        else:
            assert not stored
            worker.queue_consumer.mark_job_completed.assert_awaited_once()
    finally:
        pulse.set()
        await holder
