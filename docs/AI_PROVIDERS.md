# Контракты AI-провайдеров

Сверка с документацией 12 декабря 2026 года. В таблице приведены пути относительно указанного хоста. Все соединения используют HTTPS. Секрет передаётся только в заголовке. Bearer означает `Authorization: Bearer …`. Проверка формы ключа помогает выбрать провайдера и скрыть случайно присланный секрет. Подтвердить полномочия может только сам провайдер.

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

OpenAI возвращает доступные ключу ID и дату создания. Список для пересказов фильтруется по семейству и назначению, затем сортируется по полю created. Наличие в каталоге не гарантирует доступ к Responses. Наборы уровней задаёт AiProviders.efforts с учётом датированных версий. Для [Luna](https://developers.openai.com/api/docs/models/gpt-6-luna) доступны none, low, medium, high, xhigh и max, для [Sol 6.2](https://developers.openai.com/api/docs/models/gpt-6.2-sol) выбор начинается с low. В проверку и запрос уходит одинаковый reasoning.effort. Старые профили Luna сохраняют low. У новых моделей с выбором effort общий лимит ответа до 8192 токенов, отдельная повторная проверка после исчерпания 1024 возможна до 4096 с подтверждением.

Одна проверка отправляет выбранной модели инструкцию `Reply with OK.` с пустым полем экспорта. Перед отправкой бот показывает верхнюю границу выходных токенов. Тариф за миллион токенов не определяет точную стоимость проверки. Провайдер может тарифицировать системную инструкцию, входной текст и внутренние рассуждения, даже если ответ оборвался.

Обычный лимит составляет 128 токенов. Для моделей с включённым рассуждением действует повышенный лимит в 1024 токена. В обоих случаях фактический лимит не превышает настроенного ограничения модели. Бюджет в 1024 токена выбран для проверки и не гарантирует завершения генерации.

- [OpenAI](https://developers.openai.com/api/docs/guides/reasoning) включает скрытые токены в общий лимит и может вернуть `incomplete` до начала видимого ответа.
- [Google](https://docs.cloud.google.com/gemini/platform/models/capabilities/thinking) указывает минимальный бюджет размышления Gemini 2.5 Pro в 128 токенов.
- [MiniMax](https://platform.minimax.io/docs/api-reference/text-chat-anthropic) всегда включает размышления на M4 и M3.1-Flash. Для M3 они по умолчанию выключены.
- [Moonshot](https://platform.kimi.ai/docs/api/chat) требует рассуждений у K3 и K2.7 Code. Для K2.6 клиент явно отключает их.
- [Z.ai](https://docs.z.ai/guides/capabilities/thinking-mode) включает рассуждения у GLM-5.3 и GLM-4.7 по умолчанию. Настройка `disableThinking` в локальном каталоге имеет приоритет.

После явного исчерпания лимита бот может предложить одну отдельную проверку с увеличенным лимитом, если он ещё не достигнут. Для неё требуется новое подтверждение пользователя. Отказ по правилам контента, тайм-аут, пустой или неполный ответ без известной причины не служат основанием для повышения лимита.

## Ограничения проверки

- Каталог и доступ к модели проверяются раздельно. Проба отправляет короткую инструкцию без переписки. Она может тарифицироваться. Если модель исчерпала бюджет на рассуждения, проба не подтверждает работоспособность модели. Автоматического повтора или переключения на другую модель нет.
- Размер контекста в токенах зависит от токенизатора. Локальная оценка не гарантирует, что провайдер примет текст. Ответ с признаком обрезки отклоняется. Для совместимости с производными API допускается отсутствие поля завершения, если присутствует текст.
- В обычном каталоге действует общий лимит 30 секунд и максимум 8 секунд на запрос. OpenRouter имеет отдельный лимит 12 секунд на проверку ключа и 120 секунд на весь каталог с максимумом 12 секунд на страницу. Генерация ограничена 60 секундами. При прерывании ожидания незавершённый запрос отменяется. Провайдер может уже обработать и тарифицировать его.
- [Z.ai](https://docs.z.ai/guides/overview/pricing) указывает нулевые цены для GLM-4.7-Flash, GLM-4.6V-Flash и GLM-4.5-Flash. Для OpenRouter учитываются цены за ввод и вывод, отдельные сборы за запрос и рассуждения. Базовые цены указываются в USD за миллион токенов. Неизвестная цена не гарантирует бесплатность. Квоты, подписки, регион, длина контекста и изменение тарифа могут влиять на итоговое списание.
- Контрактные тесты используют синтетические HTTP-ответы. Они не подтверждают фактическую доступность любого тарифа, модели или региона. Действующие ключи, ответы провайдера и пользовательские данные не включаются в сообщения об ошибках.
