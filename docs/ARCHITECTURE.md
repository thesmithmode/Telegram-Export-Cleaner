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

Java подтверждает Telegram long-polling обновления после их приёма в
упорядоченные очереди владельцев, непрерывно по последовательности полученных
ID. Медленный обработчик не блокирует окно Telegram в 100 обновлений. /cancel
по-прежнему может обрабатываться раньше обычного обновления, но не меняет порядок
команд владельца. Очереди находятся в памяти: при аварийном завершении процесса
уже принятые, но ещё не обработанные обновления могут быть потеряны. Во время
штатной остановки новые обновления не принимаются.

**export-worker (Python)**
- `QueueConsumer` — получение задач из Redis
- `TelegramClient` (Kurigram, совместимый `pyrogram` namespace) — экспорт сообщений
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

### Порядок команды `/cancel`

Telegram-обновления владельца идут в порядке приёма. У точной команды
`/cancel` из личного чата есть резерв на 256 ожидающих решений,
отдельный от обычной очереди. Место освобождается сразу после принятия
решения. До 512 продолжений могут ждать своей позиции в очередях владельцев,
включая команды, по которым решение ещё принимается. Проверка блокировки
выполняется вне потока polling. После неё бот фиксирует позицию отмены,
помечает текущие AI-сценарий и задачу и выбирает Redis-экспорт по текущему
идентификатору резервации.
Регистрация AI-анализа, допуск к запросу провайдера и постановка обычного
экспорта сверяют эту границу. В позиции `/cancel` бот очищает помеченный
AI-сценарий и сбрасывает диалог обычного экспорта, если Redis принял запрос
на его отмену. Затем выполняются более поздние команды владельца.

Отмена и финализация Redis выполняются до Telegram-уведомлений. Уведомление
получает уже выбранный task ID и результат. Позднюю ссылку на сообщение
обрабатывает протокол `queue_msg_ref_state`.

---

## Redis ключи

**Очереди (по приоритету):**

| Очередь | Источник | Приоритет |
|---|---|---|
| `telegram_export_express` | cache-hit ручных экспортов | 1 (высший) |
| `telegram_export` | ручные без кэша | 2 |
| `telegram_export_subscription` | периодические подписки | 3 (низший) |

Staging: `telegram_export_*_processing` — crash-safe. Worker при старте recovery-дрейнит staging.

Поле `preserve_links` фиксирует выбор на момент постановки в очередь. Ручная задача получает значение из `bot_users`, периодическая — из `chat_subscriptions`. Отсутствие поля означает обычный формат.

**Управление:**
- `active_export:{userId}` — запрет параллельного экспорта
- `cancel_export:{taskId}` — флаг запроса отмены (проверяется каждые 200 msg + FloodWait)
- `job:sending:{taskId}` — временный барьер против обещания отмены после начала передачи результата
- `queue_msg:{taskId}` — chat/message ID исходного сообщения бота; воркер редактирует его для очереди и прогресса и продлевает TTL вместе с арендой задачи
- `job:processing|completed|failed:{taskId}` — lifecycle маркеры
- `canonical:{input}` → canonical chat ID (кэш нормализации)
- `worker:heartbeat:{taskId}` — JSON `{ts, stage}` TTL 120s; отметка прогресса и стадии. Watchdog и продление аренды работают отдельно.
- `ai:validation:user:{accountId}`, `ai:validation:inflight` и `ai:validation:provider:{providerId}` ограничивают параллельные проверки. Слот освобождается при выходе из проверки. Если процесс остановился, срок аренды для каталога OpenRouter составляет 147 секунд (12 на ключ, 120 на страницы и 15 в запасе). Для проверки выбранной модели и других провайдеров срок остаётся 120 секунд.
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

Artifact-cache не является источником истины: hit разрешён только для полного неотфильтрованного экспорта без встроенных ссылок при совпадении `coverage_max_id`, `message_count` и `format_version`. Потерянный файл = miss + удаление metadata. Общий лимит artifact-cache задается `EXPORT_ARTIFACT_MAX_DISK_GB` или по умолчанию `min(5GB, 20% CACHE_MAX_DISK_GB)`.

LRU eviction message-cache чистит `messages`, visible ranges, coverage ranges, date ranges, artifact metadata и artifact-файлы соответствующего `(chat_id, topic_id)`.

Почему такое решение, даже если кажется странным:

Artifact-cache намеренно вторичен. Большой txt быстро ускоряет горячий полный экспорт, но не должен становиться отдельной БД сообщений: иначе появятся расхождения при фильтрах, новых сообщениях, потере файла или смене формата.

---

## Надёжность

- `BLMOVE` + staging → не теряем задачу между pop и push.
- Worker recovery при старте — задачи из staging возвращаются в обработку.
- TTL у lock/status — нет «вечных» зависаний.
- Отмена: Java атомарно сверяет task ID, ставит `cancel_export:{taskId}` и снимает только совпадающий `active_export`, позволяя сразу поставить новый экспорт. Для ещё готовой задачи одна Lua-операция удаляет payload, записывает terminal marker и событие `export.cancelled`; при ошибке стрима задача и запрос остаются доступными для повтора. Если worker уже перенёс задачу в staging, Java сохраняет запрос, а worker фиксирует отмену только после остановки.
- Worker проверяет отмену при подсчёте, чтении Telegram и перед передачей результата. Перед отправкой он атомарно ставит `job:sending:{taskId}`; Java отклоняет отмену, если отправка уже началась. Это проверяется по `job:sending:{taskId}` и долговечному `job:delivery-started:{taskId}`, который защищает от отмены и после истечения временной блокировки. После передачи на ручную проверку отмену блокирует `recovery:review:blocked:{taskId}`. Для отклонённого задания в очереди ошибок воркер записывает `job:failed:{taskId}` вместе с событием отказа. Подтверждённый запрос `cancel_export:{taskId}` хранится без TTL до фиксации терминального результата, чтобы длительный сбой или перезапуск не возобновил отменённое задание. Финализация worker одной Lua-операцией удаляет staging-состояние, записывает terminal marker, добавляет событие в Redis Stream и очищает флаг. При потерянном ответе worker проверяет durable marker; при временной ошибке повторяет финализацию в фоне, а после рестарта recovery оставляет флаг и staging для повтора без возобновления экспорта. Java повторяет финальное Telegram-уведомление, пока оно не принято. Пока семидневный `queue_msg_ref_state` равен `pending`, поздняя ссылка может появиться и отменённое событие остаётся pending в consumer group; при истечении маркера отсутствие ссылки становится окончательным, и событие подтверждается без зацикленного retry. Очистка `active_export` сверяет task ID и не удаляет бронь новой задачи.
- Обновления позиции очереди идут через аутентифицированный Java API. Java проверяет текущего владельца, отмену, terminal markers и ссылку на сообщение под общей блокировкой с `/cancel` и финальными событиями, поэтому запоздалый queue update не возвращает прогресс и кнопку поверх «отменён».

---

## Periodic Subscriptions

`SubscriptionScheduler` проверяет расписание каждые пять минут. Окно открывается за пять минут до желаемого времени. За цикл планировщик добавляет в `telegram_export_subscription` не более 100 заданий за вычетом уже ожидающих в этой очереди. Для подписок на форумные темы задача передаёт `topic_id`.

Позиционные сообщения бота учитывают только ожидающие задачи `express` и `main`.

**Восстановление после сбоя.** Перед отправкой в Redis `claimRun` сохраняет интервал и настройки задания в SQLite с проверкой версии подписки. Если подтверждение потеряно, повтор использует те же границы и идентификатор. Квитанция в Redis защищает от дублирования. [Правила расчёта периода и сроки восстановления](DASHBOARD.md#periodic-subscriptions).

**UTC range:** `fromIso`/`toIso` в UTC (`LocalDateTime.ofInstant(now, UTC).truncatedTo(SECONDS)`). Python `ensure_utc` трактует naive datetime как UTC; МСК без offset → 3 последних часа выпадают из выборки.

Подписка переходит между `ACTIVE` и `PAUSED` после двух ошибок подряд или вручную. Планировщик переводит активную подписку в `ARCHIVED`, если доставленный запрос подтверждения остаётся без ответа 48 часов или Telegram отклонил отправку с HTTP 403.

Ручные экспорты и подписки записывают payload, метаданные и элемент своей очереди одной операцией Lua. Worker тем же способом переносит заявку в staging вместе с метаданными восстановления. Эти скрипты рассчитаны на один экземпляр Redis, а не Redis Cluster.
