"""Acceptance checks at the boundaries between queue, disk and Telegram."""

import asyncio
import errno
import json
import os
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import httpx
import pytest
import redis.asyncio as aioredis

from config import settings
from delivery_journal import DeliveryJournal
from java_client import JavaBotClient
from main import ExportWorker
from models import ExportedMessage, ExportRequest
from queue_consumer import QueueConsumer


@pytest.fixture
async def client(monkeypatch, tmp_path):
    monkeypatch.setattr(settings, "EXPORT_TEMP_DIR", str(tmp_path))
    monkeypatch.setattr(settings, "EXPORT_MIN_FREE_DISK_MB", 1)
    bot = JavaBotClient()
    bot.bot_token = "test"
    bot._post = AsyncMock(return_value=httpx.Response(
        200, json={"ok": True, "result": {"message_id": 71}},
    ))
    try:
        yield bot
    finally:
        await bot._http_client.aclose()


@pytest.mark.parametrize("interrupt", ["unlink", "optional_offer", "upload"])
async def test_delivery_outcome_survives_next_queue_poll(client, tmp_path, monkeypatch, interrupt):
    if os.environ.get("GITHUB_ACTIONS") != "true":
        pytest.skip("requires a disposable Redis service in CI")
    redis = aioredis.from_url("redis://localhost:6379/13", decode_responses=True)
    async with redis:
        await redis.flushdb()
        queue = QueueConsumer()
        queue.redis_client = redis
        job = ExportRequest(task_id="boundary", user_id=41, user_chat_id=41, chat_id=100, limit=1)
        payload = job.model_dump_json()
        await redis.rpush(queue.queue_name, payload)
        await redis.set("active_export:41", job.task_id)
        assert await queue.get_job() == job

        worker = ExportWorker()
        worker.control_redis = redis
        worker.queue_consumer = queue
        worker.java_client = client
        worker._delivery_journal = DeliveryJournal(tmp_path / "finalizations.db")
        worker._verify_and_normalize_chat = AsyncMock(return_value=(True, job, {}, None))
        worker._run_cache_aware_export = AsyncMock(return_value=(1, [
            ExportedMessage(id=1, date="2026-03-01T12:00:00", text="sample"),
        ]))
        client.delivery_receipt = worker._record_delivery_receipt
        output = tmp_path / "converted.txt"
        output.write_text("sample")
        client._upload_file_to_java = AsyncMock(return_value=str(output))
        client.notify_user_failure = AsyncMock()
        monkeypatch.setenv("AI_ANALYSIS_ENABLED", "true" if interrupt == "optional_offer" else "false")
        stalled = asyncio.Event()

        async def stall(*args, **kwargs):
            stalled.set()
            await asyncio.Event().wait()

        async def deadline(state):
            await stalled.wait()
            state["timeout_reason"] = "absolute"
            raise TimeoutError()

        worker._job_timeout_watchdog = deadline
        if interrupt == "optional_offer":
            client._offer_analysis = stall
        elif interrupt == "upload":
            client._post.side_effect = stall
        else:
            unlink = os.unlink

            def fail_output_cleanup(path, **kwargs):
                if path == str(output):
                    raise OSError(errno.EIO, "cleanup failed after upload")
                unlink(path, **kwargs)

            monkeypatch.setattr(os, "unlink", fail_output_cleanup)

        await asyncio.wait_for(worker._process_job_with_deadline(job), 10)
        await worker._resume_confirmed_deliveries()
        assert await queue.get_job() is None
        client._post.assert_awaited_once()
        assert not await redis.exists("job:failed:boundary")
        client.notify_user_failure.assert_not_awaited()
        if interrupt == "upload":
            assert not await redis.exists("job:completed:boundary")
            assert await redis.lrange(queue.queue_name + "_recovery_review", 0, -1) == [payload]
        else:
            assert await redis.hget("job:delivery-receipts:boundary", "export_history.txt") == "71"
            assert await redis.exists("job:completed:boundary")
            events = await redis.xrange(settings.STATS_STREAM_KEY)
            assert [json.loads(data["payload"])["status"] for _, data in events] == ["completed"]
        assert not await redis.llen(queue.staging_name)
        assert not await redis.exists("active_export:41")


@pytest.mark.parametrize("stage", ["conversion_input", "multipart"])
async def test_plain_exports_observe_disk_reserve_before_staging(client, tmp_path, monkeypatch, stage):
    monkeypatch.setattr("java_client.shutil.disk_usage", lambda _: SimpleNamespace(free=1024))
    if stage == "conversion_input":
        with pytest.raises(OSError):
            await client._stream_to_temp_json([
                ExportedMessage(id=1, date="2026-03-01T12:00:00", text="x" * 2048),
            ], 1)
        assert not list(tmp_path.glob("tg_stream_*"))
    else:
        monkeypatch.setattr("java_client.TELEGRAM_MAX_FILE_SIZE_BYTES", 2048)
        path = tmp_path / "large.txt"
        path.write_bytes(b"x" * 4096)
        with pytest.raises(OSError):
            await client._send_file_path_to_user(41, "split", str(path), "export.txt")
        assert not list(tmp_path.glob("tg_part_*"))
    client._post.assert_not_awaited()


async def test_jsonl_flush_failure_discards_partial_spool(tmp_path, monkeypatch):
    monkeypatch.setattr(settings, "EXPORT_TEMP_DIR", str(tmp_path))
    monkeypatch.setattr(settings, "EXPORT_MIN_FREE_DISK_MB", 1)
    worker = ExportWorker()
    worker._create_tracker = AsyncMock(return_value=None)
    worker._await_count_with_cancellation = AsyncMock(return_value=1)
    worker._bail_if_cancelled_after_counting = AsyncMock(return_value=False)
    worker.telegram_client = MagicMock()

    async def history(**kwargs):
        yield ExportedMessage(id=1, date="2026-03-01T12:00:00", text="private")

    worker.telegram_client.get_chat_history = history
    fdopen = os.fdopen

    def fail_final_flush(*args, **kwargs):
        stream = fdopen(*args, **kwargs)
        close = stream.close

        def no_space():
            close()
            raise OSError(errno.ENOSPC, "final buffered write failed")

        stream.close = no_space
        return stream

    monkeypatch.setattr(os, "fdopen", fail_final_flush)
    with pytest.raises(OSError, match="final buffered write"):
        await worker._fetch_all_messages(ExportRequest(task_id="flush", user_id=41, chat_id=100, limit=1))
    assert not list(Path(tmp_path).rglob("*.jsonl"))
