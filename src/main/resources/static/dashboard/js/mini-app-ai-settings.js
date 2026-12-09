(function () {
    'use strict';

    const root = document.getElementById('app');
    const providerSelect = document.getElementById('provider');
    const keyInput = document.getElementById('key');
    const loadButton = document.getElementById('loadModels');
    const modelsRoot = document.getElementById('models');
    const searchInput = document.getElementById('search');
    const status = document.getElementById('status');
    const credentialsRoot = document.getElementById('credentials');
    const modelFilters = document.getElementById('modelFilters');
    const freeFilterButton = document.getElementById('freeFilter');
    const allFilterButton = document.getElementById('allFilter');
    const noFreeModels = document.getElementById('noFreeModels');
    let sessionToken = null;
    let modelRows = [];
    let activeModelFilter = 'free';

    const tg = window.Telegram && window.Telegram.WebApp;
    const telegramLanguage = tg && tg.initDataUnsafe && tg.initDataUnsafe.user
        ? tg.initDataUnsafe.user.language_code : '';
    const language = (telegramLanguage || navigator.language || 'ru').toLowerCase();
    const english = !language.startsWith('ru');
    const t = function (russian, englishText) { return english ? englishText : russian; };

    applyStaticText();

    const messages = english ? {
        busy: 'Validation is busy. Wait a few seconds and try again.',
        already_running: 'A validation is already running for this account.',
        wait: 'Wait a few seconds before the next validation.',
        saturated: 'Too many keys are being checked right now. Try again later.',
        cooldown: 'Checks were paused after repeated requests. Try again later.',
        catalog_expired: 'The model list expired. Select “Find models” again; your key is still in the field.',
        auth: 'The session or key could not be verified. Check it and open this page from Telegram.',
        quota: 'The provider rejected the request because of the account limit.',
        model: 'The provider does not support this model.',
        network: 'The provider is temporarily unavailable. Your key is still in the field.',
        response: 'The provider returned an unexpected response. Your key is still in the field.',
        context: 'This model does not accept the test request.',
        unavailable: 'AI settings are temporarily unavailable.',
        invalid_request: 'Check the provider and API key.',
        unknown: 'The request failed. Your key is still in the field.'
    } : {
        busy: 'Проверка сейчас занята. Подождите несколько секунд и нажмите ещё раз.',
        already_running: 'Для этого пользователя уже выполняется проверка. Подождите её окончания.',
        wait: 'Подождите несколько секунд перед следующей проверкой.',
        saturated: 'Сейчас проверяют слишком много ключей. Повторите позже.',
        cooldown: 'Слишком частые проверки временно приостановлены. Повторите позже.',
        catalog_expired: 'Список моделей устарел. Нажмите «Найти модели» ещё раз; ключ остался в поле.',
        auth: 'Не удалось подтвердить сессию или ключ. Проверьте ввод и откройте приложение из Telegram.',
        quota: 'Провайдер отклонил запрос из-за лимита аккаунта.',
        model: 'Провайдер не поддерживает эту модель.',
        network: 'Провайдер временно недоступен. Ключ остался в поле.',
        response: 'Провайдер вернул неожиданный ответ. Ключ остался в поле.',
        context: 'Выбранная модель не принимает тестовый запрос.',
        unavailable: 'Настройки ИИ сейчас недоступны.',
        invalid_request: 'Проверьте провайдера и ключ API.',
        unknown: 'Не удалось выполнить запрос. Ключ остался в поле.'
    };

    if (!tg || !tg.initData) {
        root.classList.add('fallback');
        root.replaceChildren(document.createTextNode(t(
            'Откройте настройки через личный чат бота в Telegram.',
            'Open settings from the bot’s private chat in Telegram.')));
        return;
    }
    tg.ready();
    tg.expand();
    start();

    async function start() {
        setStatus(t('Проверка Telegram-сессии…', 'Checking Telegram session…'));
        try {
            const response = await fetch('/dashboard/mini-app/api/ai/session', {
                method: 'POST', credentials: 'omit', cache: 'no-store',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ initData: tg.initData })
            });
            if (!response.ok) throw new Error('auth');
            sessionToken = (await response.json()).token;
            await Promise.all([loadProviders(), loadCredentials()]);
            setStatus(t('Введите ключ и выберите модель. Нажатие «Проверить и сохранить» выполнит один тестовый запрос.',
                'Enter your key and choose a model. “Probe and save” sends one test request.'));
        } catch (error) {
            showError(error);
        }
    }

    async function api(path, options) {
        const headers = Object.assign({ 'X-Mini-App-Session': sessionToken }, options.headers || {});
        const response = await fetch('/dashboard/mini-app/api/ai/' + path, Object.assign({
            credentials: 'omit', cache: 'no-store', headers
        }, options));
        if (!response.ok) {
            let body = {};
            try { body = await response.json(); } catch (_) { /* no body */ }
            const error = new Error(body.error || 'unknown');
            error.providerStatus = body.providerStatus;
            error.providerCode = body.providerCode;
            throw error;
        }
        return response.status === 204 ? null : response.json();
    }

    async function loadProviders() {
        const items = await api('providers', { method: 'GET' });
        providerSelect.replaceChildren();
        items.forEach(function (item) {
            const option = document.createElement('option');
            option.value = item.id;
            option.textContent = item.label;
            providerSelect.appendChild(option);
        });
        if (items.some(function (item) { return item.id === 'openrouter'; })) {
            providerSelect.value = 'openrouter';
        }
    }

    async function loadCredentials() {
        const settings = await api('settings', { method: 'GET' });
        credentialsRoot.replaceChildren();
        if (!settings.credentials.length) {
            credentialsRoot.textContent = t('Пока нет сохранённых ключей.', 'No saved connections yet.');
            credentialsRoot.classList.add('empty');
            return;
        }
        credentialsRoot.classList.remove('empty');
        settings.credentials.forEach(function (credential) {
            const row = document.createElement('div');
            row.className = 'credential';
            const label = document.createElement('span');
            const provider = providerSelect.querySelector('option[value="' + CSS.escape(credential.provider) + '"]');
            const active = settings.activeProvider === credential.provider ? ' · ' + settings.activeModel : '';
            label.textContent = (provider ? provider.textContent : credential.provider) + active;
            const remove = document.createElement('button');
            remove.type = 'button';
            remove.textContent = t('Удалить', 'Delete');
            remove.addEventListener('click', function () { deleteCredential(credential); });
            row.append(label, remove);
            credentialsRoot.appendChild(row);
        });
    }

    loadButton.addEventListener('click', function () { loadModels(0); });

    async function loadModels(waitRetries) {
        modelsRoot.replaceChildren();
        modelFilters.hidden = true;
        noFreeModels.hidden = true;
        modelRows = [];
        const provider = providerSelect.value;
        const key = keyInput.value;
        if (!key) { setStatus(t('Введите API-ключ.', 'Enter an API key.')); return; }
        loadButton.disabled = true;
        setStatus(t('Загружаю список доступных моделей…', 'Loading available models…'));
        try {
            const models = await api('models', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ provider: provider, key: key })
            });
            renderModels(models);
            setStatus(models.length ? t('Выберите модель. Цена указана на каждой строке.',
                'Choose a model. Each row shows its price.') : t('Для этого ключа модели не найдены.',
                'No models were found for this key.'));
        } catch (error) {
            if (error.message === 'wait' && waitRetries < 3) {
                await countdown(loadButton, 5);
                return await loadModels(waitRetries + 1);
            }
            showError(error);
        } finally {
            loadButton.disabled = false;
        }
    }

    providerSelect.addEventListener('change', function () {
        modelsRoot.replaceChildren();
        modelFilters.hidden = true;
        noFreeModels.hidden = true;
        modelRows = [];
    });
    searchInput.addEventListener('input', filterModels);
    freeFilterButton.addEventListener('click', function () { setModelFilter('free'); });
    allFilterButton.addEventListener('click', function () { setModelFilter('all'); });

    function renderModels(models) {
        modelRows = [];
        modelsRoot.replaceChildren();
        const sorted = models.slice().sort(function (left, right) {
            return priceRank(left) - priceRank(right) || left.id.localeCompare(right.id);
        });
        const hasFreeModels = sorted.some(function (model) { return model.free; });
        activeModelFilter = hasFreeModels ? 'free' : 'all';
        modelFilters.hidden = sorted.length === 0;
        noFreeModels.hidden = hasFreeModels || sorted.length === 0;
        noFreeModels.textContent = t(
            'Бесплатных моделей у этого ключа не найдено. Показаны платные модели и модели с неизвестной ценой.',
            'No free models were found for this key. Paid and unknown-price models are shown.');
        freeFilterButton.disabled = !hasFreeModels;
        freeFilterButton.textContent = t('Бесплатные', 'Free models');
        allFilterButton.textContent = t('Все модели', 'All models');
        syncModelFilterButtons();
        sorted.forEach(function (model) {
            const card = document.createElement('article');
            card.className = 'model';
            const head = document.createElement('div');
            head.className = 'model-head';
            const name = document.createElement('span');
            name.className = 'model-id';
            name.textContent = model.id;
            const defaultMark = document.createElement('span');
            defaultMark.className = 'default';
            if (model.id === 'openrouter/free') {
                defaultMark.textContent = t('По умолчанию', 'Default');
            }
            head.append(name);
            if (model.free) {
                const badge = document.createElement('span');
                badge.className = 'free-badge';
                badge.textContent = t('Бесплатно', 'Free');
                head.appendChild(badge);
            }
            if (defaultMark.textContent) head.appendChild(defaultMark);
            const price = document.createElement('div');
            price.className = 'price';
            price.textContent = describePrice(model);
            const save = document.createElement('button');
            save.type = 'button';
            save.textContent = t('Проверить и сохранить', 'Probe and save');
            save.addEventListener('click', function () { probeAndSave(model, save); });
            card.append(head, price, save);
            modelsRoot.appendChild(card);
            modelRows.push({ element: card, model: model });
        });
        filterModels();
    }

    function priceRank(model) {
        return model.free ? 0 : model.priceKnown ? 1 : 2;
    }

    function setModelFilter(filter) {
        activeModelFilter = filter;
        syncModelFilterButtons();
        filterModels();
    }

    function syncModelFilterButtons() {
        freeFilterButton.setAttribute('aria-pressed', String(activeModelFilter === 'free'));
        allFilterButton.setAttribute('aria-pressed', String(activeModelFilter === 'all'));
    }

    function describePrice(model) {
        if (!model.priceKnown) {
            return t('Цена неизвестна. Запрос и проверочный probe могут быть платными.',
                'Price unknown. The request and test probe may be billed.');
        }
        const input = '$' + model.inputUsdPerMillion + t(' / 1 млн входных токенов', ' / 1M input tokens');
        const output = '$' + model.outputUsdPerMillion + t(' / 1 млн выходных токенов', ' / 1M output tokens');
        return model.free ? t('Бесплатно: ', 'Free: ') + input + ' · ' + output
            : input + ' · ' + output + t('. Проверочный запрос может повлечь оплату.',
                '. The test probe may be billed.');
    }

    function filterModels() {
        const query = searchInput.value.trim().toLowerCase();
        modelRows.forEach(function (row) {
            const matchesFilter = activeModelFilter === 'all' || row.model.free;
            row.element.hidden = !matchesFilter || !row.model.id.toLowerCase().includes(query);
        });
    }

    async function probeAndSave(model, button, waitRetries) {
        waitRetries = waitRetries || 0;
        const key = keyInput.value;
        if (!key) { setStatus(t('Ключ остался в поле. Введите его и повторите.',
            'Your key is still in the field. Enter it and try again.')); return; }
        button.disabled = true;
        setStatus(t('Проверяю выбранную модель одним коротким запросом…',
            'Testing the selected model with one short request…'));
        try {
            await api('save', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ provider: providerSelect.value, key: key, modelId: model.id })
            });
            keyInput.value = '';
            modelsRoot.replaceChildren();
            modelRows = [];
            await loadCredentials();
            setStatus(t('Проверка прошла. Ключ сохранён.', 'Probe passed. The key was saved.'));
        } catch (error) {
            if (error.message === 'wait' && waitRetries < 3) {
                await countdown(button, 5);
                return await probeAndSave(model, button, waitRetries + 1);
            }
            showError(error);
        } finally {
            button.disabled = false;
        }
    }

    async function deleteCredential(credential) {
        const proceed = function (confirmed) {
            if (confirmed) deleteCredentialConfirmed(credential);
        };
        if (typeof tg.showConfirm === 'function') {
            tg.showConfirm(t('Удалить сохранённое подключение?', 'Delete this saved connection?'), proceed);
            return;
        }
        if (window.confirm(t('Удалить сохранённое подключение?', 'Delete this saved connection?'))) proceed(true);
    }

    async function deleteCredentialConfirmed(credential) {
        setStatus(t('Удаляю подключение…', 'Deleting connection…'));
        try {
            await api('credential', {
                method: 'DELETE', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ provider: credential.provider, revision: credential.revision })
            });
            await loadCredentials();
            setStatus(t('Подключение удалено.', 'Connection deleted.'));
        } catch (error) {
            showError(error);
        }
    }

    function setStatus(value) { status.textContent = value; }

    function showError(error) {
        let value = messages[error.message] || messages.unknown;
        if (error.providerStatus || error.providerCode) {
            const detail = [];
            if (error.providerStatus) detail.push('HTTP ' + error.providerStatus);
            if (error.providerCode) detail.push(t('код провайдера ', 'provider code ') + error.providerCode);
            value += ' (' + detail.join(', ') + ').';
        }
        setStatus(value);
    }

    async function countdown(button, seconds) {
        button.disabled = true;
        for (let remaining = seconds; remaining > 0; remaining--) {
            setStatus(t('Провайдер ограничивает частоту проверок. Повтор через ' + remaining + ' с…',
                'The provider limits request frequency. Retrying in ' + remaining + 's…'));
            await new Promise(function (resolve) { window.setTimeout(resolve, 1000); });
        }
    }

    function applyStaticText() {
        const staticCopy = {
            title: t('Настройки ИИ', 'AI settings'),
            intro: t('Ваш API-ключ отправляется напрямую на сервер и хранится в зашифрованном виде. В Telegram он не отправляется.',
                'Your API key is sent directly to the server and stored encrypted. It is never sent as a Telegram message.'),
            formLabel: t('Добавить API-ключ', 'Add an API key'),
            provider: t('Провайдер', 'Provider'),
            key: t('API-ключ', 'API key'),
            placeholder: t('Вставьте ключ провайдера', 'Paste your provider key'),
            load: t('Найти модели', 'Find models'),
            search: t('Фильтр моделей', 'Filter models'),
            searchPlaceholder: t('Поиск по названию', 'Search model names'),
            credentials: t('Сохранённые подключения', 'Saved connections'),
            connecting: t('Подключение к Telegram…', 'Connecting to Telegram…'),
            loading: t('Загрузка…', 'Loading…')
        };
        document.documentElement.lang = english ? 'en' : 'ru';
        document.title = staticCopy.title;
        document.getElementById('documentTitle').textContent = staticCopy.title;
        document.getElementById('pageTitle').textContent = staticCopy.title;
        document.getElementById('intro').textContent = staticCopy.intro;
        document.getElementById('formSection').setAttribute('aria-label', staticCopy.formLabel);
        document.getElementById('providerLabel').textContent = staticCopy.provider;
        document.getElementById('keyLabel').textContent = staticCopy.key;
        keyInput.placeholder = staticCopy.placeholder;
        loadButton.textContent = staticCopy.load;
        document.getElementById('searchLabel').textContent = staticCopy.search;
        searchInput.placeholder = staticCopy.searchPlaceholder;
        document.getElementById('credentialsHeading').textContent = staticCopy.credentials;
        document.getElementById('credentials').textContent = staticCopy.loading;
        status.textContent = staticCopy.connecting;
    }
})();
