(function () {
    "use strict";
    const {onReady, fetchJson} = window.Dashboard;

    onReady(() => {
        const panel = document.getElementById("worker-status");
        if (!panel) return;
        const primary = panel.querySelector("[data-primary]");
        const fallback = panel.querySelector("[data-fallback]");
        const maintenance = panel.querySelector("[data-maintenance]");
        const seconds = new Intl.NumberFormat(document.documentElement.lang, {style: "unit", unit: "second"});
        let poll, timeout, request;

        function account(element, state, wait) {
            const name = panel.dataset[state] || panel.dataset.unknown;
            const label = wait > 0 ? name + " · " + seconds.format(wait) : name;
            if (element.textContent !== label) element.textContent = label;
            element.dataset.state = state || "unknown";
        }

        function render(snapshot) {
            const status = snapshot?.available ? snapshot : {};
            account(primary, status.primary, status.primaryWait);
            account(fallback, status.fallback, status.fallbackWait);
            maintenance.hidden = !status.maintenance;
        }

        function stop() {
            clearTimeout(poll);
            clearTimeout(timeout);
            request?.abort();
            request = null;
            render(null);
        }

        async function refresh() {
            if (document.hidden) return stop();
            if (request) return;
            clearTimeout(poll);
            const current = request = new AbortController();
            timeout = setTimeout(() => current.abort(), 5000);
            let snapshot;
            try {
                snapshot = await fetchJson("/dashboard/api/admin/system-health", null, current.signal);
            } catch (_) {
                // A telemetry failure must not hide analytics or keep a stale green indicator.
            }
            if (request !== current) return;
            clearTimeout(timeout);
            request = null;
            render(current.signal.aborted ? null : snapshot);
            poll = setTimeout(refresh, 15000);
        }

        document.addEventListener("visibilitychange", refresh);
        window.addEventListener("pagehide", stop);
        refresh();
    });
}());
