const {test} = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const read = name => fs.readFileSync("src/main/resources/"+name,"utf8");
const scripts = name => read("static/dashboard/js/"+name);
const pages = ["overview", "fragments/mass-compensation", "fragments/chart-block", "fragments/mobile-sort",
    "users", "events", "subscriptions"];
const template = name => read("templates/dashboard/"+name+".html").replace(/<!--[\s\S]*?-->/g, "");

test("overview and compensation controls do not bake a locale into the page", () => {
    const untranslated = [];
    for (const name of pages.slice(0,2)) {
        const html = template(name);
        for (const [,tag,attrs,body] of html.matchAll(/<([a-z\d-]+)\b([^>]*)>([^<>]+)<\/\1>/g)) {
            if (/\p{L}/u.test(body) && !attrs.includes("th:text=")) untranslated.push(name+" "+tag+" "+body);
        }
        assert.doesNotMatch(html, /title='[^']+'|\saria-label="[^"]+"/);
    }
    assert.deepEqual(untranslated, []);
});

test("all ten bundles contain the same keys and every dashboard label used by the templates", () => {
    let expected;
    for (const suffix of ["","_ru","_ar","_de","_es","_fa","_id","_pt_BR","_tr","_zh"]) {
        const text = read("messages"+suffix+".properties");
        const labels = new Map([...text.matchAll(/^([a-zA-Z0-9._-]+)=(.*)$/gm)].map(m=>[m[1],m[2]]));
        const keys = [...labels.keys()].sort();
        if(!expected) expected = keys;
        assert.deepEqual(keys, expected, suffix);
        for (const page of pages) {
            for(const [,key] of template(page).matchAll(/#\{([\w.-]+)}/g)) {
                assert.ok(labels.get(key)?.trim(), [suffix, page, key].join(" "));
            }
        }
    }
});

test("Telegram theme follows the active Mini App, and the ordinary browser keeps its defaults", () => {
    function app(initData) {
        const root = {dataset:{}, lang:"ru"};
        const document = {querySelector() {}, documentElement:root, readyState:"loading", addEventListener() {}};
        const callbacks = {};
        const WebApp = {initData, colorScheme:"dark", themeParams:{bg_color:"#17212b"},
            onEvent:(name,fn)=>callbacks[name]=fn};
        const window = {Telegram:{WebApp},addEventListener() {}};
        vm.runInNewContext(scripts("app.js"), {window, document, console});
        return {root, WebApp, callbacks};
    }
    assert.equal(app("").root.dataset.telegramTheme, undefined);
    const {root, WebApp, callbacks} = app("test");
    assert.equal(root.dataset.telegramTheme, "dark");
    WebApp.colorScheme = "light";
    callbacks.themeChanged();
    assert.equal(root.dataset.telegramTheme, "light");
    assert.match(read("static/dashboard/css/app.css"),/var\(--tg-theme-bg-color/);
});

test("trend labels stay compact without altering the complete tooltip dates", () => {
    let config;
    function Chart(_, options) {config=options;}
    const canvas = {dataset:{}, closest:()=>null, getAttribute:()=>"Title",getContext:()=>({canvas})};
    const document = {querySelector() {}, readyState:"loading", addEventListener() {},getElementById:()=>canvas};
    const window = {Chart,addEventListener() {}};
    vm.runInNewContext(scripts("app.js"), {window, document, Chart});
    window.Dashboard.renderTimeseries("chart",[{period:"2026-11-26",value:9}]);
    assert.equal(config.data.labels[0],"2026-11-26");
    assert.equal(config.options.plugins.legend.display,false);
    const tick = config.options.scales.x.ticks.callback;
    for(const [period, expected] of [["2026-11-26","26.11"], ["2026-11","2026-11"], ["14:00","14:00"]]) {
        assert.equal(tick.call({getLabelForValue:()=>period},0),expected);
    }
});
