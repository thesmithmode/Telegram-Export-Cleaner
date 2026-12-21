"""Local durable handoff from confirmed delivery or export failure to Redis finalization."""

import json
import sqlite3
import time
from contextlib import closing
from pathlib import Path


class DeliveryJournal:
    def __init__(self, path: Path):
        self.path = path
        path.parent.mkdir(parents=True, exist_ok=True)
        with closing(sqlite3.connect(path)) as db:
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

    def store_scheduled_ack(self, task_id: str, owner: int, delivery_id: str) -> None:
        ScheduledDeliveryJournal._validate_key(task_id)
        if type(owner) is not int or owner <= 0 or not isinstance(delivery_id, str) or not delivery_id:
            raise ValueError("invalid scheduled acknowledgement")
        with closing(sqlite3.connect(self.path, timeout=30)) as db, db:
            db.execute("INSERT OR IGNORE INTO scheduled_delivery_acks VALUES (?, ?, ?)",
                       (task_id, owner, delivery_id))
            row = db.execute("SELECT owner, delivery_id FROM scheduled_delivery_acks WHERE task_id=?", (task_id,)).fetchone()
            if row != (owner, delivery_id):
                raise RuntimeError("scheduled acknowledgement conflicts with journal")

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

    def scheduled_ack_conflicts(self, task_id: str) -> int:
        with closing(sqlite3.connect(self.path, timeout=30)) as db:
            row = db.execute("SELECT conflicts FROM scheduled_ack_retry WHERE task_id=?", (task_id,)).fetchone()
            return row[0] if row else 0

    def store(self, task_id: str, payload: dict) -> None:
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("INSERT OR REPLACE INTO confirmed_deliveries VALUES (?, ?)",
                       (task_id, json.dumps(payload)))

    def pending(self) -> dict[str, dict]:
        with closing(sqlite3.connect(self.path)) as db:
            return {
                task_id: json.loads(payload)
                for task_id, payload in db.execute("SELECT task_id, payload FROM confirmed_deliveries")
            }

    def remove(self, task_id: str) -> None:
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("DELETE FROM confirmed_deliveries WHERE task_id = ?", (task_id,))


class ScheduledDeliveryJournal:
    """Durable, fail-closed Telegram part journal in the worker's local SQLite DB.

    Keys are opaque run/part identifiers, never message text or filenames.
    An unconfirmed claim is permanently unknown until external reconciliation.
    """

    def __init__(self, path: Path):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("""
                CREATE TABLE IF NOT EXISTS scheduled_delivery_parts (
                    part_key TEXT PRIMARY KEY,
                    message_ids TEXT
                )
            """)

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
