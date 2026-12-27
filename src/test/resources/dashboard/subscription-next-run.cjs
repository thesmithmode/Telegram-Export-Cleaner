const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const examples = require("./subscription-next-run.json");
const script = fs.readFileSync("src/main/resources/static/dashboard/js/pages/subscriptions.js", "utf8");
const node = () => ({children: [], style: {}, addEventListener() {}, appendChild(child) { this.children.push(child); }});
(async () => {
    for (const [desiredTimeMsk, periodHours, lastRunAt, now, expected] of examples) {
        const body = node();
        const rows = [{status: "ACTIVE", desiredTimeMsk, periodHours, lastRunAt, lastSuccessAt: lastRunAt}];
        class Clock extends Date { static now() { return Date.parse(now); } }
        const document = {createElement: node, querySelectorAll: () => [], addEventListener() {}, querySelector() { return null; },
            getElementById: id => id === "subscriptions-body" ? body : null};
        const window = {Dashboard: {onReady: fn => fn(), fetchJson: async () => rows, setCountBadge() {}}};
        vm.runInNewContext(script, {Date: Clock, document, window, setTimeout, clearTimeout});
        await new Promise(resolve => setImmediate(resolve));
        const local = new Date(expected).toLocaleString("ru-RU", {year: "numeric", month: "2-digit",
            day: "2-digit", hour: "2-digit", minute: "2-digit", timeZone: "Europe/Moscow"});
        assert.equal(body.children[0].children[6].textContent, local, `schedule ${desiredTimeMsk}, as of ${now}`);
    }
})().catch(error => { console.error(error); process.exitCode = 1; });

// A resumed schedule retains its anchor but no longer has a running dispatch.
(async () => {
    const run = "2026-12-23T11:00:00Z";
    const now = "2026-12-23T11:10:00Z";
    async function render(fields) {
        const body = node();
        const timers = [];
        class Clock extends Date { static now() { return Date.parse(now); } }
        const document = {createElement: node, querySelectorAll: () => [], addEventListener() {}, querySelector() { return null; },
            getElementById: id => id === "subscriptions-body" ? body : null};
        const rows = [{status: "ACTIVE", desiredTimeMsk: "14:00", periodHours: 24,
            lastRunAt: run, ...fields}];
        const window = {Dashboard: {onReady: fn => fn(), fetchJson: async () => rows, setCountBadge() {}}};
        vm.runInNewContext(script, {Date: Clock, document, window,
            setTimeout: (fn, delay) => { timers.push(delay); return 1; }, clearTimeout() {}});
        await new Promise(resolve => setImmediate(resolve));
        return {label: body.children[0].children[6].textContent, timers};
    }
    const restoreRunAt = "2026-12-24T11:00:00Z";
    const restored = await render({restoreRunAt, dispatchRevoked: true, lastRunAt: "2025-01-01T11:00:00Z"});
    assert.equal(restored.label, new Date(restoreRunAt).toLocaleString("ru-RU", {
        year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", timeZone: "Europe/Moscow"
    }));
    for (const [slot, expected] of [
        ["2026-12-24T06:03:00Z", "2026-12-24T06:05:00Z"],
        ["2026-12-24T20:59:00Z", "2026-12-24T21:00:00Z"],
        ["2026-12-23T11:03:00Z", "2026-12-23T11:10:00Z"],
    ]) {
        const row = await render({restoreRunAt: slot, dispatchRevoked: true});
        assert.equal(row.label, new Date(expected).toLocaleString("ru-RU", {
            year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", timeZone: "Europe/Moscow"
        }), "first eligible scheduler tick for " + slot);
    }
    const completed = await render({lastSuccessAt: run});
    const revoked = await render({dispatchRevoked: true});
    assert.equal(revoked.label, completed.label, "revoked dispatch must retain the schedule anchor");
    assert.deepEqual(revoked.timers, [], "revoked dispatch must not poll");
    const active = await render({dispatchRevoked: false});
    assert.equal(active.label, "Выполняется…", "new dispatch remains in progress");
    assert.deepEqual(active.timers, [30000], "new dispatch still polls");
})().catch(error => { console.error(error); process.exitCode = 1; });
