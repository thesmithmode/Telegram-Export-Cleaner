"""Local durable handoff from confirmed delivery or export failure to Redis finalization."""

import json
import sqlite3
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
