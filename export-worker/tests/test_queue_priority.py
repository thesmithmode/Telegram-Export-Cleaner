
import json

import pytest

from queue_consumer import QueueConsumer
from .redis_fixture import redis_client



def _make_job_json(task_id: str, source: str = "bot") -> str:
    return json.dumps({
        "task_id": task_id,
        "user_id": 111111,
        "chat_id": -1001234567890,
        "limit": 0,
        "offset_id": 0,
        "source": source,
    })


class TestQueuePriority:

    @pytest.mark.asyncio
    @pytest.mark.parametrize("lane", ["express", "main", "subscription", None])
    async def test_claim_passes_priority_order_and_uses_returned_staging(self, lane, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        queues = {"express": consumer.express_queue_name, "main": consumer.queue_name,
                  "subscription": consumer.subscription_queue_name}
        stages = {"express": consumer.staging_express_name, "main": consumer.staging_name,
                  "subscription": consumer.staging_subscription_name}
        if lane:
            selected = ["express", "main", "subscription"].index(lane)
            for name in list(queues)[selected:]:
                await redis_client.rpush(queues[name], _make_job_json(f"job_{name}"))
        redis_client.commands.clear()
        job = await consumer.get_job()
        assert redis_client.only_command("EVAL")[1:] == (
            8, consumer.express_queue_name, consumer.staging_express_name,
            consumer.queue_name, consumer.staging_name,
            consumer.subscription_queue_name, consumer.staging_subscription_name,
            "staging:jobs", f"{consumer.queue_name}_dead", 1000, 30 * 24 * 60 * 60,
        )
        claim_script = redis_client.only_command("EVAL")[0]
        assert "#KEYS - 2" in claim_script
        if lane:
            assert "SADD" in claim_script and "staging:meta:" in claim_script
            payload = _make_job_json(f"job_{lane}")
            assert job.task_id == f"job_{lane}"
            assert await redis_client.lrange(stages[lane], 0, -1) == [payload]
            assert await redis_client.sismember("staging:jobs", job.task_id)
            meta = json.loads(await redis_client.get(f"staging:meta:{job.task_id}"))
            assert meta == {"queue": stages[lane], "payload": payload}
            assert await redis_client.llen(queues[lane]) == 0
            for name in list(queues)[selected + 1:]:
                assert await redis_client.llen(queues[name]) == 1
        else:
            assert job is None

    @pytest.mark.asyncio
    async def test_subscription_receives_a_turn_after_eight_interactive_claims(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        for index in range(9):
            await redis_client.rpush(consumer.queue_name, _make_job_json(f"manual_{index:03d}"))
        await redis_client.rpush(consumer.subscription_queue_name,
                                 _make_job_json("sub_001", source="subscription"))
        for index in range(8):
            assert (await consumer.get_job()).task_id == f"manual_{index:03d}"
        redis_client.commands.clear()
        result = await consumer.get_job()
        assert redis_client.only_command("EVAL")[2] == consumer.subscription_queue_name
        assert result.task_id == "sub_001"
        assert await redis_client.llen(consumer.queue_name) == 1
        assert await redis_client.llen(consumer.staging_subscription_name) == 1
        assert consumer._interactive_claims == 0

    def test_consumer_has_subscription_queue_name(self):
        """QueueConsumer должен хранить имя subscription-очереди как атрибут."""
        consumer = QueueConsumer()
        assert hasattr(consumer, "subscription_queue_name")
        assert consumer.subscription_queue_name == "telegram_export_subscription"

    def test_consumer_has_staging_subscription_name(self):
        """QueueConsumer должен хранить имя staging-очереди для subscription."""
        consumer = QueueConsumer()
        assert hasattr(consumer, "staging_subscription_name")
        assert consumer.staging_subscription_name == "telegram_export_subscription_processing"

    @pytest.mark.asyncio
    async def test_pending_positions_exclude_background_subscription_jobs(self, redis_client):
        consumer = QueueConsumer()
        consumer.redis_client = redis_client
        await redis_client.rpush(consumer.express_queue_name, _make_job_json("express_task_001"))
        await redis_client.rpush(consumer.queue_name, _make_job_json("main_task_001"))
        await redis_client.rpush(consumer.subscription_queue_name,
                                 _make_job_json("subscription_task_001", source="subscription"))

        result = await consumer.get_pending_jobs()

        assert result["total_count"] == 2
        assert [job.task_id for job in result["jobs"]] == [
            "express_task_001",
            "main_task_001",
        ]
        assert await redis_client.llen(consumer.subscription_queue_name) == 1
