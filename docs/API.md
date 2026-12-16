# REST API

Base URL (локально): `http://localhost:8080`

> Публичный контракт приложения включает два HTTP-метода: `POST /api/convert` и `GET /api/health`.

---

## `POST /api/convert`

Конвертирует Telegram JSON export в текстовый файл.

### Аутентификация

Требует заголовок `X-API-Key: <JAVA_API_KEY>`. Без него — `401 Unauthorized`.

### Формат запроса

`multipart/form-data`

| Параметр | Тип | Обязательный | Комментарий |
|---|---|---:|---|
| `file` | file | ✅ | JSON export (`result.json`) |
| `startDate` | `YYYY-MM-DD` | Нет | Нижняя граница по дате |
| `endDate` | `YYYY-MM-DD` | Нет | Верхняя граница по дате |
| `keywords` | CSV string | Нет | Include-фильтр по словам (≤4096 символов) |
| `excludeKeywords` | CSV string | Нет | Exclude-фильтр по словам (≤4096 символов) |
| `taskId` | string | Нет | ID задачи в Redis-очереди; используется для связи события экспорта с job'ом при публикации метрик в `stats:events`. |
| `botUserId` | long (>0) | Нет | Telegram ID пользователя. Принимается для совместимости со старыми клиентами. |
| `chatTitle` | string | Нет | Имя чата. Принимается для совместимости со старыми клиентами. |
| `messagesCount` | long (≥0) | Нет | Количество исходных сообщений. Принимается для совместимости со старыми клиентами. |
| `subscriptionId` | long (>0) | Нет | ID подписки. Принимается для совместимости со старыми клиентами. |
| `preserveLinks` | boolean | Нет | По умолчанию `false`. Внутренний вызов воркера передаёт `true`, чтобы вывести подготовленное им поле сообщения `rendered_text`, если оно есть. Фильтры используют исходное поле `text`. |

С `taskId` успешная конвертация публикует только метрику `export.bytes_measured`.
Воркёр публикует терминальный статус задачи по результату доставки в Telegram.

### Успешный ответ

- `200 OK`
- `Content-Type: text/plain`
- `Content-Disposition: attachment; filename=output.txt`

Без `taskId` тело содержит только TXT. С непустым `taskId` воркер получает
дополнительные байты `\n##OK##` в конце, проверяет их и удаляет. В обоих
режимах проверяйте `Content-Length` и отбрасывайте прерванный ответ.
Сервер не сжимает TXT даже при `Accept-Encoding: gzip`. Некорректная граница
multipart возвращает JSON с кодом 400. Исправленную форму можно отправить
с тем же `Idempotency-Key`.
Для проверки структуры и подсчёта длины сервер читает multipart-файл
дважды, без дополнительной копии на диске.


### Ошибки

- `400 Bad Request`
  - отсутствующий или пустой `file`, повреждённый JSON, пропущенный или повторный массив `messages` либо элемент другого типа. Пустой массив допустим.
  - невалидные даты;
  - логические ошибки параметров фильтра.
- `500 Internal Server Error`
  - непредвиденные ошибки обработки.

Формат body ошибок (JSON):

- `4xx`: `{"message": "..."}`. Для `TelegramExporterException` и ConstraintViolation добавляется `"error": "<code>"`.
- `500`: `{"message": "Внутренняя ошибка сервера", "type": "InternalError"}`.

Полей `type: ExceptionClass` и `details: stacktrace` нет — убраны для предотвращения fingerprinting.

### Примеры

Базовый:

```bash
curl -X POST http://localhost:8080/api/convert \
  -H "X-API-Key: $JAVA_API_KEY" \
  -F "file=@result.json" \
  -o output.txt
```

С диапазоном и include/exclude:

```bash
curl -X POST http://localhost:8080/api/convert \
  -H "X-API-Key: $JAVA_API_KEY" \
  -F "file=@result.json" \
  -F "startDate=2024-01-01" \
  -F "endDate=2024-12-31" \
  -F "keywords=release,note" \
  -F "excludeKeywords=spam" \
  -o output.txt
```

С метриками для дашборда (вызов из Python-worker'а):

```bash
curl -X POST http://localhost:8080/api/convert \
  -H "X-API-Key: $JAVA_API_KEY" \
  -F "file=@result.json" \
  -F "taskId=b3c9f1e2-..." \
  -F "botUserId=123456789" \
  -F "chatTitle=My Channel" \
  -F "messagesCount=42000" \
  -F "subscriptionId=17" \
  -o output.txt
```

---

## `GET /api/health`

Проверка доступности Java-сервиса. **Публичный endpoint** — `ApiKeyFilter`
явно пропускает его без `X-API-Key` (нужен для health-probe Docker и
worker-а при холодном старте). Безопасно открыт, т.к. возвращает только
`{"status":"UP"}` без чувствительных данных. Доступен только внутри
Docker-сети (Traefik не публикует `/api/**` наружу).

### Ответ

`200 OK`

```json
{"status":"UP"}
```

### Пример

```bash
curl http://localhost:8080/api/health
```

---

## Actuator endpoints

Spring Boot Actuator (без аутентификации, детали компонентов скрыты).

| Endpoint | Описание |
|---|---|
| `GET /actuator/health` | Общий статус приложения |
| `GET /actuator/health/liveness` | Liveness probe (Kubernetes/Docker) |
| `GET /actuator/health/readiness` | Readiness probe (Kubernetes/Docker) |

### Пример

```bash
curl http://localhost:8080/actuator/health
# {"status":"UP"}

curl http://localhost:8080/actuator/health/liveness
# {"status":"UP"}
```

### Внутренний снимок для ИИ-анализа

Перед отправкой личного TXT строго меньше 1 МиБ воркер вызывает `POST /api/internal/ai/offers` с полями `owner`, `messageId: 0`, `bytes` и параметрами экспорта. Ответ содержит `id`, локализованную подпись `label` и `callback`. Воркер передаёт кнопку прямо в `sendDocument`. Положительный `messageId` по-прежнему поддерживается для уже доставленных файлов.

После доставки `POST /api/internal/ai/bind` связывает `owner`, `id` и полученный от Telegram `messageId`. При доставке по расписанию worker дополнительно передаёт `subscriptionId`, `taskId` и Telegram `fileId`. Java сверяет владельца, последний запуск активного расписания и согласие на автопересказ. Повторное уведомление о той же задаче не запускает вторую генерацию. Без дополнительных полей выполняется только привязка. Оба служебных вызова требуют `X-API-Key`. Повторная привязка к тому же сообщению безопасна. Если пользователь нажал кнопку раньше, Java завершает привязку по исходному документу владельца. При нажатии бот загружает файл и создаёт зашифрованный снимок. Сбой регистрации не мешает доставке файла, сбой привязки не вызывает повторную отправку.

Личные ключи для необязательного AI-пересказа настраиваются в личном чате бота. Отдельных HTTP API или Mini App маршрутов для AI-ключей нет.

Конвертация читает исходную multipart-часть из временного каталога сервлета без второй копии файла. В production каталог /data/import вынесен на отдельный Docker volume.

Необязательный `Idempotency-Key` сохраняет бронь после успеха или неопределённой ошибки сервера. Для явного отказа 400, 413 или 422 бронь освобождается, если она по-прежнему принадлежит исходному запросу, и исправленный запрос можно повторить.
