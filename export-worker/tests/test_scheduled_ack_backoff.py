import httpx
import pytest

from delivery_journal import DeliveryJournal
from java_client import JavaBotClient


@pytest.mark.asyncio
@pytest.mark.parametrize("status", [404, 409])
async def test_conflict_ack_retained_and_deferred(tmp_path, status):
    journal = DeliveryJournal(tmp_path / "acks.db")
    journal.store_scheduled_ack("run", 42, "delivery")
    calls = []

    def transport(request):
        calls.append(request)
        return httpx.Response(status if len(calls) == 1 else 200)

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = journal
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        await client.retry_scheduled_acks()
        client.scheduled_ack_journal = DeliveryJournal(tmp_path / "acks.db")
        await client.retry_scheduled_acks()
        assert len(calls) == 1
        assert journal.pending_scheduled_acks() == [("run", 42, "delivery")]
        with __import__("sqlite3").connect(journal.path) as db:
            db.execute("UPDATE scheduled_ack_retry SET next_attempt=0")
        await client.retry_scheduled_acks()
        assert len(calls) == 2
        assert journal.pending_scheduled_acks() == []


@pytest.mark.asyncio
async def test_scheduled_status_and_prepare_have_bounded_timeouts(tmp_path, monkeypatch):
    from types import SimpleNamespace
    import java_client

    monkeypatch.setattr(java_client.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    path = tmp_path / "export.txt"
    path.write_text("synthetic")
    seen = []

    def transport(request):
        seen.append(request.extensions["timeout"]["read"])
        route = request.url.path.rsplit("/", 1)[-1]
        if route == "current":
            return httpx.Response(200, json={"current": True})
        if route == "prepare":
            return httpx.Response(200, json={"status": "pending"})
        if route == "run":
            return httpx.Response(200, json={"status": "delivered"})
        raise AssertionError(route)

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    payload = SimpleNamespace(task_id="run", user_id=42, user_chat_id=42, subscription_id=7, source="subscription")
    async with httpx.AsyncClient(timeout=600, transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        await client.check_schedule(payload)
        assert await client._scheduled_export(payload, str(path), path.name, True)
    assert seen == [30, 30, 30]


@pytest.mark.asyncio
async def test_scheduled_timeout_request_is_bounded(tmp_path, monkeypatch):
    from contextlib import asynccontextmanager
    from types import SimpleNamespace
    import java_client

    original_timeout = java_client.asyncio.timeout

    @asynccontextmanager
    async def timeout(delay):
        if delay == 480:
            raise TimeoutError
        async with original_timeout(delay):
            yield

    monkeypatch.setattr(java_client.asyncio, "timeout", timeout)
    path = tmp_path / "export.txt"
    path.write_text("synthetic")
    seen = []

    def transport(request):
        route = request.url.path.rsplit("/", 1)[-1]
        seen.append((route, request.extensions["timeout"]["read"]))
        if route == "prepare":
            return httpx.Response(200, json={"status": "pending"})
        if route == "timeout":
            return httpx.Response(200, json={"status": "delivered"})
        raise AssertionError(route)

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(timeout=600, transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        assert await client._scheduled_export(SimpleNamespace(task_id="run", user_id=42, subscription_id=7),
                                              str(path), path.name, True)
    assert seen == [("prepare", 30), ("timeout", 30)]


def test_pending_ack_selection_upgrades_old_database(tmp_path):
    import sqlite3
    import time

    path = tmp_path / "old.db"
    with sqlite3.connect(path) as db:
        db.execute("CREATE TABLE scheduled_delivery_acks (task_id TEXT PRIMARY KEY, owner INTEGER NOT NULL, delivery_id TEXT NOT NULL)")
        db.executemany("INSERT INTO scheduled_delivery_acks VALUES (?, ?, ?)",
                       [("ready", 1, "d1"), ("later", 2, "d2"), ("due", 3, "d3")])
    journal = DeliveryJournal(path)
    assert len(journal.pending_scheduled_acks(due_only=True)) == 3
    with sqlite3.connect(path) as db:
        db.executemany("INSERT INTO scheduled_ack_retry VALUES (?, ?)",
                       [("later", time.time() + 300), ("due", time.time() - 1)])
    assert set(journal.pending_scheduled_acks(due_only=True)) == {("ready", 1, "d1"), ("due", 3, "d3")}
    assert len(journal.pending_scheduled_acks()) == 3
