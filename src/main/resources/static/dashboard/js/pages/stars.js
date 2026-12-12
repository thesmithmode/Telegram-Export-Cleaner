(function () {
    "use strict";
    const { fetchJson, fetchPost, onReady } = window.Dashboard;
    const api = "/dashboard/api/stars";
    const root = document.getElementById("stars");
    const labels = root.dataset;
    const get = name => document.getElementById("stars-" + name);
    const number = new Intl.NumberFormat(document.documentElement.lang);
    const expiry = new Intl.DateTimeFormat(document.documentElement.lang, {
        dateStyle: "medium", timeStyle: "short", timeZone: "Europe/Moscow"
    });
    const dialog = get("dialog");
    let page = 0;
    let busy = false;
    let pending = null;

    function summary(s) {
        const metrics = {
            net: s.netStars, gross: s.grossStars, returned: s.refundedStars, current: s.activeSubscriptions,
            purchases: s.subscriptions, refunds: s.refunds, today: s.paidToday + s.freeToday,
            paid: s.paidToday, free: s.freeToday
        };
        for (const [id, value] of Object.entries(metrics)) get(id).textContent = number.format(value);
        const state = !s.enabled ? "off" : s.salesPaused ? "paused" : "open";
        get("status").textContent = labels[state];
        get("status").dataset.state = state;
        const toggle = get("toggle");
        toggle.hidden = !s.enabled;
        toggle.disabled = !s.enabled;
        toggle.textContent = s.salesPaused ? labels.resume : labels.pause;
        toggle.onclick = null;
        if (s.enabled) {
            toggle.onclick = () => ask(toggle.textContent, s.salesPaused ? labels.start : labels.stop,
                api + "/sales", {paused: !s.salesPaused});
        }
    }

    function orderRow(order) {
        const row = document.createElement("tr");
        function cell(key) {
            const td = document.createElement("td");
            td.dataset.label = get(key).textContent;
            row.append(td);
            return td;
        }
        const user = document.createElement("a");
        user.href = "/dashboard/user/" + encodeURIComponent(order.owner);
        user.dir = "ltr";
        user.textContent = String(order.owner);
        cell("user").append(user);
        const status = document.createElement("span");
        status.className = "stars-badge";
        status.dataset.state = order.status;
        status.textContent = labels[order.status.toLowerCase()] || "—";
        cell("state").append(status);
        const until = expiry.format(new Date(order.expires * 1000));
        cell("until").textContent = until;
        const remaining = document.createElement("bdi");
        remaining.textContent = number.format(order.remaining) + " / " + number.format(order.quota);
        const bar = document.createElement("progress");
        bar.max = order.quota;
        bar.value = order.remaining;
        bar.setAttribute("aria-label", get("remaining").textContent);
        cell("remaining").append(remaining, bar);
        cell("grants").textContent = number.format(order.compensations) + " / 5";
        const action = cell("actions");
        if (order.status === "ACTIVE" && order.remaining < order.quota && order.compensations < 5
                && /^[0-9a-f]{32}$/.test(order.id)) {
            const button = document.createElement("button");
            button.type = "button";
            button.className = "btn btn--sm";
            button.textContent = labels.credit;
            button.setAttribute("aria-label", labels.credit + " · Telegram ID " + order.owner);
            button.addEventListener("click", () => {
                const details = [labels.grant, "Telegram ID " + order.owner + " · " + until,
                    get("remaining").textContent + "  " + number.format(order.remaining) + " → "
                    + number.format(order.remaining + 1)].join("\n");
                ask(labels.credit, details, api + "/" + order.id + "/compensate",
                    {remaining: order.remaining, version: order.version});
            });
            action.append(button);
        } else {
            action.className = "stars-no-action";
            action.textContent = "—";
        }
        return row;
    }

    function orders(data) {
        page = data.number;
        get("body").replaceChildren(...data.content.map(orderRow));
        get("table").hidden = !data.content.length;
        get("empty").hidden = data.content.length !== 0;
        get("count").textContent = number.format(data.totalElements);
        get("pager").hidden = data.totalPages <= 1 && page === 0;
        get("prev").disabled = page === 0;
        get("next").disabled = page + 1 >= data.totalPages;
        get("page").textContent = number.format(page + 1) + " / " + number.format(data.totalPages);
    }

    function notice(message, error = false) {
        get("notice").textContent = message;
        get("notice").dataset.error = String(error);
    }

    // Hide stale controls on errors. A failed refresh never retries a write.
    function setBusy(value) {
        busy = value;
        root.setAttribute("aria-busy", String(value));
        get("refresh").disabled = value;
        if (value) {
            get("toggle").disabled = true;
            get("ledger").inert = true;
            if (get("summary").hidden) notice("");
            else notice(labels.loading);
        }
    }

    async function load(index, message = "", warning = false) {
        if (busy || pending) return;
        setBusy(true);
        try {
            const data = await fetchJson(api, {page: index, size: 20});
            summary(data.summary);
            orders(data.orders);
            get("ledger").hidden = false;
            get("ledger").inert = false;
            get("summary").hidden = false;
            notice(message, warning);
        } catch {
            get("toggle").disabled = true;
            get("summary").hidden = true;
            get("ledger").hidden = true;
            get("status").textContent = "—";
            get("status").dataset.state = "off";
            notice([message, labels.error].filter(Boolean).join(" "), true);
        } finally {
            setBusy(false);
        }
    }

    function ask(title, details, path, body) {
        if (busy || pending) return;
        get("question").textContent = title;
        get("detail").textContent = details;
        get("confirm").textContent = title;
        pending = {path, body};
        dialog.showModal();
        get("cancel").focus();
    }

    async function confirmAction() {
        if (!pending || busy) return;
        const {path, body} = pending;
        pending = null;
        dialog.close();
        setBusy(true);
        let message = labels.unknown;
        try {
            const result = await fetchPost(path, body);
            if (result.status === 204) message = labels.done;
            if (result.status === 409) message = labels.conflict;
        } catch {
            // The server might already have committed the change.
        }
        setBusy(false);
        await load(page, message, message !== labels.done);
    }

    onReady(() => {
        get("refresh").addEventListener("click", () => load(page));
        get("prev").addEventListener("click", () => load(page - 1));
        get("next").addEventListener("click", () => load(page + 1));
        get("cancel").addEventListener("click", () => dialog.close());
        dialog.addEventListener("close", () => { pending = null; });
        get("confirm").addEventListener("click", confirmAction);
        return load(0);
    });
})();
