import json
import sqlite3
from contextlib import closing
from email.parser import BytesParser
from email.policy import default
from types import SimpleNamespace
from unittest.mock import AsyncMock
from urllib.parse import parse_qs

import httpx
import pytest

from delivery_journal import DeliveryJournal, ScheduledDeliveryJournal
from java_client import JavaBotClient, on_document_confirmed
from models import SendResponsePayload
from scheduled_delivery import DeliveryCheckUnavailable
import java_client


@pytest.mark.asyncio
async def test_empty_client_notification_checks_before_marker():
    payload = SendResponsePayload(task_id="run", status="completed", messages=[], user_id=42,
                                  user_chat_id=42, source="subscription", subscription_id=7)
    payload._before_delivery = AsyncMock()
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.check_schedule = AsyncMock(side_effect=httpx.ConnectError("offline"))
    with pytest.raises(DeliveryCheckUnavailable):
        await client.send_response(payload)
    payload._before_delivery.assert_not_awaited()


@pytest.mark.asyncio
@pytest.mark.parametrize("current", [None, "false", 1])
async def test_invalid_schedule_response_is_not_a_cancellation(current):
    payload = SimpleNamespace(task_id='run', source='subscription', user_id=42, user_chat_id=42, subscription_id=7)
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    transport = httpx.MockTransport(lambda request: httpx.Response(200, json={"current": current}))
    async with httpx.AsyncClient(transport=transport) as http:
        client._http_client = http
        with pytest.raises(ValueError):
            await client.check_schedule(payload)


@pytest.mark.asyncio
async def test_ack_lost_resume_without_duplicate_files(tmp_path, monkeypatch):
    monkeypatch.setattr(java_client.settings, 'CACHE_DB_PATH', str(tmp_path / 'cache.db'))
    path = tmp_path / 'export.txt'
    path.write_text('synthetic')
    payload = SimpleNamespace(task_id='run-1', user_id=42, subscription_id=7, preserve_links=False)
    calls = []
    ack_count = 0

    async def transport(request):
        nonlocal ack_count
        route = request.url.path.rsplit('/', 1)[-1]
        calls.append(route)
        if route == 'prepare':
            return httpx.Response(200, json={'status': 'pending'})
        if route == 'run-1':
            return httpx.Response(200, json={'status': 'ready', 'text': 'recap', 'deliveryId': 'd1'})
        if route == 'sendDocument':
            return httpx.Response(200, json={'ok': True, 'result': {'message_id': 123}})
        if route == 'ack':
            ack_count += 1
            assert json.loads(await request.aread()) == {'owner': 42, 'deliveryId': 'd1'}
            if ack_count == 1:
                raise httpx.ReadTimeout('lost response')
            return httpx.Response(200)
        raise AssertionError(route)

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = DeliveryJournal(tmp_path / 'acks.db')
    confirmed = []
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        with on_document_confirmed(confirmed.append):
            assert await client._scheduled_export(payload, str(path), 'export.txt', True)
        assert confirmed == [len('synthetic')]
        assert client.scheduled_ack_journal.pending_scheduled_acks() == [('run-1', 42, 'd1')]
        client.scheduled_ack_journal = DeliveryJournal(tmp_path / 'acks.db')
        await client.retry_scheduled_acks()
        assert client.scheduled_ack_journal.pending_scheduled_acks() == []
    assert calls.count('sendDocument') == 1
    assert calls.count('ack') == 2


@pytest.mark.asyncio
async def test_new_delivery_only_acknowledges_its_own_run(tmp_path, monkeypatch):
    monkeypatch.setattr(java_client.settings, 'CACHE_DB_PATH', str(tmp_path / 'cache.db'))
    path = tmp_path / 'export.txt'
    path.write_text('synthetic')
    payload = SimpleNamespace(task_id='new', user_id=42, subscription_id=7)
    journal = DeliveryJournal(tmp_path / 'acks.db')
    journal.store_scheduled_ack('old', 51, 'previous')
    acknowledgements = []

    async def transport(request):
        route = request.url.path.rsplit('/', 1)[-1]
        if route == 'prepare':
            return httpx.Response(200, json={'status': 'pending'})
        if route == 'new':
            return httpx.Response(200, json={'status': 'ready', 'text': 'recap', 'deliveryId': 'd1'})
        if route == 'sendDocument':
            return httpx.Response(200, json={'ok': True, 'result': {'message_id': 123}})
        if route == 'ack':
            task = request.url.path.split('/')[-2]
            acknowledgements.append(task)
            return httpx.Response(503 if task == 'old' else 200)
        raise AssertionError(route)

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = journal
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        assert await client._scheduled_export(payload, str(path), path.name, True)
        assert acknowledgements == ['new']
        assert journal.pending_scheduled_acks() == [('old', 51, 'previous')]
        await client.retry_scheduled_acks()
        assert acknowledgements == ['new', 'old']


@pytest.mark.asyncio
async def test_scheduled_split_sends_group_and_cleans_parts(tmp_path, monkeypatch):
    monkeypatch.setattr(java_client.settings, 'CACHE_DB_PATH', str(tmp_path / 'cache.db'))
    monkeypatch.setattr(java_client, 'TELEGRAM_MAX_FILE_SIZE_BYTES', 4)
    path = tmp_path / 'export.txt'
    path.write_text('abcdefghijkl')
    payload = SimpleNamespace(task_id='run-2', source='subscription', user_chat_id=42, user_id=42, subscription_id=7, preserve_links=False)
    calls = []
    async def transport(request):
        route = request.url.path.rsplit('/', 1)[-1]
        calls.append(route)
        if route == 'current':
            return httpx.Response(200, json={'current': True})
        if route == 'sendMediaGroup':
            body = await request.aread()
            assert all(bytes(f'part{i}_export.txt', 'ascii') in body for i in range(1, 4))
            return httpx.Response(200, json={'ok': True, 'result': [{'message_id': i} for i in (1, 2, 3)]})
        raise AssertionError(route)
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        assert await client._scheduled_export(payload, str(path), 'export.txt', False)
    assert calls == ['current', 'sendMediaGroup']


@pytest.mark.asyncio
async def test_failed_ack_stays_journaled_and_conflict_is_rejected(tmp_path):
    journal = DeliveryJournal(tmp_path / 'acks.db')
    journal.store_scheduled_ack('run-1', 42, 'd1')
    with pytest.raises(RuntimeError):
        journal.store_scheduled_ack('run-1', 42, 'different')
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = journal
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda request: httpx.Response(409))) as http:
        client._http_client = http
        await client.retry_scheduled_acks()
    assert journal.pending_scheduled_acks() == [('run-1', 42, 'd1')]


@pytest.mark.asyncio
@pytest.mark.parametrize("next_status", ["cancelled", "pending", None, "ready"])
async def test_file_only_checks_cancellation_between_groups(tmp_path, monkeypatch, next_status):
    monkeypatch.setattr(java_client.settings, 'CACHE_DB_PATH', str(tmp_path / 'cache.db'))
    monkeypatch.setattr(java_client, 'TELEGRAM_MAX_FILE_SIZE_BYTES', 4)
    path = tmp_path / 'export.txt'
    path.write_text('x' * 44)
    payload = SimpleNamespace(task_id='run-3', user_id=42, subscription_id=7, preserve_links=False)
    calls = []
    checks = 0

    async def transport(request):
        nonlocal checks
        route = request.url.path.rsplit('/', 1)[-1]
        calls.append(route)
        if route == 'prepare':
            return httpx.Response(200, json={'status': 'file_only'})
        if route == 'run-3':
            checks += 1
            return httpx.Response(200, json={'status': 'file_only' if checks == 1 else next_status})
        if route == 'sendMediaGroup':
            body = await request.aread()
            assert all(f'part{i}_export.txt'.encode() in body for i in range(1, 10))
            return httpx.Response(200, json={'ok': True, 'result': [{'message_id': i} for i in range(1, 10)]})
        raise AssertionError(route)

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    confirmed = []
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        with on_document_confirmed(confirmed.append):
            expected = DeliveryCheckUnavailable if next_status in (None, "ready") else java_client.ScheduleCancelled
            with pytest.raises(expected):
                await client._scheduled_export(payload, str(path), 'export.txt', True)
    assert calls == ['prepare', 'run-3', 'sendMediaGroup', 'run-3']
    assert confirmed == []


@pytest.mark.asyncio
@pytest.mark.parametrize('end,success', [('delivered', True), ('cancelled', False), ('ready', False), ('failed', False)])
async def test_previous_delivery_cancellation_or_missing_text_prevents_sending(tmp_path, monkeypatch, end, success):
    path = tmp_path / 'export.txt'
    path.write_text('synthetic')
    payload = SimpleNamespace(task_id='task', source='subscription', user_chat_id=42, user_id=42, subscription_id=7)
    statuses = iter(['pending', 'pending', end])
    routes = []

    async def transport(request):
        routes.append(request.url.path.split('/')[-1])
        return httpx.Response(200, json={'status': next(statuses)})

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    monkeypatch.setattr(java_client.asyncio, 'sleep', AsyncMock())
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        if end == 'cancelled':
            with pytest.raises(java_client.ScheduleCancelled):
                await client._scheduled_export(payload, str(path), 'export.txt', True)
        else:
            assert await client._scheduled_export(payload, str(path), 'export.txt', True) is success
    assert routes == ['prepare', 'task', 'task']


@pytest.mark.asyncio
@pytest.mark.parametrize('lost', [True, False])
async def test_group_receipts_keep_filename_order_and_do_not_trigger_resend(tmp_path, monkeypatch, lost):
    monkeypatch.setattr(java_client.settings, 'CACHE_DB_PATH', str(tmp_path / 'cache.db'))
    monkeypatch.setattr(java_client, 'TELEGRAM_MAX_FILE_SIZE_BYTES', 4)
    path = tmp_path / 'export.txt'
    path.write_text('abcdefgh')
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    payload = SimpleNamespace(source='subscription', user_id=42, user_chat_id=43, subscription_id=7, task_id='group')
    monkeypatch.setenv('AI_ANALYSIS_ENABLED', 'false')
    routes, receipts = [], []

    async def transport(request):
        routes.append(request.url.path.split('/')[-1])
        if routes[-1] == 'current':
            return httpx.Response(200, json={'current': True})
        return httpx.Response(200, json={'ok': True, 'result': [{'message_id': 21}, {'message_id': 23}]})

    async def receipt(*args):
        receipts.append(args)
        if lost:
            raise OSError('synthetic')

    client.delivery_receipt = receipt
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        assert not await client._deliver_export(payload, str(path), 'export.txt')
        payload.user_chat_id = 42
        monkeypatch.setattr(java_client, '_MAX_EXPORT_PARTS', 1)
        assert not await client._deliver_export(payload, str(path), 'export.txt')
        assert routes == []
        monkeypatch.setattr(java_client, '_MAX_EXPORT_PARTS', 2)
        assert await client._deliver_export(payload, str(path), 'export.txt')
        assert await client._deliver_export(payload, str(path), 'export.txt')
    assert routes == ['current', 'sendMediaGroup', 'current']
    expected = [('group', 'part1_export.txt', 21), ('group', 'part2_export.txt', 23)]
    assert receipts == (expected[:1] if lost else expected) * 2


@pytest.mark.asyncio
async def test_deadline_sends_file_once_and_disabled_ai_checks_pause(tmp_path, monkeypatch):
    from unittest.mock import AsyncMock
    monkeypatch.setattr(java_client.settings, 'CACHE_DB_PATH', str(tmp_path / 'cache.db'))
    path = tmp_path / 'export.txt'
    path.write_text('synthetic')
    payload = SimpleNamespace(task_id='task', source='subscription', user_chat_id=42, user_id=42, subscription_id=7)
    routes = []

    async def transport(request):
        route = request.url.path.split('/')[-1]
        routes.append(route)
        if route == 'current':
            return httpx.Response(200, json={'current': False})
        if route == 'sendDocument':
            body = await request.aread()
            assert b'ai:retry:one' in body and b'Retry' in body
            return httpx.Response(200, json={'ok': True, 'result': {'message_id': 12}})
        if 'timeout' in routes:
            return httpx.Response(200, json={'status': 'failed', 'text': 'timeout',
                                             'retryData': 'ai:retry:one', 'retryLabel': '🔄 Retry'})
        return httpx.Response(200, json={'status': 'pending'})

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    monkeypatch.setattr(java_client.asyncio, 'sleep', AsyncMock(side_effect=TimeoutError))
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        with pytest.raises(java_client.ScheduleCancelled):
            await client._scheduled_export(payload, str(path), 'export.txt', False)
        assert routes == ['current']
        assert await client._scheduled_export(payload, str(path), 'export.txt', True)
        assert routes == ['current', 'prepare', 'task', 'timeout', 'task', 'sendDocument']


@pytest.mark.asyncio
async def test_scheduled_uncertain_upload_does_not_send_failure_notice(tmp_path, monkeypatch):
    from unittest.mock import AsyncMock
    from models import SendResponsePayload
    path = tmp_path / 'export.txt'
    path.write_text('export')
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.bot_token = 'test'
    monkeypatch.setattr(client, '_stream_to_temp_json', AsyncMock(return_value=str(tmp_path / 'input.json')))
    (tmp_path / 'input.json').write_text('{}')
    monkeypatch.setattr(client, '_upload_file_to_java', AsyncMock(return_value=str(path)))
    monkeypatch.setattr(client, '_file_is_effectively_empty', AsyncMock(return_value=False))
    monkeypatch.setattr(client, '_deliver_export', AsyncMock(return_value=False))
    notify = AsyncMock()
    monkeypatch.setattr(client, 'notify_user_failure', notify)
    payload = SendResponsePayload(task_id='run-4', status='completed', messages=[], actual_count=1,
                                  user_chat_id=42, user_id=42, subscription_id=7, source='subscription')
    assert not await client.send_response(payload)
    notify.assert_not_awaited()


@pytest.mark.asyncio
async def test_retirement_retries_lost_response_and_rejects_foreign_ids(tmp_path, monkeypatch):
    from delivery_journal import ScheduledDeliveryJournal
    import delivery_journal

    monkeypatch.setattr(java_client.settings, 'CACHE_DB_PATH', str(tmp_path / 'cache.db'))
    clock = 1700000000
    monkeypatch.setattr(delivery_journal, 'time', SimpleNamespace(time=lambda: clock))
    path = tmp_path / 'export.txt'
    path.write_text('text')
    payload = SimpleNamespace(task_id='run', source='subscription', user_chat_id=42, user_id=42, subscription_id=7)
    journal = ScheduledDeliveryJournal(tmp_path / 'scheduled-delivery.db')
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = DeliveryJournal(tmp_path / 'acks.db')
    calls = []

    def transport(request):
        route = request.url.path.rsplit('/', 1)[-1]
        if route == 'current':
            return httpx.Response(200, json={'current': True})
        if route == 'sendDocument':
            return httpx.Response(200, json={'ok': True, 'result': {'message_id': 9}})
        assert route == 'retire'
        assert request.extensions['timeout']['read'] == 10
        assert json.loads(request.content) == [dict(taskId='run', owner=42, subscriptionId=7, completedAt=1700000000)]
        calls.append(route)
        if len(calls) == 1:
            raise httpx.ReadTimeout('lost response')
        return httpx.Response(200, json=['run', 'foreign'] if len(calls) == 2 else ['run'])

    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        assert await client._scheduled_export(payload, str(path), path.name, False)
        await client.retire_scheduled_deliveries()
        assert calls == []
        clock += 31 * 86400
        for error in (httpx.ReadTimeout, ValueError):
            with pytest.raises(error):
                await client.retire_scheduled_deliveries()
            assert journal.message_ids('run:files:0') == [9]
            clock += 86401
        await client.retire_scheduled_deliveries()
        assert journal.message_ids('run:files:0') is None
        clock += 86401
        await client.retire_scheduled_deliveries()
        assert len(calls) == 3


@pytest.mark.asyncio
@pytest.mark.parametrize("delivery_id", [7, ["unexpected"], " "])
async def test_unjournalable_ready_reply_never_reaches_telegram(tmp_path, monkeypatch, delivery_id):
    monkeypatch.setattr(java_client.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    path = tmp_path / "file.txt"
    path.write_text("synthetic")
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = DeliveryJournal(tmp_path / "acks.db")
    payload = SimpleNamespace(task_id="run", user_id=42, subscription_id=7)
    calls = []

    def transport(request):
        route = request.url.path.rsplit("/", 1)[-1]
        calls.append(route)
        if route == "prepare":
            return httpx.Response(200, json={"status": "pending"})
        if route == "run":
            return httpx.Response(200, json={"status": "ready", "text": "recap", "deliveryId": delivery_id})
        if route == "sendDocument":
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 1}})
        return httpx.Response(200)

    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        with pytest.raises(DeliveryCheckUnavailable):
            await client._scheduled_export(payload, str(path), path.name, True)
    assert "sendDocument" not in calls
    assert client.scheduled_ack_journal.pending_scheduled_acks() == []


@pytest.mark.asyncio
@pytest.mark.parametrize("reply", [None, [], {}, {"status": "unexpected"}])
async def test_invalid_poll_is_unavailable_not_cancelled(tmp_path, reply):
    path = tmp_path / "export.txt"
    path.write_text("synthetic")
    payload = SimpleNamespace(task_id="run", user_id=42, subscription_id=7)
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    routes = []

    def transport(request):
        route = request.url.path.rsplit("/", 1)[-1]
        routes.append(route)
        return httpx.Response(200, json={"status": "pending"} if route == "prepare" else reply)

    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        with pytest.raises(DeliveryCheckUnavailable):
            await client._scheduled_export(payload, str(path), path.name, True)
    assert routes == ["prepare", "run"]


@pytest.mark.asyncio
@pytest.mark.parametrize("pause", ["admission", "retry"])
@pytest.mark.parametrize("notice", ["subscription_empty", "generic_empty", "conversion_failed"])
@pytest.mark.parametrize("outcome", ["paused", "unavailable"])
async def test_terminal_notice_requires_a_current_schedule_at_send(monkeypatch, pause, notice, outcome):
    from scheduled_delivery import ScheduleCancelled

    payload = SendResponsePayload(task_id="sub_test", status="completed", messages=[], user_id=42,
                                  user_chat_id=42, source="subscription", subscription_id=7)
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    current = True
    sent = []

    def transport(request):
        if request.url.path.endswith("/current"):
            if not current and outcome == "unavailable":
                raise httpx.ConnectError("schedule status unavailable", request=request)
            return httpx.Response(200, json={"current": current})
        assert request.url.path.endswith("/sendMessage")
        sent.append(request)
        if pause == "retry" and len(sent) == 1:
            return httpx.Response(429, json={"ok": False, "error_code": 429, "parameters": {"retry_after": 1}})
        return httpx.Response(200, json={"ok": True, "result": {"message_id": 4}})

    async def change_at_slot(*_):
        nonlocal current
        if pause == "admission":
            current = False
        return 0

    async def change_during_retry(_):
        nonlocal current
        current = False

    client.bot_rate_redis = SimpleNamespace(eval=change_at_slot)
    monkeypatch.setattr(java_client.asyncio, "sleep", change_during_retry)
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        with pytest.raises(ScheduleCancelled if outcome == "paused" else DeliveryCheckUnavailable):
            if notice == "conversion_failed":
                payload.actual_count = 1
                monkeypatch.setattr(client, "_upload_file_to_java", AsyncMock(return_value=None))
                await client.send_response(payload)
            else:
                title = "@test" if notice == "subscription_empty" else None
                await client.send_empty_export(payload, subscription_title=title)
    assert len(sent) == (1 if pause == "retry" else 0)


@pytest.mark.asyncio
@pytest.mark.parametrize("cancel", [False, True])
async def test_contended_first_ack_preserves_worker_heartbeat_and_delivered_file(tmp_path, monkeypatch, cancel):
    import asyncio
    import sqlite3
    import threading
    from contextlib import closing

    monkeypatch.setattr(java_client.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    path = tmp_path / "export.txt"
    path.write_text("fixture")
    payload = SimpleNamespace(task_id="run", user_id=42, subscription_id=7)
    journal = DeliveryJournal(tmp_path / "acks.db")
    loop = asyncio.get_running_loop()
    locked = asyncio.Event()
    pulse = threading.Event()
    store_started = threading.Event()
    original = journal.store_scheduled_ack
    def writer():
        with closing(sqlite3.connect(journal.path)) as db:
            db.execute("BEGIN IMMEDIATE")
            loop.call_soon_threadsafe(locked.set)
            return store_started.wait(3) and pulse.wait(1.5)
    def heartbeat():
        if cancel:
            sending.cancel()
            loop.call_soon(sending.cancel)  # even a repeated shutdown must not detach the checkpoint
        pulse.set()
    def store(*args):
        store_started.set()
        loop.call_soon_threadsafe(heartbeat)
        return original(*args)
    def confirmed(size):
        # The local acknowledgement must already exist before Redis finalization becomes eligible.
        assert journal.pending_scheduled_acks() == [("run", 42, "d1")]
        observed.append(size)
    monkeypatch.setattr(journal, "store_scheduled_ack", store)
    client = JavaBotClient(max_retries=0)
    await client.aclose()
    client.scheduled_ack_journal = journal
    seen, observed = [], []
    def endpoint(request):
        route = request.url.path.rsplit("/", 1)[-1]
        seen.append(route)
        if route == "prepare":
            return httpx.Response(200, json={"status": "pending"})
        if route == "run":
            return httpx.Response(200, json={"status": "ready", "text": "recap", "deliveryId": "d1"})
        if route == "sendDocument":
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 18}})
        assert route == "ack"
        return httpx.Response(200)
    async with httpx.AsyncClient(transport=httpx.MockTransport(endpoint)) as http:
        client._http_client = http
        holder = asyncio.create_task(asyncio.to_thread(writer))
        try:
            await asyncio.wait_for(locked.wait(), 3)
            with on_document_confirmed(confirmed):
                sending = asyncio.create_task(client._scheduled_export(payload, str(path), path.name, True))
                if cancel:
                    with pytest.raises(asyncio.CancelledError):
                        await sending
                else:
                    assert await sending
            assert await holder, "initial ACK persistence blocked unrelated event-loop work"
            assert observed == [path.stat().st_size]
            if cancel:
                assert journal.pending_scheduled_acks() == [("run", 42, "d1")]
                await client.retry_scheduled_acks()
            assert journal.pending_scheduled_acks() == []
            assert seen.count("sendDocument") == seen.count("ack") == 1
        finally:
            pulse.set()
            await holder


@pytest.mark.asyncio
@pytest.mark.parametrize("redis_retry", [False, True])
async def test_ack_storage_failure_recovers_success_without_resending(tmp_path, monkeypatch, redis_retry):
    from main import ExportWorker
    from models import ExportRequest

    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "true")
    monkeypatch.setattr(java_client.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    monkeypatch.setattr(java_client.settings, "EXPORT_TEMP_DIR", str(tmp_path))
    routes = []

    async def transport(request):
        route = request.url.path.split("/")[-1]
        routes.append(route)
        if route == "prepare":
            return httpx.Response(200, json={"status": "pending"})
        if route == "run-1":
            return httpx.Response(200, json={"status": "ready", "text": "recap", "deliveryId": "d1"})
        if route == "current":
            return httpx.Response(200, json={"current": True})
        if route in ("sendDocument", "sendMessage"):
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 123}})
        if route == "ack":
            assert json.loads(request.content) == {"owner": 42, "deliveryId": "d1"}
            return httpx.Response(200)
        raise AssertionError(route)

    db_path = tmp_path / "delivery-finalizations.db"
    journal = DeliveryJournal(db_path)
    with closing(sqlite3.connect(db_path)) as db:
        db.execute("""CREATE TRIGGER failAck BEFORE INSERT ON scheduled_delivery_acks
                      BEGIN SELECT RAISE(ABORT, 'storage unavailable'); END""")
    job = ExportRequest(task_id="run-1", user_chat_id=42, user_id=42, source="subscription",
                        subscription_id=7, chat_id=-1001234567890)
    worker = ExportWorker()
    client = worker.java_client = JavaBotClient(max_retries=0)
    await client.aclose()
    worker._delivery_journal = client.scheduled_ack_journal = journal
    worker.queue_consumer = AsyncMock()
    worker._setup_processing = AsyncMock(return_value=False)
    worker._verify_and_normalize_chat = AsyncMock(return_value=(True, job, {}, None))
    worker._run_cache_aware_export = AsyncMock(return_value=(1, []))
    for method in ("_release_reader", "heartbeat", "_covers_history", "_claim_result_send", "_cleanup_job"):
        setattr(worker, method, AsyncMock(return_value=True))
    path = tmp_path / "export.txt"
    path.write_text("export")
    source = tmp_path / "synthetic.json"
    source.write_text("{}")
    client._stream_to_temp_json = AsyncMock(return_value=str(source))
    client._upload_file_to_java = AsyncMock(return_value=str(path))
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        await worker.process_job(job)
        parts = ScheduledDeliveryJournal(tmp_path / "scheduled-delivery.db")
        assert parts.message_ids("run-1:files:0") == [123]
        worker.queue_consumer.mark_job_failed.assert_not_awaited()
        assert "sendMessage" not in routes
        assert "ack" not in routes
        assert not journal.pending_scheduled_acks()

        with closing(sqlite3.connect(db_path)) as db:
            db.execute("DROP TRIGGER failAck")
        worker.queue_consumer.mark_job_completed.side_effect = [False, True] if redis_retry else [True]
        worker._pending_deliveries = journal.pending()
        await worker._resume_confirmed_deliveries()
        await client.retry_scheduled_acks()
        if redis_retry:
            # Java already accepted the ACK. A second restart must only finish Redis.
            worker._pending_deliveries = journal.pending()
            assert "run-1" in worker._pending_deliveries
            await worker._resume_confirmed_deliveries()
            await client.retry_scheduled_acks()
        assert worker.queue_consumer.mark_job_completed.await_count == 1 + redis_retry
        assert not journal.pending()
        assert not journal.pending_scheduled_acks()
        assert routes.count("sendDocument") == routes.count("ack") == 1


@pytest.mark.asyncio
@pytest.mark.parametrize("count", [2, 11])
async def test_busy_file_only_multifile_message(tmp_path, monkeypatch, count):
    monkeypatch.setattr(java_client.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    monkeypatch.setattr(java_client.settings, "EXPORT_TEMP_DIR", str(tmp_path))
    monkeypatch.setattr(java_client, "TELEGRAM_MAX_FILE_SIZE_BYTES", 4)
    monkeypatch.setattr("scheduled_delivery.asyncio.sleep", AsyncMock())
    path = tmp_path / "report.txt"
    path.write_text("x" * (4 * count))
    payload = SimpleNamespace(task_id="run", user_id=42, subscription_id=7)
    calls = []
    groups = []
    explanation = "Токены не списаны"

    async def transport(request):
        route = request.url.path.rsplit("/", 1)[-1]
        calls.append(route)
        if route == "prepare":
            return httpx.Response(503, json={"code": "SQLITE_BUSY", "retryable": True})
        if route in ("file-only", "run"):
            return httpx.Response(200, json={"status": "file_only", "text": explanation})
        if route == "sendMediaGroup":
            body = await request.aread()
            message = BytesParser(policy=default).parsebytes(
                b"Content-Type: " + request.headers["content-type"].encode() + b"\r\n\r\n" + body)
            media = json.loads(next(part.get_content() for part in message.iter_parts()
                                    if part.get_param("name", header="content-disposition") == "media"))
            groups.append(media)
            return httpx.Response(200, json={"ok": True, "result": [
                {"message_id": len(groups) * 100 + i} for i in range(len(media))]})
        if route == "sendMessage":
            assert parse_qs((await request.aread()).decode())["text"] == [explanation]
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 999}})
        raise AssertionError(route)

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        assert await client._scheduled_export(payload, str(path), path.name, True)
    assert calls.count("prepare") == 3
    assert calls.count("file-only") == 1
    assert [len(group) for group in groups] == ([2] if count == 2 else [9, 2])
    assert all("caption" not in item for group in groups for item in group)
    assert [route for route in calls if route.startswith("send")] == ["sendMediaGroup"] * len(groups) + ["sendMessage"]


@pytest.mark.asyncio
@pytest.mark.parametrize("busy_count", [1, 3])
async def test_busy_preparation_reuses_txt_and_sends_once(tmp_path, monkeypatch, busy_count, caplog):
    from export_timing import measure_export
    caplog.set_level("INFO", logger="export_timing")
    monkeypatch.setattr(java_client.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    monkeypatch.setattr("scheduled_delivery.asyncio.sleep", AsyncMock())
    path = tmp_path / "report.txt"
    path.write_text("already converted")
    payload = SimpleNamespace(task_id="run", user_id=42, subscription_id=7)
    calls = []
    identity = {"taskId": "run", "owner": 42, "subscriptionId": 7}

    async def transport(request):
        route = request.url.path.split("/")[-1]
        calls.append(route)
        if route == "prepare":
            assert json.loads(request.content) == dict(identity, text="already converted", tooLarge=False)
            if calls.count(route) <= busy_count:
                return httpx.Response(503, json={"code": "SQLITE_BUSY", "retryable": True})
            return httpx.Response(200, json={"status": "file_only"})
        if route == "file-only":
            assert json.loads(request.content) == identity
            return httpx.Response(200, json={"status": "file_only", "text": "no tokens charged"})
        if route == "run":
            return httpx.Response(200, json={"status": "file_only"})
        assert route == "sendDocument"
        body = await request.aread()
        assert b"already converted" in body
        assert (b"no tokens charged" in body) == (busy_count == 3)
        return httpx.Response(200, json={"ok": True, "result": {"message_id": 123}})

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        with measure_export(payload):
            assert await client._scheduled_export(payload, str(path), path.name, True)
    assert f"recap_fallback_sent={int(busy_count == 3)}" in caplog.text
    assert calls.count("prepare") == min(3, busy_count + 1)
    assert calls.count("file-only") == int(busy_count == 3)
    assert calls.count("sendDocument") == 1


@pytest.mark.asyncio
@pytest.mark.parametrize("status,body", [(500, {}), (503, None), (503, {"retryable": True}),
                                         (503, {"code": "SQLITE_BUSY", "retryable": False})])
async def test_unconfirmed_preparation_never_forces_file_only(status, body):
    from scheduled_delivery import prepare_scheduled
    response = httpx.Response(status, json=body)
    post = AsyncMock(return_value=response)
    assert await prepare_scheduled(post, "/root", {}, {}) is response
    post.assert_awaited_once()


@pytest.mark.asyncio
async def test_lost_file_only_response_replays_caption_without_duplicate_send(tmp_path, monkeypatch, caplog):
    from export_timing import measure_export
    caplog.set_level("INFO", logger="export_timing")
    monkeypatch.setattr(java_client.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    monkeypatch.setattr("scheduled_delivery.asyncio.sleep", AsyncMock())
    path = tmp_path / "report.txt"
    path.write_text("original export")
    payload = SimpleNamespace(task_id="replay", user_id=42, subscription_id=7)
    calls = []
    terminal = {"status": "file_only", "text": "no tokens charged"}

    async def transport(request):
        route = request.url.path.split("/")[-1]
        calls.append(route)
        if route == "prepare" and "file-only" not in calls:
            return httpx.Response(503, json={"code": "SQLITE_BUSY", "retryable": True})
        if route == "file-only":
            raise httpx.ReadTimeout("lost response after commit", request=request)
        if route in ("prepare", "replay"):
            return httpx.Response(200, json=terminal)
        assert route == "sendDocument"
        body = await request.aread()
        assert b"no tokens charged" in body and b"original export" in body
        return httpx.Response(200, json={"ok": True, "result": {"message_id": 112}})

    client = JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        with pytest.raises(DeliveryCheckUnavailable):
            await client._scheduled_export(payload, str(path), path.name, True)
        assert "sendDocument" not in calls
        with measure_export(payload):
            assert await client._scheduled_export(payload, str(path), path.name, True)
    assert calls.count("sendDocument") == calls.count("file-only") == 1
    assert "recap_fallback_sent=1" in caplog.text
