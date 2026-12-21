import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
import httpx

from scheduled_delivery import DeliveryCheckUnavailable, chunks, confirmed_ids, deliver, groups
from java_client import ScheduleCancelled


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
    client = SimpleNamespace(_post=post, bot_token='test', _tg_timeout=1)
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
    client = SimpleNamespace(_post=post, bot_token='test', _tg_timeout=1)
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
    client = SimpleNamespace(_post=post, bot_token='test', _tg_timeout=1)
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
    client = SimpleNamespace(_post=AsyncMock(side_effect=post), bot_token="test", _tg_timeout=10)
    journal = Journal()
    for _ in range(2):
        assert await deliver(client, journal, "incident", 42, [(path, "x")] * count, "failure",
                             failed=True, retry_data=retry) == "confirmed"
    calls = client._post.await_args_list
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
    client = SimpleNamespace(_post=post, bot_token='test', _tg_timeout=1)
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
    client = SimpleNamespace(_post=post, bot_token='test', _tg_timeout=1)
    journal = Journal()
    for _ in range(2):
        assert await deliver(client, journal, 'run', 1, [(path, 'x')], 'a' * 1025) == 'unknown'
    assert journal.ids == {'run:files:0': [9]}
    assert journal.states['run:text:0'] == 'unknown'
    assert post.await_count == 2


@pytest.mark.asyncio
async def test_rejects_empty_or_invalid_parts_without_resending(tmp_path):
    post = AsyncMock(return_value=response(None))
    client = SimpleNamespace(_post=post, bot_token='test', _tg_timeout=1)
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
async def test_check_failure_after_file_preserves_partial_delivery(tmp_path):
    path = tmp_path / "file"
    path.write_text("export")
    post = AsyncMock(return_value=response({"message_id": 1}))
    client = SimpleNamespace(_post=post, bot_token="test", _tg_timeout=1)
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
    client = SimpleNamespace(_post=post, bot_token="test", _tg_timeout=1)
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
    client = SimpleNamespace(_post=AsyncMock(), bot_token="test", _tg_timeout=1)
    with pytest.raises(ScheduleCancelled):
        await deliver(client, Journal(), "run", 1, [(str(path), "file")],
                      check_current=AsyncMock(side_effect=ScheduleCancelled()))
    client._post.assert_not_awaited()
