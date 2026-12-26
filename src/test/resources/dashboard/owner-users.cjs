// Run the shipped owner directory with a transient error on page two; no live data.
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const resources = "src/main/resources/";
const html = fs.readFileSync(resources + "templates/dashboard/users.html", "utf8");
const script = fs.readFileSync(resources + "static/dashboard/js/pages/owner-users.js", "utf8");
class Element {
    constructor(tag) {
        this.tag = tag; this.children = []; this.options = []; this.dataset = {};
        this.classList = {toggle: () => this.open = !this.open};
    }
    setAttribute(key, value) { this[key] = value; }
    replaceChildren(...items) { this.children = items; }
    append(...items) { this.children.push(...items); }
}
const el = (tag, attrs, ...items) => Object.assign(new Element(tag), attrs || {}, {children: items});
const nodes = new Map([...html.matchAll(/id="(owner-[\w-]+)"/g)].map(m => [m[1], new Element(m[1])]));
const id = key => nodes.get("owner-" + key);
id("sort").options = [...html.matchAll(/<option value="([^"]+)"/g)].map(m => ({value: m[1]}));
id("metric-note").dataset = {all: "all", period: "period", error: "Load failed. Select Refresh."};
id("users").dataset = {gift:"Gift", details:"Access and statistics"};
const flush = () => new Promise(resolve => setImmediate(resolve));
const pending = [];
const doc = {documentElement: {lang: "en"}, getElementById: key => nodes.get(key), querySelectorAll: () => []};
const win = {history: {replaceState() {}}, location: {href: "https://tec.test/dashboard/users", search: "?sort=name&direction=desc"}, Dashboard: {
    telegramAction: () => el("a"), formatNumber: String, formatDate: String, formatBytes: String, createElement: el, onReady: cb => cb(), setCountBadge() {}, readPeriodFromUrl: () => ({period: "week"}),
    fetchJson: (url, params) => new Promise((resolve, reject) => pending.push({url, params, resolve, reject})),
}};
(async () => {
    vm.runInNewContext(script, {window: win, document: doc, URL, URLSearchParams});
    const page = {content: [], totalPages: 2, totalElements: 51};
    pending[0].resolve(page); await flush();
    assert.equal(id("next").disabled, false);
    id("next").onclick(); pending[1].reject(new Error("offline")); await flush();
    assert.equal(id("prev").disabled, false, "must still be able to return to page one after an error on page two");
    assert.equal(id("next").disabled, true);
    assert.equal(id("page").textContent, "", "do not keep page-one numbering next to a failed page-two request");
    assert.equal(id("retry").hidden, false);
    id("retry").onclick();
    assert.equal(id("retry").hidden, true);
    assert.deepEqual({...pending[2].params}, {page: 1, size: 50, sort: "name", direction: "desc", period: "week"});
    pending[2].resolve(page); await flush();
    assert.equal(id("page").textContent, "2 / 2"); assert.equal(id("retry").hidden, true);
    id("prev").onclick(); pending[3].reject(new Error("offline")); await flush();
    assert.equal(id("prev").disabled, true); assert.equal(id("retry").hidden, false);
    id("retry").onclick(); pending[4].resolve(page); await flush();
    assert.equal(id("page").textContent, "1 / 2"); assert.equal(id("next").disabled, false);
    id("query").value = " @Test ";
    id("search").onsubmit({preventDefault() {}});
    assert.equal(pending[5].params.q, "@Test");
    id("sort").value = "expiry";
    id("sort").onchange();
    assert.equal(pending[6].params.direction, "asc");
    assert.equal(pending[6].params.q, "@Test");
    const giftUntil = Math.floor(Date.now() / 1000) + 600;
    const paidUntil = giftUntil + 10 * 86400;
    pending[6].resolve({...page, content: [
        {owner: 42, displayName: "Alex", username: "alex_demo", status: "gift", lifetimeHistory: true, giftUntil, nextExpiry: giftUntil},
        {owner: 43, username: "demo", status: "paid", paidUntil, giftUntil, nextExpiry: giftUntil},
        {owner: 44, status: "god", giftUntil, nextExpiry: giftUntil},
    ]});
    await flush();
    const terms = id("users").children[0].children[1].children;
    assert.match(terms[0].text, /бессрочно/);
    assert.match(terms[1].text, /Подарок до .*3 дн/);
    assert.equal(terms.at(-1).text,"Gift");
    assert.match(terms.at(-1).class, /is-expiring/);
    const badge = index => id("users").children[index].children[1].children.at(-1);
    assert.equal(badge(1).text, "paid");
    assert.equal(badge(1).children[0].datetime, new Date(paidUntil * 1000).toISOString(),
        "the paid badge must not show the earlier expiry of a separate gift");
    assert.doesNotMatch(badge(1).class, /is-expiring/);
    assert.equal(badge(2).children.length, 0, "God mode does not expire with a gift");
    assert.doesNotMatch(badge(2).class, /is-expiring/);
    const row = id("users").children[0];
    assert.equal(row.children[0].children[0].href,"/dashboard/user/42");
    assert.equal(row.children[0].children[1].text, "@alex_demo · ID 42");
    assert.equal(id("users").children[1].children[0].children[0].text, "@demo");
    assert.equal(id("users").children[1].children[0].children[1].text, "ID 43");
    assert.equal(id("users").children[2].children[0].children[0].text, "ID 44");
    const more = row.children[0].children.find(item => item?.class === "access-more");
    assert.equal(more["aria-expanded"],"false");
    assert.match(more["aria-label"],/42/);
    more.onclick();
    assert.equal(more["aria-expanded"],"true");
    assert.equal(row.children.length,11, "the expanded row retains every stat, username and Telegram action");
    more.onclick();
    assert.equal(more["aria-expanded"],"false");
    id("query").value = "";
    id("query").oninput();
    assert.equal(pending[7].params.q, undefined);
})().catch(error => {console.error(error); process.exitCode = 1;});
