# Web Dashboard

Веб-UI и JSON API для просмотра статистики бота. Живёт внутри того же Spring Boot процесса (`telegram-cleaner`) под `/dashboard/**`. Хранилище — SQLite в bind mount `${HOST_DATA_PATH}/dashboard:/data/stats`. Миграции — Liquibase, корневой changelog `src/main/resources/db/changelog/db.changelog-root.yaml`.

```
java-bot (:8080)
├── /api/**             REST экспорта (X-API-Key, internal-only)
└── /dashboard/**       Thymeleaf SSR + JSON API (cookie session)
        │
        ▼
   SQLite (bind mount)
   ├── bot_users           агрегаты по Telegram user_id
   ├── chats               таргеты экспорта
   ├── export_events       источник правды (UNIQUE task_id)
   ├── chat_subscriptions  периодические подписки
   └── dashboard_users     веб-логины (роли ADMIN/USER)

Ingestion: Redis Stream stats:events → StatsStreamConsumer → SQLite
```

## Security

Веб-панель статистики доступна только Telegram-аккаунту, заданному в `DASHBOARD_ADMIN_TG_ID`. Общую кнопку панели бот заменяет меню команд, а администраторскую Mini App оставляет в меню личного чата. Персональные AI-ключи настраиваются только в личном чате бота.

- `miniAppFilterChain` позволяет загрузить технический экран входа и передать подписанные Telegram `initData`. Обычным аккаунтам сессия не выдаётся.
- `dashboardFilterChain` требует `ROLE_ADMIN` для страниц и API панели. Старые USER-сессии не дают доступа, даже по прямой ссылке. Публичны только ресурсы для входа.
- `ActuatorSecurityConfig` и `apiFilterChain` оставляют прежние границы. `/api/**` требует `X-API-Key`, кроме `/api/health`.

**`tg_uid` cookie (identity-guard):** JS сравнивает ID с Telegram-аккаунтом в WebView. Если в том же WebView другой подтверждённый аккаунт пытается войти, действующая админская сессия удаляется.

**`EnvUserBootstrap`:** активен только при `DASHBOARD_ENABLE_BOOTSTRAP=true`. По `DASHBOARD_ADMIN_TG_ID` создаёт/апгрейдит admin'а. Дефолт `false` — иначе при рестарте бы перезатирал ручные изменения роли.

## Periodic subscriptions

Регулярный экспорт чата с периодом 24/48/72/168 ч.

- **Уникальность активной:** у пользователя может быть одна подписка ACTIVE (индекс `uk_subscriptions_one_active_per_user`). Создание новой подписки архивирует единственную PAUSED. Если приостановленных подписок несколько, они остаются доступными для управления.
- **Цель экспорта:** подписку можно создать только по публичному `@username` или `https://t.me/...`; произвольные числовые Telegram ID не принимаются.
- **Окно запуска:** для повторных экспортов открывается за 5 мин до `desired_time_msk` и остаётся открытым до конца суток (catch-up если воркер был занят); окно первого запуска заканчивается через 6 ч после желаемого времени. Если начало или конец окна пересекает полночь, планировщик учитывает обе части окна до и после полуночи. Период повторного запуска считается от последнего success/run/failure и разрешается за 5 мин до его окончания.
- **Подтверждение.** Через 7 дней бот спрашивает, нужна ли подписка. Она архивируется, если на доставленный запрос не ответили за 48 часов или Telegram отклонил отправку с HTTP 403.
- **Auto-pause:** 2 подряд failure → PAUSED.
- **Защита от дублей.** Перед постановкой в очередь `claimRun` обновляет время начала и версию только у ACTIVE с выбранной версией. Устаревший снимок после паузы, изменения расписания или запуска другим планировщиком пропускается. Если процесс остановился между фиксацией запуска в SQLite и отправкой в Redis, запуск может быть пропущен.
- **Архив.** Поздний результат задания не меняет архивную запись. Пауза и возобновление из архива возвращают HTTP 409. Устаревшее подтверждение недействительно.
- **UTC range:** Java усекает `Instant.now()` до секунд (`truncatedTo(SECONDS)`), форматирует `ISO_LOCAL_DATE_TIME` в UTC. Python worker трактует naive datetime как UTC; нс или МСК → DLQ.

## REST API

JSON под `/dashboard/api/**` доступен только администратору после входа через Telegram Mini App. Обычным аккаунтам недоступны и старые личные маршруты.

Личные ключи для AI-пересказа настраиваются в Telegram-боте и не имеют dashboard HTTP API.

| Path | Метод | Назначение |
|---|---|---|
| `/stats/{overview,users,chats,timeseries,status-breakdown,recent}` | GET | Статистика |
| `/stats/user/{botUserId}` | GET | Статистика пользователя |
| `/admin/cache-metrics` | GET | Метрики кэша |
| `/subscriptions` | GET | Совместимый ответ массивом, до 500 последних строк без фильтра. Фильтр `userId` возвращает подписки пользователя |
| `/subscriptions?page=0&size=100` | GET | Страницы по убыванию ID. Поля `content`, `number` (с нуля), `totalPages`, `totalElements`. Размер от 1 до 500. Поддерживается фильтр `userId` |
| `/subscriptions/{id}/{pause,resume}` | PATCH | Управление подпиской |
| `/subscriptions/{id}` | DELETE | Удаление подписки |

`POST /dashboard/login/telegram` проверяет HMAC, Telegram ID и защиту от повторного использования запроса. Для статистики поддерживаются `period`, `from`, `to` и `userId`; гранулярность графиков рассчитывается по диапазону дат. Недельные интервалы соответствуют SQLite `%Y-W%W` и начинаются по понедельникам, а также 1 января. Неполные недели на обоих концах диапазона включаются.

## Ingestion (Redis Streams)

Stream `stats:events`, JSON в поле `payload` (`StatsEventPayload`). Consumer-group `dashboard-writer`. При старте группа создаётся с Redis `MKSTREAM`, поэтому пустой Redis не блокирует ingestion первого события. Идемпотентность — UNIQUE `task_id` в `export_events`.

Конвертация через `/api/convert` публикует размер текста. Терминальный статус
ручного экспорта и итерации подписки публикует воркёр по результату доставки.
Поздние события о начале задачи и размере текста сохраняют терминальный статус.

ACK-стратегия (`StatsStreamConsumer`): poison (битый JSON, пустой payload) → ACK; transient (DB/Redis/downstream) → no ACK → at-least-once retry. Runtime-retry адресно забирает из PEL только упавший `RecordId`; после рестарта один постраничный recovery-проход подбирает весь оставшийся хвост, не давая первой падающей batch заблокировать более новые события. Постоянного polling всего PEL нет.

Для `export.cancelled` отсутствие ссылки на сообщение остаётся retryable, пока ссылка может появиться. Если Java атомарно завершила queued-отмену и отметила `queue_message_ref_final`, notifier пропускает недоступное сообщение, чтобы выполнить ingestion и ACK; временные ошибки Telegram по-прежнему оставляют событие в PEL.

Ошибки самого чтения `XREADGROUP` не отменяют подписку: отдельный reader ждёт
30 секунд и повторяет чтение с сохранённой позиции группы. При `NOGROUP` группа
создаётся заново с `0` и `MKSTREAM`, чтобы подобрать сохранившиеся события.
После ошибки чтения запускается recovery PEL: Redis мог зарегистрировать выдачу
batch, ответ на которую потерялся в сети. В штатном режиме дополнительных
запросов нет; пауза прерывается при shutdown.
Это отдельно от retry уже полученных записей: живой контейнер сам по себе
не означает, что подписка активна. График кешируется до 300 секунд, но после
commit каждой записи экспорта кеш графиков этого пользователя и общих admin
графиков сбрасывается. Кеш остальных пользователей и агрегатов сохраняется.
Rollback не сбрасывает кеш; новых Redis/SQL-запросов или polling для сброса нет.

## Frontend

SSR (Thymeleaf, `templates/dashboard/`) рендерит каркас, данные и Chart.js — через fetch к JSON API.

Chart.js поставляется локально из закреплённого Maven WebJar. Сборка Docker не загружает JavaScript с CDN.

## Config

```properties
spring.datasource.url=jdbc:sqlite:${DASHBOARD_DB_PATH:./dashboard.db}?date_class=text
spring.jpa.hibernate.ddl-auto=none
server.forward-headers-strategy=NATIVE
dashboard.auth.bootstrap.enabled=${DASHBOARD_ENABLE_BOOTSTRAP:false}
dashboard.auth.admin.telegram-id=${DASHBOARD_ADMIN_TG_ID:0}
```

## i18n

Язык UI — `bot_users.language` (единый источник правды бот ↔ дашборд). Смена через `POST /dashboard/api/me/settings/language`. 10 языков, см. `I18N.md`.

## Future

- Rollup-таблиц нет — индексов хватает.
- SQLite → PostgreSQL: заменить dialect + compose-сервис; API/репозитории не меняются.
- Audit log для write-операций — отложен до появления мутирующего UI.

## Обратная связь и канал автора

В заголовке «О проекте» справа находится голубой значок Telegram и ссылка
**RLOD** → https://t.me/rlod_tg.

`POST /dashboard/api/me/feedback` допускает одно сообщение от пользователя
раз в 5 минут (атомарный Caffeine-лимит, сбрасывается при рестарте приложения).
При превышении API возвращает 429, при запрете обратной связи — 403;
ошибка доставки в Telegram возвращает 503 и освобождает слот для повтора.

Под каждым входящим сообщением администратор получает две кнопки:
«Запретить обратную связь» и «Разрешить обратную связь». Они работают только
для `DASHBOARD_ADMIN_TG_ID` в его личном диалоге с ботом и изменяют только
возможность отправлять обратную связь. Старые сообщения также позволяют
снять запрет. Экспорт, подписки и доступ к dashboard сохраняются.
Запрет хранится в `bot_users.feedback_blocked` в SQLite и переживает деплой.
Миграции запускаются через `db.changelog-root.yaml`, который включает
неизменённый прежний master SQL и отдельную миграцию feedback.

В production Traefik и Java соединены выделенной сетью `telegram-cleaner_dashboard-edge`. Tomcat принимает forwarded-заголовки только с точного IP Traefik в этой сети. Если подсеть `192.168.252.0/29` занята, вместе задайте `TEC_DASHBOARD_EDGE_SUBNET` и `TEC_DASHBOARD_EDGE_PROXY_IP`. Лимит Traefik использует адрес TCP-клиента, поскольку соединения приходят напрямую.
