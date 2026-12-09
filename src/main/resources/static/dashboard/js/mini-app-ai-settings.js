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
    let sessionToken = null;
    let modelRows = [];

    const messages = {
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

    const tg = window.Telegram && window.Telegram.WebApp;
    if (!tg || !tg.initData) {
        root.classList.add('fallback');
        root.replaceChildren(document.createTextNode('Откройте настройки через личный чат бота в Telegram.'));
        return;
    }
    tg.ready();
    tg.expand();
    start();

    async function start() {
        setStatus('Проверка Telegram-сессии…');
        try {
            const response = await fetch('/dashboard/mini-app/api/ai/session', {
                method: 'POST', credentials: 'omit', cache: 'no-store',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ initData: tg.initData })
            });
            if (!response.ok) throw new Error('auth');
            sessionToken = (await response.json()).token;
            await Promise.all([loadProviders(), loadCredentials()]);
            setStatus('Введите ключ и выберите модель. Нажатие «Проверить и сохранить» выполнит один тестовый запрос.');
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
            credentialsRoot.textContent = 'Пока нет сохранённых ключей.';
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
            remove.textContent = 'Удалить';
            remove.addEventListener('click', function () { deleteCredential(credential); });
            row.append(label, remove);
            credentialsRoot.appendChild(row);
        });
    }

    loadButton.addEventListener('click', function () { loadModels(0); });

    async function loadModels(waitRetries) {
        modelsRoot.replaceChildren();
        modelRows = [];
        const provider = providerSelect.value;
        const key = keyInput.value;
        if (!key) { setStatus('Введите API-ключ.'); return; }
        loadButton.disabled = true;
        setStatus('Загружаю список доступных моделей…');
        try {
            const models = await api('models', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ provider: provider, key: key })
            });
            renderModels(models);
            setStatus(models.length ? 'Выберите модель. Цена указана на каждой строке.' : 'Для этого ключа модели не найдены.');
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
        modelRows = [];
    });
    searchInput.addEventListener('input', filterModels);

    function renderModels(models) {
        modelRows = [];
        modelsRoot.replaceChildren();
        models.forEach(function (model) {
            const card = document.createElement('article');
            card.className = 'model';
            const head = document.createElement('div');
            head.className = 'model-head';
            const name = document.createElement('span');
            name.className = 'model-id';
            name.textContent = model.id;
            const defaultMark = document.createElement('span');
            defaultMark.className = 'default';
            if (model.id === 'openrouter/free') defaultMark.textContent = 'Бесплатная по умолчанию';
            head.append(name, defaultMark);
            const price = document.createElement('div');
            price.className = 'price';
            price.textContent = describePrice(model);
            const save = document.createElement('button');
            save.type = 'button';
            save.textContent = 'Проверить и сохранить';
            save.addEventListener('click', function () { probeAndSave(model, save); });
            card.append(head, price, save);
            modelsRoot.appendChild(card);
            modelRows.push({ element: card, model: model });
        });
        filterModels();
    }

    function describePrice(model) {
        if (!model.priceKnown) return 'Цена неизвестна. Запрос и проверочный probe могут быть платными.';
        const input = '$' + model.inputUsdPerMillion + ' / 1 млн входных токенов';
        const output = '$' + model.outputUsdPerMillion + ' / 1 млн выходных токенов';
        return model.free ? 'Бесплатно: ' + input + ' · ' + output
            : input + ' · ' + output + '. Проверочный запрос может повлечь оплату.';
    }

    function filterModels() {
        const query = searchInput.value.trim().toLowerCase();
        modelRows.forEach(function (row) {
            row.element.hidden = !row.model.id.toLowerCase().includes(query);
        });
    }

    async function probeAndSave(model, button, waitRetries) {
        waitRetries = waitRetries || 0;
        const key = keyInput.value;
        if (!key) { setStatus('Ключ остался в поле. Введите его и повторите.'); return; }
        button.disabled = true;
        setStatus('Проверяю выбранную модель одним коротким запросом…');
        try {
            await api('save', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ provider: providerSelect.value, key: key, modelId: model.id })
            });
            keyInput.value = '';
            modelsRoot.replaceChildren();
            modelRows = [];
            await loadCredentials();
            setStatus('Проверка прошла. Ключ сохранён.');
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
            tg.showConfirm('Удалить сохранённое подключение?', proceed);
            return;
        }
        if (window.confirm('Удалить сохранённое подключение?')) proceed(true);
    }

    async function deleteCredentialConfirmed(credential) {
        setStatus('Удаляю подключение…');
        try {
            await api('credential', {
                method: 'DELETE', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ provider: credential.provider, revision: credential.revision })
            });
            await loadCredentials();
            setStatus('Подключение удалено.');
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
            if (error.providerCode) detail.push('код провайдера ' + error.providerCode);
            value += ' (' + detail.join(', ') + ').';
        }
        setStatus(value);
    }

    async function countdown(button, seconds) {
        button.disabled = true;
        for (let remaining = seconds; remaining > 0; remaining--) {
            setStatus('Провайдер ограничивает частоту проверок. Повтор через ' + remaining + ' с…');
            await new Promise(function (resolve) { window.setTimeout(resolve, 1000); });
        }
    }
})();
