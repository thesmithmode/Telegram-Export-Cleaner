(function () {
    "use strict";
    const { fetchJson, fetchPost, onReady } = window.Dashboard;
    const api = "/dashboard/api/stars";
    const root = document.getElementById("stars");
    if (!root) return;
    const labels = root.dataset;
    const get = name => document.getElementById("stars-" + name);
    const number = new Intl.NumberFormat(document.documentElement.lang);
    const expiry = new Intl.DateTimeFormat(document.documentElement.lang, {
        dateStyle: "medium", timeStyle: "short", timeZone: "Europe/Moscow"
    });
    const actionDialog = get("dialog");
    const tabs = ["payments", "history", "plans", "compensations", "orders-tab", "summary-tab"];
    const pages = { rights: 0, usage: 0, orders: 0, payments: 0 };
    const pageData = {};
    let activeTab = "payments";
        let activeAction = null;
    let busy = false;
    let lastSummary = null;

    function text(el, value) { el.textContent = value == null ? "—" : String(value); }
    function date(value) {
        if (value == null) return labels.unlimited || "—";
        if (Number(value) === 0) return labels.ready || "—";
        return expiry.format(new Date(Number(value) * 1000));
    }
    function setBusy(value) {
        busy = value;
        root.setAttribute("aria-busy", String(value));
        get("refresh").disabled = value;
        switches();
        for (const [prefix, key] of [["usage-", "usage"], ["", "orders"], ["payments-", "payments"]]) {
            const data = pageData[key];
            if (!data) continue;
            get(prefix + "prev").disabled = value || data.number <= 0;
            get(prefix + "next").disabled = value || data.number + 1 >= data.totalPages;
        }
        if (value) get("ledger")?.setAttribute("inert", "");
        else get("ledger")?.removeAttribute("inert");
    }
    function notice(message, error = false) {
        get("notice").textContent = message || "";
        get("notice").dataset.error = String(error);
    }
    function query(owner, page) {
        const params = new URLSearchParams({ page: String(page), size: "20" });
        if (owner) params.set("owner", owner);
        return params.toString();
    }
    function validOwner(value) { return /^[1-9][0-9]{0,15}$/.test(value) && Number(value) < 2 ** 52; }

    function summary(s) {
        lastSummary = s;
        const values = { net: s.netStars, gross: s.grossStars, returned: s.refundedStars,
            review: s.paymentsToReview, current: s.activeSubscriptions, purchases: s.subscriptions, refunds: s.refunds,
            today: s.paidToday + s.freeToday, paid: s.paidToday, free: s.freeToday,
            reserve: s.prepaidReserveUsd, credits: s.prepaidCredits };
        for (const [id, value] of Object.entries(values)) text(get(id), number.format(value));
        get("review").hidden = !s.paymentsToReview;
        get("summary").hidden = false;
        switches();
    }

    function switches() {
        const s = lastSummary;
        if (!s) return;
        const toggle = get("toggle");
        const available = s.enabled && s.hasPaidPlans;
        const state = !s.enabled ? "off" : !s.hasPaidPlans ? "noplan" : s.salesPaused ? "paused" : "open";
        text(get("status"), labels[state]);
        get("status").dataset.state = state;
        text(get("missing"), s.missing);
        get("missing").hidden = !s.missing;
        toggle.setAttribute("aria-checked", String(!s.salesPaused));
        toggle.disabled = busy || (s.salesPaused && !available);
        toggle.onclick = () => ask(s.salesPaused ? labels.resume : labels.pause,
            s.salesPaused ? labels.start : labels.stop, api + "/sales", { paused: !s.salesPaused }, "post");

        const plan = pageData.plans?.find(item => item.id === "free");
        if (!plan) return;
        const free = get("free-toggle");
        const status = get("free-status");
        free.setAttribute("aria-checked", String(plan.enabled));
        free.disabled = busy || (!plan.enabled && !s.enabled);
        status.dataset.state = plan.enabled && s.enabled ? "open" : "paused";
        text(status, !s.enabled ? labels.off : (plan.enabled ? labels.enabled : labels.disabled)
            + " · " + labels.quota + " " + number.format(plan.quota));
        free.onclick = () => ask(labels.freetitle + " · " + (plan.enabled ? labels.disabled : labels.enabled),
            labels.freehelp, api + "/plans/free", {
                price: 0, quota: plan.quota, enabled: !plan.enabled, revision: plan.revision
            }, "post");
    }

    function pageControls(prefix, data, key, load) {
        pages[key] = data.number;
        pageData[key] = data;
        const pager = get(prefix + "page");
        text(pager, data.totalPages ? `${number.format(data.number + 1)} / ${number.format(data.totalPages)}` : "0 / 0");
        get(prefix + "prev").disabled = busy || data.number <= 0;
        get(prefix + "next").disabled = busy || data.number + 1 >= data.totalPages;
        if (pager.parentElement) pager.parentElement.hidden = data.totalPages <= 1;
        get(prefix + "prev").onclick = () => load(Math.max(0, data.number - 1));
        get(prefix + "next").onclick = () => load(data.number + 1);
    }

    function cell(row, value) {
        const td = document.createElement("td");
        text(td, value);
        row.append(td);
        return td;
    }
    function ownerCell(row, owner, username) {
        const link = document.createElement("a");
        link.href = "/dashboard/user/" + encodeURIComponent(owner);
        text(link, (username ? "@" + username.replace(/^@+/, "") + " · " : "") + owner);
        cell(row, "").append(link);
    }
    function orderRow(order) {
        const row = document.createElement("tr");
        ownerCell(row, order.owner, order.username);
        cell(row, labels[order.status.toLowerCase()] || order.status);
        cell(row, date(order.expires));
        const remaining = document.createElement("bdi");
        remaining.textContent = `${number.format(order.remaining)} / ${number.format(order.quota)}`;
        const bar = document.createElement("progress");
        bar.max = order.quota;
        bar.value = order.remaining;
        const balance = cell(row, "");
        balance.append(remaining, bar);
        cell(row, `${number.format(order.compensations)} / 5`);
        const action = cell(row, "");
        if (order.status === "ACTIVE" && order.remaining < order.quota && order.compensations < 5
                && /^[0-9a-f]{32}$/.test(order.id)) {
            const button = document.createElement("button");
            button.type = "button";
            button.className = "btn btn--sm";
            button.textContent = labels.credit;
            button.addEventListener("click", () => ask(labels.credit,
                `${labels.owner}: ${order.owner}\n${labels.remaining}: ${order.remaining} → ${order.remaining + 1}`,
                api + "/" + order.id + "/compensate",
                { remaining: order.remaining, version: order.version }, "post"));
            action.append(button);
        } else action.textContent = "—";
        return row;
    }

    function planName(id) {
        return ["free", "gift", "legacy", "premium"].includes(id) ? labels[id] : id;
    }

    function usageRow(item) {
        const row = document.createElement("tr");
        cell(row, expiry.format(new Date(Number(item.created) * 1000)));
        ownerCell(row, item.owner, item.username);
        cell(row, labels[item.kind] || item.kind);
        cell(row, planName(item.planId));
        cell(row, `${item.delta > 0 ? "+" : ""}${number.format(item.delta)}`);
        const details = document.createElement("details");
        const heading = document.createElement("summary");
        text(heading, labels.details);
        details.append(heading);
        for (const key of ["actor", "reason", "bytes", "tokens", "cached", "output"]) {
            if (!item[key]) continue;
            const line = document.createElement("div");
            text(line, labels[key] + " · " + item[key]);
            details.append(line);
        }
        cell(row, "").append(details);
        return row;
    }

    function fillRows(body, rows) {
        const headers = body.closest?.("table").querySelectorAll("th");
        if (headers) for (const row of rows) {
            headers.forEach((header, i) => { row.cells[i].dataset.label = header.textContent; });
        }
        body.replaceChildren(...rows);
    }

    function renderPage(prefix, result, rows, key, load) {
        const body = get(prefix + "body");
        fillRows(body, result.content.map(rows));
        get(prefix + "ledger").hidden = false;
        get(prefix + "empty").hidden = result.content.length !== 0;
        pageControls(prefix, result, key, load);
    }

    async function loadUsage(page = pages.usage) {
        const value = get("history-owner").value.trim();
        if (value && !validOwner(value)) throw new Error("owner");
        const data = await fetchJson(api + "/usage?" + query(value, page));
        if (value !== get("history-owner").value.trim()) return;

        renderPage("usage-", data, usageRow, "usage", loadUsage);
    }
    async function loadPayments(page = pages.payments) {
        const value = get("payment-owner").value.trim();
        if (value && !validOwner(value)) throw new Error("owner");
        const data = await fetchJson(api + "/payment-review?" + query(value, page));
        if (value !== get("payment-owner").value.trim()) return;
        renderPage("payments-", data, item => {
            const row = document.createElement("tr");
            ownerCell(row, item.owner, item.username);
            cell(row, item.charge);
            cell(row, number.format(item.price));
            cell(row, item.created ? date(item.created) : "—");
            cell(row, labels[item.kind]);
            const action = cell(row, item.retryAfter == null ? "" : labels.approved);
            if (item.retryAfter == null) {
                const button = document.createElement("button");
                button.type = "button";
                button.className = "btn btn--sm";
                button.textContent = labels.refund;
                button.addEventListener("click", () => ask(labels.refund,
                    `Telegram ID ${item.owner} · ${item.price} ⭐ · ${item.charge} · ${labels.warning}`,
                    api + "/refund", {owner: item.owner, charge: item.charge, price: item.price}, "post"));
                action.append(button);
            }
            cell(row, item.retryAfter ? date(item.retryAfter) : "—");
            return row;
        }, "payments", loadPayments);
    }

    async function loadOrders(page = pages.orders) {
        const data = await fetchJson(api + "?" + query("", page));
        summary(data.summary);
        const ledger = get("ledger");
        ledger.hidden = false;
        const body = get("body");
        fillRows(body, data.orders.content.map(orderRow));
        get("empty").hidden = data.orders.content.length !== 0;
        pageControls("", data.orders, "orders", loadOrders);
    }

    async function loadPlans() {
        const plans = await fetchJson(api + "/plans");
        pageData.plans = plans;
        const body = get("plans-body");
        fillRows(body, plans.map(planRow));
        get("plans-ledger").hidden = false;
        switches();
    }
    async function safeLoad(action) {
        try { await action(); }
        catch (error) { notice(error.message === "owner" ? labels.owner : labels.error, true); }
    }
    function planRow(plan) {
        const row = document.createElement("tr");
        const isFree = plan.id === "free";
        cell(row, planName(plan.id));
        const price = document.createElement("input");
        price.type = "number"; price.min = plan.price === 0 ? "0" : "1"; price.max = "10000"; price.value = plan.price;
        price.required = true;
        price.disabled = isFree;
        price.setAttribute("aria-label", plan.id + " · " + labels.price);
        cell(row, "").append(price);
        const quota = document.createElement("input");
        quota.required = true; quota.type = "number"; quota.min = "1"; quota.max = "10000"; quota.value = plan.quota;
        quota.setAttribute("aria-label", plan.id + " · " + (isFree ? labels.calls : labels.points));
        cell(row, "").append(quota);
        cell(row, plan.reserveUsd);
        cell(row, plan.revenueUsd);
        const enabled = document.createElement("input");
        enabled.type = "checkbox"; enabled.checked = plan.enabled; enabled.setAttribute("aria-label", labels.enabled);
        if (isFree) cell(row, plan.enabled ? labels.enabled : labels.disabled);
        else cell(row, "").append(enabled);
        const save = document.createElement("button");
        save.type = "button"; save.className = "btn btn--sm"; save.textContent = labels.save;
        save.addEventListener("click", () => {
            if (!quota.reportValidity() || !price.reportValidity()) return;
            if (!isFree && Number(price.value) * 9945 < Number(quota.value) * 8448) {
                notice(labels.invalidplan, true);
                return;
            }
            const units = isFree ? labels.calls : labels.points;
            ask(labels.save, planName(plan.id) + " · " + (enabled.checked ? labels.enabled : labels.disabled)
                + (isFree ? "" : "\nStars · " + plan.price + " → " + price.value)
                + "\n" + units + " · " + plan.quota + " → " + quota.value,
                api + "/plans/" + encodeURIComponent(plan.id), {
                    price: Number(price.value), quota: Number(quota.value), enabled: enabled.checked,
                    revision: plan.revision
                }, "post");
        });
        cell(row, "").append(save);
        return row;
    }

    function ask(title, details, path, body, method) {
        activeAction = { path, body, method, confirmOnly: true };
        text(get("question"), title);
        text(get("detail"), details);
        get("balance-fields").hidden = true;
        get("amount").disabled = true;
        get("action-reason").required = false;
        get("confirm").textContent = title;
        actionDialog.showModal();
    }
    async function post(path, body) {
        const res = await fetchPost(path, body);
        return res.status;
    }
    async function submitAction(event) {
        event.preventDefault();
        if (busy) return;
        setBusy(true);
        const reason = get("action-reason").value.trim();
        let status;
        try {
            if (activeAction?.confirmOnly) status = await post(activeAction.path, activeAction.body);
            else if (activeAction) {
                const item = activeAction;
                status = await post(api + "/balance", {
                    owner: item.owner, source: item.source, planId: item.planId, expires: item.expires,
                    grantId: item.grantId, operation: get("operation").value,
                    amount: Number(get("amount").value), expectedRemaining: item.remaining, reason
                });
            }
            actionDialog.close();
            const success = activeAction?.path === api + "/refund" ? labels.approved : labels.done;
            notice(status === 204 ? success : status === 409 ? labels.conflict : labels.error, status !== 204);
            await reloadActive();
        } catch {
            actionDialog.close();
            notice(labels.unknown, true);
            await reloadActive();
        } finally {
            activeAction = null;
            setBusy(false);
        }
    }

    async function reloadActive() {
        setBusy(true);
        try {
            const requests = [loadOrders(), loadPlans()];
            if (activeTab !== "plans") requests.push(loadTab(activeTab));
            await Promise.all(requests);
        } catch {
            notice(labels.error, true);
        } finally { setBusy(false); }
    }

    function loadTab(name) {
        return { history: loadUsage, plans: loadPlans, payments: loadPayments, compensations: () => Promise.resolve(), "orders-tab": loadOrders, "summary-tab": loadOrders }[name]();
    }

    function activateTab(name) {
        activeTab = name;
        for (const tab of tabs) {
            const selected = tab === name;
            get("tab-" + tab).setAttribute("aria-selected", String(selected));
            get(tab).hidden = !selected;
        }
        return safeLoad(() => loadTab(name));
    }

    function bindHints() {
        for (const button of root.querySelectorAll?.(".stars-hint") || []) {
            const tip = button.nextElementSibling;
            let pinned = false;
            const show = visible => {
                button.setAttribute("aria-expanded", String(visible));
                tip.hidden = !visible;
            };
            const close = () => { pinned = false; show(false); };
            button.addEventListener("mouseenter", () => show(true));
            button.addEventListener("mouseleave", () => show(pinned));
            button.addEventListener("click", event => {
                event.preventDefault();
                pinned = !pinned;
                show(pinned);
            });
            button.addEventListener("blur", close);
            button.addEventListener("keydown", event => {
                if (event.key === "Escape") { event.preventDefault(); close(); }
            });
            document.addEventListener("pointerdown", event => { if (event.target !== button) close(); });
        }
    }

    onReady(() => {
        bindHints();
        for (const [field, search] of [["history-owner", "history"], ["payment-owner", "payments"]]) {
            get(field).addEventListener("keydown", event => {
                if (event.key === "Enter") get("search-" + search).click();
            });
        }
        get("history-owner").addEventListener("input", () => {
            get("usage-ledger").hidden = true;
        });
        get("payment-owner").addEventListener("input", () => { get("payments-ledger").hidden = true; });
        for (const tab of tabs) get("tab-" + tab).addEventListener("click", () => activateTab(tab));
        get("refresh").addEventListener("click", reloadActive);
        get("search-payments").addEventListener("click", () => safeLoad(() => loadPayments(0)));
        get("search-history").addEventListener("click", () => safeLoad(() => loadUsage(0)));
        get("cancel").addEventListener("click", () => actionDialog.close());
        get("action-form").addEventListener("submit", submitAction);
        return reloadActive();
    });

})();
