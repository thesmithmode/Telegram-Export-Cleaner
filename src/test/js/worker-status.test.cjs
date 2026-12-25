const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const tick = () => new Promise(resolve => setImmediate(resolve));

function open(fetchJson) {
    const events = {}, timers = new Map();
    const primary = {dataset:{}}, fallback = {dataset:{}}, maintenance = {hidden:true};
    const panel = {
        dataset:{unknown:"Unknown", active:"Active", waiting:"Wait", disabled:"Off", ready:"Ready", invalid:"Invalid"},
        querySelector: name => ({"[data-primary]":primary, "[data-fallback]":fallback, "[data-maintenance]":maintenance})[name],
    };
    const listen = (name, fn) => events[name] = fn;
    const document = {getElementById: id => id === "worker-status" ? panel : null,
        documentElement:{lang:"en"}, addEventListener:listen, hidden:false};
    const window = {Dashboard:{onReady: fn => fn(), fetchJson}, addEventListener:listen};
    const setTimeout = (fn, ms) => timers.set(ms, fn) && ms;
    const clearTimeout = ms => timers.delete(ms);
    vm.runInNewContext(fs.readFileSync("src/main/resources/static/dashboard/js/pages/worker-status.js","utf8"),
        {document, window, setTimeout, clearTimeout, AbortController});
    return {document, primary, fallback, maintenance, events, timers};
}

test("status reflects the selected Telegram account and clears stale data on errors", async () => {
    const snapshots = [
        {available:true, primary:"active", fallback:"ready"},
        {available:true, primary:"waiting", primaryWait:8, fallback:"active"},
        {available:true, primary:"invalid", fallback:"disabled", maintenance:true},
        {available:false}, {available:true, primary:"active", fallback:"ready"},
    ];
    const page = open(async url => {
        assert.equal(url,"/dashboard/api/admin/system-health");
        if (!snapshots.length) throw Error("offline");
        return snapshots.shift();
    });
    await tick();
    assert.equal(page.primary.textContent,"Active");
    assert.equal(page.fallback.textContent,"Ready");
    const next = async () => { page.timers.get(15000)(); await tick(); };
    await next();
    assert.match(page.primary.textContent,/Wait.*8/);
    assert.equal(page.fallback.dataset.state,"active");
    await next();
    assert.equal(page.maintenance.hidden,false);
    assert.equal(page.primary.textContent,"Invalid");
    assert.equal(page.fallback.textContent,"Off");
    await next();
    assert.equal(page.maintenance.hidden,true);
    assert.equal(page.primary.dataset.state,"unknown");
    await next();
    assert.equal(page.primary.textContent,"Active");
    await next();
    assert.equal(page.primary.textContent,"Unknown");
    assert.equal(page.fallback.dataset.state,"unknown");
});

test("backgrounded pages stop polling, discard delayed replies and refresh on return", async () => {
    const pending = [];
    const page = open((_, __, signal) => new Promise(resolve => pending.push({resolve,signal})));
    assert.equal(pending.length,1);
    page.events.visibilitychange();
    assert.equal(pending.length,1);
    page.document.hidden = true;
    page.events.visibilitychange();
    assert.ok(pending[0].signal.aborted);
    assert.equal(page.timers.size,0);
    page.document.hidden = false;
    page.events.visibilitychange();
    assert.equal(pending.length,2);
    pending[1].resolve({available:true, primary:"invalid",fallback:"disabled"});
    await tick();
    pending[0].resolve({available:true, primary:"active",fallback:"active"});
    await tick();
    assert.equal(page.primary.textContent,"Invalid");
    page.timers.get(15000)();
    page.timers.get(5000)();
    assert.ok(pending[2].signal.aborted);
    pending[2].resolve({available:true, primary:"active",fallback:"ready"});
    await tick();
    assert.equal(page.primary.textContent,"Unknown");
    page.events.pagehide();
    assert.equal(page.timers.size,0);
});
