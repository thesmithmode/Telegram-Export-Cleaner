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

Три `SecurityFilterChain` (см. `*SecurityConfig`):
- `ActuatorSecurityConfig` (HIGHEST): `/actuator/health` permitAll, остальное denyAll.
- `dashboardFilterChain` (Order 1): `/dashboard/**`, CSRF on, stateful. Auth — только Telegram Mini App (никаких form-login/BCrypt). Admin-страницы — `hasRole('ADMIN')`.
- `apiFilterChain` (Order 2): `/api/**`, STATELESS, CSRF off, `ApiKeyFilter` (исключение — `/api/health`).

RBAC поверх — `BotUserAccessPolicy.effectiveUserId()`.

**Anti-IDOR:** USER, обращающийся к чужой подписке/ресурсу, получает `404`, не `403` — статус не должен раскрывать существование ID.

**`tg_uid` cookie (identity-guard):** JS сравнивает с `Telegram.WebApp.initDataUnsafe.user.id`; mismatch → принудительный re-login. Закрывает переиспользование WebView в Telegram attachment menu.

**`EnvUserBootstrap`:** активен только при `DASHBOARD_ENABLE_BOOTSTRAP=true`. По `DASHBOARD_ADMIN_TG_ID` создаёт/апгрейдит admin'а. Дефолт `false` — иначе при рестарте бы перезатирал ручные изменения роли.

## Periodic subscriptions

Регулярный экспорт чата с периодом 24/48/72/168 ч.

- **Уникальность активной:** на пользователя одна подписка ACTIVE-или-PAUSED (partial unique index `uk_subscriptions_one_active_per_user`). При создании новой PAUSED auto-архивируется (смена чата без ручного удаления).
- **Цель экспорта:** подписку можно создать только по публичному `@username` или `https://t.me/...`; произвольные числовые Telegram ID не принимаются.
- **Окно запуска:** для повторных экспортов открывается за 5 мин до `desired_time_msk` и остаётся открытым до конца суток (catch-up если воркер был занят); окно первого запуска заканчивается через 6 ч после желаемого времени. Период повторного запуска считается от последнего success/run/failure и разрешается за 5 мин до его окончания.
- **Confirmation:** раз в 7 дней бот спрашивает актуальность; нет ответа 48 ч → ARCHIVED.
- **Auto-pause:** 2 подряд failure → PAUSED.
- **Anti-duplicate:** `recordRunStarted` зовётся ДО `enqueueSubscription` — иначе крэш между шагами привёл бы к повторному выстрелу подписки в следующем тике.
- **UTC range:** Java усекает `Instant.now()` до секунд (`truncatedTo(SECONDS)`), форматирует `ISO_LOCAL_DATE_TIME` в UTC. Python worker трактует naive datetime как UTC; нс или МСК → DLQ.

## REST API

JSON под `/dashboard/api/**`. Cookie session (Telegram Mini App login). USER видит только свои данные; чужой `userId` → 404.

| Path | Метод | Доступ |
|---|---|---|
| `/me` | GET | auth |
| `/me/{overview,chats,events,timeseries,status-breakdown}` | GET | USER |
| `/me/settings/language` | POST | USER |
| `/stats/{overview,users,chats,timeseries,status-breakdown,recent}` | GET | ADMIN |
| `/stats/user/{botUserId}` | GET | ADMIN |
| `/admin/cache-metrics` | GET | ADMIN |
| `/subscriptions` | GET | USER свои / ADMIN все |
| `/subscriptions` | POST | только USER (для себя) |
| `/subscriptions/{id}/{pause,resume}` | PATCH | USER свои / ADMIN любые |
| `/subscriptions/{id}` | DELETE | USER свои / ADMIN любые |

**Auth:** `POST /dashboard/login/telegram` — initData → HMAC verify → session + `tg_uid`.

**Query (общие):** `period=day|week|month|year|all|custom`, `from`, `to`, `userId` (ADMIN). Granularity auto: ≤31д→DAY, ≤365д→WEEK, иначе MONTH.

**Subscription error codes:** 400 невалид params · 401 USER без `botUserId` · 404 не найдена либо чужая · 409 попытка POST второй ACTIVE.

## Ingestion (Redis Streams)

Stream `stats:events`, JSON в поле `payload` (`StatsEventPayload`). Consumer-group `dashboard-writer`. При старте группа создаётся с Redis `MKSTREAM`, поэтому пустой Redis не блокирует ingestion первого события. Идемпотентность — UNIQUE `task_id` в `export_events`.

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

Chart.js не в репо (`.gitignore`). Dockerfile скачивает `chart.min.js` (`ARG CHART_JS_VERSION=4.4.1`) при сборке образа.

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
