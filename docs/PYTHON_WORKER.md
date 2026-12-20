# Python Worker

Код находится в `export-worker/`. `main.py` управляет обработкой и доставкой, `queue_consumer.py` работает с Redis, `pyrogram_client.py` читает Telegram, `java_client.py` вызывает Java API. Кэш сообщений хранится в SQLite.

## Получение заданий

Worker обрабатывает одно задание за раз. Lua-скрипт атомарно переносит задание в промежуточный список и сохраняет метаданные staging. Состояние processing отмечается отдельно. Порядок проверки очередей по умолчанию — express, обычная, подписки. После восьми интерактивных заданий подписки проверяются первыми. При получении подписки счётчик сбрасывается.

При потере ответа Redis claim мог уже состояться. Перед следующим claim worker восстанавливает staging. Некорректный JSON и ошибки валидации направляются в dead-letter очередь. При разрыве соединения worker пытается восстановить подключение.

## Экспорт и доставка

Worker проверяет доступ к чату, разрешает его идентификатор и читает сообщения из кэша или Telegram. При отправке JSON в Java он проверяет завершение ответа конвертации. Отмена учитывается при обработке задания.

Перед отправкой worker проверяет отмену и ставит блокировку `job:sending:{taskId}`. После начала доставки `job:delivery-started:{taskId}` защищает от поздней отмены даже после истечения блокировки.

`DeliveryJournal` хранит сведения о доставке для завершения задания после сбоя Redis. Если отправка могла состояться, проверьте журнал и состояние задания перед повтором. Ручной возврат такого задания в очередь может привести к повторной отправке файла.

## Конфигурация

Настройки определены в `config.py`. Основные группы включают подключение Redis, Telegram, адрес Java API, таймаут задания, SQLite-кэш и ограничения его размера. Для доставки через бота нужен `TELEGRAM_BOT_TOKEN`.

### Scheduled delivery primitive

`scheduled_delivery.deliver` is an integration primitive, not yet wired into the worker. It accepts ordered `(path, filename)` pairs, optional **plain** recap text, and a run-specific key. It sends a single document or groups of 2–10, then text messages when the caption exceeds 1024 Unicode characters. Results are `confirmed` or `unknown`.

The caller must serialize each run, supply `check_current` to verify cancellation and schedule version before every delivery stage, and provide a durable shared journal. `claim(key)` atomically records an in-flight attempt before any network request and returns `new`, `confirmed`, or `unknown`; interrupted attempts remain `unknown` across restarts. `confirm(key, message_ids)` durably stores the IDs in file order. A lost or malformed Telegram response, including an unconfirmed rejection, stays `unknown` and must be reconciled without resending. Journal failures propagate. Run keys must uniquely bind the schedule version and immutable payload; a confirmed key cannot be reused for different content. This primitive does not generate recaps, manage token reservations, provide retry buttons, or reconcile ambiguous deliveries.

`ScheduledDeliveryJournal` in `delivery_journal.py` implements this contract in the existing local `delivery-finalizations.db` SQLite file when constructed with that path. Its atomic insert grants exactly one `new` claim; all other claimants see `unknown` until confirmation. It stores only opaque part keys and ordered Telegram message IDs, with no expiry or automatic retry. Deployments with multiple worker hosts must share this SQLite database on storage with SQLite locking and durability guarantees, or use another shared journal; separate local copies cannot provide a single sender. Backups and recovery must preserve this database. Confirmed and unknown records are intentionally retained until a separate safe retention/reconciliation policy exists. Integration must construct the journal and use immutable run-specific keys; this journal is not yet wired to scheduled exports.
