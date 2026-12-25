/**
 * overview.js — наполняет KPI (значение + delta + sparkline + meta),
 * таблицу кэша и графики на /dashboard/overview.
 */
(function () {
    "use strict";

    const { fetchJson, chatLabel, formatNumber, formatBytes, readPeriodFromUrl,
            setKpi, setKpiDelta, setKpiMeta, setCountBadge,
            renderKpiSparkline, renderStatsBar, renderStatusDoughnut,
            renderTimeseries, renderBarChart, initSortableTable, onReady } = window.Dashboard || {};
    if (!fetchJson) { return; }

    const METRICS = ["exports", "messages", "bytes", "users"];
    const locale = document.documentElement?.lang || "en";
    const percent = new Intl.NumberFormat(locale, {style: "percent", maximumFractionDigits: 1});
    const percentage = value => percent.format(value / 100);

    function initViews() {
        const group = document.getElementById("overview-switch");
        if (!group) return;
        const buttons = group.querySelectorAll("button");
        const cacheCharts = document.getElementById("cache-charts");
        function resize(panel) {
            for (const canvas of panel.querySelectorAll("canvas")) {
                if (canvas.offsetWidth) window.Chart?.getChart?.(canvas)?.resize();
            }
        }
        function select(id) {
            for (const button of buttons) {
                const panel = document.getElementById(button.getAttribute("aria-controls"));
                panel.hidden = panel.id !== id;
                button.setAttribute("aria-pressed", String(!panel.hidden));
                if (!panel.hidden) resize(panel);
            }
        }
        for (const button of buttons) {
            button.addEventListener("click", () => {
                const id = button.getAttribute("aria-controls");
                select(id);
                window.history.replaceState(window.history.state, "", "#" + id);
            });
        }
        const fromUrl = () => select(window.location.hash === "#cache-panel" ? "cache-panel" : "analytics");
        window.addEventListener("hashchange", fromUrl);
        cacheCharts.addEventListener("toggle", () => { if (cacheCharts.open) resize(cacheCharts); });
        fromUrl();
    }

    function load() {
        const period = readPeriodFromUrl();
        const params = { period: period.period, from: period.from, to: period.to };
        const errors = document.getElementById("overview-errors");
        const labels = document.getElementById("analytics")?.dataset || {};
        const names = errors?.querySelector("[data-failed-sections]");
        const retry = errors?.querySelector("button");
        const failed = new Map(), busy = new Set();
        function syncError() {
            if (!errors) return;
            errors.hidden = failed.size === 0;
            if (names) names.textContent = Array.from(failed.keys(), key => errors.dataset[key]).join(", ");
            if (retry) retry.disabled = Array.from(failed.keys()).every(key => busy.has(key));
        }
        async function section(key, work) {
            if (busy.has(key)) return;
            busy.add(key);
            syncError();
            try {
                await work();
                failed.delete(key);
            } catch (_) {
                failed.set(key, work);
            } finally {
                busy.delete(key);
                syncError();
            }
        }
        retry?.addEventListener("click", () => failed.forEach((work, key) => section(key, work)));

        METRICS.forEach(metric => section(metric, async () => {
            const points = await fetchJson("/dashboard/api/stats/timeseries",
                { ...params, metric, granularity: "auto" });
            renderKpiSparkline(metric, points);
            if (metric === "exports") {
                const peak = points.length
                    ? Math.max(...points.map(p => Number(p.value) || 0)) : null;
                setKpiMeta("exports", peak !== null ? [{ value: formatNumber(peak), label: labels.peak }] : null);
                renderTimeseries("chart-timeseries", points);
                renderStatsBar("stats-chart-timeseries", points);
            } else if (metric === "users") {
                renderTimeseries("chart-users", points);
            }
        }));
        section("overview", async () => {
            const overview = await fetchJson("/dashboard/api/stats/overview", params);
            setKpi("totalExports", formatNumber(overview.totalExports));
            setKpi("totalMessages", formatNumber(overview.totalMessages));
            setKpi("totalBytes", formatBytes(overview.totalBytes));
            setKpi("totalUsers", formatNumber(overview.totalUsers));

            setKpiDelta("exports", overview.deltaExports, { kind: "percent" });
            setKpiDelta("messages", overview.deltaMessages, { kind: "percent" });
            setKpiDelta("bytes", overview.deltaBytes, { kind: "percent" });
            setKpiDelta("users", overview.deltaUsers, { kind: "percent" });

            const exportsCount = overview.totalExports || 1;
            setKpiMeta("messages", [
                { value: formatNumber(Math.round((overview.totalMessages || 0) / exportsCount)), label: labels.perExport },
            ]);
            setKpiMeta("bytes", [
                { value: formatBytes(Math.round((overview.totalBytes || 0) / exportsCount)), label: labels.perExport },
            ]);

            renderStatusDoughnut("chart-status", overview.statusBreakdown || {});

            renderBarChart("chart-top-users", overview.topUsers || [], {
                labelFn: r => r.username || `id ${r.botUserId}`,
                valueFn: r => r.totalExports,
                label: labels.exports, color: "#2563eb",
            });
            setCountBadge("top-users", (overview.topUsers || []).length);

            const totalBytes = Number(overview.totalBytes) || 0;
            renderBarChart("chart-top-chats", overview.topChats || [], {
                labelFn: chatLabel,
                valueFn: r => totalBytes > 0 ? (Number(r.totalBytes) || 0) / totalBytes * 100 : 0,
                label: labels.share, color: "#1e50c8", tickFn: percentage,
            });
            setCountBadge("top-chats", (overview.topChats || []).length);
        });
    }

    function renderBuckets(data, labels) {
        const heat = document.getElementById("cache-heat");
        if (!heat) return;
        const byName = new Map((data.heatmap || []).map(bucket => [bucket.bucket, bucket]));
        const used = Number(data.usedBytes);
        const rows = [];
        for (const item of heat.querySelectorAll("[data-bucket]")) {
            const key = item.dataset.bucket;
            const bucket = byName.get(key);
            const bytes = Number(bucket?.sizeBytes) || 0;
            const value = used > 0 ? bytes / used * 100 : 0;
            item.querySelector("[data-size]").textContent = formatBytes(bytes);
            item.querySelector("[data-count]").textContent = formatNumber(bucket?.chatCount || 0);
            item.querySelector("[data-pct]").textContent = percentage(value);
            heat.querySelector(`[data-segment="${key}"]`).style.width = value + "%";
            rows.push({label: item.querySelector("strong").textContent, value});
        }
        heat.hidden = !byName.size;
        renderBarChart("chart-cache-heatmap", heat.hidden ? [] : rows, {
            labelFn: r => r.label, valueFn: r => r.value,
            label: labels.share, color: "#b7791f", tickFn: percentage,
        });
    }

    function renderCachePanel(data, failed = false) {
        const labels = document.getElementById("cache-panel")?.dataset || {};
        const statusEl = document.querySelector("[data-cache-status]");
        const panel = document.getElementById("cache-data");
        if (panel) panel.hidden = !data?.available;
        if (statusEl) {
            statusEl.hidden = !!data?.available;
            statusEl.textContent = failed ? labels.error : labels.missing;
        }
        if (!data?.available) return;

        const pctRaw = Number(data.pct) || 0;
        const pct = Math.max(0, Math.min(100, pctRaw));

        const setElementText = (selector, text) => {
            const el = document.querySelector(selector);
            if (el) el.textContent = text;
        };

        setElementText("[data-cache-kpi='usage']", percentage(pctRaw));
        setElementText("[data-cache-kpi-meta='usage']",
            formatBytes(data.usedBytes) + " / " + formatBytes(data.limitBytes));
        setElementText("[data-cache-kpi='chats']", formatNumber(data.totalChats));
        setElementText("[data-cache-kpi='messages']", formatNumber(data.totalMessages));

        const bar = document.querySelector("[data-cache-bar]");
        if (bar) {
            bar.style.width = pct.toFixed(1) + "%";
            bar.dataset.level = pct >= 90 ? "danger" : pct >= 70 ? "warn" : "ok";
        }

        const progress = document.querySelector("[data-cache-progress]");
        if (progress) progress.setAttribute("aria-valuenow", String(Math.round(pct)));

        const genEl = document.querySelector("[data-cache-kpi='generated']");
        if (genEl) {
            const updated = data.generatedAt && new Date(data.generatedAt * 1000);
            genEl.dateTime = updated ? updated.toISOString() : "";
            genEl.textContent = updated ? updated.toLocaleString(locale, {
                timeZone: "Europe/Moscow", day:"2-digit", month:"2-digit", hour:"2-digit", minute:"2-digit",
                timeZoneName:"short", hour12:false,
            }) : "—";
        }

        renderBuckets(data, labels);

        const segEntries = Object.entries(data.chatTypeSegmentation || {})
            .map(([type, seg]) => ({
                type,
                sizeBytes: Number(seg && seg.sizeBytes) || 0,
                chatCount: Number(seg && seg.chatCount) || 0,
            }))
            .sort((a, b) => b.sizeBytes - a.sizeBytes);
        renderBarChart("chart-cache-types", segEntries, {
            labelFn: r => r.type + " · " + r.chatCount,
            valueFn: r => r.sizeBytes,
            label: labels.bytes, color: "#2b8a3e", tickFn: v => formatBytes(v),
        });

        const tbody = document.querySelector("#table-cache-top tbody");
        if (tbody) {
            const topChats = data.topChats || [];
            fillCacheTopTable(tbody, topChats);
            if (initSortableTable) {
                initSortableTable(document.getElementById("table-cache-top"), {
                    rows: topChats,
                    rerender: (sorted) => fillCacheTopTable(tbody, sorted),
                    getValue: cacheTopSortValue,
                });
            }
        }
    }

    function cacheTopTitle(c) {
        const name = c.username ? "@" + c.username : c.title || String(c.chatId);
        return c.topicId ? name + " (#" + c.topicId + ")" : name;
    }

    function cacheTopSortValue(c, key) {
        if (key === "chat") { return cacheTopTitle(c); }
        return c[key];
    }

    function fillCacheTopTable(tbody, rows) {
        while (tbody.firstChild) { tbody.removeChild(tbody.firstChild); }
        rows.forEach((c, i) => {
            const tr = document.createElement("tr");
            // МСК-время для админ-панели. Intl сам учитывает DST и переходы часовых
            // поясов — без хардкода смещения. Локаль sv-SE даёт ISO-подобный
            // формат "YYYY-MM-DD HH:MM" без переводов.
            const lastAccess = c.lastAccessed
                ? new Intl.DateTimeFormat("sv-SE", {
                      timeZone: "Europe/Moscow",
                      year: "numeric", month: "2-digit", day: "2-digit",
                      hour: "2-digit", minute: "2-digit",
                      hour12: false,
                  }).format(new Date(c.lastAccessed * 1000)).replace(",", "")
                : "—";
            const cells = [
                String(i + 1),
                cacheTopTitle(c),
                c.chatType || "—",
                formatNumber(c.msgCount),
                formatBytes(c.sizeBytes),
                percentage(Number(c.pct) || 0),
                lastAccess,
            ];
            cells.forEach(v => {
                const td = document.createElement("td");
                td.textContent = v;
                tr.appendChild(td);
            });
            tbody.appendChild(tr);
        });
    }

    async function loadCachePanel() {
        const button = document.getElementById("cache-refresh");
        if (button?.disabled) return;
        if (button) button.disabled = true;
        try {
            const data = await fetchJson("/dashboard/api/admin/cache-metrics");
            renderCachePanel(data);
        } catch (_) {
            renderCachePanel(null, true);
        } finally {
            if (button) button.disabled = false;
        }
    }

    onReady(() => {
        initViews();
        document.getElementById("cache-refresh")?.addEventListener("click", loadCachePanel);
        load();
        loadCachePanel();
    });
})();
