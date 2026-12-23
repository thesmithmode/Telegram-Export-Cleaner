"""Local durable handoff from confirmed delivery or export failure to Redis finalization."""

import asyncio
import hashlib
import json
import sqlite3
import time
from contextlib import closing
from pathlib import Path


async def complete_checkpoint(operation):
    """Finish a bounded local receipt transaction before propagating (even repeated) task cancellation."""
    task = asyncio.create_task(operation)
    cancelled = None
    while not task.done():
        try:
            await asyncio.shield(task)
        except asyncio.CancelledError as exc:
            cancelled = exc
    result = task.result()
    if cancelled is not None:
        raise cancelled
    return result


class DeliveryJournal:
    def __init__(self, path: Path):
        self.path = path
        path.parent.mkdir(parents=True, exist_ok=True)
        with closing(sqlite3.connect(path, timeout=30)) as db:
            db.execute("""
                CREATE TABLE IF NOT EXISTS confirmed_deliveries (
                    task_id TEXT PRIMARY KEY,
                    payload TEXT NOT NULL
                )
            """)
            db.execute("""CREATE TABLE IF NOT EXISTS scheduled_delivery_acks (
                task_id TEXT PRIMARY KEY, owner INTEGER NOT NULL, delivery_id TEXT NOT NULL
            )""")
            db.execute("""CREATE TABLE IF NOT EXISTS scheduled_ack_retry (
                task_id TEXT PRIMARY KEY, next_attempt REAL NOT NULL
            )""")
            if "conflicts" not in {row[1] for row in db.execute("PRAGMA table_info(scheduled_ack_retry)")}:
                # Existing deferred rows each represent at least one conflict.
                db.execute("ALTER TABLE scheduled_ack_retry ADD COLUMN conflicts INTEGER NOT NULL DEFAULT 1")

    @staticmethod
    def valid_delivery_id(value) -> bool:
        return isinstance(value, str) and bool(value.strip())

    def store_scheduled_ack(
        self, task_id: str, owner: int, delivery_id: str, *, receipt: dict | None = None,
    ) -> None:
        ScheduledDeliveryJournal._validate_key(task_id)
        if type(owner) is not int or owner <= 0 or not self.valid_delivery_id(delivery_id):
            raise ValueError("invalid scheduled acknowledgement")
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("INSERT OR IGNORE INTO scheduled_delivery_acks VALUES (?, ?, ?)",
                       (task_id, owner, delivery_id))
            row = db.execute("SELECT owner, delivery_id FROM scheduled_delivery_acks WHERE task_id=?", (task_id,)).fetchone()
            if row != (owner, delivery_id):
                raise RuntimeError("scheduled acknowledgement conflicts with journal")
            if receipt is not None:
                # Move the fallback into the ACK queue atomically. A restart
                # after Java accepts it must not recreate it from the receipt.
                restored = {k: v for k, v in receipt.items() if k != "pending_ack_id"}
                db.execute("INSERT OR REPLACE INTO confirmed_deliveries VALUES (?, ?)",
                           (task_id, json.dumps(restored)))

    def pending_scheduled_acks(self, *, due_only: bool = False) -> list[tuple[str, int, str]]:
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            if not due_only:
                return list(db.execute("SELECT task_id, owner, delivery_id FROM scheduled_delivery_acks"))
            return list(db.execute("""SELECT a.task_id, a.owner, a.delivery_id
                FROM scheduled_delivery_acks a LEFT JOIN scheduled_ack_retry r ON r.task_id=a.task_id
                WHERE r.next_attempt IS NULL OR r.next_attempt <= ?""", (time.time(),)))

    def remove_scheduled_ack(self, task_id: str, owner: int, delivery_id: str) -> None:
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("DELETE FROM scheduled_delivery_acks WHERE task_id=? AND owner=? AND delivery_id=?",
                       (task_id, owner, delivery_id))
            db.execute("DELETE FROM scheduled_ack_retry WHERE task_id=? AND NOT EXISTS "
                       "(SELECT 1 FROM scheduled_delivery_acks WHERE task_id=?)", (task_id, task_id))

    def defer_scheduled_ack(self, task_id: str, owner: int, delivery_id: str) -> None:
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("""INSERT INTO scheduled_ack_retry (task_id, next_attempt, conflicts)
                SELECT task_id, ?, 1 FROM scheduled_delivery_acks
                WHERE task_id=? AND owner=? AND delivery_id=?
                ON CONFLICT(task_id) DO UPDATE SET
                    conflicts=MIN(scheduled_ack_retry.conflicts + 1, 3),
                    next_attempt=? + CASE WHEN scheduled_ack_retry.conflicts >= 2 THEN 3600 ELSE 300 END""",
                       (time.time() + 300, task_id, owner, delivery_id, time.time()))

    def claim_scheduled_ack(self, task_id: str, owner: int, delivery_id: str) -> int | None:
        """Reserve an attempt before I/O, including the one-shot escalation."""
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            now = time.time()
            row = db.execute("""SELECT COALESCE(r.conflicts, 0) FROM scheduled_delivery_acks a
                LEFT JOIN scheduled_ack_retry r ON r.task_id=a.task_id
                WHERE a.task_id=? AND a.owner=? AND a.delivery_id=?
                AND (r.next_attempt IS NULL OR r.next_attempt<=?)""", (task_id, owner, delivery_id, now)).fetchone()
            if row is None:
                return None
            stage = row[0]
            if stage:
                db.execute("UPDATE scheduled_ack_retry SET next_attempt=?, conflicts=? WHERE task_id=?",
                           (now + (3600 if stage >= 2 else 300), 3 if stage == 2 else stage, task_id))
            else:
                # A crash during the first POST must not strand the receipt.
                db.execute("""INSERT INTO scheduled_ack_retry (task_id, next_attempt, conflicts)
                    VALUES (?, ?, 0) ON CONFLICT(task_id) DO UPDATE SET next_attempt=excluded.next_attempt""",
                           (task_id, now + 30))
            return stage

    def release_first_ack(self, task_id: str) -> None:
        """Keep transient failures eligible for the next background pass."""
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("DELETE FROM scheduled_ack_retry WHERE task_id=? AND conflicts=0", (task_id,))

    def delay_uncommitted_ack(self, task_id: str) -> None:
        """Delay an unexpected response without counting it as a conflict."""
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("UPDATE scheduled_ack_retry SET next_attempt=? WHERE task_id=?",
                       (time.time() + 300, task_id))

    def store(self, task_id: str, payload: dict) -> None:
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("INSERT OR REPLACE INTO confirmed_deliveries VALUES (?, ?)",
                       (task_id, json.dumps(payload)))

    def pending(self) -> dict[str, dict]:
        with closing(sqlite3.connect(self.path, timeout=30)) as db:
            return {
                task_id: json.loads(payload)
                for task_id, payload in db.execute("SELECT task_id, payload FROM confirmed_deliveries")
            }

    def remove(self, task_id: str) -> None:
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("DELETE FROM confirmed_deliveries WHERE task_id = ?", (task_id,))


class ScheduledDeliveryJournal:
    """Durable, fail-closed Telegram part journal in the worker's local SQLite DB.

    Keys are opaque run/part identifiers, never message text or filenames.
    An interrupted claim is unknown until external reconciliation. Only its owner may release a proven unsent part.
    """

    def __init__(self, path: Path):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("""
                CREATE TABLE IF NOT EXISTS scheduled_delivery_parts (
                    part_key TEXT PRIMARY KEY,
                    message_ids TEXT
                )
            """)
            db.execute("""CREATE TABLE IF NOT EXISTS scheduled_completions (
                task_id TEXT PRIMARY KEY, owner INTEGER NOT NULL, subscription_id INTEGER NOT NULL,
                completed_at INTEGER NOT NULL, next_check INTEGER NOT NULL, parts_snapshot TEXT NOT NULL
            )""")
            db.execute("CREATE INDEX IF NOT EXISTS scheduled_completions_next_check ON scheduled_completions(next_check)")

    @staticmethod
    def _validate_task(task_id):
        import re
        if not isinstance(task_id, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,256}", task_id):
            raise ValueError("invalid scheduled task ID")

    @staticmethod
    def _parts_snapshot(db, task_id):
        prefix = task_id + ":"
        rows = list(db.execute("""SELECT part_key, message_ids FROM scheduled_delivery_parts
            WHERE part_key >= ? AND part_key < ? ORDER BY part_key""", (prefix, task_id + ";")))
        return rows, hashlib.sha256(json.dumps(rows, separators=(",", ":")).encode()).hexdigest()

    def completed(self, task_id, owner, subscription_id, *, cancelled=False):
        self._validate_task(task_id)
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            parts, snapshot = self._parts_snapshot(db, task_id)
            if cancelled and parts:
                return
            now = int(time.time())
            db.execute("""INSERT OR IGNORE INTO scheduled_completions
                VALUES (?, ?, ?, ?, ?, ?)""",
                       (task_id, owner, subscription_id, now, now + 30 * 86400, snapshot))

    def due_for_retirement(self, ack_journal: DeliveryJournal) -> list[dict]:
        now = int(time.time())
        ready = []
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("ATTACH DATABASE ? AS ack", (str(ack_journal.path),))
            db.execute("BEGIN IMMEDIATE")
            candidates = list(db.execute("""SELECT task_id, owner, subscription_id, completed_at, parts_snapshot
                FROM scheduled_completions WHERE next_check <= ? AND completed_at <= ?
                ORDER BY next_check, task_id LIMIT 100""", (now, now - 30 * 86400)))
            for task_id, owner, subscription_id, completed_at, snapshot in candidates:
                db.execute("UPDATE scheduled_completions SET next_check=? WHERE task_id=?", (now + 86400, task_id))
                if db.execute("""SELECT 1 FROM ack.scheduled_delivery_acks WHERE task_id=?
                    UNION ALL SELECT 1 FROM ack.confirmed_deliveries WHERE task_id=? LIMIT 1""",
                              (task_id, task_id)).fetchone():
                    continue
                parts, current = self._parts_snapshot(db, task_id)
                if current != snapshot or any(ids is None for _, ids in parts):
                    continue
                ready.append(dict(taskId=task_id, owner=owner, subscriptionId=subscription_id, completedAt=completed_at))
        return ready

    def retire(self, task_ids: list[str]):
        for task_id in task_ids:
            self._validate_task(task_id)
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            for task_id in task_ids:
                row = db.execute("SELECT parts_snapshot FROM scheduled_completions WHERE task_id=?", (task_id,)).fetchone()
                if row is None:
                    continue
                parts, snapshot = self._parts_snapshot(db, task_id)
                if snapshot != row[0] or any(ids is None for _, ids in parts):
                    continue
                db.executemany("DELETE FROM scheduled_delivery_parts WHERE part_key=?", ((key,) for key, _ in parts))
                db.execute("DELETE FROM scheduled_completions WHERE task_id=?", (task_id,))

    @staticmethod
    def _validate_key(key):
        import re
        if not isinstance(key, str) or not re.fullmatch(r'[A-Za-z0-9_:\-]{1,256}', key):
            raise ValueError('invalid delivery part key')

    def _claim(self, key):
        self._validate_key(key)
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            inserted = db.execute(
                'INSERT OR IGNORE INTO scheduled_delivery_parts(part_key) VALUES (?)', (key,)
            ).rowcount
            if inserted:
                return 'new'
            row = db.execute('SELECT message_ids FROM scheduled_delivery_parts WHERE part_key=?', (key,)).fetchone()
            if row is None:
                raise RuntimeError('delivery claim disappeared')
            return 'confirmed' if row[0] is not None else 'unknown'

    async def claim(self, key):
        import asyncio
        return await asyncio.to_thread(self._claim, key)

    async def release_unsent(self, key):
        """Only the fresh claimant may release: no request left, or the Bot API explicitly rejected it."""
        import asyncio
        self._validate_key(key)

        def discard():
            with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
                db.execute("DELETE FROM scheduled_delivery_parts WHERE part_key=? AND message_ids IS NULL", (key,))

        await asyncio.to_thread(discard)

    def _confirm(self, key, ids):
        self._validate_key(key)
        if (not isinstance(ids, list) or not 1 <= len(ids) <= 10
                or any(type(value) is not int or value <= 0 for value in ids)
                or len(set(ids)) != len(ids)):
            raise ValueError('invalid Telegram message IDs')
        encoded = json.dumps(ids, separators=(',', ':'))
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            updated = db.execute('UPDATE scheduled_delivery_parts SET message_ids=? '
                                 'WHERE part_key=? AND message_ids IS NULL', (encoded, key)).rowcount
            if not updated:
                row = db.execute('SELECT message_ids FROM scheduled_delivery_parts WHERE part_key=?', (key,)).fetchone()
                if row is None or row[0] != encoded:
                    raise RuntimeError('delivery confirmation conflicts with journal')

    async def confirm(self, key, ids):
        import asyncio
        await asyncio.to_thread(self._confirm, key, ids)

    def message_ids(self, key):
        """Read confirmed IDs in file order; return None for absent/unknown."""
        self._validate_key(key)
        with closing(sqlite3.connect(self.path, timeout=30)) as db:
            row = db.execute('SELECT message_ids FROM scheduled_delivery_parts WHERE part_key=?', (key,)).fetchone()
            return json.loads(row[0]) if row and row[0] is not None else None
