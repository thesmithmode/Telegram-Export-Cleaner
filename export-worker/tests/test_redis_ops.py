import logging
import pytest


from redis_ops import RedisOps
from .redis_fixture import redis_client


logger = logging.getLogger(__name__)


@pytest.fixture
def logs(caplog):
    caplog.set_level(logging.DEBUG, logger=logger.name)
    return lambda: [record for record in caplog.records if record.name == logger.name]


async def disconnect(client):
    await client.aclose()
    client.socket_path.unlink()
    client.commands.clear()
    return client


@pytest.mark.asyncio
async def test_safe_set_calls_client_set_with_ex(redis_client, logs):
    redis_client.commands.clear()
    await RedisOps(redis_client, logger).safe_set("key1", "val1", ex=300)
    assert redis_client.only_command("SET") == ("key1", "val1", "EX", 300)
    assert await redis_client.get("key1") == "val1"
    assert 0 < await redis_client.ttl("key1") <= 300
    assert not [r for r in logs() if r.levelno >= logging.WARNING]


@pytest.mark.asyncio
async def test_safe_set_calls_client_set_without_ex(redis_client):
    redis_client.commands.clear()
    await RedisOps(redis_client, logger).safe_set("k", "v")
    assert redis_client.only_command("SET") == ("k", "v")
    assert await redis_client.get("k") == "v"
    assert await redis_client.ttl("k") == -1


@pytest.mark.asyncio
async def test_safe_set_noop_when_client_is_none(logs):
    ops = RedisOps(None, logger)

    # should not raise
    await ops.safe_set("k", "v", ex=10)

    assert not [r for r in logs() if r.levelno >= logging.WARNING]
    assert not [r for r in logs() if r.levelno == logging.DEBUG]


@pytest.mark.asyncio
async def test_safe_set_swallows_exception_with_warning(redis_client, logs):
    client = await disconnect(redis_client)
    ops = RedisOps(client, logger)

    await ops.safe_set("k", "v")

    [record] = [r for r in logs() if r.levelno == logging.WARNING]
    assert "redis.sock" in record.getMessage()
    assert "k" in record.getMessage()


@pytest.mark.asyncio
async def test_safe_set_swallows_exception_with_debug_level(redis_client, logs):
    client = await disconnect(redis_client)
    ops = RedisOps(client, logger)

    await ops.safe_set("k", "v", on_error_level="debug")

    [record] = [r for r in logs() if r.levelno == logging.DEBUG]
    assert "redis.sock" in record.getMessage()
    assert not [r for r in logs() if r.levelno >= logging.WARNING]


@pytest.mark.asyncio
async def test_safe_delete_calls_client_delete(redis_client, logs):
    await redis_client.set("key_to_delete", "value")
    redis_client.commands.clear()
    await RedisOps(redis_client, logger).safe_delete("key_to_delete")
    assert redis_client.only_command("DEL") == ("key_to_delete",)
    assert await redis_client.get("key_to_delete") is None
    assert not [r for r in logs() if r.levelno >= logging.WARNING]


@pytest.mark.asyncio
async def test_safe_delete_noop_when_client_is_none(logs):
    ops = RedisOps(None, logger)

    await ops.safe_delete("k")

    assert not [r for r in logs() if r.levelno >= logging.WARNING]


@pytest.mark.asyncio
async def test_safe_delete_swallows_exception_warning(redis_client, logs):
    client = await disconnect(redis_client)
    ops = RedisOps(client, logger)

    await ops.safe_delete("missing")

    [record] = [r for r in logs() if r.levelno == logging.WARNING]
    assert "redis.sock" in record.getMessage()
    assert "missing" in record.getMessage()


@pytest.mark.asyncio
async def test_safe_delete_swallows_exception_debug_level(redis_client, logs):
    client = await disconnect(redis_client)
    ops = RedisOps(client, logger)

    await ops.safe_delete("k", on_error_level="debug")

    [record] = [r for r in logs() if r.levelno == logging.DEBUG]
    assert "redis.sock" in record.getMessage()
    assert not [r for r in logs() if r.levelno >= logging.WARNING]


@pytest.mark.asyncio
async def test_safe_set_if_absent_or_same_uses_atomic_script(redis_client):
    ops = RedisOps(redis_client, logger)
    redis_client.commands.clear()
    result = await ops.safe_set_if_absent_or_same("active_export:1", "task_new", ex=3600)
    assert result is True
    args = redis_client.only_command("EVAL")
    assert "current ~= ARGV[1]" in args[0]
    assert args[1:] == (1, "active_export:1", "task_new", "3600")
    assert await redis_client.get("active_export:1") == "task_new"
    assert 0 < await redis_client.ttl("active_export:1") <= 3600
    assert not await ops.safe_set_if_absent_or_same("active_export:1", "other", ex=3600)
    assert await redis_client.get("active_export:1") == "task_new"
    assert await ops.safe_set_if_absent_or_same("active_export:1", "task_new", ex=3600)


@pytest.mark.asyncio
async def test_safe_set_if_absent_or_same_respects_cancel_blocker(redis_client):
    await redis_client.set("cancel_export:task_old", "1")
    redis_client.commands.clear()
    result = await RedisOps(redis_client, logger).safe_set_if_absent_or_same(
        "active_export:1", "task_old", ex=3600, blocked_by_key="cancel_export:task_old",
    )
    assert result is False
    args = redis_client.only_command("EVAL")
    assert "EXISTS', KEYS[2]" in args[0]
    assert args[1:] == (2, "active_export:1", "cancel_export:task_old", "task_old", "3600")
    assert await redis_client.get("active_export:1") is None


@pytest.mark.asyncio
async def test_safe_delete_if_value_uses_atomic_compare_delete(redis_client):
    ops = RedisOps(redis_client, logger)
    await redis_client.set("active_export:1", "task_new")
    redis_client.commands.clear()
    result = await ops.safe_delete_if_value("active_export:1", "task_old")
    assert result is False
    args = redis_client.only_command("EVAL")
    assert "GET', KEYS[1]) == ARGV[1]" in args[0]
    assert args[1:] == (1, "active_export:1", "task_old")
    assert await redis_client.get("active_export:1") == "task_new"
    assert await ops.safe_delete_if_value("active_export:1", "task_new")
    assert await redis_client.get("active_export:1") is None


@pytest.mark.asyncio
async def test_safe_expire_calls_client_expire(redis_client):
    await redis_client.set("queue_msg:task", "value")
    redis_client.commands.clear()
    await RedisOps(redis_client, logger).safe_expire("queue_msg:task", 86400)
    assert redis_client.only_command("EXPIRE") == ("queue_msg:task", 86400)
    assert 0 < await redis_client.ttl("queue_msg:task") <= 86400


@pytest.mark.asyncio
async def test_compare_expire_is_noop_without_redis_and_nonfatal_during_outage(redis_client, logs):
    await RedisOps(None, logger).safe_expire_if_value("active_export:1", "task", 3600)
    assert not [r for r in logs() if r.levelno == logging.DEBUG]

    client = await disconnect(redis_client)
    await RedisOps(client, logger).safe_expire_if_value("active_export:1", "task", 3600)

    script, keys, key, task, ttl = client.only_command("EVAL")
    assert (keys, key, task, ttl) == (1, "active_export:1", "task", 3600)
    assert "GET" in script and "EXPIRE" in script
    [record] = [r for r in logs() if r.levelno == logging.DEBUG]
    assert "redis.sock" in record.getMessage()
