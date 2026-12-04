# Architecture

## Компоненты

**Traefik v3 (prod)** — TLS termination (Let's Encrypt ACME), router
для `/dashboard/**` (Mini App auth) и `/api/**` (X-API-Key) с docker-label
маршрутизацией. `/api/**` опубликован только во внутреннюю сеть Docker
(см. `docker-compose.prod.yml`); снаружи — Mini App Dashboard.

**java-bot (Spring Boot :8080)**
- Telegram long-polling bot (`ExportBot`)
- Управление сессией и диалогом (`UserSession`)
- Постановка задач в Redis (`ExportJobProducer`)
- REST: `POST /api/convert`, `GET /api/health`
- Web Dashboard `/dashboard/**` (Thymeleaf + JSON API, SQLite)
- Stats ingestion из Redis Streams (`stats:events`) → SQLite dashboard.db

**export-worker (Python)**
- `QueueConsumer` — получение задач из Redis
- `TelegramClient` (Pyrogram) — экспорт сообщений
- `MessageCache` — кэш в SQLite
- `JavaBotClient` — отправка JSON в `/api/convert`

**Redis** — очереди задач, статусы, дедупликация, canonical mapping.

---

## Поток обработки

1. Пользователь → `@username` / `t.me` ссылка боту.
2. `ExportBot` → `ExportJobProducer.enqueue(...)`.
3. Producer: lock `active_export:{userId}` + metadata + payload в `telegram_export` / `telegram_export_express`.
4. Worker: `BLMOVE` atomically в staging → проверка доступа → нормализация chat ID → кэш hit/miss → Telegram API → JSON → `POST /api/convert`.
5. Java форматирует → текстовый файл → пользователь в Telegram.

---

## Redis ключи

**Очереди (по приоритету):**

| Очередь | Источник | Приоритет |
|---|---|---|
| `telegram_export_express` | cache-hit ручных экспортов | 1 (высший) |
| `telegram_export` | ручные без кэша | 2 |
| `telegram_export_subscription` | периодические подписки | 3 (низший) |

Staging: `telegram_export_*_processing` — crash-safe. Worker при старте recovery-дрейнит staging.

**Управление:**
- `active_export:{userId}` — запрет параллельного экспорта
- `cancel_export:{taskId}` — флаг запроса отмены (проверяется каждые 200 msg + FloodWait)
- `job:sending:{taskId}` — временный барьер против обещания отмены после начала передачи результата
- `queue_msg:{taskId}` — chat/message ID исходного сообщения бота; воркер редактирует его для очереди и прогресса и продлевает TTL heartbeat-ом
- `job:processing|completed|failed:{taskId}` — lifecycle маркеры
- `canonical:{input}` → canonical chat ID (кэш нормализации)
- `worker:heartbeat:{taskId}` — JSON `{ts, stage}` TTL 120s; piggybacked на cancel-poll. Observability для долгих экспортов без kill-логики.
- `stats:events` (Redis Stream) — события экспорта → Dashboard ingestion

---

## SQLite cache (worker)

Текущая схема cache coverage-based:
- `messages` — источник истины для экспортируемых сообщений: msgpack + `formatted_line`, `filter_text`, `format_version`.
- `chat_id_ranges` — видимые диапазоны реально сохраненных сообщений.
- `chat_id_coverage_ranges` — ID-диапазоны, уже проверенные в Telegram, включая пустые/удаленные gaps.
- `chat_date_ranges` — проверенные date-диапазоны.
- `chat_meta` — LRU и размер message-cache.
- `export_artifacts` — optional LRU metadata для готовых txt-файлов полного экспорта.

`store_messages()` обновляет сообщения, visible ranges и coverage ranges. Пустой gap после успешного Telegram-запроса фиксируется через coverage, но не добавляет фейковые сообщения.

Artifact-cache не является источником истины: hit разрешен только для полного неотфильтрованного экспорта при совпадении `coverage_max_id`, `message_count` и `format_version`. Потерянный файл = miss + удаление metadata. Общий лимит artifact-cache задается `EXPORT_ARTIFACT_MAX_DISK_GB` или по умолчанию `min(5GB, 20% CACHE_MAX_DISK_GB)`.

LRU eviction message-cache чистит `messages`, visible ranges, coverage ranges, date ranges, artifact metadata и artifact-файлы соответствующего `(chat_id, topic_id)`.

Почему такое решение, даже если кажется странным:

Artifact-cache намеренно вторичен. Большой txt быстро ускоряет горячий полный экспорт, но не должен становиться отдельной БД сообщений: иначе появятся расхождения при фильтрах, новых сообщениях, потере файла или смене формата.

---

## Надёжность

- `BLMOVE` + staging → не теряем задачу между pop и push.
- Worker recovery при старте — задачи из staging возвращаются в обработку.
- TTL у lock/status — нет «вечных» зависаний.
- Отмена: Java атомарно сверяет task ID, ставит флаг и снимает `active_export`, позволяя сразу поставить новый экспорт. Если задача ещё в очереди, её удаление сразу подтверждает отмену; если её уже забрал worker, сообщение подтверждается после финализации. Очистка маркеров сравнивает task ID, поэтому старый worker не удалит бронь новой задачи.
- Worker проверяет `cancel_export:{taskId}` каждые 200 сообщений, в FloodWait и во время подсчёта сообщений. Перед передачей результата worker атомарно ставит `job:sending:{taskId}`; Java не принимает отмену при наличии маркера. После остановки задачи worker одной Redis-транзакцией удаляет staging-состояние и записывает terminal marker, и только затем очищает собственные маркеры и отправляет `export.cancelled`. При ошибке Redis флаг отмены и staging остаются; после рестарта восстановленная задача увидит флаг до Telegram-вызовов и повторит финализацию, не начиная экспорт.

---

## Periodic Subscriptions

`SubscriptionScheduler` (cron 5 мин): открывает окно запуска за 5 мин до желаемого времени и enqueue в `telegram_export_subscription` только при `hasActiveProcessingJob() == false && queueLength == 0`.

Позиционные сообщения бота строятся только по ожидающим задачам `express` и `main`: фоновые подписки не имеют пользовательского queue-message и не должны завышать отображаемую очередь. Общая проверка idle для scheduler по-прежнему учитывает все три очереди.

**Anti-duplicate:** `recordRunStarted` зовётся ДО `enqueueSubscription`. Если процесс упадёт между шагами — `lastRunAt` уже выставлен, следующий тик не выстрелит повторно.

**UTC range:** `fromIso`/`toIso` в UTC (`LocalDateTime.ofInstant(now, UTC).truncatedTo(SECONDS)`). Python `ensure_utc` трактует naive datetime как UTC; МСК без offset → 3 последних часа выпадают из выборки.

Lifecycle: `ACTIVE` ↔ `PAUSED` (2 failure подряд или вручную) → `ARCHIVED` (нет confirm 48 ч).
