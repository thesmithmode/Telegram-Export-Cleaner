
import asyncio
import logging
import os
import shutil
import stat
import time
import uuid
from contextlib import asynccontextmanager
from functools import wraps
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any, AsyncGenerator, List, Optional, Tuple, Union

import aiosqlite
import json as _stdjson
import msgpack

from delivery_journal import complete_checkpoint
from models import ExportedMessage
from pyrogram_client import ensure_utc
from text_format import (
    EXPORT_TEXT_FORMAT_VERSION,
    build_export_cache_fields,
    line_matches_keywords,
)

logger = logging.getLogger(__name__)

from config import settings

# TTL для Redis cache:ranges:{chat_id} — публикуется из Python после store_messages,
# Java читает в isLikelyCached() и решает Express queue vs main. Значение совпадает
# с TTL канонических маппингов (30 дней), чтобы expire ранжей не оставлял zombie
# в Java логике. Не привязано к SQLite TTL (там диапазоны хранятся вечно до evict).
_CACHE_RANGES_REDIS_TTL_SECONDS = 30 * 86400
# Version of the canonical ExportedMessage payload stored in ``messages.data``.
# Optional entity metadata is additive and does not change canonical content.
_CANONICAL_CONTENT_VERSION = 2
_CHAT_META_SIZE_SELECT_SQL = """
    SELECT COUNT(*), COALESCE(SUM(
        LENGTH(data)
        + COALESCE(LENGTH(CAST(formatted_line AS BLOB)), 0)
        + COALESCE(LENGTH(CAST(filter_text AS BLOB)), 0)
    ), 0)
    FROM messages WHERE chat_id=? AND topic_id=?
"""


def _copy_artifact_block(src, dst):
    block_size = 1024 * 1024
    block = src.read(block_size)
    if block:
        dst.write(block)
    return len(block) == block_size


def _sync_artifact_file(handle):
    handle.flush()
    os.fsync(handle.fileno())


def _sync_artifact_directory(root):
    try:
        fd = os.open(root, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)
    except OSError:
        pass  # Directory syncing is not supported on every filesystem.


def _serialized_write(method):
    @wraps(method)
    async def wrapped(self, *args, **kwargs):
        if self._db is None:
            return await method(self, *args, **kwargs)
        async with self._write_transaction():
            return await method(self, *args, **kwargs)
    return wrapped


async def _connect_cache_db(path: str) -> aiosqlite.Connection:
    conn = await aiosqlite.connect(path, timeout=30)
    try:
        await conn.execute("PRAGMA busy_timeout=30000")
    except BaseException:
        try:
            await conn.close()
        except BaseException as close_error:
            logger.warning("SQLite connection cleanup failed (%s)", type(close_error).__name__)
        raise
    return conn


class MessageCache:

    def __init__(
        self,
        db_path: str = "/data/cache/messages.db",
        max_disk_bytes: int = 25 * 1024 ** 3,
        max_messages_per_chat: int = 100_000,
        ttl_seconds: int = 30 * 86400,
        enabled: bool = True,
        artifact_dir: Optional[str] = None,
        artifact_min_bytes: Optional[int] = None,
        artifact_max_bytes: Optional[int] = None,
        artifact_enabled: Optional[bool] = None,
    ):
        self.db_path = db_path
        self.max_disk_bytes = max_disk_bytes
        self.max_messages_per_chat = max_messages_per_chat
        self.ttl = ttl_seconds
        self.enabled = enabled
        self.artifact_enabled = (
            settings.EXPORT_ARTIFACT_CACHE_ENABLED
            if artifact_enabled is None else bool(artifact_enabled)
        )
        self.artifact_dir = artifact_dir or settings.EXPORT_ARTIFACT_DIR or os.path.join(
            os.path.dirname(db_path) or ".", "artifacts",
        )
        self.artifact_min_bytes = (
            int(settings.EXPORT_ARTIFACT_MIN_BYTES)
            if artifact_min_bytes is None else int(artifact_min_bytes)
        )
        default_artifact_cap = min(5 * 1024 ** 3, int(max_disk_bytes * 0.2))
        configured_artifact_cap = int(settings.EXPORT_ARTIFACT_MAX_DISK_GB * 1024 ** 3)
        if artifact_max_bytes is not None:
            self.artifact_max_bytes = int(artifact_max_bytes)
        elif configured_artifact_cap > 0:
            self.artifact_max_bytes = min(configured_artifact_cap, default_artifact_cap)
        else:
            self.artifact_max_bytes = default_artifact_cap
        self._db: Optional[aiosqlite.Connection] = None
        # Read pool: отдельные read-only conn разрывают bottleneck aiosqlite single-thread
        # executor при concurrent reads. WAL уже разрешает writers + readers parallel,
        # но один conn сериализует всё через свой executor thread.
        self._read_pool: Optional[asyncio.Queue] = None
        self._read_pool_size = settings.CACHE_READ_POOL_SIZE
        self._read_conns: list = []
        # Per-chat asyncio.Lock: разделяет write contention между чатами. На N=4
        # concurrent jobs +29% throughput; при N=1 overhead ~ноль (один Lock на чат).
        self._chat_locks: dict = {}
        self._eviction_lock = asyncio.Lock()
        self._write_lock = asyncio.Lock()
        self._write_owner = None
        self._active_exports: dict[tuple[int, int], int] = {}
        self._retired_artifacts: dict[tuple[int, int], set[str]] = {}
        # Optional Redis-клиент для публикации cache:ranges:{chat_id}. Java
        # ExportJobProducer.isLikelyCached читает этот ключ и направляет
        # повторные экспорты в Express queue. Без публикации Express ветка
        # никогда не активируется (false → main queue всегда).
        self.redis_client: Optional[Any] = None
        self._canonical_invalidated_chat_ids: set[int] = set()

    # ------------------------------------------------------------------ #
    # Lifecycle
    # ------------------------------------------------------------------ #

    async def initialize(self):
        if not self.enabled:
            return
        db_dir = os.path.dirname(self.db_path)
        if db_dir:
            os.makedirs(db_dir, exist_ok=True)
        new_db = not os.path.exists(self.db_path) or os.path.getsize(self.db_path) == 0
        self._db = await _connect_cache_db(self.db_path)
        if new_db:
            await self._db.execute("PRAGMA auto_vacuum=INCREMENTAL")

        # Миграция page_size: SQLite требует VACUUM для смены page_size на existing БД.
        # Делается один раз; при повторных стартах current_page_size == target → skip.
        await self._migrate_page_size_if_needed()

        await self._db.executescript("""
            PRAGMA journal_mode=WAL;
            PRAGMA synchronous=NORMAL;
            PRAGMA cache_size=-8192;
            PRAGMA temp_store=MEMORY;
            PRAGMA mmap_size=268435456;

            CREATE TABLE IF NOT EXISTS messages (
                chat_id   INTEGER NOT NULL,
                topic_id  INTEGER NOT NULL DEFAULT 0,
                msg_id    INTEGER NOT NULL,
                msg_ts    INTEGER NOT NULL,
                data      BLOB    NOT NULL,
                formatted_line TEXT,
                filter_text    TEXT,
                format_version INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (chat_id, topic_id, msg_id)
            );
            CREATE INDEX IF NOT EXISTS idx_msg_ts
                ON messages(chat_id, topic_id, msg_ts, msg_id);

            -- Only identifiers of previously cached rows in the current gap.
            -- REPLACE fires INSERT even for unchanged messages. A rolled-back
            -- batch also rolls back the corresponding candidate removals.
            CREATE TEMP TABLE date_candidates (
                chat_id INTEGER, topic_id INTEGER, msg_id INTEGER,
                PRIMARY KEY (chat_id, topic_id, msg_id)
            ) WITHOUT ROWID;
            CREATE TEMP TRIGGER date_refresh_seen AFTER INSERT ON main.messages
            BEGIN
                DELETE FROM date_candidates WHERE chat_id=NEW.chat_id
                    AND topic_id=NEW.topic_id AND msg_id=NEW.msg_id;
            END;

            CREATE TABLE IF NOT EXISTS chat_id_ranges (
                chat_id   INTEGER NOT NULL,
                topic_id  INTEGER NOT NULL DEFAULT 0,
                min_id    INTEGER NOT NULL,
                max_id    INTEGER NOT NULL,
                PRIMARY KEY (chat_id, topic_id, min_id)
            );

            CREATE TABLE IF NOT EXISTS chat_id_coverage_ranges (
                chat_id    INTEGER NOT NULL,
                topic_id   INTEGER NOT NULL DEFAULT 0,
                min_id     INTEGER NOT NULL,
                max_id     INTEGER NOT NULL,
                checked_at REAL    NOT NULL DEFAULT 0,
                PRIMARY KEY (chat_id, topic_id, min_id)
            );

            CREATE TABLE IF NOT EXISTS chat_date_ranges (
                chat_id    INTEGER NOT NULL,
                topic_id   INTEGER NOT NULL DEFAULT 0,
                from_date  TEXT    NOT NULL,
                to_date    TEXT    NOT NULL,
                PRIMARY KEY (chat_id, topic_id, from_date)
            );

            CREATE TABLE IF NOT EXISTS chat_meta (
                chat_id       INTEGER NOT NULL,
                topic_id      INTEGER NOT NULL DEFAULT 0,
                last_accessed REAL    NOT NULL DEFAULT 0,
                msg_count     INTEGER NOT NULL DEFAULT 0,
                size_bytes    INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (chat_id, topic_id)
            );

            CREATE TABLE IF NOT EXISTS export_artifacts (
                chat_id         INTEGER NOT NULL,
                topic_id        INTEGER NOT NULL DEFAULT 0,
                scope           TEXT    NOT NULL DEFAULT 'full',
                format_version  INTEGER NOT NULL,
                coverage_max_id INTEGER NOT NULL,
                message_count   INTEGER NOT NULL,
                file_size       INTEGER NOT NULL,
                file_path       TEXT    NOT NULL,
                last_accessed   REAL    NOT NULL,
                created_at      REAL    NOT NULL,
                PRIMARY KEY (chat_id, topic_id, scope, format_version)
            );
            CREATE INDEX IF NOT EXISTS idx_export_artifacts_lru
                ON export_artifacts(last_accessed ASC);

            CREATE TABLE IF NOT EXISTS cache_metadata (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
        """)
        await self._migrate_schema_if_needed()
        await self._migrate_canonical_content_if_needed()
        await self._migrate_date_coverage_if_needed()
        # Pre-upgrade TXT files may already contain an edited or skipped row.
        # Keep canonical rows and coverage, rebuild derived files on demand.
        async with self._db.execute(
            "INSERT OR IGNORE INTO cache_metadata(key, value) VALUES ('artifact_invalidation', '1')"
        ) as cur:
            if cur.rowcount:
                await self._db.execute("DELETE FROM export_artifacts")
        # Old derived TXT must not be returned or continue counting against the
        # artifact budget when a formatting/privacy rule changes. Keep canonical rows.
        await self._db.execute("DELETE FROM export_artifacts WHERE format_version < ?", (EXPORT_TEXT_FORMAT_VERSION,))
        await self._db.commit()
        await self._cleanup_orphan_artifacts()
        # SQLite commit must happen first.  Redis hints are only routing
        # optimizations, so their best-effort cleanup must never roll back or
        # block the canonical cache migration.
        for chat_id in self._canonical_invalidated_chat_ids:
            await self._invalidate_cache_ranges_in_redis(chat_id)
        self._canonical_invalidated_chat_ids.clear()

        # Read pool инициализируется ПОСЛЕ создания таблиц чтобы избежать
        # race на CREATE TABLE между read-only conn и main conn.
        await self._init_read_pool()

        logger.info("MessageCache initialized at %s", self.db_path)
        await self._log_startup_state()

    async def _migrate_page_size_if_needed(self) -> None:
        """Меняет page_size SQLite через VACUUM если current != target.

        Требует:
          - временно ~2x места на диске (VACUUM пересоздаёт файл)
          - exclusive access (одна aiosqlite conn — обеспечено initialize)

        После миграции page_size зафиксирован в файле; повторный запуск skip'ает.
        """
        if self._db is None:
            return
        if not settings.CACHE_VACUUM_PAGE_SIZE_ON_START:
            return
        target = settings.CACHE_TARGET_PAGE_SIZE

        async with self._db.execute("PRAGMA page_size") as cur:
            row = await cur.fetchone()
            current = row[0] if row else target
        if current == target:
            return

        # Disk space check: VACUUM требует free >= db_size (приблизительно).
        # Если свободно меньше — пропускаем чтобы не упасть на ENOSPC.
        try:
            db_size = os.path.getsize(self.db_path) if os.path.exists(self.db_path) else 0
            free = shutil.disk_usage(os.path.dirname(self.db_path) or ".").free
            if db_size > 0 and free < db_size + (100 * 1024 * 1024):  # +100MB headroom
                logger.warning(
                    "MessageCache: page_size migration skipped — "
                    "free=%d MB, db_size=%d MB (need 2x + 100MB)",
                    free // (1024 * 1024), db_size // (1024 * 1024),
                )
                return
        except OSError as exc:
            logger.warning("MessageCache: disk_usage check failed: %s — proceeding", exc)

        # VACUUM нельзя в WAL mode + внутри активной транзакции.
        # Switch journal_mode=DELETE на время + явный commit() перед VACUUM
        # чтобы не было pending tx (aiosqlite isolation_level="" auto-begins).
        # isolation_level toggle через aiosqlite не работает: raw sqlite3.Connection
        # живёт в executor thread, прямой setattr из main thread = ProgrammingError
        # "SQLite objects created in a thread can only be used in that same thread".
        try:
            await self._db.commit()
            await self._db.execute("PRAGMA journal_mode=DELETE")
            await self._db.execute(f"PRAGMA page_size={target}")
            await self._db.commit()
            t0 = time.time()
            await self._db.execute("VACUUM")
            elapsed = time.time() - t0
            logger.info(
                "MessageCache: migrated page_size %d → %d via VACUUM (%.1fs)",
                current, target, elapsed,
            )
        except Exception as exc:
            logger.error(
                "MessageCache: page_size migration failed: %s — продолжаем со старым size",
                exc, exc_info=True,
            )

    async def _migrate_schema_if_needed(self) -> None:
        if self._db is None:
            return

        async with self._db.execute("PRAGMA table_info(messages)") as cur:
            rows = await cur.fetchall()
        columns = {row[1] for row in rows}

        migrations = []
        if "formatted_line" not in columns:
            migrations.append("ALTER TABLE messages ADD COLUMN formatted_line TEXT")
        if "filter_text" not in columns:
            migrations.append("ALTER TABLE messages ADD COLUMN filter_text TEXT")
        if "format_version" not in columns:
            migrations.append(
                "ALTER TABLE messages ADD COLUMN format_version INTEGER NOT NULL DEFAULT 0"
            )

        for sql in migrations:
            await self._db.execute(sql)

        # Existing visible ranges were already fetched from Telegram, so they are
        # valid initial coverage. Empty gaps are added lazily by new exports.
        await self._db.execute(
            """
            INSERT OR IGNORE INTO chat_id_coverage_ranges(
                chat_id, topic_id, min_id, max_id, checked_at
            )
            SELECT chat_id, topic_id, min_id, max_id, ?
            FROM chat_id_ranges
            """,
            (time.time(),),
        )

    async def _migrate_date_coverage_if_needed(self) -> None:
        """Discard legacy date coverage, which was inferred from saved messages.

        Older versions treated any stored batch as proof that its edge dates were
        complete. That is not recoverable from the rows themselves, so invalidate
        only the date-range hints once; preserve messages, ID ranges and artifacts.
        """
        if self._db is None:
            return
        key = "date_coverage_semantics_version"
        async with self._db.execute(
            "SELECT value FROM cache_metadata WHERE key=?", (key,)
        ) as cur:
            row = await cur.fetchone()
        if row and row[0] == "2":
            return
        async with self._db.execute("SELECT COUNT(*) FROM chat_date_ranges") as cur:
            row = await cur.fetchone()
        if row and row[0]:
            logger.warning(
                "Invalidating %d legacy date coverage ranges; saved messages are retained",
                row[0],
            )
        await self._db.execute("DELETE FROM chat_date_ranges")
        await self._db.execute(
            "INSERT INTO cache_metadata(key, value) VALUES (?, '2') "
            "ON CONFLICT(key) DO UPDATE SET value='2'", (key,)
        )

    async def _migrate_canonical_content_if_needed(self) -> None:
        """Invalidate payloads that cannot be repaired from serialized data.

        Old ExportedMessage blobs may lack rich page text. Clearing related range
        tables is deliberately conservative: retaining coverage would prevent
        Telegram from being queried again, and a text-format bump alone cannot
        recover information that is absent from the blob.
        """
        if self._db is None:
            return
        async with self._db.execute(
            "SELECT value FROM cache_metadata WHERE key='canonical_content_version'"
        ) as cur:
            row = await cur.fetchone()
        current = int(row[0]) if row and str(row[0]).isdigit() else 0
        if current in (3, 4):  # Development builds added only optional metadata.
            current = 2
        if current == _CANONICAL_CONTENT_VERSION:
            return

        async with self._db.execute(
            """
            SELECT DISTINCT chat_id FROM (
                SELECT chat_id FROM messages
                UNION ALL SELECT chat_id FROM chat_id_ranges
                UNION ALL SELECT chat_id FROM chat_id_coverage_ranges
                UNION ALL SELECT chat_id FROM chat_date_ranges
                UNION ALL SELECT chat_id FROM chat_meta
                UNION ALL SELECT chat_id FROM export_artifacts
            )
            """
        ) as cur:
            self._canonical_invalidated_chat_ids.update(
                int(row[0]) for row in await cur.fetchall()
            )

        counts = {}
        # Identifiers cannot be bound as SQLite parameters.  Keep complete SQL
        # statements as source literals instead of interpolating identifiers;
        # this also makes it impossible for runtime input to reach these queries.
        cache_tables = (
            ("messages", "SELECT COUNT(*) FROM messages", "DELETE FROM messages"),
            (
                "chat_id_ranges",
                "SELECT COUNT(*) FROM chat_id_ranges",
                "DELETE FROM chat_id_ranges",
            ),
            (
                "chat_id_coverage_ranges",
                "SELECT COUNT(*) FROM chat_id_coverage_ranges",
                "DELETE FROM chat_id_coverage_ranges",
            ),
            (
                "chat_date_ranges",
                "SELECT COUNT(*) FROM chat_date_ranges",
                "DELETE FROM chat_date_ranges",
            ),
            ("chat_meta", "SELECT COUNT(*) FROM chat_meta", "DELETE FROM chat_meta"),
            (
                "export_artifacts",
                "SELECT COUNT(*) FROM export_artifacts",
                "DELETE FROM export_artifacts",
            ),
        )
        for table, count_sql, _ in cache_tables:
            async with self._db.execute(count_sql) as cur:
                count_row = await cur.fetchone()
            counts[table] = int(count_row[0] if count_row else 0)

        if any(counts.values()):
            logger.warning(
                "Invalidating canonical cache for content version %d -> %d: %s",
                current,
                _CANONICAL_CONTENT_VERSION,
                ", ".join(f"{table}={count}" for table, count in counts.items()),
            )
        # Always clear every dependent table.  A prior interrupted cleanup can
        # legitimately leave no messages but still retain coverage or artifact
        # metadata, which would otherwise hide messages or serve stale files.
        for _, _, delete_sql in cache_tables:
            await self._db.execute(delete_sql)

        await self._db.execute(
            "INSERT INTO cache_metadata(key, value) VALUES('canonical_content_version', ?) "
            "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            (str(_CANONICAL_CONTENT_VERSION),),
        )

    async def _init_read_pool(self) -> None:
        """4 отдельных read-only conn в asyncio.Queue для concurrent reads."""
        if self._read_pool_size <= 0:
            return
        self._read_pool = asyncio.Queue(maxsize=self._read_pool_size)
        for _ in range(self._read_pool_size):
            rc = await _connect_cache_db(self.db_path)
            await rc.execute("PRAGMA query_only=1")
            await rc.execute("PRAGMA mmap_size=67108864")
            await rc.execute("PRAGMA cache_size=-8000")
            self._read_conns.append(rc)
            self._read_pool.put_nowait(rc)

    async def _log_startup_state(self) -> None:
        # Стартовый self-report: если после деплоя bind mount потерялся,
        # в логах сразу видно chats=0 messages=0 — а не через жалобу юзера.
        if self._db is None:
            return
        async with self._db.execute(
            "SELECT COUNT(DISTINCT chat_id), COUNT(*), "
            "COALESCE(SUM(msg_count), 0), COALESCE(SUM(size_bytes), 0), "
            "COALESCE(MAX(last_accessed), 0) FROM chat_meta"
        ) as cur:
            row = await cur.fetchone()
        chats, topics, messages, size_bytes, last_accessed = row or (0, 0, 0, 0, 0)
        size_mb = size_bytes / (1024 * 1024)
        last_write = (
            datetime.fromtimestamp(last_accessed, tz=timezone.utc).isoformat()
            if last_accessed else "never"
        )
        logger.info(
            "Cache state at startup: chats=%d topics=%d messages=%d "
            "size=%.2f MB last_write=%s",
            chats, topics, messages, size_mb, last_write,
        )

    async def close(self):
        for rc in self._read_conns:
            try:
                await rc.close()
            except Exception as exc:
                logger.warning(f"MessageCache: read conn close failed: {exc}")
        self._read_conns.clear()
        self._read_pool = None
        # Locks привязаны к event loop → cleanup при close обязателен,
        # иначе reuse instance в новом loop = "Lock attached to different loop"
        self._chat_locks.clear()
        if self._db:
            await self._db.close()
            self._db = None

    @asynccontextmanager
    async def _acquire_read(self):
        """Acquire read conn из пула; fallback на main conn если пул не готов."""
        if self._read_pool is None:
            yield self._db
            return
        rc = await self._read_pool.get()
        try:
            yield rc
        finally:
            self._read_pool.put_nowait(rc)

    # ------------------------------------------------------------------ #
    # Serialization
    # ------------------------------------------------------------------ #

    @staticmethod
    def _serialize(msg: ExportedMessage) -> bytes:
        return msgpack.packb(msg.model_dump(exclude_none=True), use_bin_type=True)

    @staticmethod
    def _deserialize(data: bytes) -> ExportedMessage:
        obj = msgpack.unpackb(data, raw=False)
        return ExportedMessage(**obj)

    # ------------------------------------------------------------------ #
    # Core write API
    # ------------------------------------------------------------------ #

    @asynccontextmanager
    async def _write_transaction(self):
        # aiosqlite serializes statements, so the entire transaction must be
        # owned by one task until its commit or rollback. Nested helpers share it.
        task = asyncio.current_task()
        if self._write_owner is task:
            yield
            return
        async with self._write_lock:
            self._write_owner = task
            try:
                yield
            except BaseException:
                if self._db is not None:
                    try:
                        await self._db.rollback()
                    except Exception:
                        logger.exception("Cache write rollback failed")
                raise
            finally:
                self._write_owner = None

    async def store_messages(
        self, chat_id: Union[int, str], messages: List[ExportedMessage],
        topic_id: int = 0,
    ) -> int:
        if not self.enabled or not messages or self._db is None:
            return 0

        chat_id_int = int(chat_id)
        now = time.time()

        # Per-chat lock: при concurrent jobs два разных чата не блокируют друг друга,
        # один и тот же чат сериализуется (порядок msg_id + ranges merge).
        lock = self._chat_locks.get(chat_id_int)
        if lock is None:
            lock = asyncio.Lock()
            self._chat_locks[chat_id_int] = lock

        async with lock:
            stored = await self._store_messages_locked(
                chat_id_int, topic_id, messages, now,
            )

        # Publish cache:ranges ВНЕ lock — Redis socket_timeout=10с не должен
        # блокировать следующий store на этот же чат. SQLite уже committed,
        # publish best-effort: при provider outage Java увидит stale ranges
        # (до следующего успешного store), но не зомби-блок на чат.
        # Topic-aware skip оставлен здесь же — Java логика без topic-awareness.
        if topic_id == 0:
            await self._publish_cache_ranges_to_redis(chat_id_int)
        return stored

    @_serialized_write
    async def _store_messages_locked(
        self, chat_id_int: int, topic_id: int,
        messages: List[ExportedMessage], now: float,
    ) -> int:
        # Match the BLOB lengths used by _CHAT_META_SIZE_SELECT_SQL.
        rows: list = []
        total_bytes = 0
        for msg in messages:
            data = self._serialize(msg)
            formatted_line, filter_text, format_version = build_export_cache_fields(msg)
            ts = int(self._parse_date_to_timestamp(msg.date) or 0)
            rows.append((
                chat_id_int,
                topic_id,
                msg.id,
                ts,
                data,
                formatted_line,
                filter_text,
                format_version,
            ))
            total_bytes += (
                len(data)
                + (len(formatted_line.encode("utf-8")) if formatted_line else 0)
                + (len(filter_text.encode("utf-8")) if filter_text else 0)
            )

        try:
            # Even a same-ID edit leaves max_id and count unchanged. Retain
            # incremental prefixes only for strictly newer batches.
            msg_ids = [msg.id for msg in messages]
            low, high = min(msg_ids), max(msg_ids)
            obsolete = await self._invalidate_artifacts_from(chat_id_int, topic_id, low)
            # Within the write transaction, a single primary-key range probe
            # covers both newest-first downloads and older history backfills.
            previous = None
            if len(set(msg_ids)) == len(msg_ids):
                async with self._db.execute(
                    """SELECT msg_count, size_bytes FROM chat_meta
                       WHERE chat_id=? AND topic_id=? AND NOT EXISTS (
                           SELECT 1 FROM messages WHERE chat_id=? AND topic_id=? AND msg_id BETWEEN ? AND ?
                       )""",
                    (chat_id_int, topic_id, chat_id_int, topic_id, low, high),
                ) as cur:
                    previous = await cur.fetchone()
            # INSERT OR REPLACE: newest import always wins
            store_batch = settings.CACHE_STORE_BATCH_SIZE
            for i in range(0, len(rows), store_batch):
                await self._db.executemany(
                    "INSERT OR REPLACE INTO messages("
                    "chat_id, topic_id, msg_id, msg_ts, data, "
                    "formatted_line, filter_text, format_version"
                    ") VALUES (?,?,?,?,?,?,?,?)",
                    rows[i : i + store_batch],
                )

            # Merge ID ranges (без commit внутри — см. докстринг helper'ов)
            await self._add_range(chat_id_int, topic_id, low, high)
            await self._add_coverage_range(chat_id_int, topic_id, low, high)

            if previous is not None:
                actual_count = previous[0] + len(rows)
                actual_bytes = previous[1] + total_bytes
            else:
                # Missing metadata, overlapping ranges or repeated IDs: REPLACE
                # can change both totals, so use the final rows as the authority.
                async with self._db.execute(_CHAT_META_SIZE_SELECT_SQL, (chat_id_int, topic_id)) as cur:
                    actual_count, actual_bytes = await cur.fetchone()

            await self._db.execute(
                """
                INSERT INTO chat_meta(chat_id, topic_id, last_accessed, msg_count, size_bytes)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(chat_id, topic_id) DO UPDATE SET
                    last_accessed = excluded.last_accessed,
                    msg_count     = excluded.msg_count,
                    size_bytes    = excluded.size_bytes
                """,
                (chat_id_int, topic_id, now, actual_count, actual_bytes),
            )

            # Единственный commit — атомарно фиксирует ВСЁ или НИЧЕГО
            await self._commit_removing_artifacts(obsolete)
        except BaseException:
            # При любой ошибке откатываем всё, чтобы не оставлять messages
            # без ranges/meta (это ломало бы 3-path кэш при следующем запросе).
            try:
                await self._db.rollback()
            except Exception as rb_exc:
                # rollback fail = SQLite в неопределённом состоянии; warning
                # маскирует проблему, поэтому логируем как error со stacktrace.
                logger.error(
                    "rollback failed during store_messages — cache may be inconsistent: %s",
                    rb_exc,
                    exc_info=True,
                )
            raise

        logger.debug(
            f"Cached {len(messages)} msgs for chat {chat_id_int} (total: {actual_count})"
        )
        # cache:ranges publish теперь вызывается из store_messages ВНЕ per-chat
        # lock — Redis timeout не должен блокировать следующий store этого чата.
        return len(messages)

    async def _publish_cache_ranges_to_redis(self, chat_id_int: int) -> None:
        """Best-effort publish текущих id-ranges в Redis для Java Express queue.

        Без этого ключа Java ExportJobProducer.isLikelyCached() всегда возвращает
        false и Express ветка мертва. Падение Redis не должно ломать ingestion —
        SQLite cache уже зафиксирован.

        Java резолвит lookup как:
            canonical = GET canonical:{input}; if null → canonical = input
            ranges    = GET cache:ranges:{canonical}

        Если юзер ввёл numeric id (например -100123), а в Redis уже есть
        обратный маппинг `canonical:-100123` → "mychat", Java получит "mychat"
        и будет искать `cache:ranges:mychat` (а не numeric). Поэтому
        дублируем publish: numeric (обычный случай — username input) +
        username (если найден в canonical reverse map).
        """
        if self.redis_client is None:
            return
        try:
            ranges = await self.get_coverage_ranges(chat_id_int, topic_id=0)
            payload = _stdjson.dumps(ranges, separators=(",", ":"))
            await self.redis_client.set(
                f"cache:ranges:{chat_id_int}",
                payload,
                ex=_CACHE_RANGES_REDIS_TTL_SECONDS,
            )
            # Дублируем под username (если известен) — иначе numeric input
            # юзера попадёт на обратный canonical и Java не найдёт ranges.
            try:
                username = await self.redis_client.get(f"canonical:{chat_id_int}")
                if username:
                    if isinstance(username, bytes):
                        username = username.decode("utf-8", "ignore")
                    await self.redis_client.set(
                        f"cache:ranges:{username}",
                        payload,
                        ex=_CACHE_RANGES_REDIS_TTL_SECONDS,
                    )
            except Exception as username_exc:
                logger.debug(
                    "publish cache:ranges username-dup skipped chat=%s: %s",
                    chat_id_int, username_exc,
                )
        except Exception as exc:
            logger.debug(
                "publish cache:ranges:%s skipped: %s",
                chat_id_int, exc,
            )


    async def _invalidate_cache_ranges_in_redis(self, chat_id_int: int) -> None:
        """Best-effort removal of Redis cache ranges after SQLite cache eviction.

        Java routes exports to the express queue from cache:ranges:{canonical}.
        Once topic_id=0 rows are evicted from SQLite, keeping these keys would
        create a stale positive cache signal, so remove both numeric and known
        username aliases. Redis failures must not break eviction.
        """
        if self.redis_client is None:
            return

        keys = [f"cache:ranges:{chat_id_int}"]
        try:
            username = await self.redis_client.get(f"canonical:{chat_id_int}")
            if username:
                if isinstance(username, bytes):
                    username = username.decode("utf-8", "ignore")
                keys.append(f"cache:ranges:{username}")
        except Exception as username_exc:
            logger.debug(
                "invalidate cache:ranges username lookup skipped chat=%s: %s",
                chat_id_int, username_exc,
            )

        try:
            await self.redis_client.delete(*keys)
        except Exception as exc:
            logger.debug(
                "invalidate cache:ranges:%s skipped: %s",
                chat_id_int, exc,
            )

    # ------------------------------------------------------------------ #
    # Core read API
    # ------------------------------------------------------------------ #

    async def iter_messages(
        self, chat_id: Union[int, str], low_id: int, high_id: int,
        topic_id: int = 0,
    ) -> AsyncGenerator[ExportedMessage, None]:
        if not self.enabled or self._db is None:
            return

        chat_id_int = int(chat_id)
        await self._touch(chat_id_int, topic_id)

        async with self._acquire_read() as rc:
            async with rc.execute(
                "SELECT data FROM messages"
                " WHERE chat_id=? AND topic_id=? AND msg_id BETWEEN ? AND ?"
                " ORDER BY msg_id",
                (chat_id_int, topic_id, low_id, high_id),
            ) as cursor:
                while True:
                    rows = await cursor.fetchmany(settings.CACHE_FETCH_CHUNK_SIZE)
                    if not rows:
                        break
                    for row in rows:
                        try:
                            yield self._deserialize(row[0])
                        except Exception as exc:
                            raise RuntimeError(f"corrupt cached message in chat {chat_id_int}") from exc

    async def get_messages(
        self, chat_id: Union[int, str], low_id: int, high_id: int,
        topic_id: int = 0,
    ) -> List[ExportedMessage]:
        result = []
        async for msg in self.iter_messages(chat_id, low_id, high_id, topic_id=topic_id):
            result.append(msg)
        return result

    async def count_messages(
        self, chat_id: Union[int, str], low_id: int, high_id: int,
        topic_id: int = 0,
    ) -> int:
        if not self.enabled or self._db is None:
            return 0
        async with self._db.execute(
            "SELECT COUNT(*) FROM messages"
            " WHERE chat_id=? AND topic_id=? AND msg_id BETWEEN ? AND ?",
            (int(chat_id), topic_id, low_id, high_id),
        ) as cur:
            row = await cur.fetchone()
            return row[0] if row else 0

    async def iter_export_lines(
        self,
        chat_id: Union[int, str],
        low_id: int = 0,
        high_id: int = 2 ** 62,
        topic_id: int = 0,
        from_date: Optional[str] = None,
        to_date: Optional[str] = None,
        include_keywords: Optional[list[str]] = None,
        exclude_keywords: Optional[list[str]] = None,
    ) -> AsyncGenerator[str, None]:
        if not self.enabled or self._db is None:
            return

        chat_id_int = int(chat_id)
        await self._touch(chat_id_int, topic_id)

        if from_date and to_date:
            ts_from = int(self._date_str_to_timestamp(from_date[:10]))
            ts_to = int(self._date_str_to_timestamp(to_date[:10])) + 86400 - 1
            sql = (
                "SELECT msg_id, data, formatted_line, filter_text, format_version"
                " FROM messages"
                " WHERE chat_id=? AND topic_id=? AND msg_ts BETWEEN ? AND ?"
                " ORDER BY msg_id"
            )
            params = (chat_id_int, topic_id, ts_from, ts_to)
        else:
            sql = (
                "SELECT msg_id, data, formatted_line, filter_text, format_version"
                " FROM messages"
                " WHERE chat_id=? AND topic_id=? AND msg_id BETWEEN ? AND ?"
                " ORDER BY msg_id"
            )
            params = (chat_id_int, topic_id, low_id, high_id)

        backfilled_any = False
        async with self._acquire_read() as rc:
            async with rc.execute(sql, params) as cursor:
                while True:
                    rows = await cursor.fetchmany(settings.CACHE_FETCH_CHUNK_SIZE)
                    if not rows:
                        break
                    updates = []
                    lines = []
                    for msg_id, data, formatted_line, filter_text, format_version in rows:
                        # Older workers poisoned failed backfills with a current
                        # version and NULL text. Validate these rows as well.
                        if format_version != EXPORT_TEXT_FORMAT_VERSION or formatted_line is None:
                            try:
                                msg = self._deserialize(data)
                                formatted_line, filter_text, _ = build_export_cache_fields(msg)
                            except Exception as exc:
                                raise RuntimeError(
                                    f"corrupt cached message {msg_id} in chat {chat_id_int}"
                                ) from exc
                        if format_version != EXPORT_TEXT_FORMAT_VERSION:
                            updates.append((
                                formatted_line,
                                filter_text,
                                EXPORT_TEXT_FORMAT_VERSION,
                                chat_id_int,
                                topic_id,
                                msg_id,
                                format_version,
                                data,
                            ))
                        if formatted_line and line_matches_keywords(
                            filter_text,
                            include_keywords=include_keywords,
                            exclude_keywords=exclude_keywords,
                        ):
                            lines.append(formatted_line)

                    if updates:
                        await self._backfill_export_lines(updates)
                        backfilled_any = True

                    for line in lines:
                        yield line

        if backfilled_any:
            await self._refresh_chat_meta(chat_id_int, topic_id)

    @_serialized_write
    async def _backfill_export_lines(self, updates):
        # A newer edit may commit after the read cursor captured this row. Only
        # replace derived fields for the exact payload/version we formatted.
        await self._db.executemany(
            "UPDATE messages SET formatted_line=?, filter_text=?, format_version=?"
            " WHERE chat_id=? AND topic_id=? AND msg_id=? AND format_version=? AND data=?", updates,
        )
        await self._db.commit()

    # ------------------------------------------------------------------ #
    # ID-range management
    # ------------------------------------------------------------------ #

    async def get_cached_ranges(self, chat_id: Union[int, str],
                               topic_id: int = 0) -> List[List[int]]:
        if not self.enabled or self._db is None:
            return []
        async with self._db.execute(
            "SELECT min_id, max_id FROM chat_id_ranges"
            " WHERE chat_id=? AND topic_id=? ORDER BY min_id",
            (int(chat_id), topic_id),
        ) as cur:
            rows = await cur.fetchall()
        return [[r[0], r[1]] for r in rows]

    async def get_coverage_ranges(self, chat_id: Union[int, str],
                                  topic_id: int = 0) -> List[List[int]]:
        if not self.enabled or self._db is None:
            return []
        async with self._db.execute(
            "SELECT min_id, max_id FROM chat_id_coverage_ranges"
            " WHERE chat_id=? AND topic_id=? ORDER BY min_id",
            (int(chat_id), topic_id),
        ) as cur:
            rows = await cur.fetchall()
        return [[r[0], r[1]] for r in rows]

    async def mark_id_range_checked(
        self, chat_id: Union[int, str], low_id: int, high_id: int,
        topic_id: int = 0,
    ) -> None:
        if not self.enabled or self._db is None or high_id < low_id:
            return
        await self._mark_id_range_checked(int(chat_id), low_id, high_id, topic_id)
        if topic_id == 0:
            await self._publish_cache_ranges_to_redis(int(chat_id))

    @_serialized_write
    async def _mark_id_range_checked(self, chat_id, low_id, high_id, topic_id):
        # Trim alone says nothing about Telegram. Once we actually re-read
        # an evicted gap, even an empty result invalidates the old TXT prefix.
        try:
            obsolete = await self._invalidate_artifacts_from(int(chat_id), topic_id, low_id)
            await self._add_coverage_range(int(chat_id), topic_id, low_id, high_id)
            await self._commit_removing_artifacts(obsolete)
        except BaseException:
            await self._db.rollback()
            raise

    async def get_missing_ranges(
        self, chat_id: Union[int, str], requested_low: int, requested_high: int,
        topic_id: int = 0,
    ) -> List[Tuple[int, int]]:
        if not self.enabled:
            return [(requested_low, requested_high)]

        cached = await self.get_coverage_ranges(chat_id, topic_id=topic_id)
        if not cached:
            return [(requested_low, requested_high)]

        missing: list = []
        current = requested_low
        for low, high in cached:
            if low > current:
                gap_end = min(low - 1, requested_high)
                if gap_end >= current:
                    missing.append((current, gap_end))
            current = max(current, high + 1)
            if current > requested_high:
                break
        if current <= requested_high:
            missing.append((current, requested_high))
        return missing

    @staticmethod
    def merge_and_sort(
        cached: List[ExportedMessage], fresh: List[ExportedMessage]
    ) -> List[ExportedMessage]:
        by_id = {msg.id: msg for msg in cached}
        by_id.update({msg.id: msg for msg in fresh})  # fresh wins
        return sorted(by_id.values(), key=lambda m: m.id)

    # ------------------------------------------------------------------ #
    # Date-range API
    # ------------------------------------------------------------------ #

    async def iter_messages_by_date(
        self, chat_id: Union[int, str], from_date: Optional[str], to_date: Optional[str],
        topic_id: int = 0,
        *, exact_bounds: Optional[tuple[Optional[datetime], Optional[datetime]]] = None,
    ) -> AsyncGenerator[ExportedMessage, None]:
        if not self.enabled or self._db is None:
            return

        chat_id_int = int(chat_id)
        if exact_bounds is None:
            ts_from = int(self._date_str_to_timestamp(from_date))
            ts_to = int(self._date_str_to_timestamp(to_date)) + 86400 - 1
        else:
            start, end = exact_bounds
            ts_from = int(start.timestamp()) if start else -62135596800
            ts_to = int(end.timestamp()) if end else 253402300799
        await self._touch(chat_id_int, topic_id)

        async with self._acquire_read() as rc:
            async with rc.execute(
                "SELECT data FROM messages"
                " WHERE chat_id=? AND topic_id=? AND msg_ts BETWEEN ? AND ?"
                " ORDER BY msg_id",
                (chat_id_int, topic_id, ts_from, ts_to),
            ) as cursor:
                while True:
                    rows = await cursor.fetchmany(settings.CACHE_FETCH_CHUNK_SIZE)
                    if not rows:
                        break
                    for row in rows:
                        try:
                            yield self._deserialize(row[0])
                        except Exception as exc:
                            raise RuntimeError(f"corrupt cached message in chat {chat_id_int}") from exc

    async def get_messages_by_date(
        self, chat_id: Union[int, str], from_date: str, to_date: str,
        topic_id: int = 0,
    ) -> List[ExportedMessage]:
        result = []
        async for msg in self.iter_messages_by_date(chat_id, from_date, to_date, topic_id=topic_id):
            result.append(msg)
        return result

    async def count_messages_by_date(
        self, chat_id: Union[int, str], from_date: str, to_date: str,
        topic_id: int = 0, *, exact_bounds: Optional[tuple[datetime, datetime]] = None,
    ) -> int:
        if not self.enabled or self._db is None:
            return 0
        ts_from = int(self._date_str_to_timestamp(from_date))
        ts_to   = int(self._date_str_to_timestamp(to_date)) + 86400 - 1
        if exact_bounds is not None:
            ts_from, ts_to = (int(bound.timestamp()) for bound in exact_bounds)
        async with self._db.execute(
            "SELECT COUNT(*) FROM messages"
            " WHERE chat_id=? AND topic_id=? AND msg_ts BETWEEN ? AND ?",
            (int(chat_id), topic_id, ts_from, ts_to),
        ) as cur:
            row = await cur.fetchone()
            return row[0] if row else 0

    async def get_cached_date_ranges(self, chat_id: Union[int, str],
                                    topic_id: int = 0) -> List[List[str]]:
        if not self.enabled or self._db is None:
            return []
        async with self._db.execute(
            "SELECT from_date, to_date FROM chat_date_ranges"
            " WHERE chat_id=? AND topic_id=? ORDER BY from_date",
            (int(chat_id), topic_id),
        ) as cur:
            rows = await cur.fetchall()
        return [[r[0], r[1]] for r in rows]

    async def get_missing_date_ranges(
        self, chat_id: Union[int, str], from_date: str, to_date: str,
        topic_id: int = 0,
    ) -> List[Tuple[str, str]]:
        if not self.enabled:
            return [(from_date, to_date)]
        cached = await self.get_cached_date_ranges(chat_id, topic_id=topic_id)
        if not cached:
            return [(from_date, to_date)]
        return self._compute_missing_date_ranges(cached, from_date, to_date)

    @_serialized_write
    async def begin_date_refresh(
        self, chat_id: int, topic_id: int, start: Optional[datetime], end: Optional[datetime],
    ) -> None:
        """Snapshot only pre-existing IDs, before the single worker starts this gap."""
        if self._db is None:
            return
        await self._db.execute("DELETE FROM date_candidates")
        await self._db.execute(
            "INSERT INTO date_candidates SELECT chat_id, topic_id, msg_id FROM messages"
            " WHERE chat_id=? AND topic_id=? AND msg_ts BETWEEN ? AND ?",
            (int(chat_id), topic_id, int(start.timestamp()) if start else -62135596800,
             int(end.timestamp()) if end else 253402300799),
        )
        await self._db.commit()

    @_serialized_write
    async def finish_date_refresh(self, chat_id: int, topic_id: int) -> None:
        """Only after normal exhaustion: remaining candidates were absent from Telegram."""
        if self._db is None:
            return
        scope = (int(chat_id), topic_id)
        async with self._db.execute(
            "SELECT MIN(msg_id) FROM date_candidates WHERE chat_id=? AND topic_id=?", scope
        ) as cur:
            first = (await cur.fetchone())[0]
        if first is None:
            return
        try:
            obsolete = await self._invalidate_artifacts_from(*scope, first)
            await self._db.execute(
                "DELETE FROM messages WHERE chat_id=? AND topic_id=? AND msg_id IN"
                " (SELECT msg_id FROM date_candidates WHERE chat_id=? AND topic_id=?)",
                scope + scope,
            )
            # Keep checked ID coverage (including proven empty gaps), but
            # visible ranges must still start and end at an actual message.
            async with self._db.execute(
                "SELECT MIN(m.msg_id), MAX(m.msg_id) FROM chat_id_ranges r"
                " JOIN messages m ON m.chat_id=r.chat_id AND m.topic_id=r.topic_id"
                " AND m.msg_id BETWEEN r.min_id AND r.max_id"
                " WHERE r.chat_id=? AND r.topic_id=? GROUP BY r.min_id", scope,
            ) as cur:
                visible = await cur.fetchall()
            await self._db.execute("DELETE FROM chat_id_ranges WHERE chat_id=? AND topic_id=?", scope)
            await self._db.executemany(
                "INSERT INTO chat_id_ranges VALUES (?, ?, ?, ?)",
                [scope + tuple(bounds) for bounds in visible],
            )
            await self._db.execute("DELETE FROM date_candidates")
            await self._refresh_chat_meta(*scope, obsolete=obsolete)  # commits the entire reconciliation
        except BaseException:
            await self._db.rollback()
            raise

    @_serialized_write
    async def mark_date_range_checked(
        self, chat_id: Union[int, str], from_date: str, to_date: str,
        topic_id: int = 0,
    ) -> None:
        """Record only complete UTC calendar days from a successful history read."""
        if not self.enabled or self._db is None:
            return
        chat_id_int = int(chat_id)
        await self._add_date_range(chat_id_int, topic_id, from_date, to_date)
        await self._db.commit()

    @staticmethod
    def _compute_missing_date_ranges(
        cached: List[List[str]], from_date: str, to_date: str
    ) -> List[Tuple[str, str]]:
        req_start = date.fromisoformat(from_date)
        req_end   = date.fromisoformat(to_date)
        missing: list = []
        current = req_start
        for low_s, high_s in cached:
            low  = date.fromisoformat(low_s)
            high = date.fromisoformat(high_s)
            if low > current:
                gap_end = min(low - timedelta(days=1), req_end)
                if gap_end >= current:
                    missing.append((current.isoformat(), gap_end.isoformat()))
            current = max(current, high + timedelta(days=1))
            if current > req_end:
                break
        if current <= req_end:
            missing.append((current.isoformat(), req_end.isoformat()))
        return missing

    # ------------------------------------------------------------------ #
    # Internal range merge helpers
    # ------------------------------------------------------------------ #

    async def _add_range(self, chat_id: int, topic_id: int, new_min: int, new_max: int):
        # Единственный caller — store_messages (владеет outer-транзакцией, commit
        # на верхнем уровне). aiosqlite isolation_level="" открывает deferred tx на
        # первом DML — manual BEGIN IMMEDIATE здесь = nested transaction error.
        # Single-writer гарантирует, что reader не увидит окно "no ranges":
        # execute() сериализованы в одном connection.
        cached = await self.get_cached_ranges(chat_id, topic_id=topic_id)
        merged = self._merge_intervals(cached + [[new_min, new_max]])
        await self._db.execute(
            "DELETE FROM chat_id_ranges WHERE chat_id=? AND topic_id=?", (chat_id, topic_id)
        )
        await self._db.executemany(
            "INSERT INTO chat_id_ranges(chat_id, topic_id, min_id, max_id) VALUES (?,?,?,?)",
            [(chat_id, topic_id, r[0], r[1]) for r in merged],
        )

    async def _add_coverage_range(
        self, chat_id: int, topic_id: int, new_min: int, new_max: int,
    ) -> None:
        cached = await self.get_coverage_ranges(chat_id, topic_id=topic_id)
        merged = self._merge_intervals(cached + [[new_min, new_max]])
        checked_at = time.time()
        await self._db.execute(
            "DELETE FROM chat_id_coverage_ranges WHERE chat_id=? AND topic_id=?",
            (chat_id, topic_id),
        )
        await self._db.executemany(
            "INSERT INTO chat_id_coverage_ranges("
            "chat_id, topic_id, min_id, max_id, checked_at"
            ") VALUES (?,?,?,?,?)",
            [(chat_id, topic_id, r[0], r[1], checked_at) for r in merged],
        )

    @staticmethod
    def _merge_intervals(intervals: List[List[int]]) -> List[List[int]]:
        if not intervals:
            return []
        sorted_iv = sorted(intervals, key=lambda x: x[0])
        merged = [sorted_iv[0][:]]
        for low, high in sorted_iv[1:]:
            last = merged[-1]
            if low <= last[1] + 1:
                last[1] = max(last[1], high)
            else:
                merged.append([low, high])
        return merged

    async def _add_date_range(self, chat_id: int, topic_id: int, new_from: str, new_to: str):
        # Caller mark_date_range_checked commits the merged full-day coverage.
        cached = await self.get_cached_date_ranges(chat_id, topic_id=topic_id)
        merged = self._merge_date_intervals(cached + [[new_from, new_to]])
        await self._db.execute(
            "DELETE FROM chat_date_ranges WHERE chat_id=? AND topic_id=?", (chat_id, topic_id)
        )
        await self._db.executemany(
            "INSERT INTO chat_date_ranges(chat_id, topic_id, from_date, to_date) VALUES (?,?,?,?)",
            [(chat_id, topic_id, r[0], r[1]) for r in merged],
        )

    @staticmethod
    def _merge_date_intervals(intervals: List[List[str]]) -> List[List[str]]:
        if not intervals:
            return []
        # Parse strings to date objects for comparison, reuse int merge logic
        date_intervals = [[date.fromisoformat(d[0]), date.fromisoformat(d[1])] for d in intervals]
        sorted_iv = sorted(date_intervals, key=lambda x: x[0])
        merged = [sorted_iv[0][:]]
        for low, high in sorted_iv[1:]:
            last = merged[-1]
            if low <= last[1] + timedelta(days=1):
                last[1] = max(last[1], high)
            else:
                merged.append([low, high])
        # Convert back to ISO strings
        return [[d[0].isoformat(), d[1].isoformat()] for d in merged]

    # ------------------------------------------------------------------ #
    # Full-export artifact cache
    # ------------------------------------------------------------------ #

    @staticmethod
    def _artifact_scope() -> str:
        return "full"

    def _artifact_root(self) -> Path:
        return Path(self.artifact_dir).resolve()

    def _artifact_file_path(
        self, chat_id: int, topic_id: int, coverage_max_id: int, message_count: int,
    ) -> Path:
        name = (
            f"chat_{chat_id}_topic_{topic_id}_v{EXPORT_TEXT_FORMAT_VERSION}"
            f"_c{coverage_max_id}_m{message_count}.txt"
        )
        return self._artifact_root() / name

    def _is_artifact_path_safe(self, file_path: str) -> bool:
        try:
            Path(file_path).resolve().relative_to(self._artifact_root())
            return True
        except (OSError, ValueError):
            return False

    async def _finish_artifact_commit(self) -> bool:
        """Return whether the caller was cancelled while SQLite was committing."""
        # A queued SQLite commit can finish after the caller is
        # cancelled. Wait for its outcome before deciding which
        # files may be removed.
        commit = asyncio.create_task(self._db.commit())
        cancelled = False
        while not commit.done():
            try:
                await asyncio.shield(commit)
            except asyncio.CancelledError:
                cancelled = True
        commit.result()
        return cancelled

    async def _commit_removing_artifacts(self, paths) -> None:
        if not paths:
            await self._db.commit()
            return
        cancelled = await self._finish_artifact_commit()
        for path in paths:
            self._unlink_artifact_file(path)
        if cancelled:
            raise asyncio.CancelledError

    def _unlink_artifact_file(self, file_path: str) -> bool:
        if not self._is_artifact_path_safe(file_path):
            logger.warning("Refusing to unlink artifact outside root: %s", file_path)
            return False
        try:
            os.unlink(file_path)
            return True
        except FileNotFoundError:
            return True
        except OSError as exc:
            logger.warning("Failed to unlink export artifact %s: %s", file_path, exc)
            return False

    async def _artifact_metadata_paths(self) -> set[str]:
        if self._db is None:
            return set()
        async with self._db.execute("SELECT file_path FROM export_artifacts") as cur:
            rows = await cur.fetchall()
        paths = set()
        for row in rows:
            try:
                paths.add(str(Path(row[0]).resolve()))
            except OSError:
                paths.add(str(row[0]))
        return paths

    async def _cleanup_orphan_artifacts(self) -> int:
        if self._db is None:
            return 0
        root = self._artifact_root()
        if not root.exists():
            return 0
        active_paths = await self._artifact_metadata_paths()
        removed = 0
        try:
            items = list(root.iterdir())
        except OSError as exc:
            logger.warning("Failed to scan artifact root %s: %s", root, exc)
            return 0
        for item in items:
            if not item.is_file():
                continue
            try:
                resolved = str(item.resolve())
            except OSError:
                continue
            if resolved in active_paths:
                continue
            if self._unlink_artifact_file(str(item)):
                removed += 1
        return removed

    async def _artifact_total_bytes(self) -> int:
        if self._db is None:
            return 0
        async with self._db.execute(
            "SELECT COALESCE(SUM(file_size), 0) FROM export_artifacts"
        ) as cur:
            row = await cur.fetchone()
        return int(row[0] if row else 0)

    async def _invalidate_artifacts_from(
        self, chat_id: int, topic_id: int, first_id: int,
    ) -> list[str]:
        # Metadata shares the caller's transaction. Unlink only after commit.
        async with self._db.execute(
            "DELETE FROM export_artifacts WHERE chat_id=? AND topic_id=?"
            " AND coverage_max_id>=? RETURNING file_path", (chat_id, topic_id, first_id),
        ) as cur:
            return [row[0] for row in await cur.fetchall()]

    def _artifact_matches(self, file_path: str, file_size: int, chat_id: int, topic_id: int,
                          coverage_max_id: int, message_count: int) -> bool:
        # Bind the file identity to the cache entry without reading an entire
        # large TXT on every hit. Legacy files are rebuilt from canonical rows.
        try:
            info = os.lstat(file_path)
        except OSError:
            return False
        expected = self._artifact_file_path(chat_id, topic_id, coverage_max_id, message_count)
        return (stat.S_ISREG(info.st_mode) and info.st_size == file_size
                and Path(file_path) == expected.with_suffix(f".{info.st_mtime_ns}.txt"))

    @_serialized_write
    async def get_full_export_artifact(
        self,
        chat_id: Union[int, str],
        topic_id: int,
        coverage_max_id: int,
        message_count: int,
    ) -> Optional[tuple[str, int]]:
        if not self.enabled or not self.artifact_enabled or self._db is None:
            return None
        chat_id_int = int(chat_id)
        scope = self._artifact_scope()
        async with self._db.execute(
            "SELECT coverage_max_id, message_count, file_size, file_path"
            " FROM export_artifacts"
            " WHERE chat_id=? AND topic_id=? AND scope=? AND format_version=?",
            (chat_id_int, topic_id, scope, EXPORT_TEXT_FORMAT_VERSION),
        ) as cur:
            row = await cur.fetchone()
        if not row:
            return None

        stored_coverage_max_id, stored_message_count, file_size, file_path = row
        if not self._artifact_matches(file_path, file_size, chat_id_int, topic_id,
                                      stored_coverage_max_id, stored_message_count):
            await self._db.execute(
                "DELETE FROM export_artifacts"
                " WHERE chat_id=? AND topic_id=? AND scope=? AND format_version=?",
                (chat_id_int, topic_id, scope, EXPORT_TEXT_FORMAT_VERSION),
            )
            await self._commit_removing_artifacts((file_path,))
            return None
        if stored_coverage_max_id != coverage_max_id or stored_message_count != message_count:
            return None

        await self._db.execute(
            "UPDATE export_artifacts SET last_accessed=?"
            " WHERE chat_id=? AND topic_id=? AND scope=? AND format_version=?",
            (time.time(), chat_id_int, topic_id, scope, EXPORT_TEXT_FORMAT_VERSION),
        )
        await self._db.commit()
        return file_path, file_size

    @_serialized_write
    async def get_latest_full_export_artifact(
        self,
        chat_id: Union[int, str],
        topic_id: int,
        max_coverage_id: int,
        max_message_count: int,
    ) -> Optional[tuple[str, int, int, int]]:
        if not self.enabled or not self.artifact_enabled or self._db is None:
            return None
        chat_id_int = int(chat_id)
        scope = self._artifact_scope()
        async with self._db.execute(
            "SELECT coverage_max_id, message_count, file_size, file_path"
            " FROM export_artifacts"
            " WHERE chat_id=? AND topic_id=? AND scope=? AND format_version=?"
            " AND coverage_max_id<=? AND message_count<=?"
            " ORDER BY coverage_max_id DESC, message_count DESC LIMIT 1",
            (
                chat_id_int,
                topic_id,
                scope,
                EXPORT_TEXT_FORMAT_VERSION,
                max_coverage_id,
                max_message_count,
            ),
        ) as cur:
            row = await cur.fetchone()
        if not row:
            return None

        stored_coverage_max_id, stored_message_count, file_size, file_path = row
        if not self._artifact_matches(file_path, file_size, chat_id_int, topic_id,
                                      stored_coverage_max_id, stored_message_count):
            await self._db.execute(
                "DELETE FROM export_artifacts"
                " WHERE chat_id=? AND topic_id=? AND scope=? AND format_version=?",
                (chat_id_int, topic_id, scope, EXPORT_TEXT_FORMAT_VERSION),
            )
            await self._commit_removing_artifacts((file_path,))
            return None

        await self._db.execute(
            "UPDATE export_artifacts SET last_accessed=?"
            " WHERE chat_id=? AND topic_id=? AND scope=? AND format_version=?",
            (time.time(), chat_id_int, topic_id, scope, EXPORT_TEXT_FORMAT_VERSION),
        )
        await self._db.commit()
        return file_path, int(file_size), int(stored_coverage_max_id), int(stored_message_count)

    async def save_full_export_artifact(
        self,
        chat_id: Union[int, str],
        topic_id: int,
        coverage_max_id: int,
        message_count: int,
        source_path: str,
    ) -> Optional[tuple[str, int]]:
        if not self.enabled or not self.artifact_enabled or self._db is None:
            return None
        try:
            file_size = os.path.getsize(source_path)
        except OSError:
            return None
        if file_size < self.artifact_min_bytes or file_size > self.artifact_max_bytes:
            return None

        chat_id_int = int(chat_id)
        root = self._artifact_root()
        root.mkdir(parents=True, exist_ok=True)
        # Keep the existing artifact until its replacement is durable. This
        # optional copy must leave room for the journal and SQLite writes.
        reserve = max(0, settings.EXPORT_MIN_FREE_DISK_MB) * 1024 * 1024
        try:
            if shutil.disk_usage(root).free < file_size + reserve:
                return None
        except OSError as exc:
            logger.warning("Skipping TXT cache copy: cannot check free space: %s", exc)
            return None
        final_path = self._artifact_file_path(
            chat_id_int, topic_id, coverage_max_id, message_count,
        )
        tmp_path = root / f".{final_path.name}.{uuid.uuid4().hex}.tmp"

        try:
            with open(source_path, "rb") as src, open(tmp_path, "wb") as dst:
                # A single blocking fsync can stall every bot job, even on
                # a small file. Join each bounded write before closing handles.
                while await complete_checkpoint(asyncio.to_thread(_copy_artifact_block, src, dst)):
                    pass
                await complete_checkpoint(asyncio.to_thread(_sync_artifact_file, dst))
            final_path = final_path.with_suffix(f".{tmp_path.stat().st_mtime_ns}.txt")
            if final_path.exists():
                os.unlink(tmp_path)
                return None
            os.replace(tmp_path, final_path)
        except BaseException:
            try:
                os.unlink(tmp_path)
            except FileNotFoundError:
                pass
            raise

        committed = False
        try:
            # From rename onwards the uncommitted-final cleanup owns this path.
            await complete_checkpoint(asyncio.to_thread(_sync_artifact_directory, root))
            async with self._eviction_lock:
                async with self._write_transaction():
                    scope = self._artifact_scope()
                    async with self._db.execute(
                        "SELECT file_path FROM export_artifacts"
                        " WHERE chat_id=? AND topic_id=? AND scope=? AND format_version=?",
                        (chat_id_int, topic_id, scope, EXPORT_TEXT_FORMAT_VERSION),
                    ) as cur:
                        old_row = await cur.fetchone()
                    old_path = old_row[0] if old_row else None
                    now = time.time()
                    await self._db.execute(
                        """
                        INSERT INTO export_artifacts(
                            chat_id, topic_id, scope, format_version,
                            coverage_max_id, message_count, file_size, file_path,
                            last_accessed, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(chat_id, topic_id, scope, format_version) DO UPDATE SET
                            coverage_max_id = excluded.coverage_max_id,
                            message_count   = excluded.message_count,
                            file_size       = excluded.file_size,
                            file_path       = excluded.file_path,
                            last_accessed   = excluded.last_accessed,
                            created_at      = excluded.created_at
                        """,
                        (
                            chat_id_int,
                            topic_id,
                            scope,
                            EXPORT_TEXT_FORMAT_VERSION,
                            coverage_max_id,
                            message_count,
                            file_size,
                            str(final_path),
                            now,
                            now,
                        ),
                    )
                    cancelled = await self._finish_artifact_commit()
                    committed = True

                    if old_path and old_path != str(final_path):
                        key = (chat_id_int, topic_id)
                        if key in self._active_exports:
                            self._retired_artifacts.setdefault(key, set()).add(old_path)
                        else:
                            self._unlink_artifact_file(old_path)
                    if cancelled:
                        raise asyncio.CancelledError
        finally:
            if not committed:
                self._unlink_artifact_file(str(final_path))

        await self.evict_artifacts_if_needed()
        return str(final_path), file_size

    async def evict_artifacts_if_needed(self, max_bytes: Optional[int] = None) -> int:
        async with self._eviction_lock:
            return await self._evict_artifacts_locked(max_bytes)

    @_serialized_write
    async def _evict_artifacts_locked(self, max_bytes: Optional[int] = None) -> int:
        if not self.enabled or self._db is None:
            return 0
        limit = self.artifact_max_bytes if max_bytes is None else int(max_bytes)
        if limit <= 0:
            limit = 0
        total = await self._artifact_total_bytes()
        if total <= limit:
            return 0

        async with self._db.execute(
            "SELECT chat_id, topic_id, scope, format_version, file_size, file_path"
            " FROM export_artifacts ORDER BY last_accessed ASC"
        ) as cur:
            rows = await cur.fetchall()

        evicted = 0
        unlink_after_commit = []
        for chat_id, topic_id, scope, version, file_size, file_path in rows:
            if total <= limit:
                break
            if (chat_id, topic_id) in self._active_exports:
                continue
            await self._db.execute(
                "DELETE FROM export_artifacts"
                " WHERE chat_id=? AND topic_id=? AND scope=? AND format_version=?",
                (chat_id, topic_id, scope, version),
            )
            total -= file_size
            evicted += 1
            unlink_after_commit.append(file_path)
        if evicted:
            await self._commit_removing_artifacts(unlink_after_commit)
        return evicted

    # ------------------------------------------------------------------ #
    # LRU touch & eviction
    # ------------------------------------------------------------------ #

    @_serialized_write
    async def _refresh_chat_meta(self, chat_id: int, topic_id: int, *, obsolete=()) -> None:
        if self._db is None:
            return
        async with self._db.execute(
            _CHAT_META_SIZE_SELECT_SQL,
            (chat_id, topic_id),
        ) as cur:
            row = await cur.fetchone()
        count = row[0] if row else 0
        size_bytes = row[1] if row else 0
        await self._db.execute(
            """
            INSERT INTO chat_meta(chat_id, topic_id, last_accessed, msg_count, size_bytes)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(chat_id, topic_id) DO UPDATE SET
                msg_count = excluded.msg_count,
                size_bytes = excluded.size_bytes
            """,
            (chat_id, topic_id, time.time(), count, size_bytes),
        )
        await self._commit_removing_artifacts(obsolete)

    @_serialized_write
    async def _touch(self, chat_id: int, topic_id: int = 0):
        """Обновляет last_accessed и сразу фиксирует изменение в БД."""
        if self._db is None:
            return
        await self._db.execute(
            "UPDATE chat_meta SET last_accessed=? WHERE chat_id=? AND topic_id=?",
            (time.time(), chat_id, topic_id),
        )
        await self._db.commit()

    @asynccontextmanager
    async def protect_export(self, chat_id: int, topic_id: int):
        """Keep the live export's rows available until its lazy reader is done."""
        key = (int(chat_id), topic_id)
        async with self._eviction_lock:
            self._active_exports[key] = self._active_exports.get(key, 0) + 1
        try:
            yield
        finally:
            remaining = self._active_exports[key] - 1
            if remaining:
                self._active_exports[key] = remaining
            else:
                del self._active_exports[key]
                for path in self._retired_artifacts.pop(key, ()):
                    self._unlink_artifact_file(path)

        # A failed fetch keeps its partial batches for the next run. On success
        # the file has been read, so this topic is eligible for eviction again.
        try:
            await self.evict_if_needed()
        except Exception:
            logger.warning("Post-export cache eviction failed", exc_info=True)

    async def evict_if_needed(self, max_retries: int = 3) -> int:
        for attempt in range(max_retries):
            try:
                return await self._evict_impl()
            except aiosqlite.OperationalError as exc:
                msg = str(exc).lower()
                if "locked" not in msg and "busy" not in msg:
                    raise
                if attempt == max_retries - 1:
                    logger.warning(
                        "evict_if_needed: database busy after %d retries, skipping cycle",
                        max_retries,
                    )
                    return 0
                await asyncio.sleep(0.1 * (2 ** attempt))

    async def _delete_chat_cache_rows(self, chat_id: int, topic_id: int) -> None:
        await self._db.execute(
            "DELETE FROM messages WHERE chat_id=? AND topic_id=?", (chat_id, topic_id)
        )
        await self._db.execute(
            "DELETE FROM chat_id_ranges WHERE chat_id=? AND topic_id=?", (chat_id, topic_id)
        )
        await self._db.execute(
            "DELETE FROM chat_id_coverage_ranges WHERE chat_id=? AND topic_id=?",
            (chat_id, topic_id),
        )
        await self._db.execute(
            "DELETE FROM chat_date_ranges WHERE chat_id=? AND topic_id=?", (chat_id, topic_id)
        )
        await self._db.execute(
            "DELETE FROM chat_meta WHERE chat_id=? AND topic_id=?", (chat_id, topic_id)
        )

    async def _trim_chat_cache_to_row_cap(
        self, chat_id: int, topic_id: int, row_cap: int,
    ) -> int:
        """Drop oldest message rows while retaining accurate cache metadata."""
        async with self._db.execute(
            "SELECT COUNT(*) FROM messages WHERE chat_id=? AND topic_id=?",
            (chat_id, topic_id),
        ) as cur:
            row = await cur.fetchone()
        count = int(row[0] if row else 0)
        excess = max(0, count - row_cap)
        if not excess:
            return 0

        await self._db.execute(
            "DELETE FROM messages WHERE chat_id=? AND topic_id=? AND msg_id IN ("
            " SELECT msg_id FROM messages WHERE chat_id=? AND topic_id=?"
            " ORDER BY msg_id ASC LIMIT ?) ",
            (chat_id, topic_id, chat_id, topic_id, excess),
        )
        async with self._db.execute(
            "SELECT MIN(msg_id) FROM messages WHERE chat_id=? AND topic_id=?",
            (chat_id, topic_id),
        ) as cur:
            row = await cur.fetchone()
        min_retained_id = row[0] if row else None

        # Ranges below the first retained row are no longer cached. Preserve
        # confirmed coverage above that point, clipping a range that crosses it.
        if min_retained_id is None:
            await self._db.execute(
                "DELETE FROM chat_id_ranges WHERE chat_id=? AND topic_id=?",
                (chat_id, topic_id),
            )
            await self._db.execute(
                "DELETE FROM chat_id_coverage_ranges WHERE chat_id=? AND topic_id=?",
                (chat_id, topic_id),
            )
        else:
            for table in ("chat_id_ranges", "chat_id_coverage_ranges"):
                # Older databases can contain overlapping ranges. Moving several
                # primary keys to the same floor would violate UNIQUE; coalesce
                # only ranges crossing the floor, without filling any later gap.
                has_checked_at = table == "chat_id_coverage_ranges"
                column = ", checked_at" if has_checked_at else ""
                aggregate = ", MIN(checked_at)" if has_checked_at else ""
                preserve_time = (
                    f", checked_at=MIN({table}.checked_at, excluded.checked_at)"
                    if has_checked_at else ""
                )
                await self._db.execute(
                    f"INSERT INTO {table}(chat_id, topic_id, min_id, max_id{column}) "
                    f"SELECT chat_id, topic_id, ?, MAX(max_id){aggregate} FROM {table} "
                    "WHERE chat_id=? AND topic_id=? AND min_id<? AND max_id>=? "
                    "GROUP BY chat_id, topic_id "
                    "ON CONFLICT(chat_id, topic_id, min_id) DO UPDATE SET "
                    f"max_id=MAX({table}.max_id, excluded.max_id){preserve_time}",
                    (min_retained_id, chat_id, topic_id, min_retained_id, min_retained_id),
                )
                await self._db.execute(
                    f"DELETE FROM {table} WHERE chat_id=? AND topic_id=? AND min_id<?",
                    (chat_id, topic_id, min_retained_id),
                )

        # Date coverage implies all rows for those days remain available. Once
        # old rows are pruned, conservatively force date-scoped exports to refill.
        await self._db.execute(
            "DELETE FROM chat_date_ranges WHERE chat_id=? AND topic_id=?",
            (chat_id, topic_id),
        )
        async with self._db.execute(
            _CHAT_META_SIZE_SELECT_SQL, (chat_id, topic_id),
        ) as cur:
            meta = await cur.fetchone()
        new_count, new_size = meta if meta else (0, 0)
        await self._db.execute(
            "UPDATE chat_meta SET msg_count=?, size_bytes=? WHERE chat_id=? AND topic_id=?",
            (new_count, new_size, chat_id, topic_id),
        )
        return excess

    def _effective_cache_target(self, logical_size: int) -> int:
        configured = int(self.max_disk_bytes * 0.9)
        try:
            space = shutil.disk_usage(os.path.dirname(self.db_path) or ".")
        except OSError:
            return configured
        reserve = max(0, settings.EXPORT_MIN_FREE_DISK_MB) * 1024 * 1024
        # The cache shares this filesystem with recovery and staging. Cache
        # only up to half of it and do not consume the export disk reserve.
        return min(configured, space.total // 2, max(0, logical_size + space.free - reserve))

    async def _evict_impl(self) -> int:
        if self._db is None:
            return 0
        async with self._eviction_lock:
            count, invalidated = await self._evict_sql()
        for chat_id in invalidated:
            await self._invalidate_cache_ranges_in_redis(chat_id)
        return count

    @_serialized_write
    async def _evict_sql(self):
        if self._db is None:
            return 0, ()

        async with self._db.execute(
            "SELECT COALESCE(SUM(size_bytes), 0) FROM chat_meta"
        ) as cur:
            row = await cur.fetchone()
            total_bytes: int = row[0] if row else 0

        artifact_bytes = await self._artifact_total_bytes()
        total_with_artifacts = total_bytes + artifact_bytes
        target = self._effective_cache_target(total_with_artifacts)

        artifact_budget = min(
            self.artifact_max_bytes,
            max(0, target - total_bytes),
        )
        artifact_evicted = await self._evict_artifacts_locked(max_bytes=artifact_budget)
        if artifact_evicted:
            artifact_bytes = await self._artifact_total_bytes()
            total_with_artifacts = total_bytes + artifact_bytes

        expire_before = time.time() - self.ttl if self.ttl > 0 else None
        row_cap = self.max_messages_per_chat if self.max_messages_per_chat > 0 else None
        # Always include expired or oversized entries, even below the byte
        # budget. Keep the existing LRU ordering for size pressure.
        async with self._db.execute(
            """SELECT chat_id, topic_id, size_bytes,
                      (last_accessed < COALESCE(?, last_accessed)) AS expired,
                      (msg_count > COALESCE(?, msg_count)) AS oversized
               FROM chat_meta
               WHERE ? OR last_accessed < COALESCE(?, last_accessed)
                       OR msg_count > COALESCE(?, msg_count)
               ORDER BY (last_accessed < COALESCE(?, last_accessed)
                         OR msg_count > COALESCE(?, msg_count)) DESC,
                        last_accessed ASC""",
            (expire_before, row_cap, total_with_artifacts > target,
             expire_before, row_cap, expire_before, row_cap),
        ) as cur:
            candidates = await cur.fetchall()

        if not candidates:
            return 0, ()

        changed_topics: set[tuple[int, int]] = set()
        evicted_topic0_chat_ids: list[int] = []

        async def evict_topic(chat_id: int, topic_id: int, size: int) -> None:
            nonlocal artifact_bytes, total_bytes, total_with_artifacts
            async with self._db.execute(
                "SELECT file_path, file_size FROM export_artifacts"
                " WHERE chat_id=? AND topic_id=?",
                (chat_id, topic_id),
            ) as cur:
                artifact_rows = await cur.fetchall()
            artifact_paths = [row[0] for row in artifact_rows]
            chat_artifact_bytes = sum(int(row[1]) for row in artifact_rows)
            if chat_artifact_bytes:
                await self._db.execute(
                    "DELETE FROM export_artifacts WHERE chat_id=? AND topic_id=?",
                    (chat_id, topic_id),
                )
                # Artifact metadata is dropped separately because artifacts are
                # derived cache; unlink only after that deletion is committed.
                await self._commit_removing_artifacts(artifact_paths)
                artifact_bytes -= chat_artifact_bytes
                total_with_artifacts -= chat_artifact_bytes
            await self._delete_chat_cache_rows(chat_id, topic_id)
            if topic_id == 0:
                evicted_topic0_chat_ids.append(int(chat_id))
            lock = self._chat_locks.get(chat_id)
            if lock is not None and not lock.locked() and not lock._waiters:
                self._chat_locks.pop(chat_id, None)
            total_bytes -= size
            total_with_artifacts -= size
            changed_topics.add((int(chat_id), int(topic_id)))
            topic_info = f" topic={topic_id}" if topic_id else ""
            logger.info(
                "Evicted LRU cache for chat %s%s (%s KB freed, remaining ~%s MB)",
                chat_id, topic_info, (size + chat_artifact_bytes) // 1024,
                total_with_artifacts // 1024 // 1024,
            )

        try:
            for chat_id, topic_id, size, expired, oversized in candidates:
                if not expired and not oversized:
                    continue
                if (chat_id, topic_id) in self._active_exports:
                    continue

                # TTL expiry retains its original whole-topic semantics. Apply
                # that policy before trimming row caps, and both before byte LRU.
                if expired:
                    await evict_topic(chat_id, topic_id, int(size))
                elif oversized and row_cap is not None:
                    old_size = int(size)
                    trimmed_rows = await self._trim_chat_cache_to_row_cap(
                        chat_id, topic_id, row_cap,
                    )
                    async with self._db.execute(
                        "SELECT size_bytes FROM chat_meta WHERE chat_id=? AND topic_id=?",
                        (chat_id, topic_id),
                    ) as cur:
                        meta = await cur.fetchone()
                    new_size = int(meta[0]) if meta else 0
                    size = old_size - new_size
                    total_bytes -= size
                    total_with_artifacts -= size
                    if trimmed_rows and topic_id == 0:
                        evicted_topic0_chat_ids.append(int(chat_id))
                    if trimmed_rows:
                        changed_topics.add((int(chat_id), int(topic_id)))
                        logger.info(
                            "Trimmed oldest cache rows for chat %s topic=%s (%s rows)",
                            chat_id, topic_id, trimmed_rows,
                        )

            # Only after mandatory TTL/cap policy has been applied, enforce
            # byte pressure against the remaining topics in true LRU order.
            if total_with_artifacts > target:
                async with self._db.execute(
                    "SELECT chat_id, topic_id, size_bytes FROM chat_meta"
                    " ORDER BY last_accessed ASC"
                ) as cur:
                    lru_candidates = await cur.fetchall()
                for chat_id, topic_id, size in lru_candidates:
                    if total_with_artifacts <= target:
                        break
                    if (chat_id, topic_id) in self._active_exports:
                        continue
                    await evict_topic(chat_id, topic_id, int(size))
            # Artifact metadata is dropped separately because artifact files are derived cache.
            # Message rows and ranges stay in one transaction to avoid phantom ranges.
            await self._db.commit()
        except Exception:
            try:
                await self._db.rollback()
            except Exception as rb_exc:
                logger.warning(f"rollback failed during evict: {rb_exc}")
            raise

        return len(changed_topics), set(evicted_topic0_chat_ids)

    async def reclaim_idle_pages(self) -> int:
        """Return one bounded batch of free pages to disk between exports."""
        if self._db is None or self._active_exports:
            return 0
        try:
            # Use a separate zero-wait connection. A concurrent reader or
            # writer must not delay the next export behind SQLite's busy timeout.
            async with aiosqlite.connect(self.db_path, timeout=0) as db:
                async with db.execute("PRAGMA auto_vacuum") as cur:
                    mode = await cur.fetchone()
                if mode != (2,):
                    return 0
                async with db.execute("PRAGMA freelist_count") as cur:
                    before, = await cur.fetchone()
                if not before:
                    return 0
                # This PRAGMA has no result columns. Python's cursor API
                # may step only once, whereas executescript runs every
                # step to completion before returning.
                await db.executescript(f"PRAGMA incremental_vacuum({min(before, 256)});")
                async with db.execute("PRAGMA freelist_count") as cur:
                    after, = await cur.fetchone()
                async with db.execute("PRAGMA wal_checkpoint(PASSIVE)") as cur:
                    await cur.fetchone()
                return int(before - after)
        except aiosqlite.OperationalError as exc:
            logger.debug("Skipped idle cache vacuum: %s", exc)
            return 0

    # ------------------------------------------------------------------ #
    # Date/timestamp helpers
    # ------------------------------------------------------------------ #

    @staticmethod
    def _parse_date_to_timestamp(date_str: str) -> Optional[float]:
        try:
            dt = datetime.fromisoformat(date_str)
            dt = ensure_utc(dt)
            return dt.timestamp()
        except (ValueError, TypeError):
            logger.warning(f"Невалидная дата при кэшировании: {date_str!r}")
            return None

    @staticmethod
    def _date_str_to_timestamp(date_str: str) -> float:
        dt = datetime.fromisoformat(date_str + "T00:00:00").replace(tzinfo=timezone.utc)
        return dt.timestamp()

    @staticmethod
    def _extract_date_str(date_iso: str) -> str:
        return date_iso[:10]
