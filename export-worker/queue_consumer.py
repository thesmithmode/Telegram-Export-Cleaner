
import logging
import re
import json
import asyncio
from typing import Optional
from datetime import datetime, timezone
from urllib.parse import quote as _urlquote

import redis.asyncio as redis

from config import settings
from models import ExportRequest

logger = logging.getLogger(__name__)

JOB_MARKER_TTL = 3600  # 1 hour — TTL for completed/failed job markers in Redis
MAX_STAGING_RECOVERY_ATTEMPTS = 3  # Quarantine after two automatic restarts/retries
MAX_DLQ_ENTRIES = 1000
DLQ_TTL_SECONDS = 30 * 24 * 60 * 60
MAX_RECOVERY_REVIEW_ENTRIES = 1000
RECOVERY_REVIEW_TTL_SECONDS = 30 * 24 * 60 * 60
QUEUE_MSG_REF_STATE_TTL_SECONDS = 7 * 24 * 60 * 60
MAX_PENDING_RETURN = 100  # Max number of pending jobs to deserialize (prevents OOM)

_FINALIZE_RESULT_SCRIPT = """
local function check_type(key, expected)
    local actual = redis.call('TYPE', key)
    if type(actual) == 'table' then actual = actual.ok end
    return actual == 'none' or actual == expected
end
-- Java may accept cancellation at any point before the delivery fence.
-- Decide in the same Redis operation as XADD so a racing failure cannot win.
if KEYS[1] == 'job:failed:' .. ARGV[1] then
    -- A cancellation committed during recovery is not a replay of a failure.
    if redis.call('EXISTS', 'job:cancelled_event:' .. ARGV[1], KEYS[2]) == 2 then return 3 end
    if redis.call('EXISTS', 'cancel_export:' .. ARGV[1]) == 1 then return 3 end
end
if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end
if redis.call('EXISTS', KEYS[1]) == 1 then return 2 end
if not check_type(KEYS[3], 'stream') or not check_type(KEYS[4], 'set')
    or not check_type(KEYS[5], 'list') then
    return redis.error_reply('WRONGTYPE terminal event destination')
end
if (redis.call('GET', KEYS[6]) or '') ~= ARGV[5] then return 0 end
redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
local event = redis.pcall('XADD', KEYS[3], 'MAXLEN', '~', 100000, '*', 'payload', ARGV[4])
if type(event) == 'table' and event.err then
    redis.call('DEL', KEYS[1])
    return event
end
redis.call('SREM', KEYS[4], ARGV[1])
if ARGV[5] ~= '' then redis.call('LREM', KEYS[5], 1, ARGV[6]) end
redis.call('DEL', KEYS[6], KEYS[7], KEYS[8], KEYS[9])
return 1
"""

_CLAIM_JOB_SCRIPT = """
local staging_jobs = KEYS[#KEYS - 1]
local dead_letter = KEYS[#KEYS]
local function quarantine(source, item, reason)
    -- Preserve the other claim. Move only this conflicting ready entry out
    -- of the head so it cannot starve the whole queue.
    redis.call('RPUSH', dead_letter, cjson.encode({
        raw = item, reason = reason, timestamp_epoch = tonumber(redis.call('TIME')[1])
    }))
    redis.call('LTRIM', dead_letter, -tonumber(ARGV[1]), -1)
    redis.call('EXPIRE', dead_letter, tonumber(ARGV[2]))
    redis.call('LPOP', source)
    return {'', reason}
end
for i = 1, #KEYS - 2, 2 do
    local source_type = redis.call('TYPE', KEYS[i])
    local staging_type = redis.call('TYPE', KEYS[i + 1])
    if type(source_type) == 'table' then source_type = source_type.ok end
    if type(staging_type) == 'table' then staging_type = staging_type.ok end
    if (source_type ~= 'none' and source_type ~= 'list')
       or (staging_type ~= 'none' and staging_type ~= 'list') then
        return redis.error_reply('WRONGTYPE queue claim source or staging destination')
    end
    local item = redis.call('LINDEX', KEYS[i], 0)
    if item then
        local ok, job = pcall(cjson.decode, item)
        local id = ok and type(job) == 'table' and job.task_id
        if type(id) == 'string' then
            local jobs_type = redis.call('TYPE', staging_jobs)
            if type(jobs_type) == 'table' then jobs_type = jobs_type.ok end
            if jobs_type ~= 'none' and jobs_type ~= 'set' then
                return redis.error_reply('WRONGTYPE staging set ' .. staging_jobs)
            end
            -- Recovery releases set membership before requeueing an
            -- undelivered job. An identical second ready payload does not
            -- own the staged job, even when its JSON matches byte for byte.
            if redis.call('SISMEMBER', staging_jobs, id) == 1
               or redis.call('EXISTS', 'job:completed:' .. id, 'job:failed:' .. id,
                   'job:sending:' .. id, 'job:delivery-started:' .. id,
                   'recovery:review:blocked:' .. id) > 0 then
                return quarantine(KEYS[i], item, 'Duplicate export task')
            end
            local meta_key = 'staging:meta:' .. id
            local meta_type = redis.call('TYPE', meta_key)
            if type(meta_type) == 'table' then meta_type = meta_type.ok end
            if meta_type ~= 'none' and meta_type ~= 'string' then
                return quarantine(KEYS[i], item, 'Invalid staging metadata type')
            end
            local existing = redis.call('GET', meta_key)
            if existing then
                local meta_ok, meta = pcall(cjson.decode, existing)
                if not meta_ok or type(meta) ~= 'table'
                   or meta.queue ~= KEYS[i + 1] or meta.payload ~= item then
                    return quarantine(KEYS[i], item, 'Conflicting staging metadata')
                end
            end
        end
        local moved = redis.call('LMOVE', KEYS[i], KEYS[i + 1], 'LEFT', 'RIGHT')
        if moved then
            if type(id) == 'string' then
                local added = redis.pcall('SADD', staging_jobs, id)
                if type(added) == 'table' and added.err then
                    redis.call('LMOVE', KEYS[i + 1], KEYS[i], 'RIGHT', 'LEFT')
                    return redis.error_reply('Could not track staged job ' .. id)
                end
                local stored = redis.pcall('SET', 'staging:meta:' .. id,
                    cjson.encode({payload = moved, queue = KEYS[i + 1]}))
                if type(stored) == 'table' and stored.err then
                    if added == 1 then redis.call('SREM', staging_jobs, id) end
                    redis.call('LMOVE', KEYS[i + 1], KEYS[i], 'RIGHT', 'LEFT')
                    return redis.error_reply('Could not store staging metadata for ' .. id)
                end
            end
            return {KEYS[i + 1], moved}
        end
    end
end
return nil
"""

_MOVE_TO_DLQ_SCRIPT = """
local function check_type(key, expected)
    local actual = redis.call('TYPE', key)
    if type(actual) == 'table' then actual = actual.ok end
    return actual == 'none' or actual == expected
end
if not check_type(KEYS[1], 'list') then
    return redis.error_reply('WRONGTYPE dead-letter queue')
end
if not check_type(KEYS[4], 'list') or not check_type(KEYS[3], 'set') then
    return redis.error_reply('WRONGTYPE claim staging queue or set')
end
local cancel_event, failure_event, payload, task = ARGV[4], ARGV[5], ARGV[6], ARGV[7]
-- Lost EVAL reply: do not duplicate either the evidence or its event.
if not redis.call('LPOS', KEYS[4], payload) then return 0 end
local matched = false
if task ~= '' then
    local raw = redis.call('GET', KEYS[5])
    local valid, meta = pcall(cjson.decode, raw or '')
    matched = valid and type(meta) == 'table'
        and meta.queue == KEYS[4] and meta.payload == payload
end
redis.call('RPUSH', KEYS[1], ARGV[1])
if matched and failure_event ~= '' then
    -- Decide against CANCEL_IF_CURRENT in this script, including on an XADD
    -- retry. The DLQ keeps the rejected bytes regardless of the user outcome.
    local cancelled = redis.call('EXISTS', 'cancel_export:' .. task) == 1
    local outcome = cancelled and cancel_event or failure_event
    local terminal = (cancelled and 'job:completed:' or 'job:failed:') .. task
    local cancel_key = 'job:cancelled_event:' .. task
    local marker = redis.pcall('SET', terminal, outcome, 'EX', ARGV[3], 'NX')
    if type(marker) == 'table' and marker.err then
        redis.call('RPOP', KEYS[1])
        return marker
    end
    local cancel_marker = false
    if cancelled then
        cancel_marker = redis.pcall('SET', cancel_key, '1', 'EX', ARGV[3], 'NX')
        if type(cancel_marker) == 'table' and cancel_marker.err then
            if marker then redis.call('DEL', terminal) end
            redis.call('RPOP', KEYS[1])
            return cancel_marker
        end
    end
    local event = redis.pcall('XADD', KEYS[2], 'MAXLEN', '~', 100000, '*', 'payload', outcome)
    if type(event) == 'table' and event.err then
        if marker then redis.call('DEL', terminal) end
        if cancel_marker then redis.call('DEL', cancel_key) end
        redis.call('RPOP', KEYS[1])
        return event
    end
end
redis.call('LTRIM', KEYS[1], -tonumber(ARGV[2]), -1)
redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3]))
redis.call('LREM', KEYS[4], 1, payload)
if matched then
    redis.call('SREM', KEYS[3], task)
    redis.call('DEL', KEYS[5], 'staging:recovery-attempts:' .. task, 'cancel_export:' .. task)
end
return 1
"""

_FINALIZE_CANCELLED_SCRIPT = """
local function key_type(key)
    local value = redis.call('TYPE', key)
    if type(value) == 'table' then return value.ok else return value end
end

local allowed_types = {
    [KEYS[1]] = 'string',
    [KEYS[3]] = 'set',
    [KEYS[4]] = 'list',
    [KEYS[5]] = 'string',
    [KEYS[6]] = 'stream',
    [KEYS[7]] = 'string',
    [KEYS[8]] = 'string',
    [KEYS[9]] = 'string',
}
for key, expected in pairs(allowed_types) do
    local actual = key_type(key)
    if actual ~= 'none' and actual ~= expected then
        return redis.error_reply('WRONGTYPE cancellation finalization key ' .. key)
    end
end

if redis.call('EXISTS', KEYS[9]) == 1 then return 0 end
local event_already_committed = redis.call('EXISTS', KEYS[7]) == 1
if redis.call('EXISTS', KEYS[8]) == 0 and not event_already_committed then return 0 end
if redis.call('GET', KEYS[5]) ~= ARGV[6] then return 0 end
local completed_already_committed = redis.call('EXISTS', KEYS[1]) == 1
if not completed_already_committed then
    local completed = redis.pcall('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
    if type(completed) == 'table' and completed.err then return 0 end
end
if not event_already_committed then
    local event = redis.pcall(
        'XADD', KEYS[6], 'MAXLEN', '~', ARGV[5], '*', 'payload', ARGV[4])
    if type(event) == 'table' and event.err then
        if not completed_already_committed then redis.call('DEL', KEYS[1]) end
        return 0
    end
    local marker = redis.pcall('SET', KEYS[7], '1', 'EX', ARGV[3])
    if type(marker) == 'table' and marker.err then
        redis.call('XDEL', KEYS[6], event)
        if not completed_already_committed then redis.call('DEL', KEYS[1]) end
        return 0
end
end
redis.call('DEL', KEYS[2])
redis.call('SREM', KEYS[3], ARGV[1])
redis.call('LREM', KEYS[4], 1, ARGV[7])
redis.call('DEL', KEYS[5], 'staging:recovery-attempts:' .. ARGV[1])
redis.call('DEL', KEYS[8])
return 1
"""

class CancellationRequested(Exception):
    """Redis selected cancellation instead of a worker failure."""


class QueueConsumer:

    def __init__(self):
        _password = settings.REDIS_PASSWORD
        self.redis_url = (
            f"redis://:{_urlquote(_password, safe='')}@"
            f"{settings.REDIS_HOST}:{settings.REDIS_PORT}/{settings.REDIS_DB}"
            if _password
            else f"redis://{settings.REDIS_HOST}:{settings.REDIS_PORT}/{settings.REDIS_DB}"
        )
        self.queue_name = settings.REDIS_QUEUE_NAME
        self.express_queue_name = self.queue_name + "_express"
        self.subscription_queue_name = self.queue_name + settings.REDIS_SUBSCRIPTION_QUEUE_SUFFIX
        self.redis_client: Optional[redis.Redis] = None
        self._interactive_claims = 0
        self._pending_rejection: Optional[tuple[str, str, str]] = None
        self.recovery_pending = False

        # Staging queues: jobs are atomically moved here via LMOVE before processing.
        # If the worker crashes, jobs remaining in staging are recovered on restart.
        self.staging_name = self.queue_name + "_processing"
        self.staging_express_name = self.express_queue_name + "_processing"
        self.staging_subscription_name = self.subscription_queue_name + "_processing"

        logger.info(
            f"Queue Consumer initialized "
            f"(Redis: {settings.REDIS_HOST}:{settings.REDIS_PORT}, "
            f"Queue: {self.queue_name})"
        )

    async def connect(self) -> bool:
        try:
            self.redis_client = await redis.from_url(
                self.redis_url,
                decode_responses=True,
                health_check_interval=30,
                socket_timeout=10,        # Таймаут на операции (сек)
                socket_connect_timeout=5, # Таймаут на установку соединения (сек)
            )

            # Test connection
            await self.redis_client.ping()
            logger.info("✅ Connected to Redis")
            return True

        except Exception as e:
            logger.error(f"❌ Failed to connect to Redis: {e}")
            return False

    async def _reconnect(self, max_retries: int = 3) -> bool:
        for attempt in range(max_retries):
            try:
                if self.redis_client:
                    await self.redis_client.aclose()
                    self.redis_client = None

                # Exponential backoff: 1s, 2s, 4s
                wait_time = 2 ** attempt
                logger.warning(
                    f"Reconnecting to Redis (attempt {attempt + 1}/{max_retries}) "
                    f"after {wait_time}s..."
                )
                await asyncio.sleep(wait_time)

                if await self.connect():
                    return True

            except Exception as e:
                logger.error(f"Reconnection attempt {attempt + 1} failed: {e}")

        return False

    @property
    def is_connected(self) -> bool:
        return self.redis_client is not None

    async def disconnect(self):
        try:
            if self.redis_client:
                await self.redis_client.aclose()
                logger.info("✅ Disconnected from Redis")
        except Exception as e:
            logger.error(f"Error during disconnect: {e}")

    async def renew_waiting_export_leases(self, seconds: int = 3600) -> None:
        """Extend live interactive reservations while a job is still queued."""
        if self.redis_client is None:
            return
        await self.redis_client.eval(
            """
            for _, queue in ipairs(KEYS) do
                for _, payload in ipairs(redis.call('LRANGE', queue, 0, 999)) do
                    local valid, job = pcall(cjson.decode, payload)
                    if valid and type(job) == 'table' and type(job.user_id) == 'number'
                       and job.user_id > 0 and type(job.task_id) == 'string' then
                        local active = 'active_export:' .. string.format('%.0f', job.user_id)
                        if redis.call('GET', active) == job.task_id then
                            redis.call('EXPIRE', active, ARGV[1])
                            redis.call('EXPIRE', 'job_json:' .. job.task_id, ARGV[1])
                            redis.call('EXPIRE', 'job_queue:' .. job.task_id, ARGV[1])
                            redis.call('EXPIRE', 'queue_msg:' .. job.task_id, ARGV[1])
                        end
                    end
                end
            end
            """,
            2, self.queue_name, self.express_queue_name, seconds,
        )

    async def get_job(self, *, interactive_only: bool = False) -> Optional[ExportRequest]:
        if not self.redis_client:
            raise RuntimeError("Not connected to Redis")

        try:
            if self._pending_rejection:
                await self._move_to_dlq(*self._pending_rejection)
                return None
            # The dispatcher drains active exports before recovery. A lost EVAL reply may mean
            # LMOVE already committed. Drain unresolved staging before claiming
            # another job, including after a partial startup recovery.
            if self.recovery_pending:
                await self.recover_staging_jobs()
                if self.recovery_pending:
                    return None
            foreground = (
                self.express_queue_name, self.staging_express_name,
                self.queue_name, self.staging_name,
            )
            background = (self.subscription_queue_name, self.staging_subscription_name)
            # Interactive lanes remain preferred, but cannot starve pending
            # subscriptions indefinitely under continuous load.
            slots = foreground
            if not interactive_only:
                slots = background + foreground if self._interactive_claims >= 8 else foreground + background
            try:
                claimed = await self.redis_client.eval(
                    _CLAIM_JOB_SCRIPT, len(slots) + 2, *slots, "staging:jobs", f"{self.queue_name}_dead",
                    MAX_DLQ_ENTRIES, DLQ_TTL_SECONDS,
                )
            except BaseException:
                # A successful reply must never clear a concurrent delivery's recovery request.
                self.recovery_pending = True
                raise
            if not claimed:
                return None
            dest_queue, job_json = claimed
            if not dest_queue:
                logger.warning("Quarantined queue payload: %s", job_json)
                return None

            try:
                job_data = json.loads(job_json)
                job = ExportRequest(**job_data)
                # Claim and staging recovery metadata were committed atomically
                # by _CLAIM_JOB_SCRIPT before this payload became visible here.
                self._interactive_claims = (
                    0 if dest_queue == self.staging_subscription_name else min(8, self._interactive_claims + 1)
                )
                logger.debug(f"Got job from queue: {job.task_id}")
                return job

            except json.JSONDecodeError:
                await self._move_to_dlq(job_json, "JSON parse error", dest_queue)
                return None
            except (TypeError, ValueError):
                # Pydantic error strings may include raw inputs. Keep those
                # confined to the original payload in the restricted DLQ.
                await self._move_to_dlq(job_json, "Validation error", dest_queue)
                return None

        except (redis.ConnectionError, redis.TimeoutError) as e:
            logger.warning(f"Redis connection lost: {e}")
            # Attempt to reconnect
            if await self._reconnect(max_retries=3):
                logger.info("Redis reconnected successfully")
                return None  # Signal main loop to retry
            else:
                logger.error("Failed to reconnect to Redis after 3 attempts")
                raise RuntimeError("Redis connection lost and reconnection failed")

        except Exception as e:
            logger.error(f"Error getting job from queue: {e}", exc_info=True)
            return None

    async def _move_to_dlq(self, job_json: str, reason: str, staging_queue: str) -> None:
        self._pending_rejection = (job_json, reason, staging_queue)
        if not self.redis_client:
            return
        try:
            raw = json.loads(job_json)
        except (TypeError, ValueError):
            raw = None
        raw = raw if isinstance(raw, dict) else {}
        task_id = raw.get("task_id") if isinstance(raw.get("task_id"), str) else ""
        event = cancel_event = ""
        if re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", task_id):
            data = self._failed_event(task_id, f"DLQ: {reason}", None, None, None)
            for field in ("topic_id", "subscription_id", "user_id"):
                if type(raw.get(field)) is int:
                    data["bot_user_id" if field == "user_id" else field] = raw[field]
            if raw.get("source") in ("api", "bot", "subscription"):
                data["source"] = raw["source"]
            # Even a rejected subscription can have a valid window. Copy
            # only validated dates, never arbitrary content from the DLQ.
            if isinstance(raw.get("to_date"), str):
                try:
                    data["to_date"] = ExportRequest.validate_date(raw["to_date"])
                except ValueError:
                    pass
            chat = raw.get("chat_id")
            if type(chat) is int or (isinstance(chat, str) and re.fullmatch(
                r"-?[0-9]{1,20}|@?[a-zA-Z][a-zA-Z0-9_]{3,31}", chat,
            )):
                data["chat_id_raw"] = str(chat)
            event = json.dumps(data)
            # Avoid Lua cjson rounding large Telegram IDs on re-encoding.
            data.pop("error", None)
            data.update(type="export.cancelled", status="cancelled")
            cancel_event = json.dumps(data)
        entry = json.dumps({"raw": job_json, "reason": reason, "timestamp": datetime.now().isoformat()})
        try:
            await self.redis_client.eval(
                _MOVE_TO_DLQ_SCRIPT, 5, f"{self.queue_name}_dead", settings.STATS_STREAM_KEY,
                "staging:jobs", staging_queue, f"staging:meta:{task_id}",
                entry, MAX_DLQ_ENTRIES, DLQ_TTL_SECONDS, cancel_event, event, job_json, task_id,
            )
            self._pending_rejection = None
        except Exception as exc:
            logger.error("Dead-letter transfer pending: %s", exc)

    async def _track_staging_job(self, task_id: str) -> None:
        if self.redis_client:
            try:
                await self.redis_client.sadd("staging:jobs", task_id)
            except Exception as e:
                logger.warning(f"_track_staging_job failed ({task_id}): {e}")

    async def _untrack_staging_job(self, task_id: str) -> None:
        if self.redis_client:
            try:
                await self.redis_client.srem("staging:jobs", task_id)
            except Exception as e:
                logger.warning(f"_untrack_staging_job failed ({task_id}): {e}")

    async def _store_staging_payload(
        self, task_id: str, job_json: str, staging_queue: str
    ) -> None:
        if not self.redis_client:
            return
        try:
            meta = json.dumps({"payload": job_json, "queue": staging_queue})
            await self.redis_client.set(f"staging:meta:{task_id}", meta)
        except Exception as e:
            logger.warning(f"_store_staging_payload failed ({task_id}): {e}")

    async def _remove_from_staging(self, task_id: str) -> None:
        if not self.redis_client:
            return
        try:
            raw = await self.redis_client.get(f"staging:meta:{task_id}")
            if raw:
                meta = json.loads(raw)
                await self.redis_client.lrem(meta["queue"], 1, meta["payload"])
            await self.redis_client.delete(f"staging:meta:{task_id}")
        except Exception as e:
            logger.debug(f"Could not remove staging entry for {task_id}: {e}")

    async def push_job(self, job: ExportRequest) -> bool:
        if not self.redis_client:
            raise RuntimeError("Not connected to Redis")

        try:
            job_json = json.dumps(job.model_dump())
            await self.redis_client.rpush(self.queue_name, job_json)
            logger.debug(f"Pushed job back to queue: {job.task_id}")
            return True

        except Exception as e:
            logger.error(f"Failed to push job to queue: {e}")
            return False

    async def mark_job_processing(self, task_id: str) -> bool:
        """
        Stale-cleanup policy: TTL = settings.JOB_TIMEOUT — единственный
        watcher. Если worker упал между mark_job_processing и
        mark_job_completed/failed, ключ job:processing:{task_id} уйдёт сам
        через TTL. Дополнительный sweeper не нужен пока worker ровно один;
        при multi-worker scale-up — health-route сканирует stale-keys и
        re-queues их в LPUSH (отдельная задача).
        """
        if not self.redis_client:
            return False

        try:
            processing_key = f"job:processing:{task_id}"
            await self.redis_client.setex(
                processing_key,
                settings.JOB_TIMEOUT,  # Auto-expire after timeout
                str(datetime.now().isoformat())
            )
            return True

        except Exception as e:
            logger.error(f"Failed to mark job as processing: {e}")
            return False

    async def _finalize_job(
        self,
        task_id: str,
        terminal_key: str,
        terminal_value: str,
        *,
        retry_existing_terminal: bool = False,
    ) -> bool:
        """Общий terminal-transition для mark_job_completed/failed.

        MULTI/EXEC удаляет processing/staging и записывает terminal marker в одной
        транзакции. Поэтому читатели не увидят подтверждение, пока задача ещё может
        вернуться из staging после рестарта. SET NX остаётся последней командой и
        служит атомарным guard для конкурентных финализаторов.
        Возвращает False при уже-финализированном job (если retry выключен) или
        ошибке Redis. Cancellation retry повторно выполняет cleanup, если terminal
        marker уже существует после неоднозначного результата предыдущего EXEC.
        """
        if not self.redis_client:
            return False
        try:
            raw = await self.redis_client.get(f"staging:meta:{task_id}")
            meta = None
            if raw:
                try:
                    meta = json.loads(raw)
                    if not isinstance(meta.get("queue"), str) or not isinstance(meta.get("payload"), str):
                        raise ValueError("staging metadata needs string queue and payload")
                except Exception as e:
                    logger.warning(
                        f"_finalize_job: malformed staging:meta:{task_id}; "
                        f"refusing terminal confirmation: {e}"
                    )
                    return False

            pipe = self.redis_client.pipeline(transaction=True)
            self._queue_terminal_cleanup(pipe, task_id, meta)
            pipe.set(terminal_key, terminal_value, nx=True, ex=JOB_MARKER_TTL)
            results = await pipe.execute()
            claimed = bool(results and results[-1])
            if claimed:
                return True
            if retry_existing_terminal:
                # The marker existed before this transaction, or another
                # finalizer committed first. This transaction has now also
                # removed any stale staging entry, so cancellation is durable.
                logger.info(
                    "_finalize_job: completed cleanup for %s with an existing terminal marker",
                    task_id,
                )
                return True
            logger.debug(f"_finalize_job: {task_id} уже финализирован, пропускаем")
            return False
        except Exception as e:
            logger.error(f"_finalize_job failed for {task_id}: {e}")
            return False

    @staticmethod
    def _queue_terminal_cleanup(pipe, task_id: str, meta: Optional[dict]) -> None:
        pipe.delete(f"job:processing:{task_id}")
        pipe.srem("staging:jobs", task_id)
        if meta is not None:
            pipe.lrem(meta["queue"], 1, meta["payload"])
        pipe.delete(f"staging:meta:{task_id}")
        pipe.delete(f"job:delivery-started:{task_id}")
        pipe.delete(f"staging:recovery-attempts:{task_id}")

    async def mark_job_cancelled(self, task_id: str, bot_user_id: int) -> bool:
        """Atomically finalize cancellation and persist its user-facing stream event."""
        if not self.redis_client:
            return False
        try:
            meta_key = f"staging:meta:{task_id}"
            raw = await self.redis_client.get(meta_key)
            if not raw:
                logger.warning("Cannot confirm cancellation for %s without staging metadata", task_id)
                return False
            try:
                meta = json.loads(raw)
                queue = meta.get("queue")
                payload = meta.get("payload")
                if not isinstance(queue, str) or not isinstance(payload, str):
                    raise ValueError("staging metadata needs string queue and payload")
            except Exception as e:
                logger.warning("Malformed staging metadata for cancellation %s: %s", task_id, e)
                return False

            event_key = f"job:cancelled_event:{task_id}"
            event_data = {
                "type": "export.cancelled",
                "task_id": task_id,
                "bot_user_id": bot_user_id,
                "status": "cancelled",
                "source": "worker",
                "ts": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            }
            queue_message_ref, queue_message_ref_state = await self.redis_client.mget([
                f"queue_msg:{task_id}",
                f"queue_msg_ref_state:{task_id}",
            ])
            if (queue_message_ref is not None or queue_message_ref_state is None
                    or queue_message_ref_state in {"stored", "missing_final"}):
                event_data["queue_message_ref_final"] = True
            result = await self.redis_client.eval(
                _FINALIZE_CANCELLED_SCRIPT,
                9,
                f"job:completed:{task_id}",
                f"job:processing:{task_id}",
                "staging:jobs",
                queue,
                meta_key,
                settings.STATS_STREAM_KEY,
                event_key,
                f"cancel_export:{task_id}",
                f"job:failed:{task_id}",
                task_id,
                str(datetime.now().isoformat()),
                str(JOB_MARKER_TTL),
                json.dumps(event_data),
                "100000",
                raw,
                payload,
            )
            return bool(result)
        except Exception as e:
            logger.warning("Durable cancellation finalization failed for %s: %s", task_id, e)
            return False

    async def is_job_cancelled(self, task_id: str) -> bool:
        """Return whether the durable cancellation event is committed."""
        if not self.redis_client:
            return False
        try:
            return await self.redis_client.exists(
                f"job:cancelled_event:{task_id}", f"job:completed:{task_id}"
            ) == 2
        except Exception as e:
            logger.warning("Could not check cancellation marker for %s: %s", task_id, e)
            return False

    @staticmethod
    def _delivery_event_context(job: Optional[ExportRequest]) -> dict:
        if job is None:
            return {}
        context = {"chat_id_raw": str(job.chat_id), "topic_id": job.topic_id, "source": job.source}
        if job.to_date is not None:
            context["to_date"] = job.to_date
        return context

    async def mark_job_completed(self, task_id: str,
                                  bot_user_id: Optional[int] = None,
                                  subscription_id: Optional[int] = None,
                                  messages_count: Optional[int] = None,
                                  bytes_count: Optional[int] = None,
                                  *, retry_existing: bool = False,
                                  job: Optional[ExportRequest] = None) -> bool:
        metrics = {
            "bot_user_id": bot_user_id,
            "subscription_id": subscription_id,
            "messages_count": messages_count,
            "bytes_count": bytes_count,
        }
        terminal_key = f"job:completed:{task_id}"
        ts = datetime.now(timezone.utc)
        event = {key: value for key, value in metrics.items() if value is not None}
        if not event:
            return await self._finalize_job(
                task_id, terminal_key, ts.isoformat(),
                retry_existing_terminal=retry_existing,
            )

        event.update(self._delivery_event_context(job))
        event.update(type="export.completed", task_id=task_id, status="completed",
                     ts=ts.strftime("%Y-%m-%dT%H:%M:%SZ"))
        return await self._commit_terminal_event(
            task_id, terminal_key, ts.isoformat(), event, retry_existing=retry_existing,
        )

    async def _commit_terminal_event(
        self, task_id: str, terminal_key: str, value: str, event: dict, *, retry_existing: bool,
    ) -> bool:
        """Check exact metadata and commit outcome in Lua, without WATCH on shared streams."""
        if not self.redis_client:
            return False
        meta_key = f"staging:meta:{task_id}"
        opposite = "completed" if event["status"] == "failed" else "failed"
        try:
            raw = await self.redis_client.get(meta_key)
            meta = json.loads(raw) if raw else {"queue": self.staging_name, "payload": ""}
            if (
                not isinstance(meta, dict)
                or meta.get("queue") not in (
                    self.staging_name, self.staging_express_name, self.staging_subscription_name,
                )
                or not isinstance(meta.get("payload"), str)
            ):
                raise ValueError("invalid staging metadata")
            result = await self.redis_client.eval(
                _FINALIZE_RESULT_SCRIPT, 9, terminal_key, f"job:{opposite}:{task_id}",
                settings.STATS_STREAM_KEY, "staging:jobs", meta["queue"], meta_key,
                f"job:processing:{task_id}", f"job:delivery-started:{task_id}",
                f"staging:recovery-attempts:{task_id}",
                task_id, value, QUEUE_MSG_REF_STATE_TTL_SECONDS, json.dumps(event),
                raw or "", meta["payload"],
            )
            if result == 3:
                if retry_existing:
                    raise CancellationRequested
                return await self.mark_job_cancelled(task_id, event["bot_user_id"])
            return result == 1 or (result == 2 and retry_existing)
        except CancellationRequested:
            raise
        except Exception as e:
            logger.warning("Could not finalize %s: %s", terminal_key, e)
            return False

    async def publish_cancelled_event(self, task_id: str, bot_user_id: int) -> None:
        """Publish cancellation only after the worker has finalized the task."""
        try:
            event_data = {
                "type": "export.cancelled",
                "task_id": task_id,
                "bot_user_id": bot_user_id,
                "status": "cancelled",
                "source": "bot",
                "ts": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            }
            await self.redis_client.xadd(
                settings.STATS_STREAM_KEY,
                {"payload": json.dumps(event_data)},
                maxlen=100_000,
                approximate=True,
            )
        except Exception as e:
            logger.warning("stats cancelled-xadd failed for %s: %s", task_id, e)

    async def mark_job_failed(self, task_id: str, error: str,
                              subscription_id: Optional[int] = None,
                              bot_user_id: Optional[int] = None,
                              *, job: Optional[ExportRequest] = None) -> bool:
        event = self._failed_event(task_id, error, subscription_id, bot_user_id, job)
        return await self._commit_terminal_event(
            task_id, f"job:failed:{task_id}",
            json.dumps({"error": error, "timestamp": datetime.now(timezone.utc).isoformat()}),
            event, retry_existing=job is not None,
        )

    def _failed_event(self, task_id, error, subscription_id, bot_user_id, job) -> dict:
        event_data: dict = {
            "type": "export.failed",
            "task_id": task_id,
            "status": "failed",
            "error": error,
            "ts": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        }
        if subscription_id is not None:
            event_data["subscription_id"] = subscription_id
        if bot_user_id is not None:
            event_data["bot_user_id"] = bot_user_id
        event_data.update(self._delivery_event_context(job))
        return event_data

    async def get_pending_jobs(self) -> dict:
        if not self.redis_client:
            return {"jobs": [], "total_count": 0}

        try:
            # Queue position updates are for interactive exports only. Subscription
            # jobs run in the background and have no queue message to update, so
            # counting them here would make the user-visible queue inconsistent
            # with the list of jobs we can position.
            express_total = await self.redis_client.llen(self.express_queue_name)
            main_total = await self.redis_client.llen(self.queue_name)
            total_count = express_total + main_total

            # Deserialize only the first MAX_PENDING_RETURN items
            express_limit = min(express_total, MAX_PENDING_RETURN)
            remaining = MAX_PENDING_RETURN - express_limit
            main_limit = min(main_total, remaining)

            jobs = []
            if express_limit > 0:
                express_items = await self.redis_client.lrange(self.express_queue_name, 0, express_limit - 1)
                for item in express_items:
                    try:
                        job_data = json.loads(item)
                        jobs.append(ExportRequest(**job_data))
                    except Exception as e:
                        logger.warning(f"Skipping malformed express item: {e}")
            if main_limit > 0:
                main_items = await self.redis_client.lrange(self.queue_name, 0, main_limit - 1)
                for item in main_items:
                    try:
                        job_data = json.loads(item)
                        jobs.append(ExportRequest(**job_data))
                    except Exception as e:
                        logger.warning(f"Skipping malformed main item: {e}")

            return {"jobs": jobs, "total_count": total_count}

        except Exception as e:
            logger.error(f"Failed to get pending jobs: {e}")
            return {"jobs": [], "total_count": 0}

    async def defer_subscription(self, task_id: str) -> None:
        """Put an unsent scheduled read back without consuming a crash retry."""
        raw = await self.redis_client.get(f"staging:meta:{task_id}")
        meta = json.loads(raw or "{}")
        if meta.get("queue") != self.staging_subscription_name or not meta.get("payload"):
            raise RuntimeError("Missing staged schedule")
        moved = await self.redis_client.eval("""
            if redis.call('GET', KEYS[3]) ~= ARGV[2] or ARGV[3] ~= redis.call('LINDEX', KEYS[1], 0)
                or redis.call('EXISTS', KEYS[4], KEYS[5]) > 0 then return 0 end
            redis.call('LMOVE', KEYS[1], KEYS[2], 'LEFT', 'LEFT')
            redis.call('SREM', 'staging:jobs', ARGV[1])
            redis.call('DEL', KEYS[3], KEYS[6])
            return 1
        """, 6, self.staging_subscription_name, self.subscription_queue_name,
            f"staging:meta:{task_id}", f"job:delivery-started:{task_id}",
            f"job:sending:{task_id}", f"job:processing:{task_id}", task_id, raw, meta["payload"])
        if not moved:
            raise RuntimeError("Cannot safely defer scheduled export")

    async def recover_staging_jobs(self) -> int:
        self.recovery_pending = True
        if not self.redis_client:
            return 0

        recovered = 0
        try:
            for staging, ready in (
                (self.staging_express_name, self.express_queue_name),
                (self.staging_name, self.queue_name),
                (self.staging_subscription_name, self.subscription_queue_name),
            ):
                while True:
                    outcome = await self.redis_client.eval(
                        """
                        local item = redis.call('LINDEX', KEYS[1], 0)
                        if not item then return 0 end
                        local ok, job = pcall(cjson.decode, item)
                        local id = ok and type(job) == 'table' and job.task_id
                        local raw = nil
                        local matched = false
                        local delivery_started = nil
                        local sending = nil
                        local processing = nil
                        if type(id) == 'string' then
                            if redis.call('EXISTS', 'job:completed:' .. id, 'job:failed:' .. id) > 0 then
                                redis.call('LPOP', KEYS[1])
                                redis.call('DEL', 'staging:meta:' .. id, 'job:delivery-started:' .. id,
                                    'staging:recovery-attempts:' .. id, 'cancel_export:' .. id)
                                redis.call('SREM', 'staging:jobs', id)
                                return 2
                            end
                            raw = redis.call('GET', 'staging:meta:' .. id)
                            local valid, meta = pcall(cjson.decode, raw or '')
                            matched = valid and type(meta) == 'table'
                                and meta.queue == KEYS[1] and meta.payload == item
                            delivery_started = redis.call('GET', 'job:delivery-started:' .. id)
                            sending = redis.call('GET', 'job:sending:' .. id)
                            processing = redis.call('GET', 'job:processing:' .. id)
                            if matched and not delivery_started and not sending
                               and redis.call('EXISTS', 'cancel_export:' .. id) == 1 then
                                redis.call('LMOVE', KEYS[1], KEYS[2], 'LEFT', 'RIGHT')
                                redis.call('SREM', 'staging:jobs', id)
                                return 1
                            end
                        end
                        local destination_type = redis.call('TYPE', KEYS[3])
                        if type(destination_type) == 'table' then destination_type = destination_type.ok end
                        if destination_type ~= 'none' and destination_type ~= 'list' then
                            return redis.error_reply('WRONGTYPE recovery review queue ' .. KEYS[3])
                        end
                        if type(id) == 'string' then
                            local staging_jobs_type = redis.call('TYPE', 'staging:jobs')
                            if type(staging_jobs_type) == 'table' then
                                staging_jobs_type = staging_jobs_type.ok
                            end
                            if staging_jobs_type ~= 'none' and staging_jobs_type ~= 'set' then
                                return redis.error_reply('WRONGTYPE recovery staging set staging:jobs')
                            end
                        end
                        local review_meta_key = 'recovery:review:meta:' .. KEYS[3]
                        local review_meta_type = redis.call('TYPE', review_meta_key)
                        if type(review_meta_type) == 'table' then review_meta_type = review_meta_type.ok end
                        if review_meta_type ~= 'none' and review_meta_type ~= 'list' then
                            return redis.error_reply('WRONGTYPE recovery review metadata ' .. review_meta_key)
                        end
                        local reason = 'unparseable_payload'
                        local recovery_attempts = nil
                        if type(id) == 'string' then
                            reason = 'missing_or_mismatched_staging_metadata'
                            if delivery_started or sending then
                                reason = 'delivery_may_have_started'
                            elseif matched and redis.call('TTL', 'staging:meta:' .. id) == -1 then
                                reason = 'staging_metadata_lifecycle_unexpected'
                                -- Count only jobs that would otherwise be automatically
                                -- requeued. The counter and queue move are in this same
                                -- script, so a restart cannot lose an increment or bypass
                                -- the limit. Cancellation recovery above remains exempt.
                                local attempts_key = 'staging:recovery-attempts:' .. id
                                local attempts_type = redis.call('TYPE', attempts_key)
                                if type(attempts_type) == 'table' then attempts_type = attempts_type.ok end
                                if attempts_type ~= 'none' and attempts_type ~= 'string' then
                                    return redis.error_reply('WRONGTYPE recovery attempts ' .. attempts_key)
                                end
                                recovery_attempts = redis.call('INCR', attempts_key)
                                redis.call('EXPIRE', attempts_key, tonumber(ARGV[3]))
                                if recovery_attempts < tonumber(ARGV[1]) then
                                    redis.call('LMOVE', KEYS[1], KEYS[2], 'LEFT', 'RIGHT')
                                    redis.call('SREM', 'staging:jobs', id)
                                    return 1
                                end
                                reason = 'max_recovery_attempts_exceeded'
                            elseif matched then
                                reason = 'staging_metadata_lifecycle_unexpected'
                            end
                        end
                        local review_record = cjson.encode({
                            task_id = id,
                            source_queue = KEYS[1],
                            review_queue = KEYS[3],
                            payload = item,
                            staging_meta = raw,
                            processing_marker = processing,
                            delivery_started_marker = delivery_started,
                            sending_marker = sending,
                            recovery_attempts = recovery_attempts,
                            reason = reason,
                        })
                        -- Review removes the normal delivery markers. Preserve a
                        -- short-lived ID fence against duplicate ready payloads.
                        if type(id) == 'string' then
                            redis.call('SET', 'recovery:review:blocked:' .. id, '1', 'EX', ARGV[3])
                        end
                        -- Record reconciliation evidence before moving the payload.
                        -- The exact payload remains staged if the destination write
                        -- fails; the metadata list key and destination types are
                        -- checked above so the move cannot silently discard it.
                        redis.call('RPUSH', review_meta_key, review_record)
                        redis.call('LMOVE', KEYS[1], KEYS[3], 'LEFT', 'RIGHT')
                        -- This queue is evidence, never automatic retry input.
                        -- Keep the most recent records bounded on both lists.
                        local oldest = -tonumber(ARGV[2])
                        redis.call('LTRIM', KEYS[3], oldest, -1)
                        redis.call('LTRIM', review_meta_key, oldest, -1)
                        redis.call('EXPIRE', KEYS[3], tonumber(ARGV[3]))
                        redis.call('EXPIRE', review_meta_key, tonumber(ARGV[3]))
                        if reason == 'delivery_may_have_started' and matched
                            and type(job.user_id) == 'number' and job.user_id > 0 then
                            -- The old delivery stays quarantined. Let the user
                            -- explicitly request another export, but only remove
                            -- the reservation if it still belongs to this task.
                            local active = 'active_export:' .. string.format('%.0f', job.user_id)
                            if redis.pcall('GET', active) == id then
                                redis.call('DEL', active)
                            end
                        end
                        if type(id) == 'string' then
                            redis.call('SREM', 'staging:jobs', id)
                            redis.call('DEL', 'staging:meta:' .. id,
                                'job:processing:' .. id, 'job:delivery-started:' .. id,
                                'staging:recovery-attempts:' .. id, 'cancel_export:' .. id)
                        end
                        return 3
                        """, 3, staging, ready, self.queue_name + "_recovery_review",
                        str(MAX_STAGING_RECOVERY_ATTEMPTS),
                        MAX_RECOVERY_REVIEW_ENTRIES, RECOVERY_REVIEW_TTL_SECONDS,
                    )
                    if outcome not in (1, 2, 3):
                        break
                    if outcome == 1:
                        recovered += 1
                    if outcome == 3:
                        logger.warning("Staged export preserved for delivery review (%s)", staging)
            self.recovery_pending = False
            if recovered:
                logger.info("Recovered %d staged exports", recovered)
        except Exception as e:
            logger.error(f"Failed to recover staging jobs: {e}")

        return recovered

    async def get_queue_stats(self) -> Optional[dict]:
        if not self.redis_client:
            return None

        try:
            queue_length = await self.redis_client.llen(self.queue_name)

            return {
                "queue_name": self.queue_name,
                "pending_jobs": queue_length,
                "timestamp": datetime.now().isoformat(),
            }

        except Exception as e:
            logger.error(f"Failed to get queue stats: {e}")
            return None

    async def __aenter__(self):
        await self.connect()
        return self

    async def __aexit__(self, exc_type, exc_val, exc_tb):
        await self.disconnect()

async def create_queue_consumer() -> QueueConsumer:
    consumer = QueueConsumer()

    if not await consumer.connect():
        raise RuntimeError("Failed to connect to Redis queue")

    return consumer
