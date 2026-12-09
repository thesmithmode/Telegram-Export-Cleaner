# Development

## Технологии

- Java 21, Spring Boot 3.4.4
  - Spring Security (3 filter chains: actuator / dashboard / api)
  - Spring Actuator (`/actuator/health` публичен, остальное `denyAll`)
  - Spring Data JPA (Hibernate) + SQLite + Liquibase (миграции)
  - Bean Validation (jakarta.validation) на `/api/convert`
  - Thymeleaf (SSR дашборд)
  - Caffeine (in-memory cache)
- Python 3.11 (Pyrogram worker, httpx, redis.asyncio)
- Redis 7
- Docker Compose v2

---

## Структура репозитория

- `src/main/java/com/tcleaner/` — Java приложение (bot + API + core).
- `src/test/java/com/tcleaner/` — Java тесты.
- `export-worker/` — Python worker.
- `export-worker/tests/` — Python тесты.
- `docs/` — проектная документация.

---

## Локальный запуск

```bash
cp .env.example .env
# заполните обязательные env

docker compose up -d
curl http://localhost:8080/api/health
```

---

## Проверки и тесты

> **Тесты запускаются только в GitHub Actions CI**, не локально.
> Push в любую ветку → CI прогоняет Java + Python тесты.
> Локально — только статические проверки.

### Проверки реальных ИИ-провайдеров

Обычный CI блокирует сборку при ошибках unit-тестов с подставным транспортом,
включая нарушения request/response-контрактов адаптеров. Live smoke не заменяют
эти тесты: временные сетевые ошибки, недоступная квота или модели и ошибки
авторизации провайдера выводятся как предупреждение и не блокируют сборку.
Отсутствующий ключ также пропускает live-запрос с предупреждением.

Z.ai smoke запускается только на `dev` и `API-key`. OpenRouter smoke запускается
раз в неделю по понедельникам в 06:30 UTC либо вручную через GitHub Actions; он
доступен только после попадания workflow в `main`, и ручной запуск с другой
ветки пропускается. Для него используется GitHub Actions secret
`OPENROUTER_API_KEY`. Проверка посылает ровно один синтетический запрос к
`openrouter/free`, без повторов и выбора платной модели. Полученный ответ должен
содержать контрольный идентификатор; нарушение этого контракта оставляет тест
красным.

Быстрые технические проверки локально:

```bash
git diff --check                   # whitespace / merge markers
mvn -q -DskipTests compile         # Java компиляция (без тестов)
python -m py_compile export-worker/*.py  # Python синтаксис
```

Полные тесты (Java JUnit 5 + AssertJ + Embedded Redis, Python pytest + AsyncMock):
ждать зелёный статус CI на push.

---

## Когда обновлять документацию

Обновляйте `README.md` и `docs/*`, если меняются:
- контракт API (`/api/convert`, параметры, ошибки),
- модель очередей/ключей Redis,
- поведение worker-а (cache/recovery/cancel),
- обязательные env-переменные и шаги деплоя.

---

## Стиль коммитов

Рекомендуемый формат префикса:
- `FEAT:`
- `FIX:`
- `DOCS:`
- `REFACTOR:`
- `TEST:`
- `CHORE:`

---

## Pinning policy для зависимостей

- **Java/Maven**: версии каркасных артефактов наследуются из Spring Boot BOM,
  но любые версии, влияющие на runtime-поведение или security (Caffeine,
  Liquibase, sqlite-jdbc, telegrambots), **зафиксированы явно в `pom.xml`**.
  Без этого `mvn dependency:tree` после bump'а Spring Boot мог бы тихо
  поменять major-версии. Изменение пина — отдельный PR с обоснованием.
- **Python/pip**: `requirements.txt` использует `==X.Y.Z` (без `~=`/`>=`).
  Каждая версия закрепляется на тестируемом релизе; bump = правка строки
  + прогон CI. `pip-audit` запускается в CI на каждый push.
- **GitHub Actions**: third-party actions (`appleboy/scp-action`,
  `appleboy/ssh-action`) запинены **на SHA**, не на тег — supply-chain
  риск (тег можно перенести). Bump через `gh api repos/.../git/refs/tags/<TAG>`.
- **Docker base images**: `eclipse-temurin:21-jre-alpine`, `python:3.11-slim`,
  `redis:7-alpine` — major+minor зафиксированы. Digest-pin (`@sha256:...`)
  опционально, по риск-аппетиту проекта.

---

## Pre-commit hooks

`.pre-commit-config.yaml` в корне настраивает gitleaks + базовые file-санитайзеры.

```bash
pip install pre-commit
pre-commit install              # ставит hook в .git/hooks/pre-commit
pre-commit run --all-files      # прогон руками по всему репо
```

Зачем: репо публичный → случайно закоммиченный Telegram bot token / API hash
требует ротации всех env (отзыв через `@BotFather` + redeploy CI).

## Проверка ИИ-анализа в dev

По умолчанию анализ выключен. Для dev задайте `AI_MASTER_KEY` (32 случайных байта в Base64) только Java-сервису через серверное хранилище секретов. Для Java и воркера установите `AI_ANALYSIS_ENABLED=true`. Оба сервиса используют существующий `JAVA_API_KEY` для внутренней регистрации предложений анализа. Не передавайте мастер-ключ воркеру, в Git, в БД или на клиент. При неверном или отсутствующем мастер-ключе обычный экспорт работает.

Ключи клиентов и снимки раздельно шифруются AES-256-GCM с новым nonce для каждой записи и привязкой к владельцу. При ротации запустите Java с новым `AI_MASTER_KEY` и прежним значением в `AI_PREVIOUS_MASTER_KEY`, затем замените сохранённые пользовательские ключи через бот. Снимки истекут сами. Уберите прежнее значение, когда старые записи уже не нужны. Старые бэкапы могут содержать прежние зашифрованные записи, поэтому для немедленного отзыва ключа удалите его также у провайдера. Не включайте дампы HTTP-запросов, заголовков, сообщений Telegram или SQL-параметров.

Модели и цены редактируются в `src/main/resources/ai-models.json`. Первая модель каждого провайдера используется по умолчанию. Неизвестный тариф оставляйте пустым. Для дополнительного OpenAI-совместимого сервиса администратор задаёт доверенный HTTPS base URL (`AI_CUSTOM_BASE_URL`, включая API-префикс вроде `/v1`) и модель по умолчанию (`AI_CUSTOM_MODEL`). Подключение появится в «Управление API-ключами». Бот принимает ключ и ID модели, но не URL из чата. При смене адреса создаётся новое подключение и нужен новый ввод ключа. Старый ключ к новому адресу не отправляется. Не настраивайте внутренние адреса, редиректы или непроверенный сервис.

Тесты `AiProvidersTest`, `AiAnalysisTest`, `BotAiFlowTest` и `test_ai_export_offer.py` используют синтетические данные и подставные Telegram/ИИ API. Ни реальный Telegram, ни провайдеры не нужны.
