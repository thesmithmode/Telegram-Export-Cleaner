import sqlite3
import time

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
        with sqlite3.connect(journal.path) as db:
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
    path = tmp_path / "old.db"
    with sqlite3.connect(path) as db:
        db.execute("CREATE TABLE scheduled_delivery_acks (task_id TEXT PRIMARY KEY, owner INTEGER NOT NULL, delivery_id TEXT NOT NULL)")
        db.executemany("INSERT INTO scheduled_delivery_acks VALUES (?, ?, ?)",
                       [("ready", 1, "d1"), ("later", 2, "d2"), ("due", 3, "d3")])
    journal = DeliveryJournal(path)
    assert len(journal.pending_scheduled_acks(due_only=True)) == 3
    with sqlite3.connect(path) as db:
        db.executemany("INSERT INTO scheduled_ack_retry (task_id, next_attempt) VALUES (?, ?)",
                       [("later", time.time() + 300), ("due", time.time() - 1)])
    assert set(journal.pending_scheduled_acks(due_only=True)) == {("ready", 1, "d1"), ("due", 3, "d3")}
    assert len(journal.pending_scheduled_acks()) == 3


@pytest.mark.asyncio
async def test_conflict_count_persists_and_only_third_conflict_is_reported(tmp_path):
    import json

    path = tmp_path / "acks.db"
    journal = DeliveryJournal(path)
    journal.store_scheduled_ack("run", 42, "delivery")
    bodies = []
    statuses = iter([404, 409, 404, 503, 409, 200])

    def transport(request):
        bodies.append(json.loads(request.content))
        return httpx.Response(next(statuses))

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        for index in range(6):
            client.scheduled_ack_journal = DeliveryJournal(path)
            before = time.time()
            await client.retry_scheduled_acks()
            with sqlite3.connect(path) as db:
                row = db.execute("SELECT next_attempt FROM scheduled_ack_retry WHERE task_id='run'").fetchone()
                if index < 5:
                    delay = row[0] - before
                    if index < 2:
                        assert 299 <= delay <= 302
                    else:
                        assert 3599 <= delay <= 3602
                    db.execute("UPDATE scheduled_ack_retry SET next_attempt=0 WHERE task_id='run'")
                else:
                    assert row is None
    assert ["repeatedConflict" in body for body in bodies] == [False, False, True, False, False, False]
    assert all(body["repeatedConflict"] is True for body in bodies if "repeatedConflict" in body)
    assert journal.pending_scheduled_acks() == []


def test_old_retry_table_migrates_without_losing_delay(tmp_path):
    path = tmp_path / "old.db"
    with sqlite3.connect(path) as db:
        db.execute("CREATE TABLE scheduled_ack_retry (task_id TEXT PRIMARY KEY, next_attempt REAL NOT NULL)")
        db.execute("INSERT INTO scheduled_ack_retry VALUES ('run', ?)", (time.time() + 300,))
        db.execute("CREATE TABLE scheduled_delivery_acks (task_id TEXT PRIMARY KEY, owner INTEGER NOT NULL, delivery_id TEXT NOT NULL)")
        db.execute("INSERT INTO scheduled_delivery_acks VALUES ('run', 42, 'delivery')")
    journal = DeliveryJournal(path)
    assert journal.pending_scheduled_acks(due_only=True) == []
    journal.defer_scheduled_ack("run", 42, "delivery")
    assert journal.claim_scheduled_ack("run", 42, "delivery") is None
    with sqlite3.connect(path) as db:
        db.execute("UPDATE scheduled_ack_retry SET next_attempt=0")
    assert journal.claim_scheduled_ack("run", 42, "delivery") == 2


@pytest.mark.asyncio
async def test_lost_escalated_response_does_not_repeat_owner_alert(tmp_path):
    import json
    journal = DeliveryJournal(tmp_path / "acks.db")
    journal.store_scheduled_ack("run", 42, "d")
    journal.defer_scheduled_ack("run", 42, "d")
    journal.defer_scheduled_ack("run", 42, "d")
    bodies = []

    def transport(request):
        bodies.append(json.loads(request.content))
        raise httpx.ReadTimeout("response lost")

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        for _ in range(2):
            with sqlite3.connect(journal.path) as db:
                db.execute("UPDATE scheduled_ack_retry SET next_attempt=0")
            client.scheduled_ack_journal = DeliveryJournal(journal.path)
            await client.retry_scheduled_acks()
            assert journal.pending_scheduled_acks(due_only=True) == []
    assert [body.get("repeatedConflict", False) for body in bodies] == [True, False]
    assert journal.pending_scheduled_acks() == [("run", 42, "d")]


@pytest.mark.asyncio
async def test_background_retry_cannot_double_count_inflight_first_ack(tmp_path):
    journal = DeliveryJournal(tmp_path / "acks.db")
    journal.store_scheduled_ack("run", 42, "delivery")
    calls = []

    async def transport(request):
        calls.append(request)
        if len(calls) == 1:
            # Run the background pass while the foreground HTTP response is pending.
            await client.retry_scheduled_acks()
        return httpx.Response(409)

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = journal
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        await client._ack_scheduled_delivery("run", 42, "delivery")
    assert len(calls) == 1
    with sqlite3.connect(journal.path) as db:
        assert db.execute("SELECT conflicts FROM scheduled_ack_retry").fetchall() == [(1,)]


def test_first_ack_reservation_expires_after_restart(tmp_path, monkeypatch):
    path = tmp_path / "acks.db"
    key = ("run", 42, "delivery")
    journal = DeliveryJournal(path)
    journal.store_scheduled_ack(*key)
    now = time.time()
    monkeypatch.setattr(time, "time", lambda: now)
    assert journal.claim_scheduled_ack(*key) == 0
    restarted = DeliveryJournal(path)
    assert restarted.claim_scheduled_ack(*key) is None
    now += 30
    assert restarted.claim_scheduled_ack(*key) == 0
    assert restarted.claim_scheduled_ack(*key) is None


@pytest.mark.asyncio
@pytest.mark.parametrize("unexpected", [201, 202, 204, 206, 302])
async def test_ack_requires_http_200(tmp_path, unexpected):
    journal = DeliveryJournal(tmp_path / "acks.db")
    journal.store_scheduled_ack("run", 42, "receipt")
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = journal
    statuses = iter([unexpected, 200])
    async with httpx.AsyncClient(transport=httpx.MockTransport(
            lambda request: httpx.Response(next(statuses)))) as http:
        client._http_client = http
        await client.retry_scheduled_acks()
        assert journal.pending_scheduled_acks() == [("run", 42, "receipt")]
        with sqlite3.connect(journal.path) as db:
            db.execute("UPDATE scheduled_ack_retry SET next_attempt=0")
        await client.retry_scheduled_acks()
        assert journal.pending_scheduled_acks() == []


@pytest.mark.asyncio
async def test_busy_ack_database_leaves_event_loop_available(tmp_path, monkeypatch):
    """A writer on the same DB (e.g. scheduled retirement) must not stall unrelated exports."""
    import asyncio
    import threading
    from contextlib import closing

    journal = DeliveryJournal(tmp_path / "acks.db")
    journal.store_scheduled_ack("run", 42, "receipt")
    loop = asyncio.get_running_loop()
    locked = asyncio.Event()
    heartbeat = threading.Event()
    claim_started = threading.Event()
    claim = journal.claim_scheduled_ack

    def competing_writer():
        with closing(sqlite3.connect(journal.path)) as db:
            db.execute("BEGIN IMMEDIATE")
            loop.call_soon_threadsafe(locked.set)
            return claim_started.wait(5) and heartbeat.wait(5)

    def claim_with_heartbeat(*args):
        # The same event loop handles the bot and its leases. Its next turn lets
        # the writer release the DB; the timeout only bounds a broken implementation.
        claim_started.set()
        loop.call_soon_threadsafe(heartbeat.set)
        return claim(*args)

    monkeypatch.setattr(journal, "claim_scheduled_ack", claim_with_heartbeat)
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = journal
    requests = []

    def transport(request):
        requests.append(request)
        return httpx.Response(200)

    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        holder = asyncio.create_task(asyncio.to_thread(competing_writer))
        try:
            await asyncio.wait_for(locked.wait(), 5)
            await client.retry_scheduled_acks()
            assert await holder, "SQLite write blocked the event loop until the lock timed out"
        finally:
            claim_started.set()
            heartbeat.set()
            await holder
    assert len(requests) == 1
    assert journal.pending_scheduled_acks() == []
