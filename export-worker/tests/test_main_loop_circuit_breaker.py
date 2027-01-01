"""TD-002: проверяем circuit breaker в ExportWorker.run().

При непрерывных ошибках в main loop процесс должен сделать sys.exit(1)
после порога — supervisor (Docker restart policy) перезапустит контейнер.
До фикса worker лупился `sleep(5) → continue` бесконечно с живым heartbeat.
"""

import asyncio
import json
import os
import time
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import pytest

import main as main_module
from main import ExportWorker
from account_router import ACCOUNT_STATUS_KEYS
from .redis_fixture import redis_client


@pytest.fixture(autouse=True)
def _restore_env():
    saved = dict(os.environ)
    yield
    os.environ.clear()
    os.environ.update(saved)


def _build_worker_with_failing_queue(error_count: int) -> ExportWorker:
    """ExportWorker, у которого initialize() = True и queue_consumer.get_job
    кидает RuntimeError бесконечно. Управление через mock'и, без реального Redis.
    """
    worker = ExportWorker()
    worker.queue_consumer = MagicMock()
    worker.queue_consumer.get_job = AsyncMock(side_effect=RuntimeError("simulated upstream failure"))
    worker.cleanup = AsyncMock()
    worker.initialize = AsyncMock(return_value=True)
    worker._update_all_queue_positions = AsyncMock()
    worker.process_job = AsyncMock()
    return worker


@pytest.mark.asyncio
async def test_main_loop_exits_after_consecutive_errors_threshold(monkeypatch):
    """После порога consecutive_errors ExportWorker.run() вызывает sys.exit(1)."""
    threshold = 3
    monkeypatch.setattr(main_module.settings, "MAIN_LOOP_MAX_CONSECUTIVE_ERRORS", threshold, raising=False)

    sleep_calls = []

    async def fake_sleep(seconds):
        sleep_calls.append(seconds)
        # Прерываем после порога чтобы тест не висел: после threshold-той ошибки
        # код делает sys.exit(1) до sleep, поэтому если sleep вызывается threshold раз —
        # значит exit не сработал.
        return None

    with patch("asyncio.sleep", new=fake_sleep):
        worker = _build_worker_with_failing_queue(error_count=threshold + 5)
        with pytest.raises(SystemExit) as exc_info:
            await worker.run()

    assert exc_info.value.code == 1
    # sleep должен быть вызван (threshold - 1) раз — на последней ошибке делаем exit ДО sleep
    assert len(sleep_calls) == threshold - 1, (
        f"Ожидали {threshold - 1} sleep'ов до exit, получили {len(sleep_calls)}: {sleep_calls}"
    )
    worker.cleanup.assert_awaited()


@pytest.mark.asyncio
async def test_main_loop_resets_counter_on_success(monkeypatch):
    """Удачный job сбрасывает счётчик ошибок — worker не выходит после серии 'ошибка/успех/ошибка'."""
    threshold = 3
    monkeypatch.setattr(main_module.settings, "MAIN_LOOP_MAX_CONSECUTIVE_ERRORS", threshold, raising=False)

    # Сценарий: 2 ошибки → 1 успех (job=None, sleep) → 2 ошибки → cancel.
    # Без сброса счётчика на 4-й ошибке вышли бы. Со сбросом — продолжаем.
    call_count = {"n": 0}

    async def get_job_sequence():
        call_count["n"] += 1
        n = call_count["n"]
        if n in (1, 2, 4, 5):
            raise RuntimeError(f"fail #{n}")
        if n == 3:
            return None  # job=None → ветка успеха (consecutive_errors = 0)
        # На 6-м вызове отменяемся чтобы тест завершился
        raise asyncio.CancelledError()

    sleep_calls = []

    async def fake_sleep(seconds):
        sleep_calls.append(seconds)

    worker = _build_worker_with_failing_queue(error_count=0)
    worker.queue_consumer.get_job = AsyncMock(side_effect=get_job_sequence)

    with patch("asyncio.sleep", new=fake_sleep):
        # CancelledError в loop ловится и break — без SystemExit
        await worker.run()

    # 4 ошибки всего, но между 2-й и 3-й был сброс. Threshold=3 не превышен.
    # sleep вызывался: после err1, err2, после job=None (ветка else, sleep(1)), err4, err5.
    assert call_count["n"] == 6
    worker.cleanup.assert_awaited()


@pytest.mark.asyncio
async def test_main_loop_uses_exponential_backoff(monkeypatch):
    """Observe the 60s cap twice, then cancel at the next queue read."""
    monkeypatch.setattr(main_module.settings, "MAIN_LOOP_MAX_CONSECUTIVE_ERRORS", 10)
    worker = _build_worker_with_failing_queue(error_count=7)
    worker.queue_consumer.get_job.side_effect = [
        *[RuntimeError("upstream") for _ in range(7)], asyncio.CancelledError(),
    ]
    # Background tasks have independent sleep schedules.
    worker._publish_liveness = AsyncMock()
    worker._renew_waiting_leases = AsyncMock()
    worker._review_recovery_queue = AsyncMock()
    with patch("asyncio.sleep", new_callable=AsyncMock) as sleep:
        await worker.run()

    assert [call.args[0] for call in sleep.await_args_list] == [2, 4, 8, 16, 32, 60, 60]
    worker.cleanup.assert_awaited_once()


@pytest.mark.asyncio
@pytest.mark.parametrize("delivery_started", [False, True])
async def test_job_deadline_preserves_ambiguous_delivery_and_unblocks_queue(
    monkeypatch, delivery_started
):
    from types import SimpleNamespace

    monkeypatch.setattr(main_module.settings, "JOB_TIMEOUT", 0.01)
    first = SimpleNamespace(task_id="slow")
    second = SimpleNamespace(task_id="next")
    worker = _build_worker_with_failing_queue(error_count=0)
    worker.queue_consumer.get_job = AsyncMock(
        side_effect=[first, second, asyncio.CancelledError()]
    )
    worker.control_redis = MagicMock()
    worker.control_redis.exists = AsyncMock(return_value=int(delivery_started))
    worker.is_cancelled = AsyncMock(return_value=False)
    worker._handle_unexpected_error = AsyncMock()

    async def process(job):
        if job is first:
            await asyncio.Event().wait()

    worker.process_job.side_effect = process
    await asyncio.wait_for(worker.run(), timeout=0.5)

    assert [call.args[0] for call in worker.process_job.await_args_list] == [first, second]
    worker.control_redis.exists.assert_awaited_once_with("job:delivery-started:slow")
    if delivery_started:
        worker._handle_unexpected_error.assert_not_awaited()
    else:
        worker._handle_unexpected_error.assert_awaited_once()
        job, error = worker._handle_unexpected_error.await_args.args
        assert job is first
        assert isinstance(error, TimeoutError)


@pytest.mark.asyncio
async def test_running_job_heartbeat_only_renews_its_own_reservation(redis_client):
    from types import SimpleNamespace

    job = SimpleNamespace(task_id="running", user_id=42, source="bot")
    worker = ExportWorker()
    worker.control_redis = redis_client
    await redis_client.set("active_export:42", "running", ex=30)
    redis_client.commands.clear()

    async def process(current):
        await worker.heartbeat(current.task_id)
        await worker.heartbeat("unrelated")

    worker.process_job = process
    await worker._process_job_with_deadline(job)
    await worker.heartbeat(job.task_id)

    renewals = [
        call[1:] for call in redis_client.commands
        if call[0] == "EVAL" and call[3] == "active_export:42"
    ]
    assert len(renewals) == 1
    script, keys, key, task, ttl = renewals[0]
    assert (keys, key, task, ttl) == (1, "active_export:42", "running", 3600)
    assert "redis.call('GET', KEYS[1]) == ARGV[1]" in script
    assert "redis.call('EXPIRE', KEYS[1], ARGV[2])" in script
    assert await redis_client.ttl("active_export:42") > 3500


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
    task = asyncio.create_task(worker._publish_liveness())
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


@pytest.mark.asyncio
@pytest.mark.parametrize("disabled,revoked,primary_ms,reserve_ms,maintenance,primary,fallback", [
    (False, False, 0, 0, False, "active", "ready"),
    (False, False, 50000, 0, False, "waiting", "active"),
    (False, False, 50000, 65000, True, "waiting", "waiting"),
    (True, False, 3000, 0, False, "waiting", "disabled"),
    (True, True, 0, 0, False, "active", "invalid"),
])
async def test_dashboard_heartbeat_is_fresh_read_only_and_anonymous(
        tmp_path, monkeypatch, disabled, revoked, primary_ms, reserve_ms, maintenance, primary, fallback, redis_client):
    worker = ExportWorker()
    worker._LIVENESS_FILE = tmp_path / "heartbeat"
    worker.running = True
    worker.control_redis = redis_client
    connected = SimpleNamespace(client=SimpleNamespace(is_connected=True), account="never expose")
    worker.router = SimpleNamespace(clients=[connected, None if disabled else connected],
                                    enabled=not disabled, fallback_invalid=revoked, local=[0, 0], retry_at=0)
    now = int(time.time() * 1000)
    for key, deadline in zip(ACCOUNT_STATUS_KEYS, (primary_ms, reserve_ms, 0, primary_ms if maintenance else 0)):
        if deadline:
            await redis_client.set(key, str(now + deadline))

    async def stop(seconds):
        assert seconds == 10
        worker.running = False

    monkeypatch.setattr("main.asyncio.sleep", stop)
    with patch("time.time", return_value=now / 1000):
        await worker._publish_liveness()
    value = await redis_client.get("worker:status:snapshot")
    assert 0 < await redis_client.ttl("worker:status:snapshot") <= 35
    data = json.loads(value)
    assert now // 1000 <= data.pop("generatedAt") <= int(time.time())
    assert data == {"primary": primary, "fallback": fallback, "maintenance": maintenance,
                    "primaryWait": primary_ms // 1000, "fallbackWait": reserve_ms // 1000}
    assert worker._LIVENESS_FILE.exists()


@pytest.mark.asyncio
async def test_dashboard_heartbeat_handles_reconnect_legacy_sessions_and_unavailable_redis():
    from worker_status import publish_worker_status

    redis = AsyncMock()
    redis.mget.return_value = [None] * 4
    reader = SimpleNamespace(client=SimpleNamespace(is_connected=True))
    now = time.monotonic()
    router = SimpleNamespace(clients=[reader, None], enabled=True, local=[now + 12, 0], retry_at=now + 15)
    await publish_worker_status(redis, router, None, False)
    signal = json.loads(redis.set.await_args.args[1])
    assert (signal["primary"], signal["primaryWait"]) == ("waiting", 12)
    assert (signal["fallback"], signal["fallbackWait"]) == ("reconnecting", 15)
    await publish_worker_status(redis, None, None, True)
    signal = json.loads(redis.set.await_args.args[1])
    assert (signal["primary"], signal["fallback"]) == ("invalid", "disabled")
    for invalid, connected, expected in ((False, True, "active"), (True, True, "invalid"), (False, False, "offline")):
        reader.client.is_connected = connected
        await publish_worker_status(redis, None, reader, invalid)
        signal = json.loads(redis.set.await_args.args[1])
        assert (signal["primary"], signal["fallback"]) == (expected, "disabled")
    redis.set.reset_mock()
    redis.mget.side_effect = ConnectionError("unavailable")
    await publish_worker_status(redis, router, None, False)
    redis.set.assert_not_awaited()
    redis.mget.side_effect = asyncio.CancelledError()
    with pytest.raises(asyncio.CancelledError):
        await publish_worker_status(redis, router, None, False)


@pytest.mark.asyncio
async def test_queued_lease_renewal_survives_redis_disconnect(caplog):
    worker = ExportWorker()
    worker.running = True
    worker.queue_consumer = AsyncMock()
    worker.queue_consumer.renew_waiting_export_leases.side_effect = TimeoutError("test outage")

    async def stop(_):
        worker.running = False

    with patch("main.asyncio.sleep", new=stop):
        await worker._renew_waiting_leases()

    worker.queue_consumer.renew_waiting_export_leases.assert_awaited_once()
    assert "Could not renew queued export leases" in caplog.text


@pytest.mark.asyncio
async def test_short_upstream_timeout_is_not_reported_as_job_deadline():
    from types import SimpleNamespace

    worker = ExportWorker()
    worker.process_job = AsyncMock(side_effect=TimeoutError("upstream"))
    worker._handle_unexpected_error = AsyncMock()

    with pytest.raises(TimeoutError, match="upstream"):
        await worker._process_job_with_deadline(SimpleNamespace(task_id="test"))

    worker._handle_unexpected_error.assert_not_awaited()


@pytest.mark.asyncio
async def test_job_deadline_finishes_an_accepted_cancellation(monkeypatch):
    from types import SimpleNamespace

    worker = ExportWorker()
    worker.is_cancelled = AsyncMock(return_value=True)
    worker._finalize_cancelled_job = AsyncMock()
    worker._handle_unexpected_error = AsyncMock()
    monkeypatch.setattr(main_module.settings, "JOB_TIMEOUT", 0.01)

    async def await_network(_):
        await asyncio.Event().wait()

    worker.process_job = await_network
    job = SimpleNamespace(task_id="already-cancelled")
    await worker._process_job_with_deadline(job)

    worker._finalize_cancelled_job.assert_awaited_once_with(job)
    worker._handle_unexpected_error.assert_not_awaited()


@pytest.mark.asyncio
async def test_worker_reports_redis_pressure_without_treating_noeviction_as_failure(caplog):
    worker = ExportWorker()
    await worker._check_queue_memory()
    worker.control_redis = AsyncMock()
    worker.control_redis.info.return_value = {"used_memory": 82, "maxmemory": 100}
    await worker._check_queue_memory()
    assert "Redis queue memory pressure" in caplog.text
    worker.control_redis.info.side_effect = TimeoutError("synthetic outage")
    await worker._check_queue_memory()


@pytest.mark.asyncio
async def test_noncooperative_job_cannot_hold_worker_or_overlap_next_job(monkeypatch):
    worker = ExportWorker()
    worker._JOB_STOP_GRACE_SECONDS = 0.01
    started, release = asyncio.Event(), asyncio.Event()

    async def stuck():
        started.set()
        try:
            await release.wait()
        except asyncio.CancelledError:
            await release.wait()

    task = asyncio.create_task(stuck())
    await started.wait()
    try:
        with patch("main.os._exit", side_effect=SystemExit(1)) as restart:
            with pytest.raises(SystemExit):
                await worker._stop_job(task)
            restart.assert_called_once_with(1)
    finally:
        release.set()
        await task
