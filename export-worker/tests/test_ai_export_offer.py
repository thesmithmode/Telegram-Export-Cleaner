"""Optional owner-bound recap buttons travel with the original document."""
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest

import java_client

EXPORT_ID = "2ee4c8dd-1a73-49fa-9b06-5a9847801acf"
TEXT = ("20261208 synthetic message\n" * 10).encode()


@pytest.mark.parametrize("case", [
    "network_error", "metadata_unavailable", "disabled", "subscription", "api",
    "not_owner", "delivery_failed", "malformed_telegram", "bind_failed",
])
async def test_optional_offer_never_prevents_delivery(tmp_path, monkeypatch, caplog, case):
    monkeypatch.setattr(java_client.settings, "CACHE_DB_PATH", str(tmp_path / "cache.db"))
    file = tmp_path / "synthetic.txt"
    file.write_bytes(TEXT)
    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "false" if case == "disabled" else "true")
    payload = SimpleNamespace(source="api" if case == "api" else "subscription" if case == "subscription" else "bot",
        subscription_id=100 if case == "subscription" else None,
        user_id=51 if case == "not_owner" else 42, user_chat_id=42, task_id="synthetic-task")
    calls = []
    bindings = []

    async def transport(request):
        route = request.url.path.rsplit("/", 1)[-1]
        calls.append(route)
        body = await request.aread()
        if route == "prepare":
            assert json.loads(body)["text"] == TEXT.decode()
            return httpx.Response(200, json={"status": "pending"})
        if route == "synthetic-task":
            return httpx.Response(200, json={"status": "ready", "text": "recap", "deliveryId": "receipt"})
        if route == "ack":
            assert json.loads(body) == {"owner": 42, "deliveryId": "receipt"}
            return httpx.Response(200)
        if route == "offers":
            if case == "network_error":
                raise OSError("private synthetic message")
            if case == "metadata_unavailable":
                return httpx.Response(503)
            return httpx.Response(200, json={"id": EXPORT_ID, "callback": "ai:offer:" + EXPORT_ID, "label": "Recap"})
        if route == "sendDocument":
            if case == "delivery_failed":
                return httpx.Response(500)
            if case == "malformed_telegram":
                return httpx.Response(200, json={})
            return httpx.Response(200, json={"ok": True, "result": {"message_id": 321, "document": {"file_id": "doc"}}})
        if route == "bind":
            bindings.append(json.loads(body))
            return httpx.Response(503 if case == "bind_failed" else 200)
        raise AssertionError(route)

    client = java_client.JavaBotClient(max_retries=0)
    from delivery_journal import DeliveryJournal
    client.scheduled_ack_journal = DeliveryJournal(tmp_path / "ack.db")
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        sent = await client._deliver_export(payload, str(file), "synthetic.txt")
    assert sent is (case not in {"delivery_failed", "malformed_telegram"})
    assert calls.count("sendDocument") == 1
    assert "private synthetic message" not in caplog.text
    if case in {"disabled", "api", "not_owner"}:
        assert calls == ["sendDocument"]
    if case == "subscription":
        assert calls == ["prepare", "synthetic-task", "synthetic-task", "sendDocument", "ack"]
        assert not bindings
    else:
        assert all("fileId" not in binding for binding in bindings)
    if case == "bind_failed":
        assert calls == ["offers", "sendDocument", "bind", "bind"]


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
            assert json.loads(body) == {"owner": 42, "messageId": 0, "bytes": len(TEXT)}
            return httpx.Response(200, json={"id": EXPORT_ID, "callback": f"ai:offer:{EXPORT_ID}", "label": "Run AI analysis"})
        assert route == "bind"
        assert json.loads(body)["messageId"] == 321
        return httpx.Response(200, json={"ok": True})

    client = java_client.JavaBotClient(max_retries=0)
    await client.aclose()
    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as http:
        client._http_client = http
        assert await client.send_response(payload)
    assert paths == ["convert", "offers", "sendDocument", "bind"]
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
        await client._prepare_analysis(42, len(TEXT), payload)
        sent = post.await_args.kwargs["json"]
        assert sent["taskId"] == payload.task_id
        assert sent["chatId"] == "@fixture_channel"
        assert sent["messageId"] == 0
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


@pytest.mark.parametrize("lookup_error", [False, True])
async def test_receipt_recovery_never_uploads_or_creates_another_offer(tmp_path, monkeypatch, lookup_error):
    monkeypatch.setenv("AI_ANALYSIS_ENABLED", "true")
    file = tmp_path / "synthetic.txt"
    file.write_bytes(TEXT)
    payload = SimpleNamespace(source="bot", subscription_id=None, user_id=42,
                              user_chat_id=42, task_id="synthetic-task")
    client = java_client.JavaBotClient(max_retries=0)
    await client.aclose()
    client.delivery_receipt_lookup = AsyncMock(
        side_effect=OSError("synthetic") if lookup_error else None, return_value=321,
    )
    client._post = AsyncMock()
    confirmed = []
    with java_client.on_document_confirmed(confirmed.append):
        sent = await client._deliver_export(payload, str(file), file.name)
    assert sent is (not lookup_error)
    assert confirmed == ([] if lookup_error else [len(TEXT)])
    client._post.assert_not_awaited()
