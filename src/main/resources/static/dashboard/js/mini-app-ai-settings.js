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
    let savedRevision = null;
    let currentCatalog = null;
    let settingsRequest = 0;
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
        credential_changed: 'This connection changed. Reopen settings and choose it again.',
        catalog_expired: 'The model list expired. Select “Find models” again; your key is still in the field.',
        policy: 'The provider blocked this request under its policies.',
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
        credential_changed: 'Подключение изменилось. Откройте настройки заново и выберите его снова.',
        catalog_expired: 'Список моделей устарел. Нажмите «Найти модели» ещё раз; ключ остался в поле.',
        policy: 'Провайдер заблокировал этот запрос по своим правилам.',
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
            await loadProviders();
            await loadCredentials();
            setStatus(t('Добавьте ключ или выберите сохранённое подключение. «Проверить и сохранить» отправит один тестовый запрос.',
                'Add a key or select a saved connection. “Probe and save” sends one test request.'));
        } catch (error) {
            showError(error);
        }
    }

    async function api(path, options) {
        const headers = Object.assign({ 'X-Mini-App-Session': sessionToken }, options.headers || {});
        const response = await fetch('/dashboard/mini-app/api/ai/' + path, Object.assign({
            credentials: 'omit', cache: 'no-store'
        }, options, { headers: headers }));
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
        const request = ++settingsRequest;
        const settings = await api('settings', { method: 'GET' });
        if (request !== settingsRequest) return;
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
            remove.className = 'remove-credential';
            remove.textContent = t('Удалить', 'Delete');
            remove.addEventListener('click', function () { deleteCredential(credential); });
            const edit = document.createElement('button');
            edit.type = 'button';
            edit.textContent = t('Сменить модель', 'Change model');
            edit.addEventListener('click', function () {
                providerSelect.value = credential.provider;
                keyInput.value = '';
                savedRevision = credential.revision;
                loadModels();
            });
            row.append(label);
            if (provider) row.append(edit);
            row.append(remove);
            credentialsRoot.appendChild(row);
        });
    }

    loadButton.addEventListener('click', loadModels);

    function clearCatalog() {
        currentCatalog = null;
        modelsRoot.replaceChildren();
        modelFilters.hidden = true;
        noFreeModels.hidden = true;
        modelRows = [];
        loadButton.disabled = false;
    }

    function resetFormSelection() {
        savedRevision = null;
        clearCatalog();
        setStatus('');
    }

    function catalogIsCurrent(catalog) {
        return currentCatalog === catalog && providerSelect.value === catalog.provider
            && keyInput.value === (catalog.key || '') && savedRevision === (catalog.revision || null);
    }

    function loadModels() {
        clearCatalog();
        const provider = providerSelect.value;
        const key = keyInput.value;
        if (!key && !savedRevision) {
            setStatus(t('Введите API-ключ.', 'Enter an API key.'));
            return;
        }
        const catalog = savedRevision ? { provider, revision: savedRevision } : { provider, key };
        currentCatalog = catalog;
        return requestModels(catalog, 0);
    }

    async function requestModels(catalog, waitRetries) {
        if (!catalogIsCurrent(catalog)) return;
        loadButton.disabled = true;
        setStatus(t('Загружаю список доступных моделей…', 'Loading available models…'));
        try {
            const models = await api('models', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(catalog)
            });
            if (!catalogIsCurrent(catalog)) return;
            renderModels(models, catalog);
            setStatus(models.length ? t('Выберите модель. Цена указана на каждой строке.',
                'Choose a model. Each row shows its price.') : t('Модели для этого подключения не найдены.',
                'No models were found for this connection.'));
        } catch (error) {
            if (!catalogIsCurrent(catalog)) return;
            if (error.message === 'wait' && waitRetries < 3) {
                await countdown(catalog);
                return await requestModels(catalog, waitRetries + 1);
            }
            showError(error);
        } finally {
            if (catalogIsCurrent(catalog)) loadButton.disabled = false;
        }
    }

    providerSelect.addEventListener('change', resetFormSelection);
    keyInput.addEventListener('input', resetFormSelection);
    searchInput.addEventListener('input', filterModels);
    freeFilterButton.addEventListener('click', function () { setModelFilter('free'); });
    allFilterButton.addEventListener('click', function () { setModelFilter('all'); });

    function renderModels(models, catalog) {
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
            save.addEventListener('click', function () { probeAndSave(catalog, model, save, 0); });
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

    async function probeAndSave(catalog, model, button, waitRetries) {
        if (!catalogIsCurrent(catalog)) return;
        button.disabled = true;
        setStatus(t('Проверяю выбранную модель одним коротким запросом…',
            'Testing the selected model with one short request…'));
        try {
            await api('save', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(Object.assign({ modelId: model.id }, catalog))
            });
            if (!catalogIsCurrent(catalog)) {
                await loadCredentials();
                return;
            }
            keyInput.value = '';
            resetFormSelection();
            setStatus(t('Проверка прошла. Модель сохранена.', 'Probe passed. The model was saved.'));
            await loadCredentials();
        } catch (error) {
            if (!catalogIsCurrent(catalog)) return;
            if (error.message === 'wait' && waitRetries < 3) {
                await countdown(catalog);
                return await probeAndSave(catalog, model, button, waitRetries + 1);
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
        if (savedRevision === credential.revision) resetFormSelection();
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

    async function countdown(catalog) {
        for (let remaining = 5; remaining > 0 && catalogIsCurrent(catalog); remaining--) {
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
