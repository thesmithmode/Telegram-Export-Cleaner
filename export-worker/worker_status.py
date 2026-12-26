"""Read-only view of the export accounts for the owner dashboard."""

import asyncio
import json
import logging
import math
import time

from account_router import ACCOUNT_STATUS_KEYS

logger = logging.getLogger(__name__)


def _connected(reader):
    return reader is not None and reader.client.is_connected


async def publish_worker_status(redis, router, telegram_client, session_invalid):
    """Never invoke the router's mutating status script or wait for a reconnect."""
    if redis is None or (not session_invalid and router is None and telegram_client is None):
        return
    try:
        async with asyncio.timeout(1):
            primary, fallback, legacy, maintenance = await redis.mget(*ACCOUNT_STATUS_KEYS)
            now, mono = time.time(), time.monotonic()
            clients = router.clients if router else (telegram_client, None)
            local = router.local if router else (0.0, 0.0)
            paused = int(maintenance or 0) > now * 1000
            primary_wait = math.ceil(max(0, local[0] - mono,
                                         max(int(primary or 0), int(legacy or 0)) / 1000 - now))
            fallback_wait = math.ceil(max(0, local[1] - mono, int(fallback or 0) / 1000 - now))
            if session_invalid:
                main = "invalid"
                primary_wait = 0
            elif primary_wait:
                main = "waiting"
            else:
                main = "active" if _connected(clients[0]) and not paused else "offline"

            if not router or not router.enabled:
                reserve = "invalid" if router and router.fallback_invalid else "disabled"
                fallback_wait = 0
            elif fallback_wait:
                reserve = "waiting"
            elif not _connected(clients[1]):
                reserve = "reconnecting"
                fallback_wait = math.ceil(max(0, router.retry_at - mono))
            else:
                reserve = "active" if main == "waiting" and not paused else "ready"

            # An explicit allowlist. Session objects, usernames and error messages never leave the worker.
            snapshot = dict(generatedAt=int(now), primary=main, fallback=reserve, maintenance=paused,
                            primaryWait=primary_wait, fallbackWait=fallback_wait)
            await redis.set("worker:status:snapshot", json.dumps(snapshot), ex=35)
    except Exception as exc:
        # A missing heartbeat expires. Do not stop updating the local liveness file if Redis stalls.
        logger.debug("Worker status unavailable (%s)", type(exc).__name__)
