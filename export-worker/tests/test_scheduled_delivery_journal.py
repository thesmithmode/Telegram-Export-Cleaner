import asyncio
import sqlite3

import pytest

from delivery_journal import ScheduledDeliveryJournal


@pytest.mark.asyncio
async def test_claim_survives_restart_and_confirmation(tmp_path):
    path = tmp_path / 'journal.db'
    journal = ScheduledDeliveryJournal(path)
    assert await journal.claim('run:files:0') == 'new'
    restarted = ScheduledDeliveryJournal(path)
    assert await restarted.claim('run:files:0') == 'unknown'
    await restarted.confirm('run:files:0', [21, 22])
    await restarted.discard_unsubmitted('run:files:0')
    assert await journal.claim('run:files:0') == 'confirmed'
    assert journal.message_ids('run:files:0') == [21, 22]
    await journal.confirm('run:files:0', [21, 22])
    with pytest.raises(RuntimeError):
        await journal.confirm('run:files:0', [22, 21])


@pytest.mark.asyncio
async def test_concurrent_claim_has_one_sender(tmp_path):
    path = tmp_path / 'journal.db'
    journals = [ScheduledDeliveryJournal(path) for _ in range(8)]
    states = await asyncio.gather(*(j.claim('run:text:0') for j in journals))
    assert states.count('new') == 1
    assert states.count('unknown') == 7


@pytest.mark.asyncio
async def test_invalid_confirmation_and_key_are_rejected(tmp_path):
    journal = ScheduledDeliveryJournal(tmp_path / 'journal.db')
    with pytest.raises(ValueError):
        await journal.claim('private text')
    with pytest.raises(RuntimeError):
        await journal.confirm('run:files:0', [1])
    assert await journal.claim('run:files:0') == 'new'
    for ids in ([], [1, 1], [True], [0], list(range(1, 12))):
        with pytest.raises(ValueError):
            await journal.confirm('run:files:0', ids)
    assert await journal.claim('run:files:0') == 'unknown'


@pytest.mark.asyncio
async def test_storage_failure_is_not_treated_as_confirmation(tmp_path):
    path = tmp_path / 'journal.db'
    journal = ScheduledDeliveryJournal(path)
    assert await journal.claim('run:files:0') == 'new'
    with sqlite3.connect(path) as db:
        db.execute('DROP TABLE scheduled_delivery_parts')
    with pytest.raises(sqlite3.Error):
        await journal.confirm('run:files:0', [1])


@pytest.mark.asyncio
async def test_delivery_resume_uses_persistent_journal(tmp_path):
    from types import SimpleNamespace
    from unittest.mock import AsyncMock
    from scheduled_delivery import deliver

    path = tmp_path / 'journal.db'
    export = tmp_path / 'export.txt'
    export.write_text('synthetic')
    response = SimpleNamespace(status_code=200, json=lambda: {'ok': True, 'result': {'message_id': 9}})
    post = AsyncMock(return_value=response)
    from unittest.mock import patch
    from java_client import JavaBotClient
    with patch("java_client.httpx.AsyncClient"):
        client = JavaBotClient()
    client._http_client.post = post
    assert await deliver(client, ScheduledDeliveryJournal(path), 'run', 1, [(str(export), 'file')], 'a' * 1025) == 'confirmed'
    assert await deliver(client, ScheduledDeliveryJournal(path), 'run', 1, [(str(export), 'file')], 'a' * 1025) == 'confirmed'
    assert post.await_count == 2
