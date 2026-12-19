# Серверное развёртывание

Конфигурация описана в [docker-compose.prod.yml](../docker-compose.prod.yml).
[Workflow для main](../.github/workflows/build.yml) проверяет код, публикует
два образа и запускает развёртывание. Push в другие ветки запускает проверки.

## Подготовка

- Установите Docker с Compose v2 и SQLite CLI для резервного копирования.
  Настройте DNS для `TRAEFIK_DASHBOARD_DOMAIN`, доступ к портам 80 и 443
  и адрес для ACME. Создайте внешнюю сеть `docker network create traefik-proxy`
  один раз. Redis, Docker API и внутренний REST API не публикуйте.
- Настройте переменные из [шаблона](../.env.example) и раздела `secrets`
  в Compose. Используйте защищённое хранилище, ограничьте права на файл
  окружения режимом 600. Не выводите итоговую конфигурацию с подставленными
  секретами. Для Java и worker используйте одинаковый `JAVA_API_KEY`.
- Задайте `IMAGE_TAG` общей опубликованной версией обоих образов. На отдельном
  хранилище `HOST_DATA_PATH` подготовьте каталоги `dashboard` для UID/GID
  100/101 и `cache` для 999/999. Сохраните путь между выпусками.
- Для первого входа задайте `DASHBOARD_ADMIN_TG_ID` и включите
  `DASHBOARD_ENABLE_BOOTSTRAP`. При старте в таком режиме приложение
  удаляет остальных администраторов. После настройки отключите bootstrap.
- Настройте [AI и Stars](RECAP_STARS.md) при использовании этих функций.
  Ключ шифрования должен оставаться доступным после обновления и отката.

## Проверки выпуска

Проверяйте Compose без вывода секретов из каталога выпуска.

```bash
docker compose -f docker-compose.prod.yml --env-file .env config --quiet
docker compose -f docker-compose.prod.yml --env-file .env ps
```

Перед заменой контейнеров проверьте снимки баз и состояние очереди.
Скрипты [production-compose.sh](../ops/production-compose.sh) и
[release-queue-guard.sh](../ops/release-queue-guard.sh) используются из workflow.
При сбое проверьте фактические версии образов, пути томов и здоровье сервисов
перед повтором. Не удаляйте тома. После запуска проверьте HTTPS для
`/dashboard/login`, внутренний `GET /api/health` и доступность worker.

## Резервные копии

[backup-cache.sh](../ops/backup-cache.sh) создаёт согласованный снимок каждой
SQLite через `.backup`. Задайте `TELEGRAM_CLEANER_BASE` равным `HOST_DATA_PATH`.
Снимки `cache/messages.db` и `dashboard/dashboard.db` содержат приватные данные.
Ограничьте доступ, храните отдельную защищённую копию вне хоста и проверяйте её
распаковкой в изолированный каталог и запросом `PRAGMA integrity_check`.

Перед восстановлением остановите запись в обе базы. Сохраните текущие файлы,
включая WAL, и проверьте совместимость схемы на копии. Не смешивайте файлы
WAL с другим снимком. Финансовый снимок применяется через
[restore-finance.sql](../ops/restore-finance.sql) только к отдельной копии
мигрированной базы с подключённой базой `finance`. До возобновления работы
сверьте [платежи и квоты](RECAP_STARS.md).
