import logging
import pytest
from unittest.mock import AsyncMock, MagicMock

from redis_ops import RedisOps


@pytest.mark.asyncio
async def test_safe_set_calls_client_set_with_ex():
    client = AsyncMock()
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    await ops.safe_set("key1", "val1", ex=300)

    client.set.assert_awaited_once_with("key1", "val1", ex=300)
    logger.warning.assert_not_called()


@pytest.mark.asyncio
async def test_safe_set_calls_client_set_without_ex():
    client = AsyncMock()
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    await ops.safe_set("k", "v")

    client.set.assert_awaited_once_with("k", "v", ex=None)


@pytest.mark.asyncio
async def test_safe_set_noop_when_client_is_none():
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(None, logger)

    # should not raise
    await ops.safe_set("k", "v", ex=10)

    logger.warning.assert_not_called()
    logger.debug.assert_not_called()


@pytest.mark.asyncio
async def test_safe_set_swallows_exception_with_warning():
    client = AsyncMock()
    client.set.side_effect = RuntimeError("redis down")
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    await ops.safe_set("k", "v")

    logger.warning.assert_called_once()
    assert "k" in logger.warning.call_args[0][0]
    assert "redis down" in logger.warning.call_args[0][0]


@pytest.mark.asyncio
async def test_safe_set_swallows_exception_with_debug_level():
    client = AsyncMock()
    client.set.side_effect = RuntimeError("oops")
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    await ops.safe_set("k", "v", on_error_level="debug")

    logger.debug.assert_called_once()
    logger.warning.assert_not_called()


@pytest.mark.asyncio
async def test_safe_delete_calls_client_delete():
    client = AsyncMock()
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    await ops.safe_delete("key_to_delete")

    client.delete.assert_awaited_once_with("key_to_delete")
    logger.warning.assert_not_called()


@pytest.mark.asyncio
async def test_safe_delete_noop_when_client_is_none():
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(None, logger)

    await ops.safe_delete("k")

    logger.warning.assert_not_called()


@pytest.mark.asyncio
async def test_safe_delete_swallows_exception_warning():
    client = AsyncMock()
    client.delete.side_effect = ConnectionError("network fail")
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    await ops.safe_delete("missing")

    logger.warning.assert_called_once()
    assert "missing" in logger.warning.call_args[0][0]


@pytest.mark.asyncio
async def test_safe_delete_swallows_exception_debug_level():
    client = AsyncMock()
    client.delete.side_effect = RuntimeError("x")
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    await ops.safe_delete("k", on_error_level="debug")

    logger.debug.assert_called_once()
    logger.warning.assert_not_called()


@pytest.mark.asyncio
async def test_safe_set_if_absent_or_same_uses_atomic_script():
    client = AsyncMock()
    client.eval.return_value = 1
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    result = await ops.safe_set_if_absent_or_same("active_export:1", "task_new", ex=3600)

    assert result is True
    args = client.eval.await_args.args
    assert "current ~= ARGV[1]" in args[0]
    assert args[1:] == (1, "active_export:1", "task_new", "3600")


@pytest.mark.asyncio
async def test_safe_set_if_absent_or_same_respects_cancel_blocker():
    client = AsyncMock()
    client.eval.return_value = 0
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    result = await ops.safe_set_if_absent_or_same(
        "active_export:1", "task_old", ex=3600,
        blocked_by_key="cancel_export:task_old",
    )

    assert result is False
    args = client.eval.await_args.args
    assert "EXISTS', KEYS[2]" in args[0]
    assert args[1:] == (2, "active_export:1", "cancel_export:task_old", "task_old", "3600")


@pytest.mark.asyncio
async def test_safe_delete_if_value_uses_atomic_compare_delete():
    client = AsyncMock()
    client.eval.return_value = 0
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    result = await ops.safe_delete_if_value("active_export:1", "task_old")

    assert result is False
    args = client.eval.await_args.args
    assert "GET', KEYS[1]) == ARGV[1]" in args[0]
    assert args[1:] == (1, "active_export:1", "task_old")


@pytest.mark.asyncio
async def test_safe_expire_calls_client_expire():
    client = AsyncMock()
    logger = MagicMock(spec=logging.Logger)
    ops = RedisOps(client, logger)

    await ops.safe_expire("queue_msg:task", 86400)

    client.expire.assert_awaited_once_with("queue_msg:task", 86400)


@pytest.mark.asyncio
async def test_compare_expire_is_noop_without_redis_and_nonfatal_during_outage():
    logger = MagicMock(spec=logging.Logger)
    await RedisOps(None, logger).safe_expire_if_value("active_export:1", "task", 3600)
    logger.debug.assert_not_called()

    client = AsyncMock()
    client.eval.side_effect = TimeoutError("test outage")
    await RedisOps(client, logger).safe_expire_if_value("active_export:1", "task", 3600)

    script, keys, key, task, ttl = client.eval.await_args.args
    assert (keys, key, task, ttl) == (1, "active_export:1", "task", 3600)
    assert "GET" in script and "EXPIRE" in script
    logger.debug.assert_called_once()
