const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const source = fs.readFileSync(path.join(__dirname, '../../main/resources/static/dashboard/js/pages/announcements.js'), 'utf8');

test('broadcast requires a fresh confirmation after editing and sends only the reviewed snapshot', async () => {
    const elements = new Map();
    const get = id => {
        if (!elements.has(id)) elements.set(id, {
            value: 'restored browser value', focus() {}, showModal() {}, replaceChildren() {},
            close() { this.onclose(); }
        });
        return elements.get(id);
    };
    const calls = [];
    const Dashboard = {
        fetchJson: async () => [],
        fetchPost: async (url, data) => {
            calls.push(url);
            return {ok: true, json: async () => ({id: 'draft-' + calls.length, total: 31, text: data.text})};
        }
    };
    vm.runInNewContext(source, {window:{Dashboard}, document:{getElementById:get}});
    const body = get('news-body'), preview = get('news-preview');
    const send = get('news-send'), check = get('news-check');
    get('news-open').onclick();
    assert.equal(body.value, '');
    assert.equal(preview.disabled, true);
    body.value = 'draft';
    body.oninput();
    await preview.onclick();
    assert.match(get('news-audience').textContent, /31/);
    assert.equal(send.disabled, true);
    await send.onclick();
    check.checked = true;
    check.onchange();
    get('news-edit').onclick();
    body.value = '<b>plain</b>';
    body.oninput();
    await preview.onclick();
    assert.equal(get('news-copy').textContent, body.value);
    assert.equal(check.checked, false);
    assert.equal(send.disabled, true);
    check.checked = true;
    check.onchange();
    await Promise.all([send.onclick(),send.onclick()]);
    assert.deepEqual(calls, ['/dashboard/api/announcements/preview',
        '/dashboard/api/announcements/preview','/dashboard/api/announcements/draft-2/start']);
    assert.equal(body.value, '');
    body.value = 'private';
    get('news-close').onclick();
    get('news-open').onclick();
    assert.equal(body.value, '');
});
