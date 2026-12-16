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
    vm.runInNewContext(source, { window: { Dashboard: dashboard }, console });
    await tick();
    assert.ok(kpis.some(([key, value]) => key === 'totalExports' && value === '4'));
});
