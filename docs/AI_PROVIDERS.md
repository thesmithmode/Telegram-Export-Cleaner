# Контракты AI-провайдеров

В таблице приведены пути относительно указанного хоста. Все соединения используют HTTPS. Секрет передаётся только в заголовке. Bearer означает `Authorization: Bearer …`. Проверка формы ключа помогает выбрать провайдера и скрыть случайно присланный секрет. Подтвердить полномочия может только сам провайдер.

| Провайдер | Авторизация и каталог | Генерация и ограничения |
| --- | --- | --- |
| OpenAI · api.openai.com | Bearer, [GET /v1/models](https://developers.openai.com/api/reference/resources/models/methods/list). Отбор текстовых GPT и o-серий. | [POST /v1/responses](https://developers.openai.com/api/docs/guides/reasoning), store=false. В max_output_tokens входят рассуждения. Статус incomplete исключает публикацию даже частичного текста. |
| Anthropic · api.anthropic.com | x-api-key, anthropic-version 2023-06-01, [GET /v1/models](https://platform.claude.com/docs/en/api/models/list), has_more и after_id из last_id. | [POST /v1/messages](https://platform.claude.com/docs/en/api/messages/create), текстовые блоки, ограничение max_tokens. [403](https://platform.claude.com/docs/en/api/errors) означает отсутствие доступа к ресурсу. |
| Google Gemini · generativelanguage.googleapis.com | [x-goog-api-key](https://ai.google.dev/gemini-api/docs/api-key), подсказка по префиксам AIza и AQ., [GET /v1beta/models](https://ai.google.dev/api/rest/v1beta/models/list), pageToken из nextPageToken, требуется generateContent. | [POST /v1beta/models/{id}:generateContent](https://ai.google.dev/api/generate-content), maxOutputTokens, исключаются thought-части и неполные кандидаты. |
| Z.ai · api.z.ai | Bearer. Локальный список проверенных идентификаторов в ai-models.json. Доступ конкретного аккаунта уточняется запросом выбранной модели. | [POST /api/paas/v4/chat/completions](https://docs.z.ai/api-reference/llm/chat-completion). [Ошибки](https://docs.z.ai/api-reference/api-code) 1113 и 1302 относятся к балансу и лимитам, 1301 к блокировке контента, 1305 к перегрузке, 1311 к доступу по тарифу. |
| MiniMax · api.minimax.io | X-Api-Key, [GET /anthropic/v1/models](https://platform.minimax.io/docs/api-reference/models/anthropic/list-models). | [POST /anthropic/v1/messages](https://platform.minimax.io/docs/api-reference/text-chat-anthropic), блоки text. В [base_resp.status_code](https://platform.minimax.io/docs/api-reference/errorcode) коды 1026, 1027, 1046 означают отказ по правилам контента, 2022 означает недоступную модель. |
| Moonshot · api.moonshot.ai | Bearer, [GET /v1/models](https://platform.kimi.ai/docs/api/list-models), пересечение с поддерживаемыми моделями Kimi. | [POST /v1/chat/completions](https://platform.kimi.ai/docs/api/chat). K3 использует max_completion_tokens и reasoning_effort=low. Скрытые рассуждения в ответ не включаются. |
| OpenRouter · openrouter.ai | Bearer, [GET /api/v1/key](https://openrouter.ai/docs/api_reference/limits), затем /api/v1/models/user. [Страницы](https://openrouter.ai/docs/guides/overview/models) по 200 моделей, фильтр текстовых входов, выходов и Chat Completions. | POST /api/v1/chat/completions. [Ошибки](https://openrouter.ai/docs/api_reference/errors-and-debugging) проверяются также внутри HTTP 200. HTTP 408 означает тайм-аут. Бюджетные запреты 403 определяются по metadata.limit_source. |

## Пробный запрос

Каталог и доступ к модели проверяются отдельно. Проба отправляет короткую инструкцию без экспорта и может тарифицироваться. Выбранный уровень рассуждения используется и при проверке, и при генерации. Наличие модели в каталоге не гарантирует доступ к генерации.

Бот показывает лимит ответа перед проверкой. При подтверждённом исчерпании лимита можно отдельно подтвердить проверку с увеличенным лимитом. Автоматического повтора и переключения модели нет. Тайм-аут и отказ по правилам контента не служат основанием для повышения лимита.

## Ограничения проверки

- Токенизация зависит от провайдера. Ответ с признаком обрезки отклоняется. Для совместимости с производными API допускается отсутствие поля завершения при наличии текста.
- Каталог ограничен по времени и страницам. OpenRouter проверяет ключ отдельно и не показывает неполный каталог. Генерация ограничена тайм-аутом.
- Секреты вводятся в личном чате бота. Ключи и профиль подключения заменяются после успешной проверки. Удаление требует подтверждения.

## Именованные подключения

Пользователь может хранить несколько подключений и выбрать одно по умолчанию. Разовый выбор модели для повтора не меняет подключение по умолчанию. Ключи хранятся зашифрованными. См. [инструкции бота](BOT.md).
