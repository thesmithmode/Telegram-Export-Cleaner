"""Account selection for the single MTProto reader. No credentials enter Redis."""
import asyncio
import base64
import logging
import struct
import time

from pyrogram.storage import Storage
from pyrogram.errors import FloodWait

from config import settings
from pyrogram_client import (
    InvalidTelegramSession, TelegramClient, _FLOOD_WAIT_ERRORS, _flood_seconds,
)

logger = logging.getLogger(__name__)

# Redis TIME is shared with the admission gate. Publish both the account deadline
# and the earliest possible recovery in one transaction, including on restart.
_STATUS = """
local t = redis.call('TIME')
local now = tonumber(t[1])*1000 + math.floor(tonumber(t[2])/1000)
local function deadline(i, minimum)
    local old = tonumber(redis.call('GET',KEYS[i]) or '0')
    local until_ms = math.max(old, minimum)
    if until_ms > now and until_ms > old then
        redis.call('SET',KEYS[i],until_ms,'PXAT',until_ms)
    end
    return math.max(0,until_ms-now)
end
local legacy = tonumber(redis.call('GET',KEYS[3]) or '0')
local a = deadline(1,math.max(legacy,now+tonumber(ARGV[1])))
-- A local connection backoff must never overwrite Telegram's own deadline.
local b = math.max(deadline(2,now+tonumber(ARGV[2])),tonumber(ARGV[4]))
local available = ARGV[3]=='1'
local wait = available and math.min(a,b) or a
local mode = wait>0 and 'maintenance' or (a>0 and 'fallback' or 'primary')
if wait>0 then
    redis.call('SET',KEYS[4],now+wait,'PX',wait)
else
    redis.call('DEL',KEYS[4])
end
local previous = redis.call('GET',KEYS[5])
if previous~=mode then redis.call('SET',KEYS[5],mode) end
return {a,b,wait,mode,(previous or 'primary')~=mode and 1 or 0}
"""
_KEYS = ('tg:account:primary:flood_until', 'tg:account:fallback:flood_until',
         'tg:flood_until', 'tg:maintenance_until', 'tg:account:mode')


def fallback_configured():
    session = settings.TELEGRAM_FALLBACK_SESSION_STRING
    if not (session and settings.TELEGRAM_FALLBACK_API_ID and settings.TELEGRAM_FALLBACK_API_HASH):
        return False
    try:
        def unpack(value):
            raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
            return struct.unpack(Storage.SESSION_STRING_FORMAT, raw)
        primary = unpack(settings.TELEGRAM_SESSION_STRING or "")
        reserve = unpack(session)
        if (reserve[1] != int(settings.TELEGRAM_FALLBACK_API_ID) or reserve[2]
                or not reserve[4] or reserve[5] or primary[4] == reserve[4]
                or primary[3] == reserve[3]):
            raise ValueError
        return True
    except (ValueError, struct.error):
        logger.error("Ignoring invalid or non-independent fallback session")
        return False


class AccountRouter:
    def __init__(self, redis, alert):
        self.redis = redis
        self.alert = alert
        self.clients = [None, None]
        self.enabled = fallback_configured()
        self.local = [0.0, 0.0]
        self.lock = asyncio.Lock()
        self.connect_lock = asyncio.Lock()
        self.alerts = set()
        self.retry_at = 0.0
        self.retry_delay = 5
        self.reconnecting = None

    async def status(self):
        async with self.lock:
            now = time.monotonic()
            remaining = [max(0, round((end - now) * 1000)) for end in self.local]
            a, b, wait, mode, changed = await self.redis.eval(
                _STATUS, len(_KEYS), *_KEYS, *remaining, int(self.enabled),
                max(0, round((self.retry_at - now) * 1000)))
            if changed:
                mode = mode.decode() if isinstance(mode, bytes) else mode
                task = asyncio.create_task(self.alert(mode, a, b))
                self.alerts.add(task)
                task.add_done_callback(self.alerts.discard)
            return a, b, wait

    async def check(self, index):
        # Fail closed on Redis errors. No sleeping inside a Pyrogram iterator.
        remaining = await self.redis.pttl(_KEYS[index])
        if remaining > 0 or self.local[index] > time.monotonic():
            raise FloodWait(value=max(1, (remaining + 999) // 1000))

    async def pause(self, index, seconds):
        self.local[index] = max(self.local[index], time.monotonic() + seconds + 1)
        await self.status()

    async def prepare(self):
        async with self.connect_lock:
            await self._connect_available()

    async def _connect_available(self, *, reserve_only=False):
        # Do not even start an MTProto connection during a persisted wait.
        a, b, _ = await self.status()
        for index, delay in enumerate((a, b)):
            if reserve_only and not index:
                continue
            if delay or self.clients[index] or (index and not self.enabled):
                continue
            client = None
            try:
                client = TelegramClient(fallback=bool(index))
                client.redis_client = self.redis
                client.router = self
                client._install_global_floodwait_guard()
                async with asyncio.timeout(25):
                    if not await client.connect():
                        raise RuntimeError("Telegram connection unavailable")
                self.clients[index] = client
                if index:
                    self.retry_at = 0.0
                    self.retry_delay = 5
            except BaseException as exc:
                if client is not None and client.client.is_connected:
                    try:
                        if client.client.is_initialized:
                            await client.client.stop()
                        else:
                            await client.client.disconnect()
                    except Exception as cleanup:
                        logger.warning("Partial client cleanup failed (%s)", type(cleanup).__name__)
                if isinstance(exc, _FLOOD_WAIT_ERRORS):
                    if not (await self.status())[index]:
                        await self.pause(index, _flood_seconds(exc))
                    if index:
                        self.retry_at = self.local[1]
                elif not index or not isinstance(exc, Exception):
                    raise
                else:
                    logger.warning("Reserve unavailable (%s)", type(exc).__name__)
                    if isinstance(exc, InvalidTelegramSession):
                        self.enabled = False
                        self.retry_at = 0.0
                    else:
                        self.retry_at = time.monotonic() + self.retry_delay
                        self.retry_delay = min(60, 2 * self.retry_delay)
                    await self.status()

    def rewarm(self):
        # Called by the queue loop. Never block healthy primary reads on a reconnect.
        if (self.enabled and self.retry_at and self.retry_at <= time.monotonic()
                and (self.reconnecting is None or self.reconnecting.done())):
            self.reconnecting = asyncio.create_task(self._rewarm())

    async def _rewarm(self):
        try:
            async with self.connect_lock:
                if self.clients[1] is None and self.enabled:
                    await self._connect_available(reserve_only=True)
        except Exception as exc:
            logger.warning("Reserve reconnect deferred (%s)", type(exc).__name__)

    async def select(self):
        while True:
            a, _, wait = await self.status()
            if wait:
                return None, wait
            client = self.clients[1 if a else 0]
            if client is not None:
                return client, 0
            await self.prepare()

    async def close(self):
        if self.reconnecting is not None:
            self.reconnecting.cancel()
            await asyncio.gather(self.reconnecting, return_exceptions=True)
        for client in self.clients:
            if client:
                await client.disconnect()
        if self.alerts:
            await asyncio.gather(*tuple(self.alerts), return_exceptions=True)
