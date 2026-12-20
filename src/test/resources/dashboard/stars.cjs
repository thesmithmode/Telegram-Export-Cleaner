// Exercise the shipped Stars dashboard against synthetic admin API responses.
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = "src/main/resources/";
const html = fs.readFileSync(path + "templates/dashboard/stars.html", "utf8");
class Element {
    constructor(tag) { this.tag = tag; this.textContent = ""; this.dataset = {}; this.children = []; this.listeners = {}; this.value = ""; this.hidden = false; }
    append(...items) { this.children.push(...items); }
    replaceChildren(...items) { this.children = items; }
    addEventListener(type, cb) { this.listeners[type] = cb; }
    setAttribute(name, value) { this[name] = value; }
    removeAttribute(name) { delete this[name]; }
    click() { return this.listeners.click?.({preventDefault() {}}) ?? this.onclick?.({preventDefault() {}}); }
    reportValidity() { return true; }
    focus() {}
    showModal() { this.open = true; }
    close() { this.open = false; this.listeners.close?.(); }
    all(tag) { return [...(this.tag === tag ? [this] : []), ...this.children.flatMap(n => n.all(tag))]; }
}
const ids = Array.from(html.matchAll(/id="(stars[\w-]*)"/g), m => [m[1], new Element(m[1])]);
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
const plans = [{id: "free", price: 0, quota: 10, enabled: true, revision: 1, reserveUsd: "1.15", revenueUsd: "0.00"},
    {id: "plus", price: 300, quota: 320, enabled: true, revision: 1, reserveUsd: "1.36", revenueUsd: "2.98"}];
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
require(process.cwd() + "/" + path + "static/dashboard/js/pages/stars.js");
(async function () {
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
    await byId("stars-tab-plans").click();
    await Promise.resolve();
    assert.equal(byId("stars-plans-body").children.length, 2);
    const paidRow = byId("stars-plans-body").children[1];
    paidRow.children[1].children[0].value = "1";
    paidRow.all("button")[0].click();
    assert.ok(!byId("stars-dialog").open);
    paidRow.children[1].children[0].value = "350";
    paidRow.children[2].children[0].value = "330";
    paidRow.all("button")[0].click();
    await byId("stars-action-form").listeners.submit({preventDefault() {}});
    assert.deepEqual(posts.pop(), ["/dashboard/api/stars/plans/plus", {price: 350, quota: 330, enabled: true, revision: 1}]);
    await byId("stars-tab-payments").click();
    byId("stars-payment-owner").value = "42";
    await byId("stars-search-payments").click();
    const payments = byId("stars-payments-body");
    payments.children[0].click();
    assert.equal(byId("stars-entry-identity").all("a")[0].href, "/dashboard/user/42");
    assert.equal(byId("stars-entry-identity").all("a")[0].textContent, "@test · 42");
    actions.children[0].click();
    assert.match(byId("stars-detail").textContent, /42.*100.*receipt/);
    byId("stars-cancel").click();
    assert.equal(posts.length, 0);
    payments.children[0].click();
    actions.children[0].click();
    await byId("stars-action-form").listeners.submit({preventDefault() {}});
    assert.deepEqual(posts[0], ["/dashboard/api/stars/refund", {owner: "42", charge: "receipt", price: 100}]);
    payments.children[0].click();
    assert.equal(actions.children.length, 1);
    assert.equal(actions.children[0].textContent, "history");
    byId("stars-entry-close").click();
    assert.equal(byId("stars-free-toggle")["aria-checked"], "true");
    byId("stars-free-toggle").click();
    await byId("stars-action-form").listeners.submit({preventDefault() {}});
    assert.deepEqual(posts[1], ["/dashboard/api/stars/plans/free", {price: 0, quota: 10, revision: 1, enabled: false}]);
    byId("stars-toggle").click();
    await byId("stars-action-form").listeners.submit({preventDefault() {}});
    assert.deepEqual(posts[2], ["/dashboard/api/stars/sales", {paused: true}]);
    // The controls now live in the user card.
    for (const id of ["owner-detail", "owner-detail-content", "owner-detail-status", "user-identity"])
        elements.set(id, new Element(id));
    document.querySelector = () => ({dataset: {botUserId: "42"}});
    document.createTextNode = text => Object.assign(new Element("text"), {textContent: text});
    window.Dashboard.createElement = (tag, props, ...children) =>
        Object.assign(new Element(tag), props, {children});
    window.Dashboard.fetchJson = async (url, params) => {
        if (params) assert.equal(params.owner, "42");
        const data = {"users/42": {user: {status: "paid", username: "test"}, counts: {}, modernRights: true,
            purchases: [], gifts: [], compensations: []}, rights: {content: [balance]}, usage: {content: []},
            plans, overrides: [], account: {remainingCredits: 3, remainingFree: 10}};
        return data[url.slice("/dashboard/api/stars/".length)];
    };
    require(process.cwd() + "/" + path + "static/dashboard/js/pages/owner-detail.js");
    await ready;
    const card = byId("owner-detail-content");
    assert.match(byId("user-identity").textContent, /@test · ID 42/);
    const history = card.all("button").find(b => b.text === "Выдать всю историю");
    window.confirm = () => false;
    await history.click();
    assert.equal(posts.length, 3);
    window.confirm = () => true;
    await history.click();
    assert.deepEqual(posts.pop(), ["/dashboard/api/stars/premium", {owner: 42, enabled: true}]);
    const gift = card.all("form")[0];
    ["plus", "320", "30", "welcome"].forEach((value, i) => gift.children[i].value = value);
    await gift.onsubmit({preventDefault() {}});
    assert.deepEqual(posts.pop(), ["/dashboard/api/stars/gift", {owner: 42, planId: "plus",
        quota: 320, days: 30, reason: "welcome", fullHistory: true}]);
    const edit = card.all("form")[2];
    ["add", "2", "manual correction"].forEach((value, i) => edit.children[i].value = value);
    await edit.onsubmit({preventDefault() {}});
    assert.deepEqual(posts.pop(), ["/dashboard/api/stars/balance", {owner: 42, source: "paid",
        planId: "plus", expires: 2000000000, grantId: null, operation: "add", amount: 2,
        expectedRemaining: 3, reason: "manual correction"}]);
})().catch(error => { console.error(error); process.exitCode = 1; });
