# Рабочий процесс и проверки

Указатель: [AGENTS.md](../../AGENTS.md).

## Workflow

- Работать от текущей ветки проекта; `main` не трогать без явной команды пользователя.
- Ветки для экспериментов из `.codex/autoresearch/program.md`: `ux-fast`, не мержить в `main`/`dev` напрямую.
- После завершения и проверки задачи сразу коммитить изменения и отправлять рабочую ветку в GitHub, если пользователь или инструкции проекта прямо не требуют оставить работу локально.
- Push в любую ветку запускает CI с Java + Python тестами.
- Production deploy описан в `docs/SERVER_SETUP.md`; mutating действия на prod только через согласованный deploy/rollback pipeline.
- Секреты только в `.env`, GitHub Secrets или переменных окружения. Не печатать значения токенов/API hash/API key в чат, stdout, логи или коммиты.

## Проверки

- Локально быстрые проверки: `git diff --check`, `mvn -q -DskipTests compile`, `python -m py_compile export-worker/*.py`.
- Полные Java/Python тесты выполняются в GitHub Actions CI.
- Если меняется API, очередь Redis, worker cache/recovery/cancel, env или deploy — обновить `README.md` и `docs/*`.
- Если меняется canonical извлечение текста Telegram-сообщения — обновить content version кэша; одного `EXPORT_TEXT_FORMAT_VERSION` недостаточно.
- JaCoCo блокирует Java-сборку, если покрытие строк или ветвей по проекту ниже 95%. Тесты должны проверять контракт и выявлять его нарушение. При исправлении поведения сначала воспроизведи сбой тестом, затем внеси правку и проверь, что тест проходит.
- В `API-key` репозитория `thesmithmode/Telegram-Export-Cleaner` CI проверяет Z.ai через рабочий Java-адаптер. Тест использует секрет Actions `ZAI_API_KEY` и тот же короткий запрос проверки ключа (32 токена), который бот отправляет бесплатной модели Z.ai по умолчанию.

## Кодовые правила

- Java: Spring Boot BOM задает каркасные версии, runtime/security зависимости фиксировать явно в `pom.xml`.
- Python: `requirements.txt` pin через `==X.Y.Z`, без `~=` и `>=`.
- GitHub Actions third-party actions pin на SHA, не на tag.
- Docker base images фиксировать минимум major+minor; digest-pin по риску задачи.
- Не добавлять новые managed external services без явного согласования.

## Почему такое решение, даже если кажется странным:

- Autoresearch и agent-memory перенесены в `.codex/`, потому что это полезный агентский контекст, а не runtime-настройки старого инструмента.
- Локальные settings-файлы старого инструмента не переносятся в проектные инструкции: это настройки запуска, а не проектные правила.
- Полные тесты не запускаются локально по умолчанию, потому что `docs/DEVELOPMENT.md` фиксирует CI-only полные проверки; локально используются дешевые sanity gates.
