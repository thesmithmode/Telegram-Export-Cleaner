
import json
import pytest
from unittest.mock import AsyncMock, patch

from queue_consumer import QueueConsumer


def _make_job_json(task_id: str, source: str = "bot") -> str:
    return json.dumps({
        "task_id": task_id,
        "user_id": 111111,
        "chat_id": -1001234567890,
        "limit": 0,
        "offset_id": 0,
        "source": source,
    })


def _make_consumer() -> QueueConsumer:
    """Создаёт QueueConsumer с замоканными settings."""
    with patch("queue_consumer.settings") as mock_settings:
        mock_settings.REDIS_HOST = "redis"
        mock_settings.REDIS_PORT = 6379
        mock_settings.REDIS_DB = 0
        mock_settings.REDIS_PASSWORD = None
        mock_settings.REDIS_QUEUE_NAME = "telegram_export"
        mock_settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX = "_subscription"
        return QueueConsumer()


class TestQueuePriority:

    @pytest.mark.asyncio
    @pytest.mark.parametrize("lane", ["express", "main", "subscription", None])
    async def test_claim_passes_priority_order_and_uses_returned_staging(self, lane):
        consumer = _make_consumer()
        stages = {"express": consumer.staging_express_name, "main": consumer.staging_name,
                  "subscription": consumer.staging_subscription_name}
        payload = _make_job_json("job_001")
        consumer.redis_client = AsyncMock()
        consumer.redis_client.eval.return_value = [stages[lane], payload] if lane else None
        job = await consumer.get_job()
        consumer.redis_client.eval.assert_awaited_once()
        assert consumer.redis_client.eval.call_args.args[1:] == (
            8, consumer.express_queue_name, consumer.staging_express_name,
            consumer.queue_name, consumer.staging_name,
            consumer.subscription_queue_name, consumer.staging_subscription_name,
            "staging:jobs", f"{consumer.queue_name}_dead", 1000, 30 * 24 * 60 * 60,
        )
        claim_script = consumer.redis_client.eval.call_args.args[0]
        assert "#KEYS - 2" in claim_script
        if lane:
            assert job.task_id == "job_001"
            assert "SADD" in claim_script and "staging:meta:" in claim_script
            consumer.redis_client.set.assert_not_awaited()
        else:
            assert job is None

    @pytest.mark.asyncio
    async def test_subscription_receives_a_turn_after_eight_interactive_claims(self):
        consumer = _make_consumer()
        consumer.redis_client = AsyncMock()
        consumer.redis_client.eval.side_effect = [
            [consumer.staging_name, _make_job_json(f"manual_{index:03d}")]
            for index in range(8)
        ] + [[consumer.staging_subscription_name, _make_job_json("sub_001", source="subscription")]]
        for _ in range(8):
            await consumer.get_job()
        result = await consumer.get_job()
        assert result.task_id == "sub_001"
        assert consumer.redis_client.eval.await_args.args[2] == consumer.subscription_queue_name
        assert consumer._interactive_claims == 0

    def test_consumer_has_subscription_queue_name(self):
        """QueueConsumer должен хранить имя subscription-очереди как атрибут."""
        consumer = _make_consumer()
        assert hasattr(consumer, "subscription_queue_name")
        assert consumer.subscription_queue_name == "telegram_export_subscription"

    def test_consumer_has_staging_subscription_name(self):
        """QueueConsumer должен хранить имя staging-очереди для subscription."""
        consumer = _make_consumer()
        assert hasattr(consumer, "staging_subscription_name")
        assert consumer.staging_subscription_name == "telegram_export_subscription_processing"

    @pytest.mark.asyncio
    async def test_pending_positions_exclude_background_subscription_jobs(self):
        """Позиции для бота включают только express/main, а не скрытые подписки."""
        consumer = _make_consumer()
        consumer.redis_client = AsyncMock()

        queues = {
            consumer.express_queue_name: [_make_job_json("express_task_001")],
            consumer.queue_name: [_make_job_json("main_task_001")],
            consumer.subscription_queue_name: [
                _make_job_json("subscription_task_001", source="subscription")
            ],
        }
        consumer.redis_client.llen = AsyncMock(
            side_effect=lambda queue_name: len(queues[queue_name])
        )
        consumer.redis_client.lrange = AsyncMock(
            side_effect=lambda queue_name, start, end: queues[queue_name][start:end + 1]
        )

        result = await consumer.get_pending_jobs()

        assert result["total_count"] == 2
        assert [job.task_id for job in result["jobs"]] == [
            "express_task_001",
            "main_task_001",
        ]
