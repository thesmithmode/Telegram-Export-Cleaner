
from inspect import isawaitable
import json
import logging
import asyncio
import codecs
import re
import os
import shutil
import tempfile
import time
import unicodedata
from contextlib import asynccontextmanager, contextmanager
from contextvars import ContextVar
from datetime import datetime
from pathlib import Path
from typing import Optional, Union, AsyncIterator, Callable, Awaitable
from weakref import WeakValueDictionary

import httpx
from redis.exceptions import RedisError

from worker_i18n import msg
from config import settings
from export_timing import measure, record_upload, record_recap_fallback
from models import ExportedMessage, SendResponsePayload
from linked_workspace import current_export_workspace
from scheduled_delivery import DeliveryCheckUnavailable, ScheduleCancelled, check_current_run, confirmed_ids, short_retry_after as _short_retry_after
from delivery_journal import DeliveryJournal, complete_checkpoint
from text_format import (
    for_export,
    format_cached_message_line,
    format_linked_message_line,
    format_java_export_date,
    parse_keywords,
    render_message_links,
)

logger = logging.getLogger(__name__)

TELEGRAM_MAX_FILE_SIZE_BYTES = 45 * 1024 * 1024
_MAX_EXPORT_PARTS = 20
_DISK_FREE_CHECK_INTERVAL_BYTES = 16 * 1024 * 1024
# A local spool/list can satisfy every __anext__ without yielding to the event loop.
_YIELD_EVERY_ROWS = 128
_CONVERT_SENTINEL = b"\n##OK##"
_NEWLINE_RE = re.compile(r"\r\n|\r|\n")


def _permanent_convert_failure(status: int) -> bool:
    return 400 <= status < 500 and status not in (408, 429)


def _split_convert_chunk(tail: bytes, chunk: bytes) -> tuple[bytes, bytes]:
    buffered = tail + chunk
    split_at = max(0, len(buffered) - len(_CONVERT_SENTINEL))
    return buffered[:split_at], buffered[split_at:]

_BOT_TOKEN_RE = re.compile(r'/bot[^/]+/')
_HTTP_LOG_RECORD_FACTORY_INSTALLED = False
_ORIGINAL_LOG_RECORD_FACTORY = logging.getLogRecordFactory()

def is_interactive_export_task(task_id: str) -> bool:
    """Whether the bot can attach a period-selection button to this task."""
    return re.fullmatch(r"export_[0-9a-f]{16}", str(task_id)) is not None


async def record_failure_notice(redis, task_id, chat_id, message_id) -> bool:
    """Reconcile only confirmed interactive notices with the progress card."""
    if message_id is None:
        return False
    if is_interactive_export_task(task_id) and redis is not None:
        try:
            await redis.set(f"failure_notice:{task_id}", str(chat_id), ex=86400)
        except (RedisError, OSError, TimeoutError):
            logger.debug("Could not reconcile export failure notice")
    return True


def _safe_err(e: Exception) -> str:
    return _BOT_TOKEN_RE.sub('/bot<REDACTED>/', str(e))


class _BotTokenRedactionFilter(logging.Filter):
    def filter(self, record: logging.LogRecord) -> bool:
        record.msg = _BOT_TOKEN_RE.sub('/bot<REDACTED>/', record.getMessage())
        record.args = ()
        return True


def configure_httpx_logging() -> None:
    global _HTTP_LOG_RECORD_FACTORY_INSTALLED
    if not _HTTP_LOG_RECORD_FACTORY_INSTALLED:
        def _redacting_record_factory(*args, **kwargs):
            record = _ORIGINAL_LOG_RECORD_FACTORY(*args, **kwargs)
            if record.name == "httpx" or record.name.startswith("httpx."):
                record.msg = _BOT_TOKEN_RE.sub('/bot<REDACTED>/', record.getMessage())
                record.args = ()
            elif record.name == "httpcore" or record.name.startswith("httpcore."):
                record.msg = _BOT_TOKEN_RE.sub('/bot<REDACTED>/', record.getMessage())
                record.args = ()
            return record

        logging.setLogRecordFactory(_redacting_record_factory)
        _HTTP_LOG_RECORD_FACTORY_INSTALLED = True

    for logger_name in ("httpx", "httpcore"):
        target_logger = logging.getLogger(logger_name)
        if not any(isinstance(f, _BotTokenRedactionFilter) for f in target_logger.filters):
            target_logger.addFilter(_BotTokenRedactionFilter())


configure_httpx_logging()

# Same Redis protocol as BotMessenger. Only one bot token is configured per
# deployment, and both processes use the same Redis database.
_BOT_API_GLOBAL = "{tec-bot-api}:global"
_BOT_API_BACKGROUND = "{tec-bot-api}:background"
_PROGRESS_ADMISSION_TIMEOUT = 1.25  # chat slot is 1s; never queue routine updates
_PROGRESS_REQUEST_TIMEOUT = 3.0
_worker_dir = Path(__file__).resolve().parent
_script_path = _worker_dir / "redis" / "bot-api-slot.lua"
if not _script_path.is_file():
    # Source checkout. The production image copies the same file from the
    # canonical Java-resource directory into /app/redis.
    _script_path = _worker_dir.parent / "src/main/resources/redis/bot-api-slot.lua"
_BOT_API_SLOT = _script_path.read_text(encoding="utf-8")


# The callback belongs to one export, never a shared HTTP client. Record the
# final acknowledgement before any cancellable post-delivery work.
DocumentConfirmation = Callable[[int], Awaitable[None] | None]
_document_confirmation: ContextVar[Optional[DocumentConfirmation]] = ContextVar(
    "document_confirmation", default=None,
)


@contextmanager
def on_document_confirmed(callback: DocumentConfirmation):
    token = _document_confirmation.set(callback)
    try:
        yield
    finally:
        _document_confirmation.reset(token)


async def _confirm_document(confirm: Optional[DocumentConfirmation], size: int) -> None:
    if confirm is not None:
        result = confirm(size)
        if isawaitable(result):
            await result


def _remove_temporary_file(path: str) -> None:
    try:
        os.unlink(path)
    except FileNotFoundError:
        pass
    except OSError as exc:
        logger.warning("Temporary export cleanup failed: %s", _safe_err(exc))


class JavaBotClient:
    # Configured by the worker, optional for standalone API clients.
    bot_rate_redis = None
    delivery_receipt_lookup = None

    def __init__(self, timeout: int = 3600, max_retries: int = 3):
        self.delivery_receipt = None
        self.scheduled_ack_journal = None
        self._recipient_locks: WeakValueDictionary[int, asyncio.Lock] = WeakValueDictionary()
        self._uploads_after = 0.0
        self.base_url = settings.JAVA_API_BASE_URL.rstrip("/")
        self.timeout = timeout
        self.max_retries = max_retries
        self.bot_token = settings.TELEGRAM_BOT_TOKEN

        # These are per-I/O inactivity limits. The worker separately enforces
        # a wall-clock deadline across the whole job.
        custom_timeout = httpx.Timeout(
            timeout=float(self.timeout),
            read=min(float(self.timeout), 600.0),
            write=300.0,
            connect=30.0,
            pool=30.0,
        )
        self._http_client = httpx.AsyncClient(timeout=custom_timeout)
        # Telegram uploads use a separate set of inactivity limits.
        self._tg_timeout = httpx.Timeout(timeout=300.0, read=300.0, write=300.0, connect=30.0)
        logger.info(f"Java API Client initialized (O(1) Memory, Timeout: {self.timeout}s)")

    async def _wait_upload_pause(self) -> None:
        # A concurrent rejection can extend the pause while we sleep.
        observed = 0.0
        while observed < self._uploads_after:
            observed = self._uploads_after
            remaining = observed - time.monotonic()
            if remaining > 0:
                await asyncio.sleep(remaining)

    async def _post(self, url: str, **kwargs):
        terminal_message = kwargs.pop("_terminal_message", False)
        before_terminal = kwargs.pop("_before_terminal", None)
        background = kwargs.pop("_background", False)
        wait_for_progress_slot = kwargs.pop("_wait_for_progress_slot", False)
        abort_if = kwargs.pop("_abort_if", None)
        before_upload = kwargs.pop("_before_upload", None)
        abort_upload = kwargs.pop("_abort_upload", None)

        async def admit_bot_api_call() -> None:
            if self.bot_rate_redis is None or not url.startswith("https://api.telegram.org/"):
                return
            values = kwargs.get("data") or kwargs.get("json") or {}
            chat = values.get("chat_id")
            keys = [_BOT_API_GLOBAL]
            if chat is not None:
                keys.append("{tec-bot-api}:chat:" + str(chat))
            try:
                if background:
                    keys.append(_BOT_API_BACKGROUND)
                    async with asyncio.timeout(_PROGRESS_ADMISSION_TIMEOUT if wait_for_progress_slot else None):
                        while True:
                            delay = await self.bot_rate_redis.eval(_BOT_API_SLOT, len(keys), *keys, "background")
                            if delay <= 0:
                                return
                            if not wait_for_progress_slot:
                                raise httpx.PoolTimeout("Bot API background update dropped")
                            await asyncio.sleep(delay / 1000)
                async with asyncio.timeout(30 if terminal_message else 8):
                    while True:
                        delay = await self.bot_rate_redis.eval(_BOT_API_SLOT, len(keys), *keys)
                        if delay <= 0:
                            break
                        await asyncio.sleep(delay / 1000)
            except TimeoutError as exc:
                raise httpx.PoolTimeout("Bot API rate-limit admission timed out") from exc
            except RedisError:
                if background:
                    raise httpx.PoolTimeout("Bot API background admission unavailable") from None
                # A Redis outage must not suppress all failure notifications.
                # Telegram's explicit 429 handling still applies.
                logger.warning("Bot API rate limiter unavailable in Redis")

        is_upload = url.startswith("https://api.telegram.org/") and url.endswith(("/sendDocument", "/sendMediaGroup"))
        if is_upload:
            try:
                while True:
                    with measure("upload_wait"):
                        await self._wait_upload_pause()
                        deadline = self._uploads_after
                        await admit_bot_api_call()
                    if deadline != self._uploads_after:
                        continue
                    # Check the schedule and claim the journal after admission.
                    # A concurrent rejection during that check requires a fresh
                    # slot and a fresh check, but never a second journal claim.
                    if before_upload is not None and not await before_upload():
                        return None
                    if deadline == self._uploads_after:
                        break
            except (Exception, asyncio.CancelledError):
                # Admission can repeat after the journal claim. Only here is it
                # certain that no upload request has reached the transport.
                if abort_upload is not None:
                    await abort_upload()
                raise
        else:
            await admit_bot_api_call()
        if abort_if and await abort_if():
            return None
        if before_terminal is not None:
            await before_terminal()
        if wait_for_progress_slot:
            async with asyncio.timeout(_PROGRESS_REQUEST_TIMEOUT):
                return await self._http_client.post(url, **kwargs)
        if is_upload:
            with measure("upload"):
                response = await self._http_client.post(url, **kwargs)
            count = len(kwargs.get("files", {}))
            if response.status_code == 429:
                record_upload(0, throttled=True)
                # A delay hint can pace other uploads, never authorize replay.
                if delay := _short_retry_after(response, require_rejection=False):
                    self._uploads_after = max(self._uploads_after, time.monotonic() + delay)
            elif count and confirmed_ids(response, count):
                record_upload(count)
        else:
            response = await self._http_client.post(url, **kwargs)
        if terminal_message and url.endswith("/sendMessage") and response.status_code == 429:
            retry_after = _short_retry_after(response)
            if not retry_after:
                return response
            await asyncio.sleep(retry_after)
            await admit_bot_api_call()
            if before_terminal is not None:
                await before_terminal()
            # Only Telegram's explicit rejection is safe to replay. Transport
            # failures from either request propagate without another attempt.
            return await self._http_client.post(url, **kwargs)
        return response

    async def send_response(self, payload: SendResponsePayload) -> bool:
        if payload.status == "failed":
            if payload.error and payload.user_chat_id and self.bot_token:
                if payload.source == "subscription":
                    try:
                        return await self.notify_scheduled_failure(payload, payload.error, payload.error_code)
                    except (ScheduleCancelled, DeliveryCheckUnavailable):
                        # The failed outcome was recorded. Never send without a current schedule.
                        return False
                return await self.notify_user_failure(
                    payload.user_chat_id, payload.task_id, payload.error, payload.error_code,
                    **({"language": payload.language} if payload.language else {}),
                )
            return not payload.user_chat_id

        if payload.user_chat_id and not self.bot_token:
            logger.error("Missing Telegram delivery token for %s", payload.task_id)
            return False

        # Нет сообщений за выбранный период — отдаём пользователю человеко-
        # читаемое уведомление через sendMessage и не ходим в Java.
        # Ранее пустой JSON {"messages":[]} проходил через /api/convert,
        # но Telegram отклоняет отправку пустого документа, и пользователь
        # получал "Не удалось отправить файл. Попробуйте снова."
        if payload.actual_count == 0:
            # messages может быть async-генератором (из _export_with_date_cache
            # и т.п.) — при early return он иначе висит открытым и держит
            # ресурсы (SQLite-курсор, внутренний батч). Закрываем явно.
            aclose = getattr(payload.messages, "aclose", None)
            if callable(aclose):
                try:
                    await aclose()
                except Exception as e:
                    logger.debug(f"aclose() on empty messages iterator raised: {e}")
            if payload.user_chat_id and self.bot_token:
                return await self.send_empty_export(payload)
            return True

        # 1. Stream messages directly to a temporary file on disk (Memory O(1))
        if payload.preserve_links:
            tmp_path = await self._stream_to_temp_json(
                payload.messages, payload.actual_count, preserve_links=True
            )
        else:
            tmp_path = await self._stream_to_temp_json(payload.messages, payload.actual_count)

        try:
            file_size_mb = os.path.getsize(tmp_path) / (1024 * 1024)
            logger.info(f"📤 Streaming {file_size_mb:.2f} MB from disk (task {payload.task_id})")

            # 2. Upload using httpx streaming capabilities and keep the converted
            # response on disk. Do not materialize large exports in worker memory.
            cleaned_path = await self._upload_file_to_java(
                tmp_path,
                from_date=payload.from_date,
                to_date=payload.to_date,
                keywords=payload.keywords,
                exclude_keywords=payload.exclude_keywords,
                task_id=payload.task_id,
                bot_user_id=payload.user_id,
                chat_title=payload.chat_title,
                messages_count=payload.actual_count,
                **({"preserve_links": True} if payload.preserve_links else {}),
            )
        finally:
            try:
                os.unlink(tmp_path)
            except FileNotFoundError:
                pass

        if cleaned_path is None:
            logger.error(f"❌ Java API processing failed for task {payload.task_id}")
            if payload.user_chat_id and self.bot_token:
                # Cancellation may have been accepted while Java was converting.
                async with self._notification(payload) as guard:
                    await self.notify_user_failure(
                        payload.user_chat_id, payload.task_id, "Processing service unavailable", "UNAVAILABLE", **guard,
                        **({"language": payload.language} if payload.language else {}),
                    )
            return False

        try:
            payload.converted_bytes = os.path.getsize(cleaned_path)
            # Защита от невидимых non-whitespace символов (BOM, ZWSP, ZWJ, форматирование):
            # Java-фильтр пропускает их, Telegram отклоняет sendDocument с пустым телом.
            if await self._file_is_effectively_empty(cleaned_path):
                payload.converted_bytes = 0
                logger.info(
                    f"ℹ️ Task {payload.task_id}: Java returned empty text "
                    f"(actual_count={payload.actual_count}) — notifying user "
                    f"instead of uploading empty document"
                )
                if payload.user_chat_id and self.bot_token:
                    return await self.send_empty_export(payload)
                return True

            # 3. Deliver cleaned text to user
            if payload.user_chat_id and self.bot_token:
                filename = self._build_filename(
                    payload.chat_title,
                    payload.from_date,
                    payload.to_date,
                    payload.chat_username,
                    period_preset=payload.period_preset,
                    complete_history=payload.complete_history,
                )
                sent = await self._send_export(payload, cleaned_path, filename)
                if not sent:
                    await self._notify_upload_failure(payload)
                    return False

            return True
        finally:
            _remove_temporary_file(cleaned_path)

    async def send_cached_response_direct(
        self,
        payload: SendResponsePayload,
        cache=None,
        cache_context: Optional[dict] = None,
    ) -> tuple[bool, Optional[int]]:
        if payload.status != "completed" or payload.actual_count == 0 or (payload.user_chat_id and not self.bot_token):
            return await self.send_response(payload), None

        started_at = time.monotonic()
        artifact_eligible = not payload.preserve_links and self._is_full_artifact_eligible(
            payload, cache, cache_context
        )
        if artifact_eligible:
            artifact_lookup_started = time.monotonic()
            artifact = await cache.get_full_export_artifact(
                cache_context["chat_id"],
                cache_context.get("topic_id", 0),
                cache_context["coverage_max_id"],
                cache_context["message_count"],
            )
            logger.info(
                "Task %s: artifact exact lookup took %.3fs hit=%s",
                payload.task_id,
                time.monotonic() - artifact_lookup_started,
                artifact is not None,
            )
            if artifact is not None:
                artifact_path, artifact_size = artifact
                upload_started = time.monotonic()
                if payload.user_chat_id and self.bot_token:
                    filename = self._build_filename(
                        payload.chat_title,
                        payload.from_date,
                        payload.to_date,
                        payload.chat_username,
                        period_preset=payload.period_preset,
                        complete_history=payload.complete_history,
                    )
                    sent = await self._send_export(payload, artifact_path, filename)
                    if not sent:
                        await self._notify_upload_failure(payload)
                        return False, artifact_size
                logger.info(
                    "Task %s: sent cached export artifact size=%d upload=%.3fs total=%.3fs",
                    payload.task_id,
                    artifact_size,
                    time.monotonic() - upload_started,
                    time.monotonic() - started_at,
                )
                return True, artifact_size

            cleaned_path = await self._try_extend_full_export_artifact(
                payload,
                cache,
                cache_context,
            )
        else:
            cleaned_path = None

        if cleaned_path is None:
            stream_started = time.monotonic()
            cleaned_path = await self._stream_messages_to_cleaned_text(
                payload,
                cache=cache,
                cache_context=cache_context,
            )
            logger.info(
                "Task %s: direct export stream stage took %.3fs",
                payload.task_id,
                time.monotonic() - stream_started,
            )
        if cleaned_path is None:
            logger.info(
                "Task %s: direct cached export returned empty text "
                "(actual_count=%s)",
                payload.task_id,
                payload.actual_count,
            )
            if payload.user_chat_id and self.bot_token:
                delivered = await self.send_empty_export(payload)
                return delivered, 0
            return True, 0

        try:
            count_started = time.monotonic()
            bytes_count = self._count_export_text_bytes(cleaned_path)
            logger.info(
                "Task %s: direct export byte count took %.3fs bytes=%d",
                payload.task_id,
                time.monotonic() - count_started,
                bytes_count,
            )
            if await self._file_is_effectively_empty(cleaned_path):
                logger.info(
                    "Task %s: direct cached export is effectively empty "
                    "(actual_count=%s)",
                    payload.task_id,
                    payload.actual_count,
                )
                if payload.user_chat_id and self.bot_token:
                    delivered = await self.send_empty_export(payload)
                    return delivered, 0
                return True, 0

            if payload.user_chat_id and self.bot_token:
                filename = self._build_filename(
                    payload.chat_title,
                    payload.from_date,
                    payload.to_date,
                    payload.chat_username,
                    period_preset=payload.period_preset,
                    complete_history=payload.complete_history,
                )
                upload_started = time.monotonic()
                sent = await self._send_export(payload, cleaned_path, filename)
                logger.info(
                    "Task %s: export delivery took %.3fs",
                    payload.task_id,
                    time.monotonic() - upload_started,
                )
                if not sent:
                    await self._notify_upload_failure(payload)
                    return False, bytes_count
            if artifact_eligible:
                try:
                    save_started = time.monotonic()
                    await cache.save_full_export_artifact(
                        chat_id=cache_context["chat_id"],
                        topic_id=cache_context.get("topic_id", 0),
                        coverage_max_id=cache_context["coverage_max_id"],
                        message_count=cache_context["message_count"],
                        source_path=cleaned_path,
                    )
                    logger.info(
                        "Task %s: export artifact save took %.3fs",
                        payload.task_id,
                        time.monotonic() - save_started,
                    )
                except Exception as exc:
                    logger.warning(
                        "Task %s: export artifact save skipped: %s",
                        payload.task_id,
                        _safe_err(exc),
                    )
            logger.info(
                "Task %s: direct cached export total took %.3fs",
                payload.task_id,
                time.monotonic() - started_at,
            )
            return True, bytes_count
        finally:
            _remove_temporary_file(cleaned_path)

    @staticmethod
    def _is_full_artifact_eligible(
        payload: SendResponsePayload,
        cache,
        cache_context: Optional[dict],
    ) -> bool:
        if cache is None or not cache_context:
            return False
        if not cache_context.get("full_export"):
            return False
        if payload.from_date or payload.to_date or payload.keywords or payload.exclude_keywords:
            return False
        return (
            cache_context.get("coverage_max_id") is not None
            and cache_context.get("message_count") is not None
        )

    async def _try_extend_full_export_artifact(
        self,
        payload: SendResponsePayload,
        cache,
        cache_context: dict,
    ) -> Optional[str]:
        getter = getattr(cache, "get_latest_full_export_artifact", None)
        if not callable(getter):
            return None
        lookup_started = time.monotonic()
        previous = await getter(
            cache_context["chat_id"],
            cache_context.get("topic_id", 0),
            cache_context["coverage_max_id"],
            cache_context["message_count"],
        )
        logger.info(
            "Task %s: artifact base lookup took %.3fs hit=%s",
            payload.task_id,
            time.monotonic() - lookup_started,
            previous is not None,
        )
        if previous is None:
            return None

        artifact_path, artifact_size, previous_max_id, previous_count = previous
        current_max_id = int(cache_context["coverage_max_id"])
        current_count = int(cache_context["message_count"])
        if previous_max_id >= current_max_id or previous_count > current_count:
            return None
        # The total can grow even when a trimmed prefix lost messages. Count
        # only the rows covered by this artifact, including non-text messages.
        prefix_count = await cache.count_messages(
            cache_context["chat_id"], 0, previous_max_id, topic_id=cache_context.get("topic_id", 0)
        )
        if prefix_count != previous_count:
            return None

        fd, output_path = self._mkstemp(suffix=".txt", prefix="tg_direct_inc_")
        appended = 0
        started = time.monotonic()
        try:
            with os.fdopen(fd, "wb") as out, open(artifact_path, "rb") as src:
                # The prefix and appended lines coexist with the old artifact.
                # Reserve the entire known copy plus one unchecked write window.
                if not self._has_free_disk_for_write(output_path, artifact_size + _DISK_FREE_CHECK_INTERVAL_BYTES):
                    raise OSError("Not enough free disk space to extend export")
                # Both files are owned by this task: stop between blocks, not
                # in a background writer that might outlive their cleanup.
                copy_block = 1024 * 1024
                while block := src.read(copy_block):
                    out.write(block)
                    if len(block) == copy_block:
                        await asyncio.sleep(0)
                bytes_since_disk_check = 0
                if artifact_size > 0:
                    src.seek(-1, os.SEEK_END)
                    if src.read(1) != b"\n":
                        out.write(b"\n")
                        bytes_since_disk_check += 1
                lines_iter = cache.iter_export_lines(
                    cache_context["chat_id"],
                    previous_max_id + 1,
                    current_max_id,
                    topic_id=cache_context.get("topic_id", 0),
                )
                scanned = 0
                async for line in lines_iter:
                    scanned += 1
                    if scanned % _YIELD_EVERY_ROWS == 0:
                        await asyncio.sleep(0)
                    if line is None:
                        continue
                    encoded = line.encode("utf-8") + b"\n"
                    if bytes_since_disk_check + len(encoded) >= _DISK_FREE_CHECK_INTERVAL_BYTES:
                        out.flush()
                        if not self._has_free_disk_for_write(
                            output_path, _DISK_FREE_CHECK_INTERVAL_BYTES + len(encoded)
                        ):
                            raise OSError("Export extension exhausted the disk reserve")
                        bytes_since_disk_check = 0
                    out.write(encoded)
                    bytes_since_disk_check += len(encoded)
                    appended += 1
            logger.info(
                "Task %s: extended export artifact from max_id=%d to %d "
                "with %d lines in %.3fs",
                payload.task_id,
                previous_max_id,
                current_max_id,
                appended,
                time.monotonic() - started,
            )
            return output_path
        except BaseException:
            try:
                os.unlink(output_path)
            except FileNotFoundError:
                pass
            raise

    async def _stream_to_temp_json(
        self,
        messages: Union[list[ExportedMessage], AsyncIterator[ExportedMessage]],
        count: int,
        preserve_links: bool = False,
    ) -> str:
        fd, tmp_path = self._mkstemp(suffix=".json", prefix="tg_stream_")
        bytes_since_disk_check = 0
        try:
            if not self._has_free_disk_for_write(
                tmp_path, _DISK_FREE_CHECK_INTERVAL_BYTES
            ):
                os.close(fd)
                raise OSError("Not enough free disk space for export staging")
            with os.fdopen(fd, "wb") as f:
                f.write(f'{{"type":"personal_chat","name":"Export","message_count":{count},"messages":['.encode("utf-8"))

                first = True
                msgs_iter = messages if not isinstance(messages, list) else self._iter_list(messages)

                scanned = 0
                async for message in msgs_iter:
                    scanned += 1
                    if scanned % _YIELD_EVERY_ROWS == 0:
                        await asyncio.sleep(0)
                    message = for_export(message)
                    m_dict = message.model_dump(exclude_none=True)
                    if preserve_links:
                        rendered = render_message_links(message.text, message.text_entities)
                        if rendered != message.text:
                            m_dict["rendered_text"] = rendered
                    if m_dict.get("text_entities"):
                        m_dict["text_entities"] = self._transform_entities(m_dict.get("text") or "", m_dict["text_entities"])

                    encoded = json.dumps(m_dict, ensure_ascii=False).encode("utf-8")
                    if not first:
                        encoded = b"," + encoded
                    bytes_since_disk_check += len(encoded)
                    if bytes_since_disk_check >= _DISK_FREE_CHECK_INTERVAL_BYTES:
                        if not self._has_free_disk_for_write(tmp_path, bytes_since_disk_check):
                            raise OSError("Export staging exhausted the disk reserve")
                        bytes_since_disk_check = 0
                    f.write(encoded)
                    first = False

                f.write(b"]}")
        except BaseException:
            try:
                os.unlink(tmp_path)
            except FileNotFoundError:
                pass
            except Exception as cleanup_err:
                logger.warning(f"Failed to clean up temp file {tmp_path}: {cleanup_err}")
            raise
        return tmp_path

    async def _stream_messages_to_cleaned_text(
        self,
        payload: SendResponsePayload,
        cache=None,
        cache_context: Optional[dict] = None,
    ) -> Optional[str]:
        fd, output_path = self._mkstemp(suffix=".txt", prefix="tg_direct_")
        written = 0
        bytes_since_disk_check = 0
        disk_exhausted = False
        include_keywords = self._parse_keywords(payload.keywords)
        exclude_keywords = self._parse_keywords(payload.exclude_keywords)
        try:
            if not self._has_free_disk_for_write(
                output_path,
                _DISK_FREE_CHECK_INTERVAL_BYTES,
            ):
                os.close(fd)
                try:
                    os.unlink(output_path)
                except FileNotFoundError:
                    pass
                raise OSError(f"Not enough free disk space for direct export task {payload.task_id}")

            lines_iter = None
            linked_messages_iter = None
            if cache is not None and cache_context:
                if payload.preserve_links and cache_context.get("range_type") == "date":
                    linked_messages_iter = cache.iter_messages_by_date(
                        cache_context["chat_id"], cache_context.get("from_date"),
                        cache_context.get("to_date"), topic_id=cache_context.get("topic_id", 0),
                    )
                elif payload.preserve_links:
                    linked_messages_iter = cache.iter_messages(
                        cache_context["chat_id"], cache_context.get("low_id", 0),
                        cache_context.get("high_id", 2 ** 62), topic_id=cache_context.get("topic_id", 0),
                    )
                elif cache_context.get("range_type") == "date":
                    lines_iter = cache.iter_export_lines(
                        cache_context["chat_id"],
                        topic_id=cache_context.get("topic_id", 0),
                        from_date=cache_context.get("from_date"),
                        to_date=cache_context.get("to_date"),
                        include_keywords=include_keywords,
                        exclude_keywords=exclude_keywords,
                    )
                else:
                    lines_iter = cache.iter_export_lines(
                        cache_context["chat_id"],
                        cache_context.get("low_id", 0),
                        cache_context.get("high_id", 2 ** 62),
                        topic_id=cache_context.get("topic_id", 0),
                        include_keywords=include_keywords,
                        exclude_keywords=exclude_keywords,
                    )
            msgs_iter = None
            if lines_iter is None and linked_messages_iter is None:
                msgs_iter = (
                    payload.messages
                    if not isinstance(payload.messages, list)
                    else self._iter_list(payload.messages)
                )
            with os.fdopen(fd, "w", encoding="utf-8", newline="") as out:
                source_iter = lines_iter if lines_iter is not None else (linked_messages_iter or msgs_iter)
                scanned = 0
                async for item in source_iter:
                    # Count input (not written lines) so an all-filtered export stays cancellable.
                    scanned += 1
                    if scanned % _YIELD_EVERY_ROWS == 0:
                        await asyncio.sleep(0)
                    if lines_iter is not None:
                        line = item
                    elif payload.preserve_links:
                        line = format_linked_message_line(
                            item, include_keywords=include_keywords, exclude_keywords=exclude_keywords,
                        )
                    else:
                        line = self._format_cached_message_line(
                            item,
                            include_keywords=include_keywords,
                            exclude_keywords=exclude_keywords,
                        )
                    if line is None:
                        continue
                    encoded_len = len(line.encode("utf-8")) + 1
                    bytes_since_disk_check += encoded_len
                    if bytes_since_disk_check >= _DISK_FREE_CHECK_INTERVAL_BYTES:
                        if not self._has_free_disk_for_write(
                            output_path,
                            _DISK_FREE_CHECK_INTERVAL_BYTES,
                        ):
                            logger.error("Export temp disk reserve exhausted for task %s", payload.task_id)
                            disk_exhausted = True
                            break
                        bytes_since_disk_check = 0
                    out.write(line)
                    out.write("\n")
                    written += 1
        except (Exception, asyncio.CancelledError):
            try:
                os.unlink(output_path)
            except FileNotFoundError:
                pass
            raise

        if disk_exhausted:
            try:
                os.unlink(output_path)
            except FileNotFoundError:
                pass
            raise OSError(f"Not enough free disk space for direct export task {payload.task_id}")

        if written == 0:
            try:
                os.unlink(output_path)
            except FileNotFoundError:
                pass
            return None

        logger.info("Direct cached export formatted %d lines for task %s", written, payload.task_id)
        return output_path

    @classmethod
    def _format_cached_message_line(
        cls,
        msg: ExportedMessage,
        include_keywords: Optional[list[str]] = None,
        exclude_keywords: Optional[list[str]] = None,
    ) -> Optional[str]:
        return format_cached_message_line(
            msg,
            include_keywords=include_keywords,
            exclude_keywords=exclude_keywords,
        )

    @staticmethod
    def _format_java_export_date(date_str: Optional[str]) -> str:
        return format_java_export_date(date_str)

    @staticmethod
    def _parse_keywords(raw: Optional[str]) -> list[str]:
        return parse_keywords(raw)

    def _mkstemp(self, suffix: str, prefix: str) -> tuple[int, str]:
        temp_dir = current_export_workspace() or settings.EXPORT_TEMP_DIR
        if temp_dir:
            os.makedirs(temp_dir, exist_ok=True)
        return tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=temp_dir or None)

    @staticmethod
    def _count_export_text_bytes(file_path: str) -> int:
        return os.path.getsize(file_path)

    @staticmethod
    def _min_free_disk_bytes() -> int:
        return max(0, int(settings.EXPORT_MIN_FREE_DISK_MB)) * 1024 * 1024

    def _has_free_disk_for_write(self, path: str, bytes_to_write: int = 0) -> bool:
        required = self._min_free_disk_bytes() + max(0, bytes_to_write)
        if required <= 0:
            return True

        directory = os.path.dirname(path) or "."
        try:
            free = shutil.disk_usage(directory).free
        except OSError as e:
            logger.error("Cannot check free disk space for %s: %s", directory, _safe_err(e))
            return False

        if free < required:
            logger.error(
                "Not enough free disk space for export temp file: free=%dMB required=%dMB dir=%s",
                free // (1024 * 1024),
                required // (1024 * 1024),
                directory,
            )
            return False
        return True

    async def _iter_list(self, lst):
        for item in lst: yield item


    @staticmethod
    def _java_api_headers() -> dict[str, str]:
        if settings.JAVA_API_KEY:
            return {"X-API-Key": settings.JAVA_API_KEY}
        return {}

    async def _upload_file_to_java(
        self,
        file_path: str,
        from_date: Optional[str] = None,
        to_date: Optional[str] = None,
        keywords: Optional[str] = None,
        exclude_keywords: Optional[str] = None,
        task_id: Optional[str] = None,
        bot_user_id: Optional[int] = None,
        chat_title: Optional[str] = None,
        messages_count: Optional[int] = None,
        subscription_id: Optional[int] = None,
        preserve_links: bool = False,
    ) -> Optional[str]:
        """Upload JSON to Java and stream the cleaned text into a temp file."""
        url = f"{self.base_url}/api/convert"

        data = {}
        if from_date: data["startDate"] = from_date[:10]
        if to_date: data["endDate"] = to_date[:10]
        if keywords: data["keywords"] = keywords
        if exclude_keywords: data["excludeKeywords"] = exclude_keywords
        if task_id: data["taskId"] = task_id
        if bot_user_id is not None: data["botUserId"] = str(bot_user_id)
        if chat_title: data["chatTitle"] = chat_title
        if messages_count: data["messagesCount"] = str(messages_count)
        if subscription_id is not None: data["subscriptionId"] = str(subscription_id)
        if preserve_links:
            data["preserveLinks"] = "true"

        retry_count = 0
        while retry_count <= self.max_retries:
            output_path = None
            keep_output = False
            try:
                with open(file_path, "rb") as f:
                    files = {"file": ("result.json", f, "application/json")}
                    async with self._http_client.stream(
                        "POST",
                        url,
                        files=files,
                        data=data,
                        headers={**self._java_api_headers(), **({"X-Export-Task": task_id} if task_id else {})},
                    ) as response:
                        if response.status_code == 200:
                            output_path = await self._stream_convert_response_to_file(
                                response.aiter_bytes(),
                                task_id=task_id,
                            )
                            if output_path is not None:
                                keep_output = True
                                return output_path
                        else:
                            logger.error("Java export API returned status %d", response.status_code)
                            if _permanent_convert_failure(response.status_code):
                                return None

            except (FileNotFoundError, PermissionError) as fs_err:
                # Файл пропал или /tmp read-only — ретрай бесполезен.
                logger.error(f"Export file unavailable {file_path}: {fs_err}")
                return None
            except Exception as e:
                # Прочие OSError (disk full, transient FS issue) и сетевые ошибки → retry.
                logger.error(f"Upload to Java failed (attempt {retry_count + 1}): {_safe_err(e)}")
            finally:
                if output_path is not None and not keep_output:
                    try:
                        os.unlink(output_path)
                    except FileNotFoundError:
                        pass

            retry_count += 1
            if retry_count <= self.max_retries:
                await asyncio.sleep(settings.RETRY_BASE_DELAY * retry_count)

        return None

    async def _stream_convert_response_to_file(
        self,
        chunks: AsyncIterator[bytes],
        task_id: Optional[str] = None,
    ) -> Optional[str]:
        fd, output_path = self._mkstemp(suffix=".txt", prefix="tg_cleaned_")
        total_size = 0
        bytes_since_disk_check = 0
        tail = b""
        success = False
        try:
            if not self._has_free_disk_for_write(
                output_path,
                _DISK_FREE_CHECK_INTERVAL_BYTES,
            ):
                os.close(fd)
                return None

            with os.fdopen(fd, "wb") as out:
                async for chunk in chunks:
                    if not chunk:
                        continue
                    total_size += len(chunk)

                    data, tail = _split_convert_chunk(tail, chunk)
                    if data:
                        bytes_since_disk_check += len(data)
                        if bytes_since_disk_check >= _DISK_FREE_CHECK_INTERVAL_BYTES:
                            if not self._has_free_disk_for_write(
                                output_path,
                                _DISK_FREE_CHECK_INTERVAL_BYTES,
                            ):
                                logger.error("Export temp disk reserve exhausted for task %s", task_id)
                                return None
                            bytes_since_disk_check = 0
                        out.write(data)

                if tail != _CONVERT_SENTINEL:
                    logger.error(
                        "Java /api/convert response truncated — sentinel missing (%d bytes)",
                        total_size,
                    )
                    return None

            success = True
            return output_path
        except Exception as e:
            logger.error("Java /api/convert response stream failed for task %s: %s", task_id, _safe_err(e))
            return None
        finally:
            if not success:
                try:
                    os.unlink(output_path)
                except FileNotFoundError:
                    pass

    @staticmethod
    def _transform_entities(text: str, entities: list[dict]) -> list[dict]:
        if not entities or not text: return entities
        res = []
        try:
            text_utf16 = text.encode('utf-16-le')
            for e in entities:
                off, length = e.get("offset", 0), e.get("length", 0)
                byte_off, byte_end = off * 2, (off + length) * 2
                new_e = {
                    "type": e.get("type", "plain"),
                    "text": text_utf16[byte_off:byte_end].decode('utf-16-le')
                }
                if "url" in e: new_e["href"] = e["url"]
                if "user_id" in e: new_e["user_id"] = e["user_id"]
                if e.get("language") is not None: new_e["language"] = e["language"]
                if e.get("custom_emoji_id") is not None:
                    new_e["document_id"] = e["custom_emoji_id"]
                res.append(new_e)
            return res
        except Exception as e:
            logger.warning("Entity transformation failed, returning original: %s", e)
            return entities

    @staticmethod
    def _sanitize_filename(name: str) -> str:
        name = re.sub(r'[^\w\s\-.]', '', name)
        return re.sub(r'\s+', '_', name.strip())[:80] or "export"

    @staticmethod
    def _build_filename(title, f_date, t_date, username=None, *,
                        period_preset=None, complete_history=None) -> str:
        base_source = username or title or "export"
        base = JavaBotClient._sanitize_filename(base_source)
        if complete_history is True:
            return f"{base}_all.txt"
        if period_preset:
            return f"{base}_{period_preset}.txt"
        if f_date and t_date:
            return f"{base}_{f_date[:10]}_{t_date[:10]}.txt"
        if f_date:
            return f"{base}_from_{f_date[:10]}.txt"
        if t_date:
            return f"{base}_to_{t_date[:10]}.txt"
        return f"{base}_{'history' if complete_history is False else 'all'}.txt"

    @staticmethod
    def _scheduled_journal():
        from delivery_journal import ScheduledDeliveryJournal
        return ScheduledDeliveryJournal(Path(settings.CACHE_DB_PATH).with_name("scheduled-delivery.db"))

    async def _checkpoint_scheduled_delivery(self, payload, delivery_id, size, confirm):
        # Telegram has accepted every part. A shutdown may wait for this one
        # bounded SQLite write, but unrelated exports and their leases must not.
        journal = self.scheduled_ack_journal
        if journal is None:
            raise DeliveryCheckUnavailable("Scheduled acknowledgement journal is unavailable")

        async def checkpoint():
            try:
                await asyncio.to_thread(journal.store_scheduled_ack, payload.task_id, payload.user_id, delivery_id)
            except Exception as exc:
                # The worker can persist the missing ACK with the success receipt.
                # Never turn an accepted document into a delivery failure.
                if confirm is None:
                    raise DeliveryCheckUnavailable("Scheduled acknowledgement not saved") from exc
                logger.exception("Deferring scheduled acknowledgement for %s", payload.task_id)
                payload._pending_ack_id = delivery_id
                await _confirm_document(confirm, size)
                return False
            await _confirm_document(confirm, size)
            return True

        return await complete_checkpoint(checkpoint())

    async def _record_completion(self, payload, journal=None, *, cancelled=False):
        def record():
            (journal or self._scheduled_journal()).completed(
                payload.task_id, payload.user_id, payload.subscription_id, cancelled=cancelled)
        try:
            await asyncio.to_thread(record)
        except Exception:
            # Missing retention metadata must never turn a delivered export into a retry.
            logger.warning("Scheduled completion metadata unavailable for %s", payload.task_id)

    async def retire_scheduled_deliveries(self):
        if self.scheduled_ack_journal is None:
            return
        journal = await asyncio.to_thread(self._scheduled_journal)
        batch = await asyncio.to_thread(journal.due_for_retirement, self.scheduled_ack_journal)
        if not batch:
            return
        response = await self._post(f"{self.base_url}/api/internal/scheduled-recaps/retire",
                                    headers=self._java_api_headers(), json=batch, timeout=10)
        response.raise_for_status()
        approved = response.json()
        candidates = {item["taskId"] for item in batch}
        if not isinstance(approved, list) or not all(isinstance(key, str) and key in candidates for key in approved):
            raise ValueError("Invalid scheduled retirement response")
        await asyncio.to_thread(journal.retire, approved)

    async def retry_scheduled_acks(self):
        """Retry durable acknowledgements independently of Telegram delivery."""
        if self.scheduled_ack_journal is None:
            return
        # SQLite may wait for the retirement writer (or another connection).
        # Waiting on the event loop would stall every export and heartbeat.
        pending = await asyncio.to_thread(self.scheduled_ack_journal.pending_scheduled_acks, due_only=True)
        for task_id, owner, delivery_id in pending:
            await self._ack_scheduled_delivery(task_id, owner, delivery_id)

    async def _ack_scheduled_delivery(self, task_id, owner, delivery_id):
        from urllib.parse import quote
        journal = self.scheduled_ack_journal
        try:
            url = f"{self.base_url}/api/internal/scheduled-recaps/{quote(task_id, safe='')}/ack"
            body = {"owner": owner, "deliveryId": delivery_id}
            stage = await asyncio.to_thread(journal.claim_scheduled_ack, task_id, owner, delivery_id)
            if stage is None:
                return
            if stage == 2:
                body["repeatedConflict"] = True
            try:
                # Bound the whole POST within the first attempt's 30s reservation.
                async with asyncio.timeout(10):
                    response = await self._post(url, headers=self._java_api_headers(),
                                                json=body, timeout=10)
                if response.status_code not in (404, 409) and response.status_code >= 400:
                    response.raise_for_status()
            except Exception:
                if stage == 0:
                    await asyncio.to_thread(journal.release_first_ack, task_id)
                raise
            # Java returns 404 for an absent/mismatched delivery and 409 for
            # an invalid state. A proxy or a transient state can also cause
            # these responses. Keep the durable receipt and retry slowly.
            if response.status_code in (404, 409):
                await asyncio.to_thread(journal.defer_scheduled_ack, task_id, owner, delivery_id)
                logger.warning("Scheduled acknowledgement deferred for %s (HTTP %s)", task_id, response.status_code)
                return
            if response.status_code != 200:
                await asyncio.to_thread(journal.delay_uncommitted_ack, task_id)
                logger.warning("Scheduled acknowledgement uncommitted for %s (HTTP %s)", task_id, response.status_code)
                return
            await asyncio.to_thread(journal.remove_scheduled_ack, task_id, owner, delivery_id)
        except Exception as exc:
            logger.warning("Scheduled acknowledgement pending for %s: %s", task_id, _safe_err(exc))

    def _recipient_lock(self, chat_id: int) -> asyncio.Lock:
        return self._recipient_locks.setdefault(chat_id, asyncio.Lock())

    async def _send_export(self, payload, path, filename):
        # A scheduled TXT can wait for AI without blocking the recipient.
        # Keep each multipart delivery together, including its final recap.
        if payload.source == "subscription" and payload.subscription_id is not None:
            if payload._before_scheduled_wait is not None:
                await payload._before_scheduled_wait()
            return await self._deliver_export(payload, path, filename)
        async with self._recipient_lock(payload.user_chat_id):
            await payload.begin_delivery()
            return await self._deliver_export(payload, path, filename)

    @asynccontextmanager
    async def _notification(self, payload, *, begin_delivery=True):
        async def current():
            await check_current_run(lambda: self.check_schedule(payload))

        async with self._recipient_lock(payload.user_chat_id):
            await current()
            if begin_delivery:
                await payload.begin_delivery()
            yield {"check_schedule": current} if payload.source == "subscription" else {}

    async def notify_scheduled_failure(self, job, error, code):
        # Failure was already finalized; check both sides of rate admission, without claiming file delivery.
        async with self._notification(job, begin_delivery=False) as guard:
            return await self.notify_user_failure(
                job.user_chat_id, job.task_id, error, code,
                **({"language": job.language} if job.language else {}), **guard,
            )

    async def send_empty_export(self, payload, *, subscription_title=None):
        async with self._notification(payload) as guard:
            language = {"language": payload.language} if payload.language else {}
            if subscription_title is not None:
                return await self.notify_subscription_empty(
                    payload.user_chat_id, subscription_title, payload.from_date, payload.to_date, **guard, **language
                )
            return await self.notify_empty_export(
                payload.user_chat_id, payload.task_id, payload.from_date, payload.to_date, **guard, **language
            )

    async def check_schedule(self, payload):
        from urllib.parse import quote

        if getattr(payload, 'source', None) != 'subscription':
            return
        if not payload.subscription_id or not payload.user_id or payload.user_id != payload.user_chat_id:
            raise ScheduleCancelled()
        url = f"{self.base_url}/api/internal/scheduled-recaps/{quote(payload.task_id, safe='')}/current"
        response = await self._http_client.get(url, params={"owner": payload.user_id,
                                               "subscriptionId": payload.subscription_id},
                                               headers=self._java_api_headers(), timeout=30)
        response.raise_for_status()
        current = response.json()["current"]
        if not isinstance(current, bool):
            raise ValueError("Invalid schedule check")
        if not current:
            raise ScheduleCancelled()

    async def _scheduled_export(self, payload, path, filename, enabled):
        from scheduled_delivery import deliver, delivery_options, groups, prepare_scheduled
        from urllib.parse import quote

        size = os.path.getsize(path)
        root = f"{self.base_url}/api/internal/scheduled-recaps"
        url = f"{root}/{quote(payload.task_id, safe='')}"
        headers = self._java_api_headers()
        owner = payload.user_id
        result = {"status": "file_only"}

        async def delivery_status(request):
            try:
                response = await request
            except httpx.RequestError as exc:
                raise DeliveryCheckUnavailable("Scheduled recap request interrupted") from exc
            if response.status_code in (408, 429) or response.status_code >= 500:
                raise DeliveryCheckUnavailable(f"Scheduled recap unavailable (HTTP {response.status_code})")
            response.raise_for_status()
            try:
                data = response.json()
            except ValueError as exc:
                raise DeliveryCheckUnavailable("Invalid scheduled delivery response") from exc
            if not isinstance(data, dict) or data.get("status") not in (
                    "pending", "ready", "failed", "file_only", "cancelled", "delivered"):
                raise DeliveryCheckUnavailable("Invalid scheduled delivery status")
            return data

        async def status():
            return await delivery_status(self._http_client.get(
                url, params={"owner": owner}, headers=headers, timeout=30,
            ))

        if enabled:
            with measure("ai_wait"):
                large = size >= 1048576
                request = {"owner": owner, "subscriptionId": payload.subscription_id, "taskId": payload.task_id,
                           "text": "" if large else Path(path).read_text(encoding="utf-8"), "tooLarge": large}
                result = await delivery_status(prepare_scheduled(self._post, root, headers, request))
                if result["status"] in ("pending", "ready", "failed"):
                    try:
                        async with asyncio.timeout(480):
                            while True:
                                result = await status()
                                if result["status"] != "pending":
                                    break
                                await asyncio.sleep(1)
                    except TimeoutError:
                        result = await delivery_status(self._post(
                            url + "/timeout", params={"owner": owner}, headers=headers, timeout=30,
                        ))
        if result["status"] == "cancelled":
            await self._record_completion(payload, cancelled=True)
            raise ScheduleCancelled()
        state = result["status"]
        if state == "delivered":
            return True
        if state not in ("ready", "failed", "file_only"):
            return False
        if state != "file_only" and not result.get("text"):
            return False
        if state == "ready" and not DeliveryJournal.valid_delivery_id(result.get("deliveryId")):
            raise DeliveryCheckUnavailable("Invalid scheduled delivery ID")

        async def current():
            if not enabled:
                await self.check_schedule(payload)
                return True
            live = await status()
            if live["status"] == "ready" and not DeliveryJournal.valid_delivery_id(live.get("deliveryId")):
                raise ValueError("Missing scheduled delivery ID")
            if live["status"] == "cancelled":
                raise ScheduleCancelled()
            return live["status"] == state and live.get("deliveryId") == result.get("deliveryId")

        journal = await asyncio.to_thread(self._scheduled_journal)
        files = []
        split = size > TELEGRAM_MAX_FILE_SIZE_BYTES
        try:
            if split:
                parts = self._split_file_by_size(path, TELEGRAM_MAX_FILE_SIZE_BYTES,
                                                 preserve_links=getattr(payload, "preserve_links", False))
                try:
                    async for part in parts:
                        files.append((part, f"part{len(files) + 1}_{filename}"))
                        if len(files) > _MAX_EXPORT_PARTS:
                            return False
                finally:
                    await parts.aclose()
            else:
                files.append((path, filename))
            # Recheck the schedule and claim delivery only after any previous
            # upload to this recipient finishes. Cancellation remains possible.
            async with self._recipient_lock(owner):
                outcome = await deliver(
                    self, journal, payload.task_id, owner, files, result.get("text"), current,
                    before_send=getattr(payload, "begin_delivery", None),
                    **delivery_options(result),
                )
            if outcome == "cancelled":
                raise ScheduleCancelled()
            if outcome != "confirmed":
                return False
            confirm = _document_confirmation.get()
            if state == "ready":
                if await self._checkpoint_scheduled_delivery(payload, result["deliveryId"], size, confirm):
                    await self._ack_scheduled_delivery(payload.task_id, owner, result["deliveryId"])
            else:
                await _confirm_document(confirm, size)
                record_recap_fallback(result)
            # Persist the final outcome before any cancellable receipt writes.
            if self.delivery_receipt:
                offset = 0
                batches = [1] if len(files) == 1 else groups(len(files))
                for index, count in enumerate(batches):
                    try:
                        ids = await asyncio.to_thread(journal.message_ids, f"{payload.task_id}:files:{index}")
                        for (_, name), message_id in zip(files[offset:offset + count], ids, strict=True):
                            await self.delivery_receipt(payload.task_id, name, message_id)
                    except Exception:
                        logger.warning("Scheduled receipt storage failed for %s", payload.task_id)
                    offset += count
            await self._record_completion(payload, journal)
            return True
        except ScheduleCancelled:
            await self._record_completion(payload, journal, cancelled=True)
            raise
        finally:
            if split:
                for part, _ in files:
                    _remove_temporary_file(part)

    async def _notify_upload_failure(self, payload):
        # A scheduled group may already be in Telegram despite a lost response.
        if payload.source != "subscription":
            await self.notify_user_failure(
                payload.user_chat_id, payload.task_id,
                "Не удалось отправить файл. Попробуйте снова.", "UPLOAD_FAILED",
                **({"language": payload.language} if payload.language else {}),
            )

    async def _deliver_export(self, payload, file_path, filename) -> bool:
        owner = payload.user_id
        preserve_links = getattr(payload, "preserve_links", False)
        ai_requested = (
            os.environ.get("AI_ANALYSIS_ENABLED", "").lower() == "true"
            and ((payload.source == "bot" and payload.subscription_id is None)
                 or (payload.source == "subscription" and payload.subscription_id is not None))
            and owner is not None and owner > 0 and owner == payload.user_chat_id
        )
        if getattr(payload, "source", None) == "subscription" and payload.subscription_id is not None:
            if owner != payload.user_chat_id or not owner or owner <= 0:
                return False
            return await self._scheduled_export(payload, file_path, filename, ai_requested)
        labels = {"24h": "hours24", "3d": "days3", "7d": "days7", "30d": "days30"}
        language = getattr(payload, "language", None)
        caption = None
        if getattr(payload, "period_preset", None):
            caption = msg(language, "period", msg(language, labels[payload.period_preset]))
            if payload.from_date and payload.to_date:
                caption += f" ({payload.from_date[:10]} — {payload.to_date[:10]} UTC)"
            if payload.complete_history:
                caption += ". " + msg(language, "whole")
        options = {"preserve_links": True} if preserve_links else {}
        if caption:
            options["export_caption"] = caption
        if language:
            options["language"] = language
        if not ai_requested:
            return await self._send_file_path_to_user(
                payload.user_chat_id, payload.task_id, file_path, filename=filename,
                **options,
            )
        size = os.path.getsize(file_path)
        offer = None
        if size >= 1048576:
            notice = msg(language, "recap_size_notice")
            options["export_caption"] = f"{caption} · {notice}" if caption else f"{msg(language, 'complete')} · {notice}"
        elif size > 0:
            # A confirmed receipt can be replayed after a lost worker response.
            # Its original message already owns its button.
            if self.delivery_receipt_lookup is not None:
                try:
                    confirmed = await self.delivery_receipt_lookup(payload.task_id, filename)
                except Exception:
                    logger.warning("Export receipt lookup failed")
                    return False
                if confirmed is not None:
                    # Let the normal receipt path record completion as well.
                    return await self._send_file_path_to_user(
                        owner, payload.task_id, file_path, filename=filename, **options,
                    )
            offer = await self._prepare_analysis(owner, size, payload)

        if offer is not None:
            options["reply_markup"] = {"inline_keyboard": [[{
                "text": offer["label"], "callback_data": offer["callback"],
            }]]}
        sent_messages: list[int] = []
        sent = await self._send_file_path_to_user(
            owner, payload.task_id, file_path, filename=filename, sent_messages=sent_messages, **options,
        )
        if sent and sent_messages and offer is not None:
            binding = {"owner": owner, "id": offer["id"], "messageId": sent_messages[-1]}
            # Binding is idempotent. A failed bind never causes a second upload.
            for _ in range(2):
                try:
                    response = await self._post(
                        f"{self.base_url}/api/internal/ai/bind", headers=self._java_api_headers(),
                        json=binding, timeout=5,
                    )
                    if response.status_code == 200:
                        break
                except Exception:
                    pass
            else:
                logger.warning("Recap button binding was not confirmed")
        return sent

    async def _prepare_analysis(self, owner: int, size: int, payload) -> Optional[dict]:
        # Optional registration must never prevent document delivery.
        try:
            response = await self._post(
                f"{self.base_url}/api/internal/ai/offers", headers=self._java_api_headers(),
                json={"owner": owner, "messageId": 0, "bytes": size,
                      **({
                          "chatId": payload.chat_id, "taskId": payload.task_id,
                          "topicId": payload.topic_id, "limit": payload.limit,
                          "offsetId": payload.offset_id, "periodPreset": payload.period_preset,
                          "fromDate": payload.from_date, "toDate": payload.to_date,
                          "keywords": payload.keywords, "excludeKeywords": payload.exclude_keywords,
                          "preserveLinks": payload.preserve_links, "recoveryId": payload.recovery_id,
                      } if getattr(payload, "chat_id", None) is not None else {})}, timeout=5,
            )
            if response.status_code == 200:
                offer = response.json()
                if all(isinstance(offer.get(k), str) and offer[k] for k in ("id", "callback", "label")):
                    return offer
        except Exception:
            pass
        logger.warning("Recap button registration was not confirmed")
        return None

    async def _send_file_path_to_user(
        self, chat_id, task_id, file_path, filename, sent_messages=None, preserve_links=False,
        export_caption=None, language=None, reply_markup=None,
    ) -> bool:
        file_size = os.path.getsize(file_path)
        if file_size > _MAX_EXPORT_PARTS * TELEGRAM_MAX_FILE_SIZE_BYTES:
            logger.warning("Export %s exceeds the Telegram multipart limit", task_id)
            return False
        capture = {"sent_messages": sent_messages} if sent_messages is not None else {}
        if reply_markup is not None:
            capture["reply_markup"] = reply_markup

        if file_size <= TELEGRAM_MAX_FILE_SIZE_BYTES:
            if _document_confirmation.get() is not None:
                capture["complete_bytes"] = file_size
            with open(file_path, "rb") as f:
                return await self._send_single_file(
                    chat_id, task_id, f, filename, export_caption or msg(language, "complete"), **capture
                )

        if not self._has_free_disk_for_write(
            file_path, TELEGRAM_MAX_FILE_SIZE_BYTES
        ):
            raise OSError("Not enough free disk space to safely split export")

        part_no = 0
        sent_bytes = 0
        parts = self._split_file_by_size(file_path, TELEGRAM_MAX_FILE_SIZE_BYTES, preserve_links=preserve_links)
        try:
            async for part_path in parts:
                part_no += 1
                try:
                    if part_no > _MAX_EXPORT_PARTS:
                        return False
                    with open(part_path, "rb") as f:
                        # UTF-8 boundaries can make earlier parts shorter than
                        # the size cap. Only the exact last byte completes a job.
                        part_bytes = os.fstat(f.fileno()).st_size
                        if sent_bytes + part_bytes == file_size and _document_confirmation.get() is not None:
                            capture["complete_bytes"] = file_size
                        label = msg(language, "part", part_no)
                        part_caption = f"{export_caption} · {label}" if export_caption else f"✅ {label}"
                        success = await self._send_single_file(
                            chat_id, task_id, f, f"part{part_no}_{filename}", part_caption, **capture
                        )
                    if not success:
                        return False
                    sent_bytes += part_bytes
                finally:
                    _remove_temporary_file(part_path)
            return sent_bytes == file_size
        finally:
            await parts.aclose()

    async def _split_file_by_size(self, file_path: str, max_bytes: int, preserve_links=False):
        fd, part_path = self._mkstemp(suffix=".txt", prefix="tg_part_")
        current_size = 0
        bytes_since_disk_check = 0
        part = None
        try:
            if not self._has_free_disk_for_write(
                part_path, _DISK_FREE_CHECK_INTERVAL_BYTES
            ):
                os.close(fd)
                os.unlink(part_path)
                raise OSError("Not enough free disk space for export split part")
            part = os.fdopen(fd, "wb")
            with open(file_path, "rb") as src:
                # A UTF-8 cut can leave up to three bytes unused per boundary.
                # Only spend spare capacity on keeping links in a single part.
                spare = _MAX_EXPORT_PARTS * (max_bytes - 3) - os.fstat(src.fileno()).st_size if preserve_links else 0
                for row, line in enumerate(src, 1):
                    if row % _YIELD_EVERY_ROWS == 0:
                        await asyncio.sleep(0)
                    start = 0
                    while start < len(line):
                        remaining = max_bytes - current_size
                        # Keep a rendered Telegram message intact when a fresh part can fit it.
                        # Oversize lines still use the UTF-8 splitter to guarantee progress.
                        if remaining == 0 or (
                            remaining <= spare and start == 0 and remaining < len(line) <= max_bytes and b"](" in line
                        ):
                            spare -= remaining
                            part.close()
                            yield part_path
                            fd, part_path = self._mkstemp(suffix=".txt", prefix="tg_part_")
                            if not self._has_free_disk_for_write(
                                part_path, _DISK_FREE_CHECK_INTERVAL_BYTES
                            ):
                                os.close(fd)
                                os.unlink(part_path)
                                raise OSError("Not enough free disk space for export split part")
                            part = os.fdopen(fd, "wb")
                            current_size = 0
                            remaining = max_bytes

                        take = min(remaining, len(line) - start)
                        take = self._safe_utf8_cut(line[start:], take)
                        if take == 0:
                            if current_size:
                                part.close()
                                yield part_path
                                fd, part_path = self._mkstemp(suffix=".txt", prefix="tg_part_")
                                if not self._has_free_disk_for_write(
                                    part_path, _DISK_FREE_CHECK_INTERVAL_BYTES
                                ):
                                    os.close(fd)
                                    os.unlink(part_path)
                                    raise OSError("Not enough free disk space for export split part")
                                part = os.fdopen(fd, "wb")
                                current_size = 0
                                continue
                            take = min(self._utf8_char_width(line[start]), len(line) - start)

                        part.write(line[start:start + take])
                        bytes_since_disk_check += take
                        if bytes_since_disk_check >= _DISK_FREE_CHECK_INTERVAL_BYTES:
                            if not self._has_free_disk_for_write(
                                part_path, _DISK_FREE_CHECK_INTERVAL_BYTES
                            ):
                                raise OSError("Export split exhausted the disk reserve")
                            bytes_since_disk_check = 0
                        current_size += take
                        start += take

            part.close()
            if current_size:
                yield part_path
            else:
                os.unlink(part_path)
        except BaseException:
            try:
                part.close()
            except Exception:
                pass
            try:
                os.unlink(part_path)
            except FileNotFoundError:
                pass
            raise

    @staticmethod
    def _safe_utf8_cut(data: bytes, max_len: int) -> int:
        cut = min(max_len, len(data))
        while cut > 0 and cut < len(data) and (data[cut] & 0b1100_0000) == 0b1000_0000:
            cut -= 1
        return cut

    @staticmethod
    def _utf8_char_width(first_byte: int) -> int:
        if first_byte < 0b1000_0000:
            return 1
        if (first_byte & 0b1110_0000) == 0b1100_0000:
            return 2
        if (first_byte & 0b1111_0000) == 0b1110_0000:
            return 3
        if (first_byte & 0b1111_1000) == 0b1111_0000:
            return 4
        return 1

    async def _file_is_effectively_empty(self, file_path: str) -> bool:
        if os.path.getsize(file_path) == 0:
            return True

        decoder = codecs.getincrementaldecoder("utf-8")("replace")
        with open(file_path, "rb") as f:
            while True:
                chunk = f.read(64 * 1024)
                if not chunk:
                    break
                text = decoder.decode(chunk)
                if any(
                    unicodedata.category(c) not in ("Cc", "Cf", "Zs", "Zl", "Zp")
                    for c in text
                ):
                    return False
                await asyncio.sleep(0)

        tail = decoder.decode(b"", final=True)
        return not any(
            unicodedata.category(c) not in ("Cc", "Cf", "Zs", "Zl", "Zp")
            for c in tail
        )


    @staticmethod
    def _confirmed_message_id(response: httpx.Response) -> Optional[int]:
        """Only an accepted Telegram Message confirms a terminal delivery."""
        ids = confirmed_ids(response, 1)
        return ids[0] if ids else None

    async def _send_single_file(
        self, chat_id, task_id, document, filename, caption, sent_messages=None, *, complete_bytes=None, reply_markup=None,
    ) -> bool:
        confirm = _document_confirmation.get() if complete_bytes is not None else None
        url = f"https://api.telegram.org/bot{self.bot_token}/sendDocument"
        try:
            if self.delivery_receipt_lookup is not None:
                confirmed_id = await self.delivery_receipt_lookup(task_id, filename)
                if confirmed_id is not None:
                    if confirm:
                        await _confirm_document(confirm, complete_bytes)
                    if sent_messages is not None:
                        sent_messages[:] = [confirmed_id]
                    return True
            for attempt in range(3):
                response = await self._post(
                    url,
                    data={"chat_id": chat_id, "caption": caption, **({"reply_markup": json.dumps(reply_markup, ensure_ascii=False)} if reply_markup else {})},
                    files={"document": (filename, document, "text/plain")},
                    timeout=self._tg_timeout,
                )
                # Only replay an explicit rejection. _post waits for the
                # shared pause and obtains a fresh Bot API slot on each try.
                if attempt == 2 or not _short_retry_after(response):
                    break
                document.seek(0)
            message_id = self._confirmed_message_id(response)
            if message_id is None:
                if sent_messages is not None:
                    sent_messages.clear()
                return False
            if confirm:
                await _confirm_document(confirm, complete_bytes)
            if sent_messages is not None:
                sent_messages[:] = [message_id]
            if self.delivery_receipt:
                try:
                    await self.delivery_receipt(task_id, filename, message_id)
                except Exception:
                    logger.warning("Telegram confirmed delivery but receipt storage failed for %s", task_id)
            return True
        except Exception as e:
            logger.error(f"Telegram upload failed: {_safe_err(e)}")
            return False

    async def verify_connectivity(self) -> bool:
        try:
            resp = await self._http_client.get(f"{self.base_url}/api/health")
            return resp.status_code == 200
        except Exception as e:
            logger.debug("Java API connectivity check failed: %s", e)
            return False

    @staticmethod
    def _notice_data(chat_id, task_id, text, language):
        data = {"chat_id": chat_id, "text": text}
        if is_interactive_export_task(task_id):
            data["reply_markup"] = json.dumps({"inline_keyboard": [[{
                "text": msg(language, "choose_period"), "callback_data": f"range_again:{task_id}",
            }]]})
        return data

    async def _post_notice(self, url, data, check_schedule):
        # Recheck after admission, and again if Telegram explicitly asks for a delayed retry.
        guard = {"_before_terminal": check_schedule} if check_schedule is not None else {}
        return await self._post(url, data=data, timeout=self._tg_timeout, _terminal_message=True, **guard)

    async def notify_user_failure(self, chat_id, task_id, error, error_code=None, language=None,
                                  *, check_schedule=None) -> bool:
        url = f"https://api.telegram.org/bot{self.bot_token}/sendMessage"
        # Provider details are diagnostic data, often untranslated or sensitive.
        # Map the known codes to localized public explanations instead of echoing the failure.
        key = {
            "PRIVATE_CHAT_FORBIDDEN": "private", "CHANNEL_PRIVATE": "private",
            "PUBLIC_CHAT_REQUIRED": "private", "CHAT_PRIVATE": "private",
            "UNAVAILABLE": "unavailable", "SESSION_INVALID": "unavailable",
            "UPLOAD_FAILED": "upload_failed", "TIMEOUT": "timeout",
            "RATE_LIMIT": "rate_limit", "FLOOD_RESTRICTED": "rate_limit",
            "USERNAME_NOT_FOUND": "not_found",
            "ADMIN_REQUIRED": "forbidden", "CHAT_ADMIN_REQUIRED": "forbidden",
            "CHAT_NOT_ACCESSIBLE": "forbidden",
        }.get(error_code, "failure")
        text = msg(language, key, task_id)
        if error_code == "MAINTENANCE" and str(error).isdigit():
            seconds = int(error)
            clock = f"{seconds // 3600:02d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}"
            text = msg(language, "maintenance", clock)
        data = self._notice_data(chat_id, task_id, text, language)
        try:
            response = await self._post_notice(url, data, check_schedule)
            message_id = self._confirmed_message_id(response)
            if await record_failure_notice(self.bot_rate_redis, task_id, chat_id, message_id):
                return True
            logger.warning("Failure notice not delivered (Bot API status %s)", response.status_code)
        except (DeliveryCheckUnavailable, ScheduleCancelled):
            raise
        except Exception as e:
            logger.warning(f"Failed to notify user {chat_id} about failure: {_safe_err(e)}")
        return False

    async def notify_subscription_empty(
        self, chat_id: int, chat_label: str, from_date: Optional[str], to_date: Optional[str], language=None,
        *, check_schedule=None,
    ) -> bool:
        """Return whether Telegram accepted the empty-subscription notification."""
        url = f"https://api.telegram.org/bot{self.bot_token}/sendMessage"
        from_str = self._format_date_human(from_date)
        to_str = self._format_date_human(to_date)
        text = msg(language, "subscription_empty", chat_label, from_str, to_str)
        try:
            response = await self._post_notice(url, {"chat_id": chat_id, "text": text}, check_schedule)
            if self._confirmed_message_id(response) is not None:
                return True
            logger.warning(
                "Bot API rejected subscription notification for %s: HTTP %s",
                chat_id, response.status_code,
            )
        except httpx.RequestError as e:
            logger.warning("Failed to notify user %s about empty subscription: %s", chat_id, _safe_err(e))
        return False

    @staticmethod
    def _format_date_human(date_str: Optional[str]) -> str:
        """Преобразует ISO-строку даты в человекочитаемый формат 'YYYY-MM-DD HH:MM UTC'."""
        if not date_str:
            return "—"
        for fmt in ("%Y-%m-%dT%H:%M:%S", "%Y-%m-%dT%H:%M", "%Y-%m-%d"):
            try:
                dt = datetime.strptime(date_str, fmt)
                return dt.strftime("%Y-%m-%d %H:%M UTC")
            except ValueError:
                continue
        return date_str

    async def notify_empty_export(self, chat_id, task_id, from_date, to_date, language=None,
                                  *, check_schedule=None) -> bool:
        url = f"https://api.telegram.org/bot{self.bot_token}/sendMessage"
        period = self._format_period(from_date, to_date, language)
        text = msg(language, "empty_with_dates", period) if period else msg(language, "empty")
        try:
            response = await self._post_notice(url, self._notice_data(chat_id, task_id, text, language),
                                               check_schedule)
            if self._confirmed_message_id(response) is not None:
                return True
            logger.warning(
                "Bot API rejected empty-export notification for %s: HTTP %s",
                chat_id, response.status_code,
            )
        except (DeliveryCheckUnavailable, ScheduleCancelled):
            raise
        except Exception as e:
            logger.warning(f"Failed to notify user {chat_id} about empty export: {_safe_err(e)}")
        return False

    @staticmethod
    def _format_period(from_date: Optional[str], to_date: Optional[str], language=None) -> Optional[str]:
        # NOTE: _format_date_human существует рядом и тоже форматирует даты, но с
        # точностью до HH:MM UTC. Здесь намеренно используется [:10] (только дата)
        # для компактного текста "За период X — Y". Объединять не стоит: контракты разные.
        if from_date and to_date:
            return msg(language, "period_between", from_date[:10], to_date[:10])
        if from_date:
            return msg(language, "period_from", from_date[:10])
        if to_date:
            return msg(language, "period_to", to_date[:10])
        return None

    def create_progress_tracker(self, user_chat_id: int, task_id: str,
                                topic_name: Optional[str] = None,
                                progress_message_id: Optional[int] = None,
                                cancel_button_text: Optional[str] = None,
                                cancelled_fn: Optional[Callable[[], Awaitable[bool]]] = None,
                                language=None):
        return ProgressTracker(
            self, user_chat_id, task_id, topic_name=topic_name,
            progress_message_id=progress_message_id,
            cancel_button_text=cancel_button_text,
            cancelled_fn=cancelled_fn, language=language,
        )

    @staticmethod
    def _cancel_keyboard(task_id: str, button_text: Optional[str]) -> Optional[str]:
        if not button_text:
            return None
        return json.dumps({
            "inline_keyboard": [[{
                "text": button_text,
                "callback_data": f"cancel_export:{task_id}",
            }]],
        }, ensure_ascii=False)

    async def update_queue_position(
        self,
        user_chat_id: int,
        msg_id: int,
        position: int,
        total: int,
        task_id: str = "",
        cancel_button_text: Optional[str] = None,
        bot_user_id: Optional[int] = None,
        language=None,
        position_bucket: Optional[str] = None,
    ) -> None:
        if task_id and bot_user_id is not None:
            if not self.bot_token:
                return
            data = {
                "taskId": task_id,
                "userId": bot_user_id,
                "chatId": user_chat_id,
                "messageId": msg_id,
                "position": position,
                "total": total,
            }
            if cancel_button_text:
                data["cancelButtonText"] = cancel_button_text
            if position_bucket is not None:
                data["positionBucket"] = position_bucket
            try:
                response = await self._post(
                    f"{self.base_url}/api/worker/queue-position",
                    data=data,
                    headers=self._java_api_headers(),
                    timeout=30.0,
                )
                response.raise_for_status()
            except Exception as e:
                logger.debug("Failed to update queue position through Java: %s", _safe_err(e))
            return

        if not self.bot_token:
            return

        if position == 0:
            text = msg(language, "queue_started")
        else:
            text = msg(language, "queued", position, total)

        try:
            url = f"https://api.telegram.org/bot{self.bot_token}/editMessageText"
            data = {
                "chat_id": user_chat_id,
                "message_id": msg_id,
                "text": text,
            }
            keyboard = self._cancel_keyboard(task_id, cancel_button_text)
            if keyboard:
                data["reply_markup"] = keyboard
            await self._post(
                url,
                data=data,
                timeout=self._tg_timeout,
                _background=True,
            )
        except Exception as e:
            logger.debug("Failed to update queue position: %s", _safe_err(e))

    async def aclose(self) -> None:
        await self._http_client.aclose()

    @staticmethod
    def _build_progress_bar(pct: int, width: int = 10) -> str:
        clamped = max(0, min(pct, 100))
        filled = (clamped * width) // 100
        return "▓" * filled + "░" * (width - filled)

    async def delete_progress_message(self, chat_id: int, message_id: int) -> None:
        try:
            response = await self._post(
                f"https://api.telegram.org/bot{self.bot_token}/deleteMessage",
                data={"chat_id": chat_id, "message_id": message_id}, timeout=self._tg_timeout,
            )
            if response is None or response.status_code != 200:
                logger.warning("Telegram did not remove the duplicate progress card")
        except (httpx.HTTPError, OSError, RedisError) as exc:
            logger.warning("Progress card cleanup failed: %s", _safe_err(exc))

    async def send_progress_update(
        self,
        user_chat_id,
        task_id,
        message_count,
        total=None,
        started=False,
        counting=False,
        progress_message_id=None,
        eta_text: Optional[str] = None,
        topic_name: Optional[str] = None,
        cancel_button_text: Optional[str] = None,
        language=None,
        wait_for_slot: bool = False,
        cancelled_fn: Optional[Callable[[], Awaitable[bool]]] = None,
    ):
        if counting:
            text = msg(language, "counting")
        elif total is not None:
            # total может быть 0 (Telegram ещё не посчитал) — показываем 0% вместо спиннера.
            # "N из M" вместо "N/M" чтобы Telegram не превращал в ссылку на телефон.
            display_count = min(message_count, total) if total > 0 else message_count
            pct = min(message_count * 100 // total, 100) if total > 0 else 0
            bar = self._build_progress_bar(pct)
            # A cached count can already match an estimate while collection is ongoing.
            if pct == 100 and cancel_button_text:
                text = msg(language, "read", message_count)
            else:
                text = msg(language, "progress", bar, pct, display_count, total)
            if eta_text:
                text += f"   ~{eta_text}"
        elif started:
            text = msg(language, "started")
        else:
            text = msg(language, "read", message_count)
        if topic_name:
            text += "\n" + msg(language, "topic", topic_name)

        keyboard = self._cancel_keyboard(task_id, cancel_button_text)
        admission = {"_wait_for_progress_slot": True, "_abort_if": cancelled_fn} if wait_for_slot else {}
        try:
            if progress_message_id:
                url = f"https://api.telegram.org/bot{self.bot_token}/editMessageText"
                data = {
                    "chat_id": user_chat_id,
                    "message_id": progress_message_id,
                    "text": text,
                }
                if keyboard:
                    data["reply_markup"] = keyboard
                resp = await self._post(
                    url,
                    data=data,
                    timeout=self._tg_timeout,
                    _background=True,
                    **admission,
                )
                if resp is None:
                    return None
                if resp.status_code == 200:
                    return progress_message_id
                if resp.status_code == 400 and "message is not modified" in resp.text.lower():
                    return progress_message_id
                logger.warning("Telegram rejected progress edit for %s (HTTP %s)", task_id, resp.status_code)
                return None
            else:
                url = f"https://api.telegram.org/bot{self.bot_token}/sendMessage"
                data = {"chat_id": user_chat_id, "text": text}
                if keyboard:
                    data["reply_markup"] = keyboard
                resp = await self._post(
                    url,
                    data=data,
                    timeout=self._tg_timeout,
                    _background=True,
                    **admission,
                )
                if resp is not None and resp.status_code == 200:
                    return resp.json().get("result", {}).get("message_id")
                return None
        except Exception as e:
            logger.warning("Telegram progress edit/send failed: %s", _safe_err(e))
            return None

# Progress-tracker tuning constants
_PROGRESS_STEP_PCT = 5            # notify whenever pct grows by at least this much
_PROGRESS_MIN_INTERVAL_SEC = 3.0  # hard anti-spam: never faster than this between edits
_ETA_MIN_ELAPSED_SEC = 5.0        # skip ETA while rate estimate is still noisy
_ETA_MIN_FRESH_COUNT = 100        # same: require some headcount before trusting rate

def _format_eta(seconds: float, language=None) -> Optional[str]:
    if seconds <= 0:
        return None
    sec = int(seconds)
    if sec < 60:
        return msg(language, "seconds", sec)
    if sec < 3600:
        return msg(language, "minutes", sec // 60)
    hours = sec // 3600
    mins = (sec % 3600) // 60
    return msg(language, "hours_minutes", hours, mins) if mins else msg(language, "hours", hours)

class ProgressTracker:

    def __init__(self, client, user_chat_id, task_id, topic_name: Optional[str] = None,
                 progress_message_id: Optional[int] = None,
                 cancel_button_text: Optional[str] = None,
                 cancelled_fn: Optional[Callable[[], Awaitable[bool]]] = None, language=None):
        self._client = client
        self._user_chat_id = user_chat_id
        self._task_id = task_id
        self._topic_name = topic_name
        self._message_id: Optional[int] = progress_message_id
        self._created_here = progress_message_id is None
        self.on_message: Callable[[ProgressTracker], Awaitable[bool]] | None = None
        self._cancel_button_text = cancel_button_text
        self._language = language
        self._cancelled_fn = cancelled_fn
        self._total: Optional[int] = None
        self._last_reported_pct = 0
        self._last_reported_at = 0.0
        self._start_time = 0.0
        self._baseline_count = 0
        self._last_count: int = 0
        self._total_adjustment_logged = False
        self._bar_delivered = False

    async def _send_progress_update(self, *args, **kwargs):
        # A late progress edit must not overwrite the user's cancellation-pending
        # message or restore its inline button while the worker is stopping.
        if self._cancelled_fn and await self._cancelled_fn():
            return self._message_id
        if self._language:
            kwargs["language"] = self._language
        if kwargs.get("wait_for_slot") and self._cancelled_fn:
            kwargs["cancelled_fn"] = self._cancelled_fn
        mid = await self._client.send_progress_update(*args, **kwargs)
        if mid and self.on_message:
            # start() may have been throttled. Register the first actual card,
            # even if it is only created by track(), seed() or finalize().
            self._message_id = mid
            if await self.on_message(self):
                self.on_message = None
                if self._message_id != mid and kwargs.get("wait_for_slot"):
                    # The last update landed on the duplicate we just removed.
                    kwargs["progress_message_id"] = self._message_id
                    await self._client.send_progress_update(*args, **kwargs)
            return self._message_id
        return mid

    async def adopt_message(self, message_id: int) -> None:
        duplicate = self._message_id
        self._message_id = message_id
        if self._created_here and duplicate and duplicate != message_id:
            await self._client.delete_progress_message(self._user_chat_id, duplicate)

    def _raise_total_to_observed(self, count: int) -> None:
        if self._total is not None and count > self._total:
            if not self._total_adjustment_logged:
                logger.info(
                    "Progress total estimate adjusted for task %s: total=%d observed=%d",
                    self._task_id,
                    self._total,
                    count,
                )
                self._total_adjustment_logged = True
            self._total = count

    async def start(self, total=None):
        self._total = total
        self._start_time = time.time()
        # Инициализируем в now, а не в 0 — иначе первый track() всегда emit
        # (time_delta = now - 0 ≈ 1.7B >> _PROGRESS_MIN_INTERVAL_SEC), что
        # сдвигает все 5%-пороги на 1 (1,6,11,...), ломая тест-ожидания.
        self._last_reported_at = time.time()
        self._last_reported_pct = 0
        self._baseline_count = 0
        message_id = await self._send_progress_update(
            self._user_chat_id, self._task_id, 0, total=total, started=True,
            topic_name=self._topic_name,
            progress_message_id=self._message_id,
            cancel_button_text=self._cancel_button_text,
            **({"wait_for_slot": True} if total is not None else {}),
        )
        if message_id is not None:
            self._message_id = message_id
            self._bar_delivered = total is not None

    async def set_total(self, total):
        # total=0/None — Telegram не смог подсчитать. Чтобы не зависнуть на
        # "🔢 Определяю количество сообщений..." на всё время экспорта, переключаем
        # на started-сообщение ("⏳ Экспорт начался...") — пользователь видит, что
        # воркер не застрял, а дальше track() будет слать "📊 Экспортировано N...".
        if not total:
            if self._message_id:
                await self._send_progress_update(
                    self._user_chat_id,
                    self._task_id,
                    message_count=self._baseline_count,
                    started=True,
                    progress_message_id=self._message_id,
                    topic_name=self._topic_name,
                    cancel_button_text=self._cancel_button_text,
                )
            return
        self._total = total
        self._raise_total_to_observed(self._last_count)
        if self._message_id:
            mid = await self._send_progress_update(
                self._user_chat_id,
                self._task_id,
                message_count=self._baseline_count,
                total=self._total,
                progress_message_id=self._message_id,
                topic_name=self._topic_name,
                cancel_button_text=self._cancel_button_text,
                **({"wait_for_slot": True} if not self._bar_delivered else {}),
            )
            if mid is not None:
                self._bar_delivered = True

    async def seed(self, cached_count: int) -> None:
        if not self._total or cached_count <= 0:
            return
        self._baseline_count = cached_count
        self._start_time = time.time()  # ETA timer starts fresh from "now"
        self._last_reported_at = self._start_time
        self._last_reported_pct = min(cached_count * 100 // self._total, 100)
        mid = await self._send_progress_update(
            self._user_chat_id,
            self._task_id,
            cached_count,
            self._total,
            progress_message_id=self._message_id,
            topic_name=self._topic_name,
            cancel_button_text=self._cancel_button_text,
        )
        if mid:
            self._message_id = mid
            self._bar_delivered = True

    async def track(self, count):
        self._last_count = count
        if not self._total:
            return
        if self._baseline_count <= 0:
            self._raise_total_to_observed(count)
        now = time.time()
        pct = min(count * 100 // self._total, 100) if self._total > 0 else 0

        # 100% сообщение отправляет finalize(), не track() — иначе будет
        # дублирование: track(N==total) + finalize() оба emit при pct=100.
        if pct >= 100:
            return

        pct_delta = pct - self._last_reported_pct
        time_delta = now - self._last_reported_at
        # Throttle: emit only when pct moved enough OR enough wall-clock passed.
        if pct_delta < _PROGRESS_STEP_PCT and time_delta < _PROGRESS_MIN_INTERVAL_SEC:
            return
        if pct_delta <= 0:
            return

        self._last_reported_pct = pct
        self._last_reported_at = now

        # ETA: only when rate estimate is trustworthy AND we're not at the finish line
        eta_text: Optional[str] = None
        elapsed = now - self._start_time
        fresh = count - self._baseline_count
        if (
            fresh >= _ETA_MIN_FRESH_COUNT
            and elapsed >= _ETA_MIN_ELAPSED_SEC
            and count < self._total
        ):
            rate = fresh / elapsed  # messages per second in this session
            if rate > 0:
                remaining = self._total - count
                eta_text = _format_eta(remaining / rate, self._language)

        mid = await self._send_progress_update(
            self._user_chat_id,
            self._task_id,
            count,
            self._total,
            progress_message_id=self._message_id,
            eta_text=eta_text,
            topic_name=self._topic_name,
            cancel_button_text=self._cancel_button_text,
        )
        if mid:
            self._message_id = mid
            self._bar_delivered = True

    async def counting(self) -> None:
        # Показываем пользователю что worker запрашивает total у Telegram.
        # Без этого метода видно "Экспорт начался" и длинная тишина пока
        # messages.GetHistory (count-only) ждёт FloodWait до 20с.
        if not self._message_id:
            return
        await self._send_progress_update(
            self._user_chat_id,
            self._task_id,
            message_count=0,
            counting=True,
            progress_message_id=self._message_id,
            topic_name=self._topic_name,
            cancel_button_text=self._cancel_button_text,
        )

    async def on_floodwait(self, wait_seconds: int) -> None:
        if not self._message_id:
            return
        if self._baseline_count <= 0:
            self._raise_total_to_observed(self._last_count)
        await self._send_progress_update(
            self._user_chat_id,
            self._task_id,
            message_count=self._last_count,
            total=self._total,
            progress_message_id=self._message_id,
            eta_text=msg(self._language, "telegram_wait", wait_seconds),
            topic_name=self._topic_name,
            cancel_button_text=self._cancel_button_text,
        )

    async def finalize(self, count):
        final_total = self._total if self._total is not None else count
        await self._send_progress_update(
            self._user_chat_id,
            self._task_id,
            count,
            final_total,
            progress_message_id=self._message_id,
            topic_name=self._topic_name,
            cancel_button_text=None,
            wait_for_slot=True,
        )

    @property
    def message_id(self) -> Optional[int]:
        return self._message_id

async def create_java_client() -> JavaBotClient:
    client = JavaBotClient()
    try:
        if not await client.verify_connectivity():
            raise RuntimeError(f"Cannot reach Java API at {settings.JAVA_API_BASE_URL}")
        return client
    except BaseException:
        await client.aclose()
        raise
