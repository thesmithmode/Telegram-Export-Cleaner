
import os
import json
import tempfile
import pytest
from unittest.mock import AsyncMock, patch, MagicMock

import java_client
from models import ExportedMessage, MessageEntity, SendResponsePayload
from java_client import JavaBotClient, ProgressTracker, _safe_err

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


class _StreamResponse:
    def __init__(self, status_code: int, body: str = "", chunks: list[bytes] | None = None):
        self.status_code = status_code
        self._chunks = chunks if chunks is not None else [body.encode("utf-8")]

    async def __aenter__(self):
        return self

    async def __aexit__(self, exc_type, exc, tb):
        return False

    async def aiter_bytes(self):
        for chunk in self._chunks:
            yield chunk


class _FailingStreamResponse(_StreamResponse):
    async def aiter_bytes(self):
        yield b"partial"
        raise OSError("disk/network stream failed")


class _StreamSideEffect:
    def __init__(self, *responses):
        self.responses = list(responses)
        self.call_count = 0

    def __call__(self, *args, **kwargs):
        self.call_count += 1
        response = self.responses.pop(0) if self.responses else self.last_response
        self.last_response = response
        return response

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


async def _raising_messages():
    raise AssertionError("messages iterator must not be consumed")
    if False:
        yield None


class _LineCache:
    def __init__(self, lines=None, artifact=None, latest_artifact=None):
        self.lines = list(lines or [])
        self.artifact = artifact
        self.latest_artifact = latest_artifact
        self.saved_artifacts = []
        self.artifact_hits = 0
        self.latest_artifact_hits = 0
        self.iter_calls = []

    async def get_full_export_artifact(self, *args):
        self.artifact_hits += 1
        return self.artifact

    async def get_latest_full_export_artifact(self, *args):
        self.latest_artifact_hits += 1
        return self.latest_artifact

    async def count_messages(self, chat_id, low_id, high_id, topic_id):
        assert (chat_id, low_id, high_id, topic_id) == (100, 0, 10, 0)
        return 1

    async def save_full_export_artifact(self, **kwargs):
        self.saved_artifacts.append(kwargs)
        return None

    async def iter_export_lines(self, *args, **kwargs):
        self.iter_calls.append((args, kwargs))
        for line in self.lines:
            yield line


class _CacheWithoutLatestArtifact:
    pass


# ---------- _stream_to_temp_json ----------------------------------------

@pytest.mark.asyncio
class TestStreamToTempJson:

    async def test_writes_valid_json_with_messages(self):
        client, p = _make_client()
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
            p.stop()

    async def test_empty_messages_valid_json(self):
        client, p = _make_client()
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
            p.stop()

    async def test_excludes_none_fields(self):
        client, p = _make_client()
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
            p.stop()

    async def test_entity_wire_omits_null_language_and_custom_emoji_id(self):
        client, p = _make_client()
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
            p.stop()

# ---------- _upload_file_to_java ----------------------------------------

@pytest.mark.asyncio
class TestUploadFileToJava:

    @staticmethod
    def _read_and_unlink(path):
        with open(path, "r", encoding="utf-8") as f:
            text = f.read()
        os.unlink(path)
        return text

    async def test_success_returns_cleaned_text_file(self):
        client, p = _make_client()
        try:
            path = _make_temp_json()
            try:
                stream = _StreamSideEffect(_StreamResponse(200, "cleaned markdown\n##OK##"))
                client._http_client.stream = stream
                result = await client._upload_file_to_java(path)
                assert self._read_and_unlink(result) == "cleaned markdown"
                assert stream.call_count == 1
            finally:
                os.unlink(path)
        finally:
            p.stop()

    async def test_stream_response_has_no_total_output_cap(self):
        assert not hasattr(java_client, "MAX_CONVERTED_OUTPUT_BYTES")

        client, p = _make_client(max_retries=0)
        try:
            path = _make_temp_json()
            try:
                client._http_client.stream = _StreamSideEffect(
                    _StreamResponse(200, chunks=[b"a" * (1024 * 1024), b"\n##OK##"])
                )
                result = await client._upload_file_to_java(path)
                assert os.path.getsize(result) == 1024 * 1024
                os.unlink(result)
            finally:
                os.unlink(path)
        finally:
            p.stop()

    async def test_sentinel_split_between_chunks_is_accepted(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            response = _StreamResponse(
                200,
                chunks=[b"hello", b"\n#", b"#OK", b"##"],
            )
            result = await client._stream_convert_response_to_file(response, task_id="split")
            with open(result, "rb") as f:
                assert f.read() == b"hello"
            os.unlink(result)
        finally:
            p.stop()

    async def test_missing_sentinel_removes_partial_output(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            result = await client._stream_convert_response_to_file(
                _StreamResponse(200, "partial without sentinel"),
                task_id="truncated",
            )
            assert result is None
            assert list(tmp_path.glob("tg_cleaned_*")) == []
        finally:
            p.stop()

    async def test_stream_exception_removes_partial_output(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            result = await client._stream_convert_response_to_file(
                _FailingStreamResponse(200),
                task_id="boom",
            )
            assert result is None
            assert list(tmp_path.glob("tg_cleaned_*")) == []
        finally:
            p.stop()

    async def test_low_disk_reserve_fails_and_removes_output(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path), EXPORT_MIN_FREE_DISK_MB=1)
        try:
            with patch("java_client.shutil.disk_usage", return_value=MagicMock(free=0)):
                result = await client._stream_convert_response_to_file(
                    _StreamResponse(200, "hello\n##OK##"),
                    task_id="low-disk",
                )
            assert result is None
            assert list(tmp_path.glob("tg_cleaned_*")) == []
        finally:
            p.stop()

    async def test_disk_reserve_check_is_not_per_chunk_for_small_chunks(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path), EXPORT_MIN_FREE_DISK_MB=1)
        try:
            chunks = [b"x" * 1024 for _ in range(100)] + [b"\n##OK##"]
            with patch.object(client, "_has_free_disk_for_write", return_value=True) as guard:
                result = await client._stream_convert_response_to_file(
                    _StreamResponse(200, chunks=chunks),
                    task_id="many-small-chunks",
                )
            try:
                assert result is not None
                assert guard.call_count == 1
                assert guard.call_args.args[1] == java_client._DISK_FREE_CHECK_INTERVAL_BYTES
            finally:
                if result:
                    os.unlink(result)
        finally:
            p.stop()

    async def test_initial_disk_reserve_includes_unchecked_write_window(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path), EXPORT_MIN_FREE_DISK_MB=1)
        try:
            with patch.object(client, "_has_free_disk_for_write", return_value=False) as guard:
                result = await client._stream_convert_response_to_file(
                    _StreamResponse(200, chunks=[b"tiny\n##OK##"]),
                    task_id="reserve-window",
                )
            assert result is None
            assert guard.call_count == 1
            assert guard.call_args.args[1] == java_client._DISK_FREE_CHECK_INTERVAL_BYTES
            assert list(tmp_path.glob("tg_cleaned_*")) == []
        finally:
            p.stop()

    async def test_temp_helper_uses_configured_directory(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path / "exports"))
        try:
            fd, path = client._mkstemp(suffix=".txt", prefix="tg_custom_")
            os.close(fd)
            try:
                assert os.path.dirname(path) == str(tmp_path / "exports")
                assert os.path.exists(path)
            finally:
                os.unlink(path)
        finally:
            p.stop()

    async def test_disk_usage_error_fails_closed(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path), EXPORT_MIN_FREE_DISK_MB=1)
        try:
            target = tmp_path / "x.txt"
            with patch("java_client.shutil.disk_usage", side_effect=OSError("stat failed")):
                assert client._has_free_disk_for_write(str(target), 1) is False
        finally:
            p.stop()

    async def test_disk_reserve_exhausted_during_stream_removes_output(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path), EXPORT_MIN_FREE_DISK_MB=1)
        try:
            with (
                patch("java_client._DISK_FREE_CHECK_INTERVAL_BYTES", 1),
                patch.object(client, "_has_free_disk_for_write", side_effect=[True, False]),
            ):
                result = await client._stream_convert_response_to_file(
                    _StreamResponse(200, chunks=[b"payload", b"\n##OK##"]),
                    task_id="mid-stream-low-disk",
                )
            assert result is None
            assert list(tmp_path.glob("tg_cleaned_*")) == []
        finally:
            p.stop()

    async def test_stream_disk_checkpoint_reserves_next_unchecked_window(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path), EXPORT_MIN_FREE_DISK_MB=1)
        try:
            with (
                patch("java_client._DISK_FREE_CHECK_INTERVAL_BYTES", 10),
                patch.object(client, "_has_free_disk_for_write", return_value=True) as guard,
            ):
                result = await client._stream_convert_response_to_file(
                    _StreamResponse(200, chunks=[b"x" * 11, b"\n##OK##"]),
                    task_id="reserve-next-window",
                )
            try:
                assert result is not None
                assert [call.args[1] for call in guard.call_args_list] == [10, 10]
            finally:
                if result:
                    os.unlink(result)
        finally:
            p.stop()

    async def test_missing_sentinel_cleanup_ignores_already_removed_file(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            with patch("java_client.os.unlink", side_effect=FileNotFoundError):
                result = await client._stream_convert_response_to_file(
                    _StreamResponse(200, "partial without sentinel"),
                    task_id="truncated",
                )
            assert result is None
        finally:
            p.stop()

    async def test_200_without_sentinel_treated_as_truncated_and_retries(self):
        """T23: HTTP 200 без sentinel = truncated stream. Должен ретраить."""
        client, p = _make_client(max_retries=2)
        try:
            path = _make_temp_json()
            try:
                stream = _StreamSideEffect(
                    _StreamResponse(200, "partial content without sentinel"),
                    _StreamResponse(200, "partial content without sentinel"),
                    _StreamResponse(200, "partial content without sentinel"),
                )
                client._http_client.stream = stream
                with patch("java_client.asyncio.sleep", new_callable=AsyncMock):
                    result = await client._upload_file_to_java(path)
                assert result is None
                assert stream.call_count == 3
            finally:
                os.unlink(path)
        finally:
            p.stop()

    async def test_200_sentinel_without_newline_treated_as_truncated(self):
        """T23 regression: sentinel должен быть точно \n##OK## (с newline)."""
        client, p = _make_client(max_retries=0)
        try:
            path = _make_temp_json()
            try:
                client._http_client.stream = _StreamSideEffect(
                    _StreamResponse(200, "some content##OK##")
                )
                with patch("java_client.asyncio.sleep", new_callable=AsyncMock):
                    result = await client._upload_file_to_java(path)
                assert result is None, "должен быть None (truncated), а не 'some content'"
            finally:
                os.unlink(path)
        finally:
            p.stop()

    async def test_200_empty_string_treated_as_truncated(self):
        """T23 boundary: пустой ответ — не имеет sentinel, тоже truncated."""
        client, p = _make_client(max_retries=0)
        try:
            path = _make_temp_json()
            try:
                client._http_client.stream = _StreamSideEffect(_StreamResponse(200, ""))
                with patch("java_client.asyncio.sleep", new_callable=AsyncMock):
                    result = await client._upload_file_to_java(path)
                assert result is None
            finally:
                os.unlink(path)
        finally:
            p.stop()

    async def test_200_only_sentinel_strips_to_empty_file(self):
        """T23 boundary: ровно '\n##OK##' (нет контента) → empty file."""
        client, p = _make_client(max_retries=0)
        try:
            path = _make_temp_json()
            try:
                client._http_client.stream = _StreamSideEffect(_StreamResponse(200, "\n##OK##"))
                result = await client._upload_file_to_java(path)
                assert self._read_and_unlink(result) == ""
            finally:
                os.unlink(path)
        finally:
            p.stop()

    async def test_200_truncated_then_success_recovers(self):
        """T23: один truncated → retry → второй с sentinel → success."""
        client, p = _make_client(max_retries=3)
        try:
            path = _make_temp_json()
            try:
                stream = _StreamSideEffect(
                    _StreamResponse(200, "partial chunk"),
                    _StreamResponse(200, "final result\n##OK##"),
                )
                client._http_client.stream = stream
                with patch("java_client.asyncio.sleep", new_callable=AsyncMock):
                    result = await client._upload_file_to_java(path)
                assert self._read_and_unlink(result) == "final result"
                assert stream.call_count == 2
            finally:
                os.unlink(path)
        finally:
            p.stop()

    @pytest.mark.parametrize("status", [400, 401, 413])
    async def test_permanent_client_errors_return_none_without_retry(self, status):
        client, p = _make_client(max_retries=3)
        try:
            path = _make_temp_json()
            try:
                stream = _StreamSideEffect(_StreamResponse(status, "Bad request"))
                client._http_client.stream = stream
                result = await client._upload_file_to_java(path)
                assert result is None
                assert stream.call_count == 1
            finally:
                os.unlink(path)
        finally:
            p.stop()

    async def test_500_retries_until_exhausted(self):
        client, p = _make_client(max_retries=2)
        try:
            path = _make_temp_json()
            try:
                stream = _StreamSideEffect(
                    _StreamResponse(500, "Server error"),
                    _StreamResponse(500, "Server error"),
                    _StreamResponse(500, "Server error"),
                )
                client._http_client.stream = stream
                with patch("java_client.asyncio.sleep", new_callable=AsyncMock):
                    result = await client._upload_file_to_java(path)
                assert result is None
                assert stream.call_count == 3
            finally:
                os.unlink(path)
        finally:
            p.stop()

    async def test_500_then_success_on_retry(self):
        client, p = _make_client(max_retries=3)
        try:
            path = _make_temp_json()
            try:
                stream = _StreamSideEffect(
                    _StreamResponse(500, "err"),
                    _StreamResponse(500, "err"),
                    _StreamResponse(200, "Success!\n##OK##"),
                )
                client._http_client.stream = stream
                with patch("java_client.asyncio.sleep", new_callable=AsyncMock):
                    result = await client._upload_file_to_java(path)
                assert self._read_and_unlink(result) == "Success!"
                assert stream.call_count == 3
            finally:
                os.unlink(path)
        finally:
            p.stop()

# ---------- send_response orchestration ---------------------------------

@pytest.mark.asyncio
class TestSendResponse:

    @pytest.mark.parametrize("recipient, expected", [(123, False), (None, True)])
    async def test_failure_without_bot_token(self, recipient, expected):
        client, p = _make_client()
        try:
            client.bot_token = ""
            result = await client.send_response(SendResponsePayload(
                task_id="t1", status="failed", messages=[], error="Export failed",
                user_chat_id=recipient,
            ))
            assert result is expected
        finally:
            p.stop()

    @pytest.mark.parametrize("confirmed", [True, False])
    async def test_failed_status_reports_actual_notification_result(self, confirmed):
        client, p = _make_client()
        try:
            with patch.object(
                client, "notify_user_failure", new_callable=AsyncMock
            ) as mock_notify:
                mock_notify.return_value = confirmed
                result = await client.send_response(
                    SendResponsePayload(
                        task_id="t1",
                        status="failed",
                        messages=[],
                        error="Export failed",
                        error_code="CHAT_PRIVATE",
                        user_chat_id=123,
                    )
                )
            assert result is confirmed
            mock_notify.assert_awaited_once()
        finally:
            p.stop()

    async def test_completed_calls_upload_and_delivers(self):
        client, p = _make_client()
        try:
            messages = [
                ExportedMessage(id=1, type="message", date="2025-01-01T00:00:00", text="Test")
            ]
            with patch.object(
                client, "_upload_file_to_java", new_callable=AsyncMock
            ) as mock_upload, patch.object(
                client, "_send_file_path_to_user", new_callable=AsyncMock
            ) as mock_send:
                cleaned_path = _make_temp_text("cleaned text")
                mock_upload.return_value = cleaned_path
                mock_send.return_value = True

                result = await client.send_response(
                    SendResponsePayload(
                        task_id="t1",
                        status="completed",
                        messages=messages,
                        actual_count=1,
                        user_chat_id=123,
                        chat_title="Test Chat",
                    )
                )

            assert result is True
            mock_upload.assert_called_once()
            mock_send.assert_called_once()
            assert not os.path.exists(cleaned_path)
        finally:
            p.stop()

    async def test_delivery_failure_returns_false(self):
        client, p = _make_client()
        try:
            messages = [
                ExportedMessage(id=1, type="message", date="2025-01-01T00:00:00", text="Test")
            ]
            with patch.object(
                client, "_upload_file_to_java", new_callable=AsyncMock
            ) as mock_upload, patch.object(
                client, "_send_file_path_to_user", new_callable=AsyncMock
            ) as mock_send, patch.object(
                client, "notify_user_failure", new_callable=AsyncMock
            ) as mock_notify:
                cleaned_path = _make_temp_text("cleaned text")
                mock_upload.return_value = cleaned_path
                mock_send.return_value = False  # delivery failed

                result = await client.send_response(
                    SendResponsePayload(
                        task_id="t1",
                        status="completed",
                        messages=messages,
                        actual_count=1,
                        user_chat_id=123,
                    )
                )

            assert result is False
            mock_notify.assert_called_once()
            assert not os.path.exists(cleaned_path)
        finally:
            p.stop()

    async def test_upload_returns_none_triggers_failure_notify(self):
        client, p = _make_client()
        try:
            messages = [
                ExportedMessage(id=1, type="message", date="2025-01-01T00:00:00", text="Test")
            ]
            with patch.object(
                client, "_upload_file_to_java", new_callable=AsyncMock
            ) as mock_upload, patch.object(
                client, "notify_user_failure", new_callable=AsyncMock
            ) as mock_notify:
                mock_upload.return_value = None  # simulate Java API outage

                result = await client.send_response(
                    SendResponsePayload(
                        task_id="t1",
                        status="completed",
                        messages=messages,
                        actual_count=1,
                        user_chat_id=123,
                    )
                )

            assert result is False
            mock_notify.assert_called_once()
        finally:
            p.stop()

    async def test_empty_export_notifies_user_without_java_roundtrip(self):
        # actual_count=0: перехватываем ДО Java round-trip, пользователю — sendMessage.
        client, p = _make_client()
        try:
            with patch.object(
                client, "_stream_to_temp_json", new_callable=AsyncMock
            ) as mock_stream, patch.object(
                client, "_upload_file_to_java", new_callable=AsyncMock
            ) as mock_upload, patch.object(
                client, "_send_file_path_to_user", new_callable=AsyncMock
            ) as mock_send, patch.object(
                client, "notify_user_failure", new_callable=AsyncMock
            ) as mock_notify_failure:
                client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200, json=lambda: {"ok": True, "result": {"message_id": 42}}))

                result = await client.send_response(
                    SendResponsePayload(
                        task_id="t_empty",
                        status="completed",
                        messages=[],
                        actual_count=0,
                        user_chat_id=42,
                        from_date="2026-04-14",
                        to_date="2026-04-15",
                    )
                )

            assert result is True
            mock_stream.assert_not_called()
            mock_upload.assert_not_called()
            mock_send.assert_not_called()
            mock_notify_failure.assert_not_called()

            client._http_client.post.assert_called_once()
            call_args = client._http_client.post.call_args
            url = call_args[0][0]
            data = call_args[1]["data"]
            assert "/sendMessage" in url
            assert "/sendDocument" not in url
            assert data["chat_id"] == 42
            assert "не найдено" in data["text"]
            assert "2026-04-14" in data["text"]
            assert "2026-04-15" in data["text"]
        finally:
            p.stop()

    async def test_empty_export_closes_async_iterator(self):
        # messages из main.py часто async-итератор — при actual_count==0
        # мы НЕ итерируем его в _stream_to_temp_json, поэтому send_response
        # должен явно aclose() чтобы не висел открытый SQLite-курсор/батч.
        # aclose у native async_generator read-only, поэтому имитируем через
        # класс с собственным aclose — getattr(..., "aclose", None) его найдёт.
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200, json=lambda: {"ok": True, "result": {"message_id": 42}}))

            class TrackedAsyncIter:
                def __init__(self):
                    self.closed = False

                def __aiter__(self):
                    return self

                async def __anext__(self):
                    raise StopAsyncIteration

                async def aclose(self):
                    self.closed = True

            messages_iter = TrackedAsyncIter()

            result = await client.send_response(
                SendResponsePayload(
                    task_id="t_empty",
                    status="completed",
                    messages=messages_iter,
                    actual_count=0,
                    user_chat_id=42,
                )
            )

            assert result is True
            assert messages_iter.closed, (
                "async iterator должен быть закрыт при empty-export early return"
            )
        finally:
            p.stop()

    async def test_empty_export_aclose_swallows_errors(self):
        # Даже если aclose() кидает — send_response не должен падать,
        # уведомление пользователю всё равно должно уйти.
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200, json=lambda: {"ok": True, "result": {"message_id": 42}}))

            class FailingAclose:
                def __aiter__(self):
                    return self

                async def __anext__(self):
                    raise StopAsyncIteration

                async def aclose(self):
                    raise RuntimeError("boom")

            result = await client.send_response(
                SendResponsePayload(
                    task_id="t_empty",
                    status="completed",
                    messages=FailingAclose(),
                    actual_count=0,
                    user_chat_id=42,
                )
            )

            assert result is True
            # Уведомление ушло, несмотря на ошибку aclose
            client._http_client.post.assert_called_once()
        finally:
            p.stop()

    async def test_empty_export_without_user_chat_id_is_silent_noop(self):
        client, p = _make_client()
        try:
            with patch.object(
                client, "_stream_to_temp_json", new_callable=AsyncMock
            ) as mock_stream, patch.object(
                client, "_upload_file_to_java", new_callable=AsyncMock
            ) as mock_upload:
                client._http_client.post = AsyncMock()

                result = await client.send_response(
                    SendResponsePayload(
                        task_id="t_empty",
                        status="completed",
                        messages=[],
                        actual_count=0,
                        user_chat_id=None,
                    )
                )

            assert result is True
            mock_stream.assert_not_called()
            mock_upload.assert_not_called()
            client._http_client.post.assert_not_called()
        finally:
            p.stop()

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
    async def test_ready_input_does_not_starve_cancellation_and_other_jobs(self, tmp_path, route):
        import asyncio
        from pathlib import Path

        client, settings_patch = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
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
            settings_patch.stop()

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

    def test_count_export_text_bytes_uses_file_size_without_reading(self, tmp_path, monkeypatch):
        path = tmp_path / "export.txt"
        path.write_bytes("20260609 Привет\n".encode("utf-8"))
        expected = path.stat().st_size

        def fail_open(*args, **kwargs):
            raise AssertionError("byte count must not read export text")

        monkeypatch.setattr("builtins.open", fail_open)

        assert JavaBotClient._count_export_text_bytes(str(path)) == expected

    @pytest.mark.asyncio
    async def test_direct_cached_response_writes_txt_and_skips_java_upload(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            messages = [
                ExportedMessage(id=1, type="message", date="2026-06-09T12:00:00", text="Keep"),
                ExportedMessage(id=2, type="message", date="2026-06-09T12:01:00", text="Drop"),
            ]
            captured = {}

            async def fake_send(chat_id, task_id, file_path, filename):
                captured["chat_id"] = chat_id
                captured["filename"] = filename
                with open(file_path, encoding="utf-8") as f:
                    captured["content"] = f.read()
                return True

            with patch.object(
                client, "_upload_file_to_java", new_callable=AsyncMock
            ) as mock_upload, patch.object(
                client, "_send_file_path_to_user", side_effect=fake_send
            ) as mock_send:
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="direct_1",
                        status="completed",
                        messages=messages,
                        actual_count=2,
                        user_chat_id=42,
                        chat_title="Direct Chat",
                        keywords="keep",
                    )
                )

            assert success is True
            assert bytes_count == len("20260609 Keep\n".encode("utf-8"))
            assert captured["chat_id"] == 42
            assert captured["filename"] == "Direct_Chat_all.txt"
            assert captured["content"] == "20260609 Keep\n"
            mock_upload.assert_not_called()
            mock_send.assert_called_once()
            assert list(tmp_path.glob("tg_direct_*")) == []
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_streams_preformatted_cache_lines(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        cache = _LineCache(lines=["20260609 Keep"])
        captured = {}

        async def fake_send(chat_id, task_id, file_path, filename):
            with open(file_path, encoding="utf-8") as f:
                captured["content"] = f.read()
            return True

        try:
            with patch.object(client, "_send_file_path_to_user", side_effect=fake_send):
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="direct_lines",
                        status="completed",
                        messages=_raising_messages(),
                        actual_count=1,
                        user_chat_id=42,
                        chat_title="Direct Lines",
                    ),
                    cache=cache,
                    cache_context={
                        "chat_id": 100,
                        "topic_id": 0,
                        "range_type": "id",
                        "low_id": 1,
                        "high_id": 1,
                        "full_export": False,
                    },
                )

            assert success is True
            assert bytes_count == len("20260609 Keep\n".encode("utf-8"))
            assert captured["content"] == "20260609 Keep\n"
            assert cache.saved_artifacts == []
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_uses_artifact_hit_without_consuming_messages(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        artifact = tmp_path / "artifact.txt"
        artifact.write_text("20260609 Cached\n", encoding="utf-8")
        cache = _LineCache(artifact=(str(artifact), artifact.stat().st_size))
        captured = {}

        async def fake_send(chat_id, task_id, file_path, filename):
            captured["path"] = file_path
            with open(file_path, encoding="utf-8") as f:
                captured["content"] = f.read()
            return True

        try:
            with patch.object(client, "_send_file_path_to_user", side_effect=fake_send):
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="direct_artifact",
                        status="completed",
                        messages=_raising_messages(),
                        actual_count=1,
                        user_chat_id=42,
                        chat_title="Direct Artifact",
                    ),
                    cache=cache,
                    cache_context={
                        "chat_id": 100,
                        "topic_id": 0,
                        "range_type": "id",
                        "low_id": 0,
                        "high_id": 10,
                        "coverage_max_id": 10,
                        "message_count": 1,
                        "full_export": True,
                    },
                )

            assert success is True
            assert bytes_count == artifact.stat().st_size
            assert captured["path"] == str(artifact)
            assert captured["content"] == "20260609 Cached\n"
            assert artifact.exists()
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_artifact_send_failure_notifies(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        artifact = tmp_path / "artifact.txt"
        artifact.write_text("20260609 Cached\n", encoding="utf-8")
        cache = _LineCache(artifact=(str(artifact), artifact.stat().st_size))

        try:
            with patch.object(
                client, "_send_file_path_to_user", new_callable=AsyncMock, return_value=False
            ) as mock_send, patch.object(
                client, "notify_user_failure", new_callable=AsyncMock
            ) as mock_notify:
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="direct_artifact_send_fail",
                        status="completed",
                        messages=_raising_messages(),
                        actual_count=1,
                        user_chat_id=42,
                        chat_title="Direct Artifact",
                    ),
                    cache=cache,
                    cache_context={
                        "chat_id": 100,
                        "topic_id": 0,
                        "range_type": "id",
                        "low_id": 0,
                        "high_id": 10,
                        "coverage_max_id": 10,
                        "message_count": 1,
                        "full_export": True,
                    },
                )

            assert success is False
            assert bytes_count == artifact.stat().st_size
            mock_send.assert_awaited_once()
            mock_notify.assert_awaited_once()
            assert cache.latest_artifact_hits == 0
            assert cache.saved_artifacts == []
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_extends_previous_artifact_with_fresh_tail(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        artifact = tmp_path / "artifact.txt"
        artifact.write_text("20260609 Old\n", encoding="utf-8", newline="\n")
        cache = _LineCache(
            lines=[None, "20260610 New A", "20260610 New B"],
            latest_artifact=(str(artifact), artifact.stat().st_size, 10, 1),
        )
        captured = {}

        async def fake_send(chat_id, task_id, file_path, filename):
            captured["path"] = file_path
            with open(file_path, encoding="utf-8") as f:
                captured["content"] = f.read()
            return True

        try:
            with patch.object(client, "_send_file_path_to_user", side_effect=fake_send):
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="direct_artifact_extend",
                        status="completed",
                        messages=_raising_messages(),
                        actual_count=3,
                        user_chat_id=42,
                        chat_title="Direct Artifact",
                    ),
                    cache=cache,
                    cache_context={
                        "chat_id": 100,
                        "topic_id": 0,
                        "range_type": "id",
                        "low_id": 0,
                        "high_id": 12,
                        "coverage_max_id": 12,
                        "message_count": 3,
                        "full_export": True,
                    },
                )

            assert success is True
            assert bytes_count == len(captured["content"].encode("utf-8"))
            assert captured["content"] == "20260609 Old\n20260610 New A\n20260610 New B\n"
            assert cache.artifact_hits == 1
            assert cache.latest_artifact_hits == 1
            assert cache.iter_calls[0][0] == (100, 11, 12)
            assert cache.saved_artifacts[0]["coverage_max_id"] == 12
            assert cache.saved_artifacts[0]["message_count"] == 3
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_try_extend_artifact_skips_when_cache_has_no_latest_lookup(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            result = await client._try_extend_full_export_artifact(
                SendResponsePayload(
                    task_id="direct_artifact_no_latest",
                    status="completed",
                    messages=_raising_messages(),
                    actual_count=1,
                ),
                _CacheWithoutLatestArtifact(),
                {
                    "chat_id": 100,
                    "topic_id": 0,
                    "coverage_max_id": 10,
                    "message_count": 1,
                },
            )

            assert result is None
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_try_extend_artifact_skips_when_no_base_artifact(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        cache = _LineCache(latest_artifact=None)
        try:
            result = await client._try_extend_full_export_artifact(
                SendResponsePayload(
                    task_id="direct_artifact_no_base",
                    status="completed",
                    messages=_raising_messages(),
                    actual_count=1,
                ),
                cache,
                {
                    "chat_id": 100,
                    "topic_id": 0,
                    "coverage_max_id": 10,
                    "message_count": 1,
                },
            )

            assert result is None
            assert cache.latest_artifact_hits == 1
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_try_extend_artifact_skips_when_base_is_not_older(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        artifact = tmp_path / "artifact.txt"
        artifact.write_text("20260609 Old\n", encoding="utf-8")
        cache = _LineCache(
            latest_artifact=(str(artifact), artifact.stat().st_size, 10, 1),
        )
        try:
            result = await client._try_extend_full_export_artifact(
                SendResponsePayload(
                    task_id="direct_artifact_base_not_older",
                    status="completed",
                    messages=_raising_messages(),
                    actual_count=1,
                ),
                cache,
                {
                    "chat_id": 100,
                    "topic_id": 0,
                    "coverage_max_id": 10,
                    "message_count": 1,
                },
            )

            assert result is None
            assert cache.iter_calls == []
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_refreshes_artifact_when_tail_has_no_exportable_lines(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        artifact = tmp_path / "artifact.txt"
        artifact.write_text("20260609 Old", encoding="utf-8")
        cache = _LineCache(
            lines=[],
            latest_artifact=(str(artifact), artifact.stat().st_size, 10, 1),
        )
        captured = {}

        async def fake_send(chat_id, task_id, file_path, filename):
            with open(file_path, encoding="utf-8") as f:
                captured["content"] = f.read()
            return True

        try:
            with patch.object(client, "_send_file_path_to_user", side_effect=fake_send):
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="direct_artifact_extend_empty_tail",
                        status="completed",
                        messages=_raising_messages(),
                        actual_count=2,
                        user_chat_id=42,
                        chat_title="Direct Artifact",
                    ),
                    cache=cache,
                    cache_context={
                        "chat_id": 100,
                        "topic_id": 0,
                        "range_type": "id",
                        "low_id": 0,
                        "high_id": 11,
                        "coverage_max_id": 11,
                        "message_count": 2,
                        "full_export": True,
                    },
                )

            assert success is True
            assert captured["content"] == "20260609 Old\n"
            assert bytes_count == len(captured["content"].encode("utf-8"))
            assert cache.iter_calls[0][0] == (100, 11, 11)
            assert cache.saved_artifacts[0]["coverage_max_id"] == 11
            assert cache.saved_artifacts[0]["message_count"] == 2
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_empty_after_filter_notifies_without_upload(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            messages = [
                ExportedMessage(id=1, type="message", date="2026-06-09T12:00:00", text="Drop"),
            ]
            with patch.object(
                client, "_send_file_path_to_user", new_callable=AsyncMock
            ) as mock_send, patch.object(
                client, "notify_empty_export", new_callable=AsyncMock
            ) as mock_notify:
                mock_notify.return_value = True
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="direct_empty",
                        status="completed",
                        messages=messages,
                        actual_count=1,
                        user_chat_id=42,
                        keywords="missing",
                    )
                )

            assert success is True
            assert bytes_count == 0
            mock_notify.assert_called_once()
            mock_send.assert_not_called()
            assert list(tmp_path.glob("tg_direct_*")) == []
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_delegates_non_completed(self):
        client, p = _make_client()
        try:
            with patch.object(client, "send_response", new_callable=AsyncMock) as mock_send:
                mock_send.return_value = True
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(task_id="failed", status="failed", actual_count=1, messages=[])
                )

            assert success is True
            assert bytes_count is None
            mock_send.assert_awaited_once()
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_delegates_zero_actual_count(self):
        client, p = _make_client()
        try:
            with patch.object(client, "send_response", new_callable=AsyncMock) as mock_send:
                mock_send.return_value = True
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(task_id="zero", status="completed", actual_count=0, messages=[])
                )

            assert success is True
            assert bytes_count is None
            mock_send.assert_awaited_once()
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_stream_none_without_user_returns_empty(self):
        client, p = _make_client()
        try:
            with patch.object(
                client, "_stream_messages_to_cleaned_text", new_callable=AsyncMock
            ) as mock_stream, patch.object(
                client, "notify_empty_export", new_callable=AsyncMock
            ) as mock_notify:
                mock_stream.return_value = None
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="empty_no_user",
                        status="completed",
                        actual_count=1,
                        messages=[],
                    )
                )

            assert success is True
            assert bytes_count == 0
            mock_notify.assert_not_called()
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_effectively_empty_notifies_and_cleans(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            path = tmp_path / "empty.txt"
            path.write_text("\ufeff", encoding="utf-8")
            with patch.object(
                client, "_stream_messages_to_cleaned_text", new_callable=AsyncMock
            ) as mock_stream, patch.object(
                client, "notify_empty_export", new_callable=AsyncMock
            ) as mock_notify, patch.object(
                client, "_send_file_path_to_user", new_callable=AsyncMock
            ) as mock_send:
                mock_notify.return_value = True
                mock_stream.return_value = str(path)
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="effective_empty",
                        status="completed",
                        messages=[],
                        actual_count=1,
                        user_chat_id=42,
                    )
                )

            assert success is True
            assert bytes_count == 0
            mock_notify.assert_awaited_once()
            mock_send.assert_not_called()
            assert not path.exists()
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_send_failure_notifies_and_returns_false(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            path = tmp_path / "result.txt"
            path.write_text("20260609 hello\n", encoding="utf-8", newline="\n")
            with patch.object(
                client, "_stream_messages_to_cleaned_text", new_callable=AsyncMock
            ) as mock_stream, patch.object(
                client, "_send_file_path_to_user", new_callable=AsyncMock
            ) as mock_send, patch.object(
                client, "notify_user_failure", new_callable=AsyncMock
            ) as mock_notify:
                mock_stream.return_value = str(path)
                mock_send.return_value = False
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="send_fail",
                        status="completed",
                        messages=[],
                        actual_count=1,
                        user_chat_id=42,
                    )
                )

            assert success is False
            assert bytes_count == len("20260609 hello\n".encode("utf-8"))
            mock_notify.assert_awaited_once()
            assert not path.exists()
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_without_user_skips_upload(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            path = tmp_path / "result.txt"
            path.write_text("20260609 hello\n", encoding="utf-8", newline="\n")
            with patch.object(
                client, "_stream_messages_to_cleaned_text", new_callable=AsyncMock
            ) as mock_stream, patch.object(
                client, "_send_file_path_to_user", new_callable=AsyncMock
            ) as mock_send:
                mock_stream.return_value = str(path)
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="no_user",
                        status="completed",
                        messages=[],
                        actual_count=1,
                    )
                )

            assert success is True
            assert bytes_count == len("20260609 hello\n".encode("utf-8"))
            mock_send.assert_not_called()
            assert not path.exists()
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_cached_response_cleanup_ignores_missing_file(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            path = tmp_path / "result.txt"
            path.write_text("20260609 hello\n", encoding="utf-8", newline="\n")

            async def remove_before_send(*args, **kwargs):
                path.unlink()
                return True

            with patch.object(
                client, "_stream_messages_to_cleaned_text", new_callable=AsyncMock
            ) as mock_stream, patch.object(
                client, "_send_file_path_to_user", new_callable=AsyncMock
            ) as mock_send:
                mock_stream.return_value = str(path)
                mock_send.side_effect = remove_before_send
                success, bytes_count = await client.send_cached_response_direct(
                    SendResponsePayload(
                        task_id="missing_cleanup",
                        status="completed",
                        messages=[],
                        actual_count=1,
                        user_chat_id=42,
                    )
                )

            assert success is True
            assert bytes_count == len("20260609 hello\n".encode("utf-8"))
            assert not path.exists()
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_stream_low_disk_raises_and_cleans(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            with patch.object(client, "_has_free_disk_for_write", return_value=False):
                with pytest.raises(OSError):
                    await client._stream_messages_to_cleaned_text(
                        SendResponsePayload(
                            task_id="low_disk",
                            status="completed",
                            messages=[
                                ExportedMessage(
                                    id=1,
                                    type="message",
                                    date="2026-06-09T12:00:00",
                                    text="hello",
                                )
                            ],
                            actual_count=1,
                        )
                    )

            assert list(tmp_path.glob("tg_direct_*")) == []
        finally:
            p.stop()

    @pytest.mark.asyncio
    async def test_direct_stream_disk_exhausted_during_write_raises(self, tmp_path, monkeypatch):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            monkeypatch.setattr(java_client, "_DISK_FREE_CHECK_INTERVAL_BYTES", 1)
            with patch.object(client, "_has_free_disk_for_write", side_effect=[True, False]):
                with pytest.raises(OSError):
                    await client._stream_messages_to_cleaned_text(
                        SendResponsePayload(
                            task_id="disk_exhausted",
                            status="completed",
                            messages=[
                                ExportedMessage(
                                    id=1,
                                    type="message",
                                    date="2026-06-09T12:00:00",
                                    text="hello",
                                )
                            ],
                            actual_count=1,
                        )
                    )

            assert list(tmp_path.glob("tg_direct_*")) == []
        finally:
            p.stop()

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

    async def test_small_file_path_sent_as_stream(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            source = tmp_path / "small.txt"
            source.write_text("small", encoding="utf-8")

            with patch.object(client, "_send_single_file", new_callable=AsyncMock) as send:
                send.return_value = True
                result = await client._send_file_path_to_user(123, "task_1", str(source), "small.txt")

            assert result is True
            send.assert_called_once()
            assert not isinstance(send.call_args.args[2], (bytes, bytearray))
        finally:
            p.stop()

    async def test_part_caption_does_not_use_precomputed_total(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            source = tmp_path / "cleaned.txt"
            source.write_text("aa😀", encoding="utf-8")

            with patch("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 5), \
                 patch.object(client, "_send_single_file", new_callable=AsyncMock) as send:
                send.return_value = True
                result = await client._send_file_path_to_user(123, "task_1", str(source), "big.txt")

            assert result is True
            captions = [call.args[4] for call in send.call_args_list]
            assert captions == ["✅ Часть 1", "✅ Часть 2"]
            assert all("/" not in caption for caption in captions)
        finally:
            p.stop()

    async def test_file_path_larger_than_part_limit_streams_parts_and_cleans_temp_parts(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            source = tmp_path / "cleaned.txt"
            source.write_text("line-1\nline-2\nline-3\nline-4\n", encoding="utf-8")

            with patch("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 10), \
                 patch.object(client, "_send_single_file", new_callable=AsyncMock) as send:
                send.return_value = True
                result = await client._send_file_path_to_user(123, "task_1", str(source), "big.txt")

            assert result is True
            assert send.call_count >= 3
            assert all(not isinstance(call.args[2], (bytes, bytearray)) for call in send.call_args_list)
            assert list(tmp_path.glob("tg_part_*")) == []

        finally:
            p.stop()

    async def test_large_file_parts_use_resolved_username_filename(self, tmp_path):
        client = JavaBotClient.__new__(JavaBotClient)
        source = tmp_path / "cleaned.txt"
        source.write_bytes(b"abcdef")

        with patch("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 5), \
             patch("java_client.settings.EXPORT_TEMP_DIR", str(tmp_path)), \
             patch.object(client, "_send_single_file", new_callable=AsyncMock) as send:
            send.return_value = True
            result = await client._send_file_path_to_user(
                123,
                "task_1",
                str(source),
                "strbypass_all.txt",
            )

        assert result is True
        filenames = [call.args[3] for call in send.call_args_list]
        assert filenames == ["part1_strbypass_all.txt", "part2_strbypass_all.txt"]

    async def test_file_part_removed_when_telegram_upload_fails(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            source = tmp_path / "cleaned.txt"
            source.write_text("line-1\nline-2\nline-3\n", encoding="utf-8")

            with patch("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 10), \
                 patch.object(client, "_send_single_file", new_callable=AsyncMock) as send:
                send.return_value = False
                result = await client._send_file_path_to_user(123, "task_1", str(source), "big.txt")

            assert result is False
            assert send.call_count == 1
            assert list(tmp_path.glob("tg_part_*")) == []

        finally:
            p.stop()

    async def test_file_part_cleanup_ignores_already_removed_part(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            source = tmp_path / "cleaned.txt"
            source.write_text("line-1\nline-2\nline-3\n", encoding="utf-8")

            with patch("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 10), \
                 patch.object(client, "_send_single_file", new_callable=AsyncMock) as send, \
                 patch("java_client.os.unlink", side_effect=FileNotFoundError):
                send.return_value = False
                result = await client._send_file_path_to_user(123, "task_1", str(source), "big.txt")

            assert result is False
            assert send.call_count == 1
        finally:
            p.stop()

    async def test_file_split_keeps_utf8_boundaries(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            content = "😀😀😀😀"
            source = tmp_path / "unicode.txt"
            source.write_text(content, encoding="utf-8")

            parts = []
            async for part_path in client._split_file_by_size(str(source), 5):
                with open(part_path, "rb") as f:
                    data = f.read()
                data.decode("utf-8")
                parts.append(data)
                os.unlink(part_path)

            assert b"".join(parts).decode("utf-8") == content

        finally:
            p.stop()

    async def test_file_split_empty_source_removes_empty_part(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            source = tmp_path / "empty.txt"
            source.write_bytes(b"")

            parts = []
            async for part_path in client._split_file_by_size(str(source), 10):
                parts.append(part_path)

            assert parts == []
            assert list(tmp_path.glob("tg_part_*")) == []
        finally:
            p.stop()

    async def test_file_split_exception_cleans_current_part(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            missing = tmp_path / "missing.txt"
            with pytest.raises(FileNotFoundError):
                async for _ in client._split_file_by_size(str(missing), 10):
                    pass
            assert list(tmp_path.glob("tg_part_*")) == []
        finally:
            p.stop()

    async def test_file_split_rolls_to_new_part_when_utf8_char_does_not_fit(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            content = "aa😀"
            source = tmp_path / "rollover.txt"
            source.write_text(content, encoding="utf-8")

            parts = []
            async for part_path in client._split_file_by_size(str(source), 5):
                with open(part_path, "rb") as f:
                    data = f.read()
                data.decode("utf-8")
                parts.append(data)
                os.unlink(part_path)

            assert b"".join(parts).decode("utf-8") == content
        finally:
            p.stop()

    async def test_file_split_keeps_single_utf8_char_intact_when_limit_is_tiny(self, tmp_path):
        client, p = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
        try:
            content = "😀"
            source = tmp_path / "tiny-limit.txt"
            source.write_text(content, encoding="utf-8")

            parts = []
            async for part_path in client._split_file_by_size(str(source), 1):
                with open(part_path, "rb") as f:
                    data = f.read()
                data.decode("utf-8")
                parts.append(data)
                os.unlink(part_path)

            assert b"".join(parts).decode("utf-8") == content
        finally:
            p.stop()

    async def test_utf8_char_width_detects_sequence_length(self):
        assert JavaBotClient._utf8_char_width("A".encode("utf-8")[0]) == 1
        assert JavaBotClient._utf8_char_width("é".encode("utf-8")[0]) == 2
        assert JavaBotClient._utf8_char_width("€".encode("utf-8")[0]) == 3
        assert JavaBotClient._utf8_char_width("😀".encode("utf-8")[0]) == 4
        assert JavaBotClient._utf8_char_width(0b1000_0000) == 1

# ---------- _notify_user_failure ----------------------------------------

@pytest.mark.asyncio
class TestNotifyUserFailure:
    async def test_only_confirmed_manual_failure_replaces_progress_card(self):
        import json
        client, patcher = _make_client()
        try:
            task = "export_1234567890abcdef"
            client.bot_rate_redis = AsyncMock()
            client._post = AsyncMock(side_effect=[
                MagicMock(status_code=200, json=lambda: {"ok": False}),
                MagicMock(status_code=200, json=lambda: {"ok": True, "result": {"message_id": 78}}),
                MagicMock(status_code=200, json=lambda: {"ok": True, "result": {"message_id": 79}}),
            ])
            assert not await client.notify_user_failure(42, task, "failed")
            assert await client.notify_user_failure(42, "sub_1234567890abcdef", "failed")
            client.bot_rate_redis.set.assert_not_awaited()
            assert await client.notify_user_failure(42, task, "failed", language="en")
            data = client._post.call_args.kwargs["data"]
            button = json.loads(data["reply_markup"])["inline_keyboard"][0][0]
            assert button == {"text": "Choose period", "callback_data": "range_again:" + task}
            client.bot_rate_redis.set.assert_awaited_once_with("failure_notice:" + task, "42", ex=86400)
        finally:
            patcher.stop()

    async def test_sends_localized_failure_and_task_id_without_raw_error(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200, json=lambda: {"ok": True, "result": {"message_id": 42}}))

            assert await client.notify_user_failure(123, "task_1", "Chat not accessible") is True

            client._http_client.post.assert_called_once()
            call_args = client._http_client.post.call_args
            data = call_args[1]["data"]
            assert data["chat_id"] == 123
            assert "task_1" in data["text"]
            assert "Не удалось завершить экспорт" in data["text"]
            assert "Chat not accessible" not in data["text"]
        finally:
            p.stop()

    async def test_private_chat_forbidden_uses_short_neutral_message(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))

            await client.notify_user_failure(
                123,
                "task_1",
                "Экспорт приватных чатов, личных диалогов и приватных каналов недоступен",
                "PRIVATE_CHAT_FORBIDDEN",
            )

            client._http_client.post.assert_called_once()
            data = client._http_client.post.call_args[1]["data"]
            assert data["text"] == "⛔ Экспорт приватных чатов, личных диалогов и приватных каналов недоступен"
            assert "task_1" not in data["text"]
            assert "Reason" not in data["text"]
        finally:
            p.stop()

    async def test_swallows_http_errors(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(side_effect=Exception("connection refused"))
            # Must not raise
            assert await client.notify_user_failure(123, "task_1", "err") is False
        finally:
            p.stop()

    async def test_reports_rejected_notification(self):
        client, p = _make_client()
        try:
            client._post = AsyncMock(return_value=MagicMock(status_code=429))
            assert await client.notify_user_failure(123, "task_1", "err") is False
        finally:
            p.stop()


# ---------- notify_empty_export + _format_period ------------------------

@pytest.mark.asyncio
class TestNotifyEmptyExport:

    @pytest.mark.parametrize("task,expected_button", [
        ("export_0123456789abcdef", True), ("sub_0123456789abcdef", False), ("api_job", False),
    ])
    async def test_empty_result_offers_date_selection_only_for_interactive_exports(self, task, expected_button):
        import json

        client, patcher = _make_client()
        try:
            client._post = AsyncMock(return_value=MagicMock(
                status_code=200, json=lambda: {"ok": True, "result": {"message_id": 7}}))
            assert await client.notify_empty_export(123, task, "2026-01-02", "2026-01-03", language="en")
            data = client._post.call_args.kwargs["data"]
            if expected_button:
                assert json.loads(data["reply_markup"]) == {"inline_keyboard": [[{
                    "text": "Choose period", "callback_data": "range_again:" + task,
                }]]}
            else:
                assert "reply_markup" not in data
        finally:
            patcher.stop()

    async def test_sends_friendly_sendmessage_with_period(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))

            await client.notify_empty_export(
                123, "task_1", "2026-04-14", "2026-04-15"
            )

            client._http_client.post.assert_called_once()
            call_args = client._http_client.post.call_args
            url = call_args[0][0]
            data = call_args[1]["data"]
            assert "/sendMessage" in url
            assert data["chat_id"] == 123
            assert "не найдено" in data["text"]
            # Формат периода: "2026-04-14 — 2026-04-15"
            assert "2026-04-14" in data["text"]
            assert "2026-04-15" in data["text"]
            # Не должно быть префикса "Export failed" — это не ошибка
            assert "Export failed" not in data["text"]

        finally:
            p.stop()

    async def test_without_dates_omits_period_prefix(self):
        # Экспорт без date-фильтра: не должно быть "За выбранный период".
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))

            await client.notify_empty_export(123, "task_1", None, None)

            data = client._http_client.post.call_args[1]["data"]
            assert "не найдено" in data["text"]
            assert "За выбранный период" not in data["text"]
            assert "выбранный период" not in data["text"]
        finally:
            p.stop()

    async def test_swallows_http_errors(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(
                side_effect=Exception("connection refused")
            )
            # Must not raise
            await client.notify_empty_export(
                123, "task_1", "2026-04-14", "2026-04-15"
            )
        finally:
            p.stop()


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
    async def test_sends_position_message(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))

            await client.update_queue_position(
                user_chat_id=123, msg_id=456, position=2, total=5
            )

            client._http_client.post.assert_called_once()
            call_args = client._http_client.post.call_args
            assert "editMessageText" in call_args[0][0]
            data = call_args[1]["data"]
            assert data["chat_id"] == 123
            assert data["message_id"] == 456
            assert "2" in data["text"]
            assert "5" in data["text"]
        finally:
            p.stop()

    async def test_sends_started_message_when_position_zero(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))

            await client.update_queue_position(
                user_chat_id=123, msg_id=456, position=0, total=0
            )

            data = client._http_client.post.call_args[1]["data"]
            # Реальный текст в коде: "⏳ Ваш экспорт начался..."
            assert "начался" in data["text"]
        finally:
            p.stop()

    async def test_queue_edit_keeps_task_specific_cancel_button(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(return_value=MagicMock(status_code=200))

            await client.update_queue_position(
                user_chat_id=123, msg_id=456, position=2, total=5,
                task_id="export_abc", cancel_button_text="Cancel export",
            )

            data = client._http_client.post.call_args.kwargs["data"]
            markup = json.loads(data["reply_markup"])
            assert markup["inline_keyboard"][0][0]["text"] == "Cancel export"
            assert markup["inline_keyboard"][0][0]["callback_data"] == "cancel_export:export_abc"
        finally:
            p.stop()

    async def test_worker_queue_edit_uses_authenticated_java_route(self):
        client, p = _make_client()
        try:
            response = MagicMock(status_code=204)
            response.raise_for_status = MagicMock()
            client._http_client.post = AsyncMock(return_value=response)

            await client.update_queue_position(
                user_chat_id=123, msg_id=456, position=2, total=5,
                task_id="export_abc", bot_user_id=42,
                cancel_button_text="Cancel export",
            )

            args, kwargs = client._http_client.post.call_args
            assert args[0].endswith("/api/worker/queue-position")
            assert kwargs["data"] == {
                "taskId": "export_abc",
                "userId": 42,
                "chatId": 123,
                "messageId": 456,
                "position": 2,
                "total": 5,
                "cancelButtonText": "Cancel export",
            }
            assert kwargs["headers"] == client._java_api_headers()
            response.raise_for_status.assert_called_once()
        finally:
            p.stop()

    async def test_handles_http_error_gracefully(self):
        client, p = _make_client()
        try:
            client._http_client.post = AsyncMock(side_effect=Exception("connection refused"))
            # Must not raise
            await client.update_queue_position(
                user_chat_id=123, msg_id=456, position=1, total=3
            )
        finally:
            p.stop()

# ---------- ProgressTracker ---------------------------------------------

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
        client, p = _make_client()
        try:
            tracker = client.create_progress_tracker(123, "task_1", topic_name="Мой топик")
            assert tracker._topic_name == "Мой топик"
        finally:
            p.stop()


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
async def test_full_export_never_extends_a_prefix_missing_from_refreshed_history(tmp_path, removal):
    from pathlib import Path
    from message_cache import MessageCache

    cache = MessageCache(
        db_path=str(tmp_path / "history.db"), max_messages_per_chat=2 if removal in ("cap", "legacy_trim") else 10,
        max_disk_bytes=32 * 1024 * 1024, artifact_enabled=True,
        artifact_dir=str(tmp_path / "artifacts"), artifact_min_bytes=1,
    )
    await cache.initialize()
    client, config_patch = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
    delivered = []

    async def capture(chat_id, task_id, file_path, filename):
        delivered.append(Path(file_path).read_text(encoding="utf-8"))
        return True

    def rows(*ids):
        return [ExportedMessage(id=i, type="message", date=f"2025-01-0{i}T12:00:00", text=f"row-{i}")
                for i in ids]

    async def send(high):
        count = await cache.count_messages(100, 0, high, topic_id=7)
        payload = SendResponsePayload(task_id=f"export_{high}", status="completed", messages=_raising_messages(),
                                      actual_count=count, user_chat_id=42, chat_title="History")
        context = dict(chat_id=100, topic_id=7, range_type="id", low_id=0, high_id=high,
                       coverage_max_id=high, message_count=count, full_export=True)
        sent, _ = await client.send_cached_response_direct(payload, cache=cache, cache_context=context)
        assert sent

    try:
        with patch.object(client, "_send_file_path_to_user", side_effect=capture):
            async with cache.protect_export(100, 7):
                await cache.store_messages(100, rows(1, 2, 3), topic_id=7)
                await send(3)
                assert await cache.get_full_export_artifact(100, 7, 3, 3)
                assert "row-1" in delivered[0]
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
                await send(4)
                assert delivered[1] == "20250102 row-2\n20250103 row-3\n20250104 row-4\n"
    finally:
        config_patch.stop()
        await cache.close()


@pytest.mark.parametrize("fail_at", ["initial", "append", "never"])
async def test_incremental_reserve_is_rechecked_before_writing_a_large_row(tmp_path, monkeypatch, fail_at):
    from types import SimpleNamespace
    from pathlib import Path

    base = tmp_path / "existing.txt"
    base.write_bytes(b"first")
    cache = _LineCache(lines=[None, "next row"], latest_artifact=(str(base), 5, 10, 1))
    context = {"chat_id": 100, "topic_id": 0, "coverage_max_id": 11, "message_count": 2}
    client, patcher = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
    monkeypatch.setattr(java_client, "_DISK_FREE_CHECK_INTERVAL_BYTES", 8)
    checks = MagicMock(side_effect=[fail_at != "initial", fail_at != "append"])
    monkeypatch.setattr(client, "_has_free_disk_for_write", checks)
    try:
        request = client._try_extend_full_export_artifact(SimpleNamespace(task_id="copy"), cache, context)
        if fail_at == "never":
            result = Path(await request)
            assert result.read_bytes() == b"first\nnext row\n"
            result.unlink()
        else:
            with pytest.raises(OSError):
                await request
        assert checks.call_count == (1 if fail_at == "initial" else 2)
        assert base.read_bytes() == b"first"
        assert not list(tmp_path.glob("tg_direct_inc_*"))
    finally:
        patcher.stop()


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
async def test_local_file_scans_observe_queued_stop_and_discard_partial_output(tmp_path, stage):
    import asyncio
    from types import SimpleNamespace

    client, patcher = _make_client(EXPORT_TEMP_DIR=str(tmp_path))
    src = tmp_path / "original.txt"
    data = {"copy_prefix": b"x" * (2 * 1024 * 1024), "append_rows": b"prefix\n",
            "split": b"m\n" * 4096, "scan_blank": b" " * (2 * 1024 * 1024)}[stage]
    src.write_bytes(data)
    published_parts = []

    async def work():
        if stage in ("copy_prefix", "append_rows"):
            cache = _LineCache(lines=[None] * 4096 if stage == "append_rows" else [],
                               latest_artifact=(str(src), len(data), 10, 1))
            context = dict(chat_id=100, topic_id=0, coverage_max_id=11, message_count=2)
            return await client._try_extend_full_export_artifact(SimpleNamespace(task_id="resume"), cache, context)
        if stage == "scan_blank":
            return await client._file_is_effectively_empty(str(src))
        async for part in client._split_file_by_size(str(src), len(data) + 1):
            published_parts.append(part)
            os.unlink(part)

    try:
        task = asyncio.create_task(work())
        # The scan begins first; stopping it must NOT require finishing the entire file.
        asyncio.get_running_loop().call_soon(task.cancel)
        with pytest.raises(asyncio.CancelledError):
            await task
        assert published_parts == []
        assert list(tmp_path.iterdir()) == [src]
        assert src.read_bytes() == data
    finally:
        patcher.stop()
