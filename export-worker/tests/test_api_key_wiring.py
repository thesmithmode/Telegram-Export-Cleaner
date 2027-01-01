
import re
from http.server import BaseHTTPRequestHandler, HTTPServer
from threading import Thread
from pathlib import Path
import pytest

from config import settings

from java_client import JavaBotClient


REPO_ROOT = Path(__file__).resolve().parents[2]


# ---------------------------------------------------------------------------
# Regression: /api/** требует X-API-Key. Без этих проверок прод-деплой падает
# на ApiKeyFilter.<init> или worker получает 401 на каждый /api/convert.
# ---------------------------------------------------------------------------


class TestJavaClientApiKeyHeader:

    @pytest.mark.asyncio
    async def test_keeps_x_api_key_out_of_default_client_headers(self, monkeypatch):
        monkeypatch.setattr(settings, "JAVA_API_KEY", "super-secret")
        client = JavaBotClient()
        try:
            assert "X-API-Key" not in client._http_client.headers
        finally:
            await client.aclose()

    def test_builds_java_api_headers_when_key_configured(self, monkeypatch):
        monkeypatch.setattr(settings, "JAVA_API_KEY", "super-secret")
        assert JavaBotClient._java_api_headers() == {"X-API-Key": "super-secret"}

    def test_omits_java_api_headers_when_key_empty(self, monkeypatch):
        monkeypatch.setattr(settings, "JAVA_API_KEY", "")
        assert JavaBotClient._java_api_headers() == {}

    @pytest.mark.asyncio
    async def test_sends_x_api_key_only_on_java_convert_request(self, tmp_path, monkeypatch):
        path = tmp_path / "result.json"
        path.write_bytes(b'{"messages":[]}')
        requests = []

        statuses = []

        async def record_response(response):
            statuses.append(response.status_code)

        class Receiver(BaseHTTPRequestHandler):
            timeout = 5

            def parse_request(self):
                if not super().parse_request():
                    return False
                body = self.rfile.read(int(self.headers["Content-Length"]))
                requests.append((self.command, self.path, self.headers.get_all("X-API-Key"), body))
                return True

        with HTTPServer(("127.0.0.1", 0), Receiver) as server:
            monkeypatch.setenv("no_proxy", "127.0.0.1")
            monkeypatch.setattr(settings, "JAVA_API_BASE_URL", f"http://127.0.0.1:{server.server_port}")
            monkeypatch.setattr(settings, "JAVA_API_KEY", "super-secret")
            client = JavaBotClient(max_retries=0)
            client._http_client.event_hooks["response"].append(record_response)
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                # BaseHTTPRequestHandler rejects POST with HTTP 501.
                assert await client._upload_file_to_java(str(path)) is None
                assert statuses == [501]
                [(method, target, keys, body)] = requests
                assert (method, target, keys) == ("POST", "/api/convert", ["super-secret"])
                assert b'name="file"; filename="result.json"' in body
                assert path.read_bytes() in body
                assert "X-API-Key" not in client._http_client.headers
            finally:
                server.shutdown()
                thread.join()
                await client.aclose()


class TestDeploymentWiring:

    def test_application_properties_maps_env_to_api_key(self):
        props = (REPO_ROOT / "src/main/resources/application.properties").read_text(encoding="utf-8")
        assert "spring.config.import=optional:configtree:/run/secrets/" in props
        assert re.search(r"^api\.key=\$\{JAVA_API_KEY:?\}?", props, re.MULTILINE), (
            "application.properties должен содержать 'api.key=${JAVA_API_KEY:}', "
            "иначе Spring не увидит env var и ApiKeyFilter упадёт на старте."
        )

    def test_compose_prod_exposes_key_to_java_bot(self):
        compose = (REPO_ROOT / "docker-compose.prod.yml").read_text(encoding="utf-8")
        java_bot_block = _extract_service_block(compose, "java-bot")
        assert "source: java_api_key" in java_bot_block and "target: JAVA_API_KEY" in java_bot_block
        assert "JAVA_API_KEY=${JAVA_API_KEY}" not in java_bot_block, (
            "JAVA_API_KEY должен передаваться через Compose secret, не environment"
        )

    def test_compose_prod_exposes_key_to_python_worker(self):
        compose = (REPO_ROOT / "docker-compose.prod.yml").read_text(encoding="utf-8")
        worker_block = _extract_service_block(compose, "python-worker")
        assert "source: java_api_key" in worker_block and "target: JAVA_API_KEY" in worker_block
        assert "JAVA_API_KEY=${JAVA_API_KEY}" not in worker_block, (
            "JAVA_API_KEY должен передаваться через Compose secret, не environment"
        )

    def test_compose_secrets_are_readable_by_nonroot_service_users(self):
        for compose_name in ("docker-compose.yml", "docker-compose.prod.yml"):
            compose = (REPO_ROOT / compose_name).read_text(encoding="utf-8")
            assert "source: java_api_key" in compose
            assert 'uid: "100"' in compose and 'gid: "101"' in compose
            assert 'uid: "999"' in compose and 'gid: "999"' in compose
            assert "mode: 0400" in compose

    def test_worker_settings_load_existing_credentials_from_secret_files(self, tmp_path, monkeypatch):
        from config import Settings

        names = {
            "TELEGRAM_API_ID": "12345",
            "TELEGRAM_API_HASH": "telegram-hash",
            "TELEGRAM_SESSION_STRING": "session-string",
            "JAVA_API_KEY": "internal-api-key",
            "REDIS_PASSWORD": "redis-password",
        }
        for name, value in names.items():
            (tmp_path / name).write_text(value, encoding="utf-8")
            monkeypatch.delenv(name, raising=False)

        settings = Settings(_env_file=None, _secrets_dir=tmp_path)
        assert settings.TELEGRAM_API_ID == 12345
        assert settings.TELEGRAM_API_HASH == "telegram-hash"
        assert settings.TELEGRAM_SESSION_STRING == "session-string"
        assert settings.JAVA_API_KEY == "internal-api-key"
        assert settings.REDIS_PASSWORD == "redis-password"

    def test_build_workflow_writes_key_to_env_file(self):
        build = (REPO_ROOT / ".github/workflows/build.yml").read_text(encoding="utf-8")
        assert "JAVA_API_KEY: ${{ secrets.JAVA_API_KEY }}" in build, (
            "build.yml должен передавать JAVA_API_KEY в безопасное окружение шага deploy"
        )
        assert "write_env JAVA_API_KEY" in build, (
            "build.yml должен записывать JAVA_API_KEY в .env через экранирующий helper"
        )
        assert "echo \"JAVA_API_KEY=${{ secrets.JAVA_API_KEY }}\"" not in build, (
            "build.yml не должен подставлять секрет в удалённый shell-скрипт"
        )

    def test_traefik_smoke_reads_unquoted_domain_from_generated_env(self):
        build = (REPO_ROOT / ".github/workflows/build.yml").read_text(encoding="utf-8")
        assert "config --environment | sed -n 's/^TRAEFIK_DASHBOARD_DOMAIN=//p'" in build, (
            "Traefik smoke должен получить значение через Compose parser без dotenv-кавычек"
        )
        assert "grep '^TRAEFIK_DASHBOARD_DOMAIN=' .env" not in build, (
            "сырой grep сохраняет кавычки write_env и ломает Traefik Host matcher"
        )
        assert ". ./.env" not in build, (
            "Compose dotenv нельзя исполнять как shell-файл: правила escaping различаются"
        )

    def test_env_writer_uses_compose_compatible_escaping(self):
        build = (REPO_ROOT / ".github/workflows/build.yml").read_text(encoding="utf-8")
        assert r"value=${value//\\/\\\\}" in build, (
            "write_env должен сначала экранировать backslash для Compose dotenv"
        )
        assert r'value=${value//\"/\\\"}' in build, (
            "write_env должен экранировать двойную кавычку в double-quoted dotenv"
        )
        assert r"value=${value//\$/\$\$}" in build, (
            "write_env должен удваивать dollar, чтобы Compose не интерполировал секрет"
        )
        assert "printf '%s=\"%s\"\\n' \"$name\" \"$value\"" in build
        assert "value=${value//\'/\'\\\'\'}" not in build, (
            "shell-конкатенация кавычек не поддерживается Docker Compose dotenv parser"
        )

    def test_rollback_restarts_compose_with_rollback_tag(self):
        build = (REPO_ROOT / ".github/workflows/build.yml").read_text(encoding="utf-8")
        assert "PREV_JAVA_ID=$(docker inspect --format='{{.Image}}' telegram-export-java-bot" in build
        assert "PREV_WORKER_ID=$(docker inspect --format='{{.Image}}' telegram-export-worker" in build
        assert "IMAGE_TAG=rollback previous_compose" in build, (
            "откат должен поднимать старый тег с предыдущей Compose-конфигурацией"
        )
        assert 'if [ -z "$PREV_JAVA_ID" ] || [ -z "$PREV_WORKER_ID" ]; then' in build, (
            "неполная rollback-точка должна останавливать стек, а не запускать смешанную версию"
        )

    def test_deploy_backs_up_cache_before_recreating_worker(self):
        build = (REPO_ROOT / ".github/workflows/build.yml").read_text(encoding="utf-8")
        backup = 'TELEGRAM_CLEANER_BASE="$HOST_DATA_PATH" "$BACKUP_SCRIPT"'
        first_up = "candidate_compose up -d --remove-orphans"

        assert "source: docker-compose.prod.yml,.env,ops/backup-cache.sh" in build, (
            "deploy должен копировать WAL-safe backup script на production host"
        )
        assert 'case "$HOST_DATA_PATH" in' in build and "/*) ;;" in build, (
            "backup нельзя запускать с пустым или относительным HOST_DATA_PATH"
        )
        assert 'BACKUP_SCRIPT="$DEPLOY_CANDIDATE/ops/backup-cache.sh"' in build
        assert backup in build, "production deploy должен создавать cache snapshot"
        assert build.index(backup) < build.index(first_up), (
            "snapshot обязан завершиться до compose up, который запускает новый worker"
        )

    def test_backup_names_are_unique_within_the_same_day(self):
        script = (REPO_ROOT / "ops/backup-cache.sh").read_text(encoding="utf-8")

        assert "+%Y%m%dT%H%M%S.%NZ" in script, (
            "backup filename должен различать несколько snapshot в одни UTC-сутки"
        )
        assert '-$$"' in script, (
            "PID не позволяет двум отдельным запускам выбрать одинаковое имя"
        )


def _extract_service_block(compose: str, service: str) -> str:
    """Грубый срез YAML-блока сервиса до следующего сервиса того же уровня."""
    lines = compose.splitlines()
    start = None
    for i, line in enumerate(lines):
        if line.startswith(f"  {service}:"):
            start = i
            break
    assert start is not None, f"service {service} не найден в compose"
    end = len(lines)
    for j in range(start + 1, len(lines)):
        stripped = lines[j]
        if stripped.startswith("  ") and not stripped.startswith("   ") and stripped.rstrip().endswith(":"):
            end = j
            break
    return "\n".join(lines[start:end])
