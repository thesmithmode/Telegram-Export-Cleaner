// Exercise the shipped Stars dashboard against synthetic admin API responses.
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = "src/main/resources/";
const html = fs.readFileSync(path + "templates/dashboard/stars.html", "utf8")
    + fs.readFileSync(path + "templates/dashboard/fragments/stars-confirmation.html", "utf8")
    + fs.readFileSync(path + "templates/dashboard/fragments/mass-compensation.html", "utf8");
class Element {
    constructor(tag) { this.tag = tag; this.textContent = ""; this.dataset = {}; this.children = []; this.listeners = {}; this.value = ""; this.hidden = false; }
    append(...items) { this.children.push(...items); }
    appendChild(item) { this.children.push(item); return item; }
    replaceChildren(...items) { this.children = items; }
    addEventListener(type, cb) { this.listeners[type] = cb; }
    setAttribute(name, value) { this[name] = value; }
    removeAttribute(name) { delete this[name]; }
    click() { return this.listeners.click?.({preventDefault() {}}) ?? this.onclick?.({preventDefault() {}}); }
    reportValidity() { return true; }
    focus() { document.activeElement = this; }
    showModal() { this.open = true; }
    close() { this.open = false; this.listeners.close?.(); }
    all(tag) { return [...(this.tag === tag ? [this] : []), ...this.children.flatMap(n => n.all(tag))]; }
}
const ids = Array.from(html.matchAll(/id="((?:stars|mass-compensation)[\w-]*)"/g), m => [m[1], new Element(m[1])]);
const elements = new Map(ids);
function byId(id) { assert.ok(elements.has(id), id); return elements.get(id); }
global.document = {documentElement: {lang: "ru"}, getElementById: byId, createElement: tag => new Element(tag)};
for (const [, name] of html.matchAll(/data-([a-z-]+)=#\{/g)) byId("stars").dataset[name.replaceAll("-", "")] = name;
const summary = {enabled: true, hasPaidPlans: true, salesPaused: false, netStars: 70, grossStars: 100, refundedStars: 30,
    subscriptions: 5, activeSubscriptions: 3, refunds: 1, paidToday: 2, freeToday: 1,
    prepaidReserveUsd: "4.23", prepaidCredits: 1000};
const balance = {owner: 42, source: "paid", planId: "plus", expires: 2000000000, remaining: 3, quota: 10, status: "ACTIVE", grantId: null};
const calls = [], posts = [];
let ready;
const plans = [{id: "free", price: 0, quota: 10, scheduleLimit: 1, enabled: true, revision: 1, reserveUsd: "1.15", revenueUsd: "0.00"},
    {id: "plus", price: 250, quota: 280, scheduleLimit: 20, enabled: true, revision: 1, reserveUsd: "1.19", revenueUsd: "2.49"}];
global.window = {Dashboard: {
    onReady(cb) { ready = cb(); },
    async fetchJson(url) {
        calls.push(url);
        if (url.startsWith("/dashboard/api/stars?")) return {summary, orders: {content: [
            {...balance, username: "test", created: 1, id: "a".repeat(32), price: 99, compensations: 2, version: 2}
        ], number: 0, size: 20, totalPages: 1, totalElements: 1}};
        if (url.includes("/payment-review?")) return {content: url.includes("owner=42") ?
            [{owner: "42", username: "@test", price: 100, charge: "receipt", created: 1, kind: "subscription",
                retryAfter: posts.some(([path]) => path.endsWith("/refund")) ? 0 : null}] : [],
            number: 0, size: 20, totalPages: 1, totalElements: 1};
        if (url.startsWith("/dashboard/api/stars/usage")) return {content: [{id: 1, owner: 42, created: 1, kind: "admin_add", planId: "plus", delta: 2, bytes: 0, tokens: 0, cached: 0, output: 0, actor: "admin", reason: "grant"}], number: 0, size: 20, totalPages: 1, totalElements: 1};
        if (url === "/dashboard/api/stars/plans") return plans;
        if (url.startsWith("/dashboard/api/stars/overrides")) return [];
        throw new Error(url);
    },
    async fetchPost(url, body) { posts.push([url, body]); return {status: 204, ok: true}; }
}};
const dialog = byId("stars-dialog"), approve = byId("stars-confirm"), cancel = byId("stars-cancel");
let enableConfirm;
const originalTimeout = global.setTimeout;
global.setTimeout = (cb, ms) => { assert.equal(ms, 450); enableConfirm = cb; };
require(process.cwd() + "/" + path + "static/dashboard/js/pages/stars-confirmation.js");
const flush = () => new Promise(resolve => setImmediate(resolve));
async function accept() {
    assert.equal(dialog.open, true);
    assert.equal(document.activeElement, cancel);
    assert.equal(approve.disabled, true);
    approve.click();
    assert.equal(dialog.open, true);
    enableConfirm();
    approve.click();
    approve.click();
    assert.equal(dialog.open, false);
    await flush();
}
async function decline(start, pattern, escape = false) {
    const before = posts.length;
    const pending = start();
    assert.equal(dialog.open, true);
    assert.match(byId("stars-detail").textContent, pattern);
    if (escape) dialog.close();
    else cancel.click();
    await pending;
    await flush();
    approve.click();
    assert.equal(posts.length, before);
}
require(process.cwd() + "/" + path + "static/dashboard/js/pages/stars.js");
(async function () {
    const http = [];
    const isolatedWindow = {addEventListener() {}};
    require("node:vm").runInNewContext(fs.readFileSync(path + "static/dashboard/js/app.js", "utf8"), {
        window: isolatedWindow,
        document: {readyState: "loading", addEventListener() {}, querySelector() { return null; }},
        fetch: async (url, config) => { http.push(config); return {status: 204}; },
        Intl
    });
    await isolatedWindow.Dashboard.fetchPost("/dashboard/api/stars/gift", {}, {idempotencyKey: "single-intent-key"});
    await isolatedWindow.Dashboard.fetchPost("/dashboard/api/feedback", {});
    assert.equal(http[0].headers["Idempotency-Key"], "single-intent-key");
    assert.equal(http[1].headers["Idempotency-Key"], undefined);
    await ready;
    assert.ok(calls.some(url => url.includes("payment-review")));
    assert.ok(!calls.some(url => /usage|rights/.test(url)));
    assert.ok(!elements.has("stars-tab-rights"));
    assert.equal(byId("stars-net").textContent, "70");
    assert.equal(byId("stars-reserve").textContent, "4,23");
    assert.equal(byId("stars-toggle").disabled, false);
    await byId("stars-tab-history").click();
    await Promise.resolve();
    assert.equal(byId("stars-usage-body").children.length, 1);
    byId("stars-history-owner").value = "42";
    await byId("stars-search-history").click();
    assert.match(calls.at(-1), /owner=42/);
    const entry = byId("stars-entry");
    const actions = byId("stars-entry-actions");
    byId("stars-usage-body").children[0].click();
    assert.equal(entry.open, true);
    assert.ok(byId("stars-entry-fields").all("dd").some(field => field.textContent === "grant"));
    assert.equal(byId("stars-entry-identity").all("a")[0].href, "/dashboard/user/42");
    byId("stars-entry-close").click();
    assert.equal(entry.open, false);
    assert.equal(byId("stars-history-owner").value, "42");
    byId("stars-history-owner").value = "@test";
    byId("stars-filter-usage").click();
    byId("stars-category").value = "question";
    byId("stars-through").value = "2026-01-01";
    byId("stars-plan-filter").value = "plus";
    await byId("stars-filter-form").listeners.submit({preventDefault() {}});
    const params = new URL(calls.at(-1), "https://example.org").searchParams;
    assert.equal(params.get("username"), "@test");
    assert.equal(params.get("kind"), "question");
    assert.equal(params.get("plan"), "plus");
    assert.equal(params.get("until"), String(Date.parse("2026-01-01T21:00:00Z") / 1000));
    byId("stars-filter-usage").click();
    await byId("stars-clear").click();
    assert.doesNotMatch(calls.at(-1), /kind=|until=|plan=/);
    await byId("stars-tab-orders-tab").click();
    const order = byId("stars-body").children[0];
    assert.equal(order.all("strong")[0].textContent, "@test");
    order.click();
    actions.children[0].click();
    assert.equal(entry.open, false);
    assert.match(byId("stars-detail").textContent, /3 → 4/);
    byId("stars-cancel").click();
    order.click();
    await actions.children[1].click();
    assert.match(calls.at(-1), /payment-review.*owner=42/);
    assert.equal(posts.length, 0);

    byId("stars-orders-owner").value = "@";
    await byId("stars-tab-summary-tab").click();
    assert.match(calls.at(-1), /stars[?]page=0&size=1$/);
    assert.equal(byId("stars-net").textContent, "70");
    plans.push({...plans[1], id: "start", price: 100, scheduleLimit: 5});
    await byId("stars-tab-plans").click();
    await Promise.resolve();
    assert.equal(byId("stars-plans-body").children.length, 3);
    const paidRow = byId("stars-plans-body").children[1];
    assert.equal(byId("stars-plans-body").children[0].children[3].children[0].max, "5");
    const limit = paidRow.children[3].children[0];
    assert.equal(limit.min, "5");
    assert.equal(limit.max, "100");
    paidRow.children[1].children[0].value = "90";
    paidRow.children[1].children[0].listeners.input();
    assert.equal(limit.min, "1");
    assert.equal(limit.max, "5");
    plans.pop();
    paidRow.children[1].children[0].value = "1";
    paidRow.all("button")[0].click();
    assert.ok(!byId("stars-dialog").open);
    paidRow.children[1].children[0].value = "350";
    paidRow.children[2].children[0].value = "330";
    paidRow.all("button")[0].click();
    await accept();
    assert.deepEqual(posts.pop(), ["/dashboard/api/stars/plans/plus", {price: 350, quota: 330, scheduleLimit: 20, enabled: true, revision: 1}]);
    await byId("stars-tab-payments").click();
    byId("stars-payment-owner").value = "42";
    await byId("stars-search-payments").click();
    const payments = byId("stars-payments-body");
    payments.children[0].click();
    assert.equal(byId("stars-entry-identity").all("a")[0].href, "/dashboard/user/42");
    assert.equal(byId("stars-entry-identity").all("a")[0].textContent, "@test · 42");
    actions.children[0].click();
    assert.match(byId("stars-detail").textContent, /@test.*42.*100.*receipt/s);
    dialog.close();
    await flush();
    approve.click();
    assert.equal(posts.length, 0);
    payments.children[0].click();
    actions.children[0].click();
    await accept();
    assert.deepEqual(posts[0], ["/dashboard/api/stars/refund", {owner: "42", charge: "receipt", price: 100}]);
    payments.children[0].click();
    assert.equal(actions.children.length, 1);
    assert.equal(actions.children[0].textContent, "history");
    byId("stars-entry-close").click();
    assert.equal(byId("stars-free-toggle")["aria-checked"], "true");
    await decline(() => byId("stars-free-toggle").click(), /freehelp/);
    await decline(() => byId("stars-toggle").click(), /stop/, true);
    byId("stars-free-toggle").click();
    await accept();
    assert.deepEqual(posts[1], ["/dashboard/api/stars/plans/free", {price: 0, quota: 10, scheduleLimit: 1, revision: 1, enabled: false}]);
    byId("stars-toggle").click();
    await accept();
    assert.deepEqual(posts[2], ["/dashboard/api/stars/sales", {paused: true}]);
    // The controls now live in the user card.
    for (const id of ["owner-detail", "owner-detail-content", "owner-detail-status", "user-identity", "open-balances"])
        elements.set(id, new Element(id));
    document.querySelector = () => ({dataset: {botUserId: "42"}});
    document.createTextNode = text => Object.assign(new Element("text"), {textContent: text});
    window.Dashboard.createElement = (tag, props, ...children) =>
        Object.assign(new Element(tag), props, {children});
    const rights = [{...balance, orderRef: "b".repeat(32)}, ...Array.from({length: 101}, (_, i) =>
        ({...balance, source: "gift", grantId: "gift-" + i}))];
    window.Dashboard.fetchJson = async (url, params) => {
        if (params) assert.equal(params.owner, "42");
        if (url.endsWith("/rights")) {
            const {page = 0, size} = params;
            return {content: rights.slice(page * size, (page + 1) * size), number: page, totalPages: 2};
        }
        const data = {"users/42": {user: {status: "gift", username: "test", historyUntil: 2000000000, nextExpiry: 2000000000, giftUntil: 2000000000}, counts: {}, modernRights: true,
            purchases: [{...balance, id: "b".repeat(32), plan: "plus", price: 99, compensations: 2,
                expires: Date.now() / 1000 + 100, created: 1}], gifts: [], compensations: []},
            usage: {content: []},
            plans, overrides: [{planId: "plus", quota: 150}], account: {remainingCredits: 3, remainingFree: 10}};
        return data[url.slice("/dashboard/api/stars/".length)];
    };
    let loseGiftResponse = false, giftConflict = false;
    const giftKeys = [];
    const originalPost = window.Dashboard.fetchPost;
    window.Dashboard.fetchPost = async (url, body, options) => {
        if (url.endsWith("/gift")) giftKeys.push(options?.idempotencyKey);
        const result = await originalPost(url, body);
        if (url.endsWith("/gift") && loseGiftResponse) throw new Error("connection lost");
        if (url.endsWith("/gift") && giftConflict) return {status:409, ok:false};
        return result;
    };
    window.crypto = require("node:crypto").webcrypto;
    require(process.cwd() + "/" + path + "static/dashboard/js/pages/owner-detail.js");
    await ready;
    const card = byId("owner-detail-content");
    assert.equal(card.all("button").filter(b => b.text === "Отозвать подарок").length, 101);
    assert.match(byId("user-identity").textContent, /@test · ID 42/);
    assert.equal(card.children[0].all("strong").filter(item => item.text.includes("МСК")).length, 1);
    const choose = label => card.all("button").find(b => b.text === label).click();
    choose("Бессрочно");
    assert.equal(card.all("form")[0].hidden, true);
    choose("На срок");
    assert.equal(card.all("form")[0].hidden, false);
    choose("7 дн.");
    assert.equal(card.all("form")[0].all("input")[0].value, "7");
    choose("Бессрочно");
    const history = card.all("button").find(b => b.text === "Выдать всю историю");
    await decline(() => history.click(), /@test · ID 42.*Бот не отправит уведомление/s);
    await decline(() => card.all("button").find(b => b.text === "Выдать God mode").click(), /ID 42.*Безлимит/s);
    await decline(() => card.all("button").find(b => b.text === "Компенсация +1").click(), /ID 42.*plus.*3 → 4/s);
    card.all("button").find(b => b.text === "Компенсация +1").click();
    await accept();
    assert.deepEqual(posts.pop(), ["/dashboard/api/stars/" + "b".repeat(32) + "/compensate",
        {remaining: 3, version: 2}]);
    window.prompt = () => assert.fail("Telegram WebViews may suppress prompt");
    await decline(() => choose("Отозвать подарок"), /ID 42.*Подарок.*Экспорт после отзыва/s);
    const reason = byId("stars-revoke-reason");
    const beforeRevoke = posts.length;
    choose("Отозвать подарок");
    assert.equal(byId("stars-revoke-field").hidden, false);
    enableConfirm();
    reason.value = "   ";
    reason.oninput();
    approve.click();
    assert.equal(dialog.open, true);
    assert.equal(posts.length, beforeRevoke);
    reason.value = "cancelled";
    reason.oninput();
    assert.equal(approve.disabled, false);
    dialog.close();
    await flush();
    assert.equal(posts.length, beforeRevoke);
    card.all("button").filter(b => b.text === "Отозвать подарок").at(-1).click();
    assert.equal(reason.value, "");
    reason.value = " mistake ";
    reason.oninput();
    await accept();
    assert.equal(reason.value, "");
    assert.equal(posts.length, beforeRevoke + 1);
    assert.deepEqual(posts.pop(), ["/dashboard/api/stars/gift/revoke",
        {owner: 42, grantId: "gift-100", reason: "mistake"}]);
    const personal = card.all("form")[1];
    ["plus", "200", "new limit"].forEach((value, i) => personal.children[i].value = value);
    await decline(() => personal.onsubmit({preventDefault() {}}), /ID 42.*plus.*150 → 200/s);
    await decline(() => personal.children[4].click(), /150 → по тарифу/);
    history.click();
    await accept();
    assert.deepEqual(posts.pop(), ["/dashboard/api/stars/premium", {owner: 42, enabled: true}]);
    const gift = card.all("form")[0];
    function fillGift(form, reason) {
        const [days, tokens, why, full, proportional] = form.all("input");
        form.all("select")[0].value = "plus";
        days.value = "9";
        tokens.value = "120";
        proportional.checked = true;
        proportional.onchange();
        assert.equal(tokens.value, 84);
        assert.match(form.all("p")[0].textContent, /МСК/);
        assert.equal(tokens.min, 0);
        full.checked = false;
        full.onchange();
        assert.equal(tokens.min, 1);
        full.checked = true;
        proportional.checked = false;
        proportional.onchange();
        assert.equal(tokens.value, "120", "turning off the daily calculation restores the owner's manual token limit");
        days.value = "30";
        days.oninput();
        tokens.value = "320";
        why.value = reason;
    }
    fillGift(gift, "welcome");
    await decline(() => gift.onsubmit({preventDefault() {}}), /@test · ID 42.*plus.*320.*30.*Вся история: да.*Бот не отправит уведомление/s);
    loseGiftResponse = true;
    gift.onsubmit({preventDefault() {}});
    gift.all("input")[1].value = "9999";
    await accept();
    const firstGift = posts.pop();
    assert.equal(firstGift[0], "/dashboard/api/stars/gift");
    assert.match(giftKeys[0], /^[0-9a-f]{32}$/);
    assert.deepEqual(firstGift[1], {owner: 42, planId: "plus", quota: 320, days: 30, reason: "welcome", fullHistory: true});
    assert.match(byId("owner-detail-status").textContent, /не подтвержд/i);
    loseGiftResponse = false;
    gift.all("input")[1].value = "320";
    gift.onsubmit({preventDefault() {}});
    await accept();
    assert.deepEqual(posts.pop(), firstGift);
    assert.deepEqual(giftKeys, [giftKeys[0], giftKeys[0]]);
    const newGift = card.all("form")[0];
    fillGift(newGift, "second intent");
    giftConflict = true;
    newGift.onsubmit({preventDefault() {}});
    await accept();
    assert.notEqual(giftKeys[2], giftKeys[0]);
    assert.match(byId("owner-detail-status").textContent, /не подтвержд/i);
    giftConflict = false;
    posts.pop();

    const edit = card.all("form")[2];
    ["add", "2", "manual correction"].forEach((value, i) => edit.children[i].value = value);
    await decline(() => edit.onsubmit({preventDefault() {}}), /ID 42.*Покупка.*3 → 5/s, true);
    edit.onsubmit({preventDefault() {}});
    await accept();
    assert.deepEqual(posts.pop(), ["/dashboard/api/stars/balance", {owner: 42, source: "paid",
        planId: "plus", expires: 2000000000, grantId: null, orderRef: "b".repeat(32), operation: "add", amount: 2,
        expectedRemaining: 3, reason: "manual correction"}]);

    const mass = name => byId("mass-compensation-" + name);
    const labels = new Map([...fs.readFileSync(path + "messages_ru.properties", "utf8")
        .matchAll(/^([\w.]+)=(.*)$/gm)].map(m => [m[1], m[2]]));
    const panel = html.match(/<section [^>]*id="mass-compensation"[^>]+>/)[0];
    for (const [, name, key] of panel.matchAll(/data-(\w+)=#\{([\w.]+)}/g)) {
        assert.ok(labels.has(key), key);
        byId("mass-compensation").dataset[name] = labels.get(key);
    }
    const expected = {awards: [{owner: 42, amount: 107}, {owner: 8, amount: 43}], warnings: []};
    window.Dashboard.fetchJson = async () => [];
    window.Dashboard.fetchPost = async (url, body) => {
        if (url.endsWith("/issue")) posts.push([url, body]);
        return {ok: true, json: async () => expected};
    };
    require(process.cwd() + "/" + path + "static/dashboard/js/pages/mass-compensation.js");
    mass("incident").value = "test outage";
    mass("start").value = "2026-03-10T10:00";
    mass("end").value = "2026-03-15T10:00";
    const preview = () => mass("form").listeners.submit({preventDefault() {}});
    await preview();
    await decline(() => mass("issue").click(), /test outage.*Получателей: 2 · Токенов: 150/s);
    mass("issue").click();
    mass("form").listeners.input();
    await accept();
    assert.equal(posts.length, 3);
    await preview();
    mass("issue").click();
    await accept();
    assert.equal(posts.length, 4);
    assert.equal(posts[3][0], "/dashboard/api/stars/mass-compensation/issue");
    assert.deepEqual(posts[3][1].expected, expected);
    assert.equal(mass("issue").disabled, true);
    // A rejected older preview must never hide the newer recipients while leaving Issue enabled.
    let rejectOld;
    const requestPreview = window.Dashboard.fetchPost;
    window.Dashboard.fetchPost = (url, body) => body.incident === "slow preview"
        ? new Promise((_, reject) => { rejectOld = reject; }) : requestPreview(url, body);
    mass("incident").value = "slow preview";
    const obsolete = preview();
    mass("incident").value = "current preview";
    mass("form").listeners.input();
    await preview();
    const visible = mass("status").textContent;
    assert.equal(mass("results").children.length, 2);
    rejectOld(new Error("old request failed"));
    await obsolete;
    assert.equal(mass("status").textContent, visible);
    assert.equal(mass("results").children.length, 2);
    assert.equal(mass("issue").disabled, false);

    // A confirmed issue may finish after another incident is already being reviewed.
    let finishIssue, finishOldHistory, historyLoads = 0;
    window.Dashboard.fetchJson = async () => {
        if (++historyLoads === 1) return new Promise(resolve => { finishOldHistory = resolve; });
        return [{ id: "latest entry", recipients: 2, amount: 150, created: 2000000000 }];
    };
    window.Dashboard.fetchPost = (url, body) => url.endsWith("/issue")
        ? new Promise(resolve => { finishIssue = () => resolve({ok: true, json: async () => ({})}); })
        : requestPreview(url, body);
    const issuing = mass("issue").click();
    await accept();
    mass("incident").value = "next incident";
    mass("form").listeners.input();
    assert.equal(mass("results").children.length, 0);
    assert.equal(mass("issue").disabled, true);
    await preview();
    finishIssue();
    await issuing;
    assert.equal(historyLoads, 1);
    assert.match(mass("outcome").textContent, /current preview.*начисление выполнено/);
    assert.equal(mass("status").textContent, visible);
    assert.equal(mass("results").children.length, 2);
    assert.equal(mass("issue").disabled, false);
    let failIssue;
    window.Dashboard.fetchPost = (url, body) => url.endsWith("/issue")
        ? new Promise((_, reject) => { failIssue = reject; }) : requestPreview(url, body);
    const uncertain = mass("issue").click();
    await accept();
    mass("incident").value = "third incident";
    mass("form").listeners.input();
    await preview();
    failIssue(new Error("network unavailable"));
    await uncertain;
    assert.equal(historyLoads, 2);
    finishOldHistory([]);
    await flush();
    assert.match(mass("history").children[0].textContent, /latest entry/);
    assert.match(mass("outcome").textContent, /next incident.*network unavailable.*Проверьте журнал/);
    assert.equal(mass("status").textContent, visible);
    assert.equal(mass("issue").disabled, false);
    global.setTimeout = originalTimeout;
})().catch(error => { console.error(error); process.exitCode = 1; });
