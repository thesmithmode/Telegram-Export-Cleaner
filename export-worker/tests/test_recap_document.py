"""The first Telegram document must carry the recap button."""
import json
import httpx
import pytest
import java_client
from models import ExportRequest


@pytest.mark.parametrize("size", [12, 1048575, 1048576])
async def test_first_document_has_recap_or_size_notice(tmp_path, monkeypatch, size):
    path = tmp_path / "export.txt"
    path.write_bytes(b"x" * size)
    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "true")
    calls = []

    async def transport(request):
        route = request.url.path.rsplit("/", 1)[-1]
        calls.append(route)
        body = await request.aread()
        if route == "offers":
            assert json.loads(body)["messageId"] == 0
            return httpx.Response(200, json={"id": "fixture", "callback": "ai:offer:fixture", "label": "Recap"})
        if route == "sendDocument":
            if size < 1048576:
                assert b"reply_markup" in body and b"ai:offer:fixture" in body
            else:
                assert b"reply_markup" not in body
                assert b"1" in body
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 321}})
        if route == "bind":
            return httpx.Response(200, json={"ok": True})
        raise AssertionError(route)

    payload = ExportRequest(source="bot", subscription_id=None, user_id=42,
                            user_chat_id=42, chat_id=42, task_id="synthetic", language="ru")
    client = java_client.JavaBotClient()
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        assert await client._deliver_export(payload, str(path), "export.txt")
    assert calls == (["offers", "sendDocument", "bind"] if size < 1048576 else ["sendDocument"])
