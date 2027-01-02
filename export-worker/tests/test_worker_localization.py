"""CI contract for all worker replies and for language kept across Redis."""
import re
from pathlib import Path
from string import Formatter
from urllib.parse import parse_qs

import httpx

import pytest

from java_client import JavaBotClient
from models import ExportRequest, SendResponsePayload


@pytest.mark.asyncio
async def test_worker_progress_and_error_use_the_jobs_language(tmp_path):
    client = JavaBotClient()
    client.bot_token = "test"
    messages = []

    async def record(request):
        form = parse_qs((await request.aread()).decode())
        messages.append((request.method, request.url.path, form["chat_id"], form["text"]))

    await client._http_client.aclose()
    client._http_client = httpx.AsyncClient(
        transport=httpx.AsyncHTTPTransport(uds=str(tmp_path / "absent.sock")),
        event_hooks={"request": [record]},
    )
    job = ExportRequest(task_id="test", user_id=42, chat_id="@publicchat", language="de")
    payload = SendResponsePayload(
        task_id=job.task_id, status="failed", messages=[], user_chat_id=42,
        error="internal detail must not be sent", error_code="TIMEOUT", language=job.language,
    )
    try:
        assert await client.send_progress_update(42, "test", 0, counting=True, language=job.language) is None
        [(method, path, ids, [progress])] = messages
        assert (method, path, ids) == ("POST", "/bottest/sendMessage", ["42"])
        assert "Nachrichten werden gezählt" in progress
        assert not await client.send_response(payload)
        [_, (method, path, ids, [notice])] = messages
        assert (method, path, ids) == ("POST", "/bottest/sendMessage", ["42"])
        assert "Zeitüberschreitung" in notice
        assert "internal detail must not be sent" not in notice
    finally:
        await client.aclose()


def test_worker_catalog_covers_every_bot_language_and_template():
    from worker_i18n import CATALOG

    bot_languages = Path(__file__).resolve().parents[2] / "src/main/java/com/tcleaner/core/BotLanguage.java"
    language_codes = set(re.findall(r'^    [A-Z_]+\("([^"]+)",', bot_languages.read_text(), re.M))
    assert language_codes
    assert set(CATALOG) == language_codes
    english = CATALOG["en"]
    assert english
    for language, entries in CATALOG.items():
        assert set(entries) == set(english), language
        for key, text in entries.items():
            assert text.strip(), (language, key)
            fields = lambda value: {field for _, field, _, _ in Formatter().parse(value) if field}
            assert fields(text) == fields(english[key]), (language, key)
