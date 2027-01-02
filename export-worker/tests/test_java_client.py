
import asyncio
import os
import json
import tempfile
import socket
import shutil
from main import _JsonlMessageIterator
from tests.telegram_requests import delivery, form, methods, observe_requests, parts, telegram_offline
from tests.java_fixture import java_api, real_java_service
from tests.worker_settings import worker_settings
from pathlib import Path
import httpx
import pytest
from unittest.mock import AsyncMock, patch, MagicMock

import java_client
from models import ExportedMessage, MessageEntity, SendResponsePayload
from java_client import JavaBotClient, ProgressTracker, _safe_err


@pytest.mark.parametrize("chunks, payload", [
    ([b"hello\n##", b"OK##"], b"hello"),
    ([b"\n", b"##O", b"K##"], b""),
    ([b"\n##OK##inside", b"\n##OK##"], b"\n##OK##inside"),
    (["Привет".encode(), b"\n##OK##"], "Привет".encode()),
])
def test_convert_chunk_split_preserves_payload_and_terminal_marker(chunks, payload):
    tail = b""
    written = b""
    for chunk in chunks:
        data, tail = java_client._split_convert_chunk(tail, chunk)
        written += data
    assert written == payload
    assert tail == java_client._CONVERT_SENTINEL


def test_convert_chunk_split_does_not_invent_missing_marker():
    data, tail = java_client._split_convert_chunk(b"", b"partial response")
    assert data + tail == b"partial response"
    assert tail != java_client._CONVERT_SENTINEL


@pytest.mark.asyncio
async def test_real_java_conversion_filters_messages_and_consumes_sentinel(real_java_service, tmp_path, monkeypatch):
    base_url, key, _ = real_java_service
    monkeypatch.setattr(java_client.settings, "JAVA_API_BASE_URL", base_url)
    monkeypatch.setattr(java_client.settings, "JAVA_API_KEY", key)
    monkeypatch.setattr(java_client.settings, "EXPORT_TEMP_DIR", str(tmp_path))
    client = JavaBotClient(max_retries=0)
    try:
        messages = [
            ExportedMessage(id=1, type="message", date="2025-01-01T10:00:00", text="needle first"),
            ExportedMessage(id=2, type="message", date="2025-01-01T10:01:00", text="discard this"),
            ExportedMessage(id=3, type="message", date="2025-01-01T10:02:00", text="needle last"),
        ]
        source = await client._stream_to_temp_json(messages, count=3)
        result = await client._upload_file_to_java(source, keywords="needle", task_id="real-java-test")
        assert result is not None
        text = Path(result).read_text(encoding="utf-8")
        assert "needle first" in text and "needle last" in text
        assert text.index("needle first") < text.index("needle last")
        assert "discard this" not in text
        assert "##OK##" not in text
    finally:
        await client.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("key_kind, task_id", [("valid", None), ("invalid", "unauthorized")])
async def test_real_java_rejects_missing_sentinel_and_wrong_key(
    real_java_service, tmp_path, monkeypatch, key_kind, task_id
):
    base_url, key, _ = real_java_service
    monkeypatch.setattr(java_client.settings, "JAVA_API_BASE_URL", base_url)
    monkeypatch.setattr(java_client.settings, "JAVA_API_KEY", key if key_kind == "valid" else "wrong-key")
    monkeypatch.setattr(java_client.settings, "EXPORT_TEMP_DIR", str(tmp_path))
    client = JavaBotClient(max_retries=0)
    try:
        source = await client._stream_to_temp_json(
            [ExportedMessage(id=1, type="message", date="2025-01-01T10:00:00", text="real content")],
            count=1,
        )
        assert await client._upload_file_to_java(source, task_id=task_id) is None
        assert list(tmp_path.glob("tg_cleaned_*")) == []
    finally:
        await client.aclose()


@pytest.mark.asyncio
async def test_real_connection_refusal_cleans_up_and_does_not_log_key(tmp_path, monkeypatch, caplog):
    with socket.socket() as closed_port:
        closed_port.bind(("127.0.0.1", 0))
        port = closed_port.getsockname()[1]
        monkeypatch.setattr(java_client.settings, "JAVA_API_BASE_URL", f"http://127.0.0.1:{port}")
        monkeypatch.setattr(java_client.settings, "JAVA_API_KEY", "private-test-key")
        monkeypatch.setattr(java_client.settings, "EXPORT_TEMP_DIR", str(tmp_path))
        source = tmp_path / "input.json"
        source.write_text('{"messages": []}', encoding="utf-8")
        client = JavaBotClient(max_retries=0)
        try:
            assert await client._upload_file_to_java(str(source), task_id="connection-refused") is None
            assert list(tmp_path.glob("tg_cleaned_*")) == []
            assert "private-test-key" not in caplog.text
        finally:
            await client.aclose()

# ---------- helpers -----------------------------------------------------

def _patch_settings(**overrides):
    patcher = patch("java_client.settings")
    mock = patcher.start()
    mock.JAVA_API_BASE_URL = overrides.get("JAVA_API_BASE_URL", "http://localhost:8080")
    mock.TELEGRAM_BOT_TOKEN = overrides.get("TELEGRAM_BOT_TOKEN", "test_bot_token")
    mock.RETRY_BASE_DELAY = overrides.get("RETRY_BASE_DELAY", 0.0)
    mock.RETRY_MAX_DELAY = overrides.get("RETRY_MAX_DELAY", 60.0)
    mock.JAVA_API_KEY = overrides.get("JAVA_API_KEY", "")
    mock.EXPORT_TEMP_DIR = overrides.get("EXPORT_TEMP_DIR", None)
    mock.EXPORT_MIN_FREE_DISK_MB = overrides.get("EXPORT_MIN_FREE_DISK_MB", 0)
    return patcher, mock

def _make_client(**overrides):
    patcher, _ = _patch_settings(**overrides)
    client = JavaBotClient(max_retries=overrides.get("max_retries", 3))
    client._http_client = AsyncMock()
    return client, patcher


def _make_temp_json(content: bytes = b'{"test": "data"}') -> str:
    fd, path = tempfile.mkstemp(suffix=".json")
    with os.fdopen(fd, "wb") as f:
        f.write(content)
    return path


def _make_temp_text(content: str) -> str:
    fd, path = tempfile.mkstemp(suffix=".txt")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(content)
    return path


@pytest.fixture
async def direct_cache(tmp_path):
    from message_cache import MessageCache

    cache = MessageCache(db_path=str(tmp_path / "direct.db"), artifact_enabled=True,
                         artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
                         artifact_max_bytes=1024 * 1024)
    await cache.initialize()
    try:
        yield cache
    finally:
        await cache.close()


def direct_row(row_id=10, text="Keep", day=9):
    return ExportedMessage(id=row_id, type="message", date=f"2026-06-{day:02d}T12:00:00", text=text)


def direct_payload(task_id, rows, **options):
    return SendResponsePayload(task_id=task_id, status="completed", messages=rows,
                               actual_count=len(rows), chat_title="Direct Chat", language="ru", **options)


def full_context(max_id, count):
    return {"chat_id": 100, "topic_id": 0, "full_export": True, "low_id": 1, "high_id": max_id,
            "coverage_max_id": max_id, "message_count": count}


async def trace_cache(cache):
    statements = []
    for connection in [cache._db, *cache._read_conns]:
        await connection.set_trace_callback(statements.append)
    return statements


async def store_base(cache, client):
    old = direct_row(text="Old")
    assert await cache.store_messages(100, [old]) == 1
    assert await client.send_cached_response_direct(
        direct_payload("base", [old]), cache, full_context(10, 1)
    ) == (True, len(b"20260609 Old\n"))
    artifact = await cache.get_full_export_artifact(100, 0, 10, 1)
    assert artifact is not None
    path, size = artifact
    assert Path(path).read_bytes() == b"20260609 Old\n"
    assert size == len(b"20260609 Old\n")
    return Path(path)


# ---------- _stream_to_temp_json ----------------------------------------

@pytest.mark.asyncio
class TestStreamToTempJson:

    async def test_writes_valid_json_with_messages(self):
        client = JavaBotClient()
        try:
            messages = [
                ExportedMessage(id=1, type="message", date="2025-01-01T10:00:00", text="Hello"),
                ExportedMessage(id=2, type="message", date="2025-01-01T10:01:00", text="World"),
            ]
            path = await client._stream_to_temp_json(messages, count=2)
            try:
                with open(path, "rb") as f:
                    data = json.loads(f.read())
                assert data["type"] == "personal_chat"
                assert data["message_count"] == 2
                assert len(data["messages"]) == 2
                assert data["messages"][0]["id"] == 1
                assert data["messages"][0]["text"] == "Hello"
                assert data["messages"][1]["text"] == "World"
            finally:
                os.unlink(path)
        finally:
            await client.aclose()

    async def test_empty_messages_valid_json(self):
        client = JavaBotClient()
        try:
            path = await client._stream_to_temp_json([], count=0)
            try:
                with open(path, "rb") as f:
                    data = json.loads(f.read())
                assert data["message_count"] == 0
                assert data["messages"] == []
            finally:
                os.unlink(path)
        finally:
            await client.aclose()

    async def test_excludes_none_fields(self):
        client = JavaBotClient()
        try:
            messages = [
                ExportedMessage(
                    id=1,
                    type="message",
                    date="2025-01-01T10:00:00",
                    text="Only text",
                    from_user=None,
                )
            ]
            path = await client._stream_to_temp_json(messages, count=1)
            try:
                with open(path, "rb") as f:
                    data = json.loads(f.read())
                msg = data["messages"][0]
                assert "from_user" not in msg
                assert msg["text"] == "Only text"
            finally:
                os.unlink(path)
        finally:
            await client.aclose()

    async def test_entity_wire_omits_null_language_and_custom_emoji_id(self):
        client = JavaBotClient()
        try:
            message = ExportedMessage(
                id=1,
                type="message",
                date="2025-01-01T10:00:00",
                text="code🙂",
                text_entities=[
                    MessageEntity(type="pre", offset=0, length=4),
                    MessageEntity(type="custom_emoji", offset=4, length=2),
                ],
            )
            path = await client._stream_to_temp_json([message], count=1)
            try:
                with open(path, "rb") as f:
                    data = json.loads(f.read())
                entities = data["messages"][0]["text_entities"]
                assert entities == [
                    {"type": "pre", "text": "code"},
                    {"type": "custom_emoji", "text": "🙂"},
                ]
                assert all("language" not in entity and "document_id" not in entity for entity in entities)
            finally:
                os.unlink(path)
        finally:
            await client.aclose()

# ---------- _upload_file_to_java ----------------------------------------

@pytest.mark.asyncio
class TestUploadFileToJava:
    @staticmethod
    def observe_responses(client):
        statuses = []

        async def observe(response):
            statuses.append(response.status_code)

        client._http_client.event_hooks["response"].append(observe)
        return statuses

    @staticmethod
    async def source(client):
        message = ExportedMessage(id=4, type="message", date="2025-01-03T00:00:00", text="actual content")
        return await client._stream_to_temp_json([message], count=1)

    @pytest.mark.parametrize("chunks, expected", [
        ([b"hello", b"\n#", b"#OK", b"##"], b"hello"),
        ([b"\n##OK##"], b""),
        ([b"x" * (1024 * 1024), b"\n##OK##"], b"x" * (1024 * 1024)),
        ([b"first\n##OK##\nsecond", b"\n##OK##"], b"first\n##OK##\nsecond"),
    ], ids=["split", "empty", "large", "embedded"])
    async def test_stream_output_is_exact(self, java_api, chunks, expected):
        path = await java_api._stream_convert_response_to_file(java_api._iter_list(chunks))
        assert Path(path).read_bytes() == expected

    @pytest.mark.parametrize("content", [b"", b"partial without sentinel", b"value##OK##", b"##OK##"])
    async def test_missing_sentinel_removes_partial_output(self, java_api, tmp_path, content, caplog):
        result = await java_api._stream_convert_response_to_file(java_api._iter_list([content]))
        assert result is None
        assert "sentinel missing" in caplog.text
        assert list(tmp_path.glob("tg_cleaned_*")) == []

    async def test_stream_read_error_removes_partial_output(self, java_api, tmp_path, caplog):
        chunk = tmp_path / "segment"
        chunk.write_bytes(b"partial-data-before-error")

        async def read_files():
            for part in (chunk, tmp_path / "missing"):
                yield part.read_bytes()

        result = await java_api._stream_convert_response_to_file(read_files(), task_id="read-error")
        assert result is None
        assert "stream failed for task read-error" in caplog.text
        assert "missing" in caplog.text
        assert list(tmp_path.glob("tg_cleaned_*")) == []

    async def test_low_disk_reserve_fails_and_removes_output(self, java_api, tmp_path):
        capacity = shutil.disk_usage(tmp_path).total // (1024 * 1024)
        with worker_settings(EXPORT_MIN_FREE_DISK_MB=capacity + 1):
            result = await java_api._stream_convert_response_to_file(java_api._iter_list([b"hello\n##OK##"]))
        assert result is None
        assert list(tmp_path.glob("tg_cleaned_*")) == []

    @pytest.mark.parametrize("size, complete", [(102400, True), (16 * 1024 * 1024, False)])
    async def test_stream_rechecks_only_at_disk_checkpoint(self, java_api, tmp_path, size, complete, caplog):
        capacity = shutil.disk_usage(tmp_path).total // (1024 * 1024)

        async def pieces():
            for _ in range(size // 1024):
                yield b"x" * 1024
            yield b"\n##OK##"

        # The first reservation happens before reading. Increase the required
        # reserve once the output exists, so an extra or missed check is visible.
        with worker_settings(EXPORT_MIN_FREE_DISK_MB=1) as config:
            async def stream():
                assert len(list(tmp_path.glob("tg_cleaned_*"))) == 1
                config.EXPORT_MIN_FREE_DISK_MB = capacity + 1
                async for part in pieces():
                    yield part
            result = await java_api._stream_convert_response_to_file(stream(), "checkpoint")
        if complete:
            assert Path(result).read_bytes() == b"x" * size
        else:
            assert result is None
            assert "disk reserve exhausted for task checkpoint" in caplog.text
            assert list(tmp_path.glob("tg_cleaned_*")) == []

    async def test_initial_disk_reserve_includes_unchecked_write_window(self, java_api, tmp_path, caplog):
        free_mb = shutil.disk_usage(tmp_path).free // (1024 * 1024)
        with worker_settings(EXPORT_MIN_FREE_DISK_MB=free_mb - 8):
            assert java_api._has_free_disk_for_write(str(tmp_path / "out"), 1)
            result = await java_api._stream_convert_response_to_file(java_api._iter_list([b"tiny\n##OK##"]))
        assert result is None
        assert f"required={free_mb + 8}MB" in caplog.text
        assert list(tmp_path.glob("tg_cleaned_*")) == []

    async def test_temp_helper_uses_configured_directory(self, java_api, tmp_path):
        with worker_settings(EXPORT_TEMP_DIR=str(tmp_path / "exports")):
            fd, path = java_api._mkstemp(suffix=".txt", prefix="tg_custom_")
            os.close(fd)
        assert Path(path).parent == tmp_path / "exports"
        assert Path(path).is_file()

    async def test_disk_usage_error_fails_closed(self, java_api, tmp_path):
        target = tmp_path / "missing-directory" / "x.txt"
        assert not java_api._has_free_disk_for_write(str(target), 1)

    async def test_missing_sentinel_cleanup_ignores_already_removed_file(self, java_api, tmp_path, caplog):
        async def interrupted():
            yield b"partial without sentinel"
            [path] = tmp_path.glob("tg_cleaned_*")
            path.unlink()

        assert await java_api._stream_convert_response_to_file(interrupted()) is None
        assert "sentinel missing" in caplog.text
        assert list(tmp_path.glob("tg_cleaned_*")) == []

    async def test_200_without_sentinel_retries_and_removes_each_output(self, java_api, tmp_path, caplog):
        statuses = self.observe_responses(java_api)
        result = await java_api._upload_file_to_java(await self.source(java_api))
        assert result is None
        assert statuses == [200, 200, 200]
        assert caplog.text.count("sentinel missing") == 3
        assert list(tmp_path.glob("tg_cleaned_*")) == []

    async def test_retry_after_output_reserve_is_restored(self, java_api, tmp_path):
        source = await self.source(java_api)
        statuses = self.observe_responses(java_api)
        capacity = shutil.disk_usage(tmp_path).total // (1024 * 1024)
        with worker_settings(EXPORT_MIN_FREE_DISK_MB=capacity + 1) as config:
            async def release_reserve(request):
                if statuses:
                    config.EXPORT_MIN_FREE_DISK_MB = 1

            java_api._http_client.event_hooks["request"].append(release_reserve)
            result = await java_api._upload_file_to_java(source, task_id="recover-space")
        assert statuses == [200, 200]
        assert "actual content" in Path(result).read_text()
        assert list(tmp_path.glob("tg_cleaned_*")) == [Path(result)]

    @pytest.mark.parametrize("status, permanent", [
        (400, True), (401, True), (408, False), (413, True), (429, False), (500, False), (503, False),
    ])
    async def test_convert_retry_policy(self, status, permanent):
        assert java_client._permanent_convert_failure(status) is permanent

    @pytest.mark.parametrize("reason, expected", [("invalid-key", 401), ("empty-file", 400)])
    async def test_permanent_client_errors_return_none_without_retry(self, java_api, tmp_path, reason, expected):
        source = tmp_path / "input.json"
        source.write_bytes(b"" if reason == "empty-file" else b'{"messages": []}')
        statuses = self.observe_responses(java_api)
        key = "incorrect-key" if reason == "invalid-key" else java_client.settings.JAVA_API_KEY
        with worker_settings(JAVA_API_KEY=key):
            result = await java_api._upload_file_to_java(str(source), task_id="bad-request")
        assert result is None
        assert statuses == [expected]
        assert list(tmp_path.glob("tg_cleaned_*")) == []

    @pytest.mark.parametrize("resume", [False, True])
    async def test_maintenance_retries_until_service_recovers_or_budget_runs_out(
        self, java_api, real_java_service, tmp_path, resume
    ):
        _, _, cache = real_java_service
        key = "tg:maintenance_until"
        statuses = self.observe_responses(java_api)
        source = await self.source(java_api)

        async def resume_service(response):
            if resume and response.status_code == 503:
                cache.delete(key)

        java_api._http_client.event_hooks["response"].append(resume_service)
        assert cache.set(key, "maintenance", ex=60, nx=True)
        try:
            result = await java_api._upload_file_to_java(source, task_id="retry-maintenance")
        finally:
            cache.delete(key)
        if resume:
            assert statuses == [503, 200]
            assert "actual content" in Path(result).read_text()
            assert list(tmp_path.glob("tg_cleaned_*")) == [Path(result)]
        else:
            assert statuses == [503, 503, 503]
            assert result is None
            assert list(tmp_path.glob("tg_cleaned_*")) == []


# ---------- send_response orchestration ---------------------------------

@pytest.mark.asyncio
class TestSendResponse:
    @staticmethod
    def completed(task_id, **options):
        row = ExportedMessage(id=1, type="message", date="2025-01-01T10:00:00", text="first export")
        return SendResponsePayload(task_id=task_id, status="completed", messages=[row],
                                   actual_count=1, chat_title="News", **options)

    @pytest.mark.parametrize("recipient, expected", [(123, False), (None, True)])
    async def test_failure_without_bot_token(self, java_api, recipient, expected):
        requests = observe_requests(java_api)
        result = await java_api.send_response(SendResponsePayload(
            task_id="t1", status="failed", messages=[], error="Export failed",
            user_chat_id=recipient,
        ))
        assert result is expected
        assert not requests

    async def test_missing_token_prevents_conversion_for_recipient(self, java_api):
        requests = observe_requests(java_api)
        assert not await java_api.send_response(self.completed("no_token", user_chat_id=123))
        assert not requests

    async def test_failed_status_requires_confirmed_notice(self, delivery):
        client, requests = delivery
        result = await client.send_response(SendResponsePayload(
            task_id="failed_export", status="failed", messages=[], error="private failure",
            user_chat_id=123, language="ru",
        ))
        assert result is False
        assert methods(requests) == ["sendMessage"]
        data = form(requests[0])
        assert data["chat_id"] == "123"
        assert data["text"] == "❌ Не удалось завершить экспорт. Попробуйте снова. Задача: failed_export"

    async def test_completed_converts_and_recovers_confirmed_delivery(self, delivery, tmp_path):
        client, requests = delivery
        payload = self.completed("receipt", user_chat_id=123)
        await client.delivery_receipt("receipt", "News_all.txt", 41)
        assert await client.send_response(payload) is True
        assert methods(requests) == ["convert"]
        assert payload.converted_bytes >= len("first export")
        assert await client.delivery_receipt_lookup("receipt", "News_all.txt") == 41
        assert not list(tmp_path.iterdir())

    async def test_delivery_failure_reports_only_after_converting_real_document(self, delivery, tmp_path):
        client, requests = delivery
        payload = self.completed("unconfirmed", user_chat_id=123, language="ru")
        await client.delivery_receipt("unconfirmed", "Other_all.txt", 91)
        assert await client.send_response(payload) is False
        assert methods(requests) == ["convert", "sendDocument", "sendMessage"]
        multipart = parts(requests[1])
        assert multipart["chat_id"].get_payload(decode=True) == b"123"
        document = multipart["document"]
        assert document.get_filename() == "News_all.txt"
        content = document.get_payload(decode=True)
        assert b"first export" in content and b"##OK##" not in content
        assert len(content) == payload.converted_bytes
        notice = form(requests[2])
        assert notice["chat_id"] == "123"
        assert notice["text"] == "Не удалось отправить файл. Попробуйте снова."
        assert await client.delivery_receipt_lookup("unconfirmed", "News_all.txt") is None
        assert not list(tmp_path.iterdir())

    async def test_rejected_java_request_never_sends_document(self, delivery, tmp_path):
        client, requests = delivery
        payload = self.completed("unauthorized_request", user_chat_id=123, language="ru")
        with worker_settings(JAVA_API_KEY="wrong-key"):
            assert await client.send_response(payload) is False
        assert methods(requests) == ["convert", "sendMessage"]
        assert payload.converted_bytes is None
        notice = form(requests[1])
        assert notice["chat_id"] == "123"
        assert notice["text"] == "❌ Сервис экспорта недоступен. Попробуйте позже."
        assert not list(tmp_path.iterdir())

    async def test_empty_export_notifies_user_without_java_roundtrip(self, delivery):
        client, requests = delivery
        payload = SendResponsePayload(
            task_id="empty", status="completed", messages=[], actual_count=0,
            user_chat_id=42, from_date="2026-04-14", to_date="2026-04-15", language="ru",
        )
        assert await client.send_response(payload) is False
        assert methods(requests) == ["sendMessage"]
        data = form(requests[0])
        assert data["chat_id"] == "42"
        assert "не найдено" in data["text"]
        assert "2026-04-14" in data["text"]
        assert "2026-04-15" in data["text"]

    async def test_empty_export_closes_open_jsonl_before_notice(self, delivery, tmp_path):
        client, requests = delivery
        source = tmp_path / "messages.jsonl"
        source.write_text(self.completed("source").messages[0].model_dump_json() + "\n", encoding="utf-8")
        stream = _JsonlMessageIterator(source)
        assert (await anext(stream)).text == "first export"
        descriptor = stream._file
        assert not descriptor.closed
        payload = SendResponsePayload(task_id="closed", status="completed", messages=stream, user_chat_id=42)
        assert await client.send_response(payload) is False
        assert descriptor.closed
        assert methods(requests) == ["sendMessage"]

    async def test_empty_export_reports_cleanup_error_but_still_attempts_notice(self, delivery, tmp_path, caplog):
        client, requests = delivery

        async def rows():
            with tempfile.NamedTemporaryFile(dir=tmp_path) as f:
                yield f.name

        stream = rows()
        Path(await anext(stream)).unlink()
        with caplog.at_level("DEBUG", logger="java_client"):
            payload = SendResponsePayload(task_id="closed_twice", status="completed", messages=stream, user_chat_id=42)
            assert not await client.send_response(payload)
        assert "aclose() on empty messages iterator raised" in caplog.text
        assert stream.ag_frame is None
        assert methods(requests) == ["sendMessage"]

    async def test_empty_export_without_user_chat_id_is_silent_noop(self, delivery):
        client, requests = delivery
        payload = SendResponsePayload(task_id="empty", status="completed", messages=[])
        assert await client.send_response(payload) is True
        assert not requests


class TestDirectCachedResponse:

    @pytest.mark.asyncio
    @pytest.mark.parametrize("kind", ["bank_card", "bank_card_number"])
    async def test_marked_entity_has_the_same_public_representation_on_every_export_route(self, kind):
        from pathlib import Path
        from models import MessageEntity
        from text_format import for_export, format_linked_message_line

        msg = ExportedMessage(id=1, type="message", date="2026-06-09T12:00:00",
            text="⭐😀 demo → link", text_entities=[
                MessageEntity(type=kind, offset=4, length=4),
                MessageEntity(type="text_link", offset=11, length=4, url="https://example.org")])
        assert JavaBotClient._format_cached_message_line(msg) == "20260609 ⭐😀 [CARD] → link"
        assert format_linked_message_line(msg) == "20260609 ⭐😀 [CARD] → [link](https://example.org)"
        assert format_linked_message_line(msg, include_keywords=["demo"]) is None
        assert for_export(msg).text_entities[0].offset == 13
        client = JavaBotClient()
        for links in (False, True):
            path = Path(await client._stream_to_temp_json([msg], 1, preserve_links=links))
            try:
                staged = json.loads(path.read_bytes())["messages"][0]
                assert staged["text"] == "⭐😀 [CARD] → link"
                assert staged["text_entities"] == [{"type":"text_link","text":"link","href":"https://example.org"}]
                if links:
                    assert staged["rendered_text"] == "⭐😀 [CARD] → [link](https://example.org)"
            finally:
                path.unlink()
        assert msg.text == "⭐😀 demo → link"

    def test_colliding_or_invalid_marked_spans_cannot_disclose_annotation_or_its_target(self):
        from models import MessageEntity
        from text_format import for_export, format_linked_message_line

        msg = ExportedMessage(id=1, date="2026-06-09T12:00:00", text="A sample B", text_entities=[
            MessageEntity(type="bank_card",offset=2,length=4), MessageEntity(type="bank_card",offset=4,length=4),
            MessageEntity(type="text_link",offset=2,length=6,url="https://example.org")])
        assert format_linked_message_line(msg) == "20260609 A [CARD] B"
        msg.text_entities = [MessageEntity(type="bank_card",offset=2,length=40)]
        assert for_export(msg).text == "[CARD]"

    @pytest.mark.asyncio
    @pytest.mark.parametrize("route", ["java-staging", "direct", "direct-filtered-empty"])
    async def test_ready_input_does_not_starve_cancellation_and_other_jobs(self, tmp_path, route, java_api):
        import asyncio
        from pathlib import Path

        client = java_api
        msg = ExportedMessage(id=1, date="2026-12-22T12:00:00", text="fixture")
        consumed = 0
        total = 4096

        # Like a local JSONL spool, this valid async iterator has no implicit scheduling point.
        async def source():
            nonlocal consumed
            for idx in range(total):
                consumed += 1
                if idx == 0:
                    asyncio.get_running_loop().call_soon(asyncio.current_task().cancel)
                yield msg

        stream = source()
        async def stage():
            if route == "java-staging":
                return await client._stream_to_temp_json(stream, total)
            payload = SendResponsePayload(task_id="fixture", status="completed", messages=stream,
                                           keywords="not-present" if route.endswith("empty") else None)
            return await client._stream_messages_to_cleaned_text(payload)

        try:
            result = None
            try:
                result = await asyncio.create_task(stage())
            except asyncio.CancelledError:
                pass
            else:
                pytest.fail("cancellation was starved until the entire export was consumed")
            finally:
                if result:
                    Path(result).unlink(missing_ok=True)
            assert 0 < consumed < total
            assert not list(tmp_path.iterdir())
        finally:
            await stream.aclose()

    def test_format_cached_message_line_matches_java_shape(self):
        msg = ExportedMessage(
            id=1,
            type="message",
            date="2026-06-09T12:34:56",
            text="hello\r\nworld",
        )

        line = JavaBotClient._format_cached_message_line(msg)

        assert line == "20260609 hello world"
        assert JavaBotClient._format_java_export_date("2026-06-09T12:00:00+00:00") == ""

    @pytest.mark.parametrize(
        "msg",
        [
            ExportedMessage(id=1, type="service", date="2026-06-09T12:00:00", text="x"),
            ExportedMessage(id=2, type="message", date="", text="x"),
            ExportedMessage(id=3, type="message", date="not-a-date", text="x"),
            ExportedMessage(id=4, type="message", date="2026-06-09T12:00:00", text="   "),
        ],
    )
    def test_format_cached_message_line_skips_java_skipped_messages(self, msg):
        assert JavaBotClient._format_cached_message_line(msg) is None

    def test_format_cached_message_line_applies_keywords(self):
        msg = ExportedMessage(
            id=1,
            type="message",
            date="2026-06-09T12:00:00",
            text="Alpha beta gamma",
        )

        assert JavaBotClient._format_cached_message_line(
            msg, include_keywords=["beta"], exclude_keywords=[]
        ) == "20260609 Alpha beta gamma"
        assert JavaBotClient._format_cached_message_line(
            msg, include_keywords=["missing"], exclude_keywords=[]
        ) is None
        assert JavaBotClient._format_cached_message_line(
            msg, include_keywords=[], exclude_keywords=["gamma"]
        ) is None

    def test_count_export_text_bytes_uses_file_size_without_reading(self, tmp_path):
        path = tmp_path / "export.txt"
        content = "20260609 Привет\n".encode("utf-8")
        path.write_bytes(content)
        assert JavaBotClient._count_export_text_bytes(str(path)) == len(content)
        # A directory has stat metadata but cannot be opened as a regular file.
        assert JavaBotClient._count_export_text_bytes(str(tmp_path)) == tmp_path.stat().st_size

    @pytest.mark.parametrize("cached", [False, True])
    async def test_direct_filtered_document_has_exact_bytes_and_never_calls_java(
        self, delivery, direct_cache, cached, tmp_path,
    ):
        client, requests = delivery
        rows = [direct_row(), direct_row(11, "Discard")]
        payload = direct_payload("direct_filtered", rows, user_chat_id=42, keywords="keep")
        cache = context = None
        if cached:
            cache = direct_cache
            assert await cache.store_messages(100, rows) == 2
            context = full_context(11, 2)
            spool = _JsonlMessageIterator(tmp_path / "unopened.jsonl")
            payload.messages = spool
        expected = b"20260609 Keep\n"
        assert await client.send_cached_response_direct(payload, cache, context) == (False, len(expected))
        assert methods(requests) == ["sendDocument", "sendMessage"]
        data = parts(requests[0])
        assert data["chat_id"].get_payload(decode=True) == b"42"
        assert data["document"].get_filename() == "Direct_Chat_all.txt"
        assert data["document"].get_payload(decode=True) == expected
        assert form(requests[1])["text"] == "Не удалось отправить файл. Попробуйте снова."
        if cached:
            assert spool._file is None and not spool._closed
            assert await cache.get_full_export_artifact(100, 0, 11, 2) is None
        assert not list(tmp_path.glob("tg_direct_*"))

    @pytest.mark.parametrize("confirmed", [False, True])
    async def test_artifact_hit_never_renders_again_and_survives_failed_delivery(
        self, delivery, direct_cache, tmp_path, confirmed,
    ):
        client, requests = delivery
        artifact = await store_base(direct_cache, client)
        inode = artifact.stat().st_ino
        statements = await trace_cache(direct_cache)
        payload = direct_payload("exact_" + str(confirmed), [direct_row(text="Old")], user_chat_id=42)
        spool = _JsonlMessageIterator(tmp_path / "unopened.jsonl")
        payload.messages = spool
        if confirmed:
            await client.delivery_receipt(payload.task_id, "Direct_Chat_all.txt", 72)
        result = await client.send_cached_response_direct(payload, direct_cache, full_context(10, 1))
        assert result == (confirmed, len(b"20260609 Old\n"))
        assert not spool._closed and spool._file is None
        assert artifact.stat().st_ino == inode
        assert artifact.read_bytes() == b"20260609 Old\n"
        assert not any("FROM messages" in sql for sql in statements)
        assert sum("FROM export_artifacts" in sql for sql in statements) == 1
        if confirmed:
            assert not requests
        else:
            assert methods(requests) == ["sendDocument", "sendMessage"]
            assert parts(requests[0])["document"].get_payload(decode=True) == artifact.read_bytes()
            assert form(requests[1])["text"] == "Не удалось отправить файл. Попробуйте снова."

    @pytest.mark.parametrize("tail, suffix", [
        ([direct_row(11, "New A", 10), direct_row(12, "New B", 10)], b"20260610 New A\n20260610 New B\n"),
        ([direct_row(11, "   ", 10)], b""),
    ], ids=["visible", "empty"])
    async def test_extension_reads_only_fresh_tail_and_commits_new_coverage(
        self, delivery, direct_cache, tail, suffix, tmp_path,
    ):
        client, requests = delivery
        await store_base(direct_cache, client)
        assert await direct_cache.store_messages(100, tail) == len(tail)
        statements = await trace_cache(direct_cache)
        max_id = tail[-1].id
        count = len(tail) + 1
        expected = b"20260609 Old\n" + suffix
        payload = direct_payload(f"tail_{max_id}", [direct_row(text="Old"), *tail], user_chat_id=42)
        await client.delivery_receipt(payload.task_id, "Direct_Chat_all.txt", 51)
        result = await client.send_cached_response_direct(payload, direct_cache, full_context(max_id, count))
        assert result == (True, len(expected))
        assert not requests
        selects = [sql for sql in statements if "SELECT msg_id, data, formatted_line" in sql]
        assert len(selects) == 1
        assert f"msg_id BETWEEN 11 AND {max_id}" in selects[0]
        artifact = await direct_cache.get_full_export_artifact(100, 0, max_id, count)
        assert artifact is not None
        assert artifact[1] == len(expected)
        assert Path(artifact[0]).read_bytes() == expected
        assert not list(tmp_path.glob("tg_direct_*"))

    @pytest.mark.parametrize("base", ["absent", "current", "none", "trimmed"])
    async def test_extension_requires_matching_older_prefix(self, java_api, direct_cache, tmp_path, base):
        payload = direct_payload("extension", [direct_row(text="Old")])
        if base in ("current", "trimmed"):
            await store_base(direct_cache, java_api)
        if base == "trimmed":
            await direct_cache._db.execute("DELETE FROM messages WHERE chat_id=100 AND msg_id=10")
            await direct_cache._db.commit()
        cache = None if base == "none" else direct_cache
        trace = await trace_cache(direct_cache)
        context = full_context(11, 2) if base == "trimmed" else full_context(10, 1)
        assert await java_api._try_extend_full_export_artifact(payload, cache, context) is None
        assert not any("SELECT msg_id, data" in sql for sql in trace)
        assert not list(tmp_path.glob("tg_direct_inc_*"))

    @pytest.mark.parametrize("recipient", [None, 42])
    async def test_empty_after_filter_does_not_upload(self, delivery, tmp_path, recipient):
        client, requests = delivery
        payload = direct_payload("filtered_empty", [direct_row()], user_chat_id=recipient, keywords="absent")
        assert await client.send_cached_response_direct(payload) == (recipient is None, 0)
        if recipient:
            assert methods(requests) == ["sendMessage"]
            assert "не найдено" in form(requests[0])["text"]
        else:
            assert not requests
        assert not list(tmp_path.glob("tg_direct_*"))

    @pytest.mark.parametrize("status, error, notice", [
        ("completed", None, "не найдено"),
        ("failed", "internal error", "Не удалось завершить экспорт"),
    ])
    async def test_no_conversion_for_failure_or_zero_count(self, delivery, status, error, notice):
        client, requests = delivery
        payload = SendResponsePayload(task_id="direct_notice", status=status, messages=[],
                                      language="ru", user_chat_id=42, error=error)
        assert await client.send_cached_response_direct(payload) == (False, None)
        assert methods(requests) == ["sendMessage"]
        assert notice in form(requests[0])["text"]
        payload.user_chat_id = None
        assert await client.send_cached_response_direct(payload) == (True, None)
        assert methods(requests) == ["sendMessage"]

    async def test_invisible_cached_line_notifies_and_cleans(self, delivery, direct_cache, tmp_path):
        client, requests = delivery
        assert await direct_cache.store_messages(100, [direct_row()]) == 1
        await direct_cache._db.execute("UPDATE messages SET formatted_line=? WHERE chat_id=100", ("\ufeff",))
        await direct_cache._db.commit()
        payload = direct_payload("invisible", [direct_row()], user_chat_id=42)
        result = await client.send_cached_response_direct(payload, direct_cache, full_context(10, 1))
        assert result == (False, 0)
        assert methods(requests) == ["sendMessage"]
        assert "не найдено" in form(requests[0])["text"]
        assert not list(tmp_path.glob("tg_direct_*"))
        assert await direct_cache.get_full_export_artifact(100, 0, 10, 1) is None

    async def test_direct_export_without_user_returns_byte_count_and_removes_file(self, delivery, tmp_path):
        client, requests = delivery
        payload = direct_payload("no_user", [direct_row(text="Привет")])
        expected = "20260609 Привет\n".encode()
        assert await client.send_cached_response_direct(payload) == (True, len(expected))
        assert not requests
        assert not list(tmp_path.glob("tg_direct_*"))

    async def test_unlinked_document_does_not_mask_delivery_result(self, delivery, tmp_path):
        client, requests = delivery
        removed = []

        async def unlink_open_file(request):
            if request.url.path.endswith("/sendDocument"):
                path, = tmp_path.glob("tg_direct_*.txt")
                path.unlink()
                removed.append(path)

        client._http_client.event_hooks["request"].append(unlink_open_file)
        payload = direct_payload("disappeared", [direct_row()], user_chat_id=42)
        assert await client.send_cached_response_direct(payload) == (False, len(b"20260609 Keep\n"))
        assert methods(requests) == ["sendDocument", "sendMessage"]
        assert len(removed) == 1 and not removed[0].exists()

    @pytest.mark.parametrize("during_write", [False, True])
    async def test_direct_export_rechecks_real_disk_reserve(self, java_api, tmp_path, during_write, caplog):
        reserve = shutil.disk_usage(tmp_path).total // (1024 * 1024) + 1

        async def rows():
            yield direct_row()
            with worker_settings(EXPORT_MIN_FREE_DISK_MB=reserve):
                yield direct_row(11, "x" * java_client._DISK_FREE_CHECK_INTERVAL_BYTES)

        payload = direct_payload("disk", [direct_row()])
        stream = rows()
        if during_write:
            payload.messages = stream
        try:
            with worker_settings(EXPORT_MIN_FREE_DISK_MB=1 if during_write else reserve):
                with pytest.raises(OSError, match="Not enough free disk space for direct export task disk"):
                    await java_api.send_cached_response_direct(payload)
        finally:
            await stream.aclose()
        assert ("Export temp disk reserve exhausted" in caplog.text) is during_write
        assert not list(tmp_path.glob("tg_direct_*"))


# ---------- _transform_entities (static) --------------------------------

class TestEntityTransformation:

    def test_transform_single_bold_entity(self):
        text = "Hello world"
        entities = [{"type": "bold", "offset": 0, "length": 5}]
        result = JavaBotClient._transform_entities(text, entities)
        assert len(result) == 1
        assert result[0]["type"] == "bold"
        assert result[0]["text"] == "Hello"
        # offset/length replaced by extracted text, not duplicated
        assert "offset" not in result[0]
        assert "length" not in result[0]

    def test_transform_multiple_entities(self):
        text = "Hello world"
        entities = [
            {"type": "bold", "offset": 0, "length": 5},
            {"type": "italic", "offset": 6, "length": 5},
        ]
        result = JavaBotClient._transform_entities(text, entities)
        assert [e["type"] for e in result] == ["bold", "italic"]
        assert [e["text"] for e in result] == ["Hello", "world"]

    def test_transform_text_url_renames_url_to_href(self):
        text = "Click here"
        entities = [
            {"type": "text_url", "offset": 0, "length": 10, "url": "https://example.com"}
        ]
        result = JavaBotClient._transform_entities(text, entities)
        assert result[0]["type"] == "text_url"
        assert result[0]["text"] == "Click here"
        assert result[0]["href"] == "https://example.com"
        assert "url" not in result[0]  # renamed, not duplicated

    def test_transform_text_mention_preserves_user_id(self):
        text = "Mention @john"
        entities = [{"type": "text_mention", "offset": 8, "length": 5, "user_id": 12345}]
        result = JavaBotClient._transform_entities(text, entities)
        assert result[0]["type"] == "text_mention"
        assert result[0]["text"] == "@john"
        assert result[0]["user_id"] == 12345

    def test_transform_empty_entities_list(self):
        assert JavaBotClient._transform_entities("Hello", []) == []

    def test_transform_none_entities(self):
        assert JavaBotClient._transform_entities("Hello", None) is None

    def test_transform_empty_text(self):
        entities = [{"type": "bold", "offset": 0, "length": 5}]
        # empty text short-circuits — original entities returned as-is
        assert JavaBotClient._transform_entities("", entities) == entities

    def test_transform_malformed_offset_length_degrades_gracefully(self):
        text = "Hello"
        entities = [{"type": "bold", "offset": 10, "length": 5}]
        result = JavaBotClient._transform_entities(text, entities)
        assert result[0]["type"] == "bold"
        assert result[0]["text"] == ""

    def test_transform_preserves_supported_entity_metadata(self):
        text = "code block"
        entities = [{"type": "pre", "offset": 0, "length": 10, "language": "python"}]
        result = JavaBotClient._transform_entities(text, entities)
        assert result[0]["type"] == "pre"
        assert result[0]["text"] == "code block"
        assert result[0]["language"] == "python"

# ---------- _build_filename ---------------------------------------------

class TestBuildFilename:

    def test_full_export_with_title(self):
        assert JavaBotClient._build_filename("Pavel Durov", None, None) == "Pavel_Durov_all.txt"

    def test_date_range_export(self):
        result = JavaBotClient._build_filename(
            "Pavel Durov", "2025-01-01T00:00:00", "2025-12-31T23:59:59"
        )
        assert result == "Pavel_Durov_2025-01-01_2025-12-31.txt"

    def test_no_title_fallback(self):
        assert JavaBotClient._build_filename(None, None, None) == "export_all.txt"

    def test_username_has_priority_over_mixed_unicode_title(self):
        assert (
            JavaBotClient._build_filename("MIX КИБЕРПОРТАЛ", None, None, "strbypass")
            == "strbypass_all.txt"
        )

    def test_unicode_title_without_username_is_preserved(self):
        assert (
            JavaBotClient._build_filename("Александр Гурулев", None, None)
            == "Александр_Гурулев_all.txt"
        )

    def test_username_priority_strips_at_prefix(self):
        assert (
            JavaBotClient._build_filename("MIX КИБЕРПОРТАЛ", None, None, "@strbypass")
            == "strbypass_all.txt"
        )

    def test_non_ascii_title_sanitizes_username_fallback(self):
        assert (
            JavaBotClient._build_filename("Александр Гурулев", None, None, "@agurulev")
            == "agurulev_all.txt"
        )

    def test_only_from_date_uses_boundary(self):
        result = JavaBotClient._build_filename("Chat", "2025-06-01T00:00:00", None)
        assert result == "Chat_from_2025-06-01.txt"

    def test_only_to_date_uses_boundary(self):
        result = JavaBotClient._build_filename("Chat", None, "2025-06-01T00:00:00")
        assert result == "Chat_to_2025-06-01.txt"

    def test_sanitize_special_chars(self):
        result = JavaBotClient._build_filename("Chat/Name: (test)", None, None)
        assert "/" not in result
        assert ":" not in result
        assert result == "ChatName_test_all.txt"

    def test_sanitize_long_title(self):
        result = JavaBotClient._build_filename("A" * 200, None, None)
        # base capped at 80 chars + "_all.txt"
        assert len(result) <= 90

# ---------- file-path delivery ------------------------------------------

@pytest.mark.asyncio
class TestSendFileToUser:

    async def test_transform_entities_invalid_entity_returns_original(self):
        original = [None]
        assert JavaBotClient._transform_entities("text", original) is original

    async def test_small_file_path_sent_as_stream(self, delivery, tmp_path):
        client, requests = delivery
        source = tmp_path / "small.txt"
        source.write_text("small", encoding="utf-8")
        streams = []

        async def record_stream(request):
            for field in request.stream.fields:
                if field.name == "document":
                    streams.append((field.file, field.file.tell()))

        client._http_client.event_hooks["request"].insert(0, record_stream)
        assert not await client._send_file_path_to_user(42, "small", str(source), source.name)
        assert methods(requests) == ["sendDocument"]
        assert parts(requests[0])["document"].get_payload(decode=True) == b"small"
        (handle, initial_offset), = streams
        assert handle.name == str(source) and initial_offset == 0
        assert handle.closed

    @staticmethod
    def large_source(path, full_parts):
        block = b"x" * 4095 + b"\n"
        cap = java_client.TELEGRAM_MAX_FILE_SIZE_BYTES
        with path.open("wb") as stream:
            for _ in range(cap * full_parts // len(block)):
                stream.write(block)
            stream.truncate(full_parts * cap - 2)
            stream.seek(0, os.SEEK_END)
            stream.write("😀".encode())

    @pytest.mark.parametrize("number", [1, 2])
    async def test_only_unconfirmed_parts_sent_with_exact_caption_and_username(self, delivery, tmp_path, number):
        client, requests = delivery
        source = tmp_path / "large.txt"
        self.large_source(source, 1)
        name = client._build_filename("Title", None, None, "strbypass")
        task_id = "split_" + str(number)
        if number == 2:
            await client.delivery_receipt(task_id, "part1_strbypass_all.txt", 77)
        removed = []

        async def remove_in_flight(request):
            path, = tmp_path.glob("tg_part_*.txt")
            removed.append(path)
            path.unlink()

        if number == 1:
            client._http_client.event_hooks["request"].append(remove_in_flight)
        assert not await client._send_file_path_to_user(42, task_id, str(source), name, language="ru")
        assert methods(requests) == ["sendDocument"]
        body = requests[0].content
        assert f'filename="part{number}_strbypass_all.txt"'.encode() in body[:1024]
        assert f"✅ Часть {number}\r\n".encode() in body[:1024]
        assert (len(removed) == 1) is (number == 1)
        if number == 2:
            assert parts(requests[0])["document"].get_payload(decode=True) == "😀".encode()
        else:
            assert len(body) > java_client.TELEGRAM_MAX_FILE_SIZE_BYTES - 2
            assert "😀".encode() not in body
        assert not list(tmp_path.glob("tg_part_*"))

    async def test_three_confirmed_parts_recover_last_message_without_reupload(self, delivery, tmp_path):
        client, requests = delivery
        source = tmp_path / "three.txt"
        self.large_source(source, 2)
        for index in range(1, 4):
            await client.delivery_receipt("three", f"part{index}_three.txt", 90 + index)
        messages = []
        assert await client._send_file_path_to_user(42, "three", str(source), source.name, messages)
        assert messages == [93]
        assert not requests
        assert not list(tmp_path.glob("tg_part_*"))

    @pytest.mark.parametrize("content, limit, expected", [
        ("😀😀😀😀", 5, ["😀"] * 4),
        ("aa😀", 5, ["aa", "😀"]),
        ("😀", 1, ["😀"]),
        ("", 10, []),
        ("line-1\nline-2\nline-3\nline-4\n", 10, ["line-1\nlin", "e-2\nline-3", "\nline-4\n"]),
    ])
    async def test_split_files_keep_utf8_and_exact_order(self, java_api, tmp_path, content, limit, expected):
        source = tmp_path / "utf8.txt"
        source.write_text(content, encoding="utf-8")
        chunks = []
        async for part_path in java_api._split_file_by_size(str(source), limit):
            chunks.append(Path(part_path).read_text(encoding="utf-8"))
            os.unlink(part_path)
        assert chunks == expected
        assert "".join(chunks) == content
        assert not list(tmp_path.glob("tg_part_*"))

    async def test_file_split_exception_cleans_current_part(self, java_api, tmp_path):
        missing = tmp_path / "missing.txt"
        with pytest.raises(FileNotFoundError):
            await anext(java_api._split_file_by_size(str(missing), 10))
        assert not list(tmp_path.glob("tg_part_*"))

    async def test_utf8_char_width_detects_sequence_length(self):
        assert JavaBotClient._utf8_char_width("A".encode("utf-8")[0]) == 1
        assert JavaBotClient._utf8_char_width("é".encode("utf-8")[0]) == 2
        assert JavaBotClient._utf8_char_width("€".encode("utf-8")[0]) == 3
        assert JavaBotClient._utf8_char_width("😀".encode("utf-8")[0]) == 4
        assert JavaBotClient._utf8_char_width(0b1000_0000) == 1

# ---------- _notify_user_failure ----------------------------------------

@pytest.mark.asyncio
class TestNotifyUserFailure:
    async def test_only_confirmed_manual_failure_replaces_progress_card(self, delivery):
        from scheduled_delivery import confirmed_message_ids

        client, requests = delivery
        redis = client.delivery_receipt.__self__.control_redis
        client.bot_rate_redis = redis
        manual = "export_1234567890abcdef"
        subscription = "sub_1234567890abcdef"
        key = "failure_notice:" + manual
        await redis.delete(key, "failure_notice:" + subscription)
        assert not await client.notify_user_failure(42, manual, "failed", language="en")
        assert methods(requests) == ["sendMessage"]
        data = form(requests[0])
        assert data["text"] == "❌ Export failed. Please try again. Task: " + manual
        assert json.loads(data["reply_markup"]) == {"inline_keyboard": [[{
            "text": "Choose period", "callback_data": "range_again:" + manual,
        }]]}
        assert await redis.exists(key) == 0
        assert not await java_client.record_failure_notice(redis, manual, 42, None)
        assert await redis.exists(key) == 0
        ids = confirmed_message_ids(200, {"ok": True, "result": {"message_id": 17}}, 1)
        assert ids == [17]
        assert await java_client.record_failure_notice(redis, subscription, 42, ids[0])
        assert await redis.exists("failure_notice:" + subscription) == 0
        assert await java_client.record_failure_notice(redis, manual, 42, ids[0])
        assert await redis.get(key) == "42"
        assert 86395 <= await redis.ttl(key) <= 86400

    @pytest.mark.parametrize("code,expected", [
        (None, "❌ Не удалось завершить экспорт. Попробуйте снова. Задача: task_1"),
        ("PRIVATE_CHAT_FORBIDDEN", "⛔ Экспорт приватных чатов, личных диалогов и приватных каналов недоступен"),
    ])
    async def test_send_failure_never_exposes_private_details(self, delivery, code, expected, caplog):
        client, requests = delivery
        assert not await client.notify_user_failure(123, "task_1", "Chat not accessible", error_code=code)
        assert methods(requests) == ["sendMessage"]
        assert form(requests[0]) == {"chat_id": "123", "text": expected}
        assert "Failed to notify user 123 about failure" in caplog.text


@pytest.mark.parametrize("status,body", [
    (400, {"ok": True, "result": {"message_id": 15}}),
    (200, {"ok": False, "result": {"message_id": 15}}),
    (200, {"ok": True, "result": {}}),
    (200, {"ok": True, "result": {"message_id": True}}),
    (200, {"ok": True, "result": {"message_id": 0}}),
    (200, {"ok": True, "result": {"message_id": -1}}),
    (200, {"ok": True, "result": {"message_id": "42"}}),
    (200, None),
])
def test_rejected_or_malformed_notice_cannot_confirm_delivery(status, body):
    from scheduled_delivery import confirmed_message_ids

    assert confirmed_message_ids(status, body, 1) is None


@pytest.mark.asyncio
class TestNotifyEmptyExport:
    @pytest.mark.parametrize("task,expected_button", [
        ("export_0123456789abcdef", True), ("sub_0123456789abcdef", False), ("api_job", False),
    ])
    async def test_date_selection_only_for_interactive_exports(self, delivery, task, expected_button):
        client, requests = delivery
        assert not await client.notify_empty_export(123, task, "2026-01-02", "2026-01-03", language="en")
        assert methods(requests) == ["sendMessage"]
        data = form(requests[0])
        assert data["chat_id"] == "123"
        assert "No messages were found" in data["text"]
        assert "2026-01-02" in data["text"] and "2026-01-03" in data["text"]
        if expected_button:
            assert json.loads(data["reply_markup"]) == {"inline_keyboard": [[{
                "text": "Choose period", "callback_data": "range_again:" + task,
            }]]}
        else:
            assert "reply_markup" not in data

    @pytest.mark.parametrize("start,end", [("2026-04-14", "2026-04-15"), (None, None)])
    async def test_localized_period_and_failed_delivery(self, delivery, start, end, caplog):
        client, requests = delivery
        assert not await client.notify_empty_export(123, "task_1", start, end)
        assert methods(requests) == ["sendMessage"]
        data = form(requests[0])
        assert data["chat_id"] == "123"
        assert "не найдено" in data["text"] and "Export failed" not in data["text"]
        if start:
            assert start in data["text"] and end in data["text"]
        else:
            assert "выбранный период" not in data["text"]
        assert "Failed to notify user 123 about empty export" in caplog.text


class TestFormatPeriod:

    def test_both_dates(self):
        assert JavaBotClient._format_period("2026-04-14", "2026-04-15") == (
            "период 2026-04-14 — 2026-04-15"
        )

    def test_both_dates_with_time_suffix_is_truncated_to_day(self):
        # from_date/to_date прилетают в ISO с временем — показываем только день.
        assert JavaBotClient._format_period(
            "2026-04-14T00:00:00", "2026-04-15T23:59:59"
        ) == "период 2026-04-14 — 2026-04-15"

    def test_only_from_date(self):
        assert JavaBotClient._format_period("2026-04-14", None) == (
            "период с 2026-04-14"
        )

    def test_only_to_date(self):
        assert JavaBotClient._format_period(None, "2026-04-15") == (
            "период до 2026-04-15"
        )

    def test_no_dates_returns_none(self):
        # None сигнализирует notify_empty_export использовать укороченный текст
        # без префикса «За выбранный период».
        assert JavaBotClient._format_period(None, None) is None

# ---------- update_queue_position ---------------------------------------

@pytest.mark.asyncio
class TestUpdateQueuePosition:
    @pytest.mark.parametrize("position,expected", [
        (2, "🕐 Вы в очереди: позиция 2/5. Ожидайте..."),
        (0, "⏳ Ваш экспорт начался..."),
    ])
    async def test_queue_edit_keeps_task_specific_cancel_button(self, delivery, position, expected, caplog):
        client, requests = delivery
        with caplog.at_level("DEBUG", logger=java_client.__name__):
            await client.update_queue_position(
                123, 456, position, 5, task_id="export_abc", cancel_button_text="Cancel export", language="ru",
            )
        assert methods(requests) == ["editMessageText"]
        data = form(requests[0])
        assert json.loads(data.pop("reply_markup")) == {"inline_keyboard": [[{
            "text": "Cancel export", "callback_data": "cancel_export:export_abc",
        }]]}
        assert data == {"chat_id": "123", "message_id": "456", "text": expected}
        assert "Failed to update queue position:" in caplog.text

    async def test_worker_queue_edit_uses_authenticated_java_route(self, delivery, real_java_service, caplog):
        client, requests = delivery
        statuses = TestUploadFileToJava.observe_responses(client)
        with caplog.at_level("DEBUG", logger=java_client.__name__):
            await client.update_queue_position(
                123, 456, 2, 5, task_id="export_abc", cancel_button_text="Cancel export", bot_user_id=42,
            )
        assert [r.url.path for r in requests] == ["/api/worker/queue-position"]
        assert requests[0].headers["X-API-Key"] == real_java_service[1]
        assert form(requests[0]) == {
            "taskId": "export_abc", "userId": "42", "chatId": "123", "messageId": "456",
            "position": "2", "total": "5", "cancelButtonText": "Cancel export",
        }
        assert statuses == [503]  # No bot is registered in the Java process.
        assert "Failed to update queue position through Java" in caplog.text


@pytest.mark.asyncio
class TestProgressTracker:

    async def test_cancel_requested_suppresses_late_progress_edits(self):
        client = AsyncMock()
        client.send_progress_update = AsyncMock(return_value=777)
        cancelled_fn = AsyncMock(return_value=True)
        tracker = ProgressTracker(
            client=client,
            user_chat_id=123,
            task_id="export_abc",
            progress_message_id=777,
            cancel_button_text="Cancel export",
            cancelled_fn=cancelled_fn,
        )

        await tracker.start(total=100)

        cancelled_fn.assert_awaited_once()
        client.send_progress_update.assert_not_awaited()
        assert tracker.message_id == 777

    async def test_tracker_edits_saved_queue_message_with_cancel_button(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))
            tracker = client.create_progress_tracker(
                123, "export_abc", progress_message_id=456,
                cancel_button_text="Cancel export",
            )

            await tracker.start(total=100)

            url = client._http_client.post.call_args.args[0]
            data = client._http_client.post.call_args.kwargs["data"]
            markup = json.loads(data["reply_markup"])
            assert "editMessageText" in url
            assert data["message_id"] == 456
            assert tracker.message_id == 456
            assert markup["inline_keyboard"][0][0]["callback_data"] == "cancel_export:export_abc"
            await tracker.seed(100)
            cached = client._http_client.post.call_args.kwargs["data"]
            assert "100%" not in cached["text"]
            assert "cancel_export:export_abc" in cached["reply_markup"]
            await tracker.finalize(100)
            final = client._http_client.post.call_args.kwargs["data"]
            assert final["message_id"] == 456
            assert "100%" in final["text"]
            assert "reply_markup" not in final
        finally:
            p.stop()

    async def test_send_progress_update_clamps_over_100_percent(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))

            await client.send_progress_update(
                user_chat_id=123,
                task_id="task_1",
                message_count=253432,
                total=244143,
                started=False,
            )

            text = client._http_client.post.call_args[1]["data"]["text"]
            assert "100%" in text
            assert "103%" not in text
            assert "253432" not in text
            assert "244143" in text
            assert text.count("244143") == 2
        finally:
            p.stop()

    async def test_build_progress_bar_clamps_filled(self):
        # Static method — can be called without an instance.
        # Метод async просто чтобы попасть под класс-уровневую @pytest.mark.asyncio;
        # сам _build_progress_bar — sync.
        assert JavaBotClient._build_progress_bar(50) == "▓▓▓▓▓░░░░░"
        assert JavaBotClient._build_progress_bar(100) == "▓▓▓▓▓▓▓▓▓▓"
        assert JavaBotClient._build_progress_bar(110) == "▓▓▓▓▓▓▓▓▓▓"

    async def test_finalize_keeps_known_total_if_lower_than_count(self):
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock(return_value=None)

        tracker = ProgressTracker(
            client=mock_java_client,
            user_chat_id=123,
            task_id="task_1",
        )

        # Simulate Telegram undercount: estimated total=100, actual=110
        await tracker.start(total=100)
        await tracker.finalize(count=110)

        last_call = mock_java_client.send_progress_update.call_args_list[-1]
        assert last_call.args[2] == 110
        assert last_call.args[3] == 100

    async def test_seed_keeps_telegram_total_when_cache_count_is_higher(self):
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock(return_value=777)

        tracker = ProgressTracker(
            client=mock_java_client,
            user_chat_id=123,
            task_id="task_1",
        )

        await tracker.start(total=344355)
        await tracker.seed(cached_count=389129)

        seed_call = mock_java_client.send_progress_update.call_args_list[-1]
        assert seed_call.args[2] == 389129
        assert seed_call.args[3] == 344355

    async def test_raise_total_to_observed_logs_once_and_updates_total(self, caplog):
        mock_java_client = AsyncMock()
        tracker = ProgressTracker(
            client=mock_java_client,
            user_chat_id=123,
            task_id="task_1",
        )
        tracker._total = 100

        with caplog.at_level("INFO", logger="java_client"):
            tracker._raise_total_to_observed(110)
            tracker._raise_total_to_observed(120)

        assert tracker._total == 120
        assert caplog.text.count("Progress total estimate adjusted") == 1

    async def test_track_after_cached_seed_does_not_raise_telegram_total(self):
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock(return_value=777)

        tracker = ProgressTracker(
            client=mock_java_client,
            user_chat_id=123,
            task_id="task_1",
        )

        await tracker.start(total=353873)
        await tracker.seed(cached_count=400283)
        await tracker.track(400284)

        assert tracker._total == 353873

    async def test_cached_count_above_total_displays_capped_numerator(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))

            await client.send_progress_update(
                user_chat_id=123,
                task_id="task_1",
                message_count=400283,
                total=353873,
            )

            text = client._http_client.post.call_args[1]["data"]["text"]
            assert "100%" in text
            assert "400283" not in text
            assert "353873 из 353873" in text
        finally:
            p.stop()

    async def test_set_total_then_seed_displays_cached_count_against_chat_total(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(
                return_value=MagicMock(
                    status_code=200,
                    json=lambda: {"result": {"message_id": 777}},
                )
            )
            tracker = ProgressTracker(
                client=client,
                user_chat_id=123,
                task_id="task_1",
            )

            await tracker.start()
            await tracker.set_total(400500)
            await tracker.seed(cached_count=400283)

            text = client._http_client.post.call_args[1]["data"]["text"]
            assert "400283" in text
            assert "400500" in text
            assert text.count("400283") == 1
        finally:
            p.stop()

    async def test_finalize_after_cached_seed_keeps_original_total(self):
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock(return_value=None)

        tracker = ProgressTracker(
            client=mock_java_client,
            user_chat_id=123,
            task_id="task_1",
        )

        await tracker.start(total=None)
        await tracker.set_total(400500)
        await tracker.seed(cached_count=400283)
        await tracker.finalize(count=400500)

        last_call = mock_java_client.send_progress_update.call_args_list[-1]
        assert last_call.args[2] == 400500
        assert last_call.args[3] == 400500

    async def test_send_progress_update_with_zero_total_shows_progress_bar(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))

            await client.send_progress_update(
                user_chat_id=123,
                task_id="task_1",
                message_count=0,
                total=0,
                started=True,
            )

            data = client._http_client.post.call_args[1]["data"]
            assert "0%" in data["text"]
            assert "(0 из 0)" in data["text"]
        finally:
            p.stop()

    async def test_set_total_updates_existing_progress_message(self):
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock(side_effect=[777, 777])

        tracker = ProgressTracker(
            client=mock_java_client,
            user_chat_id=123,
            task_id="task_1",
        )

        await tracker.start()
        await tracker.set_total(42)

        assert mock_java_client.send_progress_update.call_count == 2
        # set_total passes message_count / total / progress_message_id as kwargs
        second_call = mock_java_client.send_progress_update.call_args_list[1]
        assert second_call.kwargs["message_count"] == 0
        assert second_call.kwargs["total"] == 42
        assert second_call.kwargs["progress_message_id"] == 777

    async def test_set_total_none_fallback_to_started_message(self):
        # REGRESSION: при total=None (Telegram не смог посчитать) раньше был silent
        # return → пользователь застревал на "🔢 Определяю количество сообщений..."
        # до конца экспорта. Теперь редактируем на started=True.
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock(side_effect=[777, 777])

        tracker = ProgressTracker(
            client=mock_java_client,
            user_chat_id=123,
            task_id="task_1",
        )

        await tracker.start()
        await tracker.set_total(None)

        assert mock_java_client.send_progress_update.call_count == 2
        second_call = mock_java_client.send_progress_update.call_args_list[1]
        assert second_call.kwargs["started"] is True
        assert second_call.kwargs.get("total") is None
        assert second_call.kwargs["progress_message_id"] == 777

    async def test_send_progress_update_includes_topic_name(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(
                return_value=MagicMock(status_code=200, json=lambda: {"result": {"message_id": 1}})
            )

            await client.send_progress_update(
                user_chat_id=123,
                task_id="task_1",
                message_count=50,
                total=100,
                topic_name="Обход блокировок",
            )

            text = client._http_client.post.call_args[1]["data"]["text"]
            assert "Топик: Обход блокировок" in text
            assert "50%" in text
        finally:
            p.stop()

    async def test_send_progress_update_no_topic_name_no_suffix(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(
                return_value=MagicMock(status_code=200, json=lambda: {"result": {"message_id": 1}})
            )

            await client.send_progress_update(
                user_chat_id=123,
                task_id="task_1",
                message_count=50,
                total=100,
            )

            text = client._http_client.post.call_args[1]["data"]["text"]
            assert "Топик:" not in text
        finally:
            p.stop()

    async def test_progress_tracker_with_topic_name_passes_to_all_updates(self):
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock(return_value=12345)

        tracker = ProgressTracker(
            client=mock_java_client,
            user_chat_id=123,
            task_id="task_1",
            topic_name="Тестовый топик",
        )

        await tracker.start(total=100)
        await tracker.set_total(200)
        await tracker.finalize(count=200)

        for call in mock_java_client.send_progress_update.call_args_list:
            assert call.kwargs.get("topic_name") == "Тестовый топик"

    async def test_progress_tracker_without_topic_name(self):
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock(return_value=12345)

        tracker = ProgressTracker(
            client=mock_java_client,
            user_chat_id=123,
            task_id="task_1",
        )

        await tracker.start(total=100)
        await tracker.finalize(count=100)

        for call in mock_java_client.send_progress_update.call_args_list:
            assert call.kwargs.get("topic_name") is None

    async def test_counting_noop_before_start(self):
        # Без message_id (start не вызывался) — counting() не должен слать API call.
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock()
        tracker = ProgressTracker(mock_java_client, 123, "task_1")
        await tracker.counting()
        mock_java_client.send_progress_update.assert_not_called()

    async def test_counting_edits_existing_message(self):
        mock_java_client = AsyncMock()
        mock_java_client.send_progress_update = AsyncMock(side_effect=[777, None])
        tracker = ProgressTracker(mock_java_client, 123, "task_1", topic_name="T")
        await tracker.start()
        await tracker.counting()

        second = mock_java_client.send_progress_update.call_args_list[1]
        assert second.kwargs["counting"] is True
        assert second.kwargs["progress_message_id"] == 777
        assert second.kwargs["topic_name"] == "T"
        assert second.kwargs["message_count"] == 0

    async def test_send_progress_update_counting_flag_text(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))
            await client.send_progress_update(
                user_chat_id=123, task_id="task_1",
                message_count=0, counting=True, progress_message_id=777,
            )
            text = client._http_client.post.call_args[1]["data"]["text"]
            assert "Определяю количество сообщений" in text
        finally:
            p.stop()

    async def test_create_progress_tracker_with_topic_name(self):
        client = JavaBotClient()
        try:
            tracker = client.create_progress_tracker(123, "task_1", topic_name="Мой топик")
            assert tracker._topic_name == "Мой топик"
        finally:
            await client.aclose()


# ======================================================================
# Hotfix @durov: вторая линия защиты от пустого документа
# ======================================================================
# actual_count > 0 (напр. 1 служебное сообщение — pin/join), но Java
# отфильтровала всё в пустой/whitespace текст. Telegram Bot API отклоняет
# пустой sendDocument → 400 Bad Request. Ожидаемое поведение: перехватываем
# ДО попытки отправки, шлём notify_empty_export, return True (не False).

@pytest.mark.asyncio
class TestEmptyCleanedTextFromJava:

    async def test_java_returns_empty_string_triggers_notify_not_senddocument(self):
        client, p = _make_client()
        try:
            messages = [ExportedMessage(id=1, type="message", date="2025-01-01T00:00:00", text="/pin")]
            with patch.object(client, "_stream_to_temp_json", new_callable=AsyncMock) as mock_stream, \
                 patch.object(client, "_upload_file_to_java", new_callable=AsyncMock) as mock_upload, \
                 patch.object(client, "_send_file_path_to_user", new_callable=AsyncMock) as mock_send, \
                 patch.object(client, "notify_empty_export", new_callable=AsyncMock) as mock_notify_empty, \
                 patch.object(client, "notify_user_failure", new_callable=AsyncMock) as mock_notify_fail:
                mock_notify_empty.return_value = True
                mock_stream.return_value = _make_temp_json()
                cleaned_path = _make_temp_text("")
                mock_upload.return_value = cleaned_path

                result = await client.send_response(SendResponsePayload(
                    task_id="durov_bug",
                    status="completed",
                    messages=messages,
                    actual_count=1,
                    user_chat_id=555,
                    from_date="2025-01-01T00:00:00",
                    to_date="2025-12-31T23:59:59",
                ))

            assert result is True, "Пустой результат — это не ошибка, а нулевой выхлоп"
            mock_notify_empty.assert_called_once()
            mock_send.assert_not_called(), "sendDocument НЕ должен вызываться с пустым текстом"
            mock_notify_fail.assert_not_called(), "Это не failure — не шлём 'Ошибка'"
            assert not os.path.exists(cleaned_path)
        finally:
            p.stop()

    async def test_java_returns_whitespace_only_treated_as_empty(self):
        """Whitespace-only тоже запрещён Telegram-ом для sendDocument."""
        client, p = _make_client()
        try:
            messages = [ExportedMessage(id=1, type="message", date="2025-01-01T00:00:00", text="x")]
            with patch.object(client, "_stream_to_temp_json", new_callable=AsyncMock) as mock_stream, \
                 patch.object(client, "_upload_file_to_java", new_callable=AsyncMock) as mock_upload, \
                 patch.object(client, "_send_file_path_to_user", new_callable=AsyncMock) as mock_send, \
                 patch.object(client, "notify_empty_export", new_callable=AsyncMock) as mock_notify_empty:
                mock_notify_empty.return_value = True
                mock_stream.return_value = _make_temp_json()
                cleaned_path = _make_temp_text("   \n\t  \n  ")
                mock_upload.return_value = cleaned_path

                result = await client.send_response(SendResponsePayload(
                    task_id="t1", status="completed", messages=messages,
                    actual_count=2, user_chat_id=1,
                ))

            assert result is True
            mock_notify_empty.assert_called_once()
            mock_send.assert_not_called()
            assert not os.path.exists(cleaned_path)
        finally:
            p.stop()

    async def test_invisible_unicode_treated_as_empty(self):
        """BOM, zero-width space, format-символы → пустой документ для юзера.
        Не ловится простым strip() — только через unicodedata.category."""
        client, p = _make_client()
        try:
            messages = [ExportedMessage(id=1, type="message", date="2025-01-01T00:00:00", text="x")]
            with patch.object(client, "_stream_to_temp_json", new_callable=AsyncMock) as mock_stream, \
                 patch.object(client, "_upload_file_to_java", new_callable=AsyncMock) as mock_upload, \
                 patch.object(client, "_send_file_path_to_user", new_callable=AsyncMock) as mock_send, \
                 patch.object(client, "notify_empty_export", new_callable=AsyncMock) as mock_notify_empty:
                mock_notify_empty.return_value = True
                mock_stream.return_value = _make_temp_json()
                cleaned_path = _make_temp_text("\ufeff\u200b\u200d\u00a0 \n")
                mock_upload.return_value = cleaned_path

                result = await client.send_response(SendResponsePayload(
                    task_id="t1", status="completed", messages=messages,
                    actual_count=1, user_chat_id=1,
                ))

            assert result is True
            mock_notify_empty.assert_called_once()
            mock_send.assert_not_called()
            assert not os.path.exists(cleaned_path)
        finally:
            p.stop()

    async def test_java_returns_non_empty_still_uploads_document(self):
        """Регрессия: нормальный путь не сломан защитой от пустоты."""
        client, p = _make_client()
        try:
            messages = [ExportedMessage(id=1, type="message", date="2025-01-01T00:00:00", text="hi")]
            with patch.object(client, "_stream_to_temp_json", new_callable=AsyncMock) as mock_stream, \
                 patch.object(client, "_upload_file_to_java", new_callable=AsyncMock) as mock_upload, \
                 patch.object(client, "_send_file_path_to_user", new_callable=AsyncMock) as mock_send, \
                 patch.object(client, "notify_empty_export", new_callable=AsyncMock) as mock_notify_empty:
                mock_stream.return_value = _make_temp_json()
                cleaned_path = _make_temp_text("Hello, world!")
                mock_upload.return_value = cleaned_path
                mock_send.return_value = True

                result = await client.send_response(SendResponsePayload(
                    task_id="t1", status="completed", messages=messages,
                    actual_count=1, user_chat_id=1, chat_title="Chat",
                ))

            assert result is True
            mock_send.assert_called_once()
            mock_notify_empty.assert_not_called()
            assert not os.path.exists(cleaned_path)
        finally:
            p.stop()

    async def test_empty_cleaned_text_no_user_chat_id_still_returns_true(self):
        """Без user_chat_id нечего уведомлять, но и падать не должны."""
        client, p = _make_client()
        try:
            messages = [ExportedMessage(id=1, type="message", date="2025-01-01T00:00:00", text="x")]
            with patch.object(client, "_stream_to_temp_json", new_callable=AsyncMock) as mock_stream, \
                 patch.object(client, "_upload_file_to_java", new_callable=AsyncMock) as mock_upload, \
                 patch.object(client, "notify_empty_export", new_callable=AsyncMock) as mock_notify_empty:
                mock_stream.return_value = _make_temp_json()
                cleaned_path = _make_temp_text("")
                mock_upload.return_value = cleaned_path

                result = await client.send_response(SendResponsePayload(
                    task_id="t1", status="completed", messages=messages,
                    actual_count=1, user_chat_id=None,
                ))

            assert result is True
            mock_notify_empty.assert_not_called()
            assert not os.path.exists(cleaned_path)
        finally:
            p.stop()


class TestSafeErr:

    def test_redacts_bot_token_in_url(self):
        e = Exception(
            "Request failed for URL https://api.telegram.org/bot123456:ABC-DEF1234/sendDocument"
        )
        result = _safe_err(e)
        assert "123456:ABC-DEF1234" not in result
        assert "/bot<REDACTED>/" in result

    def test_no_token_url_unchanged(self):
        e = Exception("Connection refused")
        result = _safe_err(e)
        assert result == "Connection refused"

    def test_redacts_multiple_token_occurrences(self):
        e = Exception(
            "Failed https://api.telegram.org/bot111:AAA/sendMessage "
            "and https://api.telegram.org/bot222:BBB/editMessageText"
        )
        result = _safe_err(e)
        assert "111:AAA" not in result
        assert "222:BBB" not in result
        assert result.count("/bot<REDACTED>/") == 2

    def test_returns_string(self):
        e = RuntimeError("some error")
        assert isinstance(_safe_err(e), str)


class TestHttpxLoggingRedaction:

    def test_httpx_logger_redacts_bot_token_url(self, caplog):
        import logging

        java_client.configure_httpx_logging()
        httpx_logger = logging.getLogger("httpx")

        with caplog.at_level(logging.WARNING, logger="httpx"):
            httpx_logger.warning(
                "HTTP Request: POST https://api.telegram.org/bot123456:SECRET/sendDocument"
            )

        joined = "\n".join(r.getMessage() for r in caplog.records)
        assert "123456:SECRET" not in joined
        assert "/bot<REDACTED>/" in joined

    def test_httpcore_child_logger_redacts_bot_token_url(self, caplog):
        import logging

        java_client.configure_httpx_logging()
        httpcore_logger = logging.getLogger("httpcore.connection")

        with caplog.at_level(logging.WARNING, logger="httpcore.connection"):
            httpcore_logger.warning(
                "HTTP Request: POST https://api.telegram.org/bot123456:SECRET/sendDocument"
            )

        joined = "\n".join(r.getMessage() for r in caplog.records)
        assert "123456:SECRET" not in joined
        assert "/bot<REDACTED>/" in joined

@pytest.mark.parametrize(("complete", "expected"), [(False, "chat_7d.txt"), (True, "chat_all.txt")])
def test_requested_week_is_only_promoted_when_complete(complete, expected):
    assert JavaBotClient._build_filename(
        None, "2026-12-02", "2026-12-08", "chat",
        period_preset="7d", complete_history=complete,
    ) == expected


@pytest.mark.asyncio
async def test_confirmed_telegram_upload_survives_receipt_storage_failure():
    import io
    import httpx

    client = JavaBotClient()
    post = AsyncMock(return_value=httpx.Response(200, json={"ok": True, "result": {"message_id": 123}}))
    client.delivery_receipt = AsyncMock(side_effect=RuntimeError("Redis unavailable"))
    try:
        with patch.object(client._http_client, "post", post):
            assert await client._send_single_file(42, "export_test", io.BytesIO(b"ok"), "out.txt", "done")
        client.delivery_receipt.assert_awaited_once_with("export_test", "out.txt", 123)
    finally:
        await client.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize(("from_date", "to_date", "complete", "expected"), [
    ("2025-01-01", "2025-01-07", True, "Экспорт за 7 дней (2025-01-01 — 2025-01-07 UTC). В файл вошла вся доступная история."),
    (None, None, False, "Экспорт за 7 дней"),
])
async def test_quick_export_caption_is_forwarded(monkeypatch, from_date, to_date, complete, expected):
    from types import SimpleNamespace

    monkeypatch.delenv("AI_ANALYSIS_ENABLED", raising=False)
    client = JavaBotClient()
    payload = SimpleNamespace(
        user_id=42, user_chat_id=42, task_id="quick", period_preset="7d",
        complete_history=complete, from_date=from_date, to_date=to_date,
    )
    try:
        with patch.object(client, "_send_file_path_to_user", AsyncMock(return_value=True)) as send:
            assert await client._deliver_export(payload, "/tmp/example", "out.txt")
            send.assert_awaited_once_with(42, "quick", "/tmp/example", filename="out.txt", export_caption=expected)
    finally:
        await client.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("body", [
    b"{}", b'{"ok":', b'{"ok":false,"result":{"message_id":111}}',
    b'{"ok":true,"result":{"message_id":0}}', b'{"ok":true,"result":{"message_id":true}}',
])
async def test_invalid_bot_api_receipt_neither_confirms_nor_replays_document(body):
    import io
    import httpx

    client = JavaBotClient()
    client.delivery_receipt = AsyncMock()
    ids = [99]
    post = AsyncMock(return_value=httpx.Response(200, content=body))
    try:
        with patch.object(client._http_client, "post", post):
            confirmed = await client._send_single_file(42, "job", io.BytesIO(b"x"), "out.txt", "done", ids)
        post.assert_awaited_once()
        assert not confirmed
        assert not ids
        client.delivery_receipt.assert_not_awaited()
    finally:
        await client.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("kind", ["subscription", "empty", "failure"])
async def test_invalid_bot_api_notice_receipt_is_not_accepted_or_replayed(kind):
    import httpx

    client = JavaBotClient()
    post = AsyncMock(return_value=httpx.Response(200, json={"ok": False}))
    try:
        with patch.object(client._http_client, "post", post):
            if kind == "subscription":
                confirmed = await client.notify_subscription_empty(42, "@channel", None, None)
            elif kind == "empty":
                confirmed = await client.notify_empty_export(42, "job", None, None)
            else:
                confirmed = await client.notify_user_failure(42, "job", "not available")
        post.assert_awaited_once()
        assert not confirmed
    finally:
        await client.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("kind", ["document", "notice"])
@pytest.mark.parametrize("envelope", [{}, {"ok": True}, {"ok": False, "error_code": 500},
                                    {"ok": False, "error_code": 429, "result": {"message_id": 23}}])
async def test_ambiguous_429_never_resends_a_manual_document_or_terminal_notice(kind, envelope):
    import io
    import httpx

    response = httpx.Response(429, json={**envelope, "parameters": {"retry_after": 1}})
    client = JavaBotClient()
    try:
        with patch.object(client._http_client, "post", AsyncMock(return_value=response)) as post, \
                patch("java_client.asyncio.sleep", new_callable=AsyncMock):
            if kind == "document":
                assert not await client._send_single_file(42, "job", io.BytesIO(b"export"), "export.txt", "")
            else:
                assert not await client.notify_empty_export(42, "job", None, None)
            post.assert_awaited_once()
    finally:
        await client.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("retry_after,retries", [(2, 1), (600, 0), ("bad", 0)])
async def test_send_document_retries_only_explicit_short_telegram_rate_limit(retry_after, retries, monkeypatch):
    import io
    import httpx

    client = JavaBotClient()
    monkeypatch.setattr("java_client.time", MagicMock(monotonic=lambda: 42.0))
    responses = [httpx.Response(429, json={"ok": False, "error_code": 429, "parameters": {"retry_after": retry_after}})]
    if retries:
        responses.append(httpx.Response(200, json={"ok": True, "result": {"message_id": 321}}))
    post = AsyncMock(side_effect=responses)
    sent = []
    try:
        with patch.object(client._http_client, "post", post), patch("java_client.asyncio.sleep", new_callable=AsyncMock) as sleep:
            assert await client._send_single_file(1, "task", io.BytesIO(b"export"), "export.txt", "", sent) is bool(retries)
        assert post.await_count == 1 + retries
        if retries:
            sleep.assert_awaited_once_with(retry_after)
            assert sent == [321]
        else:
            sleep.assert_not_awaited()
    finally:
        await client.aclose()


@pytest.mark.asyncio
async def test_first_known_progress_waits_for_one_busy_chat_slot_on_original_message():
    client, settings_patch = _make_client()
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.side_effect = [0, 80, 0]
    client._http_client.post.return_value = MagicMock(status_code=200)
    try:
        tracker = ProgressTracker(client, 42, "fixture", progress_message_id=5, language="en")
        await tracker.start()
        await tracker.set_total(558)
        assert client.bot_rate_redis.eval.await_count == 3
        assert all(call.args[-1] == "background" for call in client.bot_rate_redis.eval.await_args_list)
        posts = client._http_client.post.await_args_list
        assert len(posts) == 2
        assert all(call.args[0].endswith("/editMessageText") for call in posts)
        assert posts[-1].kwargs["data"]["message_id"] == 5
        assert "0%" in posts[-1].kwargs["data"]["text"]
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_fast_cached_export_replaces_initial_zero_with_final_bar_before_file():
    client, settings_patch = _make_client()
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.side_effect = [0, 75, 0]
    client._http_client.post.return_value = MagicMock(status_code=200)
    try:
        tracker = ProgressTracker(client, 42, "fixture", progress_message_id=5, language="en")
        await tracker.start(total=558)
        await tracker.finalize(558)
        assert client.bot_rate_redis.eval.await_count == 3
        posts = client._http_client.post.await_args_list
        assert [p.kwargs["data"]["message_id"] for p in posts] == [5, 5]
        assert "100%" in posts[-1].kwargs["data"]["text"]
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_cancel_while_waiting_for_first_progress_bar_never_edits_task_message():
    client, settings_patch = _make_client()
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.side_effect = [80, 0]
    cancelled = AsyncMock(side_effect=[False, True])
    try:
        tracker = ProgressTracker(client, 42, "fixture", progress_message_id=5, cancelled_fn=cancelled)
        await tracker.start(total=558)
        assert tracker.message_id == 5
        assert cancelled.await_count == 2
        client._http_client.post.assert_not_awaited()
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_progress_start_preserves_existing_message_when_edit_fails():
    client = MagicMock()
    client.send_progress_update = AsyncMock(return_value=None)
    tracker = ProgressTracker(client, 1, "task", progress_message_id=123)

    await tracker.start()

    assert tracker.message_id == 123

@pytest.mark.asyncio
async def test_multipart_limit_rejects_oversized_export_before_upload(tmp_path):
    path = tmp_path / "large.txt"
    path.write_bytes(b"x" * 201)
    client = JavaBotClient()
    try:
        with patch("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 10), patch.object(
            client, "_send_single_file", new_callable=AsyncMock
        ) as send:
            assert not await client._send_file_path_to_user(1, "task", path, "large.txt")
            send.assert_not_awaited()
    finally:
        await client.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("kind,attempts", [("missing_delay", 1), ("repeated_429", 3), ("read_timeout", 1)])
async def test_document_upload_does_not_repeat_an_ambiguous_or_exhausted_request(kind, attempts):
    import io
    import httpx

    client = JavaBotClient()
    post = AsyncMock()
    if kind == "read_timeout":
        post.side_effect = httpx.ReadTimeout("The response may have been lost")
    else:
        response = {} if kind == "missing_delay" else {"ok": False, "error_code": 429, "parameters": {"retry_after": 1}}
        post.return_value = httpx.Response(429, json=response)
    try:
        with patch.object(client._http_client, "post", post), patch("java_client.asyncio.sleep", new_callable=AsyncMock) as sleep:
            assert not await client._send_single_file(1, "task", io.BytesIO(b"data"), "file.txt", "")
        assert post.await_count == attempts
        assert sleep.await_count == attempts - 1
    finally:
        await client.aclose()


@pytest.mark.asyncio
async def test_file_splitter_never_sends_part_21(tmp_path):
    original = tmp_path / "source.txt"
    original.write_bytes(b"a" * 20)
    client = JavaBotClient()

    async def many_small_parts(*args, **kwargs):
        for part in range(21):
            path = tmp_path / f"part-{part}.txt"
            path.write_bytes(b"a")
            yield path

    try:
        with patch("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 10), patch.object(
            client, "_split_file_by_size", many_small_parts
        ), patch.object(
            client, "_send_single_file", new_callable=AsyncMock, return_value=True
        ) as send:
            assert not await client._send_file_path_to_user(1, "task", original, "out.txt")
        assert send.await_count == 20
        assert not list(tmp_path.glob("part-*.txt"))
    finally:
        await client.aclose()


@pytest.mark.asyncio
async def test_linked_json_staging_refuses_full_disk_before_writing(tmp_path):
    client, settings_patch = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
    try:
        with patch.object(client, "_has_free_disk_for_write", return_value=False):
            with pytest.raises(OSError, match="Not enough free disk space"):
                await client._stream_to_temp_json([], 0, preserve_links=True)
        assert not list(tmp_path.iterdir())
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_linked_json_staging_rechecks_reserve_in_long_stream(tmp_path):
    client, settings_patch = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
    try:
        message = ExportedMessage(id=1, date="2025-01-01T00:00:00", text="sample")
        with patch("java_client._DISK_FREE_CHECK_INTERVAL_BYTES", 1), patch.object(
            client, "_has_free_disk_for_write", side_effect=[True, True, False]
        ) as free:
            with pytest.raises(OSError, match="exhausted the disk reserve"):
                await client._stream_to_temp_json([message, message], 2, preserve_links=True)
        assert free.call_count == 3
        assert not list(tmp_path.iterdir())
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_queue_position_failure_through_java_is_best_effort():
    client, settings_patch = _make_client()
    try:
        client._http_client.post.side_effect = TimeoutError("test Java outage")
        await client.update_queue_position(
            9, 3, 5, 6, task_id="queue-test", bot_user_id=42, position_bucket="2-5"
        )
        call = client._http_client.post.await_args
        assert call.args[0].endswith("/api/worker/queue-position")
        assert call.kwargs["data"]["taskId"] == "queue-test"
        assert call.kwargs["data"]["positionBucket"] == "2-5"
        assert "cancelButtonText" not in call.kwargs["data"]
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_bot_api_slot_shares_redis_keys_and_leaves_java_calls_alone():
    from pathlib import Path

    client, settings_patch = _make_client()
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.side_effect = [20, 0, 0]
    try:
        with patch("java_client.asyncio.sleep", new_callable=AsyncMock) as sleep:
            telegram = "https://api.telegram.org/botsynthetic/sendMessage"
            await client._post(telegram, data={"chat_id": 42})
            await client._post(telegram, json={"chat_id": 42})
            await client._post("http://java-bot:8080/api/convert", data={"chat_id": 42})
        sleep.assert_awaited_once_with(.02)
        assert [args.args[1:] for args in client.bot_rate_redis.eval.await_args_list] == [
            (2, "{tec-bot-api}:global", "{tec-bot-api}:chat:42")
        ] * 3
        expected = Path(__file__).resolve().parents[2] / "src/main/resources/redis/bot-api-slot.lua"
        assert client.bot_rate_redis.eval.await_args.args[0].encode("utf-8") == expected.read_bytes()
        assert client._http_client.post.await_count == 3
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
@pytest.mark.parametrize("delay", [0, 200, None])
async def test_bot_api_background_admission_is_shared_and_never_queues(delay):
    import httpx
    from redis.exceptions import ConnectionError

    client, settings_patch = _make_client()
    client.bot_rate_redis = AsyncMock()
    if delay is None:
        client.bot_rate_redis.eval.side_effect = ConnectionError("synthetic")
    else:
        client.bot_rate_redis.eval.return_value = delay
    try:
        def post():
            return client._post("https://api.telegram.org/botsynthetic/editMessageText",
                                data={"chat_id": 42}, _background=True)
        if delay == 0:
            await post()
            client._http_client.post.assert_awaited_once()
        else:
            with pytest.raises(httpx.PoolTimeout):
                await post()
            client._http_client.post.assert_not_awaited()
        assert client.bot_rate_redis.eval.await_args.args[1:] == (
            3, "{tec-bot-api}:global", "{tec-bot-api}:chat:42", "{tec-bot-api}:background", "background",
        )
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
@pytest.mark.parametrize("outage", [True, False])
async def test_bot_api_slot_only_fails_open_for_redis_outage(outage):
    import httpx
    from redis.exceptions import ConnectionError

    client, settings_patch = _make_client()
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.side_effect = ConnectionError("synthetic") if outage else TimeoutError()
    try:
        if outage:
            await client._post("https://api.telegram.org/botsynthetic/sendMessage")
            client._http_client.post.assert_awaited_once()
        else:
            with pytest.raises(httpx.PoolTimeout):
                await client._post("https://api.telegram.org/botsynthetic/sendMessage")
            client._http_client.post.assert_not_awaited()
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_terminal_send_message_retries_explicit_429_once_after_readmission():
    client, settings_patch = _make_client()
    client.bot_rate_redis = AsyncMock()
    client.bot_rate_redis.eval.return_value = 0
    throttled = MagicMock(status_code=429)
    throttled.json.return_value = {"ok": False, "error_code": 429, "parameters": {"retry_after": 60}}
    delivered = MagicMock(status_code=200)
    client._http_client.post.side_effect = [throttled, delivered]
    try:
        with patch("java_client.asyncio.sleep", new_callable=AsyncMock) as sleep:
            result = await client._post(
                "https://api.telegram.org/botsynthetic/sendMessage",
                data={"chat_id": 42}, _terminal_message=True,
            )
        assert result is delivered
        sleep.assert_awaited_once_with(60)
        assert client._http_client.post.await_count == 2
        assert client.bot_rate_redis.eval.await_count == 2
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
@pytest.mark.parametrize("body", [None, {"parameters": {"retry_after": 61}},
                                  {"parameters": {"retry_after": "7"}}])
async def test_terminal_send_message_does_not_retry_unusable_rate_limit_delay(body):
    client, settings_patch = _make_client()
    try:
        response = MagicMock(status_code=429)
        if body is None:
            response.json.side_effect = ValueError("not a JSON response")
        else:
            response.json.return_value = {"ok": False, "error_code": 429, **body}
        client._http_client.post.return_value = response
        assert await client._post(
            "https://api.telegram.org/botsynthetic/sendMessage",
            data={"chat_id": 42}, _terminal_message=True,
        ) is response
        client._http_client.post.assert_awaited_once()
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_progress_already_updated_is_reported_as_delivered():
    client, settings_patch = _make_client()
    try:
        client._http_client.post.return_value = MagicMock(
            status_code=400, text="Bad Request: message is not modified",
        )
        assert await client.send_progress_update(42, "fixture", 10, progress_message_id=5) == 5
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_terminal_send_message_does_not_retry_ambiguous_transport_error():
    client, settings_patch = _make_client()
    client._http_client.post.side_effect = TimeoutError("ambiguous")
    try:
        with pytest.raises(TimeoutError):
            await client._post(
                "https://api.telegram.org/botsynthetic/sendMessage",
                data={"chat_id": 42}, _terminal_message=True,
            )
        client._http_client.post.assert_awaited_once()
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
async def test_confirmed_part_is_not_uploaded_twice():
    import io

    client, settings_patch = _make_client()
    client.delivery_receipt_lookup = AsyncMock(return_value=701)
    try:
        sent = []
        assert await client._send_single_file(42, "original-task", io.BytesIO(b"x"), "part1.txt", "", sent)
        assert sent == [701]
        client.delivery_receipt_lookup.assert_awaited_once_with("original-task", "part1.txt")
        client._http_client.post.assert_not_awaited()
    finally:
        settings_patch.stop()


@pytest.mark.parametrize("route", ["converted", "direct", "artifact", "empty", "filtered"])
async def test_delivery_barrier_can_cancel_after_preparation_before_telegram(route, tmp_path):
    from pyrogram_client import ExportCancelled

    with patch("java_client.httpx.AsyncClient"):
        client = JavaBotClient()
    client.bot_token = "test"
    client._deliver_export = AsyncMock()
    client.notify_empty_export = AsyncMock()
    cleaned = tmp_path / "prepared.txt"
    cleaned.write_text("completed")
    source = tmp_path / "source.json"
    payload = SendResponsePayload(task_id="claim", user_chat_id=123, status="completed",
                                  messages=[], actual_count=int(route != "empty"))
    payload._before_delivery = AsyncMock(side_effect=ExportCancelled("cancelled"))
    cache = AsyncMock()
    cache.get_full_export_artifact.return_value = (str(cleaned), 9)
    client._stream_messages_to_cleaned_text = AsyncMock(
        return_value=None if route == "filtered" else str(cleaned),
    )
    client._stream_to_temp_json = AsyncMock(return_value=str(source))
    client._upload_file_to_java = AsyncMock(return_value=str(cleaned))
    with pytest.raises(ExportCancelled):
        if route in {"converted", "empty"}:
            source.write_text("{}")
            await client.send_response(payload)
        else:
            context = {"full_export": route == "artifact", "chat_id": 1,
                       "coverage_max_id": 1, "message_count": 1}
            await client.send_cached_response_direct(payload, cache, context)
    if route == "converted":
        client._upload_file_to_java.assert_awaited_once()
        assert not source.exists()
    if route in {"converted", "direct"}:
        assert not cleaned.exists()
    if route == "artifact":
        assert cleaned.exists()
    payload._before_delivery.assert_awaited_once()
    client._deliver_export.assert_not_awaited()
    client.notify_empty_export.assert_not_awaited()


@pytest.mark.asyncio
@pytest.mark.parametrize("route", ["empty", "converted", "direct"])
async def test_missing_bot_token_cannot_confirm_a_telegram_delivery(tmp_path, route):
    client, settings_patch = _make_client(TELEGRAM_BOT_TOKEN=None)
    payload = SendResponsePayload(task_id="without_token", status="completed", user_chat_id=123,
                                  actual_count=0 if route == "empty" else 1, messages=[])
    output = tmp_path / "converted.txt"
    output.write_text("synthetic data")
    (tmp_path / "staging.json").write_text("{}")
    client._stream_to_temp_json = AsyncMock(return_value=str(tmp_path / "staging.json"))
    client._upload_file_to_java = AsyncMock(return_value=str(output))
    client._stream_messages_to_cleaned_text = AsyncMock(return_value=str(output))
    try:
        if route == "direct":
            delivered, _ = await client.send_cached_response_direct(payload)
        else:
            delivered = await client.send_response(payload)
        assert not delivered
        client._http_client.post.assert_not_awaited()
    finally:
        settings_patch.stop()


@pytest.mark.asyncio
@pytest.mark.parametrize("removal", ["cap", "reconfigured_cap", "date_refresh", "ttl", "legacy_trim"])
async def test_full_export_never_extends_a_prefix_missing_from_refreshed_history(tmp_path, removal, delivery):
    from message_cache import MessageCache

    cache = MessageCache(
        db_path=str(tmp_path / "history.db"), max_messages_per_chat=2 if removal in ("cap", "legacy_trim") else 10,
        max_disk_bytes=32 * 1024 * 1024, artifact_enabled=True,
        artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
    )
    await cache.initialize()
    client, requests = delivery

    def rows(*ids):
        return [ExportedMessage(id=i, type="message", date=f"2025-01-0{i}T12:00:00", text=f"row-{i}")
                for i in ids]

    async def send(high, expected):
        count = await cache.count_messages(100, 0, high, topic_id=7)
        spool = _JsonlMessageIterator(tmp_path / "unopened.jsonl")
        payload = SendResponsePayload(task_id=f"history_{removal}_{high}", status="completed",
                                      messages=spool, actual_count=count, user_chat_id=42, chat_title="History")
        context = dict(chat_id=100, topic_id=7, range_type="id", low_id=0, high_id=high,
                       coverage_max_id=high, message_count=count, full_export=True)
        if high == 4:
            assert await client.send_cached_response_direct(payload, cache, context) == (False, len(expected))
            assert methods(requests) == ["sendDocument", "sendMessage"]
            assert parts(requests[0])["document"].get_payload(decode=True) == expected
            requests.clear()
        await client.delivery_receipt(payload.task_id, "History_all.txt", high)
        assert await client.send_cached_response_direct(payload, cache, context) == (True, len(expected))
        assert not requests
        assert not spool._closed and spool._file is None
        artifact = await cache.get_full_export_artifact(100, 7, high, count)
        assert artifact is not None
        assert Path(artifact[0]).read_bytes() == expected

    try:
        async with cache.protect_export(100, 7):
            await cache.store_messages(100, rows(1, 2, 3), topic_id=7)
            await send(3, b"20250101 row-1\n20250102 row-2\n20250103 row-3\n")
        if removal == "reconfigured_cap":
            cache.max_messages_per_chat = 2
            await cache.evict_if_needed()
        elif removal == "date_refresh":
            from datetime import datetime, timezone
            day = datetime(2025, 1, 1, 12, tzinfo=timezone.utc)
            await cache.begin_date_refresh(100, 7, day, day)
            await cache.finish_date_refresh(100, 7)
        elif removal == "ttl":
            cache.ttl = 3600
            await cache._db.execute("UPDATE chat_meta SET last_accessed=0")
            await cache._db.commit()
            await cache.evict_if_needed()
            assert await cache.get_full_export_artifact(100, 7, 3, 3) is None
            await cache.store_messages(100, rows(2, 3), topic_id=7)

        async with cache.protect_export(100, 7):
            assert await cache.count_messages(100, 1, 1, topic_id=7) == 0
            # One new post, and the newly read historical gap is now empty.
            await cache.store_messages(100, rows(4), topic_id=7)
            if removal != "legacy_trim":
                await cache.mark_id_range_checked(100, 1, 1, topic_id=7)
                assert await cache.get_latest_full_export_artifact(100, 7, 4, 3) is None
            await send(4, b"20250102 row-2\n20250103 row-3\n20250104 row-4\n")
    finally:
        await cache.close()


async def wait_for_extension(task, tmp_path, minimum):
    try:
        async with asyncio.timeout(15):
            while not task.done():
                if any(path.stat().st_size >= minimum for path in tmp_path.glob("tg_direct_inc_*")):
                    return
                await asyncio.sleep(0)
    except TimeoutError:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        raise
    await task
    pytest.fail(f"Extension finished without a visible write of {minimum} bytes")


@pytest.mark.parametrize("fail_at", ["initial", "append", "never"])
async def test_incremental_reserve_is_rechecked_before_writing_a_large_row(tmp_path, fail_at, direct_cache, java_api):
    unit = 1024 * 1024
    base = tmp_path / "existing.txt"
    prefix = b"x" * unit
    base.write_bytes(prefix)
    # Each formatted row occupies exactly 4 KiB, including date, space and newline.
    text = "t" * (4096 - 10)
    count = java_client._DISK_FREE_CHECK_INTERVAL_BYTES // 4096
    rows = [direct_row(10)] + [direct_row(i, text) for i in range(11, 11 + count)]
    assert await direct_cache.store_messages(100, rows) == len(rows)
    assert await direct_cache.save_full_export_artifact(100, 0, 10, 1, str(base)) is not None
    reserve = shutil.disk_usage(tmp_path).total // unit + 1
    with worker_settings(EXPORT_MIN_FREE_DISK_MB=reserve if fail_at == "initial" else 1) as settings:
        task = asyncio.create_task(java_api._try_extend_full_export_artifact(
            direct_payload("copy", rows), direct_cache, full_context(rows[-1].id, len(rows))
        ))
        if fail_at == "append":
            await wait_for_extension(task, tmp_path, len(prefix))
            settings.EXPORT_MIN_FREE_DISK_MB = reserve
        if fail_at == "never":
            result = Path(await task)
            assert result.read_bytes() == prefix + b"\n" + (b"20260609 " + text.encode() + b"\n") * count
            result.unlink()
        else:
            reason = ("Not enough free disk space to extend export" if fail_at == "initial"
                      else "Export extension exhausted the disk reserve")
            with pytest.raises(OSError, match=reason):
                await task
    assert base.read_bytes() == prefix
    assert not list(tmp_path.glob("tg_direct_inc_*"))


@pytest.mark.parametrize("content", ["abcdef", "abcdёж"])
@pytest.mark.parametrize("exhausted", ["new_part", "writing"])
async def test_plain_split_cleans_up_if_space_runs_out_during_utf8_split(
    tmp_path, monkeypatch, content, exhausted,
):
    path = tmp_path / "original.txt"
    path.write_text(content, encoding="utf-8")
    client, patcher = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
    monkeypatch.setattr(java_client, "_DISK_FREE_CHECK_INTERVAL_BYTES", 4 if exhausted == "writing" else 32)
    monkeypatch.setattr(client, "_has_free_disk_for_write", MagicMock(side_effect=[True, False]))
    parts = []
    try:
        with pytest.raises(OSError):
            async for part in client._split_file_by_size(str(path), 5):
                with open(part, encoding="utf-8") as handle:
                    parts.append(handle.read())
                os.unlink(part)
        assert parts == ([] if exhausted == "writing" else [content[:5] if content.isascii() else "abcd"])
        assert path.read_text(encoding="utf-8") == content
        assert not list(tmp_path.glob("tg_part_*"))
    finally:
        patcher.stop()


@pytest.mark.parametrize("parts", [1, 2])
@pytest.mark.parametrize("cached", [True, False])
async def test_only_the_last_confirmed_part_commits_the_entire_document(tmp_path, monkeypatch, cached, parts):
    import httpx

    client, patcher = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
    path = tmp_path / "result.txt"
    path.write_bytes(b"abcd" * parts)
    monkeypatch.setattr(java_client, "TELEGRAM_MAX_FILE_SIZE_BYTES", 4)
    client.delivery_receipt_lookup = AsyncMock(return_value=71 if cached else None)
    client._post = AsyncMock(return_value=httpx.Response(200, json={"ok": True, "result": {"message_id": 71}}))
    confirmations = []
    try:
        with java_client.on_document_confirmed(
            lambda size: confirmations.append((size, client.delivery_receipt_lookup.await_count))
        ):
            assert await client._send_file_path_to_user(1, "task", str(path), "out.txt")
        assert confirmations == [(4 * parts, parts)]
        assert client._post.await_count == (0 if cached else parts)
        assert not list(tmp_path.glob("tg_part_*"))
    finally:
        patcher.stop()


@pytest.mark.parametrize("stage", ["copy_prefix", "append_rows", "split", "scan_blank"])
async def test_local_file_scans_observe_queued_stop_and_discard_partial_output(tmp_path, stage, direct_cache, java_api):
    src = tmp_path / "original.txt"
    data = {"copy_prefix": b"x" * (2 * 1024 * 1024), "append_rows": b"prefix\n",
            "split": b"m\n" * 4096, "scan_blank": b" " * (2 * 1024 * 1024)}[stage]
    src.write_bytes(data)
    published_parts = []

    async def split():
        async for part in java_api._split_file_by_size(str(src), len(data) + 1):
            published_parts.append(part)
            os.unlink(part)

    if stage in ("copy_prefix", "append_rows"):
        direct_cache.artifact_max_bytes = 4 * 1024 * 1024
        rows = [direct_row(i, "tail") for i in range(10, 4107 if stage == "append_rows" else 12)]
        assert await direct_cache.store_messages(100, rows) == len(rows)
        assert await direct_cache.save_full_export_artifact(100, 0, 10, 1, str(src)) is not None
        task = asyncio.create_task(java_api._try_extend_full_export_artifact(
            direct_payload("resume", rows), direct_cache, full_context(rows[-1].id, len(rows))
        ))
        await wait_for_extension(task, tmp_path, 1024 * 1024 if stage == "copy_prefix" else len(data) + 1)
        assert task.cancel()
    else:
        task = asyncio.create_task(java_api._file_is_effectively_empty(str(src)) if stage == "scan_blank" else split())
        asyncio.get_running_loop().call_soon(task.cancel)
    with pytest.raises(asyncio.CancelledError):
        await task
    assert published_parts == []
    assert not list(tmp_path.glob("tg_direct_inc_*"))
    assert not list(tmp_path.glob("tg_part_*"))
    assert src.read_bytes() == data
