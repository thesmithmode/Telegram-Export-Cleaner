
"""Снапшот статистики кэша для админ-дашборда.

Агрегат из chat_meta: общие итоги, top-N чатов по размеру, heatmap
по last_accessed (hot/warm/cold LRU-бакеты).

Публикуется в Redis периодически (fresh-ness до 1 мин), Java-дашборд
читает на запрос — real-time HTTP между контейнерами не нужен.
"""

from __future__ import annotations

import json
import logging
import time
from contextlib import AsyncExitStack
from dataclasses import asdict, dataclass, field
from typing import List, Optional

logger = logging.getLogger(__name__)

REDIS_SNAPSHOT_KEY = "cache:stats:snapshot"
REDIS_SNAPSHOT_TTL = 300  # 5 мин — чуть больше периода публикации (60с)

_HOT_DAYS = 7
_WARM_DAYS = 30
_BUCKET_ORDER = ("hot", "warm", "cold")


@dataclass
class ChatStatEntry:
    chat_id: int
    topic_id: int
    msg_count: int
    size_bytes: int
    last_accessed: float
    pct: float


@dataclass
class CacheStatsSnapshot:
    used_bytes: int
    limit_bytes: int
    pct: float
    total_chats: int
    total_messages: int
    top_chats: List[ChatStatEntry] = field(default_factory=list)
    heatmap: dict = field(default_factory=dict)  # {bucket_name: {chat_count, size_bytes}}
    generated_at: float = 0.0

    def to_json(self) -> str:
        return json.dumps(asdict(self))


async def build_snapshot(
    cache,
    top_n: int = 50,
    now: Optional[float] = None,
) -> CacheStatsSnapshot:
    """Собрать агрегат chat_meta → CacheStatsSnapshot."""
    ts = time.time() if now is None else now
    # One SQLite statement is one snapshot, including when a different process
    # commits mid-refresh. Transfer only one totals row, top_n rows and 3 buckets.
    sql = """
        WITH largest AS (
            SELECT chat_id, topic_id, msg_count, size_bytes, last_accessed
            FROM chat_meta ORDER BY size_bytes DESC, chat_id, topic_id LIMIT ?
        ), temperature AS (
            SELECT size_bytes, CASE WHEN last_accessed >= ? THEN 'hot'
                                    WHEN last_accessed >= ? THEN 'warm' ELSE 'cold' END AS bucket
            FROM chat_meta
        )
        SELECT 0 AS kind, NULL AS bucket, NULL AS chat_id, NULL AS topic_id,
               COUNT(DISTINCT chat_id) AS chat_count, COALESCE(SUM(msg_count), 0) AS messages,
               COALESCE(SUM(size_bytes), 0) AS bytes, NULL AS last_accessed
        FROM chat_meta
        UNION ALL
        SELECT 1, NULL, chat_id, topic_id, NULL, msg_count, size_bytes, last_accessed FROM largest
        UNION ALL
        SELECT 2, bucket, NULL, NULL, COUNT(*), NULL, SUM(size_bytes), NULL
        FROM temperature GROUP BY bucket
        ORDER BY kind, bytes DESC, chat_id, topic_id
    """
    async with AsyncExitStack() as leases:
        db = await leases.enter_async_context(cache._acquire_read())
        if db is cache._db:
            # Pool disabled: don't observe another job's uncommitted changes
            # on the shared connection. Nothing here starts or commits a write.
            await leases.enter_async_context(cache._write_transaction())
        async with db.execute(sql, (top_n, ts - _HOT_DAYS * 86400, ts - _WARM_DAYS * 86400)) as cur:
            totals, *details = await cur.fetchall()

    total_chats, total_messages, used_bytes = totals[4:7]
    limit_bytes = int(getattr(cache, "max_disk_bytes", 0) or 0)
    pct = (used_bytes / limit_bytes * 100.0) if limit_bytes > 0 else 0.0
    top_chats = []
    heatmap = {name: {"chat_count": 0, "size_bytes": 0} for name in _BUCKET_ORDER}
    for kind, bucket, chat, topic, count, messages, size, accessed in details:
        if kind == 1:
            top_chats.append(ChatStatEntry(chat_id=chat, topic_id=topic, msg_count=messages, size_bytes=size,
                                           last_accessed=accessed, pct=(size / used_bytes * 100.0) if used_bytes else 0.0))
        else:
            heatmap[bucket] = {"chat_count": count, "size_bytes": size}

    return CacheStatsSnapshot(
        used_bytes=used_bytes,
        limit_bytes=limit_bytes,
        pct=pct,
        total_chats=total_chats,
        total_messages=total_messages,
        top_chats=top_chats,
        heatmap=heatmap,
        generated_at=ts,
    )


async def publish_snapshot(redis_client, snapshot: CacheStatsSnapshot) -> None:
    """Записать snapshot в Redis с TTL."""
    try:
        await redis_client.set(
            REDIS_SNAPSHOT_KEY,
            snapshot.to_json(),
            ex=REDIS_SNAPSHOT_TTL,
        )
    except Exception as e:
        logger.warning("Failed to publish cache stats snapshot: %s", e)
