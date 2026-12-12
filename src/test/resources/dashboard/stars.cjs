// Exercise the shipped script against a synthetic document and the dashboard's fetch contract.
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = "src/main/resources/";
const html = fs.readFileSync(path + "templates/dashboard/stars.html", "utf8");
class Element {
    constructor(tag) {
        this.tag = tag;
        this.dataset = {};
        this.children = [];
        this.listeners = {};
        this.textContent = "";
    }
    append(...items) { this.children.push(...items); }
    replaceChildren(...items) { this.children = items; }
    addEventListener(type, cb) { this.listeners[type] = cb; }
    setAttribute(name, value) { this[name] = value; }
    click() { if (!this.disabled) return (this.onclick || this.listeners.click)(); }
    focus() {}
    showModal() { this.open = true; }
    close() { this.open = false; this.listeners.close?.(); }
    all(tag) { return [...(this.tag === tag ? [this] : []), ...this.children.flatMap(n => n.all(tag))]; }
}
const elements = new Map(Array.from(html.matchAll(/id="(stars[\w-]*)"/g), m => [m[1], new Element(m[1])]));
function byId(id) { assert.ok(elements.has(id), id); return elements.get(id); }
global.document = {documentElement: {lang: "en"}, getElementById: byId, createElement: tag => new Element(tag)};
for (const [, name] of html.matchAll(/data-([a-z]+)=#\{/g)) byId("stars").dataset[name] = name;
const summary = {enabled: true, salesPaused: false, netStars: 70, grossStars: 100, refundedStars: 30,
    subscriptions: 5, activeSubscriptions: 3, refunds: 1, paidToday: 6, freeToday: 3};
const order = {id: "0123456789abcdef0123456789abcdef", owner: 42, quota: 10, remaining: 3, version: 5, compensations: 1,
    expires: 2000000000, status: "ACTIVE"};
const rows = [order, {...order, status: "REFUNDED"}, {...order, status: "EXPIRED"},
    {...order, compensations: 5}, {...order, remaining: 10}];
const posts = [];
let firstLoad, status = 204, unavailable = false;
global.window = {Dashboard: {
    onReady(cb) { firstLoad = cb(); },
    async fetchJson(url, params) {
        assert.equal(url, "/dashboard/api/stars");
        assert.equal(params.size, 20);
        if (unavailable) throw new Error("private diagnostic");
        return {summary, orders: {content: params.page ? [] : rows, number: params.page,
            size: 20, totalPages: 2, totalElements: 21}};
    },
    async fetchPost(url, body) {
        posts.push([url, body]);
        if (status === 0) throw new Error("lost reply");
        return {status, ok: status === 204};
    }
}};
require(process.cwd() + "/" + path + "static/dashboard/js/pages/stars.js");
(async function () {
    await firstLoad;
    assert.equal(byId("stars-net").textContent, "70");
    const actions = byId("stars-body").all("button").filter(b => !b.disabled);
    assert.equal(actions.length, 1);
    actions[0].click();
    assert.equal(byId("stars-dialog").open, true);
    assert.match(byId("stars-detail").textContent, /42/);
    byId("stars-cancel").click();
    assert.equal(posts.length, 0);
    actions[0].click();
    await Promise.all([byId("stars-confirm").click(), byId("stars-confirm").click()]);
    assert.deepEqual(posts, [["/dashboard/api/stars/0123456789abcdef0123456789abcdef/compensate", {remaining: 3, version: 5}]]);
    status = 409;
    byId("stars-toggle").click();
    await byId("stars-confirm").click();
    assert.deepEqual(posts[1], ["/dashboard/api/stars/sales", {paused: true}]);
    assert.equal(byId("stars-notice").textContent, "conflict");
    summary.salesPaused = true;
    await byId("stars-refresh").click();
    assert.equal(byId("stars-toggle").textContent, "resume");
    status = 0;
    byId("stars-toggle").click();
    await byId("stars-confirm").click();
    assert.deepEqual(posts[2], ["/dashboard/api/stars/sales", {paused: false}]);
    assert.equal(byId("stars-notice").textContent, "unknown");
    assert.equal(byId("stars-toggle").textContent, "resume");
    await byId("stars-next").click();
    assert.equal(byId("stars-empty").hidden, false);
    assert.equal(byId("stars-next").disabled, true);
    unavailable = true;
    await byId("stars-prev").click();
    assert.equal(byId("stars-toggle").disabled, true);
    assert.equal(byId("stars-notice").textContent, "error");
    unavailable = false;
    summary.enabled = false;
    await byId("stars-refresh").click();
    assert.equal(byId("stars-toggle").disabled, true);
    assert.equal(posts.length, 3);
})().catch(error => { console.error(error); process.exitCode = 1; });
