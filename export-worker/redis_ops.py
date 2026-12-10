"""Generic safe-fail wrappers вокруг redis.asyncio.Redis + ключевые константы."""
import logging
from typing import Optional

import redis.asyncio as aioredis


class RedisKeys:
    """Префиксы и ключи Redis. Один источник правды для именования —
    избегаем drift между прод-кодом, тестами и админ-скриптами."""

    ACTIVE_EXPORT_PREFIX = "active_export:"
    ACTIVE_PROCESSING_JOB = "active_processing_job"
    HEARTBEAT_PREFIX = "worker:heartbeat:"
    CANONICAL_PREFIX = "canonical:"

    @staticmethod
    def active_export(user_id: int) -> str:
        return f"{RedisKeys.ACTIVE_EXPORT_PREFIX}{user_id}"

    @staticmethod
    def heartbeat(task_id: str) -> str:
        return f"{RedisKeys.HEARTBEAT_PREFIX}{task_id}"

    @staticmethod
    def canonical(input_id) -> str:
        return f"{RedisKeys.CANONICAL_PREFIX}{input_id}"

    @staticmethod
    def canonical_type(canonical_id) -> str:
        return f"{RedisKeys.CANONICAL_PREFIX}{canonical_id}:type"


class RedisOps:
    """Обёртка для best-effort Redis-операций.

    Если client отсутствует (None) — no-op. Все исключения подавляются и
    логируются на указанном уровне ('warning' или 'debug'). Domain-методы в
    ExportWorker используют RedisOps чтобы избавиться от boilerplate
    try/except + 'if self.redis:'.
    """

    def __init__(self, client: Optional[aioredis.Redis], logger: logging.Logger):
        self._client = client
        self._log = logger

    async def safe_set(
        self,
        key: str,
        value: str,
        ex: Optional[int] = None,
        on_error_level: str = "warning",
    ) -> None:
        """SET key value [EX seconds]. Ошибки → log на указанном уровне."""
        if self._client is None:
            return
        try:
            await self._client.set(key, value, ex=ex)
        except Exception as e:
            getattr(self._log, on_error_level)(f"redis set failed (key={key}): {e}")

    async def safe_set_if_absent_or_same(
        self,
        key: str,
        value: str,
        ex: Optional[int] = None,
        blocked_by_key: Optional[str] = None,
        on_error_level: str = "warning",
    ) -> bool:
        """Set a task marker unless another task owns it or a blocker key exists."""
        if self._client is None:
            return False
        script = (
            "if #KEYS > 1 and redis.call('EXISTS', KEYS[2]) == 1 then return 0 end; "
            "local current = redis.call('GET', KEYS[1]); "
            "if current and current ~= ARGV[1] then return 0 end; "
            "redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2]); return 1"
        )
        try:
            if blocked_by_key:
                result = await self._client.eval(
                    script, 2, key, blocked_by_key, value, str(ex or 3600)
                )
            else:
                result = await self._client.eval(script, 1, key, value, str(ex or 3600))
            return bool(result)
        except Exception as e:
            getattr(self._log, on_error_level)(f"redis conditional set failed (key={key}): {e}")
            return False

    async def safe_delete_if_value(
        self,
        key: str,
        expected_value: str,
        on_error_level: str = "warning",
    ) -> bool:
        """Delete a task marker only when the expected task still owns it."""
        if self._client is None:
            return False
        script = (
            "if redis.call('GET', KEYS[1]) == ARGV[1] "
            "then return redis.call('DEL', KEYS[1]) else return 0 end"
        )
        try:
            result = await self._client.eval(script, 1, key, expected_value)
            return bool(result)
        except Exception as e:
            getattr(self._log, on_error_level)(f"redis compare-delete failed (key={key}): {e}")
            return False

    async def safe_expire_if_value(self, key: str, expected_value: str, seconds: int) -> None:
        """Renew a lease without recreating it or touching a new owner."""
        if self._client is None:
            return
        script = (
            "if redis.call('GET', KEYS[1]) == ARGV[1] "
            "then return redis.call('EXPIRE', KEYS[1], ARGV[2]) else return 0 end"
        )
        try:
            await self._client.eval(script, 1, key, expected_value, seconds)
        except Exception as e:
            self._log.debug("redis compare-expire failed (key=%s): %s", key, e)

    async def safe_expire(
        self,
        key: str,
        seconds: int,
        on_error_level: str = "debug",
    ) -> None:
        if self._client is None:
            return
        try:
            await self._client.expire(key, seconds)
        except Exception as e:
            getattr(self._log, on_error_level)(f"redis expire failed (key={key}): {e}")

    async def safe_delete(
        self,
        key: str,
        on_error_level: str = "warning",
    ) -> None:
        """DEL key. Ошибки → log на указанном уровне."""
        if self._client is None:
            return
        try:
            await self._client.delete(key)
        except Exception as e:
            getattr(self._log, on_error_level)(f"redis delete failed (key={key}): {e}")
