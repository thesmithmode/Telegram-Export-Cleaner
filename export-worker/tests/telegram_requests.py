"""Inspect actual outbound forms while the HTTPS proxy port refuses connections."""
from contextlib import contextmanager
from email.parser import BytesParser
from email.policy import default
import os
import socket
from urllib.parse import parse_qsl

import pytest_asyncio
from redis.asyncio import Redis

from java_client import JavaBotClient
from main import ExportWorker
from tests.worker_settings import worker_settings


@contextmanager
def telegram_offline():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        proxy = f"http://127.0.0.1:{sock.getsockname()[1]}"
        env = {"https_proxy": proxy, "no_proxy": "localhost,127.0.0.1"}
        env.update({name.upper(): value for name, value in env.items()})
        saved = {key: os.environ.get(key) for key in env}
        os.environ.update(env)
        try:
            yield
        finally:
            for key, old in saved.items():
                if old is None:
                    os.environ.pop(key, None)
                else:
                    os.environ[key] = old


def observe_requests(client):
    requests = []

    async def record(request):
        requests.append(request)
        if request.url.host == "api.telegram.org":
            await request.aread()

    client._http_client.event_hooks["request"].append(record)
    return requests


def form(request):
    assert request.method == "POST"
    assert request.headers["content-type"] == "application/x-www-form-urlencoded"
    return dict(parse_qsl(request.content.decode(), keep_blank_values=True, strict_parsing=True))


def parts(request):
    assert request.method == "POST"
    assert request.headers["content-type"].startswith("multipart/form-data;")
    header = f'Content-Type: {request.headers["content-type"]}\r\n\r\n'.encode()
    body = BytesParser(policy=default).parsebytes(header + request.content)
    assert body.is_multipart()
    return {p.get_param("name", header="content-disposition"): p for p in body.iter_parts()}


def methods(requests):
    return [request.url.path.rsplit("/", 1)[-1] for request in requests]


@pytest_asyncio.fixture
async def delivery(real_java_service, tmp_path):
    base_url, key, cache = real_java_service
    redis_port = cache.connection_pool.connection_kwargs["port"]
    with telegram_offline(), worker_settings(
        JAVA_API_BASE_URL=base_url, JAVA_API_KEY=key, EXPORT_TEMP_DIR=str(tmp_path),
        TELEGRAM_BOT_TOKEN="123:LOCAL_TEST", RETRY_BASE_DELAY=0, EXPORT_MIN_FREE_DISK_MB=1,
    ):
        async with Redis(host="127.0.0.1", port=redis_port, decode_responses=True) as redis:
            worker = ExportWorker()
            worker.control_redis = redis
            client = JavaBotClient(max_retries=2)
            client.delivery_receipt_lookup = worker._find_delivery_receipt
            client.delivery_receipt = worker._record_delivery_receipt
            try:
                yield client, observe_requests(client)
            finally:
                await client.aclose()
