const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync('src/main/resources/static/dashboard/js/pages/subscriptions.js', 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));

function harness(status, telegram = true) {
    const node = () => ({
        children: [], dataset: {}, style: {},
        get firstChild() { return this.children[0]; },
        addEventListener(type, fn) { this[type] = fn; },
        appendChild(child) { this.children.push(child); },
        removeChild(child) { this.children.splice(this.children.indexOf(child), 1); },
    });
    const body = node(), error = node(), confirmations = [], requests = [];
    const rows = [24, 48, 72, 168].map((periodHours, i) => ({
        id: 73 + i, status, periodHours, version: "9007199254740993", userDisplay: "@demo", chatDisplay: "Книжный клуб",
    }));
    const copy = {dataset: {"period-1d":"Каждый день", "period-2d":"Два дня", "period-3d":"Три дня", "period-7d":"Неделя"}};
    const prompts = [];
    const loads = [];
    const filters = ['ALL', 'ACTIVE', 'PAUSED', 'ARCHIVED'].map(filter => ({
        ...node(), dataset: {filter}, count: {}, classList: {toggle() {}},
        setAttribute(name, value) { this[name] = value; },
        querySelector() { return this.count; }
    }));
    const document = {createElement: node, addEventListener() {}, querySelectorAll: () => filters,
        querySelector: sel => !sel.startsWith('meta') ? null : sel.includes('_csrf_header') ? {content: 'X-CSRF'} : {content:'test-token'},
        getElementById: id => ({'subscriptions-body': body, 'subscription-error': error, 'subs-i18n': copy})[id]};
    const window = {
        confirm() { assert.fail('native confirm may be blocked'); },
        Telegram: telegram ? {WebApp:{initData: 'synthetic', showConfirm: (message, cb) => {
            prompts.push(message);
            confirmations.push(cb);
        }}} : undefined,
        confirmStarsAction: () => new Promise(resolve => confirmations.push(resolve)),
        Dashboard: {onReady: fn => fn(), fetchJson: async (_, params) => {
            loads.push(params);
            return {content: rows, counts: {ALL: 9, ACTIVE: 2, PAUSED: 3, ARCHIVED: 4}};
        }, setCountBadge() {},
            initSortableTable: (_, config) => {body.redraw = () => config.rerender(rows);}},
    };
    const fetch = (url, opts) => new Promise(resolve => requests.push({url, opts, resolve}));
    vm.runInNewContext(source, {window, document, fetch, clearTimeout, setTimeout});
    return {body, filters, loads, buttons: (i = 0) => body.children[i].children[7].children, error, requests, confirmations, prompts};
}

test('all four periods read data attributes containing a hyphen before a digit', async () => {
    const h = harness('ACTIVE');
    await tick();
    assert.deepEqual(h.body.children.map(row => row.children[2].textContent), ["Каждый день","Два дня","Три дня","Неделя"]);
});

for (const [status, index, path, method] of [
    ['ACTIVE', 0, '/pause', 'PATCH'], ['PAUSED', 0, '/resume', 'PATCH'], ['ARCHIVED', 0, '/restore', 'PATCH'], ['ACTIVE', 1, '', 'DELETE'],
]) {
    test(method + ' ' + path + ' locks the subscription through confirmation, sort and reload', async () => {
        const h = harness(status);
        await tick();
        const action = h.buttons()[index];
        const first = action.click();
        action.click();
        assert.equal(h.confirmations.length, 1);
        assert.match(h.prompts[0], /@demo.*Книжный клуб/s);
        assert.ok(h.buttons().every(b => b.disabled));
        assert.ok(h.buttons(1).every(b => !b.disabled));
        h.confirmations[0](true);
        await tick();
        h.body.redraw();
        assert.ok(h.buttons().every(b => b.disabled));
        h.buttons()[index].click();
        assert.equal(h.confirmations.length, 1);
        assert.equal(h.requests.length, 1);
        const req = h.requests[0];
        assert.equal(req.url, '/dashboard/api/subscriptions/73' + path);
        assert.equal(req.opts.method, method);
        if (path === '/restore') assert.equal(req.opts.body, '{"version":"9007199254740993"}');
        assert.equal(req.opts.headers['X-CSRF'], 'test-token');
        req.resolve({ok: true});
        await first;
        assert.ok(h.buttons().every(b => !b.disabled));
    });
}

test('dialog fallback releases the row on cancellation and reports a failed request', async () => {
    const h = harness('PAUSED', false);
    await tick();
    const cancelled = h.buttons()[0].click();
    h.confirmations[0](false);
    await cancelled;
    assert.equal(h.requests.length, 0);
    assert.ok(h.buttons().every(b => !b.disabled));
    const failed = h.buttons()[0].click();
    h.confirmations[1](true);
    await tick();
    h.requests[0].resolve({ok: false, status: 409, json: async () => ({message:'test failure'})});
    await failed;
    assert.match(h.error.textContent, /test failure/);
    assert.ok(h.buttons().every(b => !b.disabled));
});

test('filters start on active and request each status from page zero', async () => {
    const h = harness('ACTIVE');
    await tick();
    assert.equal(h.loads[0].status, 'ACTIVE');
    assert.deepEqual(h.filters.map(b => b.count.textContent), [9, 2, 3, 4]);
    for (const button of h.filters) {
        button.click();
        await tick();
        assert.equal(h.loads.at(-1).status, button.dataset.filter);
        assert.equal(h.loads.at(-1).page, 0);
        assert.equal(button['aria-pressed'], 'true');
        assert.equal(h.filters.filter(b => b['aria-pressed'] === 'true').length, 1);
    }
});

test('a stale restore refreshes the archive and shows localized feedback', async () => {
    const h = harness('ARCHIVED');
    await tick();
    h.filters[3].click();
    await tick();
    const action = h.buttons()[0].click();
    h.confirmations[0](true);
    await tick();
    h.requests[0].resolve({ok: false, status: 409, json: async () => ({})});
    await action;
    assert.equal(h.error.textContent, 'Расписание изменено или удалено.');
    assert.deepEqual(h.loads.map(p => p.status), ['ACTIVE', 'ARCHIVED', 'ARCHIVED']);
});
