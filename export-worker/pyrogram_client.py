
import asyncio
from contextvars import ContextVar
from contextlib import contextmanager
import hashlib
import hmac
import logging
import os
import sqlite3
import time
from concurrent.futures import ThreadPoolExecutor
from functools import partial
from collections import OrderedDict, deque
from typing import Awaitable, Callable, Optional, AsyncGenerator, Union
from pathlib import Path
from datetime import datetime, timedelta, timezone

from pyrogram import Client, types as pyrogram_types, utils as pyrogram_utils
from pyrogram.storage.sqlite_storage import get_input_peer
from pyrogram.raw import functions, types as raw_types
from pyrogram.errors import (
    FloodWait, Unauthorized, BadRequest, ChannelPrivate, ChatAdminRequired,
    UserDeactivated, AuthKeyUnregistered, SessionExpired, SessionRevoked, PeerFlood, PeerIdInvalid,
)

from config import settings
from export_timing import measure, record_floodwait
from json_converter import MessageConverter
from models import ExportedMessage
from rich_page_text import render_cached_page

import redis.asyncio as redis

logger = logging.getLogger(__name__)

try:
    from pyrogram.errors import FloodPremiumWait
except ImportError:  # Older Pyrogram installs only expose FloodWait.
    FloodPremiumWait = FloodWait

_FLOOD_WAIT_ERRORS = (FloodWait, FloodPremiumWait)
_SESSION_INVALID_ERRORS = (
    Unauthorized, UserDeactivated, AuthKeyUnregistered, SessionExpired, SessionRevoked,
)


def _flood_seconds(error: FloodWait | FloodPremiumWait) -> int:
    seconds = getattr(error, "seconds", None)
    return int(error.value if seconds is None else seconds)



class ExportCancelled(Exception):
    """Raised from inside long-running Telegram API waits when the user cancels.

    Propagates up through get_chat_history generators so the caller can
    clean up, mark the job completed, and notify the user — без того чтобы
    ждать окончания FloodWait (20+ секунд на больших чатах).
    """


class InvalidTelegramSession(RuntimeError):
    """The configured Telegram authorization is revoked or invalid."""


# Best-effort reads must leave cancellation, cooldown and account switching
# to the job handler instead of treating these as missing data.
_READ_INTERRUPTS = (ExportCancelled, InvalidTelegramSession, *_FLOOD_WAIT_ERRORS)


CancelCheck = Callable[[], Awaitable[bool]]
FloodWaitCallback = Callable[[int], Awaitable[None]]

# Kurigram's Session.invoke treats a negative sleep threshold as "sleep for all
# FloodWaits". Keep the export's cancellation callback in task-local context so
# the shared cooldown can remain cancellable for RPCs issued inside iterators.
_ACTIVE_CANCEL_CHECK: ContextVar[Optional[CancelCheck]] = ContextVar(
    "active_telegram_cancel_check", default=None
)
_ACTIVE_HISTORY_PAGE_COUNT: ContextVar[Optional[list[int]]] = ContextVar(
    "active_telegram_history_page_count", default=None
)
_JOB_REFETCH_COUNT: ContextVar[Optional[list[int]]] = ContextVar(
    "telegram_job_refetch_count", default=None
)


@contextmanager
def history_refetch_budget():
    """Share the recovery budget across date/ID gaps belonging to one job."""
    token = _JOB_REFETCH_COUNT.set([0])
    try:
        yield
    finally:
        _JOB_REFETCH_COUNT.reset(token)


@contextmanager
def _cancel_check_scope(check: Optional[CancelCheck]):
    token = _ACTIVE_CANCEL_CHECK.set(check)
    try:
        yield
    finally:
        _ACTIVE_CANCEL_CHECK.reset(token)


async def _iterate_with_cancel_check(iterator, check: Optional[CancelCheck]):
    """Set cancellation context only while advancing an async iterator.

    The context is reset before yielding to the caller, so a suspended export
    generator never leaks its task-local cancellation callback to its consumer.
    """
    page_count = [0]
    try:
        while True:
            try:
                token = _ACTIVE_HISTORY_PAGE_COUNT.set(page_count)
                try:
                    with _cancel_check_scope(check):
                        item = await anext(iterator)
                finally:
                    _ACTIVE_HISTORY_PAGE_COUNT.reset(token)
            except StopAsyncIteration:
                return
            yield item
    finally:
        close = getattr(iterator, "aclose", None)
        if close is not None:
            await close()


class PersistentPeerStorageAdapter:
    """Delegate auth storage while persisting only bounded public peers.

    Pyrogram uses five-field ``update_peers`` records with a primary username.
    Kurigram 2.2.28 uses four-field records and sends usernames separately via
    ``update_usernames``. This adapter accepts both shapes and delegates every
    other operation to the library's original in-memory session storage.
    """

    MAX_PERSISTED_PEERS = 10_000
    PEER_CACHE_FILENAME = "telegram_peers.sqlite3"
    PUBLIC_TYPES = {"channel", "supergroup"}
    USERNAME_TTL = 8 * 60 * 60

    def __init__(self, storage, session_string: str, cache_db_path: str, *, fallback=False):
        self._storage = storage
        self._peer_cache_path = Path(cache_db_path).with_name(
            "telegram_peers_fallback.sqlite3" if fallback else self.PEER_CACHE_FILENAME
        )
        self._session_fingerprint = hashlib.sha256(
            session_string.encode("utf-8")
        ).hexdigest()
        self._peer_cache: Optional[sqlite3.Connection] = None
        self._peer_executor: Optional[ThreadPoolExecutor] = None
        self._pending_peers: OrderedDict[int, tuple[int, str, int]] = OrderedDict()

    def __getattr__(self, name):
        return getattr(self._storage, name)

    def _open_peer_cache(self) -> None:
        path = self._peer_cache_path
        path.parent.mkdir(parents=True, exist_ok=True)
        flags = os.O_CREAT | os.O_RDWR | getattr(os, "O_NOFOLLOW", 0)
        descriptor = os.open(path, flags, 0o600)
        try:
            os.fchmod(descriptor, 0o600)
        finally:
            os.close(descriptor)

        connection = sqlite3.connect(path, timeout=0.25)
        try:
            connection.execute("PRAGMA journal_mode=DELETE")
            connection.execute(
                "CREATE TABLE IF NOT EXISTS peer_cache_meta "
                "(key TEXT PRIMARY KEY, value TEXT NOT NULL)"
            )
            connection.execute(
                "CREATE TABLE IF NOT EXISTS chat_peers ("
                "id INTEGER PRIMARY KEY, access_hash INTEGER, type TEXT NOT NULL, "
                "username TEXT, updated_at INTEGER NOT NULL)"
            )
            connection.execute(
                "CREATE TABLE IF NOT EXISTS chat_peer_usernames ("
                "id INTEGER NOT NULL, username TEXT NOT NULL, updated_at INTEGER NOT NULL, "
                "PRIMARY KEY (id, username))"
            )
            connection.execute(
                "CREATE INDEX IF NOT EXISTS idx_peer_usernames_name "
                "ON chat_peer_usernames(username)"
            )
            connection.execute("BEGIN IMMEDIATE")
            row = connection.execute(
                "SELECT value FROM peer_cache_meta WHERE key = 'session_fingerprint'"
            ).fetchone()
            if row is None or not hmac.compare_digest(
                str(row[0]), self._session_fingerprint
            ):
                connection.execute("DELETE FROM chat_peer_usernames")
                connection.execute("DELETE FROM chat_peers")
                connection.execute(
                    "INSERT OR REPLACE INTO peer_cache_meta(key, value) "
                    "VALUES ('session_fingerprint', ?)",
                    (self._session_fingerprint,),
                )
            else:
                # Migrate the previous one-username sidecar schema in place.
                connection.execute(
                    "INSERT OR IGNORE INTO chat_peer_usernames(id, username, updated_at) "
                    "SELECT id, username, updated_at FROM chat_peers "
                    "WHERE type IN ('channel', 'supergroup') AND username IS NOT NULL"
                )
            connection.commit()
        except Exception:
            connection.close()
            raise
        self._peer_cache = connection

    async def open(self):
        # The wrapped session-string storage keeps auth fields in memory.
        await self._storage.open()
        self._peer_executor = ThreadPoolExecutor(
            max_workers=1, thread_name_prefix="telegram-peer-cache"
        )
        try:
            await self._run_peer_cache(self._open_peer_cache)
        except Exception as exc:
            logger.warning(
                "Persistent Telegram peer cache unavailable (%s)", type(exc).__name__
            )
            self._peer_cache = None

    async def _run_peer_cache(self, function, *args):
        executor = self._peer_executor
        if executor is None:
            return None
        loop = asyncio.get_running_loop()
        return await loop.run_in_executor(executor, partial(function, *args))

    def _trim_pending(self) -> None:
        while len(self._pending_peers) > self.MAX_PERSISTED_PEERS:
            self._pending_peers.popitem(last=False)

    def _trim_persisted(self) -> None:
        self._peer_cache.execute(
            "DELETE FROM chat_peers WHERE id IN ("
            "SELECT id FROM chat_peers ORDER BY updated_at DESC, id DESC "
            "LIMIT -1 OFFSET ?)",
            (self.MAX_PERSISTED_PEERS,),
        )
        self._peer_cache.execute(
            "DELETE FROM chat_peer_usernames WHERE id NOT IN "
            "(SELECT id FROM chat_peers)"
        )

    def _store_public_peer(self, peer_id, access_hash, peer_type, usernames, updated_at):
        current_usernames = list(dict.fromkeys(
            username for username in usernames if isinstance(username, str) and username
        ))
        if peer_type not in self.PUBLIC_TYPES or not current_usernames:
            self._peer_cache.execute("DELETE FROM chat_peer_usernames WHERE id = ?", (peer_id,))
            self._peer_cache.execute(
                "DELETE FROM chat_peers WHERE id = ? AND type IN ('channel', 'supergroup')",
                (peer_id,),
            )
            return
        self._peer_cache.execute(
            "INSERT OR REPLACE INTO chat_peers "
            "(id, access_hash, type, username, updated_at) VALUES (?, ?, ?, ?, ?)",
            (peer_id, access_hash, peer_type, current_usernames[0], updated_at),
        )
        self._peer_cache.execute("DELETE FROM chat_peer_usernames WHERE id = ?", (peer_id,))
        self._peer_cache.executemany(
            "INSERT INTO chat_peer_usernames(id, username, updated_at) VALUES (?, ?, ?)",
            [(peer_id, username, updated_at) for username in current_usernames],
        )

    async def update_peers(self, peers):
        peers = list(peers)
        await self._storage.update_peers(peers)
        if self._peer_cache is None:
            return

        now = int(time.time())
        changes = []
        for peer in peers:
            if len(peer) == 5:
                peer_id, access_hash, peer_type, username, _phone_number = peer
                if peer_type in self.PUBLIC_TYPES:
                    changes.append((peer_id, access_hash, peer_type, [username] if username else [], now))
            elif len(peer) == 4:
                peer_id, access_hash, peer_type, _phone_number = peer
                if peer_type in self.PUBLIC_TYPES:
                    self._pending_peers[peer_id] = (access_hash, peer_type, now)
                    self._pending_peers.move_to_end(peer_id)
                    self._trim_pending()
        if not changes:
            return
        try:
            await self._run_peer_cache(self._write_peer_changes, changes)
        except Exception as exc:
            logger.warning(
                "Could not update persistent Telegram peer cache (%s)", type(exc).__name__
            )

    def _write_peer_changes(self, changes):
        with self._peer_cache:
            for change in changes:
                self._store_public_peer(*change)
            self._trim_persisted()

    async def update_usernames(self, usernames):
        usernames = list(usernames)
        update = getattr(self._storage, "update_usernames", None)
        if update is not None:
            await update(usernames)
        if self._peer_cache is None:
            return
        now = int(time.time())
        pending_by_id = {peer_id: self._pending_peers.pop(peer_id, None) for peer_id, _ in usernames}
        try:
            await self._run_peer_cache(self._write_username_changes, usernames, pending_by_id, now)
        except Exception as exc:
            logger.warning(
                "Could not update persistent Telegram usernames (%s)", type(exc).__name__
            )

    def _write_username_changes(self, usernames, pending_by_id, now):
        with self._peer_cache:
            for peer_id, names in usernames:
                pending = pending_by_id.get(peer_id)
                if pending is None:
                    row = self._peer_cache.execute(
                        "SELECT access_hash, type, updated_at FROM chat_peers WHERE id = ?",
                        (peer_id,),
                    ).fetchone()
                    if row is None:
                        continue
                    access_hash, peer_type, _updated_at = row
                else:
                    access_hash, peer_type, _updated_at = pending
                self._store_public_peer(
                    peer_id, access_hash, peer_type, names or [], now
                )
            self._trim_persisted()

    async def _delegate_peer(self, method_name: str, value: str | int):
        try:
            peer = await getattr(self._storage, method_name)(value)
            if peer is not None:
                return peer
        except KeyError:
            pass
        return None

    async def get_peer_by_id(self, peer_id: int):
        peer = await self._delegate_peer("get_peer_by_id", peer_id)
        if peer is not None:
            return peer
        if self._peer_cache is not None:
            try:
                row = await self._run_peer_cache(self._select_peer_by_id, peer_id)
                if row is not None:
                    return get_input_peer(*row)
            except Exception as exc:
                logger.warning(
                    "Could not read persistent Telegram peer cache (%s)", type(exc).__name__
                )
        raise KeyError(f"ID not found: {peer_id}")

    def _select_peer_by_id(self, peer_id):
        return self._peer_cache.execute(
            "SELECT id, access_hash, type FROM chat_peers WHERE id = ?", (peer_id,)
        ).fetchone()

    async def get_peer_by_username(self, username: str):
        peer = await self._delegate_peer("get_peer_by_username", username)
        if peer is not None:
            return peer
        if self._peer_cache is not None:
            try:
                row = await self._run_peer_cache(self._select_peer_by_username, username)
                if row is not None and abs(time.time() - row[3]) <= 8 * 60 * 60:
                    return get_input_peer(*row[:3])
            except Exception as exc:
                logger.warning(
                    "Could not read persistent Telegram peer cache (%s)", type(exc).__name__
                )
        raise KeyError(f"Username not found or expired: {username}")

    def _select_peer_by_username(self, username):
        return self._peer_cache.execute(
            "SELECT p.id, p.access_hash, p.type, u.updated_at "
            "FROM chat_peer_usernames u JOIN chat_peers p ON p.id = u.id "
            "WHERE u.username = ? AND p.type IN ('channel', 'supergroup') "
            "ORDER BY u.updated_at DESC LIMIT 1", (username,)
        ).fetchone()

    async def close(self):
        executor = self._peer_executor
        self._peer_executor = None
        try:
            if self._peer_cache is not None and executor is not None:
                try:
                    loop = asyncio.get_running_loop()
                    await loop.run_in_executor(executor, self._peer_cache.close)
                except Exception as exc:
                    logger.warning(
                        "Could not close persistent Telegram peer cache (%s)",
                        type(exc).__name__,
                    )
                finally:
                    self._peer_cache = None
        finally:
            if executor is not None:
                executor.shutdown(wait=False)
            await asyncio.shield(self._storage.close())


async def cancellable_floodwait_sleep(
    wait_time: float,
    on_floodwait: Optional[FloodWaitCallback] = None,
    is_cancelled_fn: Optional[CancelCheck] = None,
    tick_seconds: float = 1.0,
    progress_interval: float = 5.0,
) -> None:
    """Sleep для FloodWait, который: (1) сразу бросает ExportCancelled,
    когда пользователь /cancel-ит; (2) каждые `progress_interval` секунд
    вызывает `on_floodwait(remaining)` — чтобы UI показывал актуальный
    countdown вместо замороженного прогресс-бара.

    Единая точка вместо разбросанных `asyncio.sleep(wait_time)` в обеих
    ветках экспорта (get_chat_history, _get_topic_history) — гарантирует,
    что любой Pyrogram-залип прерывается одинаково.
    """
    remaining = float(wait_time)
    last_progress_at = 0.0

    if on_floodwait:
        try:
            await on_floodwait(int(remaining))
        except Exception as exc:
            logger.debug(f"on_floodwait callback failed (initial): {exc}")

    while remaining > 0:
        if is_cancelled_fn is not None:
            try:
                if await is_cancelled_fn():
                    raise ExportCancelled("cancelled during FloodWait")
            except ExportCancelled:
                raise
            except Exception as exc:
                # Ошибка проверки отмены не должна ломать весь экспорт,
                # но логируем — SRE должен видеть проблемы Redis-клиента.
                logger.warning(f"is_cancelled_fn check failed: {exc}")

        step = min(tick_seconds, remaining)
        with measure("telegram_pause"):
            await asyncio.sleep(step)
        remaining -= step
        last_progress_at += step

        if (
            on_floodwait
            and remaining > 0
            and last_progress_at >= progress_interval
        ):
            try:
                await on_floodwait(int(remaining))
            except Exception as exc:
                logger.debug(f"on_floodwait callback failed (tick): {exc}")
            last_progress_at = 0.0


def ensure_utc(dt: Optional[datetime]) -> Optional[datetime]:
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt

class TelegramClient:

    # Legacy single-session mode for interactive local development. Production
    # uses the router and imports the old deadline on the primary account.
    _FLOOD_COOLDOWN_KEY = "tg:flood_until"
    _global_flood_until = 0.0
    _GLOBAL_INVOKE_LIMITER_LUA = """
    local old = tonumber(redis.call('GET', KEYS[1]) or '0')
    local new = tonumber(ARGV[1])
    if new > old then
        redis.call('SET', KEYS[1], ARGV[1], 'PXAT', ARGV[1])
        return new
    end
    return old
    """

    # Check cancel every N messages to reduce Redis round-trips.
    _CANCEL_CHECK_EVERY: int = 200

    # Upper bound for FloodWait-dedup window. Pyrogram iterates newest→oldest
    # and restarts from last_offset_id; only a narrow head of recently yielded
    # IDs can potentially repeat across a retry. Раньше set рос безгранично
    # (до ~8 MB на 1M сообщений + FloodWait) и держал память до конца экспорта.
    _SEEN_IDS_MAX: int = 20_000
    _RICH_PAGE_CACHE_MAX: int = 1_000
    _RESOLVE_DIALOG_SYNC_LIMIT: int = 1_000
    _DIALOG_SYNC_BUDGET = 6
    _DIALOG_SYNC_WINDOW = 3600
    _NUMERIC_MISS_TTL = 600
    _HISTORY_PAGE_PACE_AFTER = 30
    _HISTORY_PAGE_PACE_SECONDS = 1.0
    _MAX_SKIPPED_MESSAGE_RATIO: float = 0.05
    _MAX_TOPIC_REFETCH_BATCHES: int = 50
    _MAX_HISTORY_REFETCH_BATCHES: int = 50

    router = None

    def __init__(self, *, fallback=False):
        self.account_index = int(fallback)
        self.session_string = (settings.TELEGRAM_FALLBACK_SESSION_STRING if fallback
                               else settings.TELEGRAM_SESSION_STRING)
        self.session_path = Path("session")
        self.session_path.mkdir(exist_ok=True)
        # OrderedDict как LRU: move_to_end на hit, popitem(last=False) на overflow.
        # Раньше использовался dict с clear() при переполнении → thrashing
        # при 500+ уникальных топиках (кэш дропался полностью и пересобирался).
        self._topic_name_cache: "OrderedDict[tuple, Optional[str]]" = OrderedDict()
        self._TOPIC_NAME_CACHE_MAX = 500
        self._rich_page_text_cache: "OrderedDict[str, Optional[str]]" = OrderedDict()

        # Create Pyrogram client
        # Production: use string session from env for stateless auth
        # Development: use file-based session with phone number
        if self.session_string:
            logger.info("Using Pyrogram string session (stateless auth)")
            self.client = Client(
                name="export_worker_fallback" if fallback else "export_worker",
                no_updates=True,
                session_string=self.session_string,
                api_id=int(settings.TELEGRAM_FALLBACK_API_ID) if fallback else settings.TELEGRAM_API_ID,
                api_hash=settings.TELEGRAM_FALLBACK_API_HASH if fallback else settings.TELEGRAM_API_HASH,
                workers=settings.MAX_WORKERS,
            )
            # Keep the library's original in-memory auth storage as the
            # delegate. The sidecar adapter persists only public chat peers.
            self.client.storage = PersistentPeerStorageAdapter(
                storage=self.client.storage,
                session_string=self.session_string,
                cache_db_path=settings.CACHE_DB_PATH, fallback=fallback,
            )
        else:
            logger.info("Using Pyrogram file-based session (requires first-time auth)")
            self.client = Client(
                name=settings.SESSION_NAME,
                api_id=settings.TELEGRAM_API_ID,
                api_hash=settings.TELEGRAM_API_HASH,
                workdir=str(self.session_path),
                phone_number=settings.TELEGRAM_PHONE_NUMBER,
                workers=settings.MAX_WORKERS,
            )

        self.is_connected = False
        self._invoke_wrapped = False
        self.redis_client: Optional[redis.Redis] = None
        logger.info(f"Pyrogram client initialized (session: {settings.SESSION_NAME})")

    async def connect(self) -> bool:
        try:
            if self.is_connected:
                logger.debug("Already connected to Telegram")
                return True

            logger.info("Connecting to Telegram API...")
            await self.client.start()
            self._install_global_floodwait_guard()
            self.is_connected = True

            # Get user info for verification
            me = await self.client.get_me()
            logger.info(f"✅ Connected as {me.first_name} (@{me.username})")

            return True

        except _FLOOD_WAIT_ERRORS:
            if self.router:
                raise
            return False
        except (InvalidTelegramSession, *_SESSION_INVALID_ERRORS) as e:
            self.is_connected = False
            logger.error("Telegram authorization is invalid (%s)", type(e).__name__)
            raise InvalidTelegramSession("Telegram session authorization is invalid") from None
        except Exception as e:
            # SECURITY: НЕ логируем exc_info — traceback из Pyrogram.Client.start()
            # может содержать api_hash, session_string, phone_number, MTProto-ключи
            # в репрах локальных переменных (Auth/Session frames). Логи уходят в
            # stderr → docker → Loki/Grafana, поэтому утечка = compromise аккаунта.
            logger.error(
                f"❌ Connection failed: {type(e).__name__}"
            )
            return False

    def _install_global_floodwait_guard(self) -> None:
        if self._invoke_wrapped:
            return
        original_invoke = self.client.invoke

        async def guarded_invoke(query, *args, **kwargs):
            if isinstance(query, (functions.messages.GetHistory, functions.messages.GetReplies)):
                page_count = _ACTIVE_HISTORY_PAGE_COUNT.get()
                if page_count is not None:
                    page_count[0] += 1
                    if page_count[0] > self._HISTORY_PAGE_PACE_AFTER:
                        await cancellable_floodwait_sleep(
                            self._HISTORY_PAGE_PACE_SECONDS,
                            is_cancelled_fn=_ACTIVE_CANCEL_CHECK.get(),
                        )
            # Surface FloodWait even from calls inside Pyrogram iterators.
            # Kurigram 2.2.28 sleeps whenever `seconds <= threshold` for a
            # nonnegative threshold; -1 therefore disables the typed error path
            # by sleeping for every wait. Zero raises every positive FloodWait.
            kwargs["sleep_threshold"] = 0
            if self.router:
                await self.router.check(self.account_index)
            else:
                await self._wait_for_global_floodwait(is_cancelled_fn=_ACTIVE_CANCEL_CHECK.get())
            try:
                with measure("telegram"):
                    return await original_invoke(query, *args, **kwargs)
            except _FLOOD_WAIT_ERRORS as exc:
                seconds = _flood_seconds(exc)
                record_floodwait(seconds)
                if self.router:
                    await self.router.pause(self.account_index, seconds)
                else:
                    await self._record_global_floodwait(seconds)
                raise
            except _SESSION_INVALID_ERRORS:
                raise InvalidTelegramSession("Telegram session authorization is invalid") from None

        self.client.invoke = guarded_invoke
        self._invoke_wrapped = True

    async def _wait_for_global_floodwait(
        self, is_cancelled_fn: Optional[CancelCheck] = None
    ) -> None:
        while True:
            now_mono = time.monotonic()
            deadline_mono = type(self)._global_flood_until
            deadline_epoch = 0.0
            if self.redis_client is not None:
                try:
                    value = await self.redis_client.get(self._FLOOD_COOLDOWN_KEY)
                    if value:
                        if isinstance(value, bytes):
                            value = value.decode("ascii")
                        deadline_epoch = int(value) / 1000
                except Exception as exc:
                    logger.warning("Could not read Telegram FloodWait deadline: %s", type(exc).__name__)

            redis_remaining = deadline_epoch - time.time()
            remaining = max(deadline_mono - now_mono, redis_remaining)
            if remaining <= 0:
                return
            if redis_remaining > deadline_mono - now_mono:
                # Expose an already-active Redis wait to the local job
                # watchdog even before history emits its first page.
                type(self)._global_flood_until = max(
                    type(self)._global_flood_until, now_mono + redis_remaining,
                )
            if is_cancelled_fn is None:
                await cancellable_floodwait_sleep(remaining)
            else:
                await cancellable_floodwait_sleep(
                    remaining, is_cancelled_fn=is_cancelled_fn
                )

    async def _record_global_floodwait(self, wait_seconds: float) -> None:
        wait_seconds = max(float(wait_seconds), 0.0) + 1.0
        type(self)._global_flood_until = max(
            type(self)._global_flood_until, time.monotonic() + wait_seconds
        )
        if self.redis_client is None:
            return
        deadline_ms = int((time.time() + wait_seconds) * 1000)
        try:
            await self.redis_client.eval(
                self._GLOBAL_INVOKE_LIMITER_LUA,
                1,
                self._FLOOD_COOLDOWN_KEY,
                deadline_ms,
            )
        except Exception as exc:
            logger.warning("Could not publish Telegram FloodWait deadline: %s", type(exc).__name__)

    def _check_skipped_message_ratio(self, skipped: int, exported: int, scope: str) -> None:
        total = skipped + exported
        if total and skipped / total > self._MAX_SKIPPED_MESSAGE_RATIO:
            raise RuntimeError(
                f"{scope}: skipped {skipped} of {total} messages while parsing "
                f"(limit {self._MAX_SKIPPED_MESSAGE_RATIO:.0%})"
            )

    async def disconnect(self) -> None:
        try:
            if self.is_connected and self.client.is_connected:
                logger.info("Disconnecting from Telegram...")
                await self.client.stop()
                self.is_connected = False
                logger.info("✅ Disconnected")
        except Exception as e:
            logger.error(f"Error during disconnect: {e}")

    async def _get_rich_page_text(self, message: pyrogram_types.Message) -> Optional[str]:
        """Fetch raw Instant View blocks omitted by Pyrogram's WebPage model.

        The extra RPC is intentionally restricted to messages that would
        otherwise be exported as empty.  Ordinary link previews keep their
        historical output and incur no additional request.
        """
        if getattr(message, "text", None) or getattr(message, "caption", None):
            return None
        web_page = getattr(message, "web_page", None)
        url = getattr(web_page, "url", None)
        if not url:
            return None
        cache = getattr(self, "_rich_page_text_cache", None)
        if cache is None:
            cache = OrderedDict()
            self._rich_page_text_cache = cache
        if url in cache:
            cache.move_to_end(url)
            return cache[url]
        try:
            request = functions.messages.GetWebPage(url=url, hash=0)
            try:
                raw_page = await self.client.invoke(
                    request,
                    # Surface FloodWait to the shared limiter. Kurigram's
                    # negative threshold auto-sleeps for every wait.
                    sleep_threshold=0,
                )
            except _FLOOD_WAIT_ERRORS as exc:
                # This isolated enrichment RPC is safe to retry once when the
                # server asks for only a brief pause. Longer waits stay typed
                # so the enclosing history retry loop handles them normally.
                if self.router or _flood_seconds(exc) > 10:
                    raise
                raw_page = await self.client.invoke(request, sleep_threshold=0)
            # Telegram layers/clients expose getWebPage either as the WebPage
            # object itself or wrapped in an object with a ``webpage`` field.
            # Accept both shapes so CachedPage is not lost at this boundary.
            page = getattr(raw_page, "webpage", None) or raw_page
            text = render_cached_page(getattr(page, "cached_page", None))
            if not text:
                text = None
            # Large instant-view pages can exceed 1 MB. Cache hits are
            # optional and must not grow the worker's memory budget.
            if len(url) <= 2048 and (text is None or len(text) <= 8192):
                cache[url] = text
                if len(cache) > self._RICH_PAGE_CACHE_MAX:
                    cache.popitem(last=False)
            return text
        except _READ_INTERRUPTS:
            # Never turn rate limiting or cancellation into a missing article.
            raise
        except Exception as exc:
            logger.warning(
                "Unable to render rich webpage for message %s (%s)",
                getattr(message, "id", "unknown"),
                type(exc).__name__,
            )
            return None

    async def _convert_message(self, message: pyrogram_types.Message) -> ExportedMessage:
        rich_page_text = await self._get_rich_page_text(message)
        if rich_page_text:
            return MessageConverter.convert_message(
                message, rich_page_text=rich_page_text
            )
        return MessageConverter.convert_message(message)

    @staticmethod
    def _refetched_message_matches(chat_id, message_id: int, message) -> bool:
        if (
            message is None
            or getattr(message, "id", None) != message_id
            or getattr(message, "empty", False) is True
        ):
            return False
        refreshed_chat_id = getattr(getattr(message, "chat", None), "id", None)
        if refreshed_chat_id is None:
            return True
        try:
            expected_chat_id = int(chat_id)
        except (TypeError, ValueError):
            return True
        return refreshed_chat_id == expected_chat_id

    async def _convert_history_batch_with_refetch(
        self, chat_id: Union[int, str], messages, refetch_batches: list[int],
        is_cancelled_fn: Optional[CancelCheck],
    ):
        """Convert one ordered history window, repairing failures in one RPC.

        The returned list is aligned to ``messages`` and contains either an
        exported message or its original conversion exception. FloodWait and
        cancellation escape so the outer history loop can resume at its last
        finalized ID. The per-export RPC budget bounds repeated repair calls.
        """
        converted = [None] * len(messages)
        errors = [None] * len(messages)
        failed = []
        for index, message in enumerate(messages):
            try:
                with _cancel_check_scope(is_cancelled_fn):
                    converted[index] = await self._convert_message(message)
            except _READ_INTERRUPTS:
                raise
            except Exception as exc:
                errors[index] = exc
                message_id = getattr(message, "id", None)
                if isinstance(message_id, int) and message_id > 0:
                    failed.append((index, message_id))

        if failed and refetch_batches[0] < self._MAX_HISTORY_REFETCH_BATCHES:
            ids = [message_id for _, message_id in failed]
            # Charge before the call, including calls that fail or FloodWait.
            refetch_batches[0] += 1
            try:
                with _cancel_check_scope(is_cancelled_fn):
                    refreshed = await self.client.get_messages(chat_id, ids)
            except _READ_INTERRUPTS:
                raise
            except Exception:
                refreshed = []
            if not isinstance(refreshed, (list, tuple)):
                refreshed = [refreshed]
            by_id = {}
            for message in refreshed:
                message_id = getattr(message, "id", None)
                if message_id in ids and self._refetched_message_matches(
                    chat_id, message_id, message
                ):
                    by_id[message_id] = message
            for index, message_id in failed:
                replacement = by_id.get(message_id)
                if replacement is None:
                    continue
                try:
                    with _cancel_check_scope(is_cancelled_fn):
                        converted[index] = await self._convert_message(replacement)
                    errors[index] = None
                except _READ_INTERRUPTS:
                    raise
                except Exception:
                    # Preserve the first conversion failure for strict callers.
                    pass

        return list(zip(converted, errors))

    async def get_chat_history(
        self,
        chat_id: Union[int, str],
        limit: int = 0,
        offset_id: int = 0,
        min_id: int = 0,
        from_date: Optional[datetime] = None,
        to_date: Optional[datetime] = None,
        on_floodwait: Optional[FloodWaitCallback] = None,
        topic_id: Optional[int] = None,
        is_cancelled_fn: Optional[CancelCheck] = None,
        *,
        require_complete: bool = False,
    ) -> AsyncGenerator[ExportedMessage, None]:
        """When proving date coverage, distinguish cancellation/errors from exhaustion."""
        if not self.is_connected:
            raise RuntimeError("Not connected to Telegram")

        from_date = ensure_utc(from_date)
        to_date = ensure_utc(to_date)

        # A positive worker offset is exclusive. There is no positive Telegram
        # message ID strictly below 1; passing max_id=0 to Kurigram would mean
        # "unbounded", so finish this empty range locally.
        if 0 < offset_id <= 1:
            return

        if topic_id is not None:
            topic_history = self._get_topic_history(
                chat_id=chat_id, topic_id=topic_id, limit=limit,
                offset_id=offset_id, min_id=min_id,
                from_date=from_date, to_date=to_date,
                on_floodwait=on_floodwait,
                is_cancelled_fn=is_cancelled_fn,
                require_complete=require_complete,
            )
            async for msg in _iterate_with_cancel_check(
                topic_history, is_cancelled_fn
            ):
                yield msg
            return

        try:
            logger.info(f"Fetching history for chat {chat_id} (limit: {limit})")

            message_count = 0
            skipped_messages = 0
            last_offset_id = offset_id
            # Kurigram 2.2.28 ignores offset_id whenever max_id is supplied,
            # and offset_id itself is deprecated. Telegram's history ceiling
            # is exclusive in this worker API: callers pass the first ID
            # after the desired range (for example gap_high + 1), while
            # Kurigram's max_id is inclusive.
            initial_max_id = offset_id - 1 if offset_id > 0 else 0
            max_retries = settings.MAX_RETRIES
            # Dedup set is only needed after a FloodWait retry — Pyrogram's iterator
            # does not yield duplicates during a normal sequential pass. Bounded
            # via paired deque (FIFO eviction) to prevent unbounded growth on
            # multi-million exports: duplicates can only repeat at the narrow
            # head around last_offset_id после restart.
            seen_message_ids: Optional[set[int]] = None
            seen_message_order: Optional[deque] = None

            retry_count = 0
            refetch_batches = _JOB_REFETCH_COUNT.get() or [0]
            while True:
                try:
                    if limit > 0:
                        remaining_limit = limit - message_count
                        if remaining_limit <= 0:
                            return
                    else:
                        # Kurigram uses zero to mean unbounded; retain that
                        # only when the caller explicitly requested no limit.
                        remaining_limit = 0
                    history_args = {
                        "chat_id": chat_id,
                        "limit": remaining_limit,
                        # The worker treats min_id as an exclusive lower bound;
                        # Kurigram's public min_id is inclusive.
                        "min_id": min_id + 1 if min_id > 0 else 0,
                    }
                    # Resume strictly below the last fully finalized message.
                    # Keep the caller's original ceiling before the first
                    # yield; once paging has started, tighten it on retries.
                    history_max_id = (
                        last_offset_id - 1 if last_offset_id > 0 else initial_max_id
                    )
                    if history_max_id > 0:
                        history_args["max_id"] = history_max_id
                    if to_date is not None:
                        # Pyrogram's offset_date is an anchor for older history.
                        # Add one second so the upper boundary remains inclusive;
                        # the precise to_date filter below still handles seconds.
                        history_args["offset_date"] = to_date + timedelta(seconds=1)
                    history = self.client.get_chat_history(**history_args)
                    pending_messages = []

                    async def flush_pending():
                        nonlocal message_count, skipped_messages, last_offset_id, retry_count
                        if not pending_messages:
                            return
                        batch = list(pending_messages)
                        pending_messages.clear()
                        outcomes = await self._convert_history_batch_with_refetch(
                            chat_id, batch, refetch_batches, is_cancelled_fn
                        )
                        for original, (exported, conversion_error) in zip(batch, outcomes):
                            if conversion_error is not None:
                                skipped_messages += 1
                                logger.error(
                                    "Error processing message %s: %s",
                                    getattr(original, "id", "unknown"), conversion_error,
                                )
                                if require_complete:
                                    raise conversion_error
                                continue

                            if seen_message_ids is not None:
                                if original.id not in seen_message_ids:
                                    seen_message_ids.add(original.id)
                                    seen_message_order.append(original.id)
                                    if len(seen_message_order) > self._SEEN_IDS_MAX:
                                        evicted = seen_message_order.popleft()
                                        seen_message_ids.discard(evicted)
                            last_offset_id = original.id
                            yield exported
                            message_count += 1
                            retry_count = 0
                            if message_count % 100 == 0:
                                logger.debug(f"Exported {message_count} messages...")

                    try:
                        async for message in _iterate_with_cancel_check(
                            history, is_cancelled_fn
                        ):
                            try:
                                if (
                                    is_cancelled_fn is not None
                                    and (message_count + len(pending_messages))
                                    and (message_count + len(pending_messages)) % self._CANCEL_CHECK_EVERY == 0
                                ):
                                    try:
                                        if await is_cancelled_fn():
                                            raise ExportCancelled(
                                                "cancelled during get_chat_history"
                                            )
                                    except ExportCancelled:
                                        raise
                                    except Exception as exc:
                                        logger.warning(
                                            f"is_cancelled_fn check failed: {exc}"
                                        )

                                # Incremental export: stop when we reach already-exported messages
                                if min_id and message.id <= min_id:
                                    logger.debug(f"Reached already-exported message {message.id} (min_id={min_id}), stopping")
                                    async for exported in flush_pending():
                                        yield exported
                                    return

                                # Skip duplicates from FloodWait retry (only relevant after retry)
                                if seen_message_ids is not None and message.id in seen_message_ids:
                                    logger.debug(f"Skipping duplicate message {message.id}")
                                    continue

                                # Date filtering (Pyrogram iterates newest→oldest).
                                # Pyrogram may return either naive or aware datetimes depending
                                # on message type / library version, so normalize before compare.
                                if require_complete and getattr(message, "empty", False) is True:
                                    continue  # Deleted/unavailable Telegram placeholder, not a parse error.
                                message_date = ensure_utc(getattr(message, "date", None))
                                if require_complete and message_date is None:
                                    raise ValueError(f"History message {message.id} has no date")
                                if from_date and message_date and message_date < from_date:
                                    logger.debug(
                                        f"Reached message older than from_date "
                                        f"({message_date} < {from_date}), stopping"
                                    )
                                    async for exported in flush_pending():
                                        yield exported
                                    return
                                if to_date and message_date and message_date > to_date:
                                    continue

                                pending_messages.append(message)
                                remaining_capacity = (
                                    min(100, limit - message_count)
                                    if limit > 0 else 100
                                )
                                if len(pending_messages) >= remaining_capacity:
                                    async for exported in flush_pending():
                                        yield exported

                            except _READ_INTERRUPTS:
                                raise
                            except Exception as e:
                                skipped_messages += 1
                                logger.error(f"Error processing message {message.id}: {e}")
                                if require_complete:
                                    raise
                                # Non-cache exports preserve best-effort behavior.
                                continue

                    except _READ_INTERRUPTS:
                        # Do not start conversion/refetch work after cancellation
                        # or before the outer FloodWait handler has waited. The
                        # retry re-reads this unfinalized window from last_offset_id.
                        raise
                    except Exception:
                        async for exported in flush_pending():
                            yield exported
                        raise

                    async for exported in flush_pending():
                        yield exported

                    # Iterator exhausted successfully
                    break

                except _FLOOD_WAIT_ERRORS as e:
                    if self.router:
                        raise
                    # max_id=0 would reopen the entire history after ID 1.
                    if last_offset_id == 1:
                        return
                    # Rate limited by Telegram API - respect their wait time
                    if retry_count >= max_retries:
                        logger.error(
                            f"Max retries ({max_retries}) exceeded due to rate limiting"
                        )
                        raise

                    # Create dedup set on first FloodWait, starting with last yielded message
                    if seen_message_ids is None:
                        seen_message_ids = {last_offset_id}
                        seen_message_order = deque([last_offset_id])

                    # Respect Telegram's minimum FloodWait duration. Local
                    # backoff may extend it, but must never cap it.
                    wait_time = max(
                        _flood_seconds(e), settings.RETRY_BASE_DELAY * (2 ** retry_count)
                    )

                    retry_count += 1
                    logger.warning(
                        f"Rate limited (FloodWait {_flood_seconds(e)}s). "
                        f"Retry {retry_count}/{max_retries} after {wait_time}s. "
                        f"Will resume from message {last_offset_id} "
                        f"(have seen {len(seen_message_ids)} unique messages)"
                    )

                    await cancellable_floodwait_sleep(
                        wait_time,
                        on_floodwait=on_floodwait,
                        is_cancelled_fn=is_cancelled_fn,
                    )
                    # Restart get_chat_history from last_offset_id with deduplication active

            if skipped_messages:
                self._check_skipped_message_ratio(
                    skipped_messages, message_count, f"chat {chat_id}"
                )
                logger.warning(
                    "Export from chat %s completed with %d skipped messages",
                    chat_id,
                    skipped_messages,
                )
            logger.info(f"✅ Exported {message_count} messages from chat {chat_id}")

        except ExportCancelled:
            logger.info(
                f"🛑 Export cancelled mid-stream for chat {chat_id} "
                f"({message_count} messages yielded before cancel)"
            )
            if require_complete:
                raise
            return

        except ChannelPrivate:
            logger.error(f"❌ Channel {chat_id} is private")
            raise

        except ChatAdminRequired:
            logger.error(f"❌ Admin rights required for chat {chat_id}")
            raise

        except BadRequest as e:
            logger.error(f"❌ Invalid request for chat {chat_id}: {e}")
            raise

        except Exception as e:
            # SECURITY: traceback из Pyrogram.get_chat_history может содержать
            # peer.access_hash и ссылки на Session в локалках — оба чувствительны
            # (access_hash = per-account capability token). Логируем только тип
            # и сообщение исключения; сами они от Pyrogram secrets не содержат.
            logger.error(
                f"❌ Error fetching history for chat {chat_id}: "
                f"{type(e).__name__}: {e}"
            )
            raise

    async def _get_topic_history(
        self,
        chat_id: Union[int, str],
        topic_id: int,
        limit: int = 0,
        offset_id: int = 0,
        min_id: int = 0,
        from_date: Optional[datetime] = None,
        to_date: Optional[datetime] = None,
        on_floodwait: Optional[FloodWaitCallback] = None,
        is_cancelled_fn: Optional[CancelCheck] = None,
        *,
        require_complete: bool = True,
    ) -> AsyncGenerator[ExportedMessage, None]:
        """Экспорт сообщений из конкретного forum topic через raw MTProto messages.GetReplies."""
        logger.info(f"Fetching topic {topic_id} history for chat {chat_id} (limit: {limit})")

        try:
            peer = await self.client.resolve_peer(chat_id)
            message_count = 0
            skipped_messages = 0
            last_offset_id = offset_id
            max_retries = settings.MAX_RETRIES
            # Bounded dedup (FIFO): см. комментарий в get_chat_history.
            seen_message_ids: set[int] = set()
            seen_message_order: deque = deque()
            batch_size = 100
            refetch_batches = _JOB_REFETCH_COUNT.get() or [0]

            retry_count = 0
            while True:
                # Cancel-проверка перед каждым батч-запросом: дешевле, чем
                # проверять на каждом сообщении, но достаточно быстро
                # реагирует (один батч = 100 сообщений).
                if is_cancelled_fn is not None:
                    try:
                        if await is_cancelled_fn():
                            raise ExportCancelled(
                                "cancelled before topic batch fetch"
                            )
                    except ExportCancelled:
                        raise
                    except Exception as exc:
                        logger.warning(f"is_cancelled_fn check failed: {exc}")

                try:
                    if limit > 0:
                        remaining_limit = limit - message_count
                        if remaining_limit <= 0:
                            return
                        request_limit = min(batch_size, remaining_limit)
                    else:
                        request_limit = batch_size
                    result = await self.client.invoke(
                        functions.messages.GetReplies(
                            peer=peer,
                            msg_id=topic_id,
                            offset_id=last_offset_id,
                            offset_date=0,
                            add_offset=0,
                            limit=request_limit,
                            max_id=0,
                            min_id=min_id,
                            hash=0,
                        )
                    )

                    messages = result.messages
                    if not messages:
                        break

                    users = {u.id: u for u in getattr(result, 'users', [])}
                    chats = {c.id: c for c in getattr(result, 'chats', [])}

                    page_offset_id = last_offset_id
                    parsed_page = await self._parse_topic_page_with_refetch(
                        chat_id, messages, users, chats, refetch_batches
                    )
                    page_last_id = last_offset_id
                    selected = []
                    selected_ids: set[int] = set()
                    stop_at_boundary = False
                    for raw_msg, parsed, parse_error in parsed_page:
                        # Track the raw page cursor separately until conversion
                        # succeeds. On FloodWait none of the pending results
                        # may be skipped when the page is fetched again.
                        raw_id = getattr(raw_msg, "id", None)
                        if raw_id is not None and (not page_last_id or raw_id < page_last_id):
                            page_last_id = raw_id
                        if isinstance(raw_msg, raw_types.MessageEmpty):
                            continue
                        try:
                            if parse_error is not None:
                                raise parse_error
                            if parsed is None:
                                raise ValueError("Topic history message could not be parsed")
                        except _READ_INTERRUPTS:
                            raise
                        except Exception as e:
                            skipped_messages += 1
                            logger.debug(f"Failed to parse raw message: {e}")
                            if require_complete:
                                raise
                            continue

                        msg_id = parsed.id
                        if msg_id is None:
                            if require_complete:
                                raise ValueError("Topic history message has no ID")
                            continue
                        if not page_last_id or msg_id < page_last_id:
                            page_last_id = msg_id

                        if min_id and msg_id <= min_id:
                            stop_at_boundary = True
                            break

                        if msg_id in seen_message_ids or msg_id in selected_ids:
                            continue

                        # Date filtering (messages arrive newest→oldest)
                        message_date = ensure_utc(getattr(parsed, "date", None))
                        if require_complete and message_date is None:
                            raise ValueError(f"Topic history message {msg_id} has no date")
                        if from_date and message_date and message_date < from_date:
                            logger.debug(
                                f"Reached message older than from_date "
                                f"({message_date} < {from_date}), stopping"
                            )
                            stop_at_boundary = True
                            break
                        if to_date and message_date and message_date > to_date:
                            continue
                        selected.append(parsed)
                        selected_ids.add(msg_id)

                    outcomes = await self._convert_history_batch_with_refetch(
                        chat_id, selected, refetch_batches, is_cancelled_fn,
                    )
                    for parsed, (exported, conversion_error) in zip(selected, outcomes):
                        if conversion_error is not None:
                            raise conversion_error

                        msg_id = parsed.id
                        seen_message_ids.add(msg_id)
                        seen_message_order.append(msg_id)
                        if len(seen_message_order) > self._SEEN_IDS_MAX:
                            evicted = seen_message_order.popleft()
                            seen_message_ids.discard(evicted)
                        if not last_offset_id or msg_id < last_offset_id:
                            last_offset_id = msg_id
                        yield exported

                        message_count += 1
                        if limit > 0 and message_count >= limit:
                            logger.info(f"✅ Exported {message_count} topic messages (limit reached)")
                            return

                        if message_count % 100 == 0:
                            logger.debug(f"Exported {message_count} topic messages...")

                    if stop_at_boundary:
                        return
                    last_offset_id = page_last_id
                    if last_offset_id == page_offset_id:
                        raise RuntimeError("Topic history pagination did not advance")

                    retry_count = 0

                except _FLOOD_WAIT_ERRORS as e:
                    if self.router:
                        raise
                    if retry_count >= max_retries:
                        raise

                    # Telegram's value is a minimum required wait. The local
                    # exponential backoff may increase it, but must never cap
                    # it and cause an immediate repeat FloodWait.
                    wait_time = max(
                        _flood_seconds(e), settings.RETRY_BASE_DELAY * (2 ** retry_count)
                    )
                    retry_count += 1
                    logger.warning(
                        f"Rate limited (FloodWait {_flood_seconds(e)}s) in topic export. "
                        f"Retry {retry_count}/{max_retries} after {wait_time}s."
                    )
                    await cancellable_floodwait_sleep(
                        wait_time,
                        on_floodwait=on_floodwait,
                        is_cancelled_fn=is_cancelled_fn,
                    )

            if skipped_messages:
                self._check_skipped_message_ratio(
                    skipped_messages, message_count, f"chat {chat_id} topic {topic_id}"
                )
                logger.warning(
                    "Export from chat %s topic %s completed with %d skipped messages",
                    chat_id,
                    topic_id,
                    skipped_messages,
                )
            logger.info(f"✅ Exported {message_count} messages from topic {topic_id} in chat {chat_id}")

        except ExportCancelled:
            logger.info(
                f"🛑 Topic export cancelled mid-stream "
                f"(chat {chat_id}, topic {topic_id})"
            )
            if require_complete:
                raise
            return

        except ChannelPrivate:
            logger.error(f"❌ Channel {chat_id} is private")
            raise

        except ChatAdminRequired:
            logger.error(f"❌ Admin rights required for chat {chat_id}")
            raise

        except BadRequest as e:
            logger.error(f"❌ Invalid request for chat {chat_id}: {e}")
            raise

        except Exception as e:
            # SECURITY: см. комментарий в get_chat_history — traceback из raw
            # MTProto invoke() содержит peer.access_hash и Session-references.
            logger.error(
                f"❌ Error fetching topic {topic_id} history for chat {chat_id}: "
                f"{type(e).__name__}: {e}"
            )
            raise

    async def _parse_topic_page_with_refetch(
        self, chat_id: Union[int, str], raw_messages, users: dict, chats: dict,
        refetch_batches: list[int],
    ):
        """Parse one raw page and repair its failures with at most one RPC.

        Results stay aligned to the original raw page. A replacement is
        accepted only for its requested ID and peer; missing/wrong records
        retain their original parse exception for the caller's strictness
        policy. FloodWait escapes so pagination resumes at the last finalized
        message.
        """
        parsed = [None] * len(raw_messages)
        errors = [None] * len(raw_messages)
        failed_ids = []
        for index, raw_message in enumerate(raw_messages):
            if isinstance(raw_message, raw_types.MessageEmpty):
                continue
            try:
                parsed[index] = await pyrogram_types.Message._parse(
                    self.client, raw_message, users, chats, replies=0
                )
            except _READ_INTERRUPTS:
                raise
            except Exception as exc:
                errors[index] = exc
                message_id = getattr(raw_message, "id", None)
                if isinstance(message_id, int) and message_id > 0:
                    failed_ids.append((index, message_id))

        if failed_ids and refetch_batches[0] < self._MAX_TOPIC_REFETCH_BATCHES:
            ids = [message_id for _, message_id in failed_ids]
            # Count attempts, including a request that ends in FloodWait, so
            # retries cannot exceed the per-job RPC budget.
            refetch_batches[0] += 1
            try:
                refreshed = await self.client.get_messages(chat_id, ids)
            except _READ_INTERRUPTS:
                raise
            except Exception:
                refreshed = []
            if not isinstance(refreshed, (list, tuple)):
                refreshed = [refreshed]
            by_id = {}
            for message in refreshed:
                message_id = getattr(message, "id", None)
                if message_id in ids and self._refetched_message_matches(
                    chat_id, message_id, message
                ):
                    by_id[message_id] = message
            for index, message_id in failed_ids:
                replacement = by_id.get(message_id)
                if replacement is not None:
                    parsed[index] = replacement
                    errors[index] = None

        return list(zip(raw_messages, parsed, errors))


    async def get_chat_messages_count(self, chat_id: Union[int, str]) -> Optional[int]:
        try:
            count = await self.client.get_chat_history_count(chat_id)
            return count if count > 0 else None
        except InvalidTelegramSession:
            raise
        except _FLOOD_WAIT_ERRORS:
            if self.router:
                raise
            return None
        except Exception as e:
            logger.warning(f"Could not get message count for chat {chat_id}: {e}")
            return None

    async def no_history_outside(self, chat_id, topic_id, start, end) -> bool:
        """Check the history boundaries without scanning or using estimated counts."""
        peer = await self.client.resolve_peer(chat_id)

        async def sample(offset_date):
            args = dict(peer=peer, offset_id=0, offset_date=offset_date, add_offset=0,
                        limit=1, max_id=0, min_id=0, hash=0)
            request = (functions.messages.GetHistory(**args) if topic_id is None
                       else functions.messages.GetReplies(msg_id=topic_id, **args))
            result = await self.client.invoke(request, retries=0, sleep_threshold=0)
            return result.messages

        if start is not None and await sample(int(start.timestamp())):
            return False
        if end is not None:
            newest = await sample(0)
            if newest:
                date = getattr(newest[0], "date", None)
                if date is None or date > int(end.timestamp()):
                    return False
        return True

    async def get_date_range_count(
        self,
        chat_id: Union[int, str],
        from_date: datetime,
        to_date: datetime,
    ) -> Optional[int]:
        try:
            from_date = ensure_utc(from_date)
            to_date = ensure_utc(to_date)
            peer = await self.client.resolve_peer(chat_id)

            # Count messages with date <= to_date (i.e. offset_date = to_date + 1s)
            result_to = await self.client.invoke(
                functions.messages.GetHistory(
                    peer=peer,
                    offset_id=0,
                    offset_date=int(to_date.timestamp()) + 1,
                    add_offset=0,
                    limit=1,
                    max_id=0,
                    min_id=0,
                    hash=0,
                )
            )
            count_to = getattr(result_to, "count", None)
            if count_to is None:
                return None

            # Count messages with date < from_date (i.e. offset_date = from_date)
            result_from = await self.client.invoke(
                functions.messages.GetHistory(
                    peer=peer,
                    offset_id=0,
                    offset_date=int(from_date.timestamp()),
                    add_offset=0,
                    limit=1,
                    max_id=0,
                    min_id=0,
                    hash=0,
                )
            )
            count_from = getattr(result_from, "count", None)
            if count_from is None:
                return None

            date_range_count = count_to - count_from
            return max(date_range_count, 0) if date_range_count is not None else None
        except InvalidTelegramSession:
            raise
        except _FLOOD_WAIT_ERRORS:
            if self.router:
                raise
            return None
        except Exception as e:
            logger.warning(f"Could not get date range count for chat {chat_id}: {e}")
            return None

    async def get_topic_messages_count(
        self,
        chat_id: Union[int, str],
        topic_id: int,
        from_date: Optional[datetime] = None,
        to_date: Optional[datetime] = None,
    ) -> Optional[int]:
        try:
            peer = await self.client.resolve_peer(chat_id)
            from_date = ensure_utc(from_date)
            to_date = ensure_utc(to_date)
            if from_date is not None or to_date is not None:
                result = await self.client.invoke(
                    functions.messages.Search(
                        peer=peer,
                        q="",
                        filter=raw_types.InputMessagesFilterEmpty(),
                        min_date=int(from_date.timestamp()) if from_date else 0,
                        max_date=int(to_date.timestamp()) if to_date else 0,
                        offset_id=0,
                        add_offset=0,
                        limit=1,
                        max_id=0,
                        min_id=0,
                        hash=0,
                        top_msg_id=topic_id,
                    )
                )
                count = getattr(result, "count", None)
                return max(count, 0) if count is not None else len(getattr(result, "messages", []))

            result = await self.client.invoke(
                functions.messages.GetReplies(
                    peer=peer,
                    msg_id=topic_id,
                    offset_id=0,
                    offset_date=0,
                    add_offset=0,
                    limit=1,
                    max_id=0,
                    min_id=0,
                    hash=0,
                )
            )
            count = getattr(result, "count", None)
            if count is not None:
                return max(count, 0)
            # Для маленьких чатов count может отсутствовать — считаем по messages
            return len(result.messages) if result.messages else 0
        except InvalidTelegramSession:
            raise
        except _FLOOD_WAIT_ERRORS:
            if self.router:
                raise
            return None
        except Exception as e:
            logger.warning(f"Could not get topic {topic_id} message count for chat {chat_id}: {e}")
            return None

    async def get_topic_name(
        self,
        chat_id: Union[int, str],
        topic_id: int,
    ) -> Optional[str]:
        cache_key = (int(chat_id), topic_id)
        if cache_key in self._topic_name_cache:
            self._topic_name_cache.move_to_end(cache_key)
            return self._topic_name_cache[cache_key]
        try:
            peer = await self.client.resolve_peer(chat_id)
            current_request = getattr(functions.messages, "GetForumTopicsByID", None)
            if current_request is not None:
                request = current_request(peer=peer, topics=[topic_id])
            else:
                request = functions.channels.GetForumTopicsByID(channel=peer, topics=[topic_id])
            result = await self.client.invoke(request)
            topics = getattr(result, "topics", [])
            name = getattr(topics[0], "title", None) if topics else None
            self._topic_name_cache[cache_key] = name
            if len(self._topic_name_cache) > self._TOPIC_NAME_CACHE_MAX:
                self._topic_name_cache.popitem(last=False)
            return name
        except InvalidTelegramSession:
            raise
        except _FLOOD_WAIT_ERRORS:
            if self.router:
                raise
            return None
        except Exception as e:
            logger.warning(f"Could not get topic {topic_id} name for chat {chat_id}: {e}")
            return None

    async def get_messages_count(
        self,
        chat_id: Union[int, str],
        from_date: Optional[datetime] = None,
        to_date: Optional[datetime] = None,
        topic_id: Optional[int] = None,
    ) -> Optional[int]:
        if topic_id is not None:
            effective_from = ensure_utc(from_date) if from_date else None
            effective_to = ensure_utc(to_date) if to_date else None
            return await self.get_topic_messages_count(chat_id, topic_id, effective_from, effective_to)
        if from_date or to_date:
            effective_from = ensure_utc(from_date) or datetime(2000, 1, 1, tzinfo=timezone.utc)
            effective_to = ensure_utc(to_date) or datetime.now(timezone.utc)
            return await self.get_date_range_count(chat_id, effective_from, effective_to)
        return await self.get_chat_messages_count(chat_id)

    @staticmethod
    def _build_chat_info(chat) -> dict:
        raw_type = str(getattr(chat, "type", "") or "")
        normalized_type = raw_type.split(".")[-1].lower().strip() if raw_type else ""
        return {
            "id": chat.id,
            "title": getattr(chat, "title", "") or "",
            "username": getattr(chat, "username", "") or "",
            "type": normalized_type,
            "is_bot": getattr(chat, "is_bot", False),
            "is_self": getattr(chat, "is_self", False),
            "is_contact": getattr(chat, "is_contact", False),
            "members_count": getattr(chat, "members_count", 0) or 0,
            "description": getattr(chat, "description", "") or "",
        }

    async def _export_chat_info(self, chat) -> dict:
        info = self._build_chat_info(chat)
        if info["type"] not in {"supergroup", "channel"} or info["username"]:
            return info

        # A public channel may have an active additional username and no
        # primary one. Check fresh metadata, not cached username state.
        peer = await self.client.resolve_peer(chat.id)
        if not isinstance(peer, raw_types.InputPeerChannel):
            return info
        result = await self.client.invoke(functions.channels.GetChannels(id=[
            raw_types.InputChannel(channel_id=peer.channel_id, access_hash=peer.access_hash)
        ]))
        for raw_chat in result.chats:
            if raw_chat.id != peer.channel_id:
                continue
            username = getattr(raw_chat, "username", None)
            if not username:
                username = next((
                    entry.username for entry in (getattr(raw_chat, "usernames", None) or [])
                    if entry.active and entry.username
                ), None)
            info["username"] = username or ""
            break
        return info

    @staticmethod
    def _validate_public_export_chat(chat_info: dict, chat_id: Union[int, str]) -> Optional[str]:
        chat_type = chat_info.get("type")
        if chat_type not in {"group", "supergroup", "channel"}:
            logger.warning(
                f"⛔ Blocked {chat_type!r} chat {chat_id!r} — only groups/channels allowed"
            )
            return "PRIVATE_CHAT_FORBIDDEN"
        if not chat_info.get("username"):
            logger.warning(
                f"⛔ Blocked non-public {chat_type!r} chat {chat_id!r} — public username required"
            )
            return "PUBLIC_CHAT_REQUIRED"
        return None

    # Пауза между fallback'ами resolve: каскад get_dialogs → raw MTProto →
    # canonical hit плотно дёргает Telegram API. Без backoff большой job
    # может уйти в FloodWait после первого же fallback'а.
    _RESOLVE_FALLBACK_DELAY_SECONDS: float = 0.2

    async def _sleep_for_resolve_floodwait(
        self,
        fallback_name: str,
        chat_id: int,
        floodwait: FloodWait | FloodPremiumWait,
        is_cancelled_fn: Optional[CancelCheck] = None,
    ) -> None:
        # Wait the full Telegram-specified interval before retrying resolution.
        if self.router:
            raise floodwait
        wait_time = _flood_seconds(floodwait) + 1
        logger.warning(
            f"FloodWait {_flood_seconds(floodwait)}s during {fallback_name} chat={chat_id}; "
            f"sleeping {wait_time}s before continuing resolution"
        )
        await cancellable_floodwait_sleep(
            wait_time,
            is_cancelled_fn=is_cancelled_fn,
        )

    async def _resolve_numeric_chat_id(
        self, chat_id: int, is_cancelled_fn: Optional[CancelCheck] = None
    ) -> tuple[bool, Optional[dict], Optional[str]]:
        # A miss is meaningful only for this account and is never authorization.
        # The normal get_chat and public-eligibility checks still run first.
        session = self.session_string if getattr(self, "account_index", 0) else settings.TELEGRAM_SESSION_STRING
        key = None
        if self.redis_client is not None and session:
            scope = hashlib.sha256(session.encode("utf-8")).hexdigest()
            key = f"tg:numeric_miss:{scope}:{chat_id}"
            try:
                if await self.redis_client.get(key) in (b"1", "1"):
                    return (False, None, "CHAT_NOT_ACCESSIBLE")
            except Exception:
                # Redis hints are expendable. Local RPC limits still apply.
                logger.debug("Unable to read Telegram numeric resolve hint")

        with _cancel_check_scope(is_cancelled_fn):
            return await self._resolve_numeric_chat_id_uncached(chat_id, is_cancelled_fn, key)

    def _reserve_dialog_sync(self) -> bool:
        # One sequential MTProto worker per account. Keep budget state local so
        # Redis degradation cannot turn it into unlimited dialog scans.
        if not hasattr(self, "_dialog_sync_times"):
            self._dialog_sync_times = deque()
        now = time.monotonic()
        while self._dialog_sync_times and now - self._dialog_sync_times[0] >= self._DIALOG_SYNC_WINDOW:
            self._dialog_sync_times.popleft()
        if len(self._dialog_sync_times) >= self._DIALOG_SYNC_BUDGET:
            return False
        self._dialog_sync_times.append(now)
        return True

    async def _resolve_numeric_chat_id_uncached(
        self, chat_id: int, is_cancelled_fn: Optional[CancelCheck], miss_key: Optional[str],
    ) -> tuple[bool, Optional[dict], Optional[str]]:
        dialog_admitted = self._reserve_dialog_sync()
        definitive = False
        if dialog_admitted:
            result, definitive = await self._resolve_after_dialog_sync(chat_id, is_cancelled_fn)
            if result is not None:
                return result
            await asyncio.sleep(self._RESOLVE_FALLBACK_DELAY_SECONDS)

        # Fallback 2: raw MTProto с access_hash=0 для публичных каналов.
        # Используем ответ GetChannels напрямую (username из ответа) вместо
        # повторного get_chat(numeric_id) — это надёжнее, т.к. не зависит
        # от сайд-эффекта кэша Pyrogram.
        if chat_id < -1000000000000:
            result, raw_miss = await self._resolve_via_raw_channel(chat_id, is_cancelled_fn)
            if result is not None:
                return result
            definitive = definitive and raw_miss
            await asyncio.sleep(self._RESOLVE_FALLBACK_DELAY_SECONDS)

        # Fallback 3: Redis canonical reverse mapping (username → numeric_id)
        try:
            result = await self._resolve_via_canonical_mapping(chat_id, propagate_errors=True)
        except _READ_INTERRUPTS:
            raise
        except Exception:
            result, definitive = None, False
        if result is not None:
            return result
        if definitive and miss_key is not None:
            try:
                await self.redis_client.set(miss_key, "1", ex=self._NUMERIC_MISS_TTL)
            except Exception:
                logger.debug("Unable to save Telegram numeric resolve hint")
        # No scan means a peer missing from the local cache is inconclusive.
        return (False, None, "CHAT_NOT_ACCESSIBLE" if dialog_admitted else "UNKNOWN")

    async def _resolve_after_dialog_sync(
        self, chat_id: int, is_cancelled_fn: Optional[CancelCheck],
    ):
        scanned = False
        resolved = False
        logger.warning(f"Chat {chat_id} not in cache. Syncing dialog list and retrying...")
        try:
            async for _ in self.client.get_dialogs(limit=self._RESOLVE_DIALOG_SYNC_LIMIT):
                pass
            scanned = True
            chat = await self.client.get_chat(chat_id)
            resolved = True
            logger.info(f"Successfully resolved chat {chat_id} after cache sync")
            chat_info = await self._export_chat_info(chat)
            rejection = self._validate_public_export_chat(chat_info, chat_id)
            if rejection:
                return (False, None, rejection), False
            # Сохранить canonical mapping если у чата есть username
            username = chat_info.get("username")
            if username and self.redis_client:
                try:
                    await self.redis_client.set(
                        f"canonical:{chat_id}", username, ex=86400 * 30
                    )
                    logger.info(f"Saved canonical mapping: canonical:{chat_id} → {username}")
                except Exception as redis_err:
                    logger.warning(f"Failed to save canonical mapping: {redis_err}")
            return (True, chat_info, None), False

        except _FLOOD_WAIT_ERRORS as fw:
            await self._sleep_for_resolve_floodwait(
                "fallback 1 (get_dialogs)", chat_id, fw, is_cancelled_fn
            )
        except (ExportCancelled, InvalidTelegramSession):
            raise
        except (PeerIdInvalid, ValueError) as miss:
            return None, scanned and not resolved and (
                isinstance(miss, PeerIdInvalid) or "Peer id invalid" in str(miss)
            )
        except Exception as retry_error:
            logger.error(f"Cache sync retry failed for chat {chat_id}: {retry_error}")
        return None, False

    def _validate_numeric_fallback(self, chat_info: dict, requested_id: int) -> Optional[str]:
        # A username can move to another public channel while the cached
        # mapping or even the preceding GetChannels result is still in use.
        rejection = self._validate_public_export_chat(chat_info, requested_id)
        if rejection:
            return rejection
        if chat_info["id"] != requested_id:
            return "CHAT_NOT_ACCESSIBLE"
        return None

    async def _resolve_via_raw_channel(
        self, chat_id: int, is_cancelled_fn: Optional[CancelCheck],
    ):
        if chat_id < -1000000000000:
            try:
                channel_id = abs(chat_id) - 1000000000000
                logger.warning(
                    f"Trying raw MTProto access_hash=0 for channel {channel_id}..."
                )
                result = await self.client.invoke(
                    functions.channels.GetChannels(
                        id=[raw_types.InputChannel(
                            channel_id=channel_id, access_hash=0
                        )]
                    )
                )
                # Извлечь username из ответа — надёжнее чем get_chat(numeric_id)
                raw_channel = result.chats[0] if result.chats else None
                raw_username = getattr(raw_channel, "username", None)
                if raw_username:
                    logger.info(f"Got username from GetChannels: @{raw_username}")
                    chat = await self.client.get_chat(raw_username)
                else:
                    # The primary username may be absent for a public channel
                    # with active additional usernames; validate fresh metadata below.
                    chat = await self.client.get_chat(chat_id)
                logger.info(f"Resolved public channel {chat_id} via raw MTProto")
                chat_info = await self._export_chat_info(chat)
                rejection = self._validate_numeric_fallback(chat_info, chat_id)
                if rejection:
                    return (False, None, rejection), False
                # Сохранить canonical mapping
                username = chat_info.get("username") or raw_username
                if username and self.redis_client:
                    try:
                        await self.redis_client.set(
                            f"canonical:{chat_id}", username, ex=86400 * 30
                        )
                        logger.info(f"Saved canonical mapping: canonical:{chat_id} → {username}")
                    except Exception as redis_err:
                        logger.warning(f"Failed to save canonical mapping: {redis_err}")
                return (True, chat_info, None), False
            except ChannelPrivate:
                logger.error(f"❌ Channel {chat_id} is private (raw MTProto)")
                # Не возвращаем сразу — попробуем fallback 3
                return None, True
            except _FLOOD_WAIT_ERRORS as fw:
                await self._sleep_for_resolve_floodwait(
                    "fallback 2 (GetChannels)", chat_id, fw, is_cancelled_fn
                )
            except (ExportCancelled, InvalidTelegramSession):
                raise
            except Exception as raw_error:
                logger.error(
                    f"Raw MTProto fallback failed for channel {chat_id}: {raw_error}"
                )

        return None, False

    async def _resolve_via_canonical_mapping(
        self, chat_id: int, *, propagate_errors: bool = False,
    ) -> Optional[tuple[bool, Optional[dict], Optional[str]]]:
        if not self.redis_client:
            return None
        try:
            username = await self.redis_client.get(f"canonical:{chat_id}")
            if not username:
                return None
            if isinstance(username, bytes):
                username = username.decode("utf-8")
            logger.info(
                f"Found canonical mapping for {chat_id}: @{username}, "
                f"attempting resolveUsername..."
            )
            chat = await self.client.get_chat(username)
            logger.info(f"Resolved chat {chat_id} via canonical mapping → @{username}")
            chat_info = await self._export_chat_info(chat)
            rejection = self._validate_numeric_fallback(chat_info, chat_id)
            if rejection:
                return (False, None, rejection)
            return (True, chat_info, None)
        except InvalidTelegramSession:
            raise
        except Exception as e:
            logger.warning(
                f"Canonical mapping fallback failed for {chat_id}: {e}"
            )
            if propagate_errors or (self.router and isinstance(e, _FLOOD_WAIT_ERRORS)):
                raise
        return None

    async def verify_and_get_info(
        self,
        chat_id: Union[int, str],
        is_cancelled_fn: Optional[CancelCheck] = None,
    ) -> tuple[bool, Optional[dict], Optional[str]]:
        try:
            return await self._verify_chat(chat_id, is_cancelled_fn)
        except (InvalidTelegramSession, *_SESSION_INVALID_ERRORS) as exc:
            logger.error("Session/auth error for chat %s: %s", chat_id, type(exc).__name__)
            return (False, None, "SESSION_INVALID")

    async def _verify_chat(
        self, chat_id: Union[int, str], is_cancelled_fn: Optional[CancelCheck],
    ) -> tuple[bool, Optional[dict], Optional[str]]:
        if not self.is_connected:
            return (False, None, "UNKNOWN")

        try:
            logger.debug(f"Attempting to get chat info for: {chat_id!r} (type: {type(chat_id)})")
            with _cancel_check_scope(is_cancelled_fn):
                try:
                    chat = await self.client.get_chat(chat_id)
                except _FLOOD_WAIT_ERRORS as exc:
                    if self.router or _flood_seconds(exc) > 10:
                        raise
                    # The next guarded request waits out the shared cooldown.
                    chat = await self.client.get_chat(chat_id)
                chat_info = await self._export_chat_info(chat)
                # get_chat can use a cached username for a different public channel.
                # Only a mismatch (including additional aliases) needs a fresh lookup.
                if (isinstance(chat_id, str) and chat_info["username"]
                        and chat_info["type"] in {"supergroup", "channel"}):
                    name = chat_id.strip().lstrip("@").lower()
                    if not name.lstrip("-").isdigit() and name != chat_info["username"].lower():
                        request = functions.contacts.ResolveUsername(username=name)
                        try:
                            resolved = await self.client.invoke(request)
                        except _FLOOD_WAIT_ERRORS as exc:
                            if self.router or _flood_seconds(exc) > 10:
                                raise
                            # The shared invoke guard waits for the recorded cooldown.
                            resolved = await self.client.invoke(request)
                        if (not isinstance(resolved.peer, raw_types.PeerChannel)
                                or pyrogram_utils.get_channel_id(resolved.peer.channel_id) != chat.id):
                            return False, None, "USERNAME_NOT_FOUND"
            rejection = self._validate_public_export_chat(chat_info, chat_id)
            if rejection:
                return (False, None, rejection)
            return (True, chat_info, None)

        except (*_READ_INTERRUPTS, *_SESSION_INVALID_ERRORS):
            raise

        except ChatAdminRequired:
            logger.error(f"❌ Admin rights required for chat {chat_id}")
            return (False, None, "ADMIN_REQUIRED")

        except PeerFlood as e:
            logger.error(f"❌ Account flood-restricted, cannot access chat {chat_id}: {e}")
            return (False, None, "FLOOD_RESTRICTED")

        except ChannelPrivate:
            logger.error(f"❌ Channel {chat_id} is private")
            return (False, None, "CHANNEL_PRIVATE")

        except (BadRequest, PeerIdInvalid) as e:
            error_str = str(e)
            logger.warning(
                f"BadRequest/PeerIdInvalid for chat {chat_id}: {type(e).__name__}: {error_str}"
            )

            # Username not found
            if "USERNAME_NOT_OCCUPIED" in error_str or "USERNAME_INVALID" in error_str:
                return (False, None, "USERNAME_NOT_FOUND")

            # Numeric ID not in cache — sync dialogs and retry
            if isinstance(chat_id, int):
                logger.info(f"Numeric ID {chat_id} not in cache, starting resolution fallback...")
                return await self._resolve_numeric_chat_id(chat_id, is_cancelled_fn)

            return (False, None, "CHAT_NOT_ACCESSIBLE")

        except ValueError as e:
            # Pyrogram raises ValueError("Peer id invalid: ...") before making any API call.
            error_str = str(e)
            if isinstance(chat_id, int) and "Peer id invalid" in error_str:
                logger.info(
                    f"Chat {chat_id} not in Pyrogram cache (ValueError). "
                    f"Attempting cache sync + raw MTProto fallback..."
                )
                return await self._resolve_numeric_chat_id(chat_id, is_cancelled_fn)
            logger.error(f"ValueError accessing chat {chat_id}: {error_str}")
            return (False, None, "UNKNOWN")

        except Exception as e:
            logger.error(
                f"Error accessing chat {chat_id}: {type(e).__name__}: {e}"
            )
            return (False, None, "UNKNOWN")

    async def __aenter__(self):
        await self.connect()
        return self

    async def __aexit__(self, exc_type, exc_val, exc_tb):
        await self.disconnect()

async def create_client() -> TelegramClient:
    client = TelegramClient()
    try:
        if not await client.connect():
            raise RuntimeError("Failed to connect to Telegram API")
    except Exception:
        # connect() может частично запустить Pyrogram (start() успел, get_me() упал).
        # Pyrogram хранит is_connected независимо от нашего флага — останавливаем напрямую.
        try:
            if client.client.is_connected:
                await client.client.stop()
        except Exception as stop_err:
            logger.debug("Pyrogram stop() during cleanup failed: %s", stop_err)
        raise
    return client
