const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { test } = require('node:test');
const { runInNewContext } = require('node:vm');

const source = readFileSync(new URL('../../main/resources/static/dashboard/js/mini-app-ai-settings.js',
    require('node:url').pathToFileURL(__filename)), 'utf8');

class Element {
    value = '';
    children = [];
    events = {};
    classList = { add() {}, remove() {} };
    addEventListener(event, callback) { this.events[event] = callback; }
    replaceChildren() { this.children = []; }
    append(...children) { this.children.push(...children); }
    appendChild(child) { this.append(child); }
    setAttribute() {}
    querySelector(selector) {
        const value = /^option\[value="([^"]*)"\]$/.exec(selector)?.[1];
        return this.children.find(child => child.value === value);
    }
}

const flush = () => new Promise(resolve => setImmediate(resolve));
const model = id => ({ id, free: true, priceKnown: true });

async function setup(credentials = []) {
    const elements = new Map();
    const element = id => {
        if (!elements.has(id)) elements.set(id, new Element());
        return elements.get(id);
    };
    const calls = [];
    const timers = [];
    runInNewContext(source, {
        document: { getElementById: element, createElement: () => new Element(), documentElement: {} },
        window: {
            Telegram: { WebApp: { initData: 'synthetic', ready() {}, expand() {} } },
            setTimeout: resolve => timers.push(resolve)
        },
        CSS: { escape: value => value },
        navigator: { language: 'en' },
        fetch: async (url, options) => {
            const path = url.split('/').pop();
            const responses = {
                session: { token: 'test' },
                providers: [{ id: 'openrouter', label: 'OpenRouter' }, { id: 'zai', label: 'Z.ai' }],
                settings: { credentials }
            };
            if (path in responses) return { ok: true, json: async () => responses[path] };
            return new Promise(resolve => calls.push({
                path, headers: options.headers, body: JSON.parse(options.body),
                reply: (body, ok = true) => resolve({ ok, json: async () => body })
            }));
        }
    });
    await flush();
    return { element, calls, timers };
}

for (const [field, event, value] of [['provider', 'change', 'zai'], ['key', 'input', 'new-test-key']]) {
    test('ignores a late catalog after changing ' + field, async () => {
        const { element, calls } = await setup();
        element('key').value = 'synthetic';
        element('loadModels').events.click();
        element(field).value = value;
        element(field).events[event]?.();
        calls[0].reply([model('old/model')]);
        await flush();
        assert.equal(element('models').children.length, 0);
    });

    test('ignores old model buttons and retries after changing ' + field, async () => {
        const { element, calls, timers } = await setup();
        element('key').value = 'synthetic';
        element('loadModels').events.click();
        calls[0].reply([model('old/model')]);
        await flush();
        const save = element('models').children[0].children.at(-1);
        save.events.click();
        calls[1].reply({ error: 'wait' }, false);
        await flush();
        element(field).value = value;
        element(field).events[event]?.();
        save.events.click();
        while (timers.length) {
            timers.shift()();
            await flush();
        }
        assert.equal(calls.length, 2);
    });
}

test('loads and saves a model using a saved revision with an empty key field', async () => {
    const revision = '123e4567-e89b-12d3-a456-426614174000';
    const { element, calls } = await setup([{ provider: 'openrouter', revision }]);
    const edit = element('credentials').children[0].children.find(child => child.textContent === 'Change model');
    assert.ok(edit);
    edit.events.click();
    assert.equal(element('key').value, '');
    assert.equal(calls[0].path, 'models');
    assert.equal(calls[0].headers['X-Mini-App-Session'], 'test');
    assert.deepEqual(calls[0].body, { provider: 'openrouter', revision });
    calls[0].reply([model('new/model')]);
    await flush();
    element('models').children[0].children.at(-1).events.click();
    assert.deepEqual(calls[1].body, { provider: 'openrouter', revision, modelId: 'new/model' });
});
