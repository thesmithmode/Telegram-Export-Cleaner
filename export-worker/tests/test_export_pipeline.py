"""Cross-stage guarantees for the single-account export pipeline."""
import asyncio
import logging
from contextlib import nullcontext
from unittest.mock import AsyncMock, MagicMock

import httpx
import pytest

import main
from delivery_journal import DeliveryJournal
from java_client import JavaBotClient
from main import ExportWorker
from models import ExportRequest, SendResponsePayload
from queue_consumer import QueueConsumer
from scheduled_delivery import DeliveryCheckUnavailable
from tests.redis_fixture import redis_client
from worker_loop import _ReadyLoop


def request(index, *, subscription=False, chat_id=None):
    return ExportRequest(
        task_id=f"job_{index}", user_id=index, user_chat_id=index, chat_id=chat_id or -index,
        source="subscription" if subscription else "bot",
        subscription_id=7 if subscription else None,
        from_date="2026-01-01" if subscription else None,
        to_date="2026-01-02" if subscription else None,
        enqueued_at_ms=1_000,
    )


def worker_for(*jobs):
    worker = ExportWorker()
    worker.initialize = AsyncMock(return_value=True)
    worker.cleanup = AsyncMock()
    worker._notify_recovery_review_failures = AsyncMock()
    worker._update_all_queue_positions = AsyncMock()
    worker._setup_processing = AsyncMock(return_value=False)
    worker._verify_and_normalize_chat = AsyncMock(side_effect=lambda job: (True, job, {}, None))
    worker._covers_history = AsyncMock(return_value=False)
    worker._claim_result_send = AsyncMock(return_value=True)
    worker._remember_confirmed_delivery = AsyncMock(return_value={"confirmed": True})
    worker._commit_confirmed_delivery = AsyncMock(return_value=True)
    worker._handle_unexpected_error = AsyncMock()
    worker.is_cancelled = AsyncMock(return_value=False)
    worker._LIVENESS_FILE = MagicMock()
    worker.java_client = AsyncMock()
    worker.message_cache = MagicMock(enabled=True)
    worker.message_cache.protect_export.side_effect = lambda *args: nullcontext()
    worker.message_cache.reclaim_idle_pages = AsyncMock()
    worker.queue_consumer = MagicMock(recovery_pending=False)
    waiting = list(jobs)

    async def get_job(*, interactive_only=False):
        if waiting and (not interactive_only or waiting[0].source != "subscription"):
            return waiting.pop(0)
        return None

    worker.queue_consumer.get_job = AsyncMock(side_effect=get_job)
    return worker


async def stop(worker, runner):
    worker.running = False
    await asyncio.wait_for(runner, timeout=5)
    worker.cleanup.assert_awaited_once()
    worker._handle_unexpected_error.assert_not_awaited()


@pytest.mark.parametrize("draining", [False, True])
async def test_shutdown_deadline_joins_active_exports_before_cleanup(draining):
    worker = worker_for(request(1), request(2))
    both_started = asyncio.Event()
    stopped = []
    gates = []

    async def blocked(job):
        gates.append(worker._job.ready)
        if job.user_id == 1:
            worker._job.ready.set()
        else:
            both_started.set()
        try:
            await asyncio.Future()
        finally:
            stopped.append(job.user_id)

    worker.process_job = blocked
    worker.cleanup.side_effect = lambda: stopped.append("cleanup")
    runner = asyncio.create_task(worker.run())
    try:
        await asyncio.wait_for(both_started.wait(), 5)
        worker.running = False  # SIGTERM
        if draining:
            gates[-1].set()
            await asyncio.sleep(0)  # let the dispatcher enter its graceful drain
        runner.cancel()  # shutdown deadline, before or during the drain
        done, _ = await asyncio.wait({runner}, timeout=2)
        assert runner in done
        await runner
        assert sorted(stopped[:-1]) == [1, 2]
        assert stopped[-1] == "cleanup"
        worker._handle_unexpected_error.assert_not_awaited()
    finally:
        if not runner.done():
            runner.cancel()
            await asyncio.gather(runner, return_exceptions=True)


async def test_shutdown_during_initialization_does_not_dequeue_new_work():
    import signal

    worker = worker_for()
    entered, release = asyncio.Event(), asyncio.Event()

    async def initialize():
        entered.set()
        await release.wait()
        return True

    worker.initialize.side_effect = initialize
    # Make an erroneous post-signal claim observable without hanging the test.
    worker.queue_consumer.get_job.side_effect = asyncio.CancelledError()
    runner = asyncio.create_task(worker.run())
    await asyncio.wait_for(entered.wait(), 2)
    worker.handle_signal(signal.SIGTERM, None)
    release.set()
    await asyncio.wait_for(runner, 2)
    worker.queue_consumer.get_job.assert_not_awaited()
    worker.cleanup.assert_awaited_once()


async def test_shutdown_deadline_during_initialization_closes_partial_clients():
    worker = worker_for()
    entered = asyncio.Event()

    async def initialize():
        entered.set()
        await asyncio.Future()

    worker.initialize.side_effect = initialize
    runner = asyncio.create_task(worker.run())
    await asyncio.wait_for(entered.wait(), 2)
    runner.cancel()
    with pytest.raises(asyncio.CancelledError):
        await runner
    worker.cleanup.assert_awaited_once()
    worker.queue_consumer.get_job.assert_not_awaited()


def queue_loop(redis_client, tmp_path):
    worker = ExportWorker()
    worker.running = True
    worker.control_redis = redis_client
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis_client
    worker._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
    return _ReadyLoop(worker)


async def test_claiming_the_next_job_does_not_reset_consecutive_worker_failures(redis_client, tmp_path):
    loop = queue_loop(redis_client, tmp_path)
    consumer = loop.worker.queue_consumer
    first, second = request(1), request(2)
    for job in (first, second):
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        await redis_client.rpush(consumer.queue_name, job.model_dump_json())

    loop.consecutive_errors = 1
    async with asyncio.timeout(10):
        await loop._iteration()
        assert list(loop.active.values()) == [first]
        assert loop.consecutive_errors == 1
        await asyncio.gather(*loop.active, loop.queue_update)
        assert await redis_client.exists(f"job:cancelled_event:{first.task_id}")

        await loop._iteration()
        assert list(loop.active.values()) == [second]
        assert loop.consecutive_errors == 0
        await asyncio.gather(*loop.active, loop.queue_update)
        assert await redis_client.exists(f"job:cancelled_event:{second.task_id}")
        assert not await redis_client.llen(consumer.staging_name)


async def test_two_cache_readers_overlap_but_never_start_a_third(monkeypatch):
    monkeypatch.setattr(main.settings, "WORKER_DIRECT_CACHE_EXPORT", True)
    worker = worker_for(request(1), request(2), request(3))
    entered = [asyncio.Event() for _ in range(3)]
    release = [asyncio.Event() for _ in range(3)]
    fetches, sent = [], []

    async def read_cache(job, topic):
        fetches.append(job.task_id)
        worker._job.cache_context = {"chat_id": job.chat_id}
        return 1, []

    async def send(payload, cache, cache_context):
        index = payload.user_id - 1
        entered[index].set()
        await release[index].wait()
        await worker.heartbeat(payload.task_id, stage="send")
        sent.append((payload.task_id, cache_context["chat_id"], worker._job.request.task_id,
                     worker._job.timeout["task_id"], worker._job.cache_context["chat_id"]))
        return True, 1

    worker._export_with_id_cache = read_cache
    worker.java_client.send_cached_response_direct.side_effect = send
    runner = asyncio.create_task(worker.run())
    try:
        await asyncio.wait_for(entered[1].wait(), 5)
        assert fetches == ["job_1", "job_2"]
        assert not entered[2].is_set()
        release[1].set()
        await asyncio.wait_for(entered[2].wait(), 5)
        assert not release[0].is_set()
    finally:
        for gate in release:
            gate.set()
        await stop(worker, runner)
    assert sorted(sent) == [(f"job_{i}", -i, f"job_{i}", f"job_{i}", -i) for i in (1, 2, 3)]
    assert worker._job.request is None


async def test_account_reader_stays_exclusive_until_cache_is_ready():
    worker = worker_for(request(1), request(2))
    reading, finish, second = asyncio.Event(), asyncio.Event(), asyncio.Event()

    async def read_history(job, topic):
        if job.user_id == 1:
            reading.set()
            await finish.wait()
        else:
            second.set()
        return 1, []

    worker._export_with_id_cache = read_history
    worker.java_client.send_response.return_value = True
    runner = asyncio.create_task(worker.run())
    try:
        await asyncio.wait_for(reading.wait(), 5)
        assert worker.queue_consumer.get_job.await_count == 1
        assert not second.is_set()
        finish.set()
        await asyncio.wait_for(second.wait(), 5)
    finally:
        finish.set()
        await stop(worker, runner)


async def test_recovery_does_not_consume_staging_of_another_live_export(redis_client, tmp_path):
    loop = queue_loop(redis_client, tmp_path)
    consumer = loop.worker.queue_consumer
    first, second = request(1), request(2)
    await redis_client.rpush(consumer.queue_name, first.model_dump_json(), second.model_dump_json())
    assert await consumer.get_job() == first
    consumer.recovery_pending = True
    finish = asyncio.Event()

    async def finalize():
        await finish.wait()
        assert await consumer.mark_job_completed(first.task_id)

    task = asyncio.create_task(finalize())
    loop.active[task] = first
    iteration = asyncio.create_task(loop._iteration())
    try:
        done, _ = await asyncio.wait({iteration}, timeout=0.1)
        assert not done
        assert consumer.recovery_pending
        assert await redis_client.lrange(consumer.staging_name, 0, -1) == [first.model_dump_json()]
        assert await redis_client.lrange(consumer.queue_name, 0, -1) == [second.model_dump_json()]
    finally:
        finish.set()
        await asyncio.wait_for(asyncio.gather(task, iteration), 5)

    await redis_client.set(f"cancel_export:{second.task_id}", "1")
    async with asyncio.timeout(10):
        await loop._iteration()
        assert not consumer.recovery_pending
        assert list(loop.active.values()) == [second]
        await asyncio.gather(*loop.active, loop.queue_update)
        assert await redis_client.exists(f"job:cancelled_event:{second.task_id}")
        assert not await redis_client.llen(consumer.staging_name)
        assert not await redis_client.llen(consumer.queue_name)


async def test_normalized_aliases_share_cache_lock_and_stop_joins_waiters(monkeypatch):
    monkeypatch.setattr(main.settings, "WORKER_DIRECT_CACHE_EXPORT", True)
    worker = worker_for(request(1), request(2))
    normalized, first_upload, stopped = (asyncio.Event() for _ in range(3))
    reads = []

    async def verify(job):
        if job.user_id == 2:
            normalized.set()
        return True, job.model_copy(update={"chat_id": -999}), {}, None

    async def read(job, topic):
        reads.append(job.chat_id)
        worker._job.cache_context = {"chat_id": job.chat_id}
        return 1, []

    async def upload(*args, **kwargs):
        first_upload.set()
        try:
            await asyncio.Event().wait()
        finally:
            stopped.set()

    worker._verify_and_normalize_chat = verify
    worker._export_with_id_cache = read
    worker.java_client.send_cached_response_direct.side_effect = upload
    runner = asyncio.create_task(worker.run())
    try:
        await asyncio.wait_for(first_upload.wait(), 5)
        await asyncio.wait_for(normalized.wait(), 5)
        assert reads == [-999]
    finally:
        runner.cancel()
        await asyncio.wait_for(runner, 5)
    assert stopped.is_set()
    worker.cleanup.assert_awaited_once()
    assert not any(lock.locked() for lock in worker._chat_locks.values())


async def test_detached_recap_no_longer_occupies_the_queue_position_or_takes_it_back():
    job = request(1, subscription=True)
    worker = worker_for(job)
    worker.control_redis = AsyncMock()
    worker.clear_active_processing_job = AsyncMock()
    worker._run_cache_aware_export = AsyncMock(return_value=(1, []))
    gate = asyncio.Event()
    redis_calls = []

    async def wait_on_ai(payload):
        worker.control_redis.reset_mock()
        await payload._before_scheduled_wait()
        await worker._renew_job_leases(job.task_id)
        redis_calls.extend(worker.control_redis.eval.await_args_list)
        raise DeliveryCheckUnavailable("pending")

    worker.java_client.send_response.side_effect = wait_on_ai
    await worker._process_job_with_deadline(job, ready=gate)
    assert gate.is_set()
    worker.clear_active_processing_job.assert_awaited_once_with(job.task_id)
    assert not any("active_processing_job" in str(call) for call in redis_calls)
    assert any("job:processing:job_1" in str(call) for call in worker.control_redis.set.await_args_list)


async def test_inflight_lease_cannot_restore_an_already_released_reader():
    job = request(1, subscription=True)
    worker = worker_for(job)
    worker.control_redis = AsyncMock()
    worker._job.ready = asyncio.Event()
    started, resume = asyncio.Event(), asyncio.Event()
    operations = []

    async def redis_eval(script, count, key, *args):
        if key == "active_processing_job":
            if "redis.call('SET'" in script:
                started.set()
                await resume.wait()
                operations.append("renew")
            else:
                operations.append("clear")
        return 1

    worker.control_redis.eval.side_effect = redis_eval
    renewal = asyncio.create_task(worker._renew_job_leases(job.task_id))
    await asyncio.wait_for(started.wait(), 5)
    release = asyncio.create_task(worker._release_reader(job.task_id))
    await asyncio.sleep(0)
    resume.set()
    await asyncio.wait_for(asyncio.gather(renewal, release), 5)
    assert worker._job.ready.is_set()
    assert operations == ["renew", "clear"]


async def test_scheduled_wait_renews_lease_without_reporting_progress_or_starting_delivery():
    job = request(1, subscription=True)
    worker = worker_for(job)
    worker.control_redis = AsyncMock()
    worker._SEND_HEARTBEAT_INTERVAL_SECONDS = 0.001
    worker._run_cache_aware_export = AsyncMock(return_value=(1, []))
    renewed = asyncio.Event()
    progress = []

    async def renew(task_id, *, payload=None):
        if payload is None:
            renewed.set()

    async def wait_on_ai(payload):
        await payload._before_scheduled_wait()
        progress.append(worker._job.timeout["last_progress"])
        await asyncio.wait_for(renewed.wait(), 0.5)
        progress.append(worker._job.timeout["last_progress"])
        raise DeliveryCheckUnavailable("pending")

    worker._renew_job_leases = renew
    worker.java_client.send_response.side_effect = wait_on_ai
    await worker._process_job_with_deadline(job)
    assert renewed.is_set()
    assert len(set(progress)) == 1
    worker._claim_result_send.assert_not_awaited()
    assert worker.queue_consumer.recovery_pending is True
    assert not any("job:delivery-started" in str(c) for c in worker.control_redis.set.await_args_list)
    assert not any("job:sending:" in str(c) for c in worker.control_redis.expire.await_args_list)


async def test_lost_recovery_signal_during_claim():
    consumer = QueueConsumer()
    consumer.redis_client = AsyncMock()

    async def claim(*args):
        # A concurrent upload just lost its response.
        consumer.recovery_pending = True
        return None

    consumer.redis_client.eval.side_effect = claim
    assert await consumer.get_job() is None
    assert consumer.recovery_pending is True


async def test_interactive_only_claim_preserves_subscription_turn():
    consumer = QueueConsumer()
    consumer._interactive_claims = 8
    consumer.redis_client = AsyncMock()
    consumer.redis_client.eval.return_value = None
    assert await consumer.get_job(interactive_only=True) is None
    keys = consumer.redis_client.eval.await_args.args
    assert keys[1] == 6 and consumer.subscription_queue_name not in keys
    await consumer.get_job()
    assert consumer.redis_client.eval.await_args.args[2] == consumer.subscription_queue_name


@pytest.mark.parametrize("failure", ["current", "prepare", "pending", "server", "rate_limit"])
async def test_schedule_check_before_first_upload_never_sets_delivery_fence(tmp_path, monkeypatch, failure):
    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "true")
    monkeypatch.setattr(main.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    payload = SendResponsePayload(task_id="s1", user_id=1, user_chat_id=1, source="subscription",
                                  subscription_id=7, status="completed", actual_count=1, messages=[])
    payload._before_delivery = AsyncMock()
    path = tmp_path / "test.txt"
    path.write_text("test")
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.bot_token = "test"
    client._stream_messages_to_cleaned_text = AsyncMock(return_value=str(path))

    def respond(request):
        if request.url.path.endswith("/prepare"):
            if failure == "prepare":
                raise httpx.ReadTimeout("no response from prepare")
            return httpx.Response(200, json={"status": "file_only" if failure == "current" else "pending"})
        if failure in ("server", "rate_limit"):
            return httpx.Response(503 if failure == "server" else 429)
        raise httpx.ReadTimeout("schedule unavailable")

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        client._http_client = http
        with pytest.raises(DeliveryCheckUnavailable):
            await client.send_cached_response_direct(payload)
    payload._before_delivery.assert_not_awaited()
    assert not path.exists()


async def test_same_recipient_waits_for_current_batch_before_claiming_delivery(tmp_path, monkeypatch):
    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "false")
    monkeypatch.setattr(main.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    client = JavaBotClient()
    client.bot_token = "test"
    client.check_schedule = AsyncMock()
    client._send_file_path_to_user = AsyncMock(return_value=True)
    sending, release, converted = (asyncio.Event() for _ in range(3))

    async def post(*args, **kwargs):
        sending.set()
        await release.wait()
        return httpx.Response(200, json={"ok": True, "result": {"message_id": 45}})

    async def convert(*args, **kwargs):
        path = tmp_path / ("manual.txt" if sending.is_set() else "scheduled.txt")
        path.write_text("test")
        if sending.is_set():
            converted.set()
        return str(path)

    client._http_client.post = post
    client._stream_messages_to_cleaned_text = convert
    scheduled = SendResponsePayload(task_id="s1", user_id=1, user_chat_id=1, source="subscription",
                                    subscription_id=7, status="completed", actual_count=1, messages=[])
    manual = SendResponsePayload(task_id="m1", user_id=1, user_chat_id=1, source="bot", status="completed",
                                 actual_count=1, messages=[])
    manual._before_delivery = AsyncMock()
    tasks = [asyncio.create_task(client.send_cached_response_direct(scheduled))]
    try:
        await asyncio.wait_for(sending.wait(), 5)
        tasks.append(asyncio.create_task(client.send_cached_response_direct(manual)))
        await asyncio.wait_for(converted.wait(), 5)
        manual._before_delivery.assert_not_awaited()
        client._send_file_path_to_user.assert_not_awaited()
    finally:
        release.set()
        results = await asyncio.wait_for(asyncio.gather(*tasks), 5)
        await client.aclose()
    assert results == [(True, 4), (True, 4)]
    manual._before_delivery.assert_awaited_once()


@pytest.mark.parametrize("subscription", [False, True])
async def test_empty_result_waits_for_current_batch_before_schedule_check_and_claim(subscription):
    worker = worker_for()
    client = worker.java_client = JavaBotClient()
    client.bot_token = "test"
    client.check_schedule = AsyncMock()
    client.notify_empty_export = AsyncMock(return_value=True)
    client.notify_subscription_empty = AsyncMock(return_value=True)
    notify = client.notify_subscription_empty if subscription else client.notify_empty_export
    started = asyncio.Event()

    async def send():
        started.set()
        return await worker._send_completed_result(request(1, subscription=subscription), 0, [], {})

    try:
        async with client._recipient_lock(1):
            task = asyncio.create_task(send())
            await asyncio.wait_for(started.wait(), 5)
            client.check_schedule.assert_not_awaited()
            worker._claim_result_send.assert_not_awaited()
            notify.assert_not_awaited()
    finally:
        await asyncio.wait_for(task, 5)
        await client.aclose()
    client.check_schedule.assert_awaited_once()
    worker._claim_result_send.assert_awaited_once()
    notify.assert_awaited_once()


async def test_scheduled_ai_wait_allows_manual_export_of_same_chat(tmp_path, monkeypatch, caplog):
    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "true")
    monkeypatch.setattr(main.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    monkeypatch.setattr(main.settings, "WORKER_DIRECT_CACHE_EXPORT", False)
    caplog.set_level(logging.INFO)
    worker = worker_for(request(1, subscription=True), request(2, chat_id=-1))
    worker._run_cache_aware_export = AsyncMock(return_value=(1, []))
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    worker.java_client = client
    client.scheduled_ack_journal = DeliveryJournal(tmp_path / "acks.db")
    client.bot_token = "test"
    client._stream_to_temp_json = AsyncMock(side_effect=[
        str(tmp_path / name) for name in ("scheduled.json", "manual.json")
    ])
    for name in ("scheduled.json", "manual.json"):
        (tmp_path / name).write_text("[]")
    client._send_file_path_to_user = AsyncMock(return_value=True)
    client._prepare_analysis = AsyncMock(return_value=None)
    ai_waiting, release, sent, manual = (asyncio.Event() for _ in range(4))
    trace = []

    async def converted(_path, **kwargs):
        path = tmp_path / (kwargs["task_id"] + ".txt")
        path.write_text("private synthetic export")
        return str(path)

    async def commit(job, receipt):
        trace.append(job.task_id)
        (manual if job.source == "bot" else sent).set()
        return True

    async def respond(request):
        route = request.url.path.rsplit("/", 1)[-1]
        if route == "prepare":
            return httpx.Response(200, json={"status": "pending"})
        if route == "job_1":
            ai_waiting.set()
            await release.wait()
            return httpx.Response(200, json={"status": "ready", "text": "done", "deliveryId": "id"})
        if route == "sendDocument":
            trace.append("upload")
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 123}})
        if route == "ack":
            return httpx.Response(200)
        raise AssertionError(route)

    client._upload_file_to_java = converted
    worker._commit_confirmed_delivery.side_effect = commit
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        client._http_client = http
        runner = asyncio.create_task(worker.run())
        try:
            await asyncio.wait_for(ai_waiting.wait(), 5)
            await asyncio.wait_for(manual.wait(), 5)
            assert trace == ["job_2"]
            assert [c.args[0].task_id for c in worker._claim_result_send.await_args_list] == ["job_2"]
            assert (tmp_path / "job_1.txt").exists()
            release.set()
            await asyncio.wait_for(sent.wait(), 5)
        finally:
            release.set()
            await stop(worker, runner)
    assert trace == ["job_2", "upload", "job_1"]
    assert [c.args[0].task_id for c in worker._claim_result_send.await_args_list] == ["job_2", "job_1"]
    assert not list(tmp_path.glob("*.txt"))
    assert client.scheduled_ack_journal.pending_scheduled_acks() == []
    timing = [r.message for r in caplog.records if "export_timing " in r.message]
    assert len(timing) == 2 and "task=job_2" in timing[0] and "task=job_1" in timing[1]
    assert "ai_wait_ms=0 " in timing[0] and "files_sent=1 " in timing[1]
    assert all("private synthetic" not in line for line in timing)


@pytest.mark.parametrize("count", [1, 2])
async def test_schedule_cancelled_during_upload_admission_never_claims_or_sends(tmp_path, monkeypatch, count):
    from scheduled_delivery import deliver

    client = JavaBotClient()
    journal = AsyncMock()
    journal.claim.return_value = "new"
    begin = AsyncMock()
    path = tmp_path / "doc"
    path.write_text("export")
    current = True
    requested = []

    async def admit(*args):
        nonlocal current
        current = False
        return 0

    async def check():
        return current

    async def post(url, **kwargs):
        requested.append(url.rsplit("/", 1)[-1])
        messages = [{"message_id": i + 1} for i in range(count)]
        return httpx.Response(200, json={"ok": True, "result": messages[0] if count == 1 else messages})

    monkeypatch.setattr(client._http_client, "post", post)
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.side_effect = admit
    try:
        outcome = await deliver(client, journal, "run", 2, [(path, "doc")] * count,
                                check_current=check, before_send=begin)
    finally:
        await client.aclose()
    assert requested == []
    assert outcome == "cancelled"
    begin.assert_not_awaited()
    journal.claim.assert_not_awaited()


@pytest.mark.parametrize("still_current", [False, True, "cancelled"])
async def test_throttle_during_scheduled_claim_rechecks_without_duplicate_claim(tmp_path, monkeypatch, still_current):
    from delivery_journal import ScheduledDeliveryJournal
    from scheduled_delivery import deliver, ScheduleCancelled

    client = JavaBotClient()
    path = tmp_path / "doc"
    path.write_text("export")
    journal = ScheduledDeliveryJournal(tmp_path / "parts.db")
    begin, pause = AsyncMock(), AsyncMock()
    check = AsyncMock(side_effect=[True, ScheduleCancelled() if still_current == "cancelled" else still_current])
    sent = []

    async def post(url, **kwargs):
        chat = kwargs["data"]["chat_id"]
        sent.append(chat)
        if chat == 3:
            return httpx.Response(429, json={"parameters": {"retry_after": 3}})
        return httpx.Response(200, json={"ok": True, "result": {"message_id": 45}})

    original_claim = journal.claim

    async def claim(key):
        await client._post("https://api.telegram.org/bottest/sendDocument", data={"chat_id": 3})
        return await original_claim(key)

    journal.claim = AsyncMock(side_effect=claim)
    monkeypatch.setattr(client._http_client, "post", post)
    monkeypatch.setattr(asyncio, "sleep", pause)
    try:
        delivery = deliver(client, journal, "run", 2, [(path, "doc")],
                           check_current=check, before_send=begin)
        if still_current == "cancelled":
            with pytest.raises(ScheduleCancelled):
                await delivery
        else:
            outcome = await delivery
            assert outcome == ("confirmed" if still_current else "cancelled")
    finally:
        await client.aclose()
    assert check.await_count == 2
    pause.assert_awaited_once()
    begin.assert_awaited_once()
    journal.claim.assert_awaited_once_with("run:files:0")
    assert sent == ([3, 2] if still_current is True else [3])
    assert await original_claim("run:files:0") == ("confirmed" if still_current is True else "new")


async def test_admission_timeout_precedes_durable_delivery_markers(tmp_path):
    from scheduled_delivery import deliver

    client = JavaBotClient()
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.side_effect = TimeoutError()
    begin, journal = AsyncMock(), AsyncMock()
    path = tmp_path / "doc"
    path.write_text("export")
    try:
        with pytest.raises(DeliveryCheckUnavailable):
            await deliver(client, journal, "run", 2, [(path, "doc")], before_send=begin)
    finally:
        await client.aclose()
    begin.assert_not_awaited()
    journal.claim.assert_not_awaited()


@pytest.mark.parametrize("admitting", [False, True])
async def test_explicit_upload_throttle_also_pauses_another_chat(monkeypatch, caplog, admitting):
    import export_timing
    import java_client

    elapsed = 0.0
    trace = []
    root = "https://api.telegram.org/bottest/"
    client = JavaBotClient()

    async def pause(seconds):
        nonlocal elapsed
        elapsed += seconds

    async def post(url, **kwargs):
        trace.append((url.removeprefix(root), elapsed))
        if url.endswith("/sendDocument"):
            return httpx.Response(429, json={"parameters": {"retry_after": 3}})
        return httpx.Response(200, json={"ok": True, "result": [{"message_id": 1}]})

    async def limited():
        with export_timing.measure_export(request(1)):
            await client._post(root + "sendDocument", data={"chat_id": 1})
            await client._post(root + "sendMessage", data={"chat_id": 1})

    async def admit(*args):
        nonlocal admitting
        if admitting and str(args[-1]).endswith(":2"):
            admitting = False
            await limited()
        return 0

    caplog.set_level(logging.INFO)
    monkeypatch.setattr(java_client, "time", MagicMock(monotonic=lambda: elapsed))
    monkeypatch.setattr(export_timing, "monotonic_ns", lambda: int(elapsed * 1_000_000_000))
    monkeypatch.setattr(asyncio, "sleep", pause)
    monkeypatch.setattr(client._http_client, "post", post)
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.side_effect = admit
    try:
        if not admitting:
            await limited()
        with export_timing.measure_export(request(2)):
            await client._post(root + "sendMediaGroup", data={"chat_id": 2})
    finally:
        await client.aclose()
    assert trace == [("sendDocument", 0), ("sendMessage", 0), ("sendMediaGroup", 3)]
    assert "upload_429_count=1 " in caplog.text
    assert "upload_wait_ms=3000 " in caplog.text


@pytest.mark.parametrize("when", ["read", "send"])
async def test_new_claim_discards_stale_queue_positions(when):
    worker = worker_for()
    worker.control_redis = AsyncMock()
    first, second = request(1), request(2)
    async def snapshot():
        if worker.queue_consumer.get_pending_jobs.await_count == 1:
            if when == "read":
                worker._queue_position_latest_job = second
            return {"jobs": [second], "total_count": 1}
        return {"jobs": [], "total_count": 0}

    worker.queue_consumer.get_pending_jobs = AsyncMock(side_effect=snapshot)
    events = []

    async def notify(job, position, *args, **kwargs):
        events.append((job.task_id, position))
        if job is first and when == "send":
            worker._queue_position_latest_job = second

    worker._notify_queue_position = notify
    await ExportWorker._update_all_queue_positions(worker, first)
    assert events == ([("job_1", 0)] if when == "send" else []) + [("job_2", 0)]


async def test_timing_separates_actual_telegram_pauses_and_upload_admission(monkeypatch, caplog):
    import export_timing
    import pyrogram_client

    elapsed_ms = 0

    async def pause(seconds):
        nonlocal elapsed_ms
        elapsed_ms += round(seconds * 1000)

    async def post(*args, **kwargs):
        nonlocal elapsed_ms
        elapsed_ms += 37
        return httpx.Response(200, json={"ok": True, "result": {"message_id": 6}})

    caplog.set_level(logging.INFO)
    client = JavaBotClient()
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.side_effect = [125, 0]
    monkeypatch.setattr(client._http_client, "post", post)
    monkeypatch.setattr(export_timing, "monotonic_ns", lambda: elapsed_ms * 1_000_000)
    monkeypatch.setattr(asyncio, "sleep", pause)
    try:
        with export_timing.measure_export(request(2)):
            await pyrogram_client.cancellable_floodwait_sleep(2.5)
            await client._post("https://api.telegram.org/bottest/sendDocument",
                               data={"chat_id": 2}, files={"document": b"data"})
    finally:
        await client.aclose()
    assert "telegram_pause_ms=2500 " in caplog.text
    assert "upload_wait_ms=125 " in caplog.text
    assert "upload_ms=37 " in caplog.text
    assert "files_sent=1 " in caplog.text


def test_stage_timing_accounts_for_failed_rpc_and_legacy_queue_time(monkeypatch, caplog):
    import export_timing

    caplog.set_level(logging.INFO)
    ticks = iter([0, 1, 21, 21, 34, 34, 99, 123, 123, 124])
    monkeypatch.setattr(export_timing, "monotonic_ns", lambda: next(ticks) * 1_000_000)
    monkeypatch.setattr(export_timing, "time_ns", lambda: 1_300_000_000)
    job = request(3)
    with export_timing.measure_export(job):
        with pytest.raises(OSError), export_timing.measure("telegram"):
            raise OSError("no network")
        export_timing.record_floodwait(7)
        with export_timing.measure("telegram"):
            pass
        with export_timing.measure("upload"):
            export_timing.record_upload(3)
    job = job.model_copy(update={"enqueued_at_ms": None})
    with export_timing.measure_export(job):
        pass
    first, second = [record.message for record in caplog.records if "export_timing " in record.message]
    assert "queue_ms=300 " in first and "telegram_ms=33 " in first
    assert "floodwait_count=1 " in first and "floodwait_seconds=7 " in first
    assert "upload_ms=65 " in first and "files_sent=3 " in first and "total_ms=123" in first
    assert "queue_ms=unknown " in second and "files_sent=0 " in second
