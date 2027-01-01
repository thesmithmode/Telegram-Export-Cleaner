import json
from datetime import datetime
from pathlib import Path
from uuid import uuid4

import pytest
from pyrogram import enums, types

from java_client import JavaBotClient
from json_converter import MessageConverter
from models import ErrorCode, ExportRequest, ExportResponse
from pyrogram_client import TelegramClient
from queue_consumer import QueueConsumer


def test_public_chat_validation():
    validate = TelegramClient._validate_public_export_chat
    assert validate({"type": "private", "username": "person"}, 123) == "PRIVATE_CHAT_FORBIDDEN"
    assert validate({"type": "channel", "username": None}, 123) == "PUBLIC_CHAT_REQUIRED"
    assert validate({"type": "channel", "username": "public_channel"}, 123) is None


@pytest.mark.asyncio
async def test_disconnected_client_reports_unknown(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    client = TelegramClient()
    assert await client.verify_and_get_info(123) == (False, None, "UNKNOWN")


@pytest.mark.parametrize("wire", [
    {"task_id": "export_test", "status": "completed", "message_count": 1,
     "exported_at": "2025-01-02T03:04:05", "messages": [
         {"id": 1, "type": "message", "date": "2025-01-02T03:04:05", "text": "Message 1"}]},
    {"task_id": "export_test", "status": "failed", "message_count": 1,
     "messages": [{"id": 1, "type": "message", "date": "2025-01-02T03:04:05", "text": "Message 1"}],
     "error": "Rate limited - FloodWait", "error_code": "RATE_LIMIT"},
    {"task_id": "export_test", "status": "failed", "message_count": 0, "messages": [],
     "error": "Chat not accessible", "error_code": "CHAT_NOT_ACCESSIBLE"},
    {"task_id": "export_test", "status": "failed", "message_count": 1,
     "messages": [{"id": 1, "type": "message", "date": "2025-01-02T03:04:05", "text": "Message 1"}],
     "error": "Export interrupted", "error_code": "TIMEOUT"},
])
def test_response_wire_roundtrip(wire):
    response = ExportResponse.model_validate_json(json.dumps(wire))
    actual = json.loads(response.model_dump_json(exclude_none=True))
    for key, expected in wire.items():
        if key == "messages":
            assert len(actual[key]) == len(expected)
            for actual_message, expected_message in zip(actual[key], expected):
                assert all(actual_message[field] == value for field, value in expected_message.items())
        else:
            assert actual[key] == expected


def test_error_code_wire_values():
    assert {code.name: code.value for code in ErrorCode} == {
        "CHAT_NOT_ACCESSIBLE": "CHAT_NOT_ACCESSIBLE", "CHAT_PRIVATE": "CHAT_PRIVATE",
        "CHAT_ADMIN_REQUIRED": "CHAT_ADMIN_REQUIRED", "INVALID_CHAT_ID": "INVALID_CHAT_ID",
        "EXPORT_ERROR": "EXPORT_ERROR", "NETWORK_ERROR": "NETWORK_ERROR",
        "TIMEOUT": "TIMEOUT", "RATE_LIMIT": "RATE_LIMIT",
    }


@pytest.mark.asyncio
async def test_real_messages_convert_to_streamed_export():
    user = types.User(id=456, first_name="John", last_name="Doe")
    message = types.Message(
        id=123, date=datetime(2025, 1, 2, 3, 4, 5), from_user=user,
        text="Hello world", entities=[types.MessageEntity(
            type=enums.MessageEntityType.BOLD, offset=0, length=5,
        )],
    )
    converted = MessageConverter.convert_message(message)
    client = JavaBotClient()
    path = None
    try:
        path = Path(await client._stream_to_temp_json([converted], 1))
        export = json.loads(path.read_text(encoding="utf-8"))
        assert export["message_count"] == 1
        result = export["messages"][0]
        assert result["id"] == 123
        assert result["date"] == "2025-01-02T03:04:05"
        assert result["from_user"] == "John Doe"
        assert result["from_id"] == {"peer_type": "user", "peer_id": 456}
        assert result["text"] == "Hello world"
        assert result["text_entities"] == [{"type": "bold", "text": "Hello"}]
    finally:
        if path is not None:
            path.unlink(missing_ok=True)
        await client._http_client.aclose()


@pytest.mark.asyncio
async def test_redis_queue_claim_and_completion():
    consumer = QueueConsumer()
    task_id = "integration_" + uuid4().hex
    consumer.redis_url = "redis://localhost:6379/14"
    consumer.queue_name = task_id
    consumer.express_queue_name = task_id + "_express"
    consumer.subscription_queue_name = task_id + "_subscription"
    consumer.staging_name = task_id + "_processing"
    consumer.staging_express_name = consumer.express_queue_name + "_processing"
    consumer.staging_subscription_name = consumer.subscription_queue_name + "_processing"
    request = ExportRequest(task_id=task_id, user_id=789, chat_id=-1001234567890, limit=100)
    async with consumer:
        try:
            redis = consumer.redis_client
            assert redis is not None and await redis.ping()
            assert await consumer.push_job(request)
            assert await consumer.get_job() == request
            assert await redis.llen(consumer.queue_name) == 0
            assert await redis.llen(consumer.staging_name) == 1
            assert await redis.sismember("staging:jobs", task_id)
            assert await consumer.mark_job_completed(task_id)
            assert await redis.exists("job:completed:" + task_id)
            assert not await redis.llen(consumer.staging_name)
            assert not await redis.sismember("staging:jobs", task_id)
            assert not await consumer.mark_job_completed(task_id)
        finally:
            if consumer.redis_client is not None:
                await consumer.redis_client.srem("staging:jobs", task_id)
                await consumer.redis_client.delete(
                    consumer.queue_name, consumer.express_queue_name, consumer.subscription_queue_name,
                    consumer.staging_name, consumer.staging_express_name, consumer.staging_subscription_name,
                    "staging:meta:" + task_id, "job:completed:" + task_id,
                )


@pytest.mark.asyncio
async def test_redis_rejects_invalid_job():
    consumer = QueueConsumer()
    name = "integration_" + uuid4().hex
    consumer.redis_url = "redis://localhost:6379/14"
    consumer.queue_name = name
    consumer.express_queue_name = name + "_express"
    consumer.subscription_queue_name = name + "_subscription"
    consumer.staging_name = name + "_processing"
    consumer.staging_express_name = consumer.express_queue_name + "_processing"
    consumer.staging_subscription_name = consumer.subscription_queue_name + "_processing"
    async with consumer:
        try:
            redis = consumer.redis_client
            assert redis is not None and await redis.ping()
            await redis.rpush(name, "not-json")
            assert await consumer.get_job() is None
            assert await redis.llen(name) == 0
            assert await redis.llen(consumer.staging_name) == 0
            dead = await redis.lrange(name + "_dead", 0, -1)
            assert len(dead) == 1
            assert json.loads(dead[0])["raw"] == "not-json"
        finally:
            if consumer.redis_client is not None:
                await consumer.redis_client.delete(name, name + "_dead", consumer.staging_name)
