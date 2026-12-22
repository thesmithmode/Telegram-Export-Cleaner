import asyncio
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

import pytest

from models import ExportedMessage, MessageEntity, SendResponsePayload
from text_format import render_message_links
from java_client import JavaBotClient
from linked_workspace import current_export_workspace, export_workspace_scope, locked_workspace_directory
from message_cache import MessageCache


def test_link_renderer_uses_telegram_utf16_offsets_and_skips_malformed_ranges():
    text = "😀 visit example.com and this"
    rendered = render_message_links(text, [
        MessageEntity(type="text_url", offset=9, length=11, url="https://example.com"),
        MessageEntity(type="text_url", offset=25, length=4, url="https://example.com/a(b)"),
        MessageEntity(type="text_url", offset=999, length=3, url="https://bad.test"),
    ])
    assert rendered == "😀 visit [example.com](https://example.com) and [this](https://example.com/a%28b%29)"
    assert render_message_links("example.com", [MessageEntity(type="url", offset=0, length=11)]) == "example.com"
    assert render_message_links("😀example.com", [
        MessageEntity(type="text_url", offset=1, length=11, url="https://bad.test")
    ]) == "😀example.com"
    assert render_message_links("unsafe", [
        MessageEntity(type="text_url", offset=0, length=6, url="javascript:alert(1)")
    ]) == "unsafe"
    assert render_message_links("label", [
        MessageEntity(type="text_url", offset=0, length=5)
    ]) == "label"


@pytest.mark.asyncio
async def test_worker_json_carries_rendered_text_only_when_enabled(tmp_path):
    client = JavaBotClient.__new__(JavaBotClient)
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=tmp_path)
    message = ExportedMessage(
        id=1, date="2025-01-01T10:00:00", text="example.com",
        text_entities=[MessageEntity(type="text_url", offset=0, length=11, url="https://example.com")],
    )
    for preserve_links, expected in ((True, "[example.com](https://example.com)"), (False, None)):
        path = await client._stream_to_temp_json([message], 1, preserve_links=preserve_links)
        try:
            with open(path, encoding="utf-8") as file:
                row = json.load(file)["messages"][0]
            assert row.get("rendered_text") == expected
        finally:
            os.unlink(path)


@pytest.mark.asyncio
async def test_direct_link_mode_filters_visible_text_and_uses_uncached_rendering(tmp_path):
    client = JavaBotClient.__new__(JavaBotClient)
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=tmp_path)
    client._has_free_disk_for_write = lambda *_: True
    messages = [
        ExportedMessage(id=1, date="2025-01-01T10:00:00", text="visit example.com",
                        text_entities=[MessageEntity(type="text_url", offset=6, length=11, url="https://example.com")]),
        ExportedMessage(id=2, date="2025-01-01T10:00:00", text="other", text_entities=[]),
    ]
    payload = SendResponsePayload(task_id="t1", status="completed", messages=messages,
                                  preserve_links=True, keywords="example.com")
    path = await client._stream_messages_to_cleaned_text(payload)
    try:
        assert Path(path).read_text(encoding="utf-8") == "20250101 visit [example.com](https://example.com)\n"
    finally:
        os.unlink(path)


@pytest.mark.asyncio
async def test_same_chat_keeps_one_artifact_for_simultaneous_plain_and_linked_exports(tmp_path, monkeypatch):
    from config import settings

    output_dir = tmp_path / "output"
    output_dir.mkdir()
    monkeypatch.setattr(settings, "EXPORT_TEMP_DIR", str(output_dir))
    cache = MessageCache(str(tmp_path / "messages.db"), artifact_enabled=True, artifact_min_bytes=1)
    await cache.initialize()
    client = JavaBotClient()
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=output_dir)
    client.bot_token = "test-token"
    delivered = {}

    async def deliver(payload, file_path, filename):
        delivered[payload.task_id] = Path(file_path).read_text(encoding="utf-8")
        return True

    client._deliver_export = deliver
    context = {
        "chat_id": 42, "topic_id": 0, "low_id": 1, "high_id": 1,
        "full_export": True, "coverage_max_id": 1, "message_count": 1,
    }
    message = ExportedMessage(
        id=1, date="2025-01-01T10:00:00", text="read guide",
        text_entities=[MessageEntity(type="text_link", offset=5, length=5, url="https://example.com")],
    )

    async def send(task, links):
        payload = SendResponsePayload(task_id=task, status="completed", messages=[], actual_count=1,
                                      user_chat_id=123, preserve_links=links)
        ok, _ = await client.send_cached_response_direct(payload, cache, context)
        assert ok

    try:
        assert await cache.store_messages(42, [message]) == 1
        await asyncio.gather(send("plain", False), send("linked", True))
        await send("plain_repeat", False)
        assert delivered["plain"] == delivered["plain_repeat"] == "20250101 read guide\n"
        assert delivered["linked"] == "20250101 read [guide](https://example.com)\n"
        assert await cache.count_messages(42, 1, 1) == 1
        assert len(list((tmp_path / "artifacts").glob("*.txt"))) == 1
        assert not list((tmp_path / "output").iterdir())
    finally:
        await client.aclose()
        await cache.close()


@pytest.mark.asyncio
async def test_java_fallback_sends_rendered_text_and_preserves_original(tmp_path):
    client = JavaBotClient.__new__(JavaBotClient)
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=tmp_path)
    observed = {}

    async def upload(path, **kwargs):
        with open(path, encoding="utf-8") as file:
            observed["message"] = json.load(file)["messages"][0]
        observed["preserve_links"] = kwargs.get("preserve_links")
        fd, cleaned = tempfile.mkstemp(suffix=".txt", dir=tmp_path)
        with os.fdopen(fd, "w", encoding="utf-8") as file:
            file.write("converted")
        return cleaned

    client._upload_file_to_java = upload
    payload = SendResponsePayload(
        task_id="fallback", status="completed", actual_count=1, preserve_links=True,
        messages=[ExportedMessage(
            id=1, date="2025-01-01T10:00:00", text="read guide",
            text_entities=[MessageEntity(type="text_link", offset=5, length=5, url="https://example.com")],
        )],
    )
    assert await client.send_response(payload)
    assert observed["preserve_links"] is True
    assert observed["message"]["text"] == "read guide"
    assert observed["message"]["rendered_text"] == "read [guide](https://example.com)"
    assert list(tmp_path.iterdir()) == []


@pytest.mark.asyncio
async def test_link_json_staging_stops_when_free_disk_reserve_drops(tmp_path):
    client = JavaBotClient.__new__(JavaBotClient)
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=tmp_path)
    checks = iter((True, False))
    client._has_free_disk_for_write = lambda *_: next(checks)
    huge_text = "x" * (16 * 1024 * 1024 + 8)
    message = ExportedMessage(id=1, date="2025-01-01T10:00:00", text=huge_text)
    with pytest.raises(OSError, match="staging exhausted"):
        await client._stream_to_temp_json([message], 1, preserve_links=True)
    assert list(tmp_path.iterdir()) == []


@pytest.mark.asyncio
async def test_link_mode_cancellation_removes_direct_temp_file(tmp_path):
    client = JavaBotClient.__new__(JavaBotClient)
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=tmp_path)
    client._has_free_disk_for_write = lambda *_: True

    async def cancelled_messages():
        yield ExportedMessage(id=1, date="2025-01-01T10:00:00", text="safe")
        raise asyncio.CancelledError()

    payload = SendResponsePayload(task_id="t1", status="completed", messages=cancelled_messages(), preserve_links=True)
    with pytest.raises(asyncio.CancelledError):
        await client._stream_messages_to_cleaned_text(payload)
    assert list(tmp_path.iterdir()) == []


@pytest.mark.asyncio
async def test_link_mode_keeps_whole_message_with_link_at_part_boundary(tmp_path):
    client = JavaBotClient.__new__(JavaBotClient)
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=tmp_path)
    client._has_free_disk_for_write = lambda *_: True
    source = tmp_path / "source.txt"
    link = "😀 [пример](https://example.com)\n".encode()
    data = b"previous message\n" + link + b"end"
    source.write_bytes(data)
    parts = []
    async for path in client._split_file_by_size(str(source), len(link) + 3, preserve_links=True):
        parts.append(Path(path).read_bytes())
        os.unlink(path)
    assert b"".join(parts) == data
    assert all(0 < len(part) <= len(link) + 3 for part in parts)
    assert any(link in part for part in parts)


@pytest.mark.asyncio
async def test_link_mode_does_not_push_a_full_export_past_twenty_parts(tmp_path):
    client = JavaBotClient.__new__(JavaBotClient)
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=tmp_path)
    client._has_free_disk_for_write = lambda *_: True
    source = tmp_path / "source.txt"
    data = b"[link](https://example.com)\n" * 30
    limit = len(data) // 20
    assert len(data) == limit * 20
    source.write_bytes(data)
    parts = []
    async for path in client._split_file_by_size(str(source), limit, preserve_links=True):
        parts.append(Path(path).read_bytes())
        os.unlink(path)
    assert b"".join(parts) == data
    assert len(parts) == 20


@pytest.mark.asyncio
async def test_link_mode_split_checks_disk_reserve_and_removes_part(tmp_path):
    client = JavaBotClient.__new__(JavaBotClient)
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=tmp_path)
    client._has_free_disk_for_write = lambda *_: False
    source = tmp_path / "source.txt"
    source.write_text("one line\n", encoding="utf-8")
    with pytest.raises(OSError, match="disk space"):
        async for _ in client._split_file_by_size(str(source), 4, preserve_links=True):
            pass
    assert list(tmp_path.glob("tg_part_*")) == []


@pytest.mark.asyncio
async def test_link_mode_preflights_one_full_split_part_before_delivery(tmp_path, monkeypatch):
    import java_client

    client = JavaBotClient.__new__(JavaBotClient)
    source = tmp_path / "large.txt"
    source.write_bytes(b"0123456789")
    monkeypatch.setattr(java_client, "TELEGRAM_MAX_FILE_SIZE_BYTES", 4)
    client._has_free_disk_for_write = lambda *_: False
    client._send_single_file = None
    with pytest.raises(OSError, match="safely split"):
        await client._send_file_path_to_user(123, "task", str(source), "large.txt", preserve_links=True)


@pytest.mark.asyncio
async def test_link_mode_split_reserve_drop_removes_part_after_first_upload(tmp_path, monkeypatch):
    import java_client

    client = JavaBotClient.__new__(JavaBotClient)
    client._mkstemp = lambda suffix, prefix: tempfile.mkstemp(suffix=suffix, prefix=prefix, dir=tmp_path)
    source = tmp_path / "large.txt"
    source.write_bytes(b"0123456789")
    monkeypatch.setattr(java_client, "TELEGRAM_MAX_FILE_SIZE_BYTES", 4)
    checks = iter((True, True, False))  # delivery preflight, first part, then second part
    client._has_free_disk_for_write = lambda *_: next(checks)
    sent = []

    async def send(*args, **kwargs):
        sent.append(args[3])
        return True

    client._send_single_file = send
    with pytest.raises(OSError, match="disk space"):
        await client._send_file_path_to_user(123, "task", str(source), "large.txt", preserve_links=True)
    assert sent == ["part1_large.txt"]
    assert list(tmp_path.glob("tg_part_*")) == []


def test_link_workspace_sweeps_only_crashed_jobs_and_keeps_active_locks(tmp_path):
    root = tmp_path / f".telegram-link-exports-{os.getuid()}"
    script = (
        "import os,sys,time; from linked_workspace import locked_workspace_directory; "
        "cm=locked_workspace_directory(sys.argv[1]); p=cm.__enter__(); "
        "print(p,flush=True); time.sleep(60)"
    )
    child_env = dict(os.environ, PYTHONPATH=os.path.abspath(os.path.dirname(__file__) + "/.."))
    child = subprocess.Popen(
        [sys.executable, "-c", script, str(tmp_path)],
        cwd=os.path.dirname(__file__), env=child_env,
        stdout=subprocess.PIPE, text=True,
    )
    active_dir = child.stdout.readline().strip()
    try:
        with locked_workspace_directory(str(tmp_path)):
            assert os.path.isdir(active_dir)
        assert os.path.isdir(active_dir)
    finally:
        child.kill()
        child.wait(timeout=5)

    # A process crash releases flock but bypasses context cleanup, leaving its job directory.
    crash_script = (
        "import os,sys; from linked_workspace import locked_workspace_directory; "
        "cm=locked_workspace_directory(sys.argv[1]); p=cm.__enter__(); "
        "open(os.path.join(p,'orphan'),'w').close(); os._exit(0)"
    )
    subprocess.run([sys.executable, "-c", crash_script, str(tmp_path)], cwd=os.path.dirname(__file__),
                   env=child_env, check=True)
    assert list(root.glob("job-*"))
    with locked_workspace_directory(str(tmp_path)) as current_dir:
        assert list(root.glob("job-*")) == [Path(current_dir)]
    assert not list(root.glob("job-*"))


def test_link_workspace_is_private_and_rejects_symlink_root(tmp_path):
    with locked_workspace_directory(str(tmp_path)) as job_dir:
        root = Path(job_dir).parent
        assert root.stat().st_mode & 0o777 == 0o700
        assert Path(job_dir).stat().st_mode & 0o777 == 0o700
        assert (Path(job_dir) / ".lock").stat().st_mode & 0o777 == 0o600

    root = tmp_path / f".telegram-link-exports-{os.getuid()}"
    import shutil
    shutil.rmtree(root)
    external = tmp_path / "outside"
    external.mkdir()
    root.symlink_to(external, target_is_directory=True)
    with pytest.raises(OSError, match="Unsafe linked-export workspace root"):
        with locked_workspace_directory(str(tmp_path)):
            pass
    assert list(external.iterdir()) == []


def test_link_workspace_rejects_symlink_job_lock(tmp_path):
    root = tmp_path / f".telegram-link-exports-{os.getuid()}"
    root.mkdir(mode=0o700)
    bad_job = root / ("job-" + "a" * 32)
    bad_job.mkdir(mode=0o700)
    outside_lock = tmp_path / "outside.lock"
    outside_lock.write_text("keep", encoding="utf-8")
    (bad_job / ".lock").symlink_to(outside_lock)
    with pytest.raises(OSError):
        with locked_workspace_directory(str(tmp_path)):
            pass
    assert outside_lock.read_text(encoding="utf-8") == "keep"


@pytest.mark.asyncio
async def test_job_workspace_is_lazy_and_not_shared_between_concurrent_exports(tmp_path):
    with export_workspace_scope(str(tmp_path)):
        pass
    assert list(tmp_path.iterdir()) == []

    async def temporary_directory():
        return current_export_workspace()

    with export_workspace_scope(str(tmp_path)):
        outer = await asyncio.create_task(temporary_directory())
        assert current_export_workspace() == outer
        with export_workspace_scope(str(tmp_path)):
            inner = await asyncio.create_task(temporary_directory())
            assert inner != outer
            assert Path(outer).is_dir() and Path(inner).is_dir()
        assert Path(outer).is_dir() and not Path(inner).exists()
        assert current_export_workspace() == outer
    assert current_export_workspace() is None and not Path(outer).exists()
