# Telegram Export Cleaner

Телеграм-бот для выгрузки истории чатов в текстовый файл.

👉 **Попробовать прямо сейчас: [@Export_Cleaner_bot](https://t.me/Export_Cleaner_bot)**

---

## Что умеет

- Экспортирует историю публичных групп, супергрупп и каналов по `@username` или `https://t.me/...` ссылке
- Выбор периода: весь чат, последние 24ч / 3 / 7 / 30 дней или произвольный диапазон дат
- Поддержка форумных топиков (`https://t.me/channel/TOPIC_ID`)
- Отмена подсчёта и выгрузки командой `/cancel` или кнопкой в чате; уже начавшуюся передачу результата прервать нельзя
- Кэш сообщений на диске — повторный экспорт того же чата быстрее
- Фильтрация по ключевым словам через REST API
- UI бота на 10 языках (выбор при `/start`, смена через `/settings`); язык
  синхронизируется с дашбордом

---

## Как пользоваться ботом

1. Открыть [@Export_Cleaner_bot](https://t.me/Export_Cleaner_bot)
2. Отправить `/start`
3. Отправить `@username` или `https://t.me/...` ссылку на публичную группу, супергруппу или канал
4. Выбрать диапазон дат кнопками
5. Получить `output.txt`

Во время экспорта исходное сообщение содержит кнопку отмены и обновляется статусом очереди и прогресса. `/cancel` и кнопка отменяют экспорт до начала передачи результата; бот подтверждает отмену только после остановки задачи и фиксации финального состояния в Redis. Если Redis временно недоступен, worker повторяет фиксацию; при рестарте задача восстановится из staging и завершит отмену до продолжения экспорта. Java повторяет финальное уведомление, пока Telegram не примет обновление. Если передача результата уже началась и её нельзя прервать, бот сообщит об этом вместо обещания отмены. Освободившуюся бронь можно сразу использовать для нового экспорта.

---

## Запустить локально (Docker)

```bash
git clone https://github.com/thesmithmode/Telegram-Export-Cleaner
cd Telegram-Export-Cleaner
cp .env.example .env
# заполнить TELEGRAM_API_ID, TELEGRAM_API_HASH, TELEGRAM_BOT_TOKEN
docker compose up -d
```

Проверить что всё поднялось:
```bash
curl http://localhost:8080/api/health
# {"status":"UP"}
```

---

## REST API

Конвертация экспорта Telegram Desktop (`result.json`) без бота. Все запросы
к `/api/**` (кроме `/api/health`) требуют заголовок `X-API-Key: $JAVA_API_KEY`:

```bash
curl -X POST http://localhost:8080/api/convert \
  -H "X-API-Key: $JAVA_API_KEY" \
  -F "file=@result.json" \
  -F "startDate=2024-01-01" \
  -F "endDate=2024-12-31" \
  -o output.txt
```

Параметры: `startDate`, `endDate` (YYYY-MM-DD), `keywords`, `excludeKeywords` (CSV).
По умолчанию `/api/**` опубликован только во внутреннюю Docker-сеть; чтобы
обращаться снаружи — настроить Traefik route с auth (см. `docs/SETUP.md`).

---

## Архитектура

```
Telegram Bot (Java/Spring Boot)
    │  ставит задачу в очередь
    ▼
Redis (очереди + статусы)
    │  воркер забирает задачу
    ▼
Python Worker (Pyrogram)
    │  тянет сообщения из Telegram API
    │  кэширует в SQLite
    ▼
Java API (POST /api/convert)
    │  форматирует и стримит текст
    ▼
Пользователь получает output.txt
```

- **Java** — бот, REST API, управление сессиями
- **Python** — Telegram API через Pyrogram, SQLite-кэш, очередь
- **Redis** — очереди задач, статусы, дедупликация

Обработчик статистики автоматически продолжает чтение Redis после временного
сбоя с паузой 30 секунд между неудачными попытками. В штатном режиме
дополнительных проверок Redis нет; детали — в [docs/DASHBOARD.md](docs/DASHBOARD.md#ingestion-redis-streams).
После сохранения экспорта кеш затронутых графиков сбрасывается, поэтому
следующая загрузка графика сразу видит новые данные без ожидания пятиминутного TTL.

Worker также извлекает текст из расширенных Telegram Instant View/CachedPage
публикаций (таблицы, раскрывающиеся блоки и media captions), когда у сообщения
нет обычного текста или подписи. При изменении canonical extraction версия
SQLite-кэша инвалидируется, чтобы ранее пропущенные публикации были загружены
из Telegram повторно.

Production deploy перед обновлением контейнеров автоматически создаёт WAL-safe
backup SQLite-кэша и останавливается, если snapshot или integrity check не прошли.

Подробнее: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)

---

## Переменные окружения

Обязательные:

| Переменная | Описание |
|---|---|
| `TELEGRAM_API_ID` | Из [my.telegram.org/apps](https://my.telegram.org/apps) |
| `TELEGRAM_API_HASH` | Из [my.telegram.org/apps](https://my.telegram.org/apps) |
| `TELEGRAM_BOT_TOKEN` | От [@BotFather](https://t.me/BotFather) |
| `JAVA_API_KEY` | Секрет между java-bot и worker (`openssl rand -hex 32`) |

Рекомендуемые:

| Переменная | Описание |
|---|---|
| `TELEGRAM_SESSION_STRING` | Pyrogram session для стабильной авторизации |
| `CACHE_MAX_DISK_GB` | Лимит SQLite-кэша (по умолчанию 25 GB) |
| `EXPORT_ARTIFACT_MAX_DISK_GB` | Лимит optional txt artifact-cache (`0` = `min(5GB, 20% CACHE_MAX_DISK_GB)`) |
| `EXPORT_TEMP_DIR` | Каталог временных файлов больших экспортов |
| `EXPORT_MIN_FREE_DISK_MB` | Минимальный резерв свободного диска для streaming export |

Полный список переменных и значения по умолчанию — [`.env.example`](.env.example).
Описание установки и настройки — [docs/SETUP.md](docs/SETUP.md).

---

## Подписки на периодические экспорты

Пользователь может создать подписку на публичный чат по `@username` или `https://t.me/...` и получать автоматический экспорт с выбранной периодичностью (раз в день / 2 / 3 дня / неделю). Управление — через дашборд (`/dashboard/subscriptions`). Бот отправляет готовый файл в ЛС. Раз в 7 дней приходит запрос подтверждения с inline-кнопкой; если не подтвердить за 48 ч — подписка архивируется.

Ограничения alpha-теста:
- Не более 1 активной подписки на пользователя
- Максимальный период — 7 дней
- Времена подписок — строго МСК (UTC+3)

См. подробности в [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#subscriptions) и [docs/DASHBOARD.md](docs/DASHBOARD.md#subscriptions).

Планировщик открывает окно запуска за 5 минут до желаемого времени и ставит подписки только на свободный worker как низкоприоритетные фоновые задачи. Позиционные сообщения бота учитывают только ожидающие ручные экспорты; idle-check планировщика учитывает также очередь подписок.

---

## Документация

- [docs/SETUP.md](docs/SETUP.md) — установка и настройка
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — архитектура и data flow
- [docs/API.md](docs/API.md) — REST API
- [docs/BOT.md](docs/BOT.md) — сценарии бота
- [docs/PYTHON_WORKER.md](docs/PYTHON_WORKER.md) — воркер и кэш
- [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) — разработка

## Обратная связь

В разделе «О проекте» есть ссылка на канал [RLOD](https://t.me/rlod_tg)
и форма обратной связи: одно сообщение раз в пять минут. Администратор может
запретить и разрешить обратную связь отправителю кнопками под сообщением в боте.
Запрет сохраняется после перезапуска и не ограничивает экспорт.
Подробнее: [docs/DASHBOARD.md](docs/DASHBOARD.md#обратная-связь-и-канал-автора).
