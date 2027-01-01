"""Per-export measurements. Async children inherit the current export only."""
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass, field
import logging
from time import monotonic_ns, time_ns
from typing import Literal

logger = logging.getLogger(__name__)


@dataclass
class _Timing:
    durations: dict[str, int] = field(default_factory=dict)
    files_sent: int = 0
    recap_fallback_sent: int = 0
    upload_429_count: int = 0
    floodwait_count: int = 0
    floodwait_seconds: float = 0

    def ms(self, stage: str) -> int:
        return self.durations.get(stage, 0) // 1_000_000


_current: ContextVar[_Timing | None] = ContextVar("export_timing", default=None)


@contextmanager
def measure_export(job):
    started = monotonic_ns()
    queued = getattr(job, "enqueued_at_ms", None)
    delay = max(0, time_ns() // 1_000_000 - queued) if type(queued) is int else "unknown"
    timing = _Timing()
    token = _current.set(timing)
    try:
        yield
    finally:
        _current.reset(token)
        logger.info(
            "export_timing task=%s source=%s queue_ms=%s telegram_ms=%d telegram_pause_ms=%d "
            "ai_wait_ms=%d upload_wait_ms=%d upload_ms=%d files_sent=%d "
            "upload_429_count=%d floodwait_count=%d floodwait_seconds=%g recap_fallback_sent=%d total_ms=%d",
            job.task_id, getattr(job, "source", None), delay, timing.ms("telegram"), timing.ms("telegram_pause"),
            timing.ms("ai_wait"), timing.ms("upload_wait"), timing.ms("upload"), timing.files_sent,
            timing.upload_429_count, timing.floodwait_count, timing.floodwait_seconds, timing.recap_fallback_sent,
            (monotonic_ns() - started) // 1_000_000,
        )


@contextmanager
def measure(stage: Literal["telegram", "telegram_pause", "ai_wait", "upload_wait", "upload"]):
    timing = _current.get()
    if timing is None:
        yield
        return
    start = monotonic_ns()
    try:
        yield
    finally:
        timing.durations[stage] = timing.durations.get(stage, 0) + (monotonic_ns() - start)


def record_floodwait(seconds: float) -> None:
    timing = _current.get()
    if timing is not None:
        timing.floodwait_count += 1
        timing.floodwait_seconds += seconds


def record_upload(count: int, *, throttled: bool = False) -> None:
    timing = _current.get()
    if timing is not None:
        timing.files_sent += count
        timing.upload_429_count += int(throttled)


def record_recap_fallback(result: dict) -> None:
    timing = _current.get()
    if timing is not None and result.get("status") == "file_only" and result.get("text"):
        timing.recap_fallback_sent = 1
