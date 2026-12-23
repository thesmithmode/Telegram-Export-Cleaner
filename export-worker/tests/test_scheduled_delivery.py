import asyncio
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

import pytest
import httpx

from delivery_journal import ScheduledDeliveryJournal
from scheduled_delivery import DeliveryCheckUnavailable, chunks, confirmed_ids, deliver, groups
from java_client import JavaBotClient, ScheduleCancelled


def make_client(post):
    with patch("java_client.httpx.AsyncClient"):
        client = JavaBotClient()
    client.bot_token = "test"
    client._http_client.post = post
    return client


class Journal:
    def __init__(self):
        self.states = {}
        self.ids = {}

    async def claim(self, key):
        state = self.states.get(key, 'new')
        if state == 'new':
            self.states[key] = 'unknown'
        return state

    async def confirm(self, key, ids):
        self.states[key] = 'confirmed'
        self.ids[key] = ids


def response(result):
    return SimpleNamespace(status_code=200, json=lambda: {'ok': True, 'result': result})


def messages(n):
    return [{'message_id': i + 1} for i in range(n)]


@pytest.mark.parametrize('count,expected', [(2, [2]), (10, [10]), (11, [9, 2]), (20, [10, 10])])
def test_groups(count, expected):
    assert list(groups(count)) == expected


def test_confirmed_group_requires_exact_valid_results():
    assert confirmed_ids(response(messages(2)), 2) == [1, 2]
    assert confirmed_ids(response(messages(1)), 2) is None
    assert confirmed_ids(response([{'message_id': 1}, {'message_id': 1}]), 2) is None


@pytest.mark.asyncio
@pytest.mark.parametrize('count,text', [(1, 'a' * 1024), (2, 'a' * 1024), (11, 'a' * 1025)])
async def test_delivery_order_and_caption(tmp_path, count, text):
    paths = []
    for i in range(count):
        path = tmp_path / str(i)
        path.write_text(str(i))
        paths.append((str(path), f'{i}.txt'))
    calls = []
    async def post(url, **kwargs):
        calls.append((url, kwargs))
        if url.endswith('sendMediaGroup'):
            media = json.loads(kwargs['data']['media'])
            return response(messages(len(media)))
        return response({'message_id': len(calls)})
    client = make_client(post)
    journal = Journal()
    assert await deliver(client, journal, 'run', 1, paths, text) == 'confirmed'
    assert len(calls) == (1 if count <= 2 else 3)
    if count == 1:
        assert calls[0][1]['data']['caption'] == text
    else:
        first = json.loads(calls[0][1]['data']['media'])
        assert first[0].get('caption') == (text if len(text) <= 1024 else None)
        assert all('caption' not in item for item in first[1:])
    if count == 11:
        assert calls[-1][1]['data']['text'] == text
    assert await deliver(client, journal, 'run', 1, paths, text) == 'confirmed'
    assert len(calls) == (1 if count <= 2 else 3)


@pytest.mark.asyncio
async def test_lost_response_stops_replay(tmp_path):
    path = tmp_path / 'x'
    path.write_text('x')
    post = AsyncMock(side_effect=TimeoutError())
    client = make_client(post)
    journal = Journal()
    assert await deliver(client, journal, 'run', 1, [(str(path), 'x')], 'text') == 'unknown'
    assert await deliver(client, journal, 'run', 1, [(str(path), 'x')], 'text') == 'unknown'
    assert post.await_count == 1


def test_unicode_chunks_preserve_text():
    text = '😀' * 3000
    parts = list(chunks(text))
    assert ''.join(parts) == text
    assert all(len(p) <= 4096 for p in parts)


@pytest.mark.asyncio
async def test_unicode_caption_and_cancel_before_text(tmp_path):
    path = tmp_path / 'x'
    path.write_text('x')
    post = AsyncMock(return_value=response({'message_id': 1}))
    client = make_client(post)
    check = AsyncMock(side_effect=[True, False])
    assert await deliver(client, Journal(), 'run', 1, [(str(path), 'x')], '😀' * 1025, check) == 'cancelled'
    assert post.await_count == 1
    post.reset_mock()
    assert await deliver(client, Journal(), 'run2', 1, [(str(path), 'x')], '😀' * 1024) == 'confirmed'
    assert post.await_args.kwargs['data']['caption'] == '😀' * 1024

@pytest.mark.asyncio
@pytest.mark.parametrize("count", [1, 2, 11])
@pytest.mark.parametrize("retry", [None, "ai:retry:one"])
async def test_failure_after_export(tmp_path, count, retry):
    path = tmp_path / "file"
    path.write_text("export")
    async def post(url, **kwargs):
        n = len(kwargs.get("files", {}))
        result = [{"message_id": i + 1} for i in range(n)] if n > 1 else {"message_id": 1}
        return SimpleNamespace(status_code=200, json=lambda: {"ok": True, "result": result})
    client = make_client(AsyncMock(side_effect=post))
    journal = Journal()
    for _ in range(2):
        assert await deliver(client, journal, "incident", 42, [(path, "x")] * count, "failure",
                             failed=True, retry_data=retry) == "confirmed"
    calls = client._http_client.post.await_args_list
    assert len(calls) == {1: 1, 2: 2, 11: 3}[count]
    data = calls[-1].kwargs["data"]
    assert data["caption" if count == 1 else "text"] == "failure"
    assert ("reply_markup" in data) == bool(retry)
    if retry:
        assert retry in data["reply_markup"]


@pytest.mark.asyncio
@pytest.mark.parametrize('count,text_size', [(1, 100), (1, 5000), (2, 100), (2, 5000)])
async def test_another_question_button(tmp_path, count, text_size):
    paths = []
    for i in range(count):
        path = tmp_path / str(i)
        path.write_text('x')
        paths.append((str(path), str(i)))
    calls = []
    async def post(url, **kwargs):
        calls.append((url, kwargs))
        if url.endswith('sendMediaGroup'):
            return response(messages(count))
        return response({'message_id': len(calls)})
    client = make_client(post)
    journal = Journal()
    kwargs = dict(another_data='ai:another:1', another_label='Ещё вопрос')
    assert await deliver(client, journal, 'run', 1, paths, 'a' * text_size, **kwargs) == 'confirmed'
    buttons = [(url, json.loads(data['data']['reply_markup'])) for url, data in calls if 'reply_markup' in data['data']]
    if count == 2 and text_size == 100:
        assert buttons == []
    else:
        assert len(buttons) == 1
        assert buttons[0][1]['inline_keyboard'][0][0]['callback_data'] == 'ai:another:1'
        assert buttons[0][0].endswith('sendDocument' if text_size == 100 else 'sendMessage')
        if text_size > 4096:
            assert 'reply_markup' in calls[-1][1]['data']
    previous_calls = len(calls)
    assert await deliver(client, journal, 'run', 1, paths, 'a' * text_size, **kwargs) == 'confirmed'
    assert len(calls) == previous_calls


@pytest.mark.asyncio
@pytest.mark.parametrize('bad', [
    TimeoutError(), SimpleNamespace(status_code=503), response({'message_id': False}),
    SimpleNamespace(status_code=200, json=lambda: json.loads('not json')),
])
async def test_uncertain_text_after_document_keeps_document_receipt_and_blocks_replay(tmp_path, bad):
    path = tmp_path / 'x'
    path.write_text('x')
    post = AsyncMock(side_effect=[response({'message_id': 9}), bad])
    client = make_client(post)
    journal = Journal()
    for _ in range(2):
        assert await deliver(client, journal, 'run', 1, [(path, 'x')], 'a' * 1025) == 'unknown'
    assert journal.ids == {'run:files:0': [9]}
    assert journal.states['run:text:0'] == 'unknown'
    assert post.await_count == 2


@pytest.mark.asyncio
async def test_rejects_empty_or_invalid_parts_without_resending(tmp_path):
    post = AsyncMock(return_value=response(None))
    client = make_client(post)
    path = tmp_path / 'doc'
    path.write_text('hello')
    journal = Journal()
    with pytest.raises(ValueError, match='at least one'):
        await deliver(client, journal, 'run', 1, [])
    for part in ('files', 'text'):
        journal.states[f'run:{part}:0'] = 'corrupt'
        with pytest.raises(ValueError, match='invalid journal'):
            await deliver(client, journal, 'run', 1, [(path, 'doc')], 'a' * 1025)
        journal.states[f'run:{part}:0'] = 'confirmed'
    post.assert_not_awaited()
    assert await deliver(client, journal, 'second', 1, [(path, 'doc')]) == 'unknown'
    assert await deliver(client, journal, 'second', 1, [(path, 'doc')]) == 'unknown'
    post.assert_awaited_once()

@pytest.mark.asyncio
@pytest.mark.parametrize("during_admission", ["cancel", "timeout"])
async def test_text_admission_cannot_send_stale_recap_or_strand_unsent_part(tmp_path, during_admission):
    path = tmp_path / "file"
    path.write_text("export")
    post = AsyncMock(return_value=response({"message_id": 1}))
    client = make_client(post)
    client.bot_rate_redis = AsyncMock()
    journal = Journal()
    current = True

    async def admit(*args):
        nonlocal current
        if post.await_count:
            if during_admission == "timeout":
                raise httpx.PoolTimeout("no Telegram slot")
            current = False
        return 0

    async def check():
        return current

    client.bot_rate_redis.eval.side_effect = admit
    delivery = deliver(client, journal, "run", 1, [(str(path), "file")], "a" * 1025, check)
    if during_admission == "timeout":
        with pytest.raises(DeliveryCheckUnavailable):
            await delivery
    else:
        assert await delivery == "cancelled"
    assert journal.states == {"run:files:0": "confirmed"}
    assert post.await_count == 1


@pytest.mark.asyncio
async def test_check_failure_after_file_preserves_partial_delivery(tmp_path):
    path = tmp_path / "file"
    path.write_text("export")
    post = AsyncMock(return_value=response({"message_id": 1}))
    client = make_client(post)
    journal = Journal()
    check = AsyncMock(side_effect=[True, OSError("offline")])
    with pytest.raises(DeliveryCheckUnavailable):
        await deliver(client, journal, "run", 1, [(str(path), "file")], "a" * 1025, check)
    assert journal.states["run:files:0"] == "confirmed"
    assert post.await_count == 1
    assert await deliver(client, journal, "run", 1, [(str(path), "file")], "a" * 1025,
                         AsyncMock(return_value=True)) == "confirmed"
    assert post.await_count == 2


@pytest.mark.asyncio
@pytest.mark.parametrize("body", [b"{", b"{}"])
async def test_malformed_check_after_file_preserves_journal(tmp_path, body):
    path = tmp_path / "file"
    path.write_text("export")
    post = AsyncMock(return_value=response({"message_id": 1}))
    client = make_client(post)
    journal = Journal()
    checks = iter([httpx.Response(200, json={"status": "ready"}), httpx.Response(200, content=body)])

    async def current():
        return next(checks).json()["status"] == "ready"

    with pytest.raises(DeliveryCheckUnavailable):
        await deliver(client, journal, "run", 1, [(str(path), "file")], "a" * 1025,
                      current)
    assert journal.states["run:files:0"] == "confirmed"
    assert post.await_count == 1


@pytest.mark.asyncio
async def test_schedule_cancelled_is_not_a_check_failure(tmp_path):
    path = tmp_path / "file"
    path.write_text("export")
    client = make_client(AsyncMock())
    with pytest.raises(ScheduleCancelled):
        await deliver(client, Journal(), "run", 1, [(str(path), "file")],
                      check_current=AsyncMock(side_effect=ScheduleCancelled()))
    client._http_client.post.assert_not_awaited()


@pytest.mark.asyncio
@pytest.mark.parametrize("kind", ["document", "album", "text"])
@pytest.mark.parametrize("active", [True, False])
async def test_explicit_flood_wait_retries_only_rejected_part_after_check(tmp_path, monkeypatch, kind, active):
    import java_client
    from delivery_journal import ScheduledDeliveryJournal

    path = tmp_path / "export.txt"
    path.write_bytes(b"private synthetic export")
    target = {"document": "sendDocument", "album": "sendMediaGroup", "text": "sendMessage"}[kind]
    paths = [(str(path), "first.txt")]
    if kind == "album":
        paths.append((str(path), "second.txt"))
    text = "word " * 220 if kind == "text" else None
    db_path = tmp_path / "receipts.db"
    receipts = ScheduledDeliveryJournal(db_path)
    requests = []
    accepted = []
    current = True
    elapsed = 0

    async def post(url, **kwargs):
        method = url.rsplit("/", 1)[-1]
        for _, stream, _ in kwargs.get("files", {}).values():
            assert stream.read() == b"private synthetic export"  # retry must reopen/rewind files
        requests.append(method)
        if method == target and requests.count(method) == 1:
            return httpx.Response(429, json={"ok": False, "error_code": 429, "parameters": {"retry_after": 1}})
        accepted.append(method)
        return response(messages(2) if method == "sendMediaGroup" else {"message_id": len(requests) + 9})

    async def wait(seconds):
        nonlocal current, elapsed
        elapsed += seconds
        current = active

    async def is_current():
        return current

    monkeypatch.setattr(java_client, "time", SimpleNamespace(monotonic=lambda: elapsed))
    monkeypatch.setattr("asyncio.sleep", wait)
    client = make_client(post)
    begin = AsyncMock()
    result = await deliver(client, receipts, "run", 42, paths, text, is_current, before_send=begin)
    assert result == ("confirmed" if active else "cancelled")
    begin.assert_awaited_once()
    assert requests.count(target) == (2 if active else 1)
    assert accepted.count(target) == (1 if active else 0)
    if kind == "text":
        assert accepted.count("sendDocument") == 1
    prior = len(requests)
    assert await deliver(client, ScheduledDeliveryJournal(db_path), "run", 42, paths, text, is_current) == result
    assert len(requests) == prior


@pytest.mark.asyncio
@pytest.mark.parametrize("body", [
    {"parameters": {"retry_after": 1}},
    {"ok": True, "error_code": 429, "parameters": {"retry_after": 1}},
    {"ok": False, "error_code": 500, "parameters": {"retry_after": 1}},
    {"ok": False, "error_code": 429.0, "parameters": {"retry_after": 1}},
    {"ok": False, "error_code": 429, "result": {"message_id": 7}, "parameters": {"retry_after": 1}},
    {"ok": False, "error_code": 429, "parameters": {"retry_after": True}},
    {"ok": False, "error_code": 429, "parameters": {"retry_after": 61}},
    [],
])
async def test_unconfirmed_flood_wait_never_replays_an_ambiguous_part(tmp_path, monkeypatch, body):
    from delivery_journal import ScheduledDeliveryJournal

    path = tmp_path / "export"
    path.write_text("fake")
    journal = ScheduledDeliveryJournal(tmp_path / "receipts.db")
    post = AsyncMock(return_value=httpx.Response(429, json=body))
    monkeypatch.setattr("asyncio.sleep", AsyncMock())
    client = make_client(post)
    for _ in range(2):
        assert await deliver(client, journal, "run", 42, [(path, "file")]) == "unknown"
    assert post.await_count == 1


@pytest.mark.asyncio
@pytest.mark.parametrize("lost", [False, True])
async def test_repeated_or_ambiguous_reply_after_flood_wait(tmp_path, monkeypatch, lost):
    import java_client
    from delivery_journal import ScheduledDeliveryJournal

    path = tmp_path / "export"
    path.write_text("fake")
    journal = ScheduledDeliveryJournal(tmp_path / "receipts.db")
    refusal = httpx.Response(429, json={"ok": False, "error_code": 429, "parameters": {"retry_after": 1}})
    post = AsyncMock(side_effect=[refusal, httpx.ReadTimeout("response lost")] if lost else [refusal] * 3)
    elapsed = 0
    async def wait(seconds):
        nonlocal elapsed
        elapsed += seconds
    monkeypatch.setattr(java_client, "time", SimpleNamespace(monotonic=lambda: elapsed))
    monkeypatch.setattr("asyncio.sleep", wait)
    client = make_client(post)
    if lost:
        for _ in range(2):
            assert await deliver(client, journal, "run", 42, [(path, "export")]) == "unknown"
        assert post.await_count == 2
    else:
        with pytest.raises(DeliveryCheckUnavailable, match="repeatedly rejected"):
            await deliver(client, journal, "run", 42, [(path, "export")])
        assert post.await_count == 3
        assert await journal.claim("run:files:0") == "new"  # no false "maybe received"


@pytest.mark.asyncio
@pytest.mark.parametrize("count", [1, 2])
@pytest.mark.parametrize("active", [True, False])
async def test_scheduled_upload_flood_wait_is_measured_before_rechecking_schedule(tmp_path, monkeypatch, caplog, count, active):
    import logging
    import export_timing
    import java_client
    from delivery_journal import ScheduledDeliveryJournal

    path = tmp_path / "export.txt"
    path.write_text("synthetic")
    journal = ScheduledDeliveryJournal(tmp_path / "receipts.db")
    elapsed = 0
    requests = []
    checks = []

    async def pause(seconds):
        nonlocal elapsed
        elapsed += seconds

    async def current():
        checks.append(elapsed)
        return active or elapsed == 0

    async def post(url, **kwargs):
        requests.append(elapsed)
        if len(requests) == 1:
            return httpx.Response(429, json={"ok": False, "error_code": 429, "parameters": {"retry_after": 1}})
        return response(messages(count) if count > 1 else {"message_id": 1})

    monkeypatch.setattr(java_client, "time", SimpleNamespace(monotonic=lambda: elapsed))
    monkeypatch.setattr(export_timing, "monotonic_ns", lambda: int(elapsed * 1_000_000_000))
    monkeypatch.setattr("asyncio.sleep", pause)
    caplog.set_level(logging.INFO)
    begin = AsyncMock()
    with export_timing.measure_export(SimpleNamespace(task_id="run")):
        result = await deliver(make_client(post), journal, "run", 42, [(path, "file")] * count,
                               check_current=current, before_send=begin)
    assert result == ("confirmed" if active else "cancelled")
    assert requests == ([0, 1] if active else [0])
    assert checks == [0, 1]
    begin.assert_awaited_once()
    assert "upload_wait_ms=1000 " in caplog.text
    assert "upload_429_count=1 " in caplog.text


@pytest.mark.asyncio
@pytest.mark.parametrize("count", [1, 2])
@pytest.mark.parametrize("cancel", [True, False])
async def test_interrupted_readmission_releases_unsent_upload(tmp_path, count, cancel):
    post = AsyncMock(return_value=httpx.Response(429, json={
        "ok": False, "error_code": 429, "parameters": {"retry_after": 1},
    }))
    client = make_client(post)
    journal = ScheduledDeliveryJournal(tmp_path / "parts.db")
    doc = tmp_path / "export.txt"
    doc.write_text("export")
    waiting = asyncio.Event()

    async def current():
        # A concurrent upload is throttled while this batch checks its schedule.
        await client._post("https://api.telegram.org/bottest/sendDocument", data={"chat_id": 11})
        return True

    async def wait():
        if client._uploads_after and cancel:
            waiting.set()
            await asyncio.Future()

    client._wait_upload_pause = wait
    if not cancel:
        client.bot_rate_redis = SimpleNamespace(eval=AsyncMock(side_effect=[0, 0, TimeoutError()]))
    task = asyncio.create_task(deliver(client, journal, "job", 42, [(doc, "f.txt")] * count, check_current=current))
    if cancel:
        await asyncio.wait_for(waiting.wait(), 2)
        task.cancel()
    with pytest.raises(asyncio.CancelledError if cancel else DeliveryCheckUnavailable):
        await task
    assert [call.kwargs["data"]["chat_id"] for call in post.await_args_list] == [11]
    assert await journal.claim("job:files:0") == "new"


@pytest.mark.asyncio
async def test_cancellation_during_unsent_release_does_not_release_twice(tmp_path):
    client = make_client(AsyncMock())
    path = tmp_path / "export.txt"
    path.write_text("export")
    journal = ScheduledDeliveryJournal(tmp_path / "parts.db")
    release = journal.release_unsent

    async def current():
        if client._uploads_after:
            return False
        client._uploads_after = 1  # expired pause, admission must still repeat
        return True

    async def interrupted_release(key):
        await release(key)
        if journal.release_unsent.await_count == 1:
            task.cancel()

    journal.release_unsent = AsyncMock(side_effect=interrupted_release)
    task = asyncio.create_task(deliver(client, journal, "job", 42, [(path, path.name)], check_current=current))
    with pytest.raises(asyncio.CancelledError):
        await task
    client._http_client.post.assert_not_awaited()
    journal.release_unsent.assert_awaited_once_with("job:files:0")


@pytest.mark.asyncio
@pytest.mark.parametrize("existing", [False, True])
async def test_cancel_during_text_claim_releases_only_own_unsent_part(tmp_path, existing):
    path = tmp_path / "export.txt"
    path.write_text("export")
    journal = ScheduledDeliveryJournal(tmp_path / "parts.db")
    key = "job:text:0"
    if existing:
        assert await journal.claim(key) == "new"
    claim = journal.claim
    committed = asyncio.Event()
    resume = asyncio.Event()

    async def delayed_claim(part):
        result = await claim(part)
        if part == key:
            committed.set()
            await resume.wait()
        return result

    journal.claim = delayed_claim
    post = AsyncMock(return_value=response({"message_id": 123}))
    task = asyncio.create_task(deliver(make_client(post), journal, "job", 42, [(path, path.name)], "x" * 1025))
    await asyncio.wait_for(committed.wait(), 3)
    task.cancel()
    resume.set()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert post.await_count == 1
    assert journal.message_ids("job:files:0") == [123]
    assert await claim(key) == ("unknown" if existing else "new")
