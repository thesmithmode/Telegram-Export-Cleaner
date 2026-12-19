# Telegram Export Cleaner

Telegram-бот для экспорта истории публичных групп, супергрупп и каналов в TXT.

[Открыть бота](https://t.me/Export_Cleaner_bot)

## Использование

1. Отправьте боту `/start` и выберите язык.
2. Отправьте `@username`, ссылку на публичный чат или тему форума.
3. Выберите период. Готовый файл придёт в этот диалог.

Экспорт можно отменить командой `/cancel` или кнопкой до начала передачи файла.
При сбое проверьте карточку экспорта. Если она не появилась, бот попробует прислать ошибку отдельным сообщением.
В меню доступны настройки языка, расписания и подключения для AI-анализа.
Условия доступа и пересказов описаны в [документации Stars](docs/RECAP_STARS.md).

## Конфиденциальность AI-анализа

Обычный экспорт не передаёт историю AI-провайдеру. Перед анализом бот показывает
провайдера и модель и запрашивает подтверждение. После подтверждения провайдер
получает текст экспорта и инструкцию без вложений.

## Локальный запуск

```bash
git clone https://github.com/thesmithmode/Telegram-Export-Cleaner
cd Telegram-Export-Cleaner
cp .env.example .env
```

Заполните обязательные переменные в `.env` по [инструкции установки](docs/SETUP.md), затем запустите сервисы и проверьте API.

```bash
docker compose up -d
curl http://localhost:8080/api/health
```

## REST API

Для конвертации Telegram Desktop JSON используйте `POST /api/convert`.
За исключением проверки здоровья API требует заголовок `X-API-Key`.

```bash
curl -X POST http://localhost:8080/api/convert \
  -H "X-API-Key: $JAVA_API_KEY" \
  -F "file=@result.json" \
  -F "startDate=2024-01-01" \
  -F "endDate=2024-12-31" \
  -o output.txt
```

Параметры и ошибки описаны в [контракте API](docs/API.md).

## Архитектура

Java/Spring Boot обслуживает бота, API и дашборд. Python-воркер получает задачи
через Redis, читает историю через Telegram API и использует SQLite для кэша.
При смене версии данных кэша воркер заново запрашивает историю по мере необходимости.
Java форматирует данные. Воркер доставляет готовый TXT пользователю.

## Документация

- [Установка и настройка](docs/SETUP.md)
- [Развёртывание, миграции SQLite и безопасный откат](docs/SERVER_SETUP.md)
- [Архитектура](docs/ARCHITECTURE.md)
- [REST API](docs/API.md)
- [Сценарии бота](docs/BOT.md)
- [Python-воркер](docs/PYTHON_WORKER.md)
- [Дашборд](docs/DASHBOARD.md)
- [AI-провайдеры](docs/AI_PROVIDERS.md)
- [Пересказы и Stars](docs/RECAP_STARS.md)
- [Разработка](docs/DEVELOPMENT.md)
- [Локализация](docs/I18N.md)
