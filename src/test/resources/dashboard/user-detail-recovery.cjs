const assert = require("node:assert/strict");
const vm = require("node:vm");
const fs = require("node:fs");
const source = fs.readFileSync("src/main/resources/static/dashboard/js/pages/user-detail.js", "utf8");
const tick = () => new Promise(resolve => setImmediate(resolve));
const ok = {
    totals: {displayName: "Fixture", username: "@example", totalExports: 7, totalMessages: 25, totalBytes: 99},
    timeseries: [{period: "2026-03-01", value: 7}],
    chats: [{chatTitle: "Fixture", totalBytes: 99}],
};
async function scenario(failing) {
    const pending = new Map();
    const seen = [];
    const kpis = new Map();
    const graphs = new Map();
    const identity = {textContent: "42"};
    const sections = Object.fromEntries(Object.keys(ok).map(key => {
        const button = {disabled: false, addEventListener(name, fn) { this[name] = fn; }};
        return [key, {hidden: true, button, querySelector() { return button; }}];
    }));
    const window = {Dashboard: {
        fetchJson(path, params) {
            const key = path.endsWith("/chats") ? "chats" : path.endsWith("/timeseries") ? "timeseries" : "totals";
            if (key !== "totals") assert.equal(params.period, "week");
            seen.push(key);
            return new Promise((resolve, reject) => pending.set(key, {resolve, reject}));
        },
        readPeriodFromUrl: () => ({period: "week"}), formatNumber: String, formatBytes: String, chatLabel: String,
        setKpi: (id, value) => kpis.set(id, value), renderTimeseries: (id, rows) => graphs.set("timeseries", rows),
        renderBarChart: (id, rows) => graphs.set("chats", rows), onReady: fn => fn(),
    }};
    const document = {querySelector: () => ({dataset: {botUserId: "42"}}),
        getElementById: id => id === "user-identity" ? identity : sections[id.replace("retry-user-", "")]};
    vm.runInNewContext(source, {window, document, console: {error() {}}});
    assert.deepEqual(seen.sort(), Object.keys(ok).sort());
    for (const key of Object.keys(ok)) if (key !== failing) pending.get(key).resolve(ok[key]);
    await tick();
    // A slow chart must not block already available totals/other charts.
    for (const key of Object.keys(ok)) if (key !== failing) {
        if (key === "totals") assert.equal(kpis.get("totalExports"), "7", "totals render independently");
        else assert.equal(graphs.get(key), ok[key], key + " renders independently");
    }
    pending.get(failing).reject(new Error("synthetic HTTP 503"));
    await tick();
    assert.equal(sections[failing].hidden, false, "failure visible at the affected section");
    for (const key of Object.keys(ok)) if (key !== failing) assert.equal(sections[key].hidden, true);
    sections[failing].button.click(); sections[failing].button.click();
    assert.equal(seen.length, 4, "exactly one retry and only for the failed endpoint");
    assert.equal(seen[3], failing);
    assert.equal(sections[failing].button.disabled, true);
    pending.get(failing).resolve(ok[failing]); await tick();
    assert.equal(sections[failing].hidden, true);
    assert.equal(identity.textContent, "Fixture · @example · ID 42");
    assert.equal(kpis.get("totalMessages"), "25");
    assert.equal(graphs.get("timeseries"), ok.timeseries); assert.equal(graphs.get("chats"), ok.chats);
}
(async () => { for (const key of Object.keys(ok)) await scenario(key); })().catch(e => {console.error(e); process.exitCode=1;});
