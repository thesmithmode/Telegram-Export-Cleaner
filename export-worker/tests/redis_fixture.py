import asyncio
from contextlib import asynccontextmanager
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

import pytest_asyncio
import redis.asyncio as redis
from redis.exceptions import ConnectionError as RedisConnectionError


class RecordedRedis(redis.Redis):
    """Keep the actual command arguments, including attempts during outages."""

    async def execute_command(self, *args, **kwargs):
        self.commands.append(args)
        return await super().execute_command(*args, **kwargs)

    @asynccontextmanager
    async def disconnected(self):
        await self.connection_pool.disconnect()
        offline = self.socket_path.rename(self.socket_path.with_suffix(".offline"))
        try:
            yield
        finally:
            offline.rename(self.socket_path)

    def only_command(self, name):
        [args] = [cmd[1:] for cmd in self.commands if cmd[0] == name]
        return args


@pytest_asyncio.fixture
async def redis_client():
    with TemporaryDirectory(prefix="tec-") as directory:
        async with _server(Path(directory)) as client:
            yield client


@asynccontextmanager
async def _server(tmp_path):
    socket = tmp_path / "redis.sock"
    process = subprocess.Popen(
        ["redis-server", "--port", "0", "--unixsocket", str(socket),
         "--save", "", "--appendonly", "no", "--dir", str(tmp_path)],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    client = RecordedRedis(unix_socket_path=str(socket), decode_responses=True)
    client.commands = []
    client.socket_path = socket
    try:
        for _ in range(100):
            try:
                await client.ping()
                break
            except (RedisConnectionError, FileNotFoundError):
                if process.poll() is not None:
                    raise RuntimeError("redis-server exited before startup")
                await asyncio.sleep(0.05)
        else:
            raise RuntimeError("redis-server did not start")
        yield client
    finally:
        await client.aclose()
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
