import os
import socket
import subprocess
import time
import urllib.request
import urllib.error
from pathlib import Path

import pytest
import pytest_asyncio
from redis import Redis

from java_client import JavaBotClient
from tests.worker_settings import worker_settings


def _unused_local_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _stop_process(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=10)


def _wait_for_redis(process, port):
    deadline = time.monotonic() + 10
    while True:
        if process.poll() is not None:
            raise RuntimeError("Redis exited during startup")
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                return
        except OSError:
            if time.monotonic() >= deadline:
                raise RuntimeError("Redis did not start")
            time.sleep(0.1)


def _wait_for_java(process, base_url):
    deadline = time.monotonic() + 60
    while True:
        if process.poll() is not None:
            raise RuntimeError("Java service exited during startup")
        try:
            with urllib.request.urlopen(base_url + "/api/health", timeout=1) as response:
                if response.status == 200:
                    return
        except (OSError, urllib.error.URLError):
            pass
        if time.monotonic() >= deadline:
            raise RuntimeError("Java service did not become ready")
        time.sleep(0.2)


@pytest.fixture(scope="session")
def real_java_service(tmp_path_factory):
    root = Path(__file__).resolve().parents[2]
    jar = root / "target" / "telegram-cleaner-1.0.0.jar"
    assert jar.is_file(), "Build the current Java service JAR before running these tests"
    directory = tmp_path_factory.mktemp("java-client-service")
    redis_port = _unused_local_port()
    key = "local-integration-key-0123456789abcdef"
    redis_process = subprocess.Popen(
        ["redis-server", "--bind", "127.0.0.1", "--port", str(redis_port),
         "--save", "", "--appendonly", "no", "--dir", str(directory)],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    java_process = None
    try:
        _wait_for_redis(redis_process, redis_port)
        java_port = _unused_local_port()
        env = os.environ.copy()
        env.update(JAVA_API_KEY=key, TELEGRAM_BOT_TOKEN="", REDIS_PASSWORD="")
        java_process = subprocess.Popen(
            ["java", f"-Djava.io.tmpdir={directory}", "-jar", str(jar),
             "--server.address=127.0.0.1", f"--server.port={java_port}",
             f"--spring.servlet.multipart.location={directory}",
             f"--spring.datasource.url=jdbc:sqlite:{directory}/dashboard.db?date_class=text&journal_mode=WAL&foreign_keys=on",
             "--spring.data.redis.database=0",
             "--dashboard.stats.stream.enabled=false", "--dashboard.auth.bootstrap.enabled=false",
             "--dashboard.auth.admin.telegram-id=1", "--telegrambots.enabled=false",
             "--dashboard.mini-app.url=http://localhost:8080/dashboard/mini-app",
             "--spring.data.redis.host=127.0.0.1", f"--spring.data.redis.port={redis_port}",
             "--spring.data.redis.password="],
            cwd=directory, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        base_url = f"http://127.0.0.1:{java_port}"
        _wait_for_java(java_process, base_url)
        with Redis(host="127.0.0.1", port=redis_port, decode_responses=True) as cache:
            yield base_url, key, cache
    finally:
        if java_process is not None:
            _stop_process(java_process)
        _stop_process(redis_process)


@pytest_asyncio.fixture
async def java_api(real_java_service, tmp_path):
    base_url, key, _ = real_java_service
    with worker_settings(JAVA_API_BASE_URL=base_url, JAVA_API_KEY=key, EXPORT_TEMP_DIR=str(tmp_path),
                         TELEGRAM_BOT_TOKEN="", RETRY_BASE_DELAY=0, EXPORT_MIN_FREE_DISK_MB=1):
        client = JavaBotClient(max_retries=2)
        try:
            yield client
        finally:
            await client.aclose()
