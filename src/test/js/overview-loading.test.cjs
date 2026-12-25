const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const source = fs.readFileSync(path.join(__dirname, '../../main/resources/static/dashboard/js/pages/overview.js'), 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));

test('overview KPIs render while time series are still loading', async () => {
    const kpis = [];
    const pending = new Promise(() => {});
    const dashboard = {
        fetchJson: url => url.endsWith('/overview') ? Promise.resolve({ totalExports: 4 }) : pending,
        readPeriodFromUrl: () => ({}),
        formatNumber: String, formatBytes: String,
        setKpi: (...args) => kpis.push(args),
        setKpiDelta() {}, setKpiMeta() {}, setCountBadge() {}, renderKpiSparkline() {},
        renderStatsBar() {}, renderStatusDoughnut() {}, renderTimeseries() {}, renderBarChart() {},
        onReady: fn => fn(),
    };
    vm.runInNewContext(source, { window: { Dashboard: dashboard }, document:{getElementById:() => null}, console });
    await tick();
    assert.ok(kpis.some(([key, value]) => key === 'totalExports' && value === '4'));
});

test('the plotted metric carries its localized name into the legend and tooltip', () => {
    const app = fs.readFileSync(path.join(__dirname, '../../main/resources/static/dashboard/js/app.js'), 'utf8');
    const series = [];
    class Chart {
        constructor(ctx, options) { series.push(options.data.datasets[0]); }
    }
    const names = new Map([['chart-users', 'Активные пользователи за период'], ['chart-timeseries', 'Exports over time']]);
    const document = {
        readyState: 'loading', addEventListener() {}, querySelector: () => null,
        getElementById(id) {
            const canvas = {dataset: {}, closest: () => null, getAttribute: key => key === 'aria-label' ? names.get(id) : null};
            canvas.getContext = () => ({canvas});
            return canvas;
        },
    };
    const window = {Chart, addEventListener() {}};
    vm.runInNewContext(app, {window, document, Chart, console});
    for (const [id] of names) window.Dashboard.renderTimeseries(id, [{period: '2026-12-01', value: 7}]);
    assert.deepEqual(series.map(s => s.label), [...names.values()]);
    assert.deepEqual(series.map(s => s.data[0]), [7, 7]);
});

test('separate cached topics remain identifiable even with the same handle or missing title', async () => {
    const topChats = [
        {username: 'example', chatId: -1, topicId: 11}, {username: 'example', chatId: -1, topicId: 22},
        {username: 'example', chatId: -1, topicId: 0}, {title: 'Example', chatId: -2, topicId: 6}, {chatId: -3, topicId: 4},
    ];
    const node = () => ({ children: [], appendChild(child) { this.children.push(child); } });
    const tbody = node();
    const document = {
        querySelector: s => s === '#table-cache-top tbody' ? tbody : null, createElement: node,
        getElementById: () => null,
    };
    const dashboard = {
        fetchJson: url => url.endsWith('/cache-metrics') ? Promise.resolve({available: true, topChats}) : new Promise(() => {}),
        readPeriodFromUrl: () => ({}), renderBarChart() {}, formatNumber: String, formatBytes: String,
        onReady: fn => fn(),
    };
    vm.runInNewContext(source, {window: {Dashboard: dashboard}, document, console});
    await tick();
    assert.deepEqual(tbody.children.map(row => row.children[1].textContent),
        ['@example (#11)', '@example (#22)', '@example', 'Example (#6)', '-3 (#4)']);
});

test('a failed trend or totals endpoint is named and retried without losing healthy sections', async () => {
    for (const failing of ['overview', 'exports', 'messages', 'bytes', 'users']) {
        const seen = [], values = new Map(), charts = new Map(), failures = [];
        const names = {overview:'Итоги', exports:'Экспорты', messages:'Сообщения', bytes:'Объём', users:'Пользователи'};
        const detail = {textContent:''};
        const button = {disabled:false, addEventListener(_, cb) {this.click = cb;}};
        const panel = {hidden:true, dataset:names, querySelector:s => s === 'button' ? button : detail};
        const document = {
            getElementById:id => id === 'overview-errors' ? panel : null, querySelector:() => null,
            createElement:() => ({}), body:{prepend(el) {failures.push(el);}},
        };
        let resume;
        const correct = key => key === 'overview' ? {totalExports: 7} : [{period:'d',value:3}];
        const dashboard = {
            fetchJson(url, params) {
                if (url.endsWith('/cache-metrics')) return new Promise(() => {});
                const key = params?.metric || 'overview';
                seen.push(key);
                if (key !== failing) return Promise.resolve(correct(key));
                if (seen.filter(k => k === key).length === 1) return Promise.reject(new Error('synthetic outage'));
                return new Promise(resolve => {resume = () => resolve(correct(key));});
            },
            formatNumber:String, formatBytes:String, readPeriodFromUrl:() => ({}),
            setKpi:(key, v) => values.set(key,v), setKpiDelta() {}, setKpiMeta() {}, setCountBadge() {},
            renderKpiSparkline:(key, rows) => charts.set(key,rows), renderTimeseries() {}, renderBarChart() {},
            renderStatusDoughnut() {}, renderStatsBar() {}, onReady:fn => fn(),
        };
        vm.runInNewContext(source, {window:{Dashboard:dashboard}, document, console:{error() {}}});
        await tick();
        assert.equal(panel.hidden, false, failing + ' is visibly unavailable');
        assert.equal(detail.textContent, names[failing]);
        if (failing !== 'overview') assert.equal(values.get('totalExports'),'7');
        if (failing !== 'users') assert.equal(charts.get('users')[0].value,3);
        button.click(); button.click();
        assert.equal(seen.length, 6, 'only the failed endpoint was retried, once');
        assert.equal(seen[5], failing);
        assert.equal(button.disabled, true);
        resume(); await tick();
        assert.equal(panel.hidden, true);
        assert.equal(values.get('totalExports'),'7');
        assert.equal(charts.size,4);
        assert.deepEqual(failures,[]);
    }
});

test('cache errors and zero usage stay distinct, and a retry never duplicates a request', async () => {
    const button = {addEventListener(_, fn) { this.click = fn; }};
    const box = {hidden:true}, status = {};
    const labels = {error:"Unavailable", missing:"No snapshot"};
    const make = () => ({style:{}});
    const fields = {strong:{textContent:"Archive"}};
    const row = {dataset:{bucket:"cold"}, querySelector:key=>fields[key] ??= make()};
    const track = make(), heat = {querySelectorAll:()=>[row], querySelector:()=>track};
    const nodes = {"cache-refresh":button, "cache-data":box, "cache-panel":{dataset:labels}, "cache-heat":heat};
    const document = {getElementById:id=>nodes[id], documentElement:{lang:"en"},
        querySelector:key=>key === "[data-cache-status]" ? status : null};
    let requests = 0, reply;
    const dashboard = {
        fetchJson(url) {
            if(!url.endsWith("/cache-metrics")) return new Promise(()=>{});
            requests++;
            if(requests === 1) return Promise.reject(Error("raw server message"));
            return new Promise(resolve=>{reply=resolve;});
        },
        onReady:fn=>fn(), readPeriodFromUrl:()=>({}), formatBytes:String,formatNumber:String,renderBarChart(){},
    };
    vm.runInNewContext(source,{window:{Dashboard:dashboard},document});
    await tick();
    assert.equal(status.textContent,"Unavailable");
    assert.equal(box.hidden,true);
    button.click(); button.click();
    assert.equal(requests,2);
    reply({available:false});
    await tick();
    assert.equal(status.textContent,"No snapshot");
    assert.equal(box.hidden,true);
    button.click();
    reply({available:true,usedBytes:0,heatmap:[{bucket:"cold",sizeBytes:0,chatCount:0}]});
    await tick();
    assert.equal(status.hidden,true);
    assert.equal(box.hidden,false);
    assert.equal(track.style.width,"0%");
    assert.equal(fields["[data-pct]"].textContent,"0%");
    assert.equal(fields["[data-count]"].textContent,"0");
    button.click();
    reply({available:false});
    await tick();
    assert.equal(box.hidden,true);
    assert.equal(button.disabled,false);
});
