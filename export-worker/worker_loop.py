"""Lifecycle and admission loop for an initialized export worker."""

import asyncio
import logging
import sys
import time

from config import settings
from worker_status import publish_worker_status

logger = logging.getLogger("main")


def main_loop_backoff(consecutive_errors: int) -> float:
    return min(60.0, 2.0 ** consecutive_errors)


async def wait_for_job_or_watchdog(process_task: asyncio.Task, watchdog_task: asyncio.Task):
    done, _ = await asyncio.wait(
        {process_task, watchdog_task}, return_when=asyncio.FIRST_COMPLETED
    )
    if process_task in done:
        return await process_task
    return await watchdog_task


async def publish_liveness(worker) -> None:
    while worker.running:
        if worker.session_invalid:
            worker._LIVENESS_FILE.unlink(missing_ok=True)
            await worker._redis_ops.safe_set("worker:session_invalid", "1", ex=60)
        else:
            worker._LIVENESS_FILE.touch()
        await publish_worker_status(worker.control_redis, worker.router, worker.telegram_client, worker.session_invalid)
        await asyncio.sleep(10)

async def check_queue_memory(worker) -> None:
    if worker.control_redis is None:
        return
    try:
        stats = await worker.control_redis.info("memory")
        used = int(stats.get("used_memory", 0))
        limit = int(stats.get("maxmemory", 0))
        if limit > 0 and used >= limit * 0.8:
            logger.warning("Redis queue memory pressure: %d of %d bytes", used, limit)
    except Exception:
        logger.debug("Could not read Redis memory usage", exc_info=True)

async def renew_waiting_leases(worker, *, interval: float = 60) -> None:
    while worker.running:
        await asyncio.sleep(interval)
        try:
            await worker.queue_consumer.renew_waiting_export_leases()
        except Exception:
            logger.warning("Could not renew queued export leases", exc_info=True)
        await check_queue_memory(worker)


class _ReadyLoop:
    def __init__(self, worker):
        self.worker = worker
        self.active = {}
        self.queue_update = None
        self.idle_delay = 0.25
        self.consecutive_errors = 0
        self.max_errors = int(getattr(settings, "MAIN_LOOP_MAX_CONSECUTIVE_ERRORS", 10))

    async def _admit(self, job):
        worker = self.worker
        self.idle_delay = 0.25
        if self.queue_update and not self.queue_update.done():
            worker._queue_position_latest_job = job
        else:
            self.queue_update = asyncio.create_task(worker._update_all_queue_positions(job))
        ready = asyncio.Event()
        task = asyncio.create_task(worker._process_job_with_deadline(job, ready=ready),
                                   name=f"pipeline-{job.task_id}")
        self.active[task] = job
        task.add_done_callback(lambda _, gate=ready: gate.set())
        await ready.wait()

    async def _idle(self):
        worker = self.worker
        if not self.active and worker.message_cache and time.monotonic() >= worker._next_idle_cache_reclaim:
            worker._next_idle_cache_reclaim = time.monotonic() + 30.0
            await worker.message_cache.reclaim_idle_pages()
        if self.active:
            await asyncio.wait(self.active, timeout=self.idle_delay, return_when=asyncio.FIRST_COMPLETED)
        else:
            await asyncio.sleep(self.idle_delay)
            self.consecutive_errors = 0
        self.idle_delay = min(1.0, self.idle_delay * 2)

    async def _iteration(self):
        worker = self.worker
        for done in tuple(self.active):
            if done.done():
                del self.active[done]
                done.result()
                self.consecutive_errors = 0
        scheduled = any(getattr(item, "source", None) == "subscription" for item in self.active.values())
        if await self._wait_for_admission(scheduled):
            return
        if scheduled:
            job = await worker.queue_consumer.get_job(interactive_only=True)
        else:
            job = await worker.queue_consumer.get_job()
        if not worker.running:
            return
        if job:
            await self._admit(job)
        else:
            await self._idle()

    async def _wait_for_admission(self, scheduled):
        worker = self.worker
        if self.active and (
            len(self.active) - int(scheduled) >= 2 or worker.session_invalid
            or worker._pending_deliveries or worker.queue_consumer.recovery_pending is True
        ):
            await asyncio.wait(self.active, return_when=asyncio.FIRST_COMPLETED)
            return True
        if worker._pending_deliveries and time.monotonic() >= worker._next_delivery_retry:
            worker._next_delivery_retry = time.monotonic() + 5.0
            await worker._resume_confirmed_deliveries()
        if worker.session_invalid:
            await asyncio.sleep(30)
            return True
        if worker._pending_deliveries and worker.queue_consumer.recovery_pending is True:
            await asyncio.sleep(1)
            return True
        if worker.router:
            worker.router.rewarm()
            _, _, wait = await worker.router.status()
            if wait:
                await asyncio.sleep(min(2, wait / 1000))
                return True
        return False

    async def _run_iterations(self):
        while self.worker.running:
            try:
                await self._iteration()
            except KeyboardInterrupt:
                logger.info("Worker interrupted")
                break
            except Exception as error:
                self.consecutive_errors += 1
                logger.error("Error in main loop (%d/%d): %s", self.consecutive_errors,
                             self.max_errors, error, exc_info=True)
                if self.consecutive_errors >= self.max_errors:
                    logger.critical(
                        "main loop: %d consecutive errors → hard exit, "
                        "supervisor (Docker restart policy) перезапустит контейнер",
                        self.consecutive_errors,
                    )
                    sys.exit(1)
                await asyncio.sleep(main_loop_backoff(self.consecutive_errors))
        if self.active and not self.worker.running:
            await asyncio.wait(self.active)

    async def run(self):
        worker = self.worker
        worker.running = True
        logger.info("🔄 Worker ready, waiting for jobs...")
        if worker.message_cache and worker.message_cache.enabled and worker.control_redis:
            worker._cache_stats_task = asyncio.create_task(worker._cache_stats_loop())
        background = [
            asyncio.create_task(publish_liveness(worker), name="worker-liveness"),
            asyncio.create_task(renew_waiting_leases(worker), name="queued-export-leases"),
            asyncio.create_task(worker._review_recovery_queue(), name="recovery-review"),
            asyncio.create_task(worker._retry_scheduled_acks(), name="scheduled-ack-retry"),
            asyncio.create_task(worker._retire_scheduled_deliveries(), name="scheduled-retirement"),
        ]
        try:
            await self._run_iterations()
        except asyncio.CancelledError:
            logger.info("Worker cancelled")
        finally:
            if self.active:
                for task in self.active:
                    task.cancel()
                await asyncio.gather(*self.active, return_exceptions=True)
            for task in background:
                task.cancel()
            await asyncio.gather(*background, return_exceptions=True)
            worker._LIVENESS_FILE.unlink(missing_ok=True)
            if self.queue_update:
                self.queue_update.cancel()
                await asyncio.gather(self.queue_update, return_exceptions=True)
            await worker.cleanup()


async def run_ready_loop(worker):
    await _ReadyLoop(worker).run()
