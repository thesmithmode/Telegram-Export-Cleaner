# Разработка

## Компоненты

- Java 21, Spring Boot, Maven, SQLite и Liquibase — приложение в `src/`.
- Python и Kurigram — воркер в `export-worker/`.
- Redis — очередь задач и события.
- Docker Compose — локальное и серверное окружение.

## Локальная среда

Настройка переменных и запуск контейнеров описаны в [SETUP.md](SETUP.md).
Java-тесты находятся в `src/test/`, Python-тесты — в `export-worker/tests/`.

## Проверки

```bash
git diff --check
mvn -DskipTests compile
python -m py_compile export-worker/*.py
```

Полный набор тестов запускается в GitHub Actions. Порог JaCoCo составляет 95%
отдельно для строк и ветвей. При изменении схемы проверяется совместимость
миграций с `origin/main`. Java-интеграционные тесты
используют отдельный Redis. При локальном запуске задайте
`TEC_TEST_REDIS_HOST` и `TEC_TEST_REDIS_PORT` для тестового экземпляра:
одна из проверок меняет его `maxmemory`.

Проверки реальных AI-провайдеров запускаются отдельно от обычных тестов и требуют
явного включения и ключей соответствующего провайдера. Workflow
`api-live.yml` использует синтетические данные.

## Pre-commit

```bash
pip install pre-commit
pre-commit install
pre-commit run --all-files
```

Проверка `python3 ops/check-public-files.py` читает индекс Git, включая
принудительно добавленные файлы. Она блокирует локальные настройки, базы,
архивы и характерные форматы Telegram Desktop. Gitleaks дополнительно
проверяет изменения на секреты. Перед отправкой просмотрите `git diff --cached`. Не добавляйте в Git
`.env`, сессии Telegram, базы данных и ключи.

## Документация

При изменении API, очередей, поведения воркера или переменных окружения
обновляйте соответствующие разделы в `docs/` и примеры конфигурации.
