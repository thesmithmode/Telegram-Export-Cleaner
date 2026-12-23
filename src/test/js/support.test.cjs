const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const crypto = require('node:crypto');
const source = fs.readFileSync(path.join(__dirname, '../../main/resources/static/dashboard/js/pages/support.js'), 'utf8');

test('support uses a blank composer, explicit review and one send per confirmation', async () => {
    const elements = new Map();
    const get = id => {
        if (!elements.has(id)) elements.set(id, {
            value: 'restored browser value', focus() {}, showModal() {}, replaceChildren() {},
            close() { this.onclose(); }
        });
        return elements.get(id);
    };
    const document = {
        getElementById: get,
        querySelector: () => ({dataset: {botUserId: '123'}})
    };
    const sends = [];
    const Dashboard = {
        fetchJson: async () => [],
        fetchPost: async (url, body) => {
            sends.push({url, body});
            return {ok:true, json: async () => ({status:'SENT'})};
        }
    };
    vm.runInNewContext(source, {window:{Dashboard}, document, crypto});
    const body = get('support-body'), next = get('support-next');
    get('user-identity').textContent = '@example';
    get('support-open').onclick();
    assert.equal(body.value, '');
    assert.equal(next.disabled, true);
    body.value = 'first';
    body.oninput();
    await next.onclick({detail:1});
    await next.onclick({detail:2});
    assert.equal(sends.length, 0);
    assert.equal(body.readOnly,true);
    assert.match(get('support-result').textContent, /@example.*123/);
    get('support-edit').onclick();
    body.value = 'final';
    body.oninput();
    await next.onclick({detail:1});
    await Promise.all([next.onclick({detail:1}), next.onclick({detail:1})]);
    assert.equal(sends.length, 1);
    assert.equal(sends[0].url,'/dashboard/api/stars/users/123/messages');
    assert.equal(sends[0].body.text,'final');
    assert.match(sends[0].body.requestId,/^[a-f0-9-]{36}$/);
    assert.equal(body.value,'');
    body.value = 'unsent';
    get('support-close').onclick();
    get('user-identity').textContent = 'Пример · @example · ID 123';
    get('support-history').onclick();
    assert.equal(get('support-target').textContent, 'Пример · @example · Telegram ID 123');
    get('support-close').onclick();
    get('user-identity').textContent = '123';
    get('support-open').onclick();
    assert.equal(get('support-target').textContent, 'Telegram ID 123');
    assert.equal(body.value,'');
});
