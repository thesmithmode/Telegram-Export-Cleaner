
import json
import pytest
from unittest.mock import MagicMock, AsyncMock, patch

from models import ExportRequest
from queue_consumer import QueueConsumer

class TestQueueConsumer:

    def test_init(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            consumer = QueueConsumer()

            assert consumer.queue_name == "telegram_export"
            assert consumer.redis_client is None

    def test_redis_url_without_password(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            consumer = QueueConsumer()

            assert consumer.redis_url == "redis://redis:6379/0"

    def test_redis_url_with_password(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = "secret123"
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            consumer = QueueConsumer()

            assert consumer.redis_url == "redis://:secret123@redis:6379/0"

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

    async def test_push_job_serializes_and_rpush(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            with patch('queue_consumer.redis.from_url', new_callable=AsyncMock) as mock_redis:
                mock_client = AsyncMock()
                mock_client.rpush = AsyncMock(return_value=1)
                mock_redis.return_value = mock_client

                consumer = QueueConsumer()
                consumer.redis_client = mock_client

                job = ExportRequest(
                    task_id="test_123",
                    user_id=456,
                    chat_id=-1001234567890,
                    limit=100
                )

                result = await consumer.push_job(job)

                assert result is True
                mock_client.rpush.assert_called_once()
                # Verify job was serialized to JSON
                call_args = mock_client.rpush.call_args
                assert "telegram_export" in call_args[0]
                # Check JSON contains task_id
                json_data = json.loads(call_args[0][1])
                assert json_data['task_id'] == "test_123"

    async def test_mark_job_processing_sets_key_with_ttl(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"
            mock_settings.JOB_TIMEOUT = 3600

            with patch('queue_consumer.redis.from_url', new_callable=AsyncMock) as mock_redis:
                mock_client = AsyncMock()
                mock_client.setex = AsyncMock(return_value=True)
                mock_redis.return_value = mock_client

                consumer = QueueConsumer()
                consumer.redis_client = mock_client

                result = await consumer.mark_job_processing("test_123")

                assert result is True
                mock_client.setex.assert_called_once()
                # Verify key format and TTL
                call_args = mock_client.setex.call_args
                assert "job:processing:test_123" in call_args[0]
                assert call_args[0][1] == 3600  # TTL

    async def test_mark_job_completed_deletes_and_sets(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            with patch('queue_consumer.redis.from_url', new_callable=AsyncMock) as mock_redis:
                mock_client = AsyncMock()
                # No staging meta → lrem path skipped
                mock_client.get = AsyncMock(return_value=None)

                # Pipeline mock: terminal marker and cleanup share one MULTI/EXEC.
                mock_pipe = MagicMock()
                mock_pipe.execute = AsyncMock(return_value=[1, 1, 1, True])
                mock_client.pipeline = MagicMock(return_value=mock_pipe)

                mock_redis.return_value = mock_client

                consumer = QueueConsumer()
                consumer.redis_client = mock_client

                result = await consumer.mark_job_completed("test_123")

                assert result is True
                # Regression S2: pipeline с transaction=True — иначе partial-fail
                # оставит job в несогласованном состоянии.
                mock_client.pipeline.assert_called_once_with(transaction=True)
                # SET NX is the last command in the same transaction, after cleanup.
                mock_pipe.set.assert_called_once()
                set_call = mock_pipe.set.call_args
                assert set_call.args[0] == "job:completed:test_123"
                assert set_call.kwargs.get("nx") is True
                assert set_call.kwargs.get("ex") is not None
                # delete queued for processing key
                mock_pipe.delete.assert_any_call("job:processing:test_123")
                # Pipeline actually executed (otherwise nothing happens on Redis)
                mock_pipe.execute.assert_awaited_once()

    async def test_mark_job_failed_stores_error_json(self):
        consumer = QueueConsumer()
        consumer.redis_client = AsyncMock()
        consumer.redis_client.get.return_value = None
        consumer.redis_client.eval.return_value = 1
        assert await consumer.mark_job_failed("test_123", "Network timeout")
        consumer.redis_client.eval.assert_awaited_once()
        args = consumer.redis_client.eval.await_args.args
        assert args[1:4] == (9, "job:failed:test_123", "job:completed:test_123")
        assert args[8] == "job:processing:test_123"
        assert "redis.call('DEL', KEYS[6], KEYS[7]" in args[0]
        assert "redis.call('EXISTS', KEYS[1])" in args[0]
        value = json.loads(args[12])
        assert value["error"] == "Network timeout" and "timestamp" in value
        assert json.loads(args[14])["type"] == "export.failed"

    async def test_get_queue_stats_returns_count(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            with patch('queue_consumer.redis.from_url', new_callable=AsyncMock) as mock_redis:
                mock_client = AsyncMock()
                mock_client.llen = AsyncMock(return_value=42)
                mock_redis.return_value = mock_client

                consumer = QueueConsumer()
                consumer.redis_client = mock_client

                result = await consumer.get_queue_stats()

                assert result is not None
                assert result['queue_name'] == "telegram_export"
                assert result['pending_jobs'] == 42
                assert 'timestamp' in result
                mock_client.llen.assert_called_once_with("telegram_export")

@pytest.mark.asyncio
class TestQueueConsumerAsync:

    async def test_context_manager(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            with patch('queue_consumer.redis.from_url', new_callable=AsyncMock) as mock_redis:
                mock_client = AsyncMock()
                mock_client.ping = AsyncMock(return_value=True)
                mock_client.aclose = AsyncMock()
                mock_redis.return_value = mock_client

                async with QueueConsumer() as consumer:
                    assert consumer.redis_client == mock_client

    async def test_connect_success(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            with patch('queue_consumer.redis.from_url', new_callable=AsyncMock) as mock_redis:
                mock_client = AsyncMock()
                mock_client.ping = AsyncMock(return_value=True)
                mock_redis.return_value = mock_client

                consumer = QueueConsumer()
                result = await consumer.connect()

                assert result is True
                assert consumer.is_connected is True
                assert mock_redis.call_args.kwargs["socket_timeout"] == 10
                assert mock_redis.call_args.kwargs["socket_connect_timeout"] == 5

    async def test_disconnect(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            with patch('queue_consumer.redis.from_url', new_callable=AsyncMock) as mock_redis:
                mock_client = AsyncMock()
                mock_client.ping = AsyncMock(return_value=True)
                mock_client.aclose = AsyncMock()
                mock_redis.return_value = mock_client

                consumer = QueueConsumer()
                await consumer.connect()
                await consumer.disconnect()

                mock_client.aclose.assert_awaited_once()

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

    async def test_returns_parsed_jobs(self):
        job1 = ExportRequest(task_id="t1", user_id=1, chat_id=100)
        job2 = ExportRequest(task_id="t2", user_id=2, chat_id=200)

        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            consumer = QueueConsumer()
            mock_client = AsyncMock()
            mock_client.llen = AsyncMock(side_effect=lambda key: 2 if "express" in key else 0)
            mock_client.lrange = AsyncMock(return_value=[
                json.dumps(job1.model_dump()),
                json.dumps(job2.model_dump()),
            ])
            consumer.redis_client = mock_client

            result = await consumer.get_pending_jobs()

            assert result["total_count"] == 2
            assert len(result["jobs"]) == 2
            assert result["jobs"][0].task_id == "t1"
            assert result["jobs"][1].task_id == "t2"
            mock_client.lrange.assert_called()

    async def test_returns_empty_on_no_client(self):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            consumer = QueueConsumer()
            # redis_client is None by default
            result = await consumer.get_pending_jobs()
            assert result == {"jobs": [], "total_count": 0}

    async def test_skips_invalid_json(self):
        valid_job = ExportRequest(task_id="t1", user_id=1, chat_id=100)

        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            consumer = QueueConsumer()
            mock_client = AsyncMock()
            mock_client.llen = AsyncMock(side_effect=lambda key: 2 if "express" in key else 0)
            mock_client.lrange = AsyncMock(return_value=[
                "not valid json {",
                json.dumps(valid_job.model_dump()),
            ])
            consumer.redis_client = mock_client

            result = await consumer.get_pending_jobs()

            assert len(result["jobs"]) == 1
            assert result["jobs"][0].task_id == "t1"

@pytest.mark.asyncio
class TestDeadLetterQueue:

    def _make_consumer(self, mock_client):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"
            consumer = QueueConsumer()
        consumer.redis_client = mock_client
        return consumer

    @staticmethod
    def _dlq_calls(mock_client):
        return [
            c for c in mock_client.eval.call_args_list
            if c.args and "dead-letter queue" in c.args[0]
        ]

    async def test_invalid_json_moves_to_dlq(self):
        mock_client = AsyncMock()
        mock_client.eval = AsyncMock(return_value=["telegram_export_processing", "not valid json {"])
        mock_client.rpush = AsyncMock(return_value=1)
        mock_client.lrem = AsyncMock(return_value=1)

        consumer = self._make_consumer(mock_client)
        result = await consumer.get_job()

        assert result is None
        dlq_calls = self._dlq_calls(mock_client)
        assert len(dlq_calls) == 1, "Невалидный JSON должен ровно один раз уйти в DLQ"
        dlq_call = dlq_calls[0]
        assert dlq_call.args[1:3] == (5, "telegram_export_dead")
        dlq_entry = json.loads(dlq_call.args[7])
        assert "JSON parse error" in dlq_entry["reason"]
        assert dlq_entry["raw"] == "not valid json {"
        # Payload and metadata cleanup happen in one Redis transaction.
        discard = next(c for c in mock_client.eval.call_args_list
                       if "claim staging queue" in c.args[0])
        assert discard.args[4:6] == ("staging:jobs", "telegram_export_processing")
        assert discard.args[-2:] == ("not valid json {", "")
        assert "LTRIM" in dlq_call.args[0]
        assert "EXPIRE" in dlq_call.args[0]
        assert dlq_call.args[8:10] == (1000, 30 * 24 * 60 * 60)

    async def test_validation_error_moves_to_dlq(self):
        invalid_job = json.dumps({"task_id": "t1"})  # Missing user_id, chat_id
        mock_client = AsyncMock()
        mock_client.eval = AsyncMock(return_value=["telegram_export_processing", invalid_job])
        mock_client.rpush = AsyncMock(return_value=1)
        mock_client.lrem = AsyncMock(return_value=1)

        consumer = self._make_consumer(mock_client)
        result = await consumer.get_job()

        assert result is None
        dlq_calls = self._dlq_calls(mock_client)
        assert len(dlq_calls) == 1, "Невалидная задача должна ровно один раз уйти в DLQ"
        dlq_call = dlq_calls[0]
        assert dlq_call.args[1:3] == (5, "telegram_export_dead")
        dlq_entry = json.loads(dlq_call.args[7])
        assert "Validation error" in dlq_entry["reason"]
        discard = next(c for c in mock_client.eval.call_args_list
                       if "claim staging queue" in c.args[0])
        assert discard.args[-2:] == (invalid_job, "t1")

    async def test_dlq_publishes_failed_event_with_task_id(self):
        invalid_job = json.dumps({"task_id": "sub_abc123"})  # Missing required fields
        mock_client = AsyncMock()
        mock_client.eval = AsyncMock(return_value=["telegram_export_processing", invalid_job])
        mock_client.rpush = AsyncMock(return_value=1)
        mock_client.lrem = AsyncMock(return_value=1)
        mock_client.xadd = AsyncMock(return_value=b"1-0")

        consumer = self._make_consumer(mock_client)
        result = await consumer.get_job()

        assert result is None
        [transfer] = self._dlq_calls(mock_client)
        assert transfer.args[3] == "stats:events"
        assert "redis.pcall('XADD'" in transfer.args[0]
        payload = json.loads(transfer.args[-3])
        assert payload["type"] == "export.failed"
        assert payload["task_id"] == "sub_abc123"
        assert "DLQ" in payload["error"]

    async def test_dlq_skips_failed_event_when_job_unparseable(self):
        mock_client = AsyncMock()
        mock_client.eval = AsyncMock(return_value=["telegram_export_processing", "not valid json {"])
        mock_client.rpush = AsyncMock(return_value=1)
        mock_client.lrem = AsyncMock(return_value=1)
        mock_client.xadd = AsyncMock(return_value=b"1-0")

        consumer = self._make_consumer(mock_client)
        await consumer.get_job()

        assert self._dlq_calls(mock_client)[0].args[-3] == ""
        assert mock_client.xadd.call_count == 0, "Если task_id не извлечь, publish пропускается"

    async def test_valid_job_does_not_go_to_dlq(self):
        valid_job = json.dumps({
            "task_id": "export_ok",
            "user_id": 123,
            "chat_id": -1001234567890
        })
        mock_client = AsyncMock()
        mock_client.eval = AsyncMock(return_value=["telegram_export_processing", valid_job])
        mock_client.rpush = AsyncMock()

        consumer = self._make_consumer(mock_client)
        result = await consumer.get_job()

        assert result is not None
        assert result.task_id == "export_ok"
        # В DLQ не уходит; задача сразу атомарно переносится в staging через BLMOVE.
        assert self._dlq_calls(mock_client) == []
        claim_script = mock_client.eval.call_args.args[0]
        assert "SADD" in claim_script and "staging:meta:" in claim_script

class TestStagingDurability:

    def _make_consumer(self, mock_redis_client):
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.REDIS_HOST = "redis"
            mock_settings.REDIS_PORT = 6379
            mock_settings.REDIS_DB = 0
            mock_settings.REDIS_PASSWORD = None
            mock_settings.REDIS_QUEUE_NAME = "telegram_export"

            consumer = QueueConsumer()
            consumer.redis_client = mock_redis_client
            return consumer

    @pytest.mark.asyncio
    async def test_mark_job_cancelled_atomically_writes_event_and_cleanup(self):
        task_id = "export_atomic_cancel"
        payload = '{"task_id":"export_atomic_cancel"}'
        raw_meta = json.dumps({"queue": "telegram_export_processing", "payload": payload})
        mock_redis = AsyncMock()
        mock_redis.get = AsyncMock(return_value=raw_meta)
        mock_redis.mget = AsyncMock(return_value=[None, None])
        mock_redis.eval = AsyncMock(return_value=1)
        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.REDIS_HOST = "redis"
            queue_settings.REDIS_PORT = 6379
            queue_settings.REDIS_DB = 0
            queue_settings.REDIS_PASSWORD = None
            queue_settings.REDIS_QUEUE_NAME = "telegram_export"
            queue_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"
            queue_settings.STATS_STREAM_KEY = "stats:events"
            consumer = self._make_consumer(mock_redis)

        assert await consumer.mark_job_cancelled(task_id, 42) is True
        args = mock_redis.eval.call_args.args
        assert args[0].startswith("\nlocal function key_type")
        assert args[1] == 9
        assert args[2:11] == (
            f"job:completed:{task_id}",
            f"job:processing:{task_id}",
            "staging:jobs",
            "telegram_export_processing",
            f"staging:meta:{task_id}",
            "stats:events",
            f"job:cancelled_event:{task_id}",
            f"cancel_export:{task_id}",
            f"job:failed:{task_id}",
        )
        event = json.loads(args[14])
        assert event["type"] == "export.cancelled"
        assert event["task_id"] == task_id
        assert event["bot_user_id"] == 42
        assert args[15] == "100000"
        assert args[16] == raw_meta
        assert args[17] == payload

    @pytest.mark.asyncio
    @pytest.mark.parametrize(("message_ref", "reference_state", "expected_final"), [
        ("123:77", "pending", True),
        (None, "stored", True),
        (None, "missing_final", True),
        (None, "pending", False),
        (None, None, True),  # The pending marker expired; no late ref is possible.
    ])
    async def test_worker_event_marks_only_resolved_missing_message_refs_final(
        self, message_ref, reference_state, expected_final
    ):
        task_id = "export_ref_finality"
        raw_meta = json.dumps({
            "queue": "telegram_export_processing",
            "payload": '{"task_id":"export_ref_finality"}',
        })
        mock_redis = AsyncMock()
        mock_redis.get = AsyncMock(return_value=raw_meta)
        mock_redis.mget = AsyncMock(return_value=[message_ref, reference_state])
        mock_redis.eval = AsyncMock(return_value=1)
        consumer = TestStagingDurability()._make_consumer(mock_redis)
        with patch("queue_consumer.settings") as queue_settings:
            queue_settings.STATS_STREAM_KEY = "stats:events"

            assert await consumer.mark_job_cancelled(task_id, 42) is True

        event = json.loads(mock_redis.eval.call_args.args[14])
        assert event.get("queue_message_ref_final") is (True if expected_final else None)

    @pytest.mark.asyncio
    async def test_cancel_finalization_and_marker_check_fail_closed_without_redis(self):
        consumer = QueueConsumer()

        assert await consumer.mark_job_cancelled("export_no_redis", 42) is False
        assert await consumer.is_job_cancelled("export_no_redis") is False

    @pytest.mark.asyncio
    async def test_recovery_leaves_empty_queues_unchanged(self):
        redis = AsyncMock()
        redis.eval.return_value = 0
        consumer = self._make_consumer(redis)
        assert await consumer.recover_staging_jobs() == 0
        assert redis.eval.await_count == 3
        redis.delete.assert_not_awaited()

    @pytest.mark.asyncio
    async def test_mark_job_cancelled_does_not_confirm_when_eval_fails_before_commit(self):
        raw_meta = json.dumps({
            "queue": "telegram_export_processing",
            "payload": '{"task_id":"export_eval_failure"}',
        })
        mock_redis = AsyncMock()
        mock_redis.get = AsyncMock(return_value=raw_meta)
        mock_redis.mget = AsyncMock(return_value=[None, None])
        mock_redis.eval = AsyncMock(side_effect=RuntimeError("before EVAL"))
        consumer = self._make_consumer(mock_redis)

        assert await consumer.mark_job_cancelled("export_eval_failure", 42) is False

    @pytest.mark.asyncio
    @pytest.mark.parametrize("staging_metadata", [
        None,
        "not-json",
        json.dumps({"queue": "telegram_export_processing", "payload": None}),
        json.dumps({"queue": [], "payload": "payload"}),
    ])
    async def test_mark_job_cancelled_requires_valid_staging_metadata(self, staging_metadata):
        mock_redis = AsyncMock()
        mock_redis.get = AsyncMock(return_value=staging_metadata)
        consumer = self._make_consumer(mock_redis)

        assert await consumer.mark_job_cancelled("export_bad_staging_meta", 42) is False

        mock_redis.eval.assert_not_awaited()

    @pytest.mark.asyncio
    async def test_mark_job_cancelled_does_not_confirm_when_lua_rejects_transition(self):
        raw_meta = json.dumps({
            "queue": "telegram_export_processing",
            "payload": '{"task_id":"export_stale_cancel"}',
        })
        mock_redis = AsyncMock()
        mock_redis.get = AsyncMock(return_value=raw_meta)
        mock_redis.mget = AsyncMock(return_value=[None, None])
        mock_redis.eval = AsyncMock(return_value=0)
        consumer = self._make_consumer(mock_redis)

        assert await consumer.mark_job_cancelled("export_stale_cancel", 42) is False
        mock_redis.eval.assert_awaited_once()

    @pytest.mark.asyncio
    async def test_cancellation_marker_without_completed_state_is_not_confirmed(self):
        mock_redis = AsyncMock()
        mock_redis.exists = AsyncMock(return_value=1)
        consumer = self._make_consumer(mock_redis)

        assert await consumer.is_job_cancelled("export_partial") is False
        mock_redis.exists.assert_awaited_once_with(
            "job:cancelled_event:export_partial", "job:completed:export_partial"
        )

        mock_redis.exists.return_value = 2
        assert await consumer.is_job_cancelled("export_partial") is True

    @pytest.mark.asyncio
    async def test_cancellation_marker_read_failure_fails_closed(self):
        mock_redis = AsyncMock()
        mock_redis.exists = AsyncMock(side_effect=RuntimeError("Redis unavailable"))
        consumer = self._make_consumer(mock_redis)

        assert await consumer.is_job_cancelled("export_unavailable") is False
        mock_redis.exists.assert_awaited_once_with(
            "job:cancelled_event:export_unavailable", "job:completed:export_unavailable"
        )

    @pytest.mark.asyncio
    async def test_get_job_pushes_to_staging(self):
        valid_job = json.dumps({
            "task_id": "task_123",
            "user_id": 456,
            "chat_id": -1001234567890
        })
        mock_client = AsyncMock()
        mock_client.eval = AsyncMock(return_value=["telegram_export_processing", valid_job])
        mock_client.rpush = AsyncMock()
        mock_client.sadd = AsyncMock()
        mock_client.setex = AsyncMock()

        consumer = self._make_consumer(mock_client)
        result = await consumer.get_job()

        assert result is not None
        assert result.task_id == "task_123"
        mock_client.eval.assert_awaited_once()
        claim = mock_client.eval.call_args
        assert claim.args[1] == 8
        assert claim.args[-4:] == ("staging:jobs", "telegram_export_dead", 1000, 30 * 24 * 60 * 60)
        assert "LMOVE" in claim.args[0] and "SADD" in claim.args[0]
        assert "staging:meta:" in claim.args[0]
        mock_client.sadd.assert_not_awaited()
        mock_client.set.assert_not_awaited()

    @pytest.mark.asyncio
    async def test_express_job_pushes_to_express_staging(self):
        valid_job = json.dumps({
            "task_id": "express_task",
            "user_id": 456,
            "chat_id": -1001234567890
        })
        mock_client = AsyncMock()
        mock_client.eval = AsyncMock(return_value=["telegram_export_express_processing", valid_job])
        mock_client.rpush = AsyncMock()
        mock_client.sadd = AsyncMock()
        mock_client.setex = AsyncMock()

        consumer = self._make_consumer(mock_client)
        result = await consumer.get_job()

        assert result is not None
        mock_client.eval.assert_awaited_once()
        claim = mock_client.eval.call_args
        assert "telegram_export_express_processing" in claim.args
        assert "staging:meta:" in claim.args[0]

    @pytest.mark.asyncio
    async def test_invalid_json_goes_to_dlq_and_removed_from_staging(self):
        invalid_json = "not valid json"
        mock_client = AsyncMock()
        mock_client.eval = AsyncMock(return_value=["telegram_export_processing", invalid_json])
        mock_client.rpush = AsyncMock()
        mock_client.lrem = AsyncMock()

        consumer = self._make_consumer(mock_client)
        result = await consumer.get_job()

        assert result is None
        # Invalid job is removed with matching recovery metadata atomically.
        discard = next(c for c in mock_client.eval.call_args_list
                       if "claim staging queue" in c.args[0])
        assert discard.args[-2:] == (invalid_json, "")
        # Moved to DLQ
        dlq_call = [c for c in mock_client.eval.call_args_list if "dead-letter queue" in c.args[0]]
        assert len(dlq_call) > 0

    @pytest.mark.asyncio
    async def test_recover_staging_jobs(self):
        mock_client = AsyncMock()
        mock_client.eval = AsyncMock(side_effect=[1, 2, 0, 3, 0, 0])
        consumer = self._make_consumer(mock_client)
        assert await consumer.recover_staging_jobs() == 1
        assert mock_client.eval.await_count == 6
        assert mock_client.eval.call_args.args[4] == "telegram_export_recovery_review"
        script_args = mock_client.eval.call_args.args
        recovery_script = script_args[0]
        assert script_args[5:] == ("3", 1000, 30 * 24 * 60 * 60)
        assert "staging:recovery-attempts:" in recovery_script
        assert "max_recovery_attempts_exceeded" in recovery_script
        # A delivery-started/sending marker must still route the job to review,
        # never through the automatic retry path.
        assert "if delivery_started or sending then" in recovery_script
        assert "reason = 'delivery_may_have_started'" in recovery_script

    @pytest.mark.asyncio
    async def test_mark_job_completed_untracks_and_removes_staging(self):
        import json as _json
        staging_meta = _json.dumps({
            "payload": '{"task_id":"task_123"}',
            "queue": "telegram_export_processing"
        })
        mock_client = AsyncMock()
        mock_client.get = AsyncMock(return_value=staging_meta)

        # Pipeline mock: sync queueing, async execute
        mock_pipe = MagicMock()
        mock_pipe.execute = AsyncMock(return_value=[1, 1, 1, 1, True])
        mock_client.pipeline = MagicMock(return_value=mock_pipe)

        consumer = self._make_consumer(mock_client)
        await consumer.mark_job_completed("task_123")

        # Regression S2: transaction=True обязателен — иначе partial-fail
        # оставит job в несогласованном состоянии (processing deleted, staging
        # ещё числит → recover_staging_jobs перезапустит уже завершённую).
        mock_client.pipeline.assert_called_once_with(transaction=True)

        # Staging payload получен ДО pipeline (GET не может быть в MULTI с чтением)
        mock_client.get.assert_called_with("staging:meta:task_123")

        # Все write-операции заказаны в pipe, а не напрямую в клиент
        mock_pipe.srem.assert_called_with("staging:jobs", "task_123")
        mock_pipe.lrem.assert_called_once_with(
            "telegram_export_processing", 1, '{"task_id":"task_123"}'
        )
        # delete вызывается дважды: processing key и staging:meta
        delete_args = [c.args for c in mock_pipe.delete.call_args_list]
        assert ("job:processing:task_123",) in delete_args
        assert ("staging:meta:task_123",) in delete_args

        # Pipeline реально выполнен (execute awaited)
        mock_pipe.execute.assert_awaited_once()
        mock_pipe.set.assert_called_once()

    @pytest.mark.asyncio
    async def test_mark_job_completed_pipeline_failure_reports_false(self):
        import json as _json
        staging_meta = _json.dumps({
            "payload": '{"task_id":"task_123"}',
            "queue": "telegram_export_processing"
        })
        mock_client = AsyncMock()
        mock_client.get = AsyncMock(return_value=staging_meta)

        mock_pipe = MagicMock()
        mock_pipe.execute = AsyncMock(side_effect=Exception("EXEC failed"))
        mock_client.pipeline = MagicMock(return_value=mock_pipe)

        consumer = self._make_consumer(mock_client)
        result = await consumer.mark_job_completed("task_123")

        assert result is False, (
            "При падении pipeline.execute() функция ДОЛЖНА вернуть False, "
            "иначе caller поверит в успех и не перезапустит job"
        )
        mock_client.pipeline.assert_called_once_with(transaction=True)

    @pytest.mark.asyncio
    async def test_cancel_finalization_retries_after_redis_exec_failure(self):
        staging_meta = json.dumps({
            "payload": '{"task_id":"task_123"}',
            "queue": "telegram_export_processing",
        })
        mock_client = AsyncMock()
        mock_client.get = AsyncMock(return_value=staging_meta)

        failed_pipe = MagicMock()
        failed_pipe.execute = AsyncMock(side_effect=RuntimeError("Redis connection lost"))
        recovered_pipe = MagicMock()
        # Redis committed the first finalization, but the client lost its reply.
        # The retry must clean stale staging and report success without replacing
        # the already existing terminal marker.
        recovered_pipe.execute = AsyncMock(return_value=[1, 1, 1, 1, None])
        recovered_pipe.set = MagicMock()
        mock_client.pipeline = MagicMock(side_effect=[failed_pipe, recovered_pipe])

        consumer = self._make_consumer(mock_client)
        first = await consumer.mark_job_completed("task_123", retry_existing=True)
        second = await consumer.mark_job_completed("task_123", retry_existing=True)

        assert first is False
        assert second is True
        assert mock_client.pipeline.call_count == 2
        recovered_pipe.lrem.assert_called_once_with(
            "telegram_export_processing", 1, '{"task_id":"task_123"}'
        )
        recovered_pipe.set.assert_called_once_with(
            "job:completed:task_123", recovered_pipe.set.call_args.args[1],
            nx=True, ex=recovered_pipe.set.call_args.kwargs["ex"],
        )
        recovered_pipe.execute.assert_awaited_once()

    @pytest.mark.asyncio
    @pytest.mark.parametrize("failed", [True, False])
    async def test_terminal_event_untracks_and_removes_staging(self, failed):
        client = AsyncMock()
        consumer = self._make_consumer(client)
        meta = json.dumps({"payload": '{"task_id":"task_123"}', "queue": consumer.staging_name})
        client.get.return_value = meta
        client.eval.return_value = 1
        if failed:
            assert await consumer.mark_job_failed("task_123", "some error", bot_user_id=42)
        else:
            assert await consumer.mark_job_completed("task_123", bot_user_id=42, messages_count=0)
        client.eval.assert_awaited_once()
        args = client.eval.await_args.args
        assert args[4:7] == ("stats:events", "staging:jobs", consumer.staging_name)
        assert args[-2:] == (meta, '{"task_id":"task_123"}')
        assert "redis.call('SREM', KEYS[4], ARGV[1])" in args[0]
        assert "redis.call('LREM', KEYS[5], 1, ARGV[6])" in args[0]
        event = json.loads(args[14])
        assert event["type"] == ("export.failed" if failed else "export.completed")
        assert event["task_id"] == "task_123"
        assert event["bot_user_id"] == 42
        assert "subscription_id" not in event
        if not failed:
            assert event["messages_count"] == 0

    @pytest.mark.asyncio
    async def test_publish_cancelled_event_includes_task_and_user(self):
        import json as _json
        mock_client = AsyncMock()
        mock_client.xadd = AsyncMock(return_value=b"1-0")
        consumer = self._make_consumer(mock_client)
        with patch('queue_consumer.settings') as mock_settings:
            mock_settings.STATS_STREAM_KEY = "stats:events"

            await consumer.publish_cancelled_event("export_cancelled", 42)

        mock_client.xadd.assert_called_once()
        payload = mock_client.xadd.call_args.args[1]["payload"]
        event = _json.loads(payload)
        assert event["type"] == "export.cancelled"
        assert event["task_id"] == "export_cancelled"
        assert event["bot_user_id"] == 42
        assert event["status"] == "cancelled"


@pytest.mark.asyncio
@pytest.mark.parametrize("connected", [True, False])
async def test_queue_consumer_factory_only_returns_connected_consumer(connected):
    from queue_consumer import create_queue_consumer

    with patch.object(QueueConsumer, "connect", AsyncMock(return_value=connected)) as connect:
        if connected:
            assert isinstance(await create_queue_consumer(), QueueConsumer)
        else:
            with pytest.raises(RuntimeError, match="Failed to connect"):
                await create_queue_consumer()
        connect.assert_awaited_once()


@pytest.mark.asyncio
async def test_claim_script_rolls_back_if_staging_metadata_write_fails():
    import json

    consumer = QueueConsumer()
    consumer.redis_client = AsyncMock()
    payload = json.dumps({"task_id": "job", "user_id": 42, "chat_id": 100})
    consumer.redis_client.eval.return_value = [consumer.staging_name, payload]
    result = await consumer.get_job()
    assert result.task_id == "job"
    script = consumer.redis_client.eval.call_args.args[0]
    assert "Could not store staging metadata" in script
    assert "LMOVE" in script and "SREM" in script
    consumer.redis_client.sadd.assert_not_awaited()
    consumer.redis_client.set.assert_not_awaited()
    assert "Could not store staging metadata" in consumer.redis_client.eval.call_args.args[0]
    consumer.redis_client.lrem.assert_not_awaited()


@pytest.mark.asyncio
async def test_only_interactive_queues_are_inspected_for_lease_renewal():
    consumer = QueueConsumer()
    await consumer.renew_waiting_export_leases()

    consumer.redis_client = AsyncMock()
    await consumer.renew_waiting_export_leases(seconds=600)

    script, count, main, express, ttl = consumer.redis_client.eval.await_args.args
    assert (count, main, express, ttl) == (2, consumer.queue_name, consumer.express_queue_name, 600)
    assert "redis.call('GET', active) == job.task_id" in script
    assert "redis.call('EXPIRE', 'job_json:' .. job.task_id, ARGV[1])" in script

@pytest.mark.asyncio
async def test_conflicting_claim_is_reported_without_consuming_other_metadata(caplog):
    consumer = QueueConsumer()
    consumer.redis_client = AsyncMock()
    consumer.redis_client.eval.return_value = ["", "Conflicting staging metadata"]
    assert await consumer.get_job() is None
    assert "Quarantined queue payload" in caplog.text
    consumer.redis_client.set.assert_not_called()


async def test_claim_after_error_defers_until_recovery_has_scanned_every_lane():
    consumer = QueueConsumer()
    consumer.redis_client = AsyncMock()
    consumer.redis_client.eval.side_effect = [
        RuntimeError("reply lost"), RuntimeError("recovery offline"),
        0, 0, 0, [consumer.staging_name, '{"task_id":"ok","user_id":42,"chat_id":3}'],
    ]
    assert await consumer.get_job() is None
    assert await consumer.get_job() is None
    assert (await consumer.get_job()).task_id == "ok"
    assert [c.args[1] for c in consumer.redis_client.eval.await_args_list] == [8, 3, 3, 3, 3, 8]


@pytest.mark.parametrize("case", ["opposite", "metadata", "stream", "retry"])
async def test_failure_commit_checks_destinations_before_mutation(case):
    consumer = QueueConsumer()
    consumer.redis_client = AsyncMock()
    consumer.redis_client.get.return_value = "[]" if case == "metadata" else None
    consumer.redis_client.eval.return_value = 2 if case == "retry" else 0
    if case == "stream":
        consumer.redis_client.eval.side_effect = RuntimeError("wrong type")
    job = ExportRequest(task_id="failed", chat_id=900, user_id=42)
    assert await consumer.mark_job_failed(job.task_id, "err", job=job) is (case == "retry")
    if case == "metadata":
        consumer.redis_client.eval.assert_not_awaited()
    else:
        consumer.redis_client.eval.assert_awaited_once()


@pytest.mark.parametrize("chat", [900, "valid_channel", "secret:fixture"])
async def test_invalid_claim_event_keeps_safe_context_without_validation_input(chat):
    consumer = QueueConsumer()
    consumer.redis_client = AsyncMock()
    raw = json.dumps({
        "task_id": "bad_limit", "limit": "secret:fixture", "chat_id": chat,
        "user_id": 42, "subscription_id": 88, "source": "subscription", "topic_id": 5,
    })
    consumer.redis_client.eval.side_effect = [(consumer.staging_subscription_name, raw), 1]
    assert await consumer.get_job() is None
    args = consumer.redis_client.eval.await_args.args
    assert "secret:fixture" not in args[-3]
    event = json.loads(args[-3])
    assert event["subscription_id"] == 88 and event["source"] == "subscription"
    assert event["topic_id"] == 5 and event["bot_user_id"] == 42
    assert event.get("chat_id_raw") == (None if chat == "secret:fixture" else str(chat))


@pytest.mark.parametrize("bound", ["2026-03-02T04:29:59", "invalid-date"])
async def test_rejected_subscription_preserves_only_valid_window_in_both_outcomes(bound):
    queue = QueueConsumer()
    queue.redis_client = AsyncMock()
    raw = json.dumps({"task_id": "bad_window", "source": "subscription", "subscription_id": 11,
                      "user_id": 5, "to_date": bound})
    await queue._move_to_dlq(raw, "bad job", queue.staging_subscription_name)
    args = queue.redis_client.eval.await_args.args
    cancel, failure = (json.loads(item) for item in args[-4:-2])
    assert [cancel["type"], failure["type"]] == ["export.cancelled", "export.failed"]
    for event in (cancel, failure):
        assert event["subscription_id"] == 11
        if bound == "invalid-date":
            assert "to_date" not in event
        else:
            assert event["to_date"] == bound
            job = ExportRequest(task_id="valid", chat_id=100, user_id=5, to_date=bound)
            assert queue._delivery_event_context(job)["to_date"] == bound
