
import asyncio
import json
import pytest

from models import ExportRequest
from queue_consumer import QueueConsumer, settings
from .redis_fixture import redis_client

class TestQueueConsumer:

    def test_init(self):
        consumer = QueueConsumer()
        assert consumer.queue_name == "telegram_export"
        assert consumer.redis_client is None

    @pytest.mark.parametrize("password, expected", [
        (None, "redis://redis:6379/0"),
        ("secret123", "redis://:secret123@redis:6379/0"),
    ])
    def test_redis_url(self, monkeypatch, password, expected):
        monkeypatch.setattr(settings, "REDIS_HOST", "redis")
        monkeypatch.setattr(settings, "REDIS_PORT", 6379)
        monkeypatch.setattr(settings, "REDIS_DB", 0)
        monkeypatch.setattr(settings, "REDIS_PASSWORD", password)
        assert QueueConsumer().redis_url == expected

    def test_job_serialization(self):
        job = ExportRequest(
            task_id="export_12345",
            user_id=123456789,
            chat_id=-1001234567890,
            limit=1000
        )

        job_json = json.dumps(job.model_dump())
        job_data = json.loads(job_json)

        # Verify round-trip
        restored = ExportRequest(**job_data)
        assert restored.task_id == job.task_id
        assert restored.chat_id == job.chat_id

    def test_job_deserialization_invalid_json(self):
        invalid_json = "not valid json {"

        try:
            _ = json.loads(invalid_json)
            pytest.fail("Should have raised JSONDecodeError")
        except json.JSONDecodeError:
            # Expected
            pass

    def test_job_deserialization_missing_field(self):
        incomplete_job = {
            "task_id": "export_12345",
            # Missing user_id and chat_id
        }

        try:
            _ = ExportRequest(**incomplete_job)
            pytest.fail("Should have raised validation error")
        except Exception:
            # Expected
            pass

    def test_job_with_optional_fields(self):
        job_data = {
            "task_id": "export_12345",
            "user_id": 123456789,
            "chat_id": -1001234567890,
            "from_date": "2025-01-01T00:00:00",
            "to_date": "2025-12-31T23:59:59"
        }

        job = ExportRequest(**job_data)

        assert job.from_date == "2025-01-01T00:00:00"
        assert job.to_date == "2025-12-31T23:59:59"

@pytest.mark.asyncio
class TestQueueConsumerJobManagement:

    async def test_push_job_serializes_and_rpush(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        job = ExportRequest(task_id="test_123", user_id=456, chat_id=-1001234567890, limit=100)
        redis_client.commands.clear()
        result = await consumer.push_job(job)
        assert result is True
        assert "telegram_export" in redis_client.only_command("RPUSH")
        assert json.loads(redis_client.only_command("RPUSH")[1])["task_id"] == "test_123"
        assert json.loads((await redis_client.lrange(consumer.queue_name, 0, -1))[0]) == job.model_dump()

    async def test_mark_job_processing_sets_key_with_ttl(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        redis_client.commands.clear()
        result = await consumer.mark_job_processing("test_123")
        assert result is True
        assert "job:processing:test_123" in redis_client.only_command("SETEX")
        assert redis_client.only_command("SETEX")[1] == settings.JOB_TIMEOUT
        assert 0 < await redis_client.ttl("job:processing:test_123") <= settings.JOB_TIMEOUT
        assert await redis_client.get("job:processing:test_123") is not None
        assert 0 < await redis_client.ttl("job:processing:test_123") <= 3600

    async def test_mark_job_completed_deletes_and_sets(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        await redis_client.set("job:processing:test_123", "running")
        assert await consumer.mark_job_completed("test_123")
        stats = await redis_client.info("commandstats")
        assert stats["cmdstat_multi"]["calls"] == stats["cmdstat_exec"]["calls"] == 1
        assert not await redis_client.exists("job:processing:test_123")
        key = "job:completed:test_123"
        assert await redis_client.get(key)
        assert 3590 <= await redis_client.ttl(key) <= 3600
        await redis_client.set(key, "already completed")
        assert not await consumer.mark_job_completed("test_123")
        assert await redis_client.get(key) == "already completed"

    async def test_mark_job_failed_stores_error_json(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        await redis_client.set("job:processing:test_123", "running")
        redis_client.commands.clear()
        assert await consumer.mark_job_failed("test_123", "Network timeout")
        args = redis_client.only_command("EVAL")
        assert args[1:4] == (9, "job:failed:test_123", "job:completed:test_123")
        assert args[8] == "job:processing:test_123"
        assert "redis.call('DEL', KEYS[6], KEYS[7]" in args[0]
        assert "redis.call('EXISTS', KEYS[1])" in args[0]
        value = json.loads(args[12])
        assert value["error"] == "Network timeout" and "timestamp" in value
        assert json.loads(args[14])["type"] == "export.failed"
        assert json.loads(await redis_client.get("job:failed:test_123")) == value
        assert await redis_client.get("job:processing:test_123") is None
        events = await redis_client.xrange(args[4])
        assert len(events) == 1
        assert json.loads(events[0][1]["payload"]) == json.loads(args[14])

    async def test_get_queue_stats_returns_count(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        await redis_client.rpush(consumer.queue_name, *(str(i) for i in range(42)))
        redis_client.commands.clear()
        result = await consumer.get_queue_stats()
        assert result is not None
        assert result["queue_name"] == "telegram_export"
        assert result["pending_jobs"] == 42
        assert "timestamp" in result
        assert redis_client.only_command("LLEN") == ("telegram_export",)

@pytest.mark.asyncio
class TestQueueConsumerAsync:

    async def test_context_manager(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_url = f"unix://{redis_client.socket_path}?db=0"
        async with consumer as connected:
            assert connected is consumer
            assert await connected.redis_client.ping()
            connection = connected.redis_client.connection_pool._available_connections[0]
            assert connection.is_connected
        assert not connection.is_connected

    async def test_connect_success(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_url = f"unix://{redis_client.socket_path}?db=0"
        assert await consumer.connect()
        assert consumer.is_connected
        assert await consumer.redis_client.ping()
        options = consumer.redis_client.connection_pool.connection_kwargs
        assert options["socket_timeout"] == 10
        assert options["socket_connect_timeout"] == 5
        await consumer.disconnect()

    async def test_disconnect(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_url = f"unix://{redis_client.socket_path}?db=0"
        assert await consumer.connect()
        connection = consumer.redis_client.connection_pool._available_connections[0]
        assert connection.is_connected
        await consumer.disconnect()
        assert not connection.is_connected

class TestExportRequestIntegration:

    def test_complete_job_message(self):
        job_msg = {
            "task_id": "export_12345",
            "user_id": 123456789,
            "chat_id": -1001234567890,
            "limit": 1000,
            "offset_id": 0,
            "from_date": "2025-06-01T00:00:00",
            "to_date": "2025-06-30T23:59:59"
        }

        # Should not raise
        job = ExportRequest(**job_msg)

        assert job.task_id == "export_12345"
        assert job.limit == 1000

    def test_minimal_job_message(self):
        job_msg = {
            "task_id": "export_12345",
            "user_id": 123456789,
            "chat_id": -1001234567890
        }

        # Should not raise
        job = ExportRequest(**job_msg)

        assert job.task_id == "export_12345"
        assert job.limit == 0  # Default

    def test_job_with_zero_limit(self):
        job = ExportRequest(
            task_id="export_12345",
            user_id=123456789,
            chat_id=-1001234567890,
            limit=0  # Unlimited
        )

        assert job.limit == 0

    def test_job_with_negative_chat_id(self):
        job = ExportRequest(
            task_id="export_12345",
            user_id=123456789,
            chat_id=-1001234567890  # Group/channel
        )

        assert job.chat_id == -1001234567890

    def test_job_type_coercion(self):
        job_msg = {
            "task_id": "export_12345",
            "user_id": "123456789",  # String
            "chat_id": "-1001234567890",  # String
            "limit": "1000"  # String
        }

        job = ExportRequest(**job_msg)

        assert isinstance(job.user_id, int)
        assert isinstance(job.chat_id, int)
        assert isinstance(job.limit, int)

@pytest.mark.asyncio
class TestGetPendingJobs:

    async def test_returns_parsed_jobs(self, redis_client):
        job1 = ExportRequest(task_id="t1", user_id=1, chat_id=100)
        job2 = ExportRequest(task_id="t2", user_id=2, chat_id=200)
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        await redis_client.rpush(consumer.express_queue_name, json.dumps(job1.model_dump()),
                                 json.dumps(job2.model_dump()))
        redis_client.commands.clear()
        result = await consumer.get_pending_jobs()
        assert result["total_count"] == 2
        assert [job.task_id for job in result["jobs"]] == ["t1", "t2"]
        assert redis_client.only_command("LRANGE") == (consumer.express_queue_name, 0, 1)

    async def test_returns_empty_on_no_client(self):
        consumer = QueueConsumer()
        assert await consumer.get_pending_jobs() == {"jobs": [], "total_count": 0}

    async def test_skips_invalid_json(self, redis_client):
        valid_job = ExportRequest(task_id="t1", user_id=1, chat_id=100)
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        await redis_client.rpush(consumer.express_queue_name, "not valid json {",
                                 json.dumps(valid_job.model_dump()))
        result = await consumer.get_pending_jobs()
        assert result["total_count"] == 2
        assert [job.task_id for job in result["jobs"]] == ["t1"]

@pytest.mark.asyncio
class TestDeadLetterQueue:

    async def test_invalid_json_moves_to_dlq(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        raw = "not valid json {"
        await redis_client.rpush(consumer.queue_name, raw)
        assert await consumer.get_job() is None
        [entry] = await redis_client.lrange(f"{consumer.queue_name}_dead", 0, -1)
        entry = json.loads(entry)
        assert entry["raw"] == raw
        assert "JSON parse error" in entry["reason"]
        assert await redis_client.llen(consumer.staging_name) == 0
        assert 0 < await redis_client.ttl(f"{consumer.queue_name}_dead") <= 30 * 24 * 60 * 60
        transfers = [cmd for cmd in redis_client.commands if cmd[0] == "EVAL" and "dead-letter queue" in cmd[1]]
        assert len(transfers) == 1
        assert transfers[0][2:4] == (5, f"{consumer.queue_name}_dead")
        assert "LTRIM" in transfers[0][1] and "EXPIRE" in transfers[0][1]
        assert transfers[0][9:11] == (1000, 30 * 24 * 60 * 60)

    async def test_validation_error_moves_to_dlq(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        raw = json.dumps({"task_id": "t1"})
        await redis_client.rpush(consumer.queue_name, raw)
        assert await consumer.get_job() is None
        [entry] = await redis_client.lrange(f"{consumer.queue_name}_dead", 0, -1)
        assert "Validation error" in json.loads(entry)["reason"]
        assert json.loads(entry)["raw"] == raw
        assert await redis_client.llen(consumer.staging_name) == 0
        assert not await redis_client.exists("staging:meta:t1")
        assert not await redis_client.sismember("staging:jobs", "t1")

    async def test_dlq_publishes_failed_event_with_task_id(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        await redis_client.rpush(consumer.queue_name, json.dumps({"task_id": "sub_abc123"}))
        assert await consumer.get_job() is None
        [(_, fields)] = await redis_client.xrange(settings.STATS_STREAM_KEY)
        payload = json.loads(fields["payload"])
        assert payload["type"] == "export.failed"
        assert payload["task_id"] == "sub_abc123"
        assert "DLQ" in payload["error"]

    async def test_dlq_skips_failed_event_when_job_unparseable(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        await redis_client.rpush(consumer.queue_name, "not valid json {")
        assert await consumer.get_job() is None
        assert not await redis_client.exists(settings.STATS_STREAM_KEY)
        assert await redis_client.llen(f"{consumer.queue_name}_dead") == 1

    async def test_valid_job_does_not_go_to_dlq(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        raw = json.dumps({"task_id": "export_ok", "user_id": 123, "chat_id": -1001234567890})
        await redis_client.rpush(consumer.queue_name, raw)
        result = await consumer.get_job()
        assert result.task_id == "export_ok"
        assert await redis_client.llen(f"{consumer.queue_name}_dead") == 0
        assert await redis_client.lrange(consumer.staging_name, 0, -1) == [raw]
        assert await redis_client.sismember("staging:jobs", "export_ok")
        assert json.loads(await redis_client.get("staging:meta:export_ok")) == {
            "queue": consumer.staging_name, "payload": raw,
        }

class TestStagingDurability:

    def _make_consumer(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        return consumer

    async def _stage(self, redis_client, task_id):
        consumer = self._make_consumer(redis_client)
        payload = json.dumps({"task_id": task_id, "user_id": 42, "chat_id": 100})
        await redis_client.rpush(consumer.queue_name, payload)
        assert (await consumer.get_job()).task_id == task_id
        return consumer, payload

    @pytest.mark.asyncio
    async def test_mark_job_cancelled_atomically_writes_event_and_cleanup(self, redis_client):
        task_id = "export_atomic_cancel"
        consumer, payload = await self._stage(redis_client, task_id)
        await redis_client.set(f"cancel_export:{task_id}", "1")
        await redis_client.set(f"job:processing:{task_id}", "1")
        redis_client.commands.clear()
        assert await consumer.mark_job_cancelled(task_id, 42)
        args = redis_client.only_command("EVAL")
        assert args[1] == 9
        assert args[2:11] == (f"job:completed:{task_id}", f"job:processing:{task_id}",
                              "staging:jobs", consumer.staging_name, f"staging:meta:{task_id}",
                              settings.STATS_STREAM_KEY, f"job:cancelled_event:{task_id}",
                              f"cancel_export:{task_id}", f"job:failed:{task_id}")
        assert args[15] == "100000" and args[17] == payload
        assert await consumer.is_job_cancelled(task_id)
        assert not await redis_client.exists(f"job:processing:{task_id}", f"staging:meta:{task_id}",
                                             f"cancel_export:{task_id}")
        assert not await redis_client.sismember("staging:jobs", task_id)
        assert await redis_client.llen(consumer.staging_name) == 0
        [(_, fields)] = await redis_client.xrange(settings.STATS_STREAM_KEY)
        event = json.loads(fields["payload"])
        assert event["type"] == "export.cancelled" and event["task_id"] == task_id
        assert event["bot_user_id"] == 42

    @pytest.mark.asyncio
    @pytest.mark.parametrize(("message_ref", "reference_state", "expected_final"), [
        ("123:77", "pending", True),
        (None, "stored", True),
        (None, "missing_final", True),
        (None, "pending", False),
        (None, None, True),  # The pending marker expired; no late ref is possible.
    ])
    async def test_worker_event_marks_only_resolved_missing_message_refs_final(
        self, message_ref, reference_state, expected_final, redis_client
    ):
        task_id = "export_ref_finality"
        consumer, _ = await self._stage(redis_client, task_id)
        await redis_client.set(f"cancel_export:{task_id}", "1")
        if message_ref is not None:
            await redis_client.set(f"queue_msg:{task_id}", message_ref)
        if reference_state is not None:
            await redis_client.set(f"queue_msg_ref_state:{task_id}", reference_state)
        assert await consumer.mark_job_cancelled(task_id, 42)
        [(_, fields)] = await redis_client.xrange(settings.STATS_STREAM_KEY)
        event = json.loads(fields["payload"])
        assert event.get("queue_message_ref_final") is (True if expected_final else None)

    @pytest.mark.asyncio
    async def test_cancel_finalization_and_marker_check_fail_closed_without_redis(self):
        consumer = QueueConsumer()

        assert await consumer.mark_job_cancelled("export_no_redis", 42) is False
        assert await consumer.is_job_cancelled("export_no_redis") is False

    @pytest.mark.asyncio
    async def test_recovery_leaves_empty_queues_unchanged(self, redis_client):
        consumer = self._make_consumer(redis_client)
        redis_client.commands.clear()
        assert await consumer.recover_staging_jobs() == 0
        assert sum(cmd[0] == "EVAL" for cmd in redis_client.commands) == 3
        assert not any(cmd[0] == "DEL" for cmd in redis_client.commands)
        assert await redis_client.dbsize() == 0

    @pytest.mark.asyncio
    async def test_mark_job_cancelled_does_not_confirm_when_eval_fails_before_commit(self, redis_client):
        task_id = "export_eval_failure"
        consumer, payload = await self._stage(redis_client, task_id)
        await redis_client.set(f"cancel_export:{task_id}", "1")
        await redis_client.set(settings.STATS_STREAM_KEY, "wrong type")
        assert not await consumer.mark_job_cancelled(task_id, 42)
        assert await redis_client.lrange(consumer.staging_name, 0, -1) == [payload]
        assert not await redis_client.exists(f"job:completed:{task_id}", f"job:cancelled_event:{task_id}")
        assert await redis_client.get(settings.STATS_STREAM_KEY) == "wrong type"

    @pytest.mark.asyncio
    @pytest.mark.parametrize("staging_metadata", [
        None,
        "not-json",
        json.dumps({"queue": "telegram_export_processing", "payload": None}),
        json.dumps({"queue": [], "payload": "payload"}),
    ])
    async def test_mark_job_cancelled_requires_valid_staging_metadata(self, staging_metadata, redis_client):
        consumer = self._make_consumer(redis_client)
        if staging_metadata is not None:
            await redis_client.set("staging:meta:export_bad_staging_meta", staging_metadata)
        redis_client.commands.clear()
        assert not await consumer.mark_job_cancelled("export_bad_staging_meta", 42)
        assert not any(cmd[0] == "EVAL" for cmd in redis_client.commands)
        assert not await redis_client.exists("job:completed:export_bad_staging_meta", settings.STATS_STREAM_KEY)

    @pytest.mark.asyncio
    async def test_mark_job_cancelled_does_not_confirm_when_lua_rejects_transition(self, redis_client):
        task_id = "export_stale_cancel"
        consumer, payload = await self._stage(redis_client, task_id)
        redis_client.commands.clear()
        assert not await consumer.mark_job_cancelled(task_id, 42)
        assert sum(cmd[0] == "EVAL" for cmd in redis_client.commands) == 1
        assert await redis_client.lrange(consumer.staging_name, 0, -1) == [payload]
        assert not await redis_client.exists(f"job:completed:{task_id}", settings.STATS_STREAM_KEY)

    @pytest.mark.asyncio
    async def test_cancellation_marker_without_completed_state_is_not_confirmed(self, redis_client):
        consumer = self._make_consumer(redis_client)
        await redis_client.set("job:cancelled_event:export_partial", "1")
        redis_client.commands.clear()
        assert not await consumer.is_job_cancelled("export_partial")
        assert redis_client.only_command("EXISTS") == (
            "job:cancelled_event:export_partial", "job:completed:export_partial")
        await redis_client.set("job:completed:export_partial", "1")
        assert await consumer.is_job_cancelled("export_partial")

    @pytest.mark.asyncio
    async def test_cancellation_marker_read_failure_fails_closed(self, redis_client):
        from redis.asyncio import Redis
        from redis.exceptions import NoPermissionError

        await redis_client.execute_command("ACL", "SETUSER", "reader", "on", ">secret", "~*", "+@all", "-exists")
        restricted = Redis(unix_socket_path=str(redis_client.socket_path), username="reader",
                           password="secret", decode_responses=True)
        consumer = self._make_consumer(restricted)
        try:
            with pytest.raises(NoPermissionError):
                await restricted.exists("job:cancelled_event:export_unavailable", "job:completed:export_unavailable")
            assert not await consumer.is_job_cancelled("export_unavailable")
        finally:
            await restricted.aclose()

    @pytest.mark.asyncio
    async def test_get_job_pushes_to_staging(self, redis_client):
        consumer, payload = await self._stage(redis_client, "task_123")
        assert await redis_client.lrange(consumer.staging_name, 0, -1) == [payload]
        assert await redis_client.sismember("staging:jobs", "task_123")
        assert json.loads(await redis_client.get("staging:meta:task_123")) == {
            "queue": consumer.staging_name, "payload": payload}

    @pytest.mark.asyncio
    async def test_express_job_pushes_to_express_staging(self, redis_client):
        consumer = self._make_consumer(redis_client)
        payload = json.dumps({"task_id": "express_task", "user_id": 456, "chat_id": -1001234567890})
        await redis_client.rpush(consumer.express_queue_name, payload)
        assert (await consumer.get_job()).task_id == "express_task"
        assert await redis_client.lrange(consumer.staging_express_name, 0, -1) == [payload]
        assert await redis_client.sismember("staging:jobs", "express_task")
        assert json.loads(await redis_client.get("staging:meta:express_task")) == {
            "queue": consumer.staging_express_name, "payload": payload}

    @pytest.mark.asyncio
    async def test_invalid_json_goes_to_dlq_and_removed_from_staging(self, redis_client):
        consumer = self._make_consumer(redis_client)
        payload = "not valid json"
        await redis_client.rpush(consumer.queue_name, payload)
        assert await consumer.get_job() is None
        assert await redis_client.llen(consumer.staging_name) == 0
        [entry] = await redis_client.lrange(f"{consumer.queue_name}_dead", 0, -1)
        assert json.loads(entry)["raw"] == payload

    @pytest.mark.asyncio
    async def test_recover_staging_jobs(self, redis_client):
        consumer, payload = await self._stage(redis_client, "requeue")
        second = json.dumps({"task_id": "review", "user_id": 42, "chat_id": 100})
        await redis_client.rpush(consumer.express_queue_name, second)
        assert (await consumer.get_job()).task_id == "review"
        await redis_client.set("job:delivery-started:review", "1")
        redis_client.commands.clear()
        assert await consumer.recover_staging_jobs() == 1
        assert await redis_client.lrange(consumer.queue_name, 0, -1) == [payload]
        assert await redis_client.lrange(consumer.queue_name + "_recovery_review", 0, -1) == [second]
        [record] = await redis_client.lrange("recovery:review:meta:" + consumer.queue_name + "_recovery_review", 0, -1)
        assert json.loads(record)["reason"] == "delivery_may_have_started"
        assert not await redis_client.sismember("staging:jobs", "requeue")
        assert not await redis_client.sismember("staging:jobs", "review")
        evals = [cmd for cmd in redis_client.commands if cmd[0] == "EVAL"]
        assert len(evals) == 5
        express = (consumer.staging_express_name, consumer.express_queue_name)
        normal = (consumer.staging_name, consumer.queue_name)
        subscription = (consumer.staging_subscription_name, consumer.subscription_queue_name)
        assert [cmd[3:5] for cmd in evals] == [express, express, normal, normal, subscription]
        for cmd in evals:
            assert cmd[2] == 3
            assert cmd[5] == consumer.queue_name + "_recovery_review"
            assert cmd[6:] == ("3", 1000, 30 * 24 * 60 * 60)
            assert "max_recovery_attempts_exceeded" in cmd[1]

    @pytest.mark.asyncio
    async def test_mark_job_completed_untracks_and_removes_staging(self, redis_client):
        consumer, payload = await self._stage(redis_client, "task_123")
        await redis_client.set("job:processing:task_123", "1")
        assert await consumer.mark_job_completed("task_123")
        stats = await redis_client.info("commandstats")
        assert stats["cmdstat_multi"]["calls"] == stats["cmdstat_exec"]["calls"] == 1
        assert not await redis_client.exists("job:processing:task_123", "staging:meta:task_123")
        assert not await redis_client.sismember("staging:jobs", "task_123")
        assert await redis_client.lrange(consumer.staging_name, 0, -1) == []
        assert await redis_client.get("job:completed:task_123")

    @pytest.mark.asyncio
    async def test_mark_job_completed_pipeline_failure_reports_false(self, redis_client):
        consumer, _ = await self._stage(redis_client, "task_123")
        await redis_client.delete("staging:jobs")
        await redis_client.set("staging:jobs", "wrong type")
        assert not await consumer.mark_job_completed("task_123")
        stats = await redis_client.info("commandstats")
        assert stats["cmdstat_multi"]["calls"] == stats["cmdstat_exec"]["calls"] == 1

    @pytest.mark.asyncio
    async def test_cancel_finalization_retries_after_redis_exec_failure(self, redis_client):
        from redis.asyncio import Redis

        consumer, payload = await self._stage(redis_client, "task_123")
        await redis_client.execute_command("ACL", "SETUSER", "noexec", "on", ">secret", "~*", "+@all", "-exec")
        restricted = Redis(unix_socket_path=str(redis_client.socket_path), username="noexec",
                           password="secret", decode_responses=True)
        consumer.redis_client = restricted
        try:
            assert not await consumer.mark_job_completed("task_123", retry_existing=True)
        finally:
            await restricted.aclose()
        consumer.redis_client = redis_client
        assert await redis_client.lrange(consumer.staging_name, 0, -1) == [payload]
        await redis_client.set("job:completed:task_123", "already committed")
        assert await consumer.mark_job_completed("task_123", retry_existing=True)
        assert await redis_client.get("job:completed:task_123") == "already committed"
        assert not await redis_client.exists("staging:meta:task_123")
        assert await redis_client.llen(consumer.staging_name) == 0
        assert not await redis_client.sismember("staging:jobs", "task_123")

    @pytest.mark.asyncio
    @pytest.mark.parametrize("failed", [True, False])
    async def test_terminal_event_untracks_and_removes_staging(self, failed, redis_client):
        consumer, _ = await self._stage(redis_client, "task_123")
        if failed:
            assert await consumer.mark_job_failed("task_123", "some error", bot_user_id=42)
        else:
            assert await consumer.mark_job_completed("task_123", bot_user_id=42, messages_count=0)
        assert not await redis_client.sismember("staging:jobs", "task_123")
        assert not await redis_client.exists("staging:meta:task_123")
        assert await redis_client.llen(consumer.staging_name) == 0
        [(_, fields)] = await redis_client.xrange(settings.STATS_STREAM_KEY)
        event = json.loads(fields["payload"])
        assert event["type"] == ("export.failed" if failed else "export.completed")
        assert event["task_id"] == "task_123" and event["bot_user_id"] == 42
        assert "subscription_id" not in event
        if not failed:
            assert event["messages_count"] == 0

    @pytest.mark.asyncio
    async def test_publish_cancelled_event_includes_task_and_user(self, redis_client):
        consumer = self._make_consumer(redis_client)
        await consumer.publish_cancelled_event("export_cancelled", 42)
        [(_, fields)] = await redis_client.xrange(settings.STATS_STREAM_KEY)
        event = json.loads(fields["payload"])
        assert event["type"] == "export.cancelled"
        assert event["task_id"] == "export_cancelled"
        assert event["bot_user_id"] == 42
        assert event["status"] == "cancelled"


@pytest.mark.asyncio
@pytest.mark.parametrize("connected", [True, False])
async def test_queue_consumer_factory_only_returns_connected_consumer(connected, redis_client, monkeypatch):
    from queue_consumer import create_queue_consumer

    async def forward(reader, writer):
        upstream_reader, upstream_writer = await asyncio.open_unix_connection(str(redis_client.socket_path))

        async def copy(source, target):
            try:
                while data := await source.read(65536):
                    target.write(data)
                    await target.drain()
            finally:
                target.close()

        await asyncio.gather(copy(reader, upstream_writer), copy(upstream_reader, writer))

    server = await asyncio.start_server(forward, "127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]
    monkeypatch.setattr(settings, "REDIS_HOST", "127.0.0.1")
    monkeypatch.setattr(settings, "REDIS_PORT", port)
    monkeypatch.setattr(settings, "REDIS_DB", 0)
    monkeypatch.setattr(settings, "REDIS_PASSWORD", None)
    if not connected:
        server.close()
        await server.wait_closed()
    try:
        if connected:
            consumer = await create_queue_consumer()
            assert isinstance(consumer, QueueConsumer)
            assert await consumer.redis_client.ping()
            await consumer.disconnect()
        else:
            with pytest.raises(RuntimeError, match="Failed to connect"):
                await create_queue_consumer()
    finally:
        server.close()
        await server.wait_closed()


@pytest.mark.asyncio
async def test_claim_script_rolls_back_if_staging_metadata_write_fails(redis_client):
    from redis.asyncio import Redis

    await redis_client.execute_command("ACL", "SETUSER", "limited", "on", ">secret", "~*", "+@all", "-set")
    restricted = Redis(unix_socket_path=str(redis_client.socket_path), username="limited",
                       password="secret", decode_responses=True)
    consumer = QueueConsumer()
    consumer.redis_client = restricted
    payload = json.dumps({"task_id": "job", "user_id": 42, "chat_id": 100})
    await redis_client.rpush(consumer.queue_name, payload)
    try:
        assert await consumer.get_job() is None
        assert consumer.recovery_pending
        assert await redis_client.lrange(consumer.queue_name, 0, -1) == [payload]
        assert await redis_client.llen(consumer.staging_name) == 0
        assert not await redis_client.sismember("staging:jobs", "job")
        assert not await redis_client.exists("staging:meta:job")
    finally:
        await restricted.aclose()


@pytest.mark.asyncio
async def test_only_interactive_queues_are_inspected_for_lease_renewal(redis_client):
    consumer = QueueConsumer()
    await consumer.renew_waiting_export_leases()
    consumer.redis_client = redis_client
    for lane, task, user in ((consumer.queue_name, "main", 1),
                             (consumer.express_queue_name, "express", 2),
                             (consumer.subscription_queue_name, "sub", 3)):
        await redis_client.rpush(lane, json.dumps({"task_id": task, "user_id": user}))
        await redis_client.set(f"active_export:{user}", task, ex=30)
        await redis_client.set(f"job_json:{task}", "1", ex=30)
    redis_client.commands.clear()
    await consumer.renew_waiting_export_leases(seconds=600)
    script, count, main, express, ttl = redis_client.only_command("EVAL")
    assert (count, main, express, ttl) == (2, consumer.queue_name, consumer.express_queue_name, 600)
    assert "redis.call('GET', active) == job.task_id" in script
    assert 590 <= await redis_client.ttl("job_json:main") <= 600
    assert 590 <= await redis_client.ttl("job_json:express") <= 600
    assert 0 < await redis_client.ttl("job_json:sub") <= 30

@pytest.mark.asyncio
async def test_conflicting_claim_is_reported_without_consuming_other_metadata(caplog, redis_client):
    consumer = QueueConsumer()
    consumer.redis_client = redis_client
    payload = json.dumps({"task_id": "conflict", "user_id": 42, "chat_id": 100})
    await redis_client.rpush(consumer.queue_name, payload)
    await redis_client.set("staging:meta:conflict", "other metadata")
    assert await consumer.get_job() is None
    assert "Quarantined queue payload" in caplog.text
    assert await redis_client.get("staging:meta:conflict") == "other metadata"
    [entry] = await redis_client.lrange(consumer.queue_name + "_dead", 0, -1)
    assert json.loads(entry)["raw"] == payload
    assert json.loads(entry)["reason"] == "Conflicting staging metadata"


async def test_claim_after_error_defers_until_recovery_has_scanned_every_lane(redis_client):
    consumer = QueueConsumer()
    consumer.redis_client = redis_client
    payload = json.dumps({"task_id": "ok", "user_id": 42, "chat_id": 3})
    await redis_client.rpush(consumer.queue_name, payload)
    await redis_client.set("staging:jobs", "wrong type")
    redis_client.commands.clear()
    assert await consumer.get_job() is None
    assert consumer.recovery_pending
    await redis_client.delete("staging:jobs")
    await redis_client.set(consumer.staging_express_name, "wrong type")
    assert await consumer.get_job() is None
    assert consumer.recovery_pending
    assert await redis_client.lrange(consumer.queue_name, 0, -1) == [payload]
    await redis_client.delete(consumer.staging_express_name)
    assert (await consumer.get_job()).task_id == "ok"
    assert not consumer.recovery_pending
    assert [cmd[2] for cmd in redis_client.commands if cmd[0] == "EVAL"] == [8, 3, 3, 3, 3, 8]


@pytest.mark.parametrize("case", ["opposite", "metadata", "stream", "retry"])
async def test_failure_commit_checks_destinations_before_mutation(case, redis_client):
    consumer = QueueConsumer()
    consumer.redis_client = redis_client
    job = ExportRequest(task_id="failed", chat_id=900, user_id=42)
    if case == "opposite":
        await redis_client.set("job:completed:failed", "existing")
    elif case == "metadata":
        await redis_client.set("staging:meta:failed", "[]")
    elif case == "stream":
        await redis_client.set(settings.STATS_STREAM_KEY, "wrong type")
    else:
        await redis_client.set("job:failed:failed", "existing")
    redis_client.commands.clear()
    assert await consumer.mark_job_failed(job.task_id, "err", job=job) is (case == "retry")
    assert sum(cmd[0] == "EVAL" for cmd in redis_client.commands) == (0 if case == "metadata" else 1)
    if case == "retry":
        assert await redis_client.get("job:failed:failed") == "existing"
    else:
        assert not await redis_client.exists("job:failed:failed")

@pytest.mark.parametrize("chat", [900, "valid_channel", "secret:fixture"])
async def test_invalid_claim_event_keeps_safe_context_without_validation_input(chat, redis_client):
    consumer = QueueConsumer()
    consumer.redis_client = redis_client
    raw = json.dumps({"task_id": "bad_limit", "limit": "secret:fixture", "chat_id": chat,
                      "user_id": 42, "subscription_id": 88, "source": "subscription", "topic_id": 5})
    await redis_client.rpush(consumer.subscription_queue_name, raw)
    assert await consumer.get_job() is None
    [(_, fields)] = await redis_client.xrange(settings.STATS_STREAM_KEY)
    assert "secret:fixture" not in fields["payload"]
    event = json.loads(fields["payload"])
    assert event["subscription_id"] == 88 and event["source"] == "subscription"
    assert event["topic_id"] == 5 and event["bot_user_id"] == 42
    assert event.get("chat_id_raw") == (None if chat == "secret:fixture" else str(chat))


@pytest.mark.parametrize("bound", ["2026-03-02T04:29:59", "invalid-date"])
@pytest.mark.parametrize("cancelled", [False, True])
async def test_rejected_subscription_preserves_only_valid_window_in_both_outcomes(bound, cancelled, redis_client):
    queue = QueueConsumer()
    queue.redis_client = redis_client
    raw = json.dumps({"task_id": "bad_window", "source": "subscription", "subscription_id": 11,
                      "user_id": 5, "to_date": bound})
    if cancelled:
        await redis_client.set("cancel_export:bad_window", "1")
    await redis_client.rpush(queue.subscription_queue_name, raw)
    assert await queue.get_job() is None
    [(_, fields)] = await redis_client.xrange(settings.STATS_STREAM_KEY)
    event = json.loads(fields["payload"])
    assert event["type"] == ("export.cancelled" if cancelled else "export.failed")
    assert event["subscription_id"] == 11
    if bound == "invalid-date":
        assert "to_date" not in event
    else:
        assert event["to_date"] == bound
        job = ExportRequest(task_id="valid", chat_id=100, user_id=5, to_date=bound)
        assert queue._delivery_event_context(job)["to_date"] == bound
