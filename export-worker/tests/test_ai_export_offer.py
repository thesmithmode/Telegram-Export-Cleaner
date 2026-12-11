"""AI offers are a best-effort, owner-bound step after normal delivery."""
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest

import java_client

EXPORT_ID = "2ee4c8dd-1a73-49fa-9b06-5a9847801acf"
TEXT = ("20261208 synthetic message\n" * 10).encode()


@pytest.mark.parametrize(
    ("case", "expected"),
    [
        ("single", ["document", "metadata", "offer"]),
        ("multiple", ["document", "document", "document", "metadata", "offer"]),
        ("network_error", ["document", "metadata"]),
        ("metadata_unavailable", ["document", "metadata"]),
        ("too_large", ["document", "metadata"]),
        ("no_profile", ["document", "metadata"]),
        ("button_failed", ["document", "metadata", "offer"]),
        ("button_bad_request", ["document", "metadata", "offer"]),
        ("button_throttled", ["document", "metadata", "offer"]),
        ("button_rejected", ["document", "metadata", "offer"]),
        ("disabled", ["document"]),
        ("subscription", ["document"]),
        ("api", ["document"]),
        ("not_owner", ["document"]),
        ("delivery_failed", ["document"]),
        ("malformed_telegram", ["document"]),
    ],
)
async def test_analysis_offer_after_delivery(tmp_path, monkeypatch, caplog, case, expected):
    file = tmp_path / "synthetic.txt"
    data = TEXT if case != "too_large" else b"x" * (2 * 1024 * 1024 + 1)
    file.write_bytes(data)
    if case == "multiple":
        monkeypatch.setattr(java_client, "TELEGRAM_MAX_FILE_SIZE_BYTES", 100)
    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "false" if case == "disabled" else "true")
    monkeypatch.setattr(java_client.settings, "JAVA_API_KEY", "synthetic_internal_key")
    payload = SimpleNamespace(
        source="api" if case == "api" else "bot",
        subscription_id=100 if case == "subscription" else None,
        user_id=51 if case == "not_owner" else 42,
        user_chat_id=42,
        task_id="synthetic-task",
    )
    calls = []

    async def transport(request):
        if request.url.path.endswith("/sendDocument"):
            calls.append("document")
            assert b"synthetic.txt" in await request.aread()
            if case == "delivery_failed":
                return httpx.Response(500)
            if case == "malformed_telegram":
                return httpx.Response(200, json={})
            return httpx.Response(200, json={"ok": True, "result": {"message_id": len(calls)}})
        if request.url.path.endswith("/api/internal/ai/offers"):
            calls.append("metadata")
            assert json.loads(await request.aread()) == {
                "owner": 42, "messageId": calls.count("document"), "bytes": len(data)
            }
            assert request.headers["X-API-Key"] == "synthetic_internal_key"
            if case == "network_error":
                raise OSError("the logs must not contain synthetic message or synthetic_internal_key")
            if case == "metadata_unavailable":
                return httpx.Response(503)
            if case in {"too_large", "no_profile"}:
                return httpx.Response(404)
            return httpx.Response(200, json={
                "callback": f"ai:offer:{EXPORT_ID}",
                "label": "Run AI analysis",
            })
        assert request.url.path.endswith("/editMessageReplyMarkup")
        expected_action = f"ai:offer:{EXPORT_ID}"
        calls.append("offer")
        sent = json.loads(await request.aread())
        assert sent["chat_id"] == 42
        assert sent["message_id"] == calls.count("document")
        assert sent["reply_markup"]["inline_keyboard"][0][0]["callback_data"] == expected_action
        status = {"button_failed": 500, "button_bad_request": 400, "button_throttled": 429}.get(case, 200)
        return httpx.Response(status, json={
            "ok": not case.startswith("button_"),
            "description": "private Telegram response fixture",
        })

    client = java_client.JavaBotClient()
    await client._http_client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        delivered = await client._deliver_export(payload, str(file), "synthetic.txt")
        assert delivered is (case not in {"delivery_failed", "malformed_telegram"})
    assert calls == expected
    if case.startswith("button_"):
        assert "Optional AI analysis offer was not attached" in caplog.text
    assert "private Telegram response fixture" not in caplog.text
    assert client.bot_token not in caplog.text
    assert "synthetic_internal_key" not in caplog.text
    assert "synthetic message" not in caplog.text


async def test_empty_file_is_not_registered(tmp_path):
    file = tmp_path / "empty.txt"
    file.touch()
    client = java_client.JavaBotClient()
    try:
        post = AsyncMock()
        client._http_client.post = post
        await client._offer_analysis(42, 1, str(file))
        post.assert_not_awaited()
    finally:
        await client.aclose()


async def test_synthetic_messages_reach_delivered_document_but_not_offer_metadata(monkeypatch, tmp_path, caplog):
    from models import ExportedMessage, SendResponsePayload

    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "true")
    monkeypatch.setattr(java_client.settings, "JAVA_API_KEY", "synthetic_internal_key")
    monkeypatch.setattr(java_client.settings, "EXPORT_TEMP_DIR", str(tmp_path))
    message = ExportedMessage(id=1, date="2026-12-08T10:00:00", text="synthetic message")
    payload = SendResponsePayload(
        task_id="synthetic-export", status="completed", source="bot", messages=[message],
        actual_count=1, user_chat_id=42, user_id=42, chat_username="synthetic_chat",
    )
    paths = []

    async def transport(request):
        route = request.url.path.rsplit("/", 1)[-1]
        paths.append(route)
        body = await request.aread()
        if route == "convert":
            assert b"synthetic message" in body
            return httpx.Response(200, content=TEXT + b"\n##OK##")
        if route == "sendDocument":
            assert TEXT in body
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 321}})
        if route == "offers":
            assert json.loads(body) == {"owner": 42, "messageId": 321, "bytes": len(TEXT)}
            return httpx.Response(200, json={"callback": f"ai:offer:{EXPORT_ID}", "label": "Run AI analysis"})
        offer = json.loads(body)
        assert offer["message_id"] == 321
        assert offer["reply_markup"]["inline_keyboard"][0][0]["callback_data"] == f"ai:offer:{EXPORT_ID}"
        return httpx.Response(200, json={"ok": True})

    client = java_client.JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        assert await client.send_response(payload)
    assert paths == ["convert", "sendDocument", "offers", "editMessageReplyMarkup"]
    assert not list(tmp_path.iterdir())
    assert "synthetic message" not in caplog.text


@pytest.mark.parametrize("status", [200, 400, 503])
async def test_failed_conversion_keeps_response_text_out_of_logs(status, caplog, tmp_path):
    source = tmp_path / "synthetic.json"
    source.write_text("{}", encoding="utf-8")
    sensitive = "synthetic-private-export-data-not-for-logs"
    client = java_client.JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(
        transport=httpx.MockTransport(lambda request: httpx.Response(status, content=sensitive)),
    ) as http:
        client._http_client = http
        assert await client._upload_file_to_java(str(source)) is None
    assert sensitive not in caplog.text


async def test_follow_on_offer_carries_source_and_question_reference(tmp_path):
    from models import ExportRequest, SendResponsePayload

    file = tmp_path / "synthetic.txt"
    file.write_bytes(TEXT)
    # This is the row written by ExportJobProducer for the shortened export
    # fixture exercised by BotAiFlowTest.
    queued = ExportRequest.model_validate_json(json.dumps({
        "task_id": "export_abcdef0123456789", "source": "bot", "user_id": 42,
        "user_chat_id": 42, "chat_id": "@fixture_channel", "topic_id": 7,
        "from_date": "2026-01-24T00:00:00", "to_date": "2026-01-31T00:00:00",
        "period_preset": "7d", "limit": 0, "offset_id": 0, "keywords": "include",
        "exclude_keywords": "exclude", "preserve_links": True, "recovery_id": EXPORT_ID,
    }))
    payload = SendResponsePayload(**queued.model_dump(), status="completed", messages=[])
    client = java_client.JavaBotClient()
    try:
        post = AsyncMock(return_value=httpx.Response(404))
        client._http_client.post = post
        await client._offer_analysis(42, 17, str(file), payload)
        sent = post.await_args.kwargs["json"]
        assert sent["taskId"] == payload.task_id
        assert sent["chatId"] == "@fixture_channel"
        assert sent["messageId"] == 17
        assert sent["topicId"] == 7
        assert sent["periodPreset"] == "7d"
        assert sent["fromDate"] == payload.from_date
        assert sent["toDate"] == payload.to_date
        assert sent["keywords"] == "include"
        assert sent["excludeKeywords"] == "exclude"
        assert sent["preserveLinks"] is True
        assert sent["recoveryId"] == EXPORT_ID
        assert "messages" not in sent
    finally:
        await client.aclose()
