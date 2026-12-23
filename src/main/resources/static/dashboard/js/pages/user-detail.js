/**
 * user-detail.js — KPI + 2 графика для /dashboard/user/{botUserId}.
 * Данные: /dashboard/api/stats/user/{id} + /timeseries.
 */
(function () {
    "use strict";

    const { fetchJson, chatLabel, formatNumber, formatBytes, readPeriodFromUrl,
            setKpi, renderTimeseries, renderBarChart, onReady } = window.Dashboard || {};
    if (!fetchJson) { return; }

    const root = document.querySelector("[data-bot-user-id]");
    const botUserId = root ? root.dataset.botUserId : null;
    if (!botUserId) { return; }

    // Requests are independent. A failing graph should not hide totals or the other graph.
    function section(key, request, render) {
        const error = document.getElementById("retry-user-" + key);
        const button = error?.querySelector("button");
        let busy = false;
        async function refresh() {
            if (busy) return;
            busy = true;
            if (button) button.disabled = true;
            try {
                render(await request());
                if (error) error.hidden = true;
            } catch (_) {
                if (error) error.hidden = false;
            } finally {
                busy = false;
                if (button) button.disabled = false;
            }
        }
        button?.addEventListener("click", refresh);
        refresh();
    }

    function load() {
        const period = readPeriodFromUrl();
        const params = { period: period.period, from: period.from, to: period.to };
        section("totals", () => fetchJson(`/dashboard/api/stats/user/${botUserId}`), detail => {
            const identity = document.getElementById("user-identity");
            if (identity) {
                const username = detail.username ? "@" + String(detail.username).replace(/^@+/, "") : "";
                identity.textContent = [detail.displayName, username, `ID ${botUserId}`].filter(Boolean).join(" · ");
            }
            setKpi("totalExports", formatNumber(detail.totalExports));
            setKpi("totalMessages", formatNumber(detail.totalMessages));
            setKpi("totalBytes", formatBytes(detail.totalBytes));
        });
        section("timeseries", () => fetchJson("/dashboard/api/stats/timeseries",
            { ...params, metric: "exports", granularity: "auto", userId: botUserId }),
            points => renderTimeseries("chart-timeseries", points));
        section("chats", () => fetchJson("/dashboard/api/stats/chats", { ...params, userId: botUserId, limit: 10 }),
            chats => renderBarChart("chart-top-chats", chats, {
                labelFn: chatLabel, valueFn: c => c.totalBytes,
                label: "bytes", color: "#1e50c8", tickFn: v => formatBytes(v),
            }));
    }

    onReady(load);
})();
