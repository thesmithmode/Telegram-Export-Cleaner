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
        const document = {createElement: node, addEventListener() {}, querySelector() { return null; },
            getElementById: id => id === "subscriptions-body" ? body : null};
        const window = {Dashboard: {onReady: fn => fn(), fetchJson: async () => rows, setCountBadge() {}}};
        vm.runInNewContext(script, {Date: Clock, document, window, setTimeout, clearTimeout});
        await new Promise(resolve => setImmediate(resolve));
        const local = new Date(expected).toLocaleString("ru-RU", {year: "numeric", month: "2-digit",
            day: "2-digit", hour: "2-digit", minute: "2-digit", timeZone: "Europe/Moscow"});
        assert.equal(body.children[0].children[6].textContent, local, `schedule ${desiredTimeMsk}, as of ${now}`);
    }
})().catch(error => { console.error(error); process.exitCode = 1; });
