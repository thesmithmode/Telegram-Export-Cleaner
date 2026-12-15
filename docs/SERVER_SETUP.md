# Деплой на чистый сервер

> **Это инструкция для production VPS** (HTTPS через Traefik+ACME).
> Для локального запуска на dev-машине см. [`SETUP.md`](SETUP.md).

Пошаговая инструкция для разворачивания Telegram Export Cleaner на VPS
с доменом `your-domain.example.com`.

## Требования

- Ubuntu 22.04 / Debian 12
- Docker 24+ + Compose Plugin 2.39.4 или новее (`docker compose`, не `docker-compose`). Версии пакетов Ubuntu с суффиксом после `+` поддерживаются; проверяются первые три числа.
- 2 GB RAM минимум (рекомендуется 4 GB)
- 20 GB диск (cache-data + dashboard.db)
- Открытые порты: **22** (SSH), **80** (HTTP), **443** (HTTPS)
- DNS: A-запись домена → IP сервера

## 1. DNS

Создайте A-запись:
```
your-domain.example.com → <IP сервера>
```
Проверка (DNS TTL может занять до 30 мин):
```bash
dig +short your-domain.example.com
```

## 2. Подготовка сервера

```bash
# Установка Docker (официальный способ)
curl -fsSL https://get.docker.com | sh
sudo apt-get update
sudo apt-get install -y sqlite3 python3
sudo usermod -aG docker $USER
newgrp docker

# Firewall
sudo ufw allow 22/tcp
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw --force enable
```

## 3. Клонирование и настройка

```bash
cd /root
git clone https://github.com/thesmithmode/telegram-export-cleaner.git
cd telegram-export-cleaner

# Создать .env из шаблона
cp .env.example .env
nano .env          # заполнить секреты (см. ниже)
```

### Обязательные переменные в .env

```dotenv
# Telegram API (получить на https://my.telegram.org/apps)
TELEGRAM_API_ID=...
TELEGRAM_API_HASH=...
TELEGRAM_SESSION_STRING=...   # pyrogram string session
TELEGRAM_BOT_TOKEN=...

# Dashboard (Telegram Mini App auth, паролей нет)
DASHBOARD_ENABLE_BOOTSTRAP=true
DASHBOARD_ADMIN_TG_ID=<Telegram user_id админа, узнать у @userinfobot>

# Java↔Python API (общий ключ для X-API-Key, java-bot ApiKeyFilter и Python worker)
JAVA_API_KEY=<random_64_chars>

# Host data path (bind mounts для cache + dashboard)
HOST_DATA_PATH=/root/telegram-cleaner

# Traefik / HTTPS
TRAEFIK_ACME_EMAIL=your@email.com
TRAEFIK_DASHBOARD_DOMAIN=your-domain.example.com
```


### Права на host bind mounts

SQLite-файлы cache/dashboard и gzip-бэкапы содержат сообщения, Telegram ID, события экспорта и hash'и dashboard-пользователей. Перед первым запуском создайте каталоги с закрытыми правами:

```bash
sudo install -d -m 700 -o 100 -g 101 ${HOST_DATA_PATH}/dashboard
sudo install -d -m 700 -o 999 -g 999 ${HOST_DATA_PATH}/cache
sudo install -d -m 700 -o root -g root ${HOST_DATA_PATH}/backups
```

## 4. Запуск

В сети `telegram-cleaner_dashboard-edge` Docker может запустить Java-бота раньше
Traefik. Оба адреса закреплены, чтобы бот не занял IP доверенного прокси.
При смене подсети задайте в окружении Compose все три значения вместе.

| Переменная | По умолчанию |
| --- | --- |
| `TEC_DASHBOARD_EDGE_SUBNET` | `192.168.252.0/29` |
| `TEC_DASHBOARD_EDGE_PROXY_IP` | `192.168.252.2` |
| `TEC_DASHBOARD_EDGE_BOT_IP` | `192.168.252.3` |

Выберите два разных адреса внутри подсети, исключив шлюз, адрес сети и broadcast.
После запуска проверьте `docker network inspect telegram-cleaner_dashboard-edge`
и ответ HTTP 200 по HTTPS на `/dashboard/login`.

```bash
docker compose -f docker-compose.prod.yml --env-file .env pull
docker compose -f docker-compose.prod.yml --env-file .env up -d
```

Дождаться получения сертификата (обычно 30–60 сек):
```bash
docker logs telegram-cleaner-traefik -f
# Ищите: "certificate obtained successfully"
```

Проверка:
```bash
curl -I https://your-domain.example.com/dashboard/login
# → HTTP/2 200
```

## 5. Обновление

### SSH-адрес для GitHub Actions

`SERVER_HOST` хранит прямой IP сервера, а не DNS-имя. Сам IP остаётся в GitHub Secrets.
По решению владельца проверку SSH fingerprint не добавляем. Пункт M11 закрыт как
принятый риск, а не открытый баг. Прямой IP исключает подмену DNS-имени, но не
подтверждает подлинность SSH-хоста. Не открывайте M11 повторно при неизменной
схеме деплоя.

Используйте production workflow GitHub Actions. Не заменяйте работающий
`python-worker` напрямую через `compose up`: старый экспорт может обратиться
к Java и отправить результат пользователю ещё во время обновления.

Перед заменой worker guard до 25 секунд проверяет ready и staging, оставляя
Java и старый worker работать. Он проверяет общий сегмент сети по текущим
подключениям Docker, а не по имени сети; поддерживаются IPv4 и IPv6.
При пустых очередях он кратко откладывает
записи в выделенный Redis TEC (`CLIENT PAUSE … WRITE`, максимум 20 секунд),
повторно проверяет состояние и останавливает только worker. После проверки
отключения его Redis-клиентов записи возобновляются. До запуска нового worker
новые задания остаются в ready. Релиз сначала проверяет Java и маршрутизацию,
и только потом создаёт и запускает новый worker отдельными шагами. Если
создание не прошло или точный контейнер подтверждён как ещё ни разу не
запускавшийся, поднимаются предыдущие образы без ожидания пустой ready-очереди.
Если кандидат мог начать обработку, откат по-прежнему требует проверки через guard.

Workflow сначала загружает файлы кандидата в отдельный каталог `.deploy-*`
и проверяет версию Compose и конфигурацию до замены контейнеров. До публикации
Java-образ запускается на изолированном GitHub runner с production Compose и
синтетическими секретами; проверяются HTTP health и SQLite при `noexec` на
`/tmp`. JNI-библиотека SQLite входит в образ из той же версии JDBC, что и JAR,
и не доступна для записи пользователю приложения. На той же проверке
worker создаётся без запуска, затем запускается через Compose: так ему
передаются секреты, а синтетическая проверка подтверждает чтение конфигурации
и вход в Redis. Непосредственный `docker start` для нового worker пропускает
передачу секретов. Предыдущий
Compose-файл и его `.env` не перезаписываются. Откат запускает предыдущие
образы с их же конфигурацией (до 300 секунд на холодный старт), в том числе при переходе со старых переменных
окружения на файлы секретов. Ссылка `.production-current` переключается только
после проверки Java, маршрутизации и состояния `healthy` у worker. На первом
переходе предыдущая конфигурация берётся из корня каталога деплоя.

Таймаут, неполный стек, занятая очередь, неоднозначное состояние или ошибка
первой проверки прерывают обновление без остановки сервисов. Если после
попытки остановки состояние подтвердить не удалось, не перезапускайте старый
worker вслепую: сначала проверьте staging и факт доставки по журналу. Guard
не удаляет и не переигрывает задания. Для совместимости с прежним recovery
он считает старые markers безопасными только когда `staging:meta` указывает на
тот же payload в общей очереди `telegram_export_recovery_review` и нет
`job:sending`; строку старой review-записи нужно сохранять до совместной
ручной сверки её payload и оставшихся markers. Новые записи review получают
sidecar `recovery:review:meta:telegram_export_recovery_review`; recovery
снимает их stale markers, а действующий `job:sending` продолжает блокировать
выпуск. Откат уже запущенного нового worker
проходит ту же проверку. Не запускайте ручной deploy или другую Redis-паузу
параллельно с этим workflow.

## 6. Бэкапы

```bash
# Добавить в root crontab (sudo crontab -e; поле пользователя здесь не указывается):
# Ежедневно в 4:00 — WAL-safe gzip-бэкап cache/messages.db и dashboard/dashboard.db
0 4 * * * TELEGRAM_CLEANER_BASE=/root/telegram-cleaner /root/telegram-export-cleaner/.production-current/ops/backup-cache.sh >> /var/log/telegram-cleaner-backup.log 2>&1
```

Значение `TELEGRAM_CLEANER_BASE` должно совпадать с `HOST_DATA_PATH` из `.env`. Если репозиторий или данные размещены в других каталогах, обновите оба абсолютных пути в cron-команде.

Перед резервным копированием при деплое сверяются каталоги dashboard и cache с bind mounts существующих контейнеров, включая остановленные. При расхождении деплой прерывается. Перенос данных на другой диск требует отдельной миграции.

Production pipeline запускает этот backup автоматически до первого
`docker compose up` и прерывает deploy при любой ошибке snapshot или integrity
check. Для отдельного ручного создания backup:
`TELEGRAM_CLEANER_BASE="$(docker compose -f docker-compose.prod.yml --env-file .env config --environment | sed -n 's/^HOST_DATA_PATH=//p')" ./ops/backup-cache.sh`.

Pipeline до и после обновления выводит read-only снимок ingestion: `XINFO GROUPS`
и число/время последних экспортов за последние двое суток (индексированный
диапазон SQLite). Payload и данные пользователей не выводятся. Ошибка этого
диагностического снимка не прерывает deploy. Redis CLI читает пароль внутри
контейнера. Отсутствие стрима отмечается отдельно, а ошибки Redis выводятся
без деталей подключения.

Имя каждого архива содержит UTC timestamp с наносекундами и PID процесса,
поэтому cron и несколько deploy в один день создают разные recovery points, а не
перезаписывают pre-deploy snapshot.

Релиз, который меняет canonical content version worker-кэша, намеренно очищает
старые messages/ranges/artifacts: потерянные при прежнем разборе Telegram page
blocks невозможно восстановить из SQLite, поэтому первый экспорт после деплоя
повторно загрузит историю из Telegram. Rollback образа остается безопасным,
поскольку схема SQLite обратно совместима; при необходимости теплый кэш
восстанавливается из backup только при остановленном `python-worker`.

### Восстановление подписок

В production файл `/data/stats/dashboard.db` содержит заказы, подписки, балансы, очередь и зашифрованные профили. Перенос с нестандартного DASHBOARD_DB_PATH выполняют отдельно до обновления. При повторном деплое отсутствие базы или таблицы заказов останавливает выпуск. При нарушении внешних ключей скрипт выводит таблицы и количество ошибок без ID. Скрипт проверяет ещё не применённые миграции Liquibase в транзакции на временном снимке. Если после них остаются нарушения, выпуск останавливается.

- `recover-bot-users` добавляет отсутствующие строки bot_users по истории выгрузок, подпискам и совпадающим идентификаторам Telegram в dashboard_users.
- `recover-export-chats` сохраняет события и группировку по прежнему локальному ID чата. Для потерянной записи создаётся метка `missing-chat:<id>` без адреса Telegram. Если на отсутствующий чат ссылается подписка, автоматическое восстановление блокируется. В этом случае нужно сверить исходный чат по предыдущему архиву до повторного деплоя.

Транзакция проверки откатывается, архив сохраняет исходные данные. На рабочей базе миграцию выполняет Liquibase при запуске Java. Для записи применяется WAL с synchronous=FULL.

В production Java проверяет данные Stars каждые три часа в 00:17, 03:17 и далее по UTC. В `$HOST_DATA_PATH/dashboard/finance` остаются четыре последних разных по отношению к предыдущему снимка `stars-*.db`. Пятый файл временно нужен для проверки и атомарной публикации. При совпадении с последней копией временный файл удаляется. Через три часа без изменений новый архив не появляется. Ротация никак не затрагивает полные копии.

Один согласованный снимок содержит 17 таблиц `recap_*` с заказами, контрактами, балансами, возвратами, журналом расхода и резервами, а также `export_premium` с выданными вручную правами на экспорт. В него не входят ai_exports, профили, ключи, файлы и кэш сообщений. В снимке остаются ID пользователей и платежей. Следите за свободным местом и сообщениями `Financial checkpoint failed`. При свободном месте меньше 256 МиБ создание пропускается с ошибкой.

Для общей блокировки cron должен вызывать обновлённый `ops/backup-cache.sh` из активного релиза через `.production-current`. Устаревший отдельный скрипт эту блокировку не учитывает. Полный бэкап через Python 3 и POSIX lockf ждёт завершения финансового. Если полный уже выполняется, Java пропускает текущий запуск. Файл dashboard/.backup.lock должен оставаться на месте. Блокировка рассчитана на локальную Linux ФС и один экземпляр бота.

Архив перед деплоем и cron по-прежнему нужны. Снимки на том же диске не защищают от потери хоста. Копируйте готовые архивы в отдельное шифрованное хранилище, храните текущий и требуемые предыдущие AI_MASTER_KEY отдельно от них. Архивы содержат персональные данные.

1. Приостановите продажи, обработку платежей и фоновые задания. Остановите java-bot. Сохраните текущий каталог dashboard вместе с WAL и SHM для сверки.
2. Разверните выбранный `dashboard-*.db.gz` через gzip в пустой временный каталог. Финансовый снимок сам по себе не заменяет dashboard.db. Выполните `sqlite3 -readonly dashboard.db 'PRAGMA integrity_check; PRAGMA foreign_key_check;'`. Ожидается единственная строка `ok`. Для архива до исправления связей bot_users и chats сначала проверьте `integrity_check`, затем на изолированной копии примените штатные миграции Liquibase и повторите обе проверки до запуска сервиса. Проверьте заказы, сроки, возвраты и остатки в изолированной копии.
3. Подготовьте новый каталог dashboard с правами 700 и файлом dashboard.db с правами 600, владельцем 100:101. Не смешивайте восстановленную базу со старыми файлами -wal и -shm. Восстанавливайте через согласованный процесс отката с совместимым образом и ключами.
4. До возобновления продаж сверьте операции после времени снимка с Telegram по идентификаторам платежей. Проверьте выдачу квоты, возвраты и очередь, чтобы не повторить списания. Сам снимок не содержит более поздних транзакций.

Для более свежего финансового состояния используйте только отдельную рабочую копию полного архива, уже мигрированную до совместимой схемы. Для снимков без `export_premium` или `recap_refund_approvals` используйте скрипт восстановления соответствующего релиза и отдельно сверьте права Premium и одобренные возвраты. Скопируйте выбранный более новый снимок рядом под именем finance.db. Из каталога копии выполните команды, указав путь к репозиторию в REPO.

```bash
sqlite3 -readonly finance.db 'PRAGMA integrity_check;'
# Продолжайте только при результате ok
sqlite3 -bail dashboard.db -cmd "ATTACH DATABASE 'file:finance.db?mode=ro' AS finance" < "$REPO/ops/restore-finance.sql"
sqlite3 -readonly dashboard.db 'PRAGMA integrity_check; PRAGMA foreign_key_check;'
```

Сценарий заменяет финансовые таблицы в одной транзакции. При ошибке отбросьте рабочую копию. До запуска проверьте незавершённые recap_jobs и recap_job_allocations. Связанные выгрузки и недоставленные ответы могут отсутствовать в более раннем полном архиве. Сверьте резервы, не запускайте повторно оплаченные операции без проверки.

## 7. Мониторинг

```bash
# Статус всех контейнеров
release=.
if [ -L .production-current ]; then release=.production-current; fi
docker compose --project-directory "$PWD" -f "$release/docker-compose.prod.yml" \
  --env-file "$release/.env" ps

# Логи java-bot (Liquibase, Spring, ingestion)
docker logs telegram-export-java-bot -f --tail 100

# Redis: длина стрима и pending-list
docker exec telegram-export-redis redis-cli XLEN stats:events
docker exec telegram-export-redis redis-cli XINFO GROUPS stats:events

# Health-check
curl -sf http://localhost:8080/api/health    # внутренний
curl -sf https://your-domain.example.com/dashboard/login  # внешний
```

## 8. Ротация логов

Все контейнеры настроены с `max-size: 10m, max-file: 3` (суммарно ≤30 MB на сервис).
Для дополнительного контроля:
```bash
# Посмотреть размер логов
docker system df
```

## 9. Troubleshooting

| Проблема | Решение |
|---------|---------|
| Traefik не получает сертификат | Проверить DNS (dig), firewall (ufw status), логи Traefik |
| Let's Encrypt rate-limit (5 ошибок за час) | Подождать 1 час, исправить DNS/порты, потом перезапустить |
| Порт 80 занят | `ss -tlnp \| grep :80` — найти и остановить nginx/apache |
| java-bot не стартует | `docker logs telegram-export-java-bot` — Liquibase error? |
| Ошибка Pyrogram | Обновить `TELEGRAM_SESSION_STRING` через `python get_session.py` |
| dashboard.db permission denied | `chown -R 100:101 ${HOST_DATA_PATH}/dashboard && chmod 700 ${HOST_DATA_PATH}/dashboard` |

## 10. Изоляция /api от интернета

`/api/**` не публикуется через Traefik (в labels нет соответствующего router'а).
Доступ к API только через внутренний Docker network (`internal`).

Если нужен временный доступ к API с локальной машины:
```bash
ssh -L 8080:localhost:8080 user@server
curl http://localhost:8080/api/health
```

### Прерывание обновления

Перед обновлением скрипт запрашивает список всех контейнеров, включая остановленные.
Если найден Java или worker, для отката нужны образы обоих контейнеров.
Ошибка получения списка или идентификаторов образов останавливает обновление.

Ненулевой код SQLite при создании копии или проверке целостности останавливает
обновление до смены контейнеров. Неудачная копия не участвует в ротации.
При HUP, INT или TERM после остановки старого воркера и до переключения
`.production-current` скрипт восстанавливает предыдущий стек. Если новый воркер
мог принять задачу, откат требует успешной проверки очереди. При SIGKILL
или отключении питания обработчик выхода выполнить невозможно.

### Защита при параллельных выпусках

Образы публикуются с полным SHA. После получения очереди production workflow сравнивает его с текущей вершиной `main`. Устаревший запуск завершается до передачи файлов на сервер. Тег `latest` обновляется только после успешного переключения и повторной проверки SHA. Ошибка публикации тега после переключения требует проверки реестра, работающий релиз при этом сохраняется.

До передачи файлов создаётся отдельный каталог с правами `0700` для временного архива и распаковки. Для запуска Java предусмотрено 60 попыток с интервалом 3 секунды. Перед запуском воркера проверяется HTTPS на локальном порту 443 с именем домена из конфигурации, проверкой сертификата и содержимого страницы входа. Одного перенаправления с HTTP недостаточно.

`BACKUP_KEEP` должен быть положительным целым числом. До замены файла скрипт сверяет распакованный архив с проверенным снимком SQLite. Ошибки блокировки, чтения списка архивов и удаления старых файлов прерывают выпуск. Если база ещё не создана при первой установке, её копирование пропускается.
