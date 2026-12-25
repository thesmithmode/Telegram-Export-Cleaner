#!/usr/bin/env python3

import json
import logging
import asyncio
import signal
import sys
import time
import psutil
import os
import tempfile
import shutil
from collections import OrderedDict
from contextlib import AsyncExitStack, asynccontextmanager, nullcontext, suppress
from contextvars import ContextVar
from dataclasses import dataclass, field
from weakref import WeakValueDictionary
from datetime import date as date_cls, datetime, timedelta, timezone
from pathlib import Path
from typing import AsyncGenerator, AsyncIterator, Awaitable, Callable, Literal, Optional

StageType = Literal["start", "count", "fetch", "convert", "send"]


class _ReadStopped(Exception):
    """Unwind iterator, spool and cache leases before handling an unavailable reader."""

    def __init__(self, wait_ms=0):
        self.wait_ms = wait_ms


class _ExportCancellationDeferred(Exception):
    """The count RPC ignored task cancellation; finalization waits in background."""

import redis.asyncio as aioredis

from config import settings
from account_router import AccountRouter, SHORT_FLOOD_WAIT_THRESHOLD_MS
from export_timing import measure_export
from pyrogram_client import (
    TelegramClient, _FLOOD_WAIT_ERRORS, _flood_seconds,
    create_client as create_telegram_client,
    ensure_utc,
    ExportCancelled,
    history_refetch_budget,
    InvalidTelegramSession,
    cancellable_floodwait_sleep,
)
from queue_consumer import (
    CancellationRequested,
    QUEUE_MSG_REF_STATE_TTL_SECONDS,
    RECOVERY_REVIEW_TTL_SECONDS,
    QueueConsumer,
    create_queue_consumer,
)
from redis_ops import RedisKeys, RedisOps
from worker_status import publish_worker_status
from java_client import (
    JavaBotClient, ScheduleCancelled, ProgressTracker, _safe_err, create_java_client,
    is_interactive_export_task, on_document_confirmed,
)
from message_cache import MessageCache
from delivery_journal import DeliveryJournal, complete_checkpoint
from scheduled_delivery import DeliveryCheckUnavailable
from models import ExportRequest, ExportedMessage, SendResponsePayload
from linked_workspace import current_export_workspace, export_workspace_scope
from cache_stats import build_snapshot, publish_snapshot

logging.basicConfig(
    level=getattr(logging, settings.LOG_LEVEL),
    format='%(asctime)s - %(name)s - %(levelname)s - %(message)s'
)

logger = logging.getLogger(__name__)

_MAX_MESSAGE_ID = 2 ** 62  # верхняя граница диапазона сообщений Telegram (всё включительно)


class _JsonlMessageIterator:
    """Read an export spool incrementally and remove it when consumption ends."""

    def __init__(self, path: str | Path):
        self.path = Path(path)
        self._file = None
        self._closed = False

    def __aiter__(self):
        return self

    async def __anext__(self) -> ExportedMessage:
        if self._closed:
            raise StopAsyncIteration
        try:
            if self._file is None:
                self._file = self.path.open("r", encoding="utf-8")
            line = self._file.readline()
            if not line:
                await self.aclose()
                raise StopAsyncIteration
            return ExportedMessage.model_validate_json(line)
        except StopAsyncIteration:
            raise
        except Exception:
            await self.aclose()
            raise

    async def aclose(self) -> None:
        if self._closed:
            return
        self._closed = True
        if self._file is not None:
            self._file.close()
            self._file = None
        try:
            self.path.unlink(missing_ok=True)
        except OSError as exc:
            logger.warning("Could not remove export spool %s: %s", self.path, exc)


@dataclass
class _JobState:
    """Shared by the job, its watchdog and its own progress callbacks only."""
    request: Optional[ExportRequest] = None
    ready: Optional[asyncio.Event] = None
    reader_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    timeout: Optional[dict] = None
    cache_context: Optional[dict] = None
    cache_scope: AsyncExitStack = field(default_factory=AsyncExitStack)
    cached: bool = False
    direct: bool = False
    reader: Optional[TelegramClient] = None


class ExportWorker:

    router: Optional[AccountRouter] = None
    _CANCEL_POLL_INTERVAL_SECONDS = 0.25
    _CANCELLED_REQUEST_SHUTDOWN_TIMEOUT_SECONDS = 0.25
    _SEND_MARKER_TTL_SECONDS = 60 * 60
    _DELIVERY_STARTED_TTL_SECONDS = 7 * 24 * 60 * 60
    _SEND_HEARTBEAT_INTERVAL_SECONDS = 30.0
    _FAILURE_NOTICE_TTL_SECONDS = 180
    _CANCEL_FINALIZATION_RETRY_INTERVAL_SECONDS = 1.0
    _CLAIM_SEND_STAGE_SCRIPT = (
        "if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end; "
        "redis.call('SET', KEYS[2], ARGV[1], 'EX', ARGV[2]); return 1"
    )

    def __init__(self):
        self.telegram_client: Optional[TelegramClient] = None
        self.queue_consumer: Optional[QueueConsumer] = None
        self.java_client: Optional[JavaBotClient] = None
        self.message_cache: Optional[MessageCache] = None
        self.control_redis: Optional[aioredis.Redis] = None
        self._redis_pool: Optional[aioredis.ConnectionPool] = None
        self.running = False
        self._shutdown_requested = False
        self.session_invalid = False
        self._review_scan_offset = 0
        self._current: ContextVar[_JobState] = ContextVar("current_export", default=_JobState())
        self._chat_locks: WeakValueDictionary = WeakValueDictionary()
        self.jobs_processed = 0
        self.jobs_failed = 0
        self._cache_stats_task: Optional[asyncio.Task] = None
        self._deferred_cancellations: set[asyncio.Task] = set()
        self._pending_cancel_finalizations: dict[str, ExportRequest] = {}
        self._cancel_finalization_retry_task: Optional[asyncio.Task] = None
        self._delivery_journal: Optional[DeliveryJournal] = None
        self._pending_deliveries: dict[str, dict] = {}
        self._next_delivery_retry = 0.0
        self._queue_position_latest_job: Optional[ExportRequest | str] = None
        self._queue_position_last_update: OrderedDict[str, float] = OrderedDict()
        self._queue_position_last_bucket: OrderedDict[str, str] = OrderedDict()
        self._queue_position_next_allowed_at = 0.0
        self._queue_position_cursor = 0
        self._queue_position_dispatch_lock = asyncio.Lock()
        self._next_idle_cache_reclaim = 0.0

    @property
    def _job(self) -> _JobState:
        return self._current.get()

    @property
    def _reader(self):
        return self._job.reader or self.telegram_client

    # A quiet page can be slow, but an actually idle worker should eventually
    # release its lease. Known Telegram FloodWaits suspend only this watchdog;
    # the absolute job budget continues to run.
    _JOB_IDLE_TIMEOUT_SECONDS = 600.0
    _JOB_MAX_TIMEOUT_SECONDS = 6 * 60 * 60
    _JOB_WATCHDOG_POLL_SECONDS = 1.0
    _LEASE_RENEW_INTERVAL_SECONDS = 30.0

    @classmethod
    def _timeout_for_message_count(cls, base_timeout: float, count: Optional[int]) -> float:
        if count is None:
            return float(base_timeout)
        return max(
            float(base_timeout),
            min(cls._JOB_MAX_TIMEOUT_SECONDS, 600.0 + max(0, count) / 50.0),
        )

    def _mark_job_progress(self, task_id: str, stage: Optional[StageType] = None) -> None:
        state = self._job.timeout
        if state is None or state["task_id"] != task_id:
            return
        state["last_progress"] = time.monotonic()
        if stage:
            state["stage"] = stage

    def _pause_idle_watchdog_for_floodwait(self, task_id: str, wait_seconds: int) -> None:
        state = self._job.timeout
        if state is None or state["task_id"] != task_id:
            return
        until = time.monotonic() + max(0, wait_seconds)
        state["idle_pause_until"] = max(state["idle_pause_until"], until)

    def _apply_known_message_count(self, count: Optional[int]) -> None:
        state = self._job.timeout
        if state is None or count is None:
            return
        proposed = state["started"] + self._timeout_for_message_count(state["base_timeout"], count)
        state["deadline"] = max(state["deadline"], proposed)

    def _floodwait_callback(self, task_id: str, tracker: Optional[ProgressTracker]):
        async def on_floodwait(seconds: int) -> None:
            self._pause_idle_watchdog_for_floodwait(task_id, seconds)
            if tracker:
                await tracker.on_floodwait(seconds)
        return on_floodwait

    async def _job_timeout_watchdog(self, state: dict) -> None:
        """Raise once the absolute budget or unpaused idle budget is exhausted."""
        while True:
            now = time.monotonic()
            if now >= state["deadline"]:
                state["timeout_reason"] = "absolute"
                raise TimeoutError("Job absolute deadline exceeded")
            paused_until = state["idle_pause_until"]
            if state["stage"] not in ("convert", "send"):
                paused_until = max(paused_until, TelegramClient._global_flood_until)
            if now < paused_until:
                state["idle_elapsed"] = 0.0
                state["idle_last_check"] = max(now, paused_until)
            else:
                # Account for time since last check, excluding a pause that
                # ended between watchdog ticks.
                last_check = state["idle_last_check"]
                idle_elapsed = max(0.0, now - last_check)
                if last_check < paused_until:
                    idle_elapsed = max(0.0, now - paused_until)
                state["idle_elapsed"] += idle_elapsed
                state["idle_last_check"] = now
                if state["last_progress"] > state["idle_anchor"]:
                    state["idle_elapsed"] = 0.0
                    state["idle_anchor"] = state["last_progress"]
                if state["idle_elapsed"] >= self._JOB_IDLE_TIMEOUT_SECONDS:
                    state["timeout_reason"] = "idle"
                    raise TimeoutError("Job made no progress for 600 seconds")
            await asyncio.sleep(min(self._JOB_WATCHDOG_POLL_SECONDS, max(0.0001, state["deadline"] - now)))

    @property
    def _redis_ops(self) -> RedisOps:
        """Lazy-обёртка над self.control_redis. Property, а не атрибут — тесты
        переустанавливают control_redis после __init__, и RedisOps должен видеть
        актуальный мок."""
        return RedisOps(self.control_redis, logger)

    async def _flush_batch_and_check_cancel(
        self,
        job: ExportRequest,
        batch: list[ExportedMessage],
    ) -> bool:
        tid = job.effective_topic_id
        if self.message_cache and self.message_cache.enabled and batch:
            await self.message_cache.store_messages(job.chat_id, batch, topic_id=tid)
            batch.clear()

        if not await self.is_cancelled(job.task_id):
            return False

        logger.info(f"🛑 Export {job.task_id} cancelled by user")
        return True

    # Maximum messages buffered in RAM before writing to cache.
    # 1000 × ~200 B ≈ 200 KB — safe even on 512 MB containers.
    _CACHE_BATCH_SIZE: int = 1_000

    # Check cancel every N messages to reduce Redis round-trips.
    _CANCEL_CHECK_EVERY: int = 200

    async def _flush_partial_batch(self, job: ExportRequest, batch: list[ExportedMessage]) -> None:
        """Сбрасывает накопленный батч при отмене — сохраняем частичный прогресс."""
        if batch and self.message_cache and self.message_cache.enabled:
            await self.message_cache.store_messages(
                job.chat_id, batch, topic_id=job.effective_topic_id
            )

    async def _run_batch_loop(
        self,
        job: ExportRequest,
        message_iter: AsyncIterator[ExportedMessage],
        tracker: Optional[ProgressTracker],
        initial_count: int = 0,
        on_each_msg: Optional[Callable[[ExportedMessage], None]] = None,
    ) -> Optional[int]:
        """Универсальный batch-цикл: накопление в RAM → flush в кэш каждые
        _CACHE_BATCH_SIZE сообщений + tracker.track() + cancel-check внутри
        flush. ExportCancelled во время итерации сохраняет частичный батч.

        Args:
            job: текущий job (для chat_id, topic_id, user_id).
            message_iter: AsyncIterator/AsyncGenerator из pyrogram_client.
            tracker: optional ProgressTracker для UI.
            initial_count: начальное значение counter (для накопления через
                несколько вызовов в id-cache: Step 1 → Step 2 → Step 3).
            on_each_msg: optional callback на каждое сообщение (используется
                в id-cache для tracking latest seen msg.id).

        Returns:
            Новое значение fetched_count после цикла, либо None если cancel
            был обнаружен внутри _flush_batch_and_check_cancel.
        """
        batch: list[ExportedMessage] = []
        fetched_count = initial_count
        self._mark_job_progress(job.task_id, "fetch")
        try:
            async for msg in message_iter:
                batch.append(msg)
                fetched_count += 1
                self._mark_job_progress(job.task_id, "fetch")
                if on_each_msg is not None:
                    on_each_msg(msg)
                if len(batch) >= self._CACHE_BATCH_SIZE:
                    if await self._flush_batch_and_check_cancel(job, batch):
                        return None
                    await self.heartbeat(job.task_id, stage="fetch")
                if tracker:
                    await tracker.track(fetched_count)
        except ExportCancelled:
            await self._flush_partial_batch(job, batch)
            raise
        except Exception:
            # Pyrogram упал посреди fetch — спасаем частичный батч для durability
            if batch and self.message_cache and self.message_cache.enabled:
                await self.message_cache.store_messages(
                    job.chat_id, batch, topic_id=job.effective_topic_id
                )
            raise

        if batch and self.message_cache and self.message_cache.enabled:
            await self.message_cache.store_messages(
                job.chat_id, batch, topic_id=job.effective_topic_id
            )
        return fetched_count

    async def is_cancelled(self, task_id: str) -> bool:
        if not self.control_redis:
            return False
        try:
            val = await self.control_redis.get(f"cancel_export:{task_id}")
            return val is not None
        except Exception:
            # Молчаливый return False скрывал dead Redis — пользователь видел
            # выполняющийся cancel'нутый job. Логируем со stacktrace, но не
            # падаем: shutdown control_redis ≠ shutdown пользовательского job.
            logger.error(
                "is_cancelled: Redis check failed task_id=%s — assuming NOT cancelled",
                task_id,
                exc_info=True,
            )
            return False

    async def _await_count_with_cancellation(
        self,
        job: ExportRequest,
        count_request: Awaitable[Optional[int]],
    ) -> Optional[int]:
        """Poll cancellation while a Telegram count RPC is in flight.

        Counting used to check the flag only before the request. A stalled
        Pyrogram request could therefore hold the worker after /cancel had
        already released the user's active-export reservation. Cancelling the
        task interrupts the awaited RPC; the bounded wait below never waits on
        a request that does not cooperate with asyncio cancellation.
        """
        try:
            self._mark_job_progress(job.task_id, "count")
            await self.heartbeat(job.task_id, stage="count")
        except BaseException:
            # Callers construct the count coroutine before this first suspension.
            # Do not start a Telegram request if admission was interrupted.
            if asyncio.iscoroutine(count_request):
                count_request.close()
            elif asyncio.isfuture(count_request):
                count_request.cancel()
            raise
        request_task = asyncio.ensure_future(count_request)
        last_lease_renewal = time.monotonic()
        try:
            while True:
                if request_task.done():
                    result = await request_task
                    self._apply_known_message_count(result)
                    if await self.is_cancelled(job.task_id):
                        raise ExportCancelled("cancelled while counting Telegram history")
                    return result

                if await self.is_cancelled(job.task_id):
                    request_task.cancel()
                    done, _ = await asyncio.wait(
                        {request_task},
                        timeout=self._CANCELLED_REQUEST_SHUTDOWN_TIMEOUT_SECONDS,
                    )
                    if not done:
                        async def finalize_after_request_stops() -> None:
                            try:
                                await request_task
                            except BaseException:
                                pass
                            await self._finalize_cancelled_job(job)

                        finalizer = asyncio.create_task(finalize_after_request_stops())
                        self._deferred_cancellations.add(finalizer)
                        finalizer.add_done_callback(self._deferred_cancellations.discard)
                        raise _ExportCancellationDeferred(
                            "count RPC is still unwinding after cancellation"
                        )
                    raise ExportCancelled("cancelled while counting Telegram history")

                now = time.monotonic()
                if now - last_lease_renewal >= self._LEASE_RENEW_INTERVAL_SECONDS:
                    await self._renew_job_leases(job.task_id)
                    last_lease_renewal = now

                await asyncio.wait(
                    {request_task},
                    timeout=self._CANCEL_POLL_INTERVAL_SECONDS,
                )
        except _ExportCancellationDeferred:
            raise
        except BaseException:
            if not request_task.done():
                request_task.cancel()
                await asyncio.wait(
                    {request_task},
                    timeout=self._CANCELLED_REQUEST_SHUTDOWN_TIMEOUT_SECONDS,
                )
            raise

    async def _find_delivery_receipt(self, task_id: str, filename: str) -> Optional[int]:
        value = await self.control_redis.hget(f"job:delivery-receipts:{task_id}", filename)
        return int(value) if value is not None else None

    async def _record_delivery_receipt(self, task_id: str, filename: str, message_id: int) -> None:
        key = f"job:delivery-receipts:{task_id}"
        async with self.control_redis.pipeline(transaction=True) as pipe:
            pipe.hset(key, filename, str(message_id))
            pipe.expire(key, 7 * 24 * 60 * 60)
            await pipe.execute()

    async def _claim_result_send(self, job: ExportRequest) -> bool:
        """Atomically choose between an accepted cancellation and result send."""
        if not self.control_redis:
            # Unit-only/no-Redis mode cannot race a remote cancel request.
            return True
        claimed = await self.control_redis.eval(
            self._CLAIM_SEND_STAGE_SCRIPT,
            2,
            f"cancel_export:{job.task_id}",
            f"job:sending:{job.task_id}",
            job.task_id,
            str(self._SEND_MARKER_TTL_SECONDS),
        )
        return bool(claimed)

    async def _keep_result_send_claim_alive(self, task_id: str) -> None:
        """Renew ownership during conversion, recap and upload, without faking progress."""
        marker_key = f"job:sending:{task_id}"
        while True:
            await asyncio.sleep(self._SEND_HEARTBEAT_INTERVAL_SECONDS)
            state = self._job.timeout
            if state is None or state["stage"] == "send":
                await self._redis_ops.safe_expire(
                    marker_key, self._SEND_MARKER_TTL_SECONDS, on_error_level="debug"
                )
            await self._renew_job_leases(task_id)

    async def _bail_if_cancelled_after_counting(self, job: ExportRequest) -> bool:
        """Cancel-check между tracker.counting() и get_messages_count.

        Count-запрос к Telegram может занять до 20 секунд (FloodWait) — за это окно
        пользователь успевает нажать "Отменить". Проверяем до входа в медленный
        API-вызов. Возвращает True если отменено (caller должен вернуть None).
        """
        if not await self.is_cancelled(job.task_id):
            return False
        logger.info(
            f"🛑 Export {job.task_id} отменён (после counting, перед get_messages_count)"
        )
        return True

    # TTL = 2×порог: один пропущенный heartbeat не ломает observability.
    _HEARTBEAT_TTL_SECONDS: int = 120

    async def heartbeat(self, task_id: str, stage: Optional[StageType] = None) -> None:
        self._mark_job_progress(task_id, stage)
        payload = json.dumps({"ts": int(time.time()), "stage": stage or ""})
        await self._redis_ops.safe_set(
            RedisKeys.heartbeat(task_id),
            payload,
            ex=self._HEARTBEAT_TTL_SECONDS,
            on_error_level="debug",
        )
        await self._renew_job_leases(task_id, payload=payload)

    async def _renew_job_leases(self, task_id: str, *, payload: Optional[str] = None) -> None:
        """Keep queue and cancellation leases alive without reporting progress."""
        state = self._job.timeout
        remaining = max(1, int(state["deadline"] - time.monotonic())) if state else settings.JOB_TIMEOUT
        ttl = max(int(settings.JOB_TIMEOUT), remaining)
        if payload is None:
            payload = json.dumps({"ts": int(time.time()), "stage": state["stage"] if state else ""})
        # The queue rank has a single slot for the account reader. Uploads
        # and detached recaps retain their own leases without reclaiming it.
        # A renewal on another Redis connection can finish after the delete.
        async with self._job.reader_lock:
            if self._job.ready is None or not self._job.ready.is_set():
                await self._redis_ops.safe_set_if_absent_or_same(
                    RedisKeys.ACTIVE_PROCESSING_JOB, task_id,
                    ex=self._ACTIVE_PROCESSING_JOB_TTL_SECONDS,
                    on_error_level="debug",
                )
        await self._redis_ops.safe_set(
            f"job:processing:{task_id}", payload, ex=ttl, on_error_level="debug"
        )
        await self._redis_ops.safe_expire(f"queue_msg:{task_id}", 24 * 60 * 60)
        job = self._job.request
        if job is not None and job.task_id == task_id and job.user_id and job.source != "subscription":
            await self._redis_ops.safe_expire_if_value(
                RedisKeys.active_export(job.user_id), task_id, 3600
            )

    async def clear_heartbeat(self, task_id: str) -> None:
        await self._redis_ops.safe_delete(
            RedisKeys.heartbeat(task_id),
            on_error_level="debug",
        )

    def _make_cancel_checker(self, task_id: str):
        # Renew ownership while polling cancellation, but never turn a wait into
        # apparent work progress or a liveness heartbeat.
        async def _check() -> bool:
            await self._renew_job_leases(task_id)
            return await self.is_cancelled(task_id)
        return _check

    async def clear_active_export(self, user_id: int, expected_task_id: str) -> None:
        await self._redis_ops.safe_delete_if_value(
            RedisKeys.active_export(user_id), expected_task_id
        )

    # TTL active_processing_job привязан к heartbeat TTL (120с) с запасом — если
    # worker завис в FloodWait sleep, cancel-poll не вызывается, heartbeat не
    # обновляется, и через ~3 мин ключ протухает. Java-scheduler видит "worker
    # мёртв" и снова tickается. Без этого 3600с-TTL замораживал бы все подписки
    # на час даже при коротких зависаниях.
    _ACTIVE_PROCESSING_JOB_TTL_SECONDS: int = 180

    async def set_active_processing_job(self, task_id: str) -> None:
        await self._redis_ops.safe_set_if_absent_or_same(
            RedisKeys.ACTIVE_PROCESSING_JOB, task_id,
            ex=self._ACTIVE_PROCESSING_JOB_TTL_SECONDS,
        )

    async def clear_active_processing_job(self, expected_task_id: str) -> None:
        await self._redis_ops.safe_delete_if_value(
            RedisKeys.ACTIVE_PROCESSING_JOB, expected_task_id
        )

    async def _release_reader(self, task_id: str) -> None:
        if self._job.ready is not None:
            async with self._job.reader_lock:
                await self.clear_active_processing_job(task_id)
                self._job.ready.set()

    async def _create_tracker(self, job: ExportRequest,
                              topic_name: Optional[str] = None) -> Optional[ProgressTracker]:
        if job.source == "subscription":
            return None
        if job.user_chat_id and self.java_client:
            message_id = await self._get_queue_message_id(job)
            tracker = self.java_client.create_progress_tracker(
                job.user_chat_id, job.task_id, topic_name=topic_name,
                progress_message_id=message_id,
                cancel_button_text=job.cancel_button_text,
                **({"language": job.language} if job.language else {}),
                cancelled_fn=lambda: self.is_cancelled(job.task_id),
            )
            if tracker is not None:
                tracker.on_message = lambda current: self._persist_tracker_message(job, current)
            return tracker
        return None

    async def _get_queue_message_id(self, job: ExportRequest) -> Optional[int]:
        if not self.control_redis:
            return None
        # Java stores the message id just after enqueue; allow that short write race
        # to settle before the worker falls back to sending a second progress message.
        for attempt in range(10):
            try:
                raw = await self.control_redis.get(f"queue_msg:{job.task_id}")
                # Scheduled jobs have no Java queue card. Only a previous worker
                # attempt can have saved one, so a successful miss is final.
                if raw is None and job.source == "subscription":
                    return None
                if raw:
                    chat_id, message_id = raw.split(":", 1)
                    if int(chat_id) != job.user_chat_id:
                        return None
                    return int(message_id)
            except (ValueError, AttributeError, TypeError):
                logger.warning("Некорректная queue_msg-ссылка для task_id=%s", job.task_id)
                return None
            except Exception as exc:
                logger.debug("Не удалось прочитать queue_msg для task_id=%s: %s", job.task_id, exc)
            if attempt < 9:
                await asyncio.sleep(0.1)
        return None

    async def _persist_tracker_message(self, job: ExportRequest, tracker: Optional[ProgressTracker]) -> bool:
        if not self.control_redis or not job.user_chat_id or not tracker or not tracker.message_id:
            return False
        try:
            pipe = self.control_redis.pipeline(transaction=True)
            pipe.set(
                f"queue_msg:{job.task_id}",
                f"{job.user_chat_id}:{tracker.message_id}",
                ex=24 * 60 * 60, nx=True,
            )
            pipe.set(
                f"queue_msg_ref_state:{job.task_id}",
                "stored",
                ex=QUEUE_MSG_REF_STATE_TTL_SECONDS,
            )
            pipe.get(f"queue_msg:{job.task_id}")
            results = await pipe.execute()
            if results and not results[0]:
                chat, message = results[2].split(":", 1)
                if int(chat) == job.user_chat_id and int(message) > 0:
                    await tracker.adopt_message(int(message))
            return True
        except Exception as exc:
            logger.debug("Не удалось сохранить progress message для task_id=%s: %s", job.task_id, exc)
            return False

    # psutil-снимок имеет TTL: log_memory_usage вызывается 4× за job
    # (START/DONE/FAILED/ERROR), а psutil.virtual_memory() + cpu_percent — sync
    # syscalls в event loop. Кэш сглаживает burst при коротких jobs.
    _PSUTIL_CACHE_TTL_SECONDS: float = 5.0

    @staticmethod
    def _read_cgroup_memory() -> Optional[tuple[int, int]]:
        """Return (usage, limit) for cgroup v2/v1, or None outside a limited cgroup."""
        candidates = (
            (Path("/sys/fs/cgroup/memory.current"), Path("/sys/fs/cgroup/memory.max")),
            (Path("/sys/fs/cgroup/memory/memory.usage_in_bytes"),
             Path("/sys/fs/cgroup/memory/memory.limit_in_bytes")),
        )
        for usage_path, limit_path in candidates:
            try:
                usage_raw = usage_path.read_text(encoding="ascii").strip()
                limit_raw = limit_path.read_text(encoding="ascii").strip()
                if limit_raw == "max":
                    continue
                usage, limit = int(usage_raw), int(limit_raw)
                # v1 may report a huge sentinel value when unlimited.
                if usage >= 0 and 0 < limit < (1 << 60):
                    return usage, limit
            except (OSError, ValueError):
                continue
        return None

    def log_memory_usage(self, stage: str) -> None:
        try:
            cache = getattr(self, "_psutil_snapshot", None)
            now = time.monotonic()
            if cache is None or now - cache[0] >= self._PSUTIL_CACHE_TTL_SECONDS:
                mem = psutil.virtual_memory()
                cpu_percent = psutil.cpu_percent(interval=None)
                cache = (now, mem.percent, mem.available / 1024 / 1024, cpu_percent)
                self._psutil_snapshot = cache
            _, mem_percent, mem_avail_mb, cpu_percent = cache
            cgroup = self._read_cgroup_memory()
            if cgroup:
                used, limit = cgroup
                percent = used * 100 / limit
                logger.info(
                    "📊 Resource usage [%s]: cgroup memory %.1f%% (%d/%d MB), "
                    "host memory %s%% (%0.fMB free), CPU %s%%",
                    stage, percent, used / 1024 / 1024, limit / 1024 / 1024,
                    mem_percent, mem_avail_mb, cpu_percent,
                )
                return
            logger.info(
                f"📊 Resource usage [{stage}]: "
                f"Memory {mem_percent}% ({mem_avail_mb:.0f}MB free), "
                f"CPU {cpu_percent}%"
            )
        except Exception as e:
            logger.warning(f"Could not get resource stats: {e}")

    def _note_terminal_result(self, task_id: str) -> None:
        state = self._job.timeout
        if state is not None and state["task_id"] == task_id:
            state["terminal"] = True

    async def _cleanup_job(self, job: ExportRequest) -> None:
        await self.clear_active_export(job.user_id, job.task_id)
        await self.clear_active_processing_job(job.task_id)
        await self.clear_heartbeat(job.task_id)
        await self._redis_ops.safe_delete_if_value(
            f"job:sending:{job.task_id}", job.task_id, on_error_level="debug"
        )

    async def _try_finalize_cancelled_job(self, job: ExportRequest) -> bool:
        """Commit the terminal state and event, resolving an ambiguous Redis reply."""
        try:
            finalized = await self.queue_consumer.mark_job_cancelled(job.task_id, job.user_id)
        except Exception as mark_err:
            logger.warning("Failed to finalize cancelled job %s: %s", job.task_id, mark_err)
            finalized = False
        if not finalized:
            # Redis may have committed the Lua transaction and lost only its
            # response. Confirm from the durable event marker before deciding
            # whether the task can be reported as cancelled.
            try:
                finalized = await self.queue_consumer.is_job_cancelled(job.task_id)
            except Exception as check_err:
                logger.warning(
                    "Could not verify cancellation commit for %s: %s",
                    job.task_id,
                    check_err,
                )
        if not finalized:
            # Keep cancel_export and staging intact. The live worker retries in
            # the background; if it exits first, restart recovery sees the same
            # request and retries before any export work resumes.
            logger.warning(
                "Cancellation finalization for %s is not durable yet; "
                "leaving the request pending for retry",
                job.task_id,
            )
            return False
        self._note_terminal_result(job.task_id)
        try:
            await self._cleanup_job(job)
        except Exception as cleanup_err:
            logger.warning("Cleanup failed for cancelled %s: %s", job.task_id, cleanup_err)
        return True

    async def _finalize_cancelled_job(self, job: ExportRequest) -> bool:
        """Only confirm durable cancellation; keep retrying transient Redis failures."""
        if await self._try_finalize_cancelled_job(job):
            self._pending_cancel_finalizations.pop(job.task_id, None)
            return True

        self._pending_cancel_finalizations[job.task_id] = job
        if self.running and (
            self._cancel_finalization_retry_task is None
            or self._cancel_finalization_retry_task.done()
        ):
            self._cancel_finalization_retry_task = asyncio.create_task(
                self._retry_pending_cancel_finalizations(),
                name="retry-cancel-finalizations",
            )
        return False

    async def _retry_pending_cancel_finalizations(self) -> None:
        """Retry staged cancellations without blocking queue processing or user replies."""
        delay = max(0.05, self._CANCEL_FINALIZATION_RETRY_INTERVAL_SECONDS)
        try:
            while self.running and self._pending_cancel_finalizations:
                await asyncio.sleep(delay)
                for task_id, job in list(self._pending_cancel_finalizations.items()):
                    if not self.running:
                        break
                    if await self._try_finalize_cancelled_job(job):
                        self._pending_cancel_finalizations.pop(task_id, None)
                delay = min(delay * 2, 30.0)
        except asyncio.CancelledError:
            raise
        finally:
            self._cancel_finalization_retry_task = None
            # A new pending item can race with task exit after the loop condition.
            if self.running and self._pending_cancel_finalizations:
                self._cancel_finalization_retry_task = asyncio.create_task(
                    self._retry_pending_cancel_finalizations(),
                    name="retry-cancel-finalizations",
                )

    async def _alert_account_mode(self, mode, primary, fallback):
        if not settings.TELEGRAM_BOT_TOKEN or not settings.ADMIN_TG_ID:
            return
        import httpx
        title = {"primary": "🟢 Основной аккаунт снова доступен",
                 "fallback": "🟡 Экспорт переведён на резервный аккаунт",
                 "maintenance": "🔴 Экспорт временно приостановлен",
                 "fallback_invalid": "⚠️ Резервная Telegram-сессия отозвана"}[mode]
        lines = [title]
        for name, delay in (("Основной", primary), ("Резерв", fallback)):
            if delay:
                end = datetime.now(timezone.utc) + timedelta(milliseconds=delay, hours=3)
                lines.append(f"{name} до {end:%d.%m %H:%M:%S} МСК")
        try:
            async with httpx.AsyncClient(timeout=5) as client:
                response = await client.post(
                    f"https://api.telegram.org/bot{settings.TELEGRAM_BOT_TOKEN}/sendMessage",
                    json={"chat_id": settings.ADMIN_TG_ID, "text": "\n".join(lines)})
                response.raise_for_status()
        except Exception as exc:
            logger.warning("Account transition notice failed (%s)", type(exc).__name__)

    async def _alert_admin_session_invalid(self) -> None:
        """Уведомляет администратора о невалидной MTProto-сессии напрямую через
        Bot API (httpx). Не зависит от Pyrogram и MTProto. Никогда не бросает —
        не должна задерживать переход к ожиданию. Молча проглатывает любую ошибку."""
        if not settings.TELEGRAM_BOT_TOKEN or not settings.ADMIN_TG_ID:
            logger.warning("Cannot alert admin: TELEGRAM_BOT_TOKEN or ADMIN_TG_ID not set")
            return
        try:
            import httpx
            url = f"https://api.telegram.org/bot{settings.TELEGRAM_BOT_TOKEN}/sendMessage"
            text = (
                f"⚠️ TELEGRAM_SESSION_STRING невалидна на {settings.WORKER_NAME}.\n"
                f"Worker не принимает экспорты. Обновите session string и перезапустите его."
            )
            async with httpx.AsyncClient(timeout=5.0) as client:
                await client.post(url, json={"chat_id": settings.ADMIN_TG_ID, "text": text})
        except Exception as e:
            logger.warning(f"Failed to alert admin about SESSION_INVALID: {_safe_err(e)}")

    async def _setup_processing(self, job: ExportRequest) -> bool:
        """Маркирует job как processing + обновляет active_export + ранний cancel-check.

        Returns:
            True если job отменена и обработка должна прерваться (caller вернёт True).
            False если можно продолжать.
        """
        # A committed cancellation removes the staging payload in the same Redis
        # transaction as its terminal marker. This guard also blocks a duplicate
        # delivery from resuming if the original worker lost the EXEC reply.
        if self.control_redis and (await self.queue_consumer.is_job_cancelled(job.task_id)) is True:
            logger.info("🛑 Job %s already has a durable cancellation marker", job.task_id)
            await self._finalize_cancelled_job(job)
            return True

        await self.queue_consumer.mark_job_processing(job.task_id)
        await self.set_active_processing_job(job.task_id)
        await self.heartbeat(job.task_id, stage="start")
        # Обновляем active_export чтобы /cancel работал даже после OOM-рестарта.
        # Java-бот ставит этот ключ при постановке в очередь (TTL 60 мин), но после
        # OOM-рестарта воркер восстанавливает задачу из staging — без обновления ключ
        # может истечь и /cancel вернёт "Нет активного экспорта".
        if job.user_id and job.source != "subscription":
            await self._redis_ops.safe_set_if_absent_or_same(
                RedisKeys.active_export(job.user_id), job.task_id, ex=3600,
                blocked_by_key=f"cancel_export:{job.task_id}",
            )

        if await self.is_cancelled(job.task_id):
            logger.info(f"🛑 Job {job.task_id} отменена до начала обработки")
            await self._finalize_cancelled_job(job)
            return True
        return False

    async def _verify_and_normalize_chat(
        self, job: ExportRequest
    ) -> tuple[bool, ExportRequest, Optional[dict], Optional[str]]:
        """Verify access + send-failed-если-нет + canonical mapping + topic name.

        Returns:
            (access_ok, possibly-normalized job, chat_info|None, topic_name|None).
            Если access_ok=False — caller возвращает True (failed-ответ уже отправлен).
        """
        accessible, chat_info, error_reason = await self._reader.verify_and_get_info(
            job.chat_id,
            is_cancelled_fn=self._make_cancel_checker(job.task_id),
        )
        if not accessible:
            if (error_reason == "SESSION_INVALID" and self.router
                    and getattr(self._reader, "account_index", 0) == 1):
                raise InvalidTelegramSession("fallback Telegram authorization is invalid")
            error_messages = {
                "CHANNEL_PRIVATE": f"Канал {job.chat_id} приватный. Аккаунт worker-а должен быть участником.",
                "USERNAME_NOT_FOUND": f"Username {job.chat_id} не найден. Проверьте правильность.",
                "ADMIN_REQUIRED": f"Для экспорта чата {job.chat_id} нужны права администратора.",
                "CHAT_NOT_ACCESSIBLE": (
                    f"Нет доступа к чату {job.chat_id}. "
                    f"Попробуйте отправить ссылку (t.me/...) вместо выбора через кнопку, "
                    f"или убедитесь что аккаунт worker-а — участник чата."
                ),
                "SESSION_INVALID": (
                    "Сессия Telegram worker-а истекла или заблокирована. "
                    "Необходимо пересоздать TELEGRAM_SESSION_STRING."
                ),
                "FLOOD_RESTRICTED": (
                    "Аккаунт worker-а временно ограничен Telegram (flood). "
                    "Попробуйте позже."
                ),
                "PRIVATE_CHAT_FORBIDDEN": (
                    "Экспорт приватных чатов, личных диалогов и приватных каналов недоступен"
                ),
                "PUBLIC_CHAT_REQUIRED": (
                    "⛔ Экспорт доступен только для публичных групп, супергрупп и каналов "
                    "с username. Приватные чаты без публичного @username не экспортируются."
                ),
                "UNKNOWN": (
                    f"Не удалось получить доступ к чату {job.chat_id}. "
                    f"Проверьте логи worker-а для подробностей."
                ),
            }
            error = error_messages.get(error_reason, f"No access to chat {job.chat_id}")
            error_code = error_reason or "CHAT_NOT_ACCESSIBLE"
            logger.error(f"❌ {error} (reason: {error_reason})")
            async with self._failure_notice_guard(job) as notify:
                if await self._record_delivery_failure(job, error, count_failure=False, defer=not notify):
                    await self.java_client.send_response(
                        self._failure_payload(job, error, error_code)
                    )
            # SESSION_INVALID means the configured MTProto session is no longer valid.
            # Do not recover from Redis: MTProto session strings are bearer credentials
            # and must not be read from the shared queue/status database.
            if error_reason == "SESSION_INVALID":
                self.session_invalid = True
                await self._redis_ops.safe_set("worker:session_invalid", "1", ex=60)
                await self._alert_admin_session_invalid()
                logger.critical(
                    "SESSION_INVALID — worker is idling until its configured session is refreshed"
                )

            return False, job, None, None

        if chat_info:
            logger.info(f"  Chat: {chat_info.get('title')} (type: {chat_info.get('type')})")

            chat_type = chat_info.get("type", "")
            _ALLOWED_CHAT_TYPES = {"group", "supergroup", "channel"}
            if chat_type not in _ALLOWED_CHAT_TYPES:
                error = (
                    f"⛔ Экспорт недоступен: чат имеет тип '{chat_type}'. "
                    f"Бот работает только с группами, супергруппами и каналами. "
                    f"Личные переписки и боты экспортировать нельзя."
                )
                error_code = "CHAT_PRIVATE"
            elif (
                    chat_info.get("is_bot")
                    or chat_info.get("is_self")
                    or ("username" in chat_info and not chat_info.get("username"))
            ):
                error = (
                    "⛔ Экспорт недоступен: чат должен быть публичной группой, "
                    "супергруппой или каналом с username. "
                    "Приватные чаты без публичного @username не экспортируются."
                )
                error_code = "PUBLIC_CHAT_REQUIRED"
            else:
                error = None
                error_code = None

            if error:
                logger.warning(
                    f"⛔ Blocked export of {chat_type!r} chat {job.chat_id} "
                    f"for user {job.user_id}: {error_code}"
                )
                async with self._failure_notice_guard(job) as notify:
                    if await self._record_delivery_failure(job, error, count_failure=False, defer=not notify):
                        await self.java_client.send_response(
                            self._failure_payload(job, error, error_code)
                        )
                return False, job, None, None

            # Нормализуем chat_id до канонического числового ID.
            canonical_id = chat_info.get("id")
            original_chat_input = job.chat_id
            if canonical_id and canonical_id != job.chat_id:
                logger.info(f"  Normalizing chat_id: {job.chat_id!r} → {canonical_id}")
                job = job.model_copy(update={"chat_id": canonical_id})
            # Сохраняем оба маппинга одним pipeline. Не глотаем исключения молча —
            # WARN в логах для SRE, экспорт не блокируется.
            if self.control_redis and canonical_id:
                try:
                    pipe = self.control_redis.pipeline(transaction=True)
                    pipe.set(RedisKeys.canonical(original_chat_input), str(canonical_id), ex=86400 * 30)
                    chat_username = chat_info.get("username")
                    if chat_username:
                        pipe.set(RedisKeys.canonical(canonical_id), chat_username, ex=86400 * 30)
                    chat_type = chat_info.get("type")
                    if chat_type:
                        pipe.set(RedisKeys.canonical_type(canonical_id), chat_type, ex=86400 * 30)
                    await pipe.execute()
                except Exception as canonical_err:
                    logger.warning(
                        f"Failed to write canonical mapping for chat "
                        f"{original_chat_input!r} → {canonical_id}: {canonical_err}"
                    )

        topic_name = None
        if job.topic_id:
            topic_name = await self._reader.get_topic_name(job.chat_id, job.topic_id)
            if topic_name:
                logger.info(f"  Topic: {topic_name} (id={job.topic_id})")
        return True, job, chat_info, topic_name

    def _mark_direct_cache_eligible_if_context_ready(self, msg_count: int) -> None:
        self._job.direct = bool(
            self.message_cache
            and self.message_cache.enabled
            and msg_count > 0
            and self._job.cache_context
        )

    async def _run_cache_aware_export(
        self, job: ExportRequest, topic_name: Optional[str]
    ) -> Optional[tuple[int, AsyncGenerator]]:
        """Cache-route + fallback. Cancel-проверки между стадиями.

        Returns:
            (msg_count, messages_iter) или None если job отменена (caller вернёт True).
        """
        has_date_filter = job.from_date is not None or job.to_date is not None
        messages_for_send = None
        msg_count = 0
        cache_was_tried = False
        self._job.cached = False
        self._job.direct = False
        self._job.cache_context = None

        if self.message_cache and self.message_cache.enabled:
            cache_was_tried = True
            result = None
            if has_date_filter:
                start, end = self._date_bounds(job)
                # The day cache cannot guarantee an exact partial-day snapshot.
                if (job.period_preset or ((start is None or start.time().isoformat() == "00:00:00") and (
                    end is None or end.time().isoformat() == "23:59:59"
                ))) and not job.limit and not job.offset_id:
                    result = await self._export_with_date_cache(job, topic_name)
            elif not (job.limit or job.offset_id):
                result = await self._export_with_id_cache(job, topic_name)
            if result is not None:
                self._job.cached = True
                msg_count, messages_for_send = result
                self._mark_direct_cache_eligible_if_context_ready(msg_count)

        # Если кэш вернул None — сначала проверяем отмену (не гоним в fallback зря)
        if messages_for_send is None and cache_was_tried:
            if await self.is_cancelled(job.task_id):
                logger.info(f"🛑 Job {job.task_id} отменена после cache path")
                await self._finalize_cancelled_job(job)
                return None

        # Fallback: кэш отключён или cache path завершился с ошибкой (не отменой)
        if messages_for_send is None:
            if await self.is_cancelled(job.task_id):
                logger.info(f"🛑 Job {job.task_id} отменена перед fallback")
                await self._finalize_cancelled_job(job)
                return None
            fallback_result = await self._fetch_all_messages(job, topic_name)
            if fallback_result is None:
                # _fetch_all_messages возвращает None при отмене (после counting /
                # mid-stream). Финализацию
                # очереди/staging делаем здесь — иначе `job:processing`, `staging:*`
                # и payload в staging-list остаются висеть до JOB_MARKER_TTL,
                # и recover_staging_jobs на рестарте вернёт отменённый job в очередь.
                if await self.is_cancelled(job.task_id):
                    logger.info(f"🛑 Job {job.task_id} отменена внутри fallback fetch")
                await self._finalize_cancelled_job(job)
                return None
            msg_count, messages_for_send = fallback_result
            self._mark_direct_cache_eligible_if_context_ready(msg_count)
            if self.message_cache and self.message_cache.enabled:
                await self.message_cache.evict_if_needed()

        # Финальная проверка отмены перед отправкой в Java
        if await self.is_cancelled(job.task_id):
            logger.info(f"🛑 Job {job.task_id} отменена перед отправкой результата")
            close_iterator = getattr(messages_for_send, "aclose", None)
            if callable(close_iterator):
                await close_iterator()
            await self._finalize_cancelled_job(job)
            return None

        return msg_count, messages_for_send

    @staticmethod
    def _date_bounds(job: ExportRequest):
        start = ensure_utc(datetime.fromisoformat(job.from_date)) if job.from_date else None
        end = ensure_utc(datetime.fromisoformat(job.to_date)) if job.to_date else None
        if end is not None and len(job.to_date) == 10:
            end += timedelta(days=1, seconds=-1)
        if start is not None and end is not None and start > end:
            raise ValueError("Invalid export date range")
        return start, end

    async def _covers_history(self, job: ExportRequest) -> bool:
        if job.limit or job.offset_id or job.keywords or job.exclude_keywords:
            return False
        start, end = self._date_bounds(job)
        if start is None and end is None:
            return True
        if job.source != "bot":
            return False
        # The upper bound of a quick range is its request-time snapshot.
        excluded_after = None if job.period_preset else end
        try:
            return await asyncio.wait_for(
                self._reader.no_history_outside(
                    job.chat_id, job.topic_id, start, excluded_after,
                ),
                timeout=2.0,
            ) is True
        except _FLOOD_WAIT_ERRORS:
            raise
        except Exception:
            return False

    async def _remember_confirmed_delivery(
        self, job: ExportRequest, messages_count: int, bytes_count: Optional[int],
        pending_ack_id: Optional[str] = None,
    ) -> dict:
        receipt = {"messages_count": messages_count, "bytes_count": bytes_count}
        if pending_ack_id is not None:
            receipt["pending_ack_id"] = pending_ack_id
        return await self._remember_terminal_result(job, receipt)

    async def _remember_terminal_result(
        self, job: ExportRequest, receipt: dict, *, notify_on_recovery: bool = False, denied: bool = False,
    ) -> dict:
        receipt["job"] = job.model_dump(include={
            "task_id", "user_id", "chat_id", "topic_id", "source", "subscription_id",
        })
        if notify_on_recovery and job.user_chat_id == job.user_id and is_interactive_export_task(job.task_id):
            # Only the owner's private bot chat is eligible for a deferred notice.
            receipt["job"].update(user_chat_id=job.user_id, language=job.language)
        # Terminal events may be published after a restart, long after the
        # original subscription window. Old receipts simply omit this field.
        if job.to_date is not None:
            receipt["job"]["to_date"] = job.to_date
        self._note_terminal_result(job.task_id)
        self._pending_deliveries[job.task_id] = receipt
        if self._delivery_journal:
            try:
                # Persist only stable failure categories, never exception or
                # notification text. The live attempt retains its UI detail.
                durable = receipt
                if "error" in receipt:
                    durable = {
                        "job": receipt["job"],
                        "failure_code": "ACCESS_DENIED" if denied else {
                            "Export timed out": "TIMEOUT",
                            "Failed to deliver export": "DELIVERY_FAILED",
                            "Telegram did not confirm the empty subscription notification": "EMPTY_FAILED",
                        }.get(receipt["error"], "EXPORT_FAILED"),
                    }
                await complete_checkpoint(asyncio.to_thread(self._delivery_journal.store, job.task_id, durable))
            except Exception:
                logger.exception("Could not persist terminal result %s locally", job.task_id)
        return receipt

    async def _commit_confirmed_delivery(self, job: ExportRequest, receipt: dict) -> bool:
        try:
            failed = "error" in receipt or "failure_code" in receipt
            if failed:
                reason = receipt.get("error") or {
                    "ACCESS_DENIED": "Access denied",
                    "TIMEOUT": "Export timed out",
                    "DELIVERY_FAILED": "Failed to deliver export",
                    "EMPTY_FAILED": "Telegram did not confirm the empty subscription notification",
                }.get(receipt.get("failure_code"), "Export failed")
                try:
                    finalized = await self.queue_consumer.mark_job_failed(
                        job.task_id, reason, job.subscription_id, job.user_id, job=job,
                    )
                except CancellationRequested:
                    receipt["cancelled"] = True
                    # Staging and cancel_export still own the task. Retire the
                    # superseded failure before a cancellation ACK can be lost.
                    if self._delivery_journal:
                        await complete_checkpoint(asyncio.to_thread(self._delivery_journal.remove, job.task_id))
                    self._pending_deliveries.pop(job.task_id, None)
                    return await self._finalize_cancelled_job(job)
            else:
                if "pending_ack_id" in receipt:
                    if not self._delivery_journal:
                        return False

                    async def restore_ack():
                        await asyncio.to_thread(
                            self._delivery_journal.store_scheduled_ack,
                            job.task_id, job.user_id, receipt["pending_ack_id"], receipt=receipt,
                        )
                        del receipt["pending_ack_id"]

                    await complete_checkpoint(restore_ack())
                finalized = await self.queue_consumer.mark_job_completed(
                    job.task_id, bot_user_id=job.user_id, subscription_id=job.subscription_id,
                    messages_count=receipt["messages_count"], bytes_count=receipt["bytes_count"],
                    retry_existing=True, job=job,
                )
            if not finalized:
                logger.warning("Terminal result %s is awaiting Redis finalization", job.task_id)
                return False
            await self._cleanup_job(job)
            if self._delivery_journal:
                await complete_checkpoint(asyncio.to_thread(self._delivery_journal.remove, job.task_id))
        except Exception:
            logger.exception("Could not finalize terminal result %s", job.task_id)
            return False
        self._pending_deliveries.pop(job.task_id, None)
        if not failed:
            self.jobs_processed += 1
            self.log_memory_usage("JOB_DONE")
        return True

    async def _resume_confirmed_deliveries(self) -> None:
        for receipt in list(self._pending_deliveries.values()):
            job = ExportRequest.model_validate(receipt["job"])
            notify = (
                ("error" in receipt or "failure_code" in receipt)
                and job.user_chat_id and job.user_chat_id == job.user_id and is_interactive_export_task(job.task_id)
            )
            # Fence late cards before publishing the event. Keep the receipt on
            # Redis errors until we know which notification path is available.
            async with self._failure_notice_guard(job) if notify else nullcontext(True) as fenced:
                if not fenced:
                    continue
                has_card = await self._has_interactive_failure_card(job) if notify else False
                if has_card is None:
                    continue
                if not await self._commit_confirmed_delivery(job, receipt) or receipt.get("cancelled"):
                    continue
                if receipt.get("count_failure"):
                    self.jobs_failed += 1
                if not notify or has_card:
                    continue
                # The journal is drained before the regular client starts.
                client = self.java_client or JavaBotClient()
                client.bot_rate_redis = self.control_redis
                try:
                    timeout = receipt.get("error") == "Export timed out" or receipt.get("failure_code") == "TIMEOUT"
                    await client.notify_user_failure(
                        job.user_chat_id, job.task_id, "Export failed",
                        error_code="TIMEOUT" if timeout else None, language=job.language,
                    )
                finally:
                    if self.java_client is None:
                        await client.aclose()

    async def _send_completed_result(
        self,
        job: ExportRequest,
        msg_count: int,
        messages_for_send,
        chat_info: Optional[dict],
    ) -> bool:
        """Отправка результата в Java + mark_completed/failed + counters."""
        chat_title = chat_info.get('title') if chat_info else None
        chat_username = chat_info.get('username') if chat_info else None

        empty_subscription = job.source == "subscription" and msg_count == 0

        if msg_count == 0:
            logger.info(
                f"ℹ️ Job {job.task_id}: 0 messages in selected period — "
                f"notifying user without Java round-trip"
            )
        # Heartbeat перед Java-стадией: fetch закончен, cancel-poll больше
        # не тикает, а /api/convert на 300k сообщений может жить минутами.
        await self.heartbeat(job.task_id, stage="convert")
        payload = SendResponsePayload(
                language=job.language,
                task_id=job.task_id,
                status="completed",
                period_preset=job.period_preset,
                complete_history=await self._covers_history(job) if msg_count else False,
                messages=messages_for_send,
                actual_count=msg_count,
                user_chat_id=job.user_chat_id,
                chat_title=chat_title,
                chat_username=chat_username,
                from_date=job.from_date,
                to_date=job.to_date,
                keywords=job.keywords,
                exclude_keywords=job.exclude_keywords,
                preserve_links=job.preserve_links,
                subscription_id=job.subscription_id,
                user_id=job.user_id,
                source=job.source,
                chat_id=job.chat_id,
                topic_id=job.topic_id,
                limit=job.limit,
                offset_id=job.offset_id,
                recovery_id=job.recovery_id,
        )
        direct_cache_export = bool(
            settings.WORKER_DIRECT_CACHE_EXPORT
            and self._job.direct
            and self.message_cache
            and self.message_cache.enabled
            and msg_count > 0
        )
        direct_bytes_count = None
        receipt = None
        # No more account RPCs (including the history check) after this point.
        if self._job.cached and job.source != "subscription":
            await self._release_reader(job.task_id)

        async def before_scheduled_wait() -> None:
            # Date-bounded TXT files are private, never saved as full artifacts.
            if job.from_date or job.to_date:
                await self._job.cache_scope.aclose()
            await self._release_reader(job.task_id)
            await self.heartbeat(job.task_id, stage="convert")

        async def before_delivery() -> None:
            if not await self._claim_result_send(job):
                if await self.is_cancelled(job.task_id):
                    raise ExportCancelled("cancelled before Telegram delivery")
                raise RuntimeError(f"Could not claim result-send stage for {job.task_id}")
            if not self.control_redis:
                return
            # Once delivery can start, recovery must never automatically resend.
            # Give staging metadata the same lifetime first: missing or expiring
            # metadata routes to review even after the delivery marker expires.
            await self.control_redis.expire(
                f"staging:meta:{job.task_id}", self._DELIVERY_STARTED_TTL_SECONDS
            )
            await self.control_redis.set(
                f"job:delivery-started:{job.task_id}", job.task_id,
                ex=self._DELIVERY_STARTED_TTL_SECONDS,
            )
            await self.heartbeat(job.task_id, stage="send")

        async def confirm_document(size: int) -> None:
            nonlocal receipt
            if receipt is None:
                receipt = await self._remember_confirmed_delivery(job, msg_count, size, payload._pending_ack_id)

        payload._before_scheduled_wait = before_scheduled_wait
        payload._before_delivery = before_delivery
        send_keepalive = asyncio.create_task(
            self._keep_result_send_claim_alive(job.task_id), name=f"export-leases-{job.task_id}"
        ) if self.control_redis else None
        try:
            with on_document_confirmed(confirm_document):
                if empty_subscription:
                    success = bool(job.user_chat_id) and await self.java_client.send_empty_export(
                        payload, subscription_title=chat_title or chat_username or str(job.chat_id),
                    )
                    payload.converted_bytes = 0
                elif direct_cache_export:
                    success, direct_bytes_count = await self.java_client.send_cached_response_direct(
                        payload,
                        cache=self.message_cache,
                        cache_context=self._job.cache_context,
                    )
                else:
                    success = await self.java_client.send_response(payload)
                if success and receipt is None:
                    receipt = await self._remember_confirmed_delivery(
                        job, msg_count,
                        direct_bytes_count if direct_cache_export else payload.converted_bytes,
                    )
        except DeliveryCheckUnavailable:
            # A prior part may already be visible in Telegram. Keep the
            # delivery fence and staging for review instead of recording a
            # terminal export failure or sending the remaining parts blindly.
            if self.queue_consumer:
                self.queue_consumer.recovery_pending = True
            logger.warning("Schedule check unavailable for %s; preserving delivery staging", job.task_id)
            return False
        except ScheduleCancelled:
            # The cancellation finalizer requires a durable request, even for
            # a schedule stopped through the dashboard rather than /cancel.
            await self.control_redis.set(f"cancel_export:{job.task_id}", "1",
                                         ex=self._DELIVERY_STARTED_TTL_SECONDS)
            await self._finalize_cancelled_job(job)
            return False
        except ExportCancelled:
            await self._finalize_cancelled_job(job)
            return False
        finally:
            payload._before_scheduled_wait = None
            payload._before_delivery = None
            if send_keepalive:
                send_keepalive.cancel()
                await asyncio.gather(send_keepalive, return_exceptions=True)

        if receipt is not None:
            logger.info("Telegram accepted export %s (%d messages)", job.task_id, msg_count)
            return await self._commit_confirmed_delivery(job, receipt)

        failure = (
            "Telegram did not confirm the empty subscription notification"
            if empty_subscription else "Failed to deliver export"
        )
        await self._record_delivery_failure(job, failure, notify_on_recovery=False)
        return True

    @asynccontextmanager
    async def _failure_notice_guard(self, job: ExportRequest):
        """Fence the interactive card while a separate failure notice is being sent."""
        manual = bool(job.user_chat_id and is_interactive_export_task(job.task_id))
        if not manual:
            yield True
            return
        redis = self.control_redis
        key = f"failure_notice_pending:{job.task_id}"
        try:
            if redis is None:
                raise RuntimeError("Redis unavailable")
            await redis.set(key, str(job.user_chat_id), ex=self._FAILURE_NOTICE_TTL_SECONDS)
        except Exception:
            # Recovery retries the fence before publishing the terminal event.
            logger.warning("Cannot fence failure notice for %s", job.task_id, exc_info=True)
            yield False
            return

        # A slow Telegram request or its 429 retry can outlast the crash timeout.
        async def renew_pending():
            while True:
                await asyncio.sleep(self._SEND_HEARTBEAT_INTERVAL_SECONDS)
                await self._redis_ops.safe_expire(key, self._FAILURE_NOTICE_TTL_SECONDS)

        heartbeat = asyncio.create_task(renew_pending())
        try:
            yield True
        finally:
            heartbeat.cancel()
            await asyncio.gather(heartbeat, return_exceptions=True)
            await self._redis_ops.safe_delete(key)

    async def _has_interactive_failure_card(self, job: ExportRequest) -> bool | None:
        """Return None if Redis cannot confirm whether there is a card."""
        if not job.user_chat_id or not is_interactive_export_task(job.task_id):
            return False
        if self.control_redis is None:
            return None
        try:
            # A pending send can still fail without ever publishing a reference.
            return bool(await self.control_redis.get(f"queue_msg:{job.task_id}"))
        except Exception:
            logger.warning("Cannot check queue card for %s", job.task_id, exc_info=True)
            return None

    async def _record_delivery_failure(
        self, job: ExportRequest, error: str, *, count_failure: bool = True,
        notify_on_recovery: bool = True, defer: bool = False,
    ) -> bool:
        logger.error("Export %s: %s", job.task_id, error)
        receipt = await self._remember_terminal_result(job, {"error": error}, notify_on_recovery=notify_on_recovery,
                                                 denied=not count_failure)
        # Without a fence there may be no card to update. Let recovery choose
        # the notification path before committing and removing the receipt.
        if defer:
            receipt["count_failure"] = count_failure
            return False
        finalized = await self._commit_confirmed_delivery(job, receipt)
        if receipt.get("cancelled"):
            return False
        if not finalized and is_interactive_export_task(job.task_id):
            # A cancellation may still win until Redis commits the outcome.
            receipt["count_failure"] = count_failure
            return False
        if count_failure:
            self.jobs_failed += 1
            self.log_memory_usage("JOB_FAILED")
        return True

    async def _handle_unexpected_error(self, job: ExportRequest, e: Exception) -> None:
        """Persist the outcome before attempting a best-effort notification."""
        logger.error(f"❌ Unexpected error in job {job.task_id}: {e}", exc_info=True)
        # Keep exception details in worker logs, not in Telegram or shared
        # Redis status events.
        error_text = "Export timed out" if isinstance(e, TimeoutError) else "Export failed"

        async with self._failure_notice_guard(job) as notify:
            if not await self._record_delivery_failure(job, error_text, defer=not notify):
                return
            await self._send_unexpected_failure(job, e, error_text)

    @staticmethod
    def _failure_payload(job: ExportRequest, error: str, code: Optional[str]) -> SendResponsePayload:
        # The same owner and schedule used for export must guard its failure notice.
        return SendResponsePayload(task_id=job.task_id, status="failed", messages=[], error=error,
                                   error_code=code, language=job.language, user_chat_id=job.user_chat_id,
                                   user_id=job.user_id, source=job.source, subscription_id=job.subscription_id)

    async def _send_unexpected_failure(self, job: ExportRequest, e: Exception, error_text: str) -> None:
        # Preferred path: send_response умеет нотифицировать юзера и cleanup.
        # Fallback к notify_user_failure если send_response сам упал (OOM/сеть/баг).
        notification_attempted = False
        if self.java_client:
            try:
                await self.java_client.send_response(
                    self._failure_payload(job, error_text, "TIMEOUT" if isinstance(e, TimeoutError) else None)
                )
                # A False result can mean a lost Telegram acknowledgement. Do not send twice.
                notification_attempted = True
            except Exception as notify_err:
                if job.source == "subscription":
                    # The call may have reached Telegram. Never retry a schedule as an unguarded private notice.
                    logger.warning("Scheduled failure notice unconfirmed for %s", job.task_id, exc_info=True)
                    return
                logger.error(
                    f"send_response failed during error handling for "
                    f"{job.task_id}: {notify_err}. Falling back to direct "
                    f"user notification.",
                    exc_info=True,
                )

        if not notification_attempted and self.java_client and job.user_chat_id:
            try:
                await self.java_client.notify_user_failure(
                    job.user_chat_id, job.task_id, error_text,
                    error_code="TIMEOUT" if isinstance(e, TimeoutError) else None,
                    **({"language": job.language} if job.language else {}),
                )
            except Exception as fallback_err:
                logger.error(
                    f"Direct notify_user_failure also failed for "
                    f"{job.task_id}: {fallback_err}"
                )


    async def initialize(self) -> bool:
        try:
            logger.info("🚀 Initializing Export Worker...")

            logger.info("1️⃣  Connecting to Redis queue...")
            self.queue_consumer = await create_queue_consumer()

            # два отдельных клиента — разные decode_responses
            _redis_kwargs = dict(
                host=settings.REDIS_HOST,
                port=settings.REDIS_PORT,
                db=settings.REDIS_DB,
                password=settings.REDIS_PASSWORD,
                socket_timeout=10,
                socket_connect_timeout=5,
            )
            # control_redis — строки (cancel, active_export, canonical mappings)
            self.control_redis = aioredis.Redis(
                decode_responses=True,
                **_redis_kwargs,
            )

            journal_path = Path(settings.CACHE_DB_PATH).with_name("delivery-finalizations.db")
            self._delivery_journal = DeliveryJournal(journal_path)
            self._pending_deliveries.update(self._delivery_journal.pending())
            await self._resume_confirmed_deliveries()
            if self._pending_deliveries:
                raise RuntimeError("Unable to finalize confirmed deliveries before staging recovery")
            recovered = await self.queue_consumer.recover_staging_jobs()
            if recovered:
                logger.info("Recovered %d orphaned jobs for reprocessing", recovered)

            logger.info("2️⃣  Connecting to Telegram API...")
            try:
                async with asyncio.timeout(60):
                    if settings.TELEGRAM_SESSION_STRING:
                        self.router = AccountRouter(self.control_redis, self._alert_account_mode)
                        await self.router.prepare()
                    else:
                        self.telegram_client = await create_telegram_client()
            except InvalidTelegramSession:
                self.session_invalid = True
                await self._redis_ops.safe_set("worker:session_invalid", "1", ex=60)
                await self._alert_admin_session_invalid()
                logger.critical("Telegram authorization is invalid; worker will not claim jobs")
                return True

            logger.info("3️⃣  Connecting to Java Bot API...")
            self.java_client = await create_java_client()

            self.java_client.delivery_receipt = self._record_delivery_receipt
            self.java_client.delivery_receipt_lookup = self._find_delivery_receipt
            self.java_client.bot_rate_redis = self.control_redis
            self.java_client.scheduled_ack_journal = self._delivery_journal
            if self.telegram_client:
                self.telegram_client.redis_client = self.control_redis

            logger.info("4️⃣  Initializing message cache (SQLite)...")
            self.message_cache = MessageCache(
                db_path=settings.CACHE_DB_PATH,
                max_disk_bytes=int(settings.CACHE_MAX_DISK_GB * 1024 ** 3),
                max_messages_per_chat=settings.CACHE_MAX_MESSAGES_PER_CHAT,
                ttl_seconds=settings.CACHE_TTL_SECONDS,
                enabled=settings.CACHE_ENABLED,
            )
            # Attach Redis before initialize so a canonical cache migration can
            # remove stale cache:ranges hints after its SQLite commit.
            self.message_cache.redis_client = self.control_redis
            await self.message_cache.initialize()
            # Publish cache:ranges:{chat_id} в Redis после каждого store_messages —
            # Java isLikelyCached() читает этот ключ для Express queue routing.
            logger.info(
                f"  Cache: enabled={settings.CACHE_ENABLED}, "
                f"db={settings.CACHE_DB_PATH}, "
                f"max_disk={settings.CACHE_MAX_DISK_GB}GB"
            )

            logger.info("✅ All components initialized successfully")
            return True

        except Exception as e:
            logger.error(f"❌ Initialization failed: {e}")
            await self.cleanup()
            return False

    async def _notify_recovery_review_failures(self) -> None:
        """Fail and notify safe-to-retry-exhausted jobs; leave delivery ambiguity fenced."""
        if not self.queue_consumer or not self.queue_consumer.redis_client or not self.java_client:
            return
        redis_client = self.queue_consumer.redis_client
        review_key = f"recovery:review:meta:{self.queue_consumer.queue_name}_recovery_review"
        try:
            offset = self._review_scan_offset
            records = await redis_client.lrange(review_key, offset, offset + 99)
            self._review_scan_offset = offset + len(records) if len(records) == 100 else 0
        except Exception as exc:
            logger.warning("Could not read recovery review records: %s", exc)
            return

        for raw_record in records:
            try:
                record = json.loads(raw_record)
                if record.get("reason") != "max_recovery_attempts_exceeded":
                    continue
                job = ExportRequest.model_validate_json(record["payload"])
                marker = f"recovery:review:notified:{job.task_id}"
                state = await redis_client.get(marker)
                # A newer entry extends the list TTL, not this job's review period.
                if state == "1" or not await redis_client.exists(f"recovery:review:blocked:{job.task_id}"):
                    continue
                reason = "Export stopped after repeated worker failures. Please submit it again."
                # A finalized interactive card may already have shown its fallback.
                async with self._failure_notice_guard(job) as fenced:
                    if state != "finalized":
                        try:
                            if not await self.queue_consumer.mark_job_failed(
                                job.task_id, reason, job.subscription_id, job.user_id, job=job,
                            ):
                                continue
                        except CancellationRequested:
                            if await self._finalize_cancelled_job(job):
                                await redis_client.set(marker, "1", ex=RECOVERY_REVIEW_TTL_SECONDS)
                            continue
                        await self._cleanup_job(job)
                        if job.user_chat_id:
                            # Keep retries of the notice separate from job finalization.
                            await redis_client.set(marker, "finalized", ex=RECOVERY_REVIEW_TTL_SECONDS)
                    if not fenced:
                        continue
                    has_card = await self._has_interactive_failure_card(job)
                    if has_card is None:
                        continue
                    notify = not (has_card and state == "finalized")
                    if notify and job.user_chat_id:
                        if job.source == "subscription":
                            try:
                                sent = await self.java_client.notify_scheduled_failure(job, reason, "RECOVERY_EXHAUSTED")
                            except ScheduleCancelled:
                                # This run no longer owns a notice. Retire it; never replay after resume.
                                sent = True
                            except DeliveryCheckUnavailable:
                                continue  # retry only the notice after the schedule service recovers
                        else:
                            sent = await self.java_client.notify_user_failure(
                                job.user_chat_id, job.task_id, reason, "RECOVERY_EXHAUSTED",
                                **({"language": job.language} if job.language else {}),
                            )
                        if not sent and not has_card:
                            continue
                        # A pending card will provide a fallback after the fence is released.
                    await redis_client.set(marker, "1", ex=RECOVERY_REVIEW_TTL_SECONDS)
            except Exception as exc:
                logger.warning("Could not notify recovery review job: %s", exc)

    async def _review_recovery_queue(self) -> None:
        while self.running:
            await self._notify_recovery_review_failures()
            await asyncio.sleep(60)

    async def process_job(self, job: ExportRequest) -> bool:
        # Independent of cache_scope: the read lease can end before upload does.
        with export_workspace_scope(settings.EXPORT_TEMP_DIR):
            return await self._process_job(job)

    async def _maintenance(self, job, wait_ms):
        if job.source == "subscription":
            await self.queue_consumer.defer_subscription(job.task_id)
            await self._cleanup_job(job)
            return True
        async with self._failure_notice_guard(job) as notify:
            if await self._record_delivery_failure(job, "Maintenance", count_failure=False, defer=not notify):
                await self.java_client.send_response(
                    self._failure_payload(job, str((wait_ms + 999) // 1000), "MAINTENANCE"))
        return True

    async def _pause_reader(self, job, error):
        index = self._reader.account_index
        # A guarded invoke already recorded the original wait. A synthetic
        # exception from the guard must not extend it on every concurrent read.
        if not (await self.router.status())[index]:
            await self.router.pause(index, _flood_seconds(error))
        if await self.is_cancelled(job.task_id):
            raise ExportCancelled("cancelled during failover")

    async def _wait_for_short_router_cooldown(self, job, wait_ms):
        if wait_ms > SHORT_FLOOD_WAIT_THRESHOLD_MS:
            return False
        await cancellable_floodwait_sleep(
            wait_ms / 1000,
            is_cancelled_fn=lambda: self.is_cancelled(job.task_id),
        )
        return True

    async def _read_history(self, job, **params):
        """Keep the active cache batch or spool and resume below the last emitted ID."""
        remaining = params["limit"]
        cursor = None
        resume_before = None
        verify = False
        while True:
            try:
                if verify:
                    allowed, normalized, _, _ = await self._verify_and_normalize_chat(job)
                    if not allowed:
                        raise _ReadStopped()
                    if normalized.chat_id != job.chat_id:
                        raise RuntimeError("Chat changed during history resume")
                    verify = False
                async for message in self._reader.get_chat_history(**params):
                    if resume_before is not None and message.id >= resume_before:
                        continue
                    yield message
                    if self.router:
                        cursor = message.id
                        if remaining:
                            remaining -= 1
                            if remaining == 0:
                                return
                return
            except _FLOOD_WAIT_ERRORS as exc:
                if not self.router:
                    raise
                await self._pause_reader(job, exc)
                reader, wait = await self.router.select()
                if wait:
                    if await self._wait_for_short_router_cooldown(job, wait):
                        if cursor is not None:
                            resume_before = cursor
                            params.update(offset_id=cursor, limit=remaining)
                        continue
                    raise _ReadStopped(wait) from None
                self._job.reader = reader
                verify = True
                if cursor is not None:
                    resume_before = cursor
                    params.update(offset_id=cursor, limit=remaining)

    async def _process_job(self, job: ExportRequest) -> bool:
        try:
            logger.info(f"📝 Processing job {job.task_id} (chat {job.chat_id})")
            self.log_memory_usage("JOB_START")

            if await self._setup_processing(job):
                return True

            # Only restart the read phase. Never repeat admission, conversion or delivery.
            while True:
                if self.router:
                    self._job.reader, wait = await self.router.select()
                    if wait:
                        if await self._wait_for_short_router_cooldown(job, wait):
                            continue
                        return await self._maintenance(job, wait)
                sending = False
                try:
                    access_ok, job, chat_info, topic_name = await self._verify_and_normalize_chat(job)
                    if not access_ok:
                        return True

                    async with self._job.cache_scope as scope:
                        if self.message_cache and self.message_cache.enabled:
                            # Cache reads may be lazy. Keep the normalized chat stable until
                            # the last reader has consumed its rows and reusable artifact.
                            lock = self._chat_locks.setdefault(job.chat_id, asyncio.Lock())
                            await scope.enter_async_context(lock)
                            await scope.enter_async_context(
                                self.message_cache.protect_export(job.chat_id, job.effective_topic_id)
                            )
                        export_result = await self._run_cache_aware_export(job, topic_name)
                        if export_result is None:
                            if await self.is_cancelled(job.task_id):
                                await self._finalize_cancelled_job(job)
                            else:
                                await self._cleanup_job(job)
                            return True
                        msg_count, messages_for_send = export_result
                        try:
                            sending = True
                            await self._send_completed_result(job, msg_count, messages_for_send, chat_info)
                        finally:
                            if isinstance(messages_for_send, _JsonlMessageIterator):
                                await messages_for_send.aclose()
                        return True

                except _ReadStopped as stopped:
                    if stopped.wait_ms:
                        return await self._maintenance(job, stopped.wait_ms)
                    return True
                except _FLOOD_WAIT_ERRORS as exc:
                    if sending or not self.router:
                        raise
                    await self._pause_reader(job, exc)
                    reader, wait = await self.router.select()
                    if wait:
                        await self._wait_for_short_router_cooldown(job, wait)
                    elif not wait and reader is not self._reader:
                        self._job.reader = reader
                    self._job.cache_scope = AsyncExitStack()
                except InvalidTelegramSession:
                    if sending or not self.router or getattr(self._reader, "account_index", 0) != 1:
                        raise
                    await self.router.invalidate(1)
                    self._job.reader = None
                    self._job.cache_scope = AsyncExitStack()
                    continue

        except _ExportCancellationDeferred:
            logger.warning(
                "Count request for export %s is still stopping; cancellation finalization is deferred",
                job.task_id,
            )
            return True

        except ExportCancelled:
            # Пользователь отменил во время fetch — clean finalize, НЕ failed
            logger.info(
                f"🛑 Job {job.task_id} cancelled during Telegram fetch — "
                f"cleanly finalizing"
            )
            await self._finalize_cancelled_job(job)
            return True

        except InvalidTelegramSession as exc:
            self.session_invalid = True
            await self._redis_ops.safe_set("worker:session_invalid", "1", ex=60)
            await self._alert_admin_session_invalid()
            await self._handle_unexpected_error(job, exc)
            return True

        except Exception as e:
            if self._job.timeout and self._job.timeout.get("terminal"):
                logger.warning("Post-result cleanup failed for %s", job.task_id, exc_info=True)
                return True
            await self._handle_unexpected_error(job, e)
            return True

    @staticmethod
    def _compute_cached_ranges(
        from_date: str, to_date: str, missing: list[tuple[str, str]]
    ) -> list[tuple[str, str]]:
        if not missing:
            return [(from_date, to_date)]

        cached = []
        current = date_cls.fromisoformat(from_date)
        req_end = date_cls.fromisoformat(to_date)

        for gap_from, gap_to in sorted(missing):
            gap_start = date_cls.fromisoformat(gap_from)
            gap_end = date_cls.fromisoformat(gap_to)
            if gap_start > current:
                cached.append((current.isoformat(), (gap_start - timedelta(days=1)).isoformat()))
            current = gap_end + timedelta(days=1)

        if current <= req_end:
            cached.append((current.isoformat(), req_end.isoformat()))

        return cached

    async def _export_with_date_cache(
        self, job: ExportRequest, topic_name: Optional[str] = None
    ) -> Optional[tuple[int, AsyncGenerator]]:
        tid = job.effective_topic_id
        from_date_str = job.from_date[:10] if job.from_date else None
        to_date_str = job.to_date[:10] if job.to_date else None

        # Fill defaults for partial date filters
        if not from_date_str and to_date_str:
            from_date_str = "2000-01-01"
        if from_date_str and not to_date_str:
            to_date_str = datetime.now(timezone.utc).strftime("%Y-%m-%d")

        # Find which date ranges we're missing
        exact = self._date_bounds(job) if job.period_preset else None
        edges = []
        first_full, last_full = from_date_str, to_date_str
        if exact:
            start, end = exact
            if start.date() == end.date():
                edges.append((from_date_str, to_date_str))
                first_full, last_full = "9999-12-31", "0001-01-01"
            else:
                if start.time().isoformat() != "00:00:00":
                    edges.append((from_date_str, from_date_str))
                    first_full = (start.date() + timedelta(days=1)).isoformat()
                if end.time().isoformat() != "23:59:59":
                    edges.append((to_date_str, to_date_str))
                    last_full = (end.date() - timedelta(days=1)).isoformat()
        missing = await self.message_cache.get_missing_date_ranges(
            job.chat_id, first_full, last_full, topic_id=tid
        ) if first_full <= last_full else []
        missing = sorted([*missing, *edges])
        date_options = {"exact_bounds": exact} if exact else {}

        if not missing:
            # Full cache HIT — count without loading, stream without loading
            count = await self.message_cache.count_messages_by_date(
                job.chat_id, from_date_str, to_date_str, topic_id=tid, **date_options
            )
            logger.info(
                f"  Cache HIT (полный) для чата {job.chat_id} "
                f"[{from_date_str} - {to_date_str}]: {count} сообщений"
            )
            tracker = await self._create_tracker(job, topic_name)
            if tracker:
                await tracker.start(count)

            if await self.is_cancelled(job.task_id):
                logger.info(f"🛑 Export {job.task_id} отменён (перед finalize, date cache HIT)")
                return None

            if tracker:
                await tracker.finalize(count)

            await self.message_cache.evict_if_needed()
            self._job.cache_context = None if exact else {
                "chat_id": int(job.chat_id),
                "topic_id": tid,
                "range_type": "date",
                "from_date": from_date_str,
                "to_date": to_date_str,
                "full_export": False,
            }
            return count, self.message_cache.iter_messages_by_date(
                job.chat_id, from_date_str, to_date_str, topic_id=tid, **date_options
            )

        # Partial or full miss — fetch missing date ranges from Telegram
        logger.info(
            f"  Cache MISS (частичный) для чата {job.chat_id}: missing={missing}"
        )

        tracker = await self._create_tracker(job, topic_name)
        if tracker:
            await tracker.start()

        # Получаем total для прогресса (запрашиваем у Telegram для всего диапазона)
        from_dt = datetime.fromisoformat(from_date_str + "T00:00:00+00:00")
        to_dt = datetime.fromisoformat(to_date_str + "T23:59:59+00:00")
        if exact:
            from_dt, to_dt = exact
        if tracker:
            await tracker.counting()
        if await self._bail_if_cancelled_after_counting(job):
            return None
        total = await self._await_count_with_cancellation(
            job,
            self._reader.get_messages_count(
                job.chat_id, from_dt, to_dt, topic_id=job.topic_id
            ),
        )
        # Cached count at start (for progress offset)
        cached_count = await self.message_cache.count_messages_by_date(
            job.chat_id, from_date_str, to_date_str, topic_id=tid, **date_options
        )

        if tracker:
            await tracker.set_total(total)
            if cached_count and not (job.limit and job.limit > 0):
                await tracker.seed(cached_count)

        # Fetch only missing gaps from Telegram, store in cache in batches of 1000.
        # An open UTC day cannot be proven complete even if the request uses its
        # nominal end of day. Snapshot this before fetching, not after midnight.
        last_closed_day = (datetime.now(timezone.utc).date() - timedelta(days=1)).isoformat()
        fetched_count = cached_count
        for gap_from, gap_to in missing:
            gap_from_dt = datetime.fromisoformat(gap_from + "T00:00:00+00:00")
            gap_to_dt = datetime.fromisoformat(gap_to + "T23:59:59+00:00")

            if exact:
                gap_from_dt = max(gap_from_dt, exact[0])
                gap_to_dt = min(gap_to_dt, exact[1])
            iter_msgs = self._read_history(
                job, chat_id=job.chat_id,
                limit=0,
                offset_id=0,
                min_id=0,
                from_date=gap_from_dt,
                to_date=gap_to_dt,
                on_floodwait=self._floodwait_callback(job.task_id, tracker),
                topic_id=job.topic_id,
                is_cancelled_fn=self._make_cancel_checker(job.task_id),
                require_complete=True,
            )
            await self.message_cache.begin_date_refresh(job.chat_id, tid, gap_from_dt, gap_to_dt)
            gap_fetched = 0
            try:
                new_count = await self._run_batch_loop(
                    job, iter_msgs, tracker, initial_count=fetched_count
                )
                if new_count is None:
                    return None
                gap_fetched = new_count - fetched_count
                fetched_count = new_count
            except ExportCancelled:
                raise
            except Exception:
                logger.warning("Failed to fetch date gap [%s - %s]", gap_from, gap_to)
                raise

            if gap_fetched:
                logger.info(f"  Fetched {gap_fetched} messages for [{gap_from} - {gap_to}]")
            # store_messages persists batches for durability, including partial
            # batches on cancellation/errors. Only a normally exhausted, full-day
            # request proves date coverage; partial-day edges remain deliberately
            # uncovered because chat_date_ranges has day-level granularity.
            if await self.is_cancelled(job.task_id):
                return None
            await self.message_cache.finish_date_refresh(job.chat_id, tid)
            covered_to = min(gap_to, last_closed_day)
            if (gap_from, gap_to) not in edges and gap_from <= covered_to:
                await self.message_cache.mark_date_range_checked(
                    job.chat_id, gap_from, covered_to, topic_id=tid
                )

        # After storing all gaps, count final total from cache (authoritative)
        count = await self.message_cache.count_messages_by_date(
            job.chat_id, from_date_str, to_date_str, topic_id=tid, **date_options
        )
        logger.info(f"  Date-range export complete: {count} messages")

        if await self.is_cancelled(job.task_id):
            logger.info(f"🛑 Export {job.task_id} отменён (перед finalize, date cache MISS)")
            return None

        if tracker:
            await tracker.finalize(count)

        await self.message_cache.evict_if_needed()
        self._job.cache_context = None if exact else {
            "chat_id": int(job.chat_id),
            "topic_id": tid,
            "range_type": "date",
            "from_date": from_date_str,
            "to_date": to_date_str,
            "full_export": False,
        }
        return count, self.message_cache.iter_messages_by_date(
            job.chat_id, from_date_str, to_date_str, topic_id=tid, **date_options
        )

    async def _export_with_id_cache(
        self, job: ExportRequest, topic_name: Optional[str] = None
    ) -> Optional[tuple[int, AsyncGenerator]]:
        tid = job.effective_topic_id
        cached_ranges = await self.message_cache.get_cached_ranges(job.chat_id, topic_id=tid)

        if not cached_ranges:
            logger.info(f"  Cache MISS для чата {job.chat_id} — полная загрузка")
            # No cache — full fetch. _fetch_all_messages already caches messages
            # in batches and returns (count, AsyncGenerator) that reads from cache.
            # Forward its result directly — double-storing a tuple crashed with
            # "'int' object has no attribute 'model_dump'".
            result = await self._fetch_all_messages(job)
            if result is None:
                return None
            if self.message_cache and self.message_cache.enabled:
                await self.message_cache.evict_if_needed()
            return result

        coverage_ranges = await self.message_cache.get_coverage_ranges(job.chat_id, topic_id=tid)
        effective_ranges = coverage_ranges or cached_ranges
        cache_max_id = max(r[1] for r in effective_ranges)
        logger.info(
            f"  Cache HIT для чата {job.chat_id}: "
            f"visible_ranges={cached_ranges}, coverage_ranges={coverage_ranges}, "
            f"cache_max_id={cache_max_id}"
        )

        # Прогресс-трекер
        tracker = await self._create_tracker(job, topic_name)
        if tracker:
            await tracker.start()

        # Получаем total для прогресс-репортинга
        if tracker:
            await tracker.counting()
        if await self._bail_if_cancelled_after_counting(job):
            return None
        total = await self._await_count_with_cancellation(
            job,
            self._reader.get_messages_count(job.chat_id, topic_id=job.topic_id),
        )
        if job.limit and job.limit > 0 and (total is None or job.limit < total):
            total = job.limit
        if tracker:
            await tracker.set_total(total)

        # Seed прогресс-бар уже закэшированным количеством — так юзер сразу видит
        # реальный процент (напр. 40%), а не 0% → 40% прыжком. Также это сбрасывает
        # ETA-таймер, чтобы скорость считалась только по свежим сообщениям.
        #
        # Только для полного экспорта: при limit-based (total = job.limit) общее
        # число сообщений в кэше может превышать limit (кэш хранит весь чат), и
        # seed(cached_count) даст неверные 100% сразу. В limit-режиме начинаем с 0.
        cached_count = 0
        if not (job.limit and job.limit > 0):
            cached_count = await self.message_cache.count_messages(
                job.chat_id, 0, _MAX_MESSAGE_ID, topic_id=tid
            )
            if tracker and cached_count:
                await tracker.seed(cached_count)

        fetched_count = cached_count
        fresh_count = 0
        latest_new_id = cache_max_id

        # Step 1: fetch messages NEWER than cache, store in batches of 1000
        def _track_latest_new_id(msg: ExportedMessage) -> None:
            nonlocal latest_new_id
            if msg.id > latest_new_id:
                latest_new_id = msg.id

        iter_step1 = self._read_history(
            job, chat_id=job.chat_id,
            limit=job.limit,
            offset_id=0,
            min_id=cache_max_id,
            on_floodwait=self._floodwait_callback(job.task_id, tracker),
            topic_id=job.topic_id,
            is_cancelled_fn=self._make_cancel_checker(job.task_id),
            require_complete=True,
        )
        try:
            new_count = await self._run_batch_loop(
                job, iter_step1, tracker,
                initial_count=fetched_count, on_each_msg=_track_latest_new_id,
            )
            if new_count is None:
                return None
            fresh_count = new_count - fetched_count
            fetched_count = new_count
        except ExportCancelled:
            raise
        except Exception as e:
            logger.warning(f"Failed fetching new messages above cache: {e}")
            raise

        if fresh_count:
            logger.info(f"  Fetched {fresh_count} new messages above cache max {cache_max_id}")

        # Step 2: fill ID gaps
        logger.info("  Step 2: Computing missing ID ranges...")
        full_min = min(r[0] for r in effective_ranges)
        full_max = max(cache_max_id, latest_new_id)
        logger.info(f"    Range to check: [{full_min}, {full_max}]")
        missing = await self.message_cache.get_missing_ranges(job.chat_id, full_min, full_max, topic_id=tid)
        logger.info(f"    Found {len(missing)} gaps: {missing}")

        for gap_low, gap_high in missing:
            iter_gap = self._read_history(
                job, chat_id=job.chat_id,
                limit=0,
                offset_id=gap_high + 1,
                min_id=gap_low - 1,
                on_floodwait=self._floodwait_callback(job.task_id, tracker),
                topic_id=job.topic_id,
                is_cancelled_fn=self._make_cancel_checker(job.task_id),
                require_complete=True,
            )
            try:
                new_count = await self._run_batch_loop(
                    job, iter_gap, tracker, initial_count=fetched_count
                )
                if new_count is None:
                    return None
            except ExportCancelled:
                raise
            except Exception as e:
                logger.warning(f"Failed fetching gap [{gap_low}-{gap_high}]: {e}")
                raise

            gap_count = new_count - fetched_count
            fetched_count = new_count
            await self.message_cache.mark_id_range_checked(
                job.chat_id, gap_low, gap_high, topic_id=tid
            )

            if gap_count:
                logger.info(f"  Filled gap [{gap_low}-{gap_high}]: {gap_count} messages")

        # Step 3: fetch messages OLDER than cache minimum
        logger.info("  Step 3: Fetching older messages...")
        if not job.limit or job.limit <= 0:
            refreshed_coverage = await self.message_cache.get_coverage_ranges(
                job.chat_id, topic_id=tid
            )
            cache_min_id = min(r[0] for r in (refreshed_coverage or effective_ranges))
            logger.info(f"    Cache min ID: {cache_min_id}")
            if cache_min_id > 1:
                iter_older = self._read_history(
                    job, chat_id=job.chat_id,
                    limit=0,
                    offset_id=cache_min_id,
                    min_id=0,
                    on_floodwait=self._floodwait_callback(job.task_id, tracker),
                    topic_id=job.topic_id,
                    is_cancelled_fn=self._make_cancel_checker(job.task_id),
                    require_complete=True,
                )
                try:
                    new_count = await self._run_batch_loop(
                        job, iter_older, tracker, initial_count=fetched_count
                    )
                    if new_count is None:
                        return None
                except ExportCancelled:
                    raise
                except Exception as e:
                    logger.warning(f"Failed fetching older messages below cache min {cache_min_id}: {e}")
                    raise

                older_count = new_count - fetched_count
                fetched_count = new_count
                await self.message_cache.mark_id_range_checked(
                    job.chat_id, 1, cache_min_id - 1, topic_id=tid
                )

                if older_count:
                    logger.info(f"  Fetched {older_count} older messages below cache min {cache_min_id}")

        # Считаем итоговое кол-во через ZCOUNT (O(1), без загрузки в память).
        actual_min = 0 if (not job.limit or job.limit <= 0) else full_min
        count = await self.message_cache.count_messages(job.chat_id, actual_min, full_max, topic_id=tid)
        logger.info(f"  Total after cache merge: {count} messages")

        # Проверяем отмену ДО finalize — иначе спамит 100% при каждом рестарте
        if await self.is_cancelled(job.task_id):
            logger.info(f"🛑 Export {job.task_id} отменён (перед finalize)")
            return None

        if tracker:
            await tracker.finalize(count)

        await self.message_cache.evict_if_needed()

        # Возвращаем (count, generator) — вызывающий код стримит через iter_messages,
        # не держа все 252K объектов в памяти одновременно.
        final_coverage = await self.message_cache.get_coverage_ranges(job.chat_id, topic_id=tid)
        coverage_max_id = max(r[1] for r in final_coverage) if final_coverage else full_max
        self._job.cache_context = {
            "chat_id": int(job.chat_id),
            "topic_id": tid,
            "range_type": "id",
            "low_id": actual_min,
            "high_id": full_max,
            "coverage_max_id": coverage_max_id,
            "message_count": count,
            "full_export": not (
                job.limit
                or job.from_date
                or job.to_date
                or job.keywords
                or job.exclude_keywords
            ),
        }
        return count, self.message_cache.iter_messages(job.chat_id, actual_min, full_max, topic_id=tid)

    async def _fetch_all_messages(
        self, job: ExportRequest, topic_name: Optional[str] = None
    ) -> Optional[tuple[int, AsyncGenerator]]:
        tid = job.effective_topic_id
        from_date, to_date = self._date_bounds(job)

        # Сначала start() без total, затем counting() → получение total → set_total().
        # Раньше total брали ДО start() ради одного API call, но это создавало
        # длинное окно тишины: worker уходил в count-запрос (возможный FloodWait 20с)
        # не отправив пользователю ни одного сообщения.
        tracker = await self._create_tracker(job, topic_name)
        if tracker:
            await tracker.start()
            await tracker.counting()

        if await self._bail_if_cancelled_after_counting(job):
            return None

        total = await self._await_count_with_cancellation(
            job,
            self._reader.get_messages_count(
                job.chat_id, from_date, to_date, topic_id=job.topic_id
            ),
        )
        if job.limit and job.limit > 0 and (total is None or job.limit < total):
            total = job.limit

        if tracker:
            await tracker.set_total(total)

        use_cache = bool(
            self.message_cache
            and self.message_cache.enabled
            and not (job.limit or job.offset_id)
        )
        batch: list[ExportedMessage] = []
        # Bounded/filter fallback results can be very large. Spool them to JSONL
        # instead of retaining every ExportedMessage in the worker's memory.
        spool_path = None
        spool_file = None
        if not use_cache:
            spool_dir = Path(current_export_workspace() or settings.EXPORT_TEMP_DIR or tempfile.gettempdir())
            spool_dir.mkdir(parents=True, exist_ok=True)
            reserve = settings.EXPORT_MIN_FREE_DISK_MB * 1024 * 1024
            if shutil.disk_usage(spool_dir).free < reserve:
                raise OSError("Not enough disk space for export spool")
            fd, spool_name = tempfile.mkstemp(
                prefix=f"tec-{job.task_id}-", suffix=".jsonl", dir=spool_dir,
            )
            spool_path = Path(spool_name)
            spool_file = os.fdopen(fd, "w", encoding="utf-8")

        def discard_spool() -> None:
            if spool_file is not None and not spool_file.closed:
                with suppress(OSError):
                    spool_file.close()
            if spool_path is not None:
                with suppress(OSError):
                    spool_path.unlink(missing_ok=True)

        # Exact subscription windows use this fallback instead of the calendar
        # cache. Reconcile only the topic and interval read to exhaustion. Never
        # infer deletion from a limited or offset Telegram page.
        refresh = use_cache and (from_date is not None or to_date is not None)
        if refresh:
            await self.message_cache.begin_date_refresh(job.chat_id, tid, from_date, to_date)

        count = 0
        min_seen_id: Optional[int] = None
        max_seen_id = 0

        # NB: seed() здесь НЕ вызываем. _fetch_all_messages — это fallback, который
        # перекачивает весь диапазон с нуля (не только gaps), поэтому count += 1
        # сам дойдёт до total. Если seed'нуть уже закэшированным числом, то count
        # перевалит за total и прогресс-бар зафиксируется на 100% раньше времени.

        try:
            async for message in self._read_history(
                job, chat_id=job.chat_id,
                limit=job.limit,
                offset_id=job.offset_id,
                min_id=0,
                from_date=from_date,
                to_date=to_date,
                on_floodwait=self._floodwait_callback(job.task_id, tracker),
                topic_id=job.topic_id,
                is_cancelled_fn=self._make_cancel_checker(job.task_id),
                require_complete=True,
            ):
                count += 1
                self._mark_job_progress(job.task_id, "fetch")
                min_seen_id = message.id if min_seen_id is None else min(min_seen_id, message.id)
                max_seen_id = max(max_seen_id, message.id)
                if use_cache:
                    batch.append(message)
                    if len(batch) >= self._CACHE_BATCH_SIZE:
                        if await self._flush_batch_and_check_cancel(job, batch):
                            return None
                else:
                    spool_file.write(message.model_dump_json() + "\n")
                    if count % self._CACHE_BATCH_SIZE == 0:
                        if shutil.disk_usage(spool_dir).free < reserve:
                            raise OSError("Export spool reached the disk reserve")
                        if await self.is_cancelled(job.task_id):
                            discard_spool()
                            return None

                if tracker:
                    await tracker.track(count)
                elif count % 10_000 == 0:
                    logger.info(f"  Exported {count} messages...")
                if count % self._CACHE_BATCH_SIZE == 0:
                    await self.heartbeat(job.task_id, stage="fetch")

        except ExportCancelled:
            # Сохраняем частично скачанный батч, чтобы не терять прогресс
            # при повторном экспорте с той же страртовой точки.
            if batch and use_cache:
                await self.message_cache.store_messages(job.chat_id, batch, topic_id=tid)
            discard_spool()
            raise
        except asyncio.CancelledError:
            discard_spool()
            raise
        except Exception as e:
            # Keep rows already converted successfully, but do not continue into
            # completion markers or return a successful export after a bad row.
            if batch and use_cache:
                await self.message_cache.store_messages(job.chat_id, batch, topic_id=tid)
            discard_spool()
            logger.error(f"❌ Export failed: {e}")
            raise

        # Flush remaining batch
        if batch and use_cache:
            await self.message_cache.store_messages(job.chat_id, batch, topic_id=tid)

        if refresh:
            if await self.is_cancelled(job.task_id):
                return None
            await self.message_cache.finish_date_refresh(job.chat_id, tid)

        if spool_file is not None:
            try:
                spool_file.close()
            except OSError:
                # Buffered writes can first fail on close, before ownership
                # of the file is transferred to the JSONL iterator.
                discard_spool()
                raise

        if (
            use_cache
            and min_seen_id is not None
            and not job.from_date
            and not job.to_date
            and not (job.limit and job.limit > 0)
            and min_seen_id > 1
        ):
            await self.message_cache.mark_id_range_checked(
                job.chat_id, 1, min_seen_id - 1, topic_id=tid
            )

        if tracker:
            try:
                await tracker.finalize(count)
            except BaseException:
                discard_spool()
                raise

        if use_cache:
            self._job.cached = True
            if from_date or to_date:
                # A bounded request must never switch to the unrestricted ID iterator.
                return count, self.message_cache.iter_messages_by_date(
                    job.chat_id, None, None, topic_id=tid,
                    exact_bounds=(from_date, to_date),
                )
            else:
                # No date filter: return all messages for this chat from cache
                coverage_ranges = await self.message_cache.get_coverage_ranges(
                    job.chat_id, topic_id=tid
                )
                coverage_max_id = (
                    max(r[1] for r in coverage_ranges)
                    if coverage_ranges else max_seen_id
                )
                self._job.cache_context = {
                    "chat_id": int(job.chat_id),
                    "topic_id": tid,
                    "range_type": "id",
                    "low_id": 0,
                    "high_id": _MAX_MESSAGE_ID,
                    "coverage_max_id": coverage_max_id,
                    "message_count": count,
                    "full_export": not (
                        job.limit
                        or job.from_date
                        or job.to_date
                        or job.keywords
                        or job.exclude_keywords
                    ),
                }
                gen = self.message_cache.iter_messages(job.chat_id, 0, _MAX_MESSAGE_ID, topic_id=tid)
            return count, gen

        return count, _JsonlMessageIterator(spool_path) if spool_path is not None else []

    _QUEUE_POSITION_MIN_TASK_INTERVAL_SECONDS = 60.0
    _QUEUE_POSITION_MIN_REQUEST_INTERVAL_SECONDS = 0.201
    _QUEUE_POSITION_MAX_NOTICES_PER_SNAPSHOT = 3
    _QUEUE_POSITION_MAX_TRACKED_TASKS = 2_000

    @staticmethod
    def _queue_position_bucket(position: int) -> str:
        if position <= 1:
            return "1"
        if position <= 5:
            return "2-5"
        if position <= 10:
            return "6-10"
        if position <= 20:
            return "11-20"
        if position <= 50:
            return "21-50"
        return "51+"

    async def _update_all_queue_positions(self, current_job: ExportRequest | str) -> None:
        if not self.control_redis or not self.java_client or not self.queue_consumer:
            return
        try:
            # A single updater owns delivery. Main-loop claims replace this value
            # while a snapshot is being sent; the owner then reads only the latest.
            self._queue_position_latest_job = current_job
            while self._queue_position_latest_job is not None:
                latest_job = self._queue_position_latest_job
                self._queue_position_latest_job = None
                pending_result = await self.queue_consumer.get_pending_jobs()
                if self._queue_position_latest_job is not None:
                    continue
                pending = pending_result["jobs"]
                total = pending_result["total_count"]

                jobs_to_notify: list[tuple[ExportRequest | str, int, Optional[str]]] = [
                    (latest_job, 0, None)
                ]
                if pending:
                    # Sample a small rotating slice. A hundred queued messages do not
                    # turn each queue movement into a hundred Telegram edits.
                    queued_slots = self._QUEUE_POSITION_MAX_NOTICES_PER_SNAPSHOT - 1
                    start = self._queue_position_cursor % len(pending)
                    for offset in range(min(queued_slots, len(pending))):
                        idx = (start + offset) % len(pending)
                        job = pending[idx]
                        position = idx + 1
                        jobs_to_notify.append((job, position, self._queue_position_bucket(position)))
                    self._queue_position_cursor = (start + queued_slots) % len(pending)

                for job, position, bucket in jobs_to_notify:
                    # A queued job in this snapshot may already have started.
                    if self._queue_position_latest_job is not None:
                        break
                    try:
                        await self._notify_queue_position(job, position, total, position_bucket=bucket)
                    except Exception as exc:
                        logger.debug("Queue-position update failed: %s", _safe_err(exc))
        except Exception as e:
            logger.warning(f"Could not update queue positions: {e}")

    async def _notify_queue_position(
        self, job: ExportRequest | str, position: int, total: int,
        position_bucket: Optional[str] = None,
    ) -> None:
        if not self.control_redis or not self.java_client:
            return

        task_id = job.task_id if isinstance(job, ExportRequest) else job
        if isinstance(job, ExportRequest) and await self.is_cancelled(task_id):
            return
        raw_value = await self.control_redis.get(f"queue_msg:{task_id}")
        if not raw_value:
            return

        try:
            user_chat_id_str, msg_id_str = raw_value.split(":", 1)
            user_chat_id = int(user_chat_id_str)
            msg_id = int(msg_id_str)
        except (ValueError, AttributeError):
            logger.warning(f"Skipping malformed queue message metadata for task {task_id}")
            return

        if isinstance(job, ExportRequest):
            # Queue edits go through Java, where a per-task message lock and a
            # final Redis state check serialize them with /cancel and terminal
            # event edits. A request already in flight cannot overwrite the
            # cancelled message after the terminal edit.
            if await self.is_cancelled(task_id):
                return
            if self.queue_consumer and (await self.queue_consumer.is_job_cancelled(task_id)) is True:
                return
            task_id = job.task_id
            now = time.monotonic()
            async with self._queue_position_dispatch_lock:
                last = self._queue_position_last_update.get(task_id)
                last_bucket = self._queue_position_last_bucket.get(task_id)
                # A start is a state change, not another queue-position edit.
                # Bypass the per-task cooldown once, but keep the shared pacing.
                starting = position == 0 and last_bucket is not None
                if not starting and last is not None and now - last < self._QUEUE_POSITION_MIN_TASK_INTERVAL_SECONDS:
                    return
                if position_bucket is not None and last_bucket == position_bucket:
                    return
                wait = self._queue_position_next_allowed_at - now
                if wait > 0:
                    await asyncio.sleep(wait)
                if position and self._queue_position_latest_job is not None:
                    return
                now = time.monotonic()
                self._queue_position_next_allowed_at = now + self._QUEUE_POSITION_MIN_REQUEST_INTERVAL_SECONDS
                self._queue_position_last_update[task_id] = now
                self._queue_position_last_update.move_to_end(task_id)
                if position_bucket is not None:
                    self._queue_position_last_bucket[task_id] = position_bucket
                    self._queue_position_last_bucket.move_to_end(task_id)
                elif starting:
                    self._queue_position_last_bucket.pop(task_id, None)
                while len(self._queue_position_last_update) > self._QUEUE_POSITION_MAX_TRACKED_TASKS:
                    oldest, _ = self._queue_position_last_update.popitem(last=False)
                    self._queue_position_last_bucket.pop(oldest, None)
                await self.java_client.update_queue_position(
                    user_chat_id, msg_id, position, total,
                    task_id=job.task_id,
                    bot_user_id=job.user_id,
                    cancel_button_text=job.cancel_button_text,
                    **({"position_bucket": position_bucket} if position_bucket is not None else {}),
                    **({"language": job.language} if job.language else {}),
                )
        else:
            # Keep the helper convenient for existing callers that only have a task id.
            await self.java_client.update_queue_position(user_chat_id, msg_id, position, total)

    _JOB_STOP_GRACE_SECONDS = 15.0

    async def _stop_job(self, task: asyncio.Task) -> None:
        task.cancel()
        done, _ = await asyncio.wait({task}, timeout=self._JOB_STOP_GRACE_SECONDS)
        if not done:
            # An uncooperative job can still use the account or send a file.
            # Do not reuse its slot. Leave Redis staging and the delivery
            # journal intact for restart recovery. asyncio.run would wait forever
            # for a coroutine that suppresses cancellation.
            logger.critical("Export ignored cancellation; restarting worker for staging recovery")
            os._exit(1)
        await asyncio.gather(task, return_exceptions=True)

    async def _process_job_with_deadline(
        self, job: ExportRequest, *, ready: Optional[asyncio.Event] = None,
    ) -> None:
        token = self._current.set(_JobState(request=job, ready=ready))
        try:
            with measure_export(job):
                await self._execute_job(job)
        finally:
            self._current.reset(token)

    async def _execute_job(self, job: ExportRequest) -> None:
        started = time.monotonic()
        state = {
            "task_id": job.task_id,
            "started": started,
            "base_timeout": float(settings.JOB_TIMEOUT),
            "deadline": started + float(settings.JOB_TIMEOUT),
            "last_progress": started,
            "idle_anchor": started,
            "idle_last_check": started,
            "idle_elapsed": 0.0,
            "idle_pause_until": started,
            "timeout_reason": None,
            "stage": "",
        }
        self._job.timeout = state
        with history_refetch_budget():
            process_task = asyncio.create_task(self.process_job(job), name=f"export-{job.task_id}")
        watchdog_task = asyncio.create_task(self._job_timeout_watchdog(state))
        try:
            done, _ = await asyncio.wait(
                {process_task, watchdog_task}, return_when=asyncio.FIRST_COMPLETED
            )
            if process_task in done:
                await process_task
            else:
                await watchdog_task
        except TimeoutError:
            if state["timeout_reason"] is None:
                raise
            if not process_task.done():
                await self._stop_job(process_task)
            logger.warning("Export %s exceeded its execution deadline", job.task_id)
            # The terminal Redis script clears the delivery fence before
            # cleanup. Never replace a journalled result with a timeout if the
            # deadline interrupted that commit or its acknowledgement.
            if state.get("terminal"):
                return
            # Do not mark an interrupted upload as failed: Telegram may have
            # accepted it. Leave staging and its delivery fence intact for
            # recovery on the next poll, without waiting for a restart.
            try:
                async with asyncio.timeout(30):
                    # Once the local send stage has started, schedule recovery
                    # even if Redis is temporarily unreachable at the deadline.
                    if state["stage"] == "send" or (
                        self.control_redis and await self.control_redis.exists(
                            f"job:delivery-started:{job.task_id}"
                        )
                    ):
                        if self.queue_consumer:
                            self.queue_consumer.recovery_pending = True
                        logger.warning("Delivery of %s is unconfirmed; preserving staging", job.task_id)
                    elif await self.is_cancelled(job.task_id):
                        await self._finalize_cancelled_job(job)
                    else:
                        await self._handle_unexpected_error(job, TimeoutError("Job deadline exceeded"))
            except (Exception, asyncio.CancelledError):
                if self.queue_consumer and not state.get("terminal"):
                    self.queue_consumer.recovery_pending = True
                raise
        finally:
            watchdog_task.cancel()
            await asyncio.gather(watchdog_task, return_exceptions=True)
            if not process_task.done():
                await self._stop_job(process_task)

    _LIVENESS_FILE = Path("/tmp/tec-worker-heartbeat")

    async def _publish_liveness(self) -> None:
        while self.running:
            if self.session_invalid:
                self._LIVENESS_FILE.unlink(missing_ok=True)
                await self._redis_ops.safe_set("worker:session_invalid", "1", ex=60)
            else:
                self._LIVENESS_FILE.touch()
            await publish_worker_status(self.control_redis, self.router, self.telegram_client, self.session_invalid)
            await asyncio.sleep(10)

    async def _check_queue_memory(self) -> None:
        if self.control_redis is None:
            return
        try:
            stats = await self.control_redis.info("memory")
            used = int(stats.get("used_memory", 0))
            limit = int(stats.get("maxmemory", 0))
            if limit > 0 and used >= limit * 0.8:
                logger.warning("Redis queue memory pressure: %d of %d bytes", used, limit)
        except Exception:
            logger.debug("Could not read Redis memory usage", exc_info=True)

    async def _renew_waiting_leases(self) -> None:
        while self.running:
            await asyncio.sleep(60)
            try:
                await self.queue_consumer.renew_waiting_export_leases()
            except Exception:
                logger.warning("Could not renew queued export leases", exc_info=True)
            await self._check_queue_memory()

    async def run(self):
        self._LIVENESS_FILE.unlink(missing_ok=True)
        try:
            initialized = await self.initialize()
            if initialized and not self._shutdown_requested and not self.session_invalid:
                await self._redis_ops.safe_delete("worker:session_invalid")
        except asyncio.CancelledError:
            # The shutdown deadline can expire with only some clients connected.
            await self.cleanup()
            raise
        if not initialized or self._shutdown_requested:
            await self.cleanup()
            if not initialized and not self._shutdown_requested:
                sys.exit(1)
            return

        self.running = True
        logger.info("🔄 Worker ready, waiting for jobs...")

        if self.message_cache and self.message_cache.enabled and self.control_redis:
            self._cache_stats_task = asyncio.create_task(self._cache_stats_loop())

        consecutive_errors = 0
        queue_update = None
        max_consecutive_errors = int(getattr(settings, "MAIN_LOOP_MAX_CONSECUTIVE_ERRORS", 10))
        liveness = asyncio.create_task(self._publish_liveness(), name="worker-liveness")
        waiting_leases = asyncio.create_task(self._renew_waiting_leases(), name="queued-export-leases")
        review_queue = asyncio.create_task(self._review_recovery_queue(), name="recovery-review")
        scheduled_acks = asyncio.create_task(self._retry_scheduled_acks(), name="scheduled-ack-retry")
        retirement = asyncio.create_task(self._retire_scheduled_deliveries(), name="scheduled-retirement")
        idle_delay = 0.25
        # There is still one MTProto reader. After its last RPC an export
        # can hand off conversion/upload, or wait separately for a recap.
        active: dict[asyncio.Task, ExportRequest] = {}

        try:
            while self.running:
                try:
                    for done in tuple(active):
                        if done.done():
                            del active[done]
                            done.result()
                            # Admission or handoff alone cannot prove that the
                            # job ran successfully. Preserve the circuit breaker.
                            consecutive_errors = 0

                    scheduled = any(getattr(item, "source", None) == "subscription" for item in active.values())
                    # Recovery scans all staging lists. Only run it when every
                    # live owner has left, even after an uncertain queue claim.
                    if active and (
                        len(active) - int(scheduled) >= 2 or self.session_invalid
                        or self._pending_deliveries or self.queue_consumer.recovery_pending is True
                    ):
                        await asyncio.wait(active, return_when=asyncio.FIRST_COMPLETED)
                        continue

                    if self._pending_deliveries and time.monotonic() >= self._next_delivery_retry:
                        self._next_delivery_retry = time.monotonic() + 5.0
                        await self._resume_confirmed_deliveries()

                    if self.session_invalid:
                        await asyncio.sleep(30)
                        continue

                    # Never recover a journalled job as unclaimed work while
                    # its terminal result is waiting for Redis.
                    if self._pending_deliveries and self.queue_consumer.recovery_pending is True:
                        await asyncio.sleep(1)
                        continue

                    if self.router:
                        self.router.rewarm()
                        _, _, wait = await self.router.status()
                        if wait:
                            await asyncio.sleep(min(2, wait / 1000))
                            continue
                    if scheduled:
                        job = await self.queue_consumer.get_job(interactive_only=True)
                    else:
                        job = await self.queue_consumer.get_job()
                    if not self.running:
                        break

                    if job:
                        idle_delay = 0.25
                        if queue_update and not queue_update.done():
                            self._queue_position_latest_job = job
                        else:
                            queue_update = asyncio.create_task(self._update_all_queue_positions(job))
                        ready = asyncio.Event()
                        task = asyncio.create_task(
                            self._process_job_with_deadline(job, ready=ready),
                            name=f"pipeline-{job.task_id}",
                        )
                        active[task] = job
                        task.add_done_callback(lambda _, gate=ready: gate.set())
                        await ready.wait()
                    else:
                        if not active and self.message_cache and time.monotonic() >= self._next_idle_cache_reclaim:
                            self._next_idle_cache_reclaim = time.monotonic() + 30.0
                            await self.message_cache.reclaim_idle_pages()
                        if active:
                            await asyncio.wait(active, timeout=idle_delay, return_when=asyncio.FIRST_COMPLETED)
                        else:
                            await asyncio.sleep(idle_delay)
                            consecutive_errors = 0
                        idle_delay = min(1.0, idle_delay * 2)

                except KeyboardInterrupt:
                    logger.info("Worker interrupted")
                    break

                except Exception as e:
                    consecutive_errors += 1
                    logger.error(
                        f"Error in main loop ({consecutive_errors}/{max_consecutive_errors}): {e}",
                        exc_info=True,
                    )
                    if consecutive_errors >= max_consecutive_errors:
                        logger.critical(
                            "main loop: %d consecutive errors → hard exit, "
                            "supervisor (Docker restart policy) перезапустит контейнер",
                            consecutive_errors,
                        )
                        sys.exit(1)
                    backoff = min(60.0, 2.0 ** consecutive_errors)
                    await asyncio.sleep(backoff)

            # SIGTERM allows short exports to finish. Keep this wait inside
            # the cancellation boundary so the shutdown timer can interrupt
            # it without skipping the cleanup of clients and background tasks.
            if active and not self.running:
                await asyncio.wait(active)
        except asyncio.CancelledError:
            logger.info("Worker cancelled")
        finally:
            if active:
                for task in active:
                    task.cancel()
                await asyncio.gather(*active, return_exceptions=True)
            liveness.cancel()
            waiting_leases.cancel()
            review_queue.cancel()
            scheduled_acks.cancel()
            retirement.cancel()
            await asyncio.gather(liveness, waiting_leases, review_queue, scheduled_acks, retirement, return_exceptions=True)
            self._LIVENESS_FILE.unlink(missing_ok=True)
            if queue_update:
                queue_update.cancel()
                await asyncio.gather(queue_update, return_exceptions=True)
            await self.cleanup()

    async def _retire_scheduled_deliveries(self) -> None:
        while self.running:
            try:
                if self.java_client is not None:
                    await self.java_client.retire_scheduled_deliveries()
            except Exception:
                logger.exception("Scheduled delivery cleanup failed")
            await asyncio.sleep(600)

    async def _retry_scheduled_acks(self) -> None:
        while self.running:
            try:
                if self.java_client is not None:
                    await self.java_client.retry_scheduled_acks()
            except Exception:
                logger.exception("Scheduled acknowledgement retry failed")
            await asyncio.sleep(5)

    async def _cache_stats_loop(self) -> None:
        """Периодическая публикация снапшота кэша для админ-дашборда."""
        interval = max(10, int(settings.CACHE_STATS_INTERVAL_SECONDS))
        top_n = max(1, int(settings.CACHE_STATS_TOP_N))
        while self.running:
            try:
                snap = await build_snapshot(self.message_cache, top_n=top_n)
                await publish_snapshot(self.control_redis, snap)
            except asyncio.CancelledError:
                raise
            except Exception as e:
                logger.debug("cache_stats_loop iteration failed: %s", e)
            try:
                await asyncio.sleep(interval)
            except asyncio.CancelledError:
                raise

    async def cleanup(self):
        logger.info("🛑 Shutting down worker...")

        self.running = False

        if self._cache_stats_task:
            self._cache_stats_task.cancel()
            try:
                await self._cache_stats_task
            except asyncio.CancelledError:
                pass
            except Exception as e:
                logger.warning(f"_cache_stats_task await failed during cleanup: {e}")
            self._cache_stats_task = None

        if self._cancel_finalization_retry_task:
            self._cancel_finalization_retry_task.cancel()
            try:
                await self._cancel_finalization_retry_task
            except asyncio.CancelledError:
                pass
            except Exception as e:
                logger.warning("Cancellation retry task failed during cleanup: %s", e)
            self._cancel_finalization_retry_task = None

        if self.router:
            try:
                await self.router.close()
            except Exception as e:
                logger.warning("router.close failed during cleanup: %s", type(e).__name__)
        if self.telegram_client:
            try:
                await self.telegram_client.disconnect()
            except Exception as e:
                logger.warning(f"telegram_client.disconnect failed: {e}")

        if self.queue_consumer:
            try:
                await self.queue_consumer.disconnect()
            except Exception as e:
                logger.warning(f"queue_consumer.disconnect failed: {e}")

        if self.java_client:
            try:
                await self.java_client.aclose()
            except Exception as e:
                logger.warning(f"java_client.aclose failed: {e}")

        if self.message_cache:
            try:
                await self.message_cache.close()
            except Exception as e:
                logger.warning(f"message_cache.close failed: {e}")

        # control_redis держит собственный connection pool; без явного close
        # SIGTERM висит до hard-kill timeout Docker → ломает graceful shutdown.
        if getattr(self, "control_redis", None) is not None:
            try:
                await self.control_redis.aclose()
            except Exception as e:
                logger.warning(f"control_redis close failed: {e}")

        logger.info(
            f"📊 Final stats: {self.jobs_processed} processed, "
            f"{self.jobs_failed} failed"
        )
        logger.info("✅ Worker stopped")

    def handle_signal(self, signum, frame):
        logger.info(f"Received signal {signum}")
        self._shutdown_requested = True
        self.running = False

async def main():  # pragma: no cover
    # Kurigram uses local naive datetimes. The export and cache use UTC days.
    if hasattr(time, "tzset"):
        os.environ["TZ"] = "UTC"
        time.tzset()
    # Fail-fast: без ключа все upload'ы получат 401 от Java, job'ы будут падать
    # тихо. Симметрично с Java ApiKeyFilter, который тоже бросает на старте.
    if not settings.JAVA_API_KEY:
        logger.error("JAVA_API_KEY is empty — worker would 401 on every /api/convert. Refusing to start.")
        sys.exit(1)

    worker = ExportWorker()

    # Graceful shutdown на SIGTERM/SIGINT (Docker stop, Ctrl+C).
    # Прод — Linux-контейнер, поэтому NotImplementedError-ветка для Windows
    # не нужна: add_signal_handler работает на всех поддерживаемых платформах.
    loop = asyncio.get_running_loop()

    run_task = asyncio.current_task()
    stop_timer = None

    def _on_signal(sig):
        nonlocal stop_timer
        worker.handle_signal(sig, None)
        # Finish a short in-flight job, then unwind and leave its staging
        # record intact for restart recovery. Compose allows 60s in total.
        if run_task is not None and stop_timer is None:
            stop_timer = loop.call_later(45, run_task.cancel)

    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, _on_signal, sig)

    try:
        await worker.run()

    except KeyboardInterrupt:
        logger.info("Interrupted by user")

    except asyncio.CancelledError:
        if stop_timer is None:
            raise

    except Exception as e:
        logger.error(f"Fatal error: {e}", exc_info=True)
        sys.exit(1)
    finally:
        if stop_timer is not None:
            stop_timer.cancel()

if __name__ == "__main__":  # pragma: no cover
    asyncio.run(main())
