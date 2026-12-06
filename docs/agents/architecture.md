# Архитектура и источники

Указатель: [AGENTS.md](../../AGENTS.md).

## Что это

Telegram Export Cleaner — Telegram-бот и REST API для выгрузки истории чатов в текстовый файл. Архитектура: Java 21 + Spring Boot 3.4.4 для бота, API и dashboard; Python 3.11 worker через Pyrogram; Redis 7 для очередей; SQLite/Liquibase для dashboard; Docker Compose для локального и production запуска.

## Где смотреть сначала

- `README.md` — продукт, локальный запуск, REST API, общая архитектура.
- `docs/ARCHITECTURE.md` — data flow и подписки.
- `docs/DEVELOPMENT.md` — структура, проверки, pinning policy.
- `docs/API.md`, `docs/BOT.md`, `docs/PYTHON_WORKER.md`, `docs/DASHBOARD.md` — контракты слоев.
- `.codex/autoresearch/` — локальный контекст эксперимента dashboard UX optimization.
- `.codex/agent-memory/code-reviewer/` — память code-review по архитектурным рискам.

## Инварианты архитектуры

- Java владеет ботом, REST API, session/status orchestration и dashboard.
- Python worker владеет Telegram API через Pyrogram, SQLite-кэшем сообщений и выполнением export jobs.
- Redis — граница очередей и статусов; не ломать приоритеты `express`, `main`, `subscription`.
- `/api/**` кроме `/api/health` требует `X-API-Key: $JAVA_API_KEY`.
- Dashboard живет в том же Spring Boot процессе под `/dashboard/**`.
- UI бота поддерживает 10 языков; тексты держать в `src/main/resources/bot_messages[_<lang>].properties`.
