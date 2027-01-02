"""Telegram delivery primitive for scheduled exports.

The caller supplies a durable journal with async claim(key) and confirm(key, ids).
claim atomically records an in-flight attempt and returns 'new', 'confirmed',
or 'unknown'. An interrupted attempt must subsequently return 'unknown'.
Only one sender may own a run. Keys must identify the run version and part.
"""

import asyncio
import json
import logging
from contextlib import ExitStack

import httpx

from delivery_journal import complete_checkpoint


class DeliveryCheckUnavailable(RuntimeError):
    """The schedule could not be checked; delivery may already have started."""


class ScheduleCancelled(Exception):
    """The owner paused, removed or superseded the scheduled run."""


def _sqlite_busy(response):
    if response.status_code != 503:
        return False
    try:
        body = response.json()
    except ValueError:
        return False
    return isinstance(body, dict) and body.get("code") == "SQLITE_BUSY" and body.get("retryable") is True


async def prepare_scheduled(post, root, headers, request):
    """Only replay an explicitly rolled-back preparation. Never resend a Telegram request."""
    response = await post(root + "/prepare", headers=headers, json=request, timeout=30)
    if not _sqlite_busy(response):
        return response
    try:
        async with asyncio.timeout(20):
            for delay in (1, 2):
                await asyncio.sleep(delay)
                response = await post(root + "/prepare", headers=headers, json=request, timeout=15)
                if not _sqlite_busy(response):
                    return response
            identity = {key: request[key] for key in ("owner", "subscriptionId", "taskId")}
            logging.getLogger(__name__).warning("Requesting file-only recovery for %s", request["taskId"])
            return await post(root + "/file-only", headers=headers, json=identity, timeout=10)
    except TimeoutError as exc:
        raise DeliveryCheckUnavailable("Scheduled recap recovery timed out") from exc


async def check_current_run(check_current):
    if check_current is None:
        return True
    try:
        return await check_current()
    except (OSError, httpx.HTTPError, ValueError, KeyError, TypeError) as exc:
        raise DeliveryCheckUnavailable("Scheduled delivery check unavailable") from exc


def groups(count):
    """Partition files into groups of 2..10, avoiding a singleton tail."""
    while count:
        size = min(count, 10)
        if count - size == 1:
            size -= 1
        yield size
        count -= size


def chunks(text, limit=4096):
    """Split plain text into Unicode characters without losing content."""
    for start in range(0, len(text), limit):
        yield text[start:start + limit]


def short_retry_after(response, *, require_rejection=True):
    if getattr(response, 'status_code', None) != 429:
        return None
    try:
        body = response.json()
        if require_rejection and (not isinstance(body, dict) or body.get('ok') is not False
                or type(body.get('error_code')) is not int or body['error_code'] != 429 or 'result' in body):
            return None
        seconds = body['parameters']['retry_after']
    except (ValueError, KeyError, TypeError):
        return None
    return seconds if type(seconds) is int and 1 <= seconds <= 60 else None


def confirmed_ids(response, count):
    if response.status_code != 200:
        return None
    try:
        body = response.json()
    except (ValueError, TypeError):
        return None
    return confirmed_message_ids(response.status_code, body, count)


def confirmed_message_ids(status, body, count):
    if status != 200:
        return None
    result = body.get('result') if isinstance(body, dict) and body.get('ok') is True else None
    if count == 1:
        result = [result]
    if not isinstance(result, list) or len(result) != count:
        return None
    ids = [item.get('message_id') if isinstance(item, dict) else None for item in result]
    return ids if all(type(i) is int and i > 0 for i in ids) and len(set(ids)) == count else None


def delivery_options(result):
    return dict(failed=result["status"] == "failed", separate_text=result["status"] == "file_only",
                retry_data=result.get("retryData"), retry_label=result.get("retryLabel"),
                another_data=result.get("anotherData"), another_label=result.get("anotherLabel"))


def _button(data, label):
    if not data or not label:
        return {}
    keyboard = [[{'text': label, 'callback_data': data}]]
    return {'reply_markup': json.dumps({'inline_keyboard': keyboard}, ensure_ascii=False)}


async def deliver(client, journal, run_key, chat_id, files, text=None, check_current=None, *,
                  before_send=None, failed=False, retry_data=None, retry_label=None, another_data=None, another_label=None,
                  separate_text=False):
    """Deliver (path, filename) pairs and optional plain text; return status.

    'unknown' requires reconciliation, never blind retry. Exceptions in the
    journal propagate, leaving its in-flight marker intact. The journal must be
    durable and shared across restarts; it must not reclaim unknown attempts.
    """
    if not files:
        raise ValueError('at least one file required')
    markup = _button(retry_data, retry_label or 'Повторить') if failed else {}
    another_markup = {} if failed else _button(another_data, another_label)
    # Telegram albums cannot carry an inline keyboard.
    separate = len(files) > 1 and (failed or another_markup or separate_text)
    caption = text if text and len(text) <= 1024 and not separate else None
    batches = [1] if len(files) == 1 else list(groups(len(files)))
    began_delivery = False

    async def submit_part(request, *, upload=False):
        nonlocal state
        for attempt in range(3):
            response = await request()
            delay = short_retry_after(response)
            if not delay or state != 'new':
                return response
            # The Bot API explicitly refused this part; it did not reach the chat.
            # No other owner can acquire the claim until this atomic release.
            await journal.release_unsent(key)
            state = None
            if attempt == 2:
                raise DeliveryCheckUnavailable("Scheduled part repeatedly rejected by rate limit")
            # Uploads are paced by _post on the next attempt. This keeps the
            # shared pause and upload_wait measurement in one place.
            if not upload:
                await asyncio.sleep(delay)

    async def release_claim():
        nonlocal state
        if state == 'new':
            # Cancellation may re-enter this cleanup after the delete commits.
            state = None
            await complete_checkpoint(journal.release_unsent(key))

    async def claim_part():
        async def record():
            nonlocal state
            state = await journal.claim(key)

        # A cancelled await cannot stop the SQLite thread. Learn who owns
        # the claim before releasing a part that never reached HTTP.
        try:
            await complete_checkpoint(record())
        except asyncio.CancelledError:
            await release_claim()
            raise

    offset = 0
    for index, size in enumerate(batches):
        key = f'{run_key}:files:{index}'
        state = None

        async def before_upload():
            nonlocal state, began_delivery
            if not await check_current_run(check_current):
                await release_claim()
                state = 'cancelled'
                return False
            if state is None:
                if index == 0 and not began_delivery and before_send is not None:
                    await before_send()
                    began_delivery = True
                await claim_part()
            return state == 'new'

        async def post_files():
            with ExitStack() as stack:
                selected = files[offset:offset + size]
                uploads = [(name, stack.enter_context(open(path, 'rb'))) for path, name in selected]
                if size == 1:
                    data = {'chat_id': chat_id}
                    if index == 0 and caption:
                        data['caption'] = caption
                        data.update(markup if failed else another_markup)
                    return await client._post(
                        f'https://api.telegram.org/bot{client.bot_token}/sendDocument',
                        data=data, files={'document': (uploads[0][0], uploads[0][1], 'text/plain')},
                        timeout=client._tg_timeout, _before_upload=before_upload, _abort_upload=release_claim)
                else:
                    media = [{'type': 'document', 'media': f'attach://file{i}'} for i in range(size)]
                    if index == 0 and caption:
                        media[0]['caption'] = caption
                    return await client._post(
                        f'https://api.telegram.org/bot{client.bot_token}/sendMediaGroup',
                        data={'chat_id': chat_id, 'media': json.dumps(media, ensure_ascii=False)},
                        files={f'file{i}': (name, stream, 'text/plain') for i, (name, stream) in enumerate(uploads)},
                        timeout=client._tg_timeout, _before_upload=before_upload, _abort_upload=release_claim)
        try:
            response = await submit_part(post_files, upload=True)
        except (ScheduleCancelled, DeliveryCheckUnavailable):
            raise
        except Exception as exc:
            if state is None:
                if isinstance(exc, httpx.PoolTimeout):
                    raise DeliveryCheckUnavailable("Upload admission timed out") from exc
                raise
            return 'unknown'
        if state in ('cancelled', 'unknown'):
            return state
        if state == 'new':
            ids = confirmed_ids(response, size)
            if ids is None:
                return 'unknown'
            await journal.confirm(key, ids)
        elif state != 'confirmed':
            raise ValueError('invalid journal state')
        offset += size
    if text and caption is None:
        text_parts = list(chunks(text))
        for index, part in enumerate(text_parts):
            key = f'{run_key}:text:{index}'
            state = None

            async def skip_text():
                # A rate-limit slot can arrive after the owner has stopped the
                # schedule. Do not claim an unsent chunk while waiting for it.
                nonlocal state
                if not await check_current_run(check_current):
                    state = 'cancelled'
                else:
                    await claim_part()
                return state != 'new'

            try:
                response = await submit_part(lambda: client._post(
                    f'https://api.telegram.org/bot{client.bot_token}/sendMessage',
                    data={'chat_id': chat_id, 'text': part, **(markup if failed and index == 0 else another_markup if not failed and index == len(text_parts) - 1 else {})},
                    timeout=client._tg_timeout, _abort_if=skip_text))
            except (ScheduleCancelled, DeliveryCheckUnavailable):
                raise
            except Exception as exc:
                if state is None:
                    if isinstance(exc, httpx.PoolTimeout):
                        raise DeliveryCheckUnavailable("Text admission timed out") from exc
                    raise
                return 'unknown'
            if state in ('cancelled', 'unknown'):
                return state
            if state == 'new':
                ids = confirmed_ids(response, 1)
                if ids is None:
                    return 'unknown'
                await journal.confirm(key, ids)
            elif state != 'confirmed':
                raise ValueError('invalid journal state')
    return 'confirmed'
