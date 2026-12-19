# Установка и настройка

Для production-развёртывания см. [инструкцию сервера](SERVER_SETUP.md).

## Требования

- Docker и Docker Compose
- Telegram API ID и hash с [my.telegram.org/apps](https://my.telegram.org/apps)
- Токен бота от [BotFather](https://t.me/BotFather)

## Настройка

```bash
cp .env.example .env
```

Укажите `TELEGRAM_API_ID`, `TELEGRAM_API_HASH`, `TELEGRAM_BOT_TOKEN` и
`JAVA_API_KEY`. Для последнего создайте случайный секрет командой
`openssl rand -hex 32`. Он используется для связи Java и воркера.

Для авторизации воркера рекомендуется `TELEGRAM_SESSION_STRING`. Получить
строку можно локально:

```bash
cd export-worker
python -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
python get_session.py
cd ..
```

Сохраните строку в `.env`. Не публикуйте файл и строку сессии.
Для первичной настройки администратора задайте `DASHBOARD_ADMIN_TG_ID` и
`DASHBOARD_ENABLE_BOOTSTRAP=true`. При запуске этот режим удаляет других
администраторов. После создания учётной записи отключите bootstrap.
Остальные параметры и значения по умолчанию приведены в [шаблоне](../.env.example).

На Linux при первом запуске подготовьте каталоги с правами контейнеров:

```bash
sudo install -d -m 700 -o 100 -g 101 dashboard
sudo install -d -m 700 -o 999 -g 999 cache export-worker/logs export-worker/session
```

## Запуск и проверка

```bash
docker compose up -d
curl http://localhost:8080/api/health
docker compose ps
```

Ожидаемый ответ API — `{"status":"UP"}`. Для проверки бота отправьте `/start`,
ссылку на публичный чат и выберите период.

Логи сервисов доступны через `docker compose logs java-bot export-worker redis`.
При ошибке запуска проверьте наличие обязательных переменных и доступ к
каталогам. Для ошибок Telegram проверьте API credentials и строку сессии.

## AI-анализ

Для включения задайте `AI_ANALYSIS_ENABLED=true` и передайте Java-сервису
`AI_MASTER_KEY` — Base64-представление 32 случайных байт. Ключ шифрует сохранённые
подключения. Храните его отдельно от резервных копий базы. Параметры провайдеров
описаны в [AI_PROVIDERS.md](AI_PROVIDERS.md).
