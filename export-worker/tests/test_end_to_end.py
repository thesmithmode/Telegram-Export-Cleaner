
import asyncio
import pytest
from unittest.mock import AsyncMock, Mock, patch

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
        cancellation_published = asyncio.Event()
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

        async def mark_completed(*args, **kwargs):
            assert count_stopped.is_set(), "terminal marker published before count request stopped"
            terminal_order.append("stopped")

        async def publish_cancelled(*args, **kwargs):
            assert terminal_order == ["stopped"]
            terminal_order.append("cancelled")
            cancellation_published.set()

        worker.telegram_client.get_messages_count = stalled_count
        worker.queue_consumer.mark_job_completed.side_effect = mark_completed
        worker.queue_consumer.publish_cancelled_event.side_effect = publish_cancelled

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
        await asyncio.wait_for(cancellation_published.wait(), timeout=1)

        assert count_stopped.is_set()
        assert terminal_order == ["stopped", "cancelled"]
        assert redis.values["active_export:42"] == "export_new"
        assert "cancel_export:export_old" not in redis.values
        worker.queue_consumer.publish_cancelled_event.assert_awaited_once_with("export_old", 42)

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
