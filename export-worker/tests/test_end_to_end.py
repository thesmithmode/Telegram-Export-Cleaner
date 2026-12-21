
import asyncio
import json
import pytest
from unittest.mock import AsyncMock, MagicMock, Mock, patch

from models import ExportRequest, ExportResponse, ExportedMessage
from java_client import ProgressTracker

def _make_mock_java_client():
    client = AsyncMock()
    client.send_progress_update = AsyncMock(return_value=12345)
    client.create_progress_tracker = lambda uid, tid, **kwargs: ProgressTracker(
        client, uid, tid,
        topic_name=kwargs.get("topic_name"),
        progress_message_id=kwargs.get("progress_message_id"),
        cancel_button_text=kwargs.get("cancel_button_text"),
        cancelled_fn=kwargs.get("cancelled_fn"),
    )
    return client

@pytest.mark.asyncio
class TestExportWorkerE2E:

    async def test_real_redis_claim_is_idle_safe_and_commits_staging_metadata(self):
        import redis.asyncio as aioredis
        from queue_consumer import QueueConsumer

        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"

            redis = aioredis.from_url("redis://localhost:6379/13", decode_responses=True)
            try:
                try:
                    await redis.ping()
                except Exception:
                    pytest.skip("real Redis is required for Lua queue integration")
                await redis.flushdb()
                consumer = QueueConsumer()
                consumer.redis_client = redis

                # The seventh KEYS entry is the staging set, not another queue.
                await redis.sadd("staging:jobs", "stale-idle-entry")
                assert await consumer.get_job() is None
                assert await redis.sismember("staging:jobs", "stale-idle-entry")

                # Even when a subscription is due, its lane must stay intact
                # while another scheduled run is waiting on the provider.
                scheduled = ExportRequest(
                    task_id="scheduled_waiting", user_id=43, user_chat_id=43,
                    chat_id=101, source="subscription", subscription_id=7,
                )
                scheduled_payload = scheduled.model_dump_json()
                await redis.rpush(consumer.subscription_queue_name, scheduled_payload)
                consumer._interactive_claims = 8
                assert await consumer.get_job(interactive_only=True) is None
                assert not await redis.exists("staging:meta:scheduled_waiting")

                job = ExportRequest(
                    task_id="export_atomic_claim", user_id=42, user_chat_id=42,
                    chat_id=100, limit=0,
                )
                payload = json.dumps(job.model_dump())
                await redis.rpush(consumer.queue_name, payload)
                claimed = await consumer.get_job(interactive_only=True)

                assert claimed is not None and claimed.task_id == job.task_id
                assert await redis.llen(consumer.queue_name) == 0
                assert await redis.lrange(consumer.staging_name, 0, -1) == [payload]
                assert await redis.sismember("staging:jobs", job.task_id)
                meta = json.loads(await redis.get(f"staging:meta:{job.task_id}"))
                assert meta == {"queue": consumer.staging_name, "payload": payload}
                # Keep the regular lane busy to check that fairness survived.
                await redis.rpush(consumer.queue_name, job.model_copy(update={"task_id": "next"}).model_dump_json())
                assert (await consumer.get_job()).task_id == scheduled.task_id
                assert await redis.llen(consumer.queue_name) == 1
                assert await redis.llen(consumer.subscription_queue_name) == 0
                assert await redis.lrange(consumer.staging_subscription_name, 0, -1) == [scheduled_payload]
                assert json.loads(await redis.get("staging:meta:scheduled_waiting")) == {
                    "queue": consumer.staging_subscription_name, "payload": scheduled_payload,
                }
            finally:
                await redis.aclose()

    async def test_real_redis_discards_invalid_payload_with_matching_metadata(self):
        import redis.asyncio as aioredis
        from queue_consumer import QueueConsumer

        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"

            queue_settings.STATS_STREAM_KEY = "stats:events"
            redis = aioredis.from_url("redis://localhost:6379/12", decode_responses=True)
            try:
                try:
                    await redis.ping()
                except Exception:
                    pytest.skip("real Redis is required for Lua queue integration")
                await redis.flushdb()
                consumer = QueueConsumer()
                consumer.redis_client = redis
                invalid = json.dumps({"task_id": "invalid_schema"})
                await redis.rpush(consumer.queue_name, invalid)
                await redis.set("cancel_export:invalid_schema", "1")

                assert await consumer.get_job() is None
                assert not await redis.exists("cancel_export:invalid_schema")
                assert await redis.llen(consumer.queue_name) == 0
                assert await redis.llen(consumer.staging_name) == 0
                assert not await redis.sismember("staging:jobs", "invalid_schema")
                assert await redis.get("staging:meta:invalid_schema") is None
                dead_letter = await redis.lrange(f"{consumer.queue_name}_dead", 0, -1)
                assert len(dead_letter) == 1
                assert json.loads(dead_letter[0])["raw"] == invalid
            finally:
                await redis.aclose()

    async def test_real_redis_rejects_claim_metadata_collision(self):
        import redis.asyncio as aioredis
        from queue_consumer import QueueConsumer

        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"

            redis = aioredis.from_url("redis://localhost:6379/11", decode_responses=True)
            try:
                try:
                    await redis.ping()
                except Exception:
                    pytest.skip("real Redis is required for Lua queue integration")
                await redis.flushdb()
                consumer = QueueConsumer()
                consumer.redis_client = redis
                queued = json.dumps({"task_id": "collision", "user_id": 1, "chat_id": 2})
                other = json.dumps({"task_id": "collision", "user_id": 2, "chat_id": 3})
                await redis.rpush(consumer.queue_name, queued, json.dumps({
                    "task_id": "later", "user_id": 3, "chat_id": 4,
                }))
                await redis.set("staging:meta:collision", json.dumps({
                    "queue": consumer.staging_name, "payload": other,
                }))

                assert await consumer.get_job() is None
                dead = await redis.lrange(f"{consumer.queue_name}_dead", 0, -1)
                assert [json.loads(entry)["raw"] for entry in dead] == [queued]
                assert (await consumer.get_job()).task_id == "later"
                assert await redis.get("staging:meta:collision") == json.dumps({
                    "queue": consumer.staging_name, "payload": other,
                })
            finally:
                await redis.aclose()

    async def test_real_redis_discard_does_not_remove_other_claim_metadata(self):
        import redis.asyncio as aioredis
        from queue_consumer import QueueConsumer

        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"

            queue_settings.STATS_STREAM_KEY = "stats:events"
            redis = aioredis.from_url("redis://localhost:6379/10", decode_responses=True)
            try:
                try:
                    await redis.ping()
                except Exception:
                    pytest.skip("real Redis is required for Lua queue integration")
                await redis.flushdb()
                consumer = QueueConsumer()
                consumer.redis_client = redis
                rejected = '{"task_id":"same-id","bad":true}'
                live = '{"task_id":"same-id","user_id":7,"chat_id":9}'
                await redis.rpush(consumer.staging_name, rejected)
                await redis.rpush(consumer.staging_name, live)
                await redis.sadd("staging:jobs", "same-id")
                await redis.set("staging:meta:same-id", json.dumps({
                    "queue": consumer.staging_name, "payload": live,
                }))

                await consumer._move_to_dlq(rejected, "Validation error", consumer.staging_name)
                assert not await redis.exists("stats:events")

                assert await redis.lrange(consumer.staging_name, 0, -1) == [live]
                assert await redis.sismember("staging:jobs", "same-id")
                meta = json.loads(await redis.get("staging:meta:same-id"))
                assert meta["payload"] == live
            finally:
                await redis.aclose()

    async def test_staging_recovery_quarantines_after_bounded_attempts(self):
        import redis.asyncio as aioredis
        from queue_consumer import QueueConsumer

        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"
            queue_settings.STATS_STREAM_KEY = "stats:events"

            # Use real Redis because fakeredis does not execute this Lua recovery
            # transaction. The end-to-end CI environment provides Redis locally.
            redis = aioredis.from_url("redis://localhost:6379/14", decode_responses=True)
            await redis.flushdb()
            consumer = QueueConsumer()
            consumer.redis_client = redis
            job = ExportRequest(
                task_id="export_bounded_recovery",
                user_id=42,
                user_chat_id=42,
                chat_id=100,
                limit=0,
            )
            payload = json.dumps(job.model_dump())
            await redis.rpush(consumer.staging_name, payload)
            await redis.sadd("staging:jobs", job.task_id)
            await redis.set(
                f"staging:meta:{job.task_id}",
                json.dumps({"queue": consumer.staging_name, "payload": payload}),
            )

            try:
                for attempt in (1, 2):
                    assert await consumer.recover_staging_jobs() == 1
                    assert await redis.llen(consumer.queue_name) == 1
                    assert 0 < await redis.ttl(f"staging:recovery-attempts:{job.task_id}") <= 30 * 24 * 60 * 60
                    # Simulate the worker claiming then crashing before completion.
                    assert await redis.lmove(
                        consumer.queue_name, consumer.staging_name, "LEFT", "RIGHT"
                    ) == payload
                    await redis.sadd("staging:jobs", job.task_id)

                assert await consumer.recover_staging_jobs() == 0
                assert await redis.llen(consumer.queue_name) == 0
                assert await redis.llen(consumer.staging_name) == 0
                review = await redis.lrange(
                    f"{consumer.queue_name}_recovery_review", 0, -1
                )
                assert review == [payload]
                records = await redis.lrange(
                    f"recovery:review:meta:{consumer.queue_name}_recovery_review", 0, -1
                )
                assert len(records) == 1
                record = json.loads(records[0])
                assert record["reason"] == "max_recovery_attempts_exceeded"
                assert record["recovery_attempts"] == 3
                assert await redis.get(f"staging:recovery-attempts:{job.task_id}") is None
            finally:
                await redis.aclose()

    @pytest.mark.parametrize("owns_reservation", [True, False])
    @pytest.mark.parametrize("markers_expired", [False, True])
    async def test_unconfirmed_delivery_allows_new_export_without_automatic_resend(
        self, owns_reservation, markers_expired, monkeypatch
    ):
        import uuid
        import redis.asyncio as aioredis
        import queue_consumer
        from queue_consumer import QueueConsumer

        redis = aioredis.from_url("redis://localhost:6379/14", decode_responses=True)
        try:
            await redis.ping()
        except (aioredis.ConnectionError, aioredis.TimeoutError):
            await redis.aclose()
            pytest.skip("real Redis required for recovery ownership test")
        monkeypatch.setattr(queue_consumer, "MAX_RECOVERY_REVIEW_ENTRIES", 1)
        suffix = uuid.uuid4().hex
        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 14
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = f"test_review_{suffix}"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"
            consumer = QueueConsumer()
            consumer.redis_client = redis

        owner = 3100000000000 + int(suffix[:8], 16)
        task = f"test_delivery_{suffix}"
        job = ExportRequest(task_id=task, user_id=owner, user_chat_id=owner, chat_id=100, limit=0)
        payload = json.dumps(job.model_dump())
        active = f"active_export:{owner}"
        reservation = task if owns_reservation else "newer_export"
        started = f"job:delivery-started:{task}"
        meta = f"staging:meta:{task}"
        review = f"{consumer.queue_name}_recovery_review"
        try:
            await redis.rpush(review, "old payload")
            await redis.rpush(f"recovery:review:meta:{review}", "old record")
            await redis.rpush(consumer.staging_name, payload)
            await redis.set(meta, json.dumps({"queue": consumer.staging_name, "payload": payload}))
            await redis.sadd("staging:jobs", task)
            await redis.set(started, "1")
            await redis.set(active, reservation)
            if markers_expired:
                # Model a restart after both seven-day markers have expired.
                await redis.pexpireat(started, 1)
                await redis.pexpireat(meta, 1)
                await redis.set(f"cancel_export:{task}", "1")
            assert await consumer.recover_staging_jobs() == 0
            assert not await redis.exists(f"cancel_export:{task}")
            assert await redis.get(active) == (None if owns_reservation and not markers_expired else reservation)
            assert await redis.llen(consumer.queue_name) == 0
            assert await redis.lrange(review, 0, -1) == [payload]
            records = await redis.lrange(f"recovery:review:meta:{review}", 0, -1)
            assert [json.loads(record)["task_id"] for record in records] == [task]
            assert 0 < await redis.ttl(review) <= queue_consumer.RECOVERY_REVIEW_TTL_SECONDS
            assert 0 < await redis.ttl(f"recovery:review:meta:{review}") <= queue_consumer.RECOVERY_REVIEW_TTL_SECONDS
        finally:
            await redis.delete(active, started, meta, review, consumer.staging_name, f"cancel_export:{task}",
                               consumer.queue_name, f"recovery:review:meta:{review}")
            await redis.srem("staging:jobs", task)
            await redis.aclose()

    async def test_cancel_then_immediate_new_export_keeps_new_owner_and_reports_after_stop(self):
        from main import ExportWorker

        class InMemoryRedis:
            def __init__(self):
                self.values = {"active_export:42": "export_old"}

            async def get(self, key):
                return self.values.get(key)

            async def delete(self, key):
                return int(self.values.pop(key, None) is not None)

            async def eval(self, script, key_count, key, expected_value):
                assert key_count == 1
                assert "redis.call('GET', KEYS[1]) == ARGV[1]" in script
                if self.values.get(key) == expected_value:
                    del self.values[key]
                    return 1
                return 0

        redis = InMemoryRedis()
        worker = ExportWorker()
        worker.control_redis = redis
        worker.queue_consumer = AsyncMock()
        worker.java_client = None
        worker.message_cache = None
        worker.telegram_client = AsyncMock()
        worker.telegram_client.verify_and_get_info = AsyncMock(return_value=(
            True, {"title": "Test", "type": "group"}, None
        ))
        worker._setup_processing = AsyncMock(return_value=False)
        worker.heartbeat = AsyncMock()

        count_started = asyncio.Event()
        count_cancel_requested = asyncio.Event()
        allow_count_stop = asyncio.Event()
        count_stopped = asyncio.Event()
        cancellation_committed = asyncio.Event()
        terminal_order = []

        async def stalled_count(*args, **kwargs):
            count_started.set()
            try:
                await asyncio.Event().wait()
            except asyncio.CancelledError:
                count_cancel_requested.set()
                await allow_count_stop.wait()
                raise
            finally:
                count_stopped.set()

        async def mark_cancelled(task_id, bot_user_id):
            assert count_stopped.is_set(), "terminal marker published before count request stopped"
            terminal_order.append("stopped")
            assert task_id == "export_old" and bot_user_id == 42
            redis.values.pop(f"cancel_export:{task_id}", None)
            redis.values[f"job:cancelled_event:{task_id}"] = "1"
            cancellation_committed.set()
            return True

        worker.telegram_client.get_messages_count = stalled_count
        worker.queue_consumer.is_job_cancelled = AsyncMock(return_value=False)
        worker.queue_consumer.mark_job_cancelled.side_effect = mark_cancelled

        old_job = ExportRequest(
            task_id="export_old", user_id=42, user_chat_id=42, chat_id=100, limit=0
        )
        old_export = asyncio.create_task(worker.process_job(old_job))
        await asyncio.wait_for(count_started.wait(), timeout=1)

        # Java's atomic cancel releases the reservation immediately. A new task
        # can claim it while the old worker is unwinding its cancelled RPC.
        redis.values["cancel_export:export_old"] = "1"
        redis.values.pop("active_export:42")
        redis.values["active_export:42"] = "export_new"

        await asyncio.wait_for(old_export, timeout=1)

        assert count_cancel_requested.is_set()
        assert not count_stopped.is_set()
        assert terminal_order == []
        assert redis.values["active_export:42"] == "export_new"
        assert "cancel_export:export_old" in redis.values

        allow_count_stop.set()
        await asyncio.wait_for(cancellation_committed.wait(), timeout=1)

        assert count_stopped.is_set()
        assert terminal_order == ["stopped"]
        assert redis.values["active_export:42"] == "export_new"
        assert "cancel_export:export_old" not in redis.values
        worker.queue_consumer.mark_job_cancelled.assert_awaited_once_with("export_old", 42)

    async def test_cancel_redis_failure_recovers_without_resuming_export(self, monkeypatch):
        import redis.asyncio as aioredis
        from main import ExportWorker
        from queue_consumer import QueueConsumer, JOB_MARKER_TTL

        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"
            queue_settings.JOB_TIMEOUT = 3600
            queue_settings.STATS_STREAM_KEY = "stats:events"

            # The E2E workflow provides a real Redis service; use an isolated
            # database so Redis transaction behavior matches production.
            redis = aioredis.from_url("redis://localhost:6379/15", decode_responses=True)
            await redis.flushdb()
            consumer = QueueConsumer()
            consumer.redis_client = redis
            job = ExportRequest(
                task_id="export_cancel_redis_retry",
                user_id=42,
                user_chat_id=42,
                chat_id=100,
                limit=0,
            )
            payload = json.dumps(job.model_dump())
            await redis.rpush(consumer.staging_name, payload)
            await redis.sadd("staging:jobs", job.task_id)
            await redis.setex(
                f"staging:meta:{job.task_id}", JOB_MARKER_TTL,
                json.dumps({"queue": consumer.staging_name, "payload": payload}),
            )
            await redis.setex(f"job:processing:{job.task_id}", 3600, "processing")
            await redis.setex(f"cancel_export:{job.task_id}", 3600, "1")
            await redis.setex("active_export:42", 3600, "export_new")

            real_eval = redis.eval

            async def fail_before_eval(*args, **kwargs):
                raise RuntimeError("Redis unavailable before EVAL")

            monkeypatch.setattr(redis, "eval", fail_before_eval)

            first_worker = ExportWorker()
            first_worker.control_redis = redis
            first_worker.queue_consumer = consumer

            finalized = await first_worker._finalize_cancelled_job(job)

            assert finalized is False
            assert not await redis.exists(f"job:completed:{job.task_id}")
            assert not await redis.exists(f"job:cancelled_event:{job.task_id}")
            assert await redis.get(f"cancel_export:{job.task_id}") == "1"
            assert await redis.xlen("stats:events") == 0
            assert await redis.lrange(consumer.staging_name, 0, -1) == [payload]
            assert await redis.get("active_export:42") == "export_new"

            # This is the distinct pre-EVAL failure case: Redis never ran the
            # terminal script, so the worker must retain staging and the cancel
            # request until a restarted worker can retry it.
            monkeypatch.setattr(redis, "eval", real_eval)
            # A restart restores the staged payload, but the retained cancel flag
            # makes the next worker finalize it before reaching Telegram export.
            assert await consumer.recover_staging_jobs() == 1
            recovered_job = await consumer.get_job()
            assert recovered_job is not None
            assert recovered_job.task_id == job.task_id

            restarted_worker = ExportWorker()
            restarted_worker.control_redis = redis
            restarted_worker.queue_consumer = consumer
            restarted_worker.telegram_client = AsyncMock()
            restarted_worker.java_client = AsyncMock()

            result = await restarted_worker.process_job(recovered_job)

            assert result is True
            restarted_worker.telegram_client.verify_and_get_info.assert_not_awaited()
            restarted_worker.java_client.send_response.assert_not_awaited()
            assert await redis.llen(consumer.queue_name) == 0
            assert await redis.llen(consumer.staging_name) == 0
            assert await redis.get(f"cancel_export:{job.task_id}") is None
            assert await redis.get(f"active_export:42") == "export_new"
            events = await redis.xrange("stats:events")
            assert len(events) == 1
            event = json.loads(events[0][1]["payload"])
            assert event["type"] == "export.cancelled"
            assert event["task_id"] == job.task_id

            await redis.aclose()

    async def test_cancel_committed_reply_loss_is_confirmed_and_never_requeued(self, monkeypatch):
        import redis.asyncio as aioredis
        from main import ExportWorker
        from queue_consumer import QueueConsumer, JOB_MARKER_TTL

        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"
            queue_settings.JOB_TIMEOUT = 3600
            queue_settings.STATS_STREAM_KEY = "stats:events"

            redis = aioredis.from_url("redis://localhost:6379/15", decode_responses=True)
            await redis.flushdb()
            consumer = QueueConsumer()
            consumer.redis_client = redis
            job = ExportRequest(
                task_id="export_cancel_lost_eval_reply",
                user_id=42,
                user_chat_id=42,
                chat_id=100,
                limit=0,
            )
            payload = json.dumps(job.model_dump())
            await redis.rpush(consumer.staging_name, payload)
            await redis.sadd("staging:jobs", job.task_id)
            await redis.setex(
                f"staging:meta:{job.task_id}", JOB_MARKER_TTL,
                json.dumps({"queue": consumer.staging_name, "payload": payload}),
            )
            await redis.setex(f"cancel_export:{job.task_id}", 3600, "1")
            await redis.setex("active_export:42", 3600, "export_new")

            real_eval = redis.eval
            lose_response = True

            async def commit_then_lose_reply(*args, **kwargs):
                nonlocal lose_response
                result = await real_eval(*args, **kwargs)
                if lose_response:
                    lose_response = False
                    raise RuntimeError("Redis committed EVAL but the reply was lost")
                return result

            monkeypatch.setattr(redis, "eval", commit_then_lose_reply)
            worker = ExportWorker()
            worker.control_redis = redis
            worker.queue_consumer = consumer

            # Unlike a failure before EVAL, this call already committed the
            # terminal marker, outbox event, queue cleanup, and flag deletion.
            assert await worker._finalize_cancelled_job(job) is True
            assert await redis.exists(f"job:cancelled_event:{job.task_id}")
            assert await redis.exists(f"job:completed:{job.task_id}")
            assert await redis.get(f"cancel_export:{job.task_id}") is None
            assert await redis.get("active_export:42") == "export_new"
            assert await redis.llen(consumer.staging_name) == 0
            assert await redis.xlen("stats:events") == 1

            # A restart has nothing to recover, so the stopped export cannot
            # resume after its successful cancellation.
            assert await consumer.recover_staging_jobs() == 0
            await redis.aclose()

    async def test_stats_stream_write_failure_keeps_cancel_pending_for_retry(self, monkeypatch):
        import redis.asyncio as aioredis
        from main import ExportWorker
        from queue_consumer import QueueConsumer, JOB_MARKER_TTL

        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"
            queue_settings.JOB_TIMEOUT = 3600
            queue_settings.STATS_STREAM_KEY = "stats:events"

            redis = aioredis.from_url("redis://localhost:6379/15", decode_responses=True)
            await redis.flushdb()
            consumer = QueueConsumer()
            consumer.redis_client = redis
            job = ExportRequest(
                task_id="export_cancel_event_xadd_failure",
                user_id=42,
                user_chat_id=42,
                chat_id=100,
                limit=0,
            )
            payload = json.dumps(job.model_dump())
            await redis.rpush(consumer.staging_name, payload)
            await redis.sadd("staging:jobs", job.task_id)
            await redis.setex(
                f"staging:meta:{job.task_id}", JOB_MARKER_TTL,
                json.dumps({"queue": consumer.staging_name, "payload": payload}),
            )
            await redis.setex(f"cancel_export:{job.task_id}", 3600, "1")
            # The prior owner was released by Java's cancel request; a new task
            # may already own the reservation while this worker finalizes the old job.
            await redis.set("active_export:42", "export_new")
            await redis.set("stats:events", "wrong-type")
            worker = ExportWorker()
            worker.control_redis = redis
            worker.queue_consumer = consumer
            worker.running = True
            worker._CANCEL_FINALIZATION_RETRY_INTERVAL_SECONDS = 0.01

            assert await worker._finalize_cancelled_job(job) is False
            assert await redis.get(f"cancel_export:{job.task_id}") == "1"
            assert await redis.exists(f"job:cancelled_event:{job.task_id}") == 0
            assert await redis.exists(f"job:completed:{job.task_id}") == 0
            assert await redis.lrange(consumer.staging_name, 0, -1) == [payload]

            # Redis rejected XADD before the atomic transition changed any state.
            # Once Redis recovers, the live worker retries without a restart.
            await redis.delete("stats:events")
            retry_task = worker._cancel_finalization_retry_task
            assert retry_task is not None
            await asyncio.wait_for(retry_task, timeout=2)
            assert await redis.exists(f"job:cancelled_event:{job.task_id}")
            assert await redis.exists(f"job:completed:{job.task_id}")
            assert await redis.get(f"cancel_export:{job.task_id}") is None
            assert await redis.get("active_export:42") == "export_new"
            assert await redis.llen(consumer.staging_name) == 0
            assert await redis.xlen("stats:events") == 1
            await redis.aclose()

    @pytest.mark.parametrize("reference_state,expected_final", [
        ("missing_final", True),  # Java fallback send failed / no ref can arrive.
        ("stored", True),         # The short-lived queue_msg expired after being persisted.
        ("pending", False),       # Initial message creation may still produce a late link.
        (None, True),              # The pending marker itself expired; no late link can arrive.
    ])
    async def test_java_cancel_request_from_staging_is_finalized_by_worker(
        self, reference_state, expected_final
    ):
        import redis.asyncio as aioredis
        from main import ExportWorker
        from queue_consumer import QueueConsumer, JOB_MARKER_TTL, QUEUE_MSG_REF_STATE_TTL_SECONDS

        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"
            queue_settings.JOB_TIMEOUT = 3600
            queue_settings.STATS_STREAM_KEY = "stats:events"

            redis = aioredis.from_url("redis://localhost:6379/15", decode_responses=True)
            await redis.flushdb()
            consumer = QueueConsumer()
            consumer.redis_client = redis
            job = ExportRequest(
                task_id="export_java_to_worker_cancel",
                user_id=42,
                user_chat_id=42,
                chat_id=100,
                limit=0,
            )
            payload = json.dumps(job.model_dump())
            await redis.rpush(consumer.staging_name, payload)
            await redis.sadd("staging:jobs", job.task_id)
            await redis.setex(
                f"staging:meta:{job.task_id}", JOB_MARKER_TTL,
                json.dumps({"queue": consumer.staging_name, "payload": payload}),
            )
            if reference_state is not None:
                await redis.set(
                    f"queue_msg_ref_state:{job.task_id}", reference_state,
                    ex=QUEUE_MSG_REF_STATE_TTL_SECONDS,
                )
            await redis.setex("active_export:42", 3600, job.task_id)

            # Same eight-key Lua request protocol as ExportJobProducer.requestCancel:
            # Java writes cancel_export:{taskId} and frees only the matching
            # active_export reservation. The worker then owns terminalization.
            accepted = await redis.eval(
                "local t = redis.call('GET', KEYS[1]); "
                "if t ~= ARGV[1] then return 0 end; "
                "if redis.call('EXISTS', KEYS[3]) == 1 or redis.call('EXISTS', KEYS[4]) == 1 "
                "or redis.call('EXISTS', KEYS[6]) == 1 then "
                "redis.call('DEL', KEYS[1]); return 0 end; "
                "if redis.call('EXISTS', KEYS[5], KEYS[7], KEYS[8]) > 0 then return 2 end; "
                "redis.call('SET', KEYS[2], '1'); "
                "redis.call('DEL', KEYS[1]); return 1",
                8,
                f"active_export:{job.user_id}",
                f"cancel_export:{job.task_id}",
                f"job:completed:{job.task_id}",
                f"job:failed:{job.task_id}",
                f"job:sending:{job.task_id}",
                f"job:cancelled_event:{job.task_id}",
                f"job:delivery-started:{job.task_id}",
                f"recovery:review:blocked:{job.task_id}",
                job.task_id,
            )
            assert accepted == 1
            await redis.set("active_export:42", "export_new")

            worker = ExportWorker()
            worker.control_redis = redis
            worker.queue_consumer = consumer
            worker.telegram_client = AsyncMock()
            worker.java_client = AsyncMock()

            assert await worker.process_job(job) is True
            worker.telegram_client.verify_and_get_info.assert_not_awaited()
            worker.java_client.send_response.assert_not_awaited()
            assert await redis.get("active_export:42") == "export_new"
            assert await redis.exists(f"job:cancelled_event:{job.task_id}")
            assert await redis.llen(consumer.staging_name) == 0
            events = await redis.xrange("stats:events")
            assert len(events) == 1
            event = json.loads(events[0][1]["payload"])
            assert event["type"] == "export.cancelled"
            assert event.get("queue_message_ref_final") is (True if expected_final else None)
            assert await consumer.mark_job_cancelled(job.task_id, job.user_id) is False
            assert await redis.xlen("stats:events") == 1
            await redis.aclose()

    async def test_worker_initialization(self):
        from main import ExportWorker

        worker = ExportWorker()
        assert worker.running is False
        assert worker.jobs_processed == 0
        assert worker.jobs_failed == 0

    async def test_worker_job_processing_success(self):
        from main import ExportWorker

        with patch('main.TelegramClient'), \
             patch('main.QueueConsumer'), \
             patch('main.JavaBotClient'):

            worker = ExportWorker()
            worker.telegram_client = AsyncMock()
            worker.queue_consumer = AsyncMock()
            worker.java_client = _make_mock_java_client()

            # Setup mock behavior
            worker.telegram_client.verify_and_get_info = AsyncMock(return_value=(
                True,
                {'title': 'Test Chat', 'type': 'group'},
                None
            ))
            worker.telegram_client.get_messages_count = AsyncMock(return_value=5)

            # Mock message generator
            test_messages = [
                ExportedMessage(
                    id=i,
                    type="message",
                    date="2025-06-24T15:29:46",
                    text=f"Message {i}"
                )
                for i in range(1, 6)
            ]

            async def message_generator(**kwargs):
                for msg in test_messages:
                    yield msg

            worker.telegram_client.get_chat_history = message_generator
            worker.java_client.send_response = AsyncMock(return_value=True)
            worker.queue_consumer.mark_job_processing = AsyncMock(return_value=True)
            worker.queue_consumer.mark_job_completed = AsyncMock(return_value=True)

            # Create test job
            job = ExportRequest(
                task_id="test_123",
                user_id=456,
                chat_id=-1001234567890,
                limit=10
            )

            # Process job
            result = await worker.process_job(job)

            assert result is True
            worker.telegram_client.verify_and_get_info.assert_called_once()

    async def test_worker_job_processing_no_access(self):
        from main import ExportWorker

        with patch('main.TelegramClient'), \
             patch('main.QueueConsumer'), \
             patch('main.JavaBotClient'):

            worker = ExportWorker()
            worker.telegram_client = AsyncMock()
            worker.queue_consumer = AsyncMock()
            worker.java_client = _make_mock_java_client()

            # Setup: no access to chat
            worker.telegram_client.verify_and_get_info = AsyncMock(return_value=(False, None, "CHAT_NOT_ACCESSIBLE"))
            worker.java_client.send_response = AsyncMock(return_value=True)
            worker.queue_consumer.mark_job_failed = AsyncMock(return_value=True)

            job = ExportRequest(
                task_id="test_123",
                user_id=456,
                chat_id=-1001234567890
            )

            result = await worker.process_job(job)

            assert result is True
            worker.java_client.send_response.assert_called_once()
            # Verify error response sent
            call_args = worker.java_client.send_response.call_args
            payload = call_args[0][0]
            assert payload.status == 'failed'
            assert 'CHAT_NOT_ACCESSIBLE' in str(payload.error_code)

    async def test_worker_job_processing_export_error(self):
        from main import ExportWorker

        with patch('main.TelegramClient'), \
             patch('main.QueueConsumer'), \
             patch('main.JavaBotClient'):

            worker = ExportWorker()
            worker.telegram_client = AsyncMock()
            worker.queue_consumer = AsyncMock()
            worker.java_client = _make_mock_java_client()

            # Setup: access OK but export fails
            worker.telegram_client.verify_and_get_info = AsyncMock(return_value=(
                True,
                {'title': 'Test', 'type': 'group'},
                None
            ))
            worker.telegram_client.get_messages_count = AsyncMock(return_value=10)

            async def failing_generator(**kwargs):
                yield ExportedMessage(
                    id=1,
                    type="message",
                    date="2025-06-24T15:29:46",
                    text="First"
                )
                raise RuntimeError("Export interrupted")

            worker.telegram_client.get_chat_history = failing_generator
            worker.java_client.send_response = AsyncMock(return_value=True)
            worker.queue_consumer.mark_job_failed = AsyncMock(return_value=True)
            worker.queue_consumer.mark_job_processing = AsyncMock(return_value=True)

            job = ExportRequest(
                task_id="test_123",
                user_id=456,
                chat_id=-1001234567890
            )

            result = await worker.process_job(job)

            assert result is True
            # Verify error response sent
            call_args = worker.java_client.send_response.call_args
            assert call_args[0][0].status == 'failed'

    async def test_worker_statistics_tracking(self):
        from main import ExportWorker

        with patch('main.TelegramClient'), \
             patch('main.QueueConsumer'), \
             patch('main.JavaBotClient'):

            worker = ExportWorker()
            initial_processed = worker.jobs_processed
            initial_failed = worker.jobs_failed

            # Setup mocks for successful job
            worker.telegram_client = AsyncMock()
            worker.queue_consumer = AsyncMock()
            worker.java_client = _make_mock_java_client()

            worker.telegram_client.verify_and_get_info = AsyncMock(return_value=(
                True,
                {'title': 'Test', 'type': 'group'},
                None
            ))
            worker.telegram_client.get_messages_count = AsyncMock(return_value=1)

            # Create async generator wrapper for get_chat_history
            class AsyncMessageGenerator:
                def __aiter__(self):
                    return self

                async def __anext__(self):
                    raise StopAsyncIteration

                async def __call__(self, **kwargs):
                    return self

            # Mock get_chat_history to return async iterator
            messages = [
                ExportedMessage(
                    id=1, type="message",
                    date="2025-06-24T15:29:46",
                    text="Test"
                )
            ]

            async def async_gen(**kwargs):
                for msg in messages:
                    yield msg

            worker.telegram_client.get_chat_history = async_gen
            worker.java_client.send_response = AsyncMock(return_value=True)
            worker.queue_consumer.mark_job_processing = AsyncMock(return_value=True)
            worker.queue_consumer.mark_job_completed = AsyncMock(return_value=True)

            # Process successful job
            job = ExportRequest(
                task_id="test_1",
                user_id=456,
                chat_id=-1001234567890
            )
            await worker.process_job(job)

            # Verify statistics incremented
            assert worker.jobs_processed == initial_processed + 1
            assert worker.jobs_failed == initial_failed

@pytest.mark.asyncio
class TestErrorRecovery:

    async def test_partial_message_export(self):
        # Simulate exporting 50 messages before error
        messages = [
            ExportedMessage(
                id=i,
                type="message",
                date="2025-06-24T15:29:46",
                text=f"Message {i}"
            )
            for i in range(1, 51)
        ]

        response = ExportResponse(
            task_id="test",
            status="failed",
            message_count=len(messages),
            messages=messages,
            error="Rate limited",
            error_code="RATE_LIMIT"
        )

        # Verify response structure
        assert response.message_count == 50
        assert len(response.messages) == 50
        assert response.status == "failed"

        # Verify error information is present
        assert response.error == "Rate limited"
        assert response.error_code == "RATE_LIMIT"

        # Verify serialization includes all data
        response_json = response.model_dump(exclude_none=True)
        assert response_json['status'] == 'failed'
        assert response_json['error_code'] == 'RATE_LIMIT'
        assert len(response_json['messages']) == 50

    async def test_retry_logic_with_backoff(self):
        from config import settings

        base_delay = settings.RETRY_BASE_DELAY
        max_delay = settings.RETRY_MAX_DELAY

        # Calculate backoff delays
        delays = []
        for attempt in range(5):
            delay = min(base_delay * (2 ** attempt), max_delay)
            delays.append(delay)

        # Verify exponential growth
        assert delays[0] == 1.0
        assert delays[1] == 2.0
        assert delays[2] == 4.0
        assert delays[3] == 8.0
        assert delays[4] == 16.0

        # Verify max delay cap
        for attempt in range(10):
            delay = min(base_delay * (2 ** attempt), max_delay)
            assert delay <= max_delay

@pytest.mark.asyncio
class TestSignalHandling:

    async def test_worker_signal_handling(self):
        from main import ExportWorker
        import signal

        worker = ExportWorker()
        worker.running = True

        # Simulate signal
        worker.handle_signal(signal.SIGTERM, None)

        assert worker.running is False

    async def test_worker_cleanup(self):
        from main import ExportWorker

        with patch('main.TelegramClient'), \
             patch('main.QueueConsumer'), \
             patch('main.JavaBotClient'):

            worker = ExportWorker()
            worker.telegram_client = AsyncMock()
            worker.queue_consumer = AsyncMock()
            worker.running = True

            # Setup mocks
            worker.telegram_client.disconnect = AsyncMock()
            worker.queue_consumer.disconnect = AsyncMock()

            # Run cleanup
            await worker.cleanup()

            assert worker.running is False
            worker.telegram_client.disconnect.assert_called_once()
            worker.queue_consumer.disconnect.assert_called_once()

@pytest.mark.asyncio
class TestPipelineFlow:

    async def test_request_to_response_flow(self):
        # 1. Create request
        request = ExportRequest(
            task_id="export_001",
            user_id=123456,
            chat_id=-1001234567890,
            limit=100,
            offset_id=0
        )

        # 2. Simulate export
        exported_messages = [
            ExportedMessage(
                id=i,
                type="message",
                date="2025-06-24T15:29:46",
                text=f"Message {i}",
                from_user="John Doe",
                from_id={"peer_type": "user", "peer_id": 123}
            )
            for i in range(1, 101)
        ]

        # 3. Create response
        response = ExportResponse(
            task_id=request.task_id,
            status="completed",
            message_count=len(exported_messages),
            messages=exported_messages,
            exported_at="2025-06-24T15:30:00"
        )

        # 4. Verify flow
        assert response.task_id == request.task_id
        assert response.status == "completed"
        assert response.message_count == 100
        assert len(response.messages) == 100

        # 5. Verify response JSON serialization
        response_json = response.model_dump(exclude_none=True)
        assert response_json['task_id'] == request.task_id
        assert response_json['status'] == 'completed'
        assert len(response_json['messages']) == 100

@pytest.mark.asyncio
class TestCancelSupport:

    async def test_cancel_stops_export(self):
        from main import ExportWorker

        with patch('main.TelegramClient'), \
             patch('main.QueueConsumer'), \
             patch('main.JavaBotClient'):

            worker = ExportWorker()
            worker.control_redis = AsyncMock()

            # Setup: cancel flag is set in Redis
            worker.control_redis.get = AsyncMock(return_value=b"1")

            # Call is_cancelled
            result = await worker.is_cancelled("test_task_123")

            # Verify it returns True
            assert result == True
            worker.control_redis.get.assert_called_once_with("cancel_export:test_task_123")

    async def test_cancel_saves_partial_messages(self):
        from main import ExportWorker

        with patch('main.TelegramClient'), \
             patch('main.QueueConsumer'), \
             patch('main.JavaBotClient'):

            worker = ExportWorker()
            worker.control_redis = AsyncMock()
            worker.message_cache = Mock()
            worker.message_cache.enabled = True
            worker.message_cache.store_messages = AsyncMock(return_value=None)

            # Setup: cancel flag is set
            worker.control_redis.get = AsyncMock(return_value=b"1")
            worker.control_redis.delete = AsyncMock(return_value=None)

            # Create test messages (100+ to trigger check)
            test_messages = [
                ExportedMessage(
                    id=i,
                    type="message",
                    date="2025-06-24T15:29:46",
                    text=f"Message {i}"
                )
                for i in range(1, 101)
            ]

            # Call _flush_batch_and_check_cancel with accumulated batch
            job = ExportRequest(
                task_id="test_123",
                user_id=456,
                chat_id=-1001234567890
            )

            is_cancelled = await worker._flush_batch_and_check_cancel(job, test_messages)

            # Verify cancel was detected and messages were saved
            assert is_cancelled == True
            worker.message_cache.store_messages.assert_called_once_with(job.chat_id, test_messages, topic_id=job.effective_topic_id)

    async def test_cancel_cleanup_compares_active_export_task_id(self):
        from main import ExportWorker

        with patch('main.TelegramClient'), \
             patch('main.QueueConsumer'), \
             patch('main.JavaBotClient'):

            worker = ExportWorker()
            worker.control_redis = AsyncMock()
            worker.control_redis.eval = AsyncMock(return_value=0)

            await worker.clear_active_export(456, "export_old")

            worker.control_redis.eval.assert_awaited_once()
            script, num_keys, key, expected = worker.control_redis.eval.await_args.args
            assert "GET', KEYS[1]) == ARGV[1]" in script
            assert (num_keys, key, expected) == (1, "active_export:456", "export_old")


@pytest.mark.asyncio
async def test_bot_api_shared_redis_slots_use_global_and_chat_keys():
    import redis.asyncio as aioredis

    from java_client import _BOT_API_GLOBAL, _BOT_API_SLOT

    first = aioredis.from_url("redis://localhost:6379/9", decode_responses=True)
    second = aioredis.from_url("redis://localhost:6379/9", decode_responses=True)
    chat = "{tec-bot-api}:chat:42"
    try:
        try:
            await first.ping()
        except (aioredis.ConnectionError, aioredis.TimeoutError):
            pytest.skip("real Redis required for cross-client admission test")
        await first.delete(_BOT_API_GLOBAL, chat)
        assert await first.eval(_BOT_API_SLOT, 2, _BOT_API_GLOBAL, chat) == 0
        assert await second.pttl(chat) > 0
        await first.psetex(_BOT_API_GLOBAL, 4_000, "1")
        assert 0 < await second.eval(_BOT_API_SLOT, 1, _BOT_API_GLOBAL) <= 4_000
        await first.delete(_BOT_API_GLOBAL)
        await first.psetex(chat, 4_000, "1")
        assert 0 < await second.eval(_BOT_API_SLOT, 2, _BOT_API_GLOBAL, chat) <= 4_000
    finally:
        await first.aclose()
        await second.aclose()


@pytest.fixture
async def staged_queue(monkeypatch):
    import os
    from uuid import uuid4

    import redis.asyncio as aioredis
    from queue_consumer import QueueConsumer, settings

    if os.getenv("GITHUB_ACTIONS") != "true":
        pytest.skip("requires the disposable Redis service in the GitHub Actions E2E job")
    prefix = "claim-" + uuid4().hex
    monkeypatch.setattr(settings, "REDIS_QUEUE_NAME", prefix)
    monkeypatch.setattr(settings, "STATS_STREAM_KEY", prefix + ":stats")
    redis = aioredis.from_url("redis://localhost:6379/15", decode_responses=True)
    try:
        assert await redis.ping()
        consumer = QueueConsumer()
        consumer.redis_client = redis
        job = ExportRequest(task_id=prefix, chat_id=900, user_id=uuid4().int % 2**48 + 1,
                            topic_id=15, source="subscription", subscription_id=88)
        await redis.rpush(consumer.subscription_queue_name, job.model_dump_json())
        yield consumer, redis, job
    finally:
        await redis.aclose()


@pytest.mark.parametrize("lost_reply", [True, False])
async def test_live_worker_recovers_unreturned_claim(staged_queue, lost_reply):
    from redis.exceptions import ConnectionError

    consumer, redis, job = staged_queue
    evaluate = redis.eval

    async def lose_claim_reply(*args):
        assert await evaluate(*args)
        raise ConnectionError("claim committed but reply lost")

    if lost_reply:
        with patch.object(redis, "eval", side_effect=lose_claim_reply), \
                patch.object(consumer, "_reconnect", return_value=True):
            assert await consumer.get_job() is None
    else:
        assert await consumer.get_job() == job
        with patch.object(redis, "eval", side_effect=ConnectionError("startup recovery unavailable")):
            assert await consumer.recover_staging_jobs() == 0
    assert await redis.llen(consumer.staging_subscription_name) == 1
    assert await consumer.get_job() == job
    assert await redis.llen(consumer.staging_subscription_name) == 1
    assert await consumer.get_job() is None


@pytest.mark.parametrize("failure", ["wrong-type", "exhausted-id"])
async def test_failure_stream_error_is_retryable_and_idempotent(staged_queue, failure):
    from queue_consumer import settings

    consumer, redis, job = staged_queue
    assert await consumer.get_job() == job
    stream = settings.STATS_STREAM_KEY
    if failure == "wrong-type":
        await redis.set(stream, "wrong-type")
    else:
        # Valid stream, but automatic XADD cannot allocate another message
        # ID. Exercises the rollback after SET, beyond the type preflight.
        await redis.xadd(stream, {"sentinel": "1"}, id="18446744073709551615-18446744073709551615")

    async def fail():
        return await consumer.mark_job_failed(
            job.task_id, "failed", job.subscription_id, job.user_id, job=job,
        )

    assert not await fail()
    assert not await redis.exists("job:failed:" + job.task_id)
    assert await redis.llen(consumer.staging_subscription_name) == 1
    await redis.delete(stream)
    assert await fail()
    await fail()
    assert await redis.llen(consumer.staging_subscription_name) == 0
    assert await redis.exists("job:failed:" + job.task_id)
    [(event_id, record)] = await redis.xrange(stream)
    event = json.loads(record["payload"])
    assert event["type"] == "export.failed"
    assert event["chat_id_raw"] == "900"
    assert event["topic_id"] == 15
    assert event["source"] == "subscription"
    assert event["subscription_id"] == 88


async def test_subscription_never_blocks_interactive_export(staged_queue):
    from main import ExportWorker

    consumer, redis, job = staged_queue
    worker = ExportWorker()
    worker.control_redis = redis
    worker.queue_consumer = consumer
    assert await consumer.get_job() == job
    assert not await redis.exists(f"active_export:{job.user_id}")
    assert not await worker._setup_processing(job)
    assert not await redis.exists(f"active_export:{job.user_id}")


async def test_invalid_claim_kept_until_dead_letter_and_failure_event_commit(staged_queue):
    from queue_consumer import settings

    consumer, redis, job = staged_queue
    raw = json.dumps({**job.model_dump(), "limit": -1})
    await redis.lset(consumer.subscription_queue_name, 0, raw)
    stream = settings.STATS_STREAM_KEY
    dead = consumer.queue_name + "_dead"
    await redis.set(stream, "wrong-type")
    assert await consumer.get_job() is None
    assert await redis.lrange(consumer.staging_subscription_name, 0, -1) == [raw]
    assert not await redis.exists(dead)
    await redis.delete(stream)
    assert await consumer.get_job() is None
    assert await redis.llen(consumer.staging_subscription_name) == 0
    assert not await redis.exists("staging:meta:" + job.task_id)
    [record] = await redis.lrange(dead, 0, -1)
    assert json.loads(record)["raw"] == raw
    [(_, fields)] = await redis.xrange(stream)
    event = json.loads(fields["payload"])
    assert event["task_id"] == job.task_id and event["type"] == "export.failed"
    assert event["subscription_id"] == 88 and event["source"] == "subscription"
    assert event["topic_id"] == 15 and event["chat_id_raw"] == "900"


@pytest.mark.parametrize("state", ["staged", "completed", "failed", "delivery-started", "sending", "review"])
async def test_ready_replay_cannot_start_a_second_delivery(staged_queue, state):
    from queue_consumer import RECOVERY_REVIEW_TTL_SECONDS, settings

    consumer, redis, job = staged_queue
    if state in ("staged", "review"):
        assert await consumer.get_job() == job
        if state == "review":
            await redis.set(f"job:delivery-started:{job.task_id}", job.task_id)
            assert await consumer.recover_staging_jobs() == 0
        await redis.rpush(consumer.subscription_queue_name, job.model_dump_json())
    else:
        await redis.set(f"job:{state}:{job.task_id}", "1")
    next_job = job.model_copy(update={"task_id": job.task_id + "_later"})
    await redis.rpush(consumer.subscription_queue_name, next_job.model_dump_json())
    assert await consumer.get_job() is None
    assert await redis.lrange(consumer.subscription_queue_name, 0, -1) == [next_job.model_dump_json()]
    assert await redis.llen(consumer.staging_subscription_name) == int(state == "staged")
    [evidence] = await redis.lrange(consumer.queue_name + "_dead", 0, -1)
    assert json.loads(evidence)["raw"] == job.model_dump_json()
    assert await redis.xlen(settings.STATS_STREAM_KEY) == 0
    if state == "staged":
        assert await redis.sismember("staging:jobs", job.task_id)
        assert await redis.exists("staging:meta:" + job.task_id)
    elif state == "review":
        assert await redis.llen(consumer.queue_name + "_recovery_review") == 1
        assert 0 < await redis.ttl(f"recovery:review:blocked:{job.task_id}") <= RECOVERY_REVIEW_TTL_SECONDS
    else:
        assert await redis.get(f"job:{state}:{job.task_id}") == "1"
    assert await consumer.get_job() == next_job


@pytest.mark.asyncio
async def test_dead_letter_has_a_terminal_marker_before_a_late_cancel(monkeypatch):
    import uuid
    import redis.asyncio as aioredis
    from queue_consumer import QueueConsumer, settings

    redis = aioredis.from_url("redis://localhost:6379/14", decode_responses=True)
    suffix = uuid.uuid4().hex
    task = f"invalid_{suffix}"
    owner = 3100000000000 + int(suffix[:8], 16)
    active = f"active_export:{owner}"
    failed = f"job:failed:{task}"
    monkeypatch.setattr(settings, "REDIS_QUEUE_NAME", f"deadletter_{suffix}")
    monkeypatch.setattr(settings, "STATS_STREAM_KEY", f"events_{suffix}")
    queue = QueueConsumer()
    queue.redis_client = redis
    try:
        # Valid task ID and owner, but schema migration left the chat ID absent.
        await redis.set(active, task, ex=3600)
        await redis.rpush(queue.queue_name, json.dumps({"task_id": task, "user_id": owner}))
        assert await queue.get_job() is None
        assert await redis.llen(f"{queue.queue_name}_dead") == 1
        assert await redis.xlen(settings.STATS_STREAM_KEY) == 1
        # The Java cancellation script checks this marker before it can create
        # a persistent cancel_export for a payload that no worker can claim.
        assert await redis.ttl(failed) > 0
    finally:
        await redis.delete(active, failed, queue.queue_name, queue.staging_name, f"{queue.queue_name}_dead",
                           f"staging:meta:{task}", settings.STATS_STREAM_KEY)
        await redis.srem("staging:jobs", task)
        await redis.aclose()


async def test_accepted_cancel_wins_while_invalid_claim_awaits_dead_letter(staged_queue):
    from queue_consumer import settings

    consumer, redis, job = staged_queue
    task = job.task_id
    raw = json.dumps({"task_id": task, "user_id": job.user_id, "user_chat_id": job.user_id,
                      "source": "bot", "chat_id": "test_channel", "topic_id": 0})
    active = f"active_export:{job.user_id}"
    cancelled = f"cancel_export:{task}"
    stream = settings.STATS_STREAM_KEY
    dead = consumer.queue_name + "_dead"
    await redis.delete(consumer.subscription_queue_name)
    await redis.set(active, task, ex=3600)
    await redis.rpush(consumer.queue_name, raw)

    # Hold the real Lua rejection between claim and commit. XADD cannot
    # succeed yet, so the owner can still cancel a task already in staging.
    await redis.set(stream, "wrong-type")
    assert await consumer.get_job() is None
    assert await redis.lrange(consumer.staging_name, 0, -1) == [raw]
    assert not await redis.exists(dead)
    assert await redis.get(active) == task
    assert not await redis.exists(*(f"job:{state}:{task}" for state in
                                    ("completed", "failed", "sending", "cancelled_event", "delivery-started")),
                                  f"recovery:review:blocked:{task}")
    # CANCEL_IF_CURRENT accepts and releases the active slot. Java cannot
    # complete a queued cancellation because the ready list is empty.
    async with redis.pipeline(transaction=True) as pipe:
        await pipe.set(cancelled, "1").delete(active).execute()
    assert await redis.llen(consumer.queue_name) == 0
    # Failed XADD under the cancellation branch must roll back both markers.
    assert await consumer.get_job() is None
    assert await redis.get(cancelled) == "1"
    assert not await redis.exists(dead, f"job:completed:{task}", f"job:cancelled_event:{task}", f"job:failed:{task}")
    assert await redis.lrange(consumer.staging_name, 0, -1) == [raw]
    await redis.delete(stream)
    evaluate = redis.eval

    async def lose_reply(*args):
        await evaluate(*args)
        raise TimeoutError("DLQ committed but response was lost")

    with patch.object(redis, "eval", side_effect=lose_reply):
        assert await consumer.get_job() is None
    assert await consumer.get_job() is None
    [record] = await redis.lrange(dead, 0, -1)
    assert json.loads(record)["raw"] == raw
    [(_, fields)] = await redis.xrange(stream)
    event = json.loads(fields["payload"])
    assert event["type"] == "export.cancelled" and event["status"] == "cancelled"
    assert event["task_id"] == task and event["bot_user_id"] == job.user_id
    assert await consumer.is_job_cancelled(task)
    assert not await redis.exists(cancelled, f"job:failed:{task}", f"staging:meta:{task}")
    assert not await redis.sismember("staging:jobs", task)
    assert await redis.llen(consumer.staging_name) == 0
