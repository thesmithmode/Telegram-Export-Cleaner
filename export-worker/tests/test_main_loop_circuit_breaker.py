"""TD-002: проверяем circuit breaker в ExportWorker.run().

При непрерывных ошибках в main loop процесс должен сделать sys.exit(1)
после порога — supervisor (Docker restart policy) перезапустит контейнер.
До фикса worker лупился `sleep(5) → continue` бесконечно с живым heartbeat.
"""

import asyncio
import json
import os
import subprocess
import sys
from pathlib import Path
import time

import pytest

import main as main_module
from main import ExportWorker
from delivery_journal import DeliveryJournal
from models import ExportRequest
from account_router import ACCOUNT_STATUS_KEYS, AccountRouter
from pyrogram_client import TelegramClient
from queue_consumer import QueueConsumer
from worker_loop import check_queue_memory, main_loop_backoff, publish_liveness, renew_waiting_leases, run_ready_loop
from .redis_fixture import redis_client


@pytest.fixture(autouse=True)
def _restore_env():
    saved = dict(os.environ)
    yield
    os.environ.clear()
    os.environ.update(saved)


async def _real_circuit_worker(redis_client, tmp_path, monkeypatch):
    from redis.asyncio import Redis

    monkeypatch.setattr(main_module.settings, "ADMIN_TG_ID", None)
    await redis_client.execute_command(
        "ACL", "SETUSER", "circuit", "on", ">secret", "~*", "+@all", "-eval"
    )
    restricted = Redis(unix_socket_path=str(redis_client.socket_path), username="circuit",
                       password="secret", decode_responses=True)
    worker = ExportWorker()
    worker._LIVENESS_FILE = tmp_path / "heartbeat"
    worker.control_redis = Redis(unix_socket_path=str(redis_client.socket_path), decode_responses=True)
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = Redis(
        unix_socket_path=str(redis_client.socket_path), decode_responses=True)
    worker.router = AccountRouter(restricted, worker._alert_account_mode)
    return worker, restricted


def _loop_errors(caplog):
    return [record for record in caplog.records if record.message.startswith("Error in main loop (")]


@pytest.mark.asyncio
async def test_main_loop_exits_after_consecutive_errors_threshold(monkeypatch, redis_client, tmp_path, caplog):
    monkeypatch.setattr(main_module.settings, "MAIN_LOOP_MAX_CONSECUTIVE_ERRORS", 3)
    worker, restricted = await _real_circuit_worker(redis_client, tmp_path, monkeypatch)
    try:
        with pytest.raises(SystemExit) as exc_info:
            async with asyncio.timeout(15):
                await run_ready_loop(worker)
        assert exc_info.value.code == 1
        errors = _loop_errors(caplog)
        assert len(errors) == 3
        assert [record.message.split("):", 1)[0] for record in errors] == [
            "Error in main loop (1/3", "Error in main loop (2/3", "Error in main loop (3/3"]
        assert errors[1].created - errors[0].created >= 1.9
        assert errors[2].created - errors[1].created >= 3.9
        assert not worker.running and not worker._LIVENESS_FILE.exists()
    finally:
        await restricted.aclose()


@pytest.mark.asyncio
async def test_main_loop_resets_counter_on_success(monkeypatch, redis_client, tmp_path, caplog):
    monkeypatch.setattr(main_module.settings, "MAIN_LOOP_MAX_CONSECUTIVE_ERRORS", 3)
    worker, restricted = await _real_circuit_worker(redis_client, tmp_path, monkeypatch)
    await redis_client.rpush(worker.queue_consumer.queue_name, "not valid json")

    async def change_permissions():
        async with asyncio.timeout(20):
            while len(_loop_errors(caplog)) < 2:
                await asyncio.sleep(0.01)
            await redis_client.execute_command("ACL", "SETUSER", "circuit", "+eval")
            while not await redis_client.llen(f"{worker.queue_consumer.queue_name}_dead"):
                await asyncio.sleep(0.01)
            # The successful queue poll clears the counter after its real idle delay.
            await asyncio.sleep(0.4)
            await redis_client.execute_command("ACL", "SETUSER", "circuit", "-eval")
            while len(_loop_errors(caplog)) < 4:
                await asyncio.sleep(0.01)
            worker.running = False

    controller = asyncio.create_task(change_permissions())
    try:
        async with asyncio.timeout(25):
            await run_ready_loop(worker)
        await controller
        errors = _loop_errors(caplog)
        assert len(errors) == 4
        assert [record.message.split("):", 1)[0] for record in errors] == [
            "Error in main loop (1/3", "Error in main loop (2/3",
            "Error in main loop (1/3", "Error in main loop (2/3"]
        assert not worker.running and not worker._LIVENESS_FILE.exists()
    finally:
        controller.cancel()
        await asyncio.gather(controller, return_exceptions=True)
        await restricted.aclose()


def test_main_loop_uses_exponential_backoff():
    assert [main_loop_backoff(n) for n in range(1, 8)] == [2, 4, 8, 16, 32, 60, 60]


async def _staged_worker(redis_client, tmp_path, *task_ids):
    worker = ExportWorker()
    worker.control_redis = redis_client
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = redis_client
    worker._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
    jobs = [ExportRequest(task_id=task_id, user_id=42, chat_id=100) for task_id in task_ids]
    for job in jobs:
        await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
    claimed = await worker.queue_consumer.get_job()
    assert claimed == jobs[0]
    assert await redis_client.sismember("staging:jobs", claimed.task_id)
    return worker, jobs


@pytest.mark.asyncio
async def test_dispatcher_processes_two_already_cancelled_jobs(redis_client, tmp_path):
    from redis.asyncio import Redis
    from message_cache import MessageCache

    worker = ExportWorker()
    worker._LIVENESS_FILE = tmp_path / "heartbeat"
    worker.control_redis = Redis(unix_socket_path=str(redis_client.socket_path), decode_responses=True)
    worker.queue_consumer = QueueConsumer()
    worker.queue_consumer.redis_client = Redis(unix_socket_path=str(redis_client.socket_path), decode_responses=True)
    worker._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
    worker.message_cache = MessageCache(db_path=str(tmp_path / "messages.db"), artifact_enabled=False)
    await worker.message_cache.initialize()
    jobs = [ExportRequest(task_id=task_id, user_id=42, chat_id=100)
            for task_id in ("cancelled-first", "cancelled-second")]
    for job in jobs:
        await redis_client.set(f"cancel_export:{job.task_id}", "1")
        await redis_client.rpush(worker.queue_consumer.queue_name, job.model_dump_json())
    dispatcher = asyncio.create_task(run_ready_loop(worker))
    try:
        async with asyncio.timeout(15):
            while not all([await redis_client.exists(f"job:cancelled_event:{job.task_id}") for job in jobs]):
                await asyncio.sleep(0.01)
            worker.running = False
            await dispatcher
        for job in jobs:
            assert await redis_client.exists(f"job:completed:{job.task_id}")
            assert not await redis_client.exists(f"job:failed:{job.task_id}", f"staging:meta:{job.task_id}")
            assert not await redis_client.sismember("staging:jobs", job.task_id)
        assert not worker._delivery_journal.pending()
        events = [json.loads(fields["payload"]) for _, fields in
                  await redis_client.xrange(main_module.settings.STATS_STREAM_KEY)]
        assert sorted((event["type"], event["task_id"], event["status"]) for event in events) == sorted(
            ("export.cancelled", job.task_id, "cancelled") for job in jobs
        )
        assert not await redis_client.llen(worker.queue_consumer.queue_name)
        assert not worker._LIVENESS_FILE.exists()
    finally:
        if not dispatcher.done():
            dispatcher.cancel()
            await asyncio.gather(dispatcher, return_exceptions=True)


@pytest.mark.asyncio
@pytest.mark.parametrize("delivery_started", [False, True])
async def test_job_deadline_preserves_ambiguous_delivery_and_unblocks_queue(
    monkeypatch, delivery_started, redis_client, tmp_path
):
    monkeypatch.setattr(main_module.settings, "JOB_TIMEOUT", 0.05)
    worker, (first, second) = await _staged_worker(redis_client, tmp_path, "slow", "next")
    if delivery_started:
        await redis_client.set("job:delivery-started:slow", "slow")
    operation = asyncio.create_task(asyncio.Queue().get())
    await worker._execute_job(first, operation)
    assert operation.cancelled()
    if delivery_started:
        assert worker.queue_consumer.recovery_pending
        assert await redis_client.exists("job:delivery-started:slow", "staging:meta:slow") == 2
        assert not await redis_client.exists("job:failed:slow")
    else:
        assert await redis_client.exists("job:failed:slow")
        assert not await redis_client.exists("staging:meta:slow")
        assert worker.jobs_failed == 1
    assert not worker._delivery_journal.pending()
    assert await worker.queue_consumer.get_job() == second
    next_queue = asyncio.Queue()
    await next_queue.put("processed")
    next_operation = asyncio.create_task(next_queue.get())
    await worker._execute_job(second, next_operation)
    assert next_operation.result() == "processed"
    if delivery_started:
        assert await redis_client.exists("recovery:review:blocked:slow")
        assert not await redis_client.exists("job:failed:slow")


@pytest.mark.asyncio
async def test_running_job_heartbeat_only_renews_its_own_reservation(redis_client):
    from models import ExportRequest
    from main import _JobState

    job = ExportRequest(task_id="running", user_id=42, chat_id=42, source="bot")
    worker = ExportWorker()
    worker.control_redis = redis_client
    await redis_client.set("active_export:42", "running", ex=30)
    token = worker._current.set(_JobState(request=job))
    try:
        await worker.heartbeat("unrelated")
        assert 0 < await redis_client.ttl("active_export:42") <= 30
        await worker.heartbeat(job.task_id)
        assert 3500 < await redis_client.ttl("active_export:42") <= 3600
        await redis_client.expire("active_export:42", 30)
    finally:
        worker._current.reset(token)
    await worker.heartbeat(job.task_id)
    assert 0 < await redis_client.ttl("active_export:42") <= 30


@pytest.mark.asyncio
@pytest.mark.parametrize("invalid", [False, True])
async def test_worker_liveness_tracks_session_state(tmp_path, invalid, redis_client):
    worker = ExportWorker()
    worker.running = True
    worker.session_invalid = invalid
    worker.control_redis = redis_client
    heartbeat = tmp_path / "heartbeat"
    worker._LIVENESS_FILE = heartbeat
    if invalid:
        heartbeat.touch()
    task = asyncio.create_task(publish_liveness(worker))
    try:
        async with asyncio.timeout(3):
            while heartbeat.exists() == invalid or (invalid and not await redis_client.exists("worker:status:snapshot")):
                await asyncio.sleep(0.01)
    finally:
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task

    assert heartbeat.exists() is not invalid
    if invalid:
        assert await redis_client.get("worker:session_invalid") == "1"
        assert 57 <= await redis_client.ttl("worker:session_invalid") <= 60
        flags = [cmd for cmd in redis_client.commands if cmd[:2] == ("SET", "worker:session_invalid")]
        assert len(flags) == 1
    else:
        assert not await redis_client.exists("worker:session_invalid")


@pytest.mark.parametrize("invalid,primary_connected,fallback_connected,enabled,revoked,primary_wait,fallback_wait,paused,expected", [
    (False, True, True, True, False, 0, 0, False, ("active", "ready", 0, 0)),
    (False, True, True, True, False, 50, 0, False, ("waiting", "active", 50, 0)),
    (False, True, True, True, False, 50, 65, True, ("waiting", "waiting", 50, 65)),
    (False, True, False, False, False, 3, 0, False, ("waiting", "disabled", 3, 0)),
    (False, True, False, False, True, 0, 0, False, ("active", "invalid", 0, 0)),
    (True, True, True, True, False, 12, 0, False, ("invalid", "ready", 0, 0)),
    (False, False, False, True, False, 0, 0, False, ("offline", "reconnecting", 0, 15)),
])
def test_dashboard_status_decisions(invalid, primary_connected, fallback_connected, enabled, revoked,
                                    primary_wait, fallback_wait, paused, expected):
    from worker_status import status_decision

    assert status_decision(invalid, primary_connected, fallback_connected, enabled, revoked,
                           primary_wait, fallback_wait, paused, 15) == expected


@pytest.mark.asyncio
@pytest.mark.parametrize("disabled,revoked,primary_ms,reserve_ms,maintenance,primary,fallback", [
    (False, False, 0, 0, False, "offline", "reconnecting"),
    (False, False, 50000, 0, False, "waiting", "reconnecting"),
    (False, False, 50000, 65000, True, "waiting", "waiting"),
    (True, False, 3000, 0, False, "waiting", "disabled"),
    (True, True, 0, 0, False, "offline", "invalid"),
])
async def test_dashboard_heartbeat_is_fresh_read_only_and_anonymous(
        tmp_path, disabled, revoked, primary_ms, reserve_ms, maintenance, primary, fallback, redis_client):
    worker = ExportWorker()
    worker._LIVENESS_FILE = tmp_path / "heartbeat"
    worker.running = True
    worker.control_redis = redis_client
    worker.router = AccountRouter(redis_client, worker._alert_account_mode)
    worker.router.enabled = not disabled
    worker.router.fallback_invalid = revoked
    for index in range(1 if disabled else 2):
        reader = TelegramClient()
        worker.router.clients[index] = reader
    now = int(time.time() * 1000)
    for key, deadline in zip(ACCOUNT_STATUS_KEYS, (primary_ms, reserve_ms, 0, primary_ms if maintenance else 0)):
        if deadline:
            await redis_client.set(key, str(now + deadline))

    initial = await redis_client.mget(*ACCOUNT_STATUS_KEYS)
    started = time.monotonic()
    task = asyncio.create_task(publish_liveness(worker))
    try:
        async with asyncio.timeout(3):
            while not (value := await redis_client.get("worker:status:snapshot")):
                await asyncio.sleep(0.01)
        if not disabled and not primary_ms:
            async with asyncio.timeout(13):
                while await redis_client.get("worker:status:snapshot") == value:
                    await asyncio.sleep(0.05)
            assert 9.9 <= time.monotonic() - started < 12
    finally:
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
    assert await redis_client.mget(*ACCOUNT_STATUS_KEYS) == initial
    assert 0 < await redis_client.ttl("worker:status:snapshot") <= 35
    data = json.loads(value)
    assert now // 1000 <= data.pop("generatedAt") <= int(time.time())
    assert data == {"primary": primary, "fallback": fallback, "maintenance": maintenance,
                    "primaryWait": primary_ms // 1000, "fallbackWait": reserve_ms // 1000}
    assert worker._LIVENESS_FILE.exists()


@pytest.mark.asyncio
async def test_dashboard_heartbeat_handles_reconnect_legacy_sessions_and_unavailable_redis(redis_client):
    from worker_status import publish_worker_status

    key = "worker:status:snapshot"
    reader = TelegramClient()
    worker = ExportWorker()
    router = AccountRouter(redis_client, worker._alert_account_mode)
    router.clients[0] = reader
    router.enabled = True
    now = time.monotonic()
    router.local[0] = now + 12
    router.retry_at = now + 15
    await publish_worker_status(redis_client, router, None, False)
    signal = json.loads(await redis_client.get(key))
    assert (signal["primary"], signal["primaryWait"]) == ("waiting", 12)
    assert (signal["fallback"], signal["fallbackWait"]) == ("reconnecting", 15)
    await redis_client.delete(key)
    await publish_worker_status(redis_client, None, None, True)
    signal = json.loads(await redis_client.get(key))
    assert (signal["primary"], signal["fallback"]) == ("invalid", "disabled")
    for invalid, expected in ((True, "invalid"), (False, "offline")):
        await redis_client.delete(key)
        await publish_worker_status(redis_client, None, reader, invalid)
        signal = json.loads(await redis_client.get(key))
        assert (signal["primary"], signal["fallback"]) == (expected, "disabled")
    await redis_client.delete(key)
    redis_client.commands.clear()
    async with redis_client.disconnected():
        await publish_worker_status(redis_client, router, None, False)
    assert redis_client.only_command("MGET") == tuple(ACCOUNT_STATUS_KEYS)
    assert not any(cmd[0] == "SET" for cmd in redis_client.commands)
    assert not await redis_client.exists(key)


@pytest.mark.asyncio
async def test_dashboard_heartbeat_propagates_cancellation_during_redis_read(redis_client):
    from worker_status import publish_worker_status

    await redis_client.execute_command("CLIENT", "PAUSE", 2000, "ALL")
    task = asyncio.create_task(publish_worker_status(redis_client, None, None, True))
    try:
        async with asyncio.timeout(1):
            while not any(cmd[0] == "MGET" for cmd in redis_client.commands):
                await asyncio.sleep(0)
    finally:
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
    assert not any(cmd[0] == "SET" for cmd in redis_client.commands)


@pytest.mark.asyncio
async def test_queued_lease_renewal_survives_redis_disconnect(caplog, redis_client):
    worker = ExportWorker()
    worker.running = True
    worker.control_redis = redis_client
    consumer = QueueConsumer()
    consumer.redis_client = redis_client
    worker.queue_consumer = consumer
    await redis_client.rpush(consumer.queue_name, json.dumps({"task_id": "queued", "user_id": 42}))
    await redis_client.set("active_export:42", "queued", ex=240)
    await redis_client.set("job_json:queued", "payload", ex=240)

    async def wait_for_failure():
        while "Could not renew queued export leases" not in caplog.text:
            await asyncio.sleep(0.1)

    async def wait_for_renewal():
        while await redis_client.ttl("job_json:queued") < 3500:
            await asyncio.sleep(0.1)

    redis_client.commands.clear()
    async with redis_client.disconnected():
        task = asyncio.create_task(renew_waiting_leases(worker, interval=0.25))
        try:
            await asyncio.wait_for(wait_for_failure(), timeout=10)
            assert not task.done()
            assert any(cmd[0] == "EVAL" for cmd in redis_client.commands)
        except BaseException:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
            raise

    try:
        await asyncio.wait_for(wait_for_renewal(), timeout=10)
        assert not task.done()
        assert await redis_client.get("active_export:42") == "queued"
        assert 3500 < await redis_client.ttl("active_export:42") <= 3600
        assert 3500 < await redis_client.ttl("job_json:queued") <= 3600
    finally:
        worker.running = False
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)


@pytest.mark.asyncio
@pytest.mark.parametrize("upstream_timeout", [False, True])
async def test_job_task_and_watchdog_propagate_the_first_result(redis_client, upstream_timeout):
    from worker_loop import wait_for_job_or_watchdog

    if upstream_timeout:
        operation = asyncio.wait_for(redis_client.blpop("empty", timeout=0), timeout=0.05)
    else:
        await redis_client.rpush("ready", "value")
        operation = redis_client.blpop("ready", timeout=1)
    job = asyncio.create_task(operation)
    watchdog = asyncio.create_task(asyncio.sleep(5))
    try:
        if upstream_timeout:
            with pytest.raises(TimeoutError):
                await wait_for_job_or_watchdog(job, watchdog)
        else:
            assert await wait_for_job_or_watchdog(job, watchdog) == ("ready", "value")
        assert job.done() and not watchdog.done()
    finally:
        watchdog.cancel()
        await asyncio.gather(watchdog, return_exceptions=True)


@pytest.mark.asyncio
async def test_job_watchdog_timeout_does_not_cancel_running_operation(redis_client):
    from worker_loop import wait_for_job_or_watchdog
    from redis.asyncio import Redis

    other = Redis(unix_socket_path=str(redis_client.socket_path), decode_responses=True)
    job = asyncio.create_task(redis_client.blpop("job", timeout=0))
    watchdog = asyncio.create_task(asyncio.wait_for(other.blpop("watchdog", timeout=0), timeout=0.05))
    try:
        with pytest.raises(TimeoutError):
            await wait_for_job_or_watchdog(job, watchdog)
        assert not job.done()
    finally:
        job.cancel()
        await asyncio.gather(job, watchdog, return_exceptions=True)
        await other.aclose()


@pytest.mark.asyncio
async def test_short_upstream_timeout_is_not_reported_as_job_deadline(redis_client, tmp_path):
    worker, (job,) = await _staged_worker(redis_client, tmp_path, "test")
    operation = asyncio.create_task(asyncio.wait_for(asyncio.Queue().get(), timeout=0.01))
    with pytest.raises(TimeoutError):
        await worker._execute_job(job, operation)
    assert not await redis_client.exists("job:failed:test", "job:cancelled_event:test")
    assert await redis_client.exists("staging:meta:test")
    assert not worker._delivery_journal.pending()


@pytest.mark.asyncio
async def test_job_deadline_finishes_an_accepted_cancellation(monkeypatch, redis_client, tmp_path):
    monkeypatch.setattr(main_module.settings, "JOB_TIMEOUT", 0.05)
    worker, (job,) = await _staged_worker(redis_client, tmp_path, "already-cancelled")
    await redis_client.set("cancel_export:already-cancelled", "1")
    operation = asyncio.create_task(asyncio.Queue().get())
    await worker._execute_job(job, operation)
    assert operation.cancelled()
    assert await redis_client.exists("job:cancelled_event:already-cancelled", "job:completed:already-cancelled") == 2
    assert not await redis_client.exists("job:failed:already-cancelled", "staging:meta:already-cancelled")
    assert not await redis_client.sismember("staging:jobs", job.task_id)
    assert not worker._delivery_journal.pending()


@pytest.mark.asyncio
async def test_worker_reports_redis_pressure_without_treating_noeviction_as_failure(caplog, redis_client):
    worker = ExportWorker()
    await check_queue_memory(worker)
    worker.control_redis = redis_client
    await redis_client.config_set("maxmemory-policy", "noeviction")
    await check_queue_memory(worker)
    assert "Redis queue memory pressure" not in caplog.text
    used = (await redis_client.info("memory"))["used_memory"]
    await redis_client.config_set("maxmemory", used * 11 // 10)
    await check_queue_memory(worker)
    assert "Redis queue memory pressure" in caplog.text
    redis_client.commands.clear()
    async with redis_client.disconnected():
        await check_queue_memory(worker)
    assert redis_client.only_command("INFO") == ("memory",)


async def _run_noncooperative_job():
    worker = ExportWorker()
    worker._JOB_STOP_GRACE_SECONDS = 0.01
    started = asyncio.Event()

    async def stuck():
        process = await asyncio.create_subprocess_exec(
            sys.executable, "-c", "import sys; sys.stdin.buffer.read()",
            stdin=asyncio.subprocess.PIPE,
        )
        started.set()
        try:
            await process.wait()
        finally:
            print("cleanup awaiting subprocess", flush=True)
            await asyncio.shield(process.wait())

    task = asyncio.create_task(stuck())
    await started.wait()
    try:
        await worker._stop_job(task)
    finally:
        print("worker unwound", flush=True)


def test_noncooperative_job_cannot_hold_worker_or_overlap_next_job():
    result = subprocess.run(
        [sys.executable, "-c", "import asyncio; from tests.test_main_loop_circuit_breaker "
         "import _run_noncooperative_job; asyncio.run(_run_noncooperative_job())"],
        cwd=Path(__file__).resolve().parents[1], capture_output=True, text=True, timeout=20,
    )
    assert result.returncode == 1, result.stderr
    assert "cleanup awaiting subprocess" in result.stdout
    assert "worker unwound" not in result.stdout
    assert "Export ignored cancellation" in result.stderr
