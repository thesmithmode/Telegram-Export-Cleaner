"""Telegram delivery primitive for scheduled exports.

The caller supplies a durable journal with async claim(key) and confirm(key, ids).
claim atomically records an in-flight attempt and returns 'new', 'confirmed',
or 'unknown'. An interrupted attempt must subsequently return 'unknown'.
Only one sender may own a run. Keys must identify the run version and part.
"""

import json
from contextlib import ExitStack


def groups(count):
    """Partition files into groups of 2..10, avoiding a singleton tail."""
    while count:
        size = min(count, 10)
        if count - size == 1:
            size -= 1
        yield size
        count -= size


def chunks(text, limit=4096):
    """Split plain text without splitting Unicode characters or losing content."""
    chunk = []
    units = 0
    for char in text:
        size = len(char.encode('utf-16-le')) // 2
        if units + size > limit:
            yield ''.join(chunk)
            chunk, units = [], 0
        chunk.append(char)
        units += size
    if chunk:
        yield ''.join(chunk)


def confirmed_ids(response, count):
    if response.status_code != 200:
        return None
    try:
        body = response.json()
        result = body.get('result') if isinstance(body, dict) and body.get('ok') is True else None
        if count == 1:
            result = [result]
        if not isinstance(result, list) or len(result) != count:
            return None
        ids = [item.get('message_id') if isinstance(item, dict) else None for item in result]
        return ids if all(type(i) is int and i > 0 for i in ids) and len(set(ids)) == count else None
    except (ValueError, TypeError):
        return None


async def deliver(client, journal, run_key, chat_id, files, text=None):
    """Deliver (path, filename) pairs and optional plain text; return status.

    'unknown' requires reconciliation, never blind retry. Exceptions in the
    journal propagate, leaving its in-flight marker intact. The journal must be
    durable and shared across restarts; it must not reclaim unknown attempts.
    """
    if not files:
        raise ValueError('at least one file required')
    caption = text if text and len(text.encode('utf-16-le')) // 2 <= 1024 else None
    batches = [1] if len(files) == 1 else list(groups(len(files)))
    offset = 0
    for index, size in enumerate(batches):
        key = f'{run_key}:files:{index}'
        state = await journal.claim(key)
        if state == 'unknown':
            return 'unknown'
        if state == 'new':
            try:
                with ExitStack() as stack:
                    selected = files[offset:offset + size]
                    uploads = [(name, stack.enter_context(open(path, 'rb'))) for path, name in selected]
                    if size == 1:
                        data = {'chat_id': chat_id}
                        if index == 0 and caption:
                            data['caption'] = caption
                        response = await client._post(
                            f'https://api.telegram.org/bot{client.bot_token}/sendDocument',
                            data=data, files={'document': (uploads[0][0], uploads[0][1], 'text/plain')},
                            timeout=client._tg_timeout)
                    else:
                        media = [{'type': 'document', 'media': f'attach://file{i}'} for i in range(size)]
                        if index == 0 and caption:
                            media[0]['caption'] = caption
                        response = await client._post(
                            f'https://api.telegram.org/bot{client.bot_token}/sendMediaGroup',
                            data={'chat_id': chat_id, 'media': json.dumps(media, ensure_ascii=False)},
                            files={f'file{i}': (name, stream, 'text/plain') for i, (name, stream) in enumerate(uploads)},
                            timeout=client._tg_timeout)
                ids = confirmed_ids(response, size)
            except Exception:
                return 'unknown'
            if ids is None:
                return 'unknown'
            await journal.confirm(key, ids)
        elif state != 'confirmed':
            raise ValueError('invalid journal state')
        offset += size
    if text and caption is None:
        for index, part in enumerate(chunks(text)):
            key = f'{run_key}:text:{index}'
            state = await journal.claim(key)
            if state == 'unknown':
                return 'unknown'
            if state == 'new':
                try:
                    response = await client._post(
                        f'https://api.telegram.org/bot{client.bot_token}/sendMessage',
                        data={'chat_id': chat_id, 'text': part}, timeout=client._tg_timeout)
                    ids = confirmed_ids(response, 1)
                except Exception:
                    return 'unknown'
                if ids is None:
                    return 'unknown'
                await journal.confirm(key, ids)
            elif state != 'confirmed':
                raise ValueError('invalid journal state')
    return 'confirmed'
