"""Acceptance checks at the boundaries between queue, disk and Telegram."""

import asyncio
import errno
import json
import os
import sqlite3
from contextlib import asynccontextmanager, closing
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import httpx
import pytest
import redis.asyncio as aioredis

from config import settings
from delivery_journal import DeliveryJournal
from java_client import JavaBotClient
from main import ExportWorker
from message_cache import MessageCache
from models import ExportedMessage, ExportRequest
from pyrogram_client import ExportCancelled
from queue_consumer import QueueConsumer, _CLAIM_JOB_SCRIPT


@pytest.fixture
async def client(monkeypatch, tmp_path):
    monkeypatch.setattr(settings, "EXPORT_TEMP_DIR", str(tmp_path))
    monkeypatch.setattr(settings, "EXPORT_MIN_FREE_DISK_MB", 1)
    bot = JavaBotClient()
    bot.bot_token = "test"
    bot._http_client.post = AsyncMock(return_value=httpx.Response(
        200, json={"ok": True, "result": {"message_id": 71}},
    ))
    try:
        yield bot
    finally:
        await bot._http_client.aclose()


@pytest.fixture
async def open_cached_worker(client, tmp_path, monkeypatch):
    if os.environ.get("GITHUB_ACTIONS") != "true":
        pytest.skip("requires a disposable Redis service in CI")
    monkeypatch.setattr(settings, "WORKER_DIRECT_CACHE_EXPORT", True)
    monkeypatch.setattr(settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "false")
    redis = aioredis.from_url("redis://localhost:6379/13", decode_responses=True)
    async with redis:
        await redis.flushdb()

        @asynccontextmanager
        async def open_worker():
            cache = MessageCache(db_path=settings.CACHE_DB_PATH, artifact_enabled=False)
            await cache.initialize()
            queue = QueueConsumer()
            queue.redis_client = redis
            worker = ExportWorker()
            worker.initialize = AsyncMock(return_value=True)
            worker.cleanup = AsyncMock()
            worker._LIVENESS_FILE = tmp_path / "liveness"
            worker.queue_consumer = queue
            worker.control_redis = redis
            worker.message_cache = cache
            worker.java_client = client
            worker._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
            worker._verify_and_normalize_chat = AsyncMock(side_effect=lambda job: (True, job, {}, None))
            worker._create_tracker = AsyncMock(return_value=None)
            worker._covers_history = AsyncMock(return_value=False)
            worker._update_all_queue_positions = AsyncMock()
            worker._cache_stats_loop = AsyncMock()
            worker._retry_scheduled_acks = AsyncMock()
            worker._retire_scheduled_deliveries = AsyncMock()
            client.delivery_receipt = worker._record_delivery_receipt
            client.notify_user_failure = AsyncMock()
            try:
                yield worker
            finally:
                await cache.close()

        yield open_worker


@pytest.fixture
async def cached_worker(open_cached_worker):
    async with open_cached_worker() as worker:
        yield worker


@pytest.fixture
async def cached_pair(cached_worker):
    worker = cached_worker
    queue, redis, cache = worker.queue_consumer, worker.control_redis, worker.message_cache

    async def history(**kwargs):
        assert kwargs["min_id"] == 1
        for message in ():
            yield message

    worker.telegram_client = SimpleNamespace(get_messages_count=AsyncMock(return_value=1), get_chat_history=history)
    for user in (41, 42):
        job = ExportRequest(task_id=f"cached_{user}", user_id=user, user_chat_id=user, chat_id=-user)
        await cache.store_messages(job.chat_id, [
            ExportedMessage(id=1, date="2026-03-01T12:00:00", text=f"private-{user}"),
        ])
        await redis.rpush(queue.queue_name, job.model_dump_json())
        await redis.set(f"active_export:{user}", job.task_id)
    return worker


def prepare_restart(migrated):
    path = Path(settings.CACHE_DB_PATH)
    with closing(sqlite3.connect(path)) as db:
        db.executescript("PRAGMA auto_vacuum=NONE; VACUUM;")
        assert db.execute("PRAGMA auto_vacuum").fetchone() == (0,)
    path.chmod(0o600)
    if migrated:
        from cache_migration import migrate
        assert migrate(path, "a" * 40, "b" * 64) == "migrated"


def save_result(name, migrated, requests, bodies):
    if directory := os.getenv("CACHE_EVIDENCE"):
        (Path(directory) / f"{name}-{int(migrated)}").write_bytes(
            json.dumps([requests, bodies], ensure_ascii=False).encode()
        )


@pytest.mark.parametrize("migrated", [False, True], ids=["restart", "migration"])
async def test_new_manual_export_after_mid_history_cancel_fills_gap_and_sends_once(cached_worker, client, migrated):
    """A replacement may already be reserved when the old cancellation settles."""
    worker = cached_worker
    queue, cache, redis = worker.queue_consumer, worker.message_cache, worker.control_redis
    old = ExportRequest(task_id="manual_first", user_id=41, user_chat_id=41, chat_id=-100)
    new = old.model_copy(update={"task_id": "manual_again"})

    def item(number):
        return ExportedMessage(id=number, date="2026-03-01T12:00:00", text=f"fixture-line-{number}")

    await cache.store_messages(old.chat_id, [item(1)])
    await redis.rpush(queue.queue_name, old.model_dump_json())
    await redis.set("active_export:41", old.task_id)
    phase = "first"
    fetches = []

    async def history(**kwargs):
        fetches.append((phase, kwargs["min_id"], kwargs["offset_id"]))
        if phase == "first":
            yield item(3)
            # Model an accepted /cancel, then an immediate new request by the same owner.
            await redis.set("cancel_export:" + old.task_id, "1")
            await redis.set("active_export:41", new.task_id)
            await redis.rpush(queue.queue_name, new.model_dump_json())
            assert await kwargs["is_cancelled_fn"]()
            raise ExportCancelled("fixture: cancelled after first partial batch")
        for number in (3, 2, 1):
            if number > kwargs["min_id"] and (not kwargs["offset_id"] or number < kwargs["offset_id"]):
                yield item(number)

    worker.telegram_client = SimpleNamespace(get_messages_count=AsyncMock(return_value=3), get_chat_history=history)
    assert await queue.get_job() == old
    await asyncio.wait_for(worker._process_job_with_deadline(old), 5)
    assert await queue.is_job_cancelled(old.task_id)
    assert await redis.get("active_export:41") == new.task_id
    assert not await redis.exists("job:delivery-receipts:" + old.task_id)
    client._http_client.post.assert_not_awaited()

    bodies = []
    async def post(url, **kwargs):
        assert url.endswith("/sendDocument") and int(kwargs["data"]["chat_id"]) == 41
        bodies.append(kwargs["files"]["document"][1].read().decode())
        return httpx.Response(200, json={"ok": True, "result": {"message_id": 71}})
    client._http_client.post.side_effect = post
    await cache.close()
    prepare_restart(migrated)
    await cache.initialize()
    phase = "second"
    assert await queue.get_job() == new
    await asyncio.wait_for(worker._process_job_with_deadline(new), 5)
    assert await redis.get("job:completed:" + new.task_id)
    assert not await redis.exists("active_export:41", "job:cancelled_event:" + new.task_id)
    assert await redis.hget("job:delivery-receipts:" + new.task_id, "export_history.txt") == "71"
    assert len(bodies) == 1
    assert [bodies[0].count(f"fixture-line-{n}") for n in (1, 2, 3)] == [1, 1, 1]
    save_result("cancel", migrated, fetches, bodies)
    assert ("second", 1, 3) in fetches  # re-read the gap, not the whole original history


@pytest.mark.parametrize("migrated", [False, True], ids=["restart", "migration"])
async def test_fresh_worker_resumes_same_interrupted_manual_export(open_cached_worker, client, migrated):
    """Shutdown before delivery is retryable; a new process must not lose or duplicate the file."""
    job = ExportRequest(task_id="restart_mid_history", user_id=41, user_chat_id=41, chat_id=-100)
    def item(n):
        return ExportedMessage(id=n, date="2026-03-01T12:00:00", text=f"row-{n}.")

    reached = asyncio.Event()
    async def interrupted(**kwargs):
        assert kwargs["min_id"] == 1
        yield item(6)
        yield item(5)  # this pair reaches disk; no successful range/end-of-history yet
        reached.set()
        await asyncio.Event().wait()

    async with open_cached_worker() as worker:
        queue = worker.queue_consumer
        redis = worker.control_redis
        worker._CACHE_BATCH_SIZE = 2
        await worker.message_cache.store_messages(job.chat_id, [item(1)])
        await redis.rpush(queue.queue_name, job.model_dump_json())
        await redis.set("active_export:41", job.task_id)
        worker.telegram_client = SimpleNamespace(get_chat_history=interrupted, get_messages_count=AsyncMock(return_value=6))
        assert await queue.get_job() == job
        task = asyncio.create_task(worker._process_job_with_deadline(job))
        try:
            await asyncio.wait_for(reached.wait(), 5)
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        assert task.cancelled()
        assert not await redis.exists("job:completed:" + job.task_id, "job:failed:" + job.task_id,
                                      "job:delivery-started:" + job.task_id)
        assert await redis.llen(queue.staging_name) == 1
        assert await worker.message_cache.count_messages(job.chat_id, 1, 6) == 3
        client._http_client.post.assert_not_awaited()

    prepare_restart(migrated)
    requests, uploads = [], []
    async def resume(**kw):
        requests.append((kw["min_id"], kw["offset_id"]))
        for n in range(6, 0, -1):
            if n > kw["min_id"] and (not kw["offset_id"] or n < kw["offset_id"]):
                yield item(n)
    async def upload(url, **kw):
        assert url.endswith("/sendDocument") and int(kw["data"]["chat_id"]) == 41
        uploads.append(kw["files"]["document"][1].read().decode())
        return httpx.Response(200, json={"ok": True, "result": {"message_id": 89}})
    client._http_client.post.side_effect = upload

    async with open_cached_worker() as worker:
        queue = worker.queue_consumer
        redis = worker.control_redis
        worker.telegram_client = SimpleNamespace(get_chat_history=resume, get_messages_count=AsyncMock(return_value=6))
        assert await queue.recover_staging_jobs() == 1
        assert await queue.get_job() == job
        await asyncio.wait_for(worker._process_job_with_deadline(job), 5)
        save_result("resume", migrated, requests, uploads)
        assert (1, 5) in requests  # missing range exactly 2..4; rows 5 and 6 were already durable
        assert len(uploads) == 1
        assert [uploads[0].count(f"row-{n}.") for n in range(1, 7)] == [1] * 6
        assert await redis.get("job:completed:" + job.task_id)
        assert await redis.hget("job:delivery-receipts:" + job.task_id, "export_history.txt") == "89"
        assert not await redis.exists("active_export:41", "staging:jobs")
        assert await queue.recover_staging_jobs() == 0
        assert await redis.llen(queue.queue_name) == await redis.llen(queue.staging_name) == 0
        client.notify_user_failure.assert_not_awaited()


@pytest.mark.parametrize("case", ["access_denied", "private_chat", "unexpected", "recovery"])
@pytest.mark.parametrize("decision", ["stopped_during_admission", "unavailable", "active"])
async def test_only_current_schedule_can_send_failure_notice(cached_worker, client, monkeypatch, case, decision):
    worker = cached_worker
    queue, redis = worker.queue_consumer, worker.control_redis
    job = ExportRequest(task_id="scheduled_fail", source="subscription", subscription_id=81,
                        user_id=41, user_chat_id=41, chat_id=-100, language="ru")
    await redis.rpush(queue.subscription_queue_name, job.model_dump_json())
    assert await queue.get_job() == job
    # Keep the real localized notification code, but no request leaves this test.
    monkeypatch.setattr(client, "notify_user_failure", JavaBotClient.notify_user_failure.__get__(client))
    checks = []
    unavailable = decision == "unavailable"
    async def current(url, *, params, headers, timeout):
        assert url.endswith("/scheduled-recaps/scheduled_fail/current")
        assert params == {"owner": 41, "subscriptionId": 81}
        checks.append(url)
        return httpx.Response(503 if unavailable else 200, request=httpx.Request("GET", url),
                              json={"current": decision != "stopped_during_admission" or len(checks) == 1})
    monkeypatch.setattr(client._http_client, "get", current)
    if case in ("access_denied", "private_chat"):
        info = (False, None, "CHANNEL_PRIVATE") if case == "access_denied" else (True, {"type": "private"}, None)
        worker.telegram_client = SimpleNamespace(verify_and_get_info=AsyncMock(return_value=info))
        access, *_ = await ExportWorker._verify_and_normalize_chat(worker, job)
        assert not access
    elif case == "unexpected":
        await worker._handle_unexpected_error(job, TimeoutError("fixture"))
    else:
        for _ in range(2):
            assert await queue.recover_staging_jobs() == 1
            assert await queue.get_job() == job
        assert await queue.recover_staging_jobs() == 0
        await worker._notify_recovery_review_failures()
    assert await redis.exists("job:failed:" + job.task_id)
    assert len(checks) == (1 if unavailable else 2)
    if decision == "active":
        assert client._http_client.post.await_count == 1
        call = client._http_client.post.await_args
        assert call.args[0].endswith("/sendMessage") and int(call.kwargs["data"]["chat_id"]) == 41
    else:
        client._http_client.post.assert_not_awaited()
    if case == "recovery":
        marker = "recovery:review:notified:" + job.task_id
        assert await redis.get(marker) == ("finalized" if unavailable else "1")
        if unavailable:
            unavailable = False
            # Recheck only the failed job's notice, without finalizing or exporting again.
            await worker._notify_recovery_review_failures()
            client._http_client.post.assert_awaited_once()
            assert await redis.get(marker) == "1"
        await worker._notify_recovery_review_failures()
        assert client._http_client.post.await_count == (0 if decision == "stopped_during_admission" else 1)


async def test_cached_uploads_finish_out_of_order_without_crossing_receipts(cached_pair, client):
    worker = cached_pair
    redis = worker.control_redis
    first_upload = asyncio.Event()
    release_first = asyncio.Event()
    second_done = asyncio.Event()
    bodies = {}

    async def post(url, **kwargs):
        assert url.endswith("/sendDocument")
        user = int(kwargs["data"]["chat_id"])
        bodies[user] = kwargs["files"]["document"][1].read()
        if user == 41:
            first_upload.set()
            await release_first.wait()
        return httpx.Response(200, json={"ok": True, "result": {"message_id": user + 100}})

    commit = worker._commit_confirmed_delivery

    async def committed(job, receipt):
        result = await commit(job, receipt)
        if job.user_id == 42 and result:
            second_done.set()
        return result

    client._http_client.post.side_effect = post
    worker._commit_confirmed_delivery = committed
    runner = asyncio.create_task(worker.run())
    try:
        await asyncio.wait_for(first_upload.wait(), 5)
        await asyncio.wait_for(second_done.wait(), 5)
        assert await redis.smembers("staging:jobs") == {"cached_41"}
        assert await redis.get("active_export:41") == "cached_41"
        assert not await redis.exists("active_export:42")
    finally:
        worker.running = False
        release_first.set()
        await asyncio.wait_for(runner, 5)
    assert client._http_client.post.await_count == 2
    client.notify_user_failure.assert_not_called()
    assert not await redis.exists("staging:jobs", "active_export:41", "active_processing_job")
    for user in (41, 42):
        assert f"private-{user}".encode() in bodies[user]
        assert f"private-{83 - user}".encode() not in bodies[user]
        assert await redis.exists(f"job:completed:cached_{user}")
        assert await redis.hget(f"job:delivery-receipts:cached_{user}", "export_history.txt") == str(user + 100)


async def test_lost_claim_during_upload_finalizes_before_staging_recovery(cached_pair, client):
    """The queue connection drops after LMOVE while Telegram confirms another job."""
    worker = cached_pair
    queue, redis = worker.queue_consumer, worker.control_redis
    queue.redis_url = "redis://localhost:6379/13"
    assert await queue.connect()
    original_eval = queue.redis_client.eval
    reconnect = queue.connect
    commit = worker._commit_confirmed_delivery
    first_upload, disconnected, pending, done = (asyncio.Event() for _ in range(4))
    recipients, commits = [], []

    async def lose_second_claim(script, *args):
        result = await original_eval(script, *args)
        if script == _CLAIM_JOB_SCRIPT and result and "cached_42" in result[1]:
            await first_upload.wait()
            raise aioredis.TimeoutError("lost reply after LMOVE")
        return result

    async def reconnect_after_confirmation():
        disconnected.set()
        await pending.wait()
        return await reconnect()

    async def post(url, **kwargs):
        user = int(kwargs["data"]["chat_id"])
        recipients.append(user)
        if user == 41:
            first_upload.set()
            await disconnected.wait()
        return httpx.Response(200, json={"ok": True, "result": {"message_id": user + 100}})

    async def committed(job, receipt):
        result = await commit(job, receipt)
        commits.append((job.user_id, result))
        if not result:
            pending.set()
        if job.user_id == 42 and result:
            done.set()
        return result

    queue.redis_client.eval = lose_second_claim
    queue.connect = reconnect_after_confirmation
    worker._commit_confirmed_delivery = committed
    client._http_client.post.side_effect = post
    runner = asyncio.create_task(worker.run())
    try:
        await asyncio.wait_for(done.wait(), 10)
    finally:
        disconnected.set()
        pending.set()
        worker.running = False
        try:
            await asyncio.wait_for(runner, 5)
        finally:
            await queue.disconnect()
    assert recipients == [41, 42]
    assert commits == [(41, False), (41, True), (42, True)]
    client.notify_user_failure.assert_not_called()
    assert not worker._pending_deliveries
    assert not await redis.exists("staging:jobs", queue.queue_name + "_recovery_review", "active_processing_job")
    for user in recipients:
        assert await redis.exists(f"job:completed:cached_{user}")
        assert not await redis.exists(f"active_export:{user}")
        assert await redis.hget(f"job:delivery-receipts:cached_{user}", "export_history.txt") == str(user + 100)


async def test_manual_export_completes_during_own_scheduled_recap(cached_worker, client, tmp_path, monkeypatch):
    """Same chat, same recipient, one suspended recap and another subscription queued."""
    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "true")
    worker = cached_worker
    queue, redis, cache = worker.queue_consumer, worker.control_redis, worker.message_cache
    client.scheduled_ack_journal = DeliveryJournal(tmp_path / "acks.db")
    waiting, release, completed = (asyncio.Event() for _ in range(3))
    trace = []
    commit = worker._commit_confirmed_delivery

    async def committed(job, receipt):
        result = await commit(job, receipt)
        if result and job.source == "bot":
            completed.set()
        return result

    async def post(url, **kwargs):
        if url.endswith("/prepare"):
            assert "scheduled-content" in kwargs["json"]["text"]
            trace.append("prepare")
            return httpx.Response(200, request=httpx.Request("POST", url), json={"status": "pending"})
        if url.endswith("/ack"):
            trace.append("ack")
            return httpx.Response(200)
        assert url.endswith("/sendDocument")
        assert int(kwargs["data"]["chat_id"]) == 41
        body = kwargs["files"]["document"][1].read()
        if kwargs["data"].get("caption") == "recap":
            assert b"scheduled-content" in body and b"manual-content" not in body
            trace.append("scheduled")
        else:
            assert b"manual-content" in body and b"scheduled-content" not in body
            trace.append("manual")
        return httpx.Response(200, json={"ok": True, "result": {"message_id": len(trace)}})

    async def status(url, **kwargs):
        assert url.endswith("/scheduled_41")
        waiting.set()
        await release.wait()
        return httpx.Response(200, request=httpx.Request("GET", url),
                              json={"status": "ready", "text": "recap", "deliveryId": "id"})

    worker._commit_confirmed_delivery = committed
    client._http_client.post.side_effect = post
    client._http_client.get = AsyncMock(side_effect=status)
    await cache.store_messages(-41, [
        ExportedMessage(id=1, date="2026-03-01T12:00:00", text="scheduled-content"),
        ExportedMessage(id=2, date="2026-03-02T12:00:00", text="manual-content"),
    ])
    await cache.mark_date_range_checked(-41, "2026-03-01", "2026-03-02")
    scheduled = ExportRequest(
        task_id="scheduled_41", user_id=41, user_chat_id=41, chat_id=-41, source="subscription",
        subscription_id=7, from_date="2026-03-01T00:00:00", to_date="2026-03-01T23:59:59",
    )
    pending = scheduled.model_copy(update={"task_id": "pending_41", "subscription_id": 8})
    manual = ExportRequest(
        task_id="cached_41", user_id=41, user_chat_id=41, chat_id=-41,
        from_date="2026-03-02T00:00:00", to_date="2026-03-02T23:59:59",
    )
    await redis.rpush(queue.subscription_queue_name, scheduled.model_dump_json())
    runner = asyncio.create_task(worker.run())
    try:
        await asyncio.wait_for(waiting.wait(), 5)
        await redis.rpush(queue.subscription_queue_name, pending.model_dump_json())
        await redis.set("active_export:41", manual.task_id)
        await redis.rpush(queue.queue_name, manual.model_dump_json())
        await asyncio.wait_for(completed.wait(), 5)
        assert trace == ["prepare", "manual"]
        assert not await redis.exists("active_export:41", "job:delivery-started:scheduled_41")
        assert await redis.smembers("staging:jobs") == {scheduled.task_id}
        assert await redis.llen(queue.subscription_queue_name) == 1
    finally:
        worker.running = False
        release.set()
        await asyncio.wait_for(runner, 5)
    assert trace == ["prepare", "manual", "scheduled", "ack"]
    assert client.scheduled_ack_journal.pending_scheduled_acks() == []
    assert not await redis.exists("staging:jobs", "active_processing_job")
    assert await redis.exists("job:completed:cached_41", "job:completed:scheduled_41") == 2
    client.notify_user_failure.assert_not_called()


@pytest.mark.parametrize(("interrupt", "direct"), [
    ("unlink", False), ("optional_offer", False), ("upload", False),
    ("partial", False), ("last_receipt", False), ("last_receipt", True),
])
async def test_delivery_outcome_survives_next_queue_poll(client, tmp_path, monkeypatch, interrupt, direct):
    if os.environ.get("GITHUB_ACTIONS") != "true":
        pytest.skip("requires a disposable Redis service in CI")
    redis = aioredis.from_url("redis://localhost:6379/13", decode_responses=True)
    async with redis:
        await redis.flushdb()
        queue = QueueConsumer()
        queue.redis_client = redis
        job = ExportRequest(task_id="boundary", user_id=41, user_chat_id=41, chat_id=100, limit=1)
        if interrupt == "last_receipt":
            monkeypatch.setattr(settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
            # The Java scheduler is outside this queue-to-Telegram test.
            async def current(url, *, params, headers, timeout):
                assert url.endswith("/scheduled-recaps/boundary/current")
                assert params == {"owner": 41, "subscriptionId": 81}
                assert timeout == 30
                return httpx.Response(200, request=httpx.Request("GET", url), json={"current": True})

            monkeypatch.setattr(client._http_client, "get", current)
            client._http_client.post.return_value = httpx.Response(
                200, json={"ok": True, "result": [{"message_id": 71}, {"message_id": 72}]},
            )
            job = ExportRequest(
                task_id="boundary", user_id=41, user_chat_id=41, chat_id=100,
                source="subscription", subscription_id=81, from_date="2026-03-01T04:30:00",
                to_date="2026-03-02T04:29:59",
            )
        payload = job.model_dump_json()
        if job.subscription_id:
            await redis.rpush(queue.subscription_queue_name, payload)
        else:
            await redis.rpush(queue.queue_name, payload)
            await redis.set("active_export:41", job.task_id)
        assert await queue.get_job() == job

        worker = ExportWorker()
        worker.control_redis = redis
        worker.queue_consumer = queue
        worker.java_client = client
        worker._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
        worker._verify_and_normalize_chat = AsyncMock(return_value=(True, job, {}, None))
        worker._run_cache_aware_export = AsyncMock(return_value=(1, [
            ExportedMessage(id=1, date="2026-03-01T12:00:00", text="sample"),
        ]))
        client.delivery_receipt = worker._record_delivery_receipt
        output = tmp_path / "converted.txt"
        output.write_text("sample")
        client._upload_file_to_java = AsyncMock(return_value=str(output))
        if direct:
            monkeypatch.setattr(settings, "WORKER_DIRECT_CACHE_EXPORT", True)
            worker.message_cache = MagicMock(enabled=True)
            async def direct_cache(*args):
                worker._job.direct = True
                return worker._run_cache_aware_export.return_value

            worker._run_cache_aware_export.side_effect = direct_cache
            client._stream_messages_to_cleaned_text = AsyncMock(return_value=str(output))
        client.notify_user_failure = AsyncMock()
        monkeypatch.setenv("AI_ANALYSIS_ENABLED", "true" if interrupt == "optional_offer" else "false")
        stalled = asyncio.Event()

        async def stall(*args, **kwargs):
            stalled.set()
            await asyncio.Event().wait()

        async def deadline(state):
            await stalled.wait()
            state["timeout_reason"] = "absolute"
            raise TimeoutError()

        worker._job_timeout_watchdog = deadline
        if interrupt == "optional_offer":
            client._prepare_analysis = AsyncMock(return_value={
                "id": "test", "label": "Recap", "callback": "ai:offer:test",
            })

            async def post_with_stalled_bind(url, **kwargs):
                if url.endswith("/ai/bind"):
                    await stall()
                return client._http_client.post.return_value

            client._http_client.post.side_effect = post_with_stalled_bind
        elif interrupt == "upload":
            client._http_client.post.side_effect = stall
        elif interrupt in ("partial", "last_receipt"):
            monkeypatch.setattr("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 5)
            output.write_text("abcdёж", encoding="utf-8")

            async def submit(*args, **kwargs):
                if interrupt == "partial" and client._http_client.post.await_count == 2:
                    await stall()
                return client._http_client.post.return_value

            async def record(task_id, filename, message_id):
                if interrupt == "last_receipt" and filename.startswith("part2_"):
                    await stall()
                await worker._record_delivery_receipt(task_id, filename, message_id)

            client._http_client.post.side_effect = submit
            client.delivery_receipt = record
        else:
            unlink = os.unlink

            def fail_output_cleanup(path, **kwargs):
                if path == str(output):
                    raise OSError(errno.EIO, "cleanup failed after upload")
                unlink(path, **kwargs)

            monkeypatch.setattr(os, "unlink", fail_output_cleanup)

        await asyncio.wait_for(worker._process_job_with_deadline(job), 10)
        if direct:
            client._stream_messages_to_cleaned_text.assert_awaited_once()
            client._upload_file_to_java.assert_not_awaited()
        else:
            client._upload_file_to_java.assert_awaited_once()
        if interrupt == "last_receipt":
            # Restart before Redis has seen the final per-part receipt.
            resumed = ExportWorker()
            resumed.control_redis = redis
            resumed.queue_consumer = queue
            resumed._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
            resumed._pending_deliveries.update(resumed._delivery_journal.pending())
            assert resumed._pending_deliveries["boundary"]["bytes_count"] == 8
            await resumed._resume_confirmed_deliveries()
        else:
            await worker._resume_confirmed_deliveries()
        assert await queue.get_job() is None
        if interrupt in ("partial", "last_receipt"):
            if job.subscription_id:
                client._http_client.post.assert_awaited_once()
                assert client._http_client.post.await_args.args[0].endswith("/sendMediaGroup")
            else:
                assert client._http_client.post.await_count == 2
            name = "export_2026-03-01_2026-03-02.txt" if job.subscription_id else "export_history.txt"
            assert await redis.hgetall("job:delivery-receipts:boundary") == {f"part1_{name}": "71"}
        elif interrupt == "optional_offer":
            assert client._http_client.post.await_count == 2
        else:
            client._http_client.post.assert_awaited_once()
        assert not await redis.exists("job:failed:boundary")
        client.notify_user_failure.assert_not_awaited()
        if interrupt in ("upload", "partial"):
            assert not await redis.exists("job:completed:boundary")
            assert await redis.lrange(queue.queue_name + "_recovery_review", 0, -1) == [payload]
        else:
            if interrupt != "last_receipt":
                assert await redis.hget("job:delivery-receipts:boundary", "export_history.txt") == "71"
            assert await redis.exists("job:completed:boundary")
            events = await redis.xrange(settings.STATS_STREAM_KEY)
            assert [json.loads(data["payload"])["status"] for _, data in events] == ["completed"]
            if job.subscription_id:
                event = json.loads(events[0][1]["payload"])
                assert event["subscription_id"] == 81
                assert event["to_date"] == "2026-03-02T04:29:59"
            else:
                assert "to_date" not in json.loads(events[0][1]["payload"])
        assert not await redis.llen(queue.staging_subscription_name)
        assert not await redis.llen(queue.staging_name)
        assert not await redis.exists("active_export:41")


@pytest.mark.parametrize("stage", ["conversion_input", "multipart"])
async def test_plain_exports_observe_disk_reserve_before_staging(client, tmp_path, monkeypatch, stage):
    monkeypatch.setattr("java_client.shutil.disk_usage", lambda _: SimpleNamespace(free=1024))
    if stage == "conversion_input":
        with pytest.raises(OSError):
            await client._stream_to_temp_json([
                ExportedMessage(id=1, date="2026-03-01T12:00:00", text="x" * 2048),
            ], 1)
        assert not list(tmp_path.glob("tg_stream_*"))
    else:
        monkeypatch.setattr("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 2048)
        path = tmp_path / "large.txt"
        path.write_bytes(b"x" * 4096)
        with pytest.raises(OSError):
            await client._send_file_path_to_user(41, "split", str(path), "export.txt")
        assert not list(tmp_path.glob("tg_part_*"))
    client._http_client.post.assert_not_awaited()


async def test_jsonl_flush_failure_discards_partial_spool(tmp_path, monkeypatch):
    monkeypatch.setattr(settings, "EXPORT_TEMP_DIR", str(tmp_path))
    monkeypatch.setattr(settings, "EXPORT_MIN_FREE_DISK_MB", 1)
    worker = ExportWorker()
    worker._create_tracker = AsyncMock(return_value=None)
    worker._await_count_with_cancellation = AsyncMock(return_value=1)
    worker._bail_if_cancelled_after_counting = AsyncMock(return_value=False)
    worker.telegram_client = MagicMock()

    async def history(**kwargs):
        yield ExportedMessage(id=1, date="2026-03-01T12:00:00", text="private")

    worker.telegram_client.get_chat_history = history
    fdopen = os.fdopen

    def fail_final_flush(*args, **kwargs):
        stream = fdopen(*args, **kwargs)
        close = stream.close

        def no_space():
            close()
            raise OSError(errno.ENOSPC, "final buffered write failed")

        stream.close = no_space
        return stream

    monkeypatch.setattr(os, "fdopen", fail_final_flush)
    with pytest.raises(OSError, match="final buffered write"):
        await worker._fetch_all_messages(ExportRequest(task_id="flush", user_id=41, chat_id=100, limit=1))
    assert not list(Path(tmp_path).rglob("*.jsonl"))


@pytest.mark.parametrize("stage", ["save", "extend"])
async def test_artifact_copies_leave_disk_reserve_for_delivery_journal(client, tmp_path, monkeypatch, stage):
    from message_cache import MessageCache

    cache = MessageCache(db_path=str(tmp_path / "cache.db"), artifact_enabled=True, artifact_min_bytes=1)
    await cache.initialize()
    try:
        path = tmp_path / "ready.txt"
        path.write_bytes(b"x" * 2048)
        if stage == "extend":
            await cache.store_messages(100, [
                ExportedMessage(id=i, date="2026-03-01T12:00:00", text="x" * 2048) for i in [1, 2]
            ])
            assert await cache.save_full_export_artifact(100, 0, 1, 1, str(path))

        # More space than the configured floor, but the copy would cross it.
        monkeypatch.setattr("java_client.shutil.disk_usage", lambda _: SimpleNamespace(free=1024**2 + 1024))
        if stage == "save":
            assert await cache.save_full_export_artifact(100, 0, 1, 1, str(path)) is None
            assert not list(tmp_path.rglob("*.tmp"))
        else:
            context = {"chat_id": 100, "topic_id": 0, "coverage_max_id": 2, "message_count": 2}
            try:
                result = await client._try_extend_full_export_artifact(
                    SimpleNamespace(task_id="extend"), cache, context
                )
            except OSError:
                result = None
            assert result is None
            assert not list(tmp_path.glob("tg_direct_inc_*"))
        assert path.stat().st_size == 2048
    finally:
        await cache.close()
