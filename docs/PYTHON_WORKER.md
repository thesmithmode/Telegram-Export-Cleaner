# Python Worker

Код в `export-worker/`. Общий поток: `QueueConsumer` → BLMOVE staging → экспорт через Pyrogram → `JavaBotClient` → `POST /api/convert` → файл пользователю.

## Нетривиальные детали

### Пустой экспорт (0 сообщений)

Если `actual_count == 0` — `JavaBotClient.send_response()` **не** ходит в `/api/convert` (Telegram отклонил бы пустой документ). Вместо этого — `notify_empty_export()` с текстовым сообщением. Job помечается `completed` — это нормальный исход.

Subscription iteration с `messages_count == 0`: `notify_subscription_empty(chat_id, chat_label, from_date, to_date)` вместо файла.

### Streaming `/api/convert` response (java_client.py)

`JavaBotClient` не читает ответ `/api/convert` через `response.text`: очищенный текст стримится во временный `.txt` на диске, sentinel `##OK##` проверяется на лету. Общего лимита размера очищенного экспорта нет: лимитируется свободным местом на диске (`EXPORT_MIN_FREE_DISK_MB`) и временем job. Telegram-доставка тоже идет из файла; части больше лимита Bot API режутся последовательно во временные part-файлы, без списка всех частей в памяти.

### Direct cached export

`WORKER_DIRECT_CACHE_EXPORT=true` отправляет cache-hit результат без `/api/convert`: worker пишет txt напрямую из SQLite.

ID-cache теперь разделяет visible ranges и coverage ranges:
- `chat_id_ranges` означает “эти сообщения реально сохранены”.
- `chat_id_coverage_ranges` означает “этот ID-диапазон уже проверен в Telegram”.

Пустой или sparse gap после успешного `get_chat_history` помечается checked через `mark_id_range_checked()`. При cancel/error отметка не ставится.

`messages.formatted_line`, `filter_text`, `format_version` ускоряют повторный txt-export. Новые сообщения получают поля при записи; старые строки backfill-ятся лениво батчами в `iter_export_lines()`.

`export_artifacts` ускоряет только полный неотфильтрованный экспорт. Artifact создается после успешной прямой сборки txt, если файл больше `EXPORT_ARTIFACT_MIN_BYTES`; hit разрешен только при совпадении `coverage_max_id`, `message_count` и `format_version`. Потерянный artifact-файл считается miss.

Если у задачи `preserve_links=true`, воркер формирует ссылки по сохранённым `text_entities` во время записи TXT. История в SQLite общая для обоих вариантов. Режим со ссылками пропускает чтение, дозапись и сохранение готовых файлов в `export_artifacts`. При запасном маршруте воркер передаёт подготовленный текст отдельным полем `rendered_text` и включает `preserveLinks` в запросе `/api/convert`. Старые задачи без поля `preserve_links` используют обычный формат.

Временные файлы режима со ссылками находятся в приватной папке задачи под `EXPORT_TEMP_DIR`. При штатном завершении папка удаляется. После аварийной остановки следующая выгрузка со ссылками удаляет папки, которые больше не удерживаются работающим воркером. Папки активных задач защищены файловой блокировкой.

Почему такое решение, даже если кажется странным:

Coverage решает корневую проблему tiny gaps без раздувания диска. Artifact-cache вторичен и ограничен LRU, потому что готовый txt не должен заменять canonical message-cache и не подходит для date/keyword/limit экспортов.

### Расширенные публикации (Instant View / CachedPage)

Pyrogram 2.0 не переносит `WebPage.cached_page` в high-level `WebPage`. Для сообщения,
у которого нет обычных `text` и `caption`, worker точечно вызывает
`messages.getWebPage` и преобразует Telegram page blocks в ограниченный plain text.
Поддерживаются вложенные текстовые блоки, раскрывающиеся `details`, таблицы,
списки и media captions; неизвестный блок не должен прерывать весь экспорт.

Обычные сообщения со ссылкой не раскрываются: rich page используется только как
fallback для иначе пустого сообщения. Это предотвращает дублирование текста и
не меняет исторический формат существующих экспортов.

Canonical cache имеет отдельную content version. При первом запуске версии с
поддержкой CachedPage старый message-cache, ranges и export artifacts очищаются,
поскольку в старом msgpack уже отсутствуют page blocks и восстановить их локально
невозможно. Первый экспорт после обновления будет cold-cache и может занять дольше;
перед production deploy следует сохранить WAL-safe backup по `docs/SERVER_SETUP.md`.

### Invisible-unicode защита (java_client.py)

После `/api/convert` проверяет временный файл с очищенным текстом на Unicode categories `Cc/Cf/Zs/Zl/Zp` потоково. Если весь текст — только invisible символы → `notify_empty_export()`. Защита от технически непустого, но визуально пустого ответа.

### Отмена и ExportCancelled

`get_chat_history` / `_get_topic_history` принимают `is_cancelled_fn` и проверяют каждые 200 сообщений. Подсчёт сообщений ждёт отмену отдельной задачей и прерывает RPC при установленном флаге; если RPC не завершает обработку отмены, worker не ждёт его бесконечно и откладывает terminal-событие до фактической остановки запроса. При FloodWait — `cancellable_floodwait_sleep` тикает посекундно. При отмене выгрузки сохраняется текущий батч и выбрасывается `ExportCancelled` — данные не теряются.

`_make_cancel_checker` пишет heartbeat (`worker:heartbeat:{task_id}`) пиггибэком на cancel-poll. Для задачи в ready Java одной Lua-операцией удаляет payload, фиксирует terminal marker и кладёт `export.cancelled` в Redis Stream. Если задача уже в staging, worker останавливает текущую операцию и одной Lua-операцией удаляет staging, пишет terminal marker, событие и удаляет cancel flag. При потерянном ответе worker сверяет durable marker; при временной ошибке повторяет финализацию в фоне. После рестарта флаг и staging позволяют повторить её до Telegram-вызовов, поэтому экспорт не возобновляется и «отменён» не подтверждается до фиксации. Java-потребитель повторяет доставку `export.cancelled`, пока ссылка на сообщение может появиться или Telegram временно недоступен. Pending-ссылка может появиться до истечения её семидневного Redis-маркера; пока маркер есть, событие остаётся retryable. Если сам маркер истёк, ссылка уже считается окончательно потерянной: worker помечает это в новом событии, а Java также распознаёт отсутствие маркера в старых событиях, чтобы ingest/ACK не зацикливались. Ошибки чтения Redis остаются retryable. Для отмены queued-задачи Java выставляет `queue_message_ref_final`, если fallback-сообщение не удалось создать или сохранить; тогда отсутствие ссылки не блокирует ingestion и ACK.

Перед передачей результата worker атомарно выбирает между отменой и отправкой и держит `job:sending:{taskId}` на весь сетевой вызов; после начала передачи Java отклоняет отмену с честным сообщением о том, что экспорт уже нельзя прервать. Queue-position updates отправляются через аутентифицированный endpoint Java: Java под одной per-task блокировкой с `/cancel` и финальными событиями проверяет активную задачу и terminal markers непосредственно перед правкой сообщения. Так уже ожидающий сетевой запрос очереди не может восстановить прогресс или кнопку поверх «отменён».

Для ручных экспортов progress tracker редактирует сохранённое `queue_msg:{task_id}` и сохраняет локализованную inline-кнопку отмены при обновлении очереди и прогресса. Heartbeat продлевает TTL ссылки на сообщение.

### Heartbeat (observability, не kill)

**Ключ:** `worker:heartbeat:{task_id}` · **Значение:** `{"ts": <unix>, "stage": "start|count|fetch|convert|send"}` · **TTL:** 120 с.

Kill не делаем — admin смотрит и решает. `ts` > 60 с назад + TTL ≈ 120 = job живой но завис → смотреть `docker logs` по `task_id`.

```bash
docker exec -it telegram-cleaner-redis-1 redis-cli --scan --pattern 'worker:heartbeat:*' \
  | while read key; do
      val=$(docker exec -i telegram-cleaner-redis-1 redis-cli GET "$key")
      ttl=$(docker exec -i telegram-cleaner-redis-1 redis-cli TTL "$key")
      echo "$key  ttl=${ttl}s  $val"
    done
```

### Topics (forum)

`topic_id` добавлен во все 4 таблицы кэша. `topic_id=0` = sentinel для «всей группы» (General = 1 в Telegram, 0 не существует). Сообщения топика и всей группы хранятся изолированно. LRU эвикция по парам `(chat_id, topic_id)`.

### Priority drain (подписки ниже ручных задач)

`BLMOVE`: `express` (1 с) → `main` (2 с) → `subscription` (2 с). Subscription остается низкоприоритетной: scheduler ставит её в очередь только когда `hasActiveProcessingJob == false && queueLength == 0`, а worker всегда проверяет ручные очереди перед subscription. Уже начавшийся экспорт не прерывается, поэтому subscription, стартовавшая до прихода ручного запроса, может занять worker до своего завершения.

Queue-position snapshots для сообщений бота считают только `express` + `main` и перечисляют задачи в этом же порядке. Фоновые subscription jobs не имеют `queue_msg` для редактирования в Telegram и не входят в отображаемое число ожидающих задач; scheduler idle-check по-прежнему учитывает их, чтобы не добавлять подписки поверх уже заполненной очереди.

При непрерывном потоке ручных задач подписки ждут, пока ручные очереди опустеют. Worker не прерывает уже начатую подписку, а fairness-переключение во время ручной нагрузки намеренно не включено: оно заставляло бы ручные экспорты ждать долгую фоновую задачу.


### Граница доступа к чатам

Перед чтением истории или обращением к кэшу worker проверяет результат `get_chat()`: разрешены только `group`, `supergroup` и `channel` с публичным `username`. Личные переписки, боты, self-chat и приватные группы/каналы без username возвращают failed-ответ (`PRIVATE_CHAT_FORBIDDEN` или `PUBLIC_CHAT_REQUIRED`) и не доходят до `get_chat_history`.

Если основной `username` отсутствует у канала или супергруппы, worker проверяет свежий raw `GetChannels`: активное дополнительное имя также считается публичным. Это сохраняет поддержку таких каналов в Pyrogram 2.0.106, который не переносит список дополнительных имён в объект `Chat`. Неактивные имена и устаревшие username → ID записи в кэше не дают права на экспорт. Числовой ID публичного чата, топик и параметры подписки сохраняются.

### Полнота диапазона дат

Хранение пачки сообщений не означает, что UTC-день полностью прочитан. Кэш отмечает только завершившиеся без ошибок целые прошлые дни, включая проверенные пустые дни. Текущий день и частичные границы диапазона перечитываются. При обновлении отбрасываются только прежние отметки полноты дат; сообщения и файлы кэша сохраняются.

## Конфигурация (env)

Обязательные: `TELEGRAM_API_ID`, `TELEGRAM_API_HASH`, `TELEGRAM_BOT_TOKEN`, `JAVA_API_KEY`.

Обычно нужны: `TELEGRAM_SESSION_STRING`, `REDIS_HOST/PORT/DB/PASSWORD`, `JAVA_API_BASE_URL` (default `http://java-bot:8080`), `CACHE_ENABLED/DB_PATH/MAX_DISK_GB` (default 25.0), `EXPORT_ARTIFACT_CACHE_ENABLED/EXPORT_ARTIFACT_DIR/EXPORT_ARTIFACT_MIN_BYTES/EXPORT_ARTIFACT_MAX_DISK_GB`, `EXPORT_TEMP_DIR/EXPORT_MIN_FREE_DISK_MB`, `JOB_TIMEOUT/MAX_RETRIES`, `STATS_STREAM_KEY` (default `stats:events`).

Воркёр атомарно выбирает первую непустую очередь в порядке express, main, subscription.
Метаданные staging не истекают до финализации. Отменённые задачи с совпадающими метаданными старого формата восстанавливаются для завершения отмены, без повторного экспорта. При рестарте завершённые задачи
удаляются из staging, а записи без надёжных метаданных или с начатой доставкой
переносятся в очередь `<queue>_recovery_review` без автоматической пересылки.
Подтверждённые части доступны семь дней в `job:delivery-receipts:<task_id>`.
Перед откатом на прежний воркёр проверьте staging и очередь ручной сверки.
