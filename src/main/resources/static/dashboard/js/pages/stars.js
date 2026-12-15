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
    const giftDialog = get("gift-dialog");
    const tabs = ["rights", "history", "plans", "payments"];
    const pages = { rights: 0, usage: 0, orders: 0, payments: 0 };
    const pageData = {};
    let activeAction = null;
    let busy = false;
    let lastSummary = null;

    function text(el, value) { el.textContent = value == null ? "—" : String(value); }
    function date(value) {
        if (!value) return labels.unlimited || "—";
        if (Number(value) === 0) return labels.ready || "—";
        return expiry.format(new Date(Number(value) * 1000));
    }
    function setBusy(value) {
        busy = value;
        root.setAttribute("aria-busy", String(value));
        get("refresh").disabled = value;
        updatePremiumButton();
        if (lastSummary) get("toggle").disabled = value || !lastSummary.enabled;
        for (const [prefix, key] of [["rights-", "rights"], ["usage-", "usage"], ["", "orders"], ["payments-", "payments"]]) {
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
    function validOwner(value) { return /^[1-9][0-9]{0,18}$/.test(value); }

    function summary(s) {
        lastSummary = s;
        const values = { net: s.netStars, gross: s.grossStars, returned: s.refundedStars,
            review: s.paymentsToReview, current: s.activeSubscriptions, purchases: s.subscriptions, refunds: s.refunds,
            today: s.paidToday + s.freeToday, paid: s.paidToday, free: s.freeToday,
            reserve: s.prepaidReserveUsd, credits: s.prepaidCredits };
        for (const [id, value] of Object.entries(values)) text(get(id), number.format(value));
        const state = !s.enabled ? "off" : s.salesPaused ? "paused" : "open";
        text(get("status"), labels[state]);
        get("status").dataset.state = state;
        const toggle = get("toggle");
        toggle.hidden = !s.enabled;
        toggle.disabled = !s.enabled || busy;
        toggle.textContent = s.salesPaused ? labels.resume : labels.pause;
        toggle.onclick = () => ask(toggle.textContent, s.salesPaused ? labels.start : labels.stop,
            api + "/sales", { paused: !s.salesPaused }, "post");
        get("summary").hidden = false;
    }

    function pageControls(prefix, data, key, load) {
        pages[key] = data.number;
        pageData[key] = data;
        const pager = get(prefix + "page");
        text(pager, data.totalPages ? `${number.format(data.number + 1)} / ${number.format(data.totalPages)}` : "0 / 0");
        get(prefix + "prev").disabled = busy || data.number <= 0;
        get(prefix + "next").disabled = busy || data.number + 1 >= data.totalPages;
        get(prefix + "prev").onclick = () => load(Math.max(0, data.number - 1));
        get(prefix + "next").onclick = () => load(data.number + 1);
    }

    function cell(row, value) {
        const td = document.createElement("td");
        text(td, value);
        row.append(td);
        return td;
    }
    function premium(owner, enabled) {
        if (!validOwner(owner) || Number(owner) >= 2 ** 52) {
            notice(labels.owner, true);
            get("owner-filter").focus();
            return;
        }
        ask(enabled ? labels.give : labels.revoke, 'Telegram ID ' + owner + ' · ' + labels.benefit,
            api + "/premium", { owner: Number(owner), enabled }, "post");
    }

    function hasPremium(owner) {
        return pageData.rights?.content.some(item => item.source === "premium" && item.owner === Number(owner));
    }

    function updatePremiumButton() {
        get("premium").disabled = busy || Boolean(hasPremium(get("owner-filter").value.trim()));
    }

    function rightRow(item) {
        const row = document.createElement("tr");
        const lifetime = item.source === "premium";
        cell(row, item.owner);
        cell(row, labels[item.source] || item.source);
        cell(row, lifetime ? "—" : item.planId);
        cell(row, lifetime ? labels.unlimited : date(item.expires));
        cell(row, lifetime ? "—" : number.format(item.remaining) + " / " + number.format(item.quota));
        const actions = cell(row, "");
        function action(title, onClick) {
            const button = document.createElement("button");
            button.type = "button";
            button.className = "btn btn--sm";
            button.textContent = title;
            button.addEventListener("click", onClick);
            actions.append(button);
        }
        if (!lifetime) action(labels.edit, () => openBalance(item));
        if (lifetime) action(labels.revoke, () => premium(item.owner, false));
        else if (!hasPremium(item.owner)) action(labels.give, () => premium(item.owner, true));
        return row;
    }

    function orderRow(order) {
        const row = document.createElement("tr");
        cell(row, order.owner);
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

    function usageRow(item) {
        const row = document.createElement("tr");
        cell(row, expiry.format(new Date(Number(item.created) * 1000)));
        cell(row, item.owner);
        cell(row, labels[item.kind] || item.kind);
        cell(row, item.planId);
        cell(row, `${item.delta > 0 ? "+" : ""}${number.format(item.delta)}`);
        cell(row, number.format(item.bytes));
        cell(row, number.format(item.tokens));
        cell(row, number.format(item.cached));
        cell(row, number.format(item.output));
        cell(row, item.actor);
        cell(row, item.reason);
        return row;
    }

    function renderPage(prefix, result, rows, key, load) {
        const body = get(prefix + "body");
        body.replaceChildren(...result.content.map(rows));
        get(prefix + "ledger").hidden = false;
        get(prefix + "empty").hidden = result.content.length !== 0;
        pageControls(prefix, result, key, load);
    }

    async function loadRights(page = pages.rights) {
        const value = get("owner-filter").value.trim();
        if (value && !validOwner(value)) throw new Error("owner");
        const data = await fetchJson(api + "/rights?" + query(value, page));
        pageData.rights = data;
        renderPage("rights-", data, rightRow, "rights", loadRights);
        updatePremiumButton();
    }
    async function loadUsage(page = pages.usage) {
        const value = get("history-owner").value.trim();
        if (value && !validOwner(value)) throw new Error("owner");
        const data = await fetchJson(api + "/usage?" + query(value, page));
        renderPage("usage-", data, usageRow, "usage", loadUsage);
    }
    async function loadPayments(page = pages.payments) {
        const value = get("payment-owner").value.trim();
        if (value && !validOwner(value)) throw new Error("owner");
        const data = await fetchJson(api + "/payment-review?" + query(value, page));
        renderPage("payments-", data, item => {
            const row = document.createElement("tr");
            cell(row, item.owner);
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
        body.replaceChildren(...data.orders.content.map(orderRow));
        get("empty").hidden = data.orders.content.length !== 0;
        pageControls("", data.orders, "orders", loadOrders);
    }

    async function loadPlans() {
        const plans = await fetchJson(api + "/plans");
        pageData.plans = plans;
        const body = get("plans-body");
        body.replaceChildren(...plans.map(planRow));
        for (const selectId of ["gift-plan", "override-plan"]) {
            const select = get(selectId);
            const old = select.value;
            select.replaceChildren(...plans.map(plan => {
                const option = document.createElement("option");
                option.value = plan.id;
                option.textContent = `${plan.id} · ${plan.quota}`;
                return option;
            }));
            if (plans.some(plan => plan.id === old)) select.value = old;
        }
        get("plans-ledger").hidden = false;
    }
    async function safeLoad(action) {
        try { await action(); }
        catch { notice(labels.error, true); }
    }
    function planRow(plan) {
        const row = document.createElement("tr");
        cell(row, plan.id);
        const price = document.createElement("input");
        price.type = "number"; price.min = plan.price === 0 ? "0" : "1"; price.max = "10000"; price.value = plan.price;
        cell(row, "").append(price);
        const quota = document.createElement("input");
        quota.type = "number"; quota.min = "1"; quota.max = "10000"; quota.value = plan.quota;
        cell(row, "").append(quota);
        cell(row, plan.reserveUsd);
        cell(row, plan.revenueUsd);
        const enabled = document.createElement("input");
        enabled.type = "checkbox"; enabled.checked = plan.enabled; enabled.setAttribute("aria-label", labels.enabled);
        cell(row, "").append(enabled);
        const reason = document.createElement("input");
        reason.type = "text"; reason.maxLength = 500; reason.required = true; reason.placeholder = labels.reason;
        cell(row, "").append(reason);
        const save = document.createElement("button");
        save.type = "button"; save.className = "btn btn--sm"; save.textContent = labels.save;
        save.addEventListener("click", () => ask(labels.save,
            `${plan.id}: ${plan.price} → ${price.value} Stars; ${plan.quota} → ${quota.value} credits`,
            api + "/plans/" + encodeURIComponent(plan.id), {
                price: Number(price.value), quota: Number(quota.value), enabled: enabled.checked,
                revision: plan.revision, reason: reason.value
            }, "post"));
        cell(row, "").append(save);
        return row;
    }

    function openBalance(item) {
        activeAction = item;
        text(get("question"), labels.edit + " · " + item.owner);
        text(get("detail"), `${labels[item.source] || item.source} · ${item.planId} · ${number.format(item.remaining)} / ${number.format(item.quota)}`);
        get("operation").value = "add";
        get("amount").value = "1";
        get("action-reason").value = "";
        get("balance-fields").hidden = false;
        get("amount").disabled = false;
        get("action-reason").required = true;
        get("confirm").textContent = labels.save;
        actionDialog.showModal();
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

    async function submitGift(event) {
        event.preventDefault();
        if (busy) return;
        setBusy(true);
        try {
            const status = await post(api + "/gift", {
                owner: Number(get("gift-owner").value), planId: get("gift-plan").value,
                quota: Number(get("gift-quota").value), days: Number(get("gift-days").value),
                reason: get("gift-reason").value.trim()
            });
            giftDialog.close();
            notice(status === 204 ? labels.done : labels.error, status !== 204);
            await loadRights();
        } catch {
            notice(labels.unknown, true);
            await loadRights();
        } finally { setBusy(false); }
    }
    async function submitOverride(event, reset = false) {
        event?.preventDefault();
        const ownerValue = get("owner-filter").value.trim();
        const reason = get("override-reason").value.trim();
        if (!validOwner(ownerValue) || !reason) {
            notice(labels.owner + " / " + labels.reason, true);
            return;
        }
        setBusy(true);
        try {
            const status = await post(api + "/override", {
                owner: Number(ownerValue), planId: get("override-plan").value,
                quota: reset ? null : Number(get("override-quota").value), reset, reason
            });
            notice(status === 204 ? labels.done : labels.conflict, status !== 204);
            await Promise.all([loadRights(), loadUsage()]);
        } catch {
            notice(labels.unknown, true);
            await loadUsage();
        } finally { setBusy(false); }
    }

    async function reloadActive() {
        setBusy(true);
        try {
            await Promise.all([loadOrders(pages.orders), loadRights(pages.rights), loadUsage(pages.usage), loadPlans(), loadPayments()]);
        } catch {
            notice(labels.error, true);
        } finally { setBusy(false); }
    }

    function activateTab(name) {
        for (const tab of tabs) {
            const selected = tab === name;
            get("tab-" + tab).setAttribute("aria-selected", String(selected));
            get(tab).hidden = !selected;
        }
        if (name === "history") safeLoad(loadUsage);
        if (name === "plans") safeLoad(loadPlans);
        if (name === "payments") safeLoad(loadPayments);
    }

    onReady(() => {
        for (const tab of tabs) get("tab-" + tab).addEventListener("click", () => activateTab(tab));
        get("refresh").addEventListener("click", reloadActive);
        get("premium").addEventListener("click", () => premium(get("owner-filter").value.trim(), true));
        get("search-payments").addEventListener("click", () => safeLoad(() => loadPayments(0)));
        get("search-rights").addEventListener("click", () => safeLoad(() => loadRights(0)));
        get("search-history").addEventListener("click", () => safeLoad(() => loadUsage(0)));
        get("owner-filter").addEventListener("input", updatePremiumButton);
        get("owner-filter").addEventListener("change", () => loadOverrides());
        get("override-plan").addEventListener("change", () => loadOverrides());
        get("override-form").addEventListener("submit", event => submitOverride(event));
        get("override-reset").addEventListener("click", () => submitOverride(null, true));
        get("cancel").addEventListener("click", () => actionDialog.close());
        get("action-form").addEventListener("submit", submitAction);
        get("gift-open").addEventListener("click", () => {
            get("gift-owner").value = get("owner-filter").value.trim();
            get("gift-days").value = "30";
            const plan = pageData.plans?.find(item => item.id === get("gift-plan").value);
            if (plan) get("gift-quota").value = plan.quota;
            giftDialog.showModal();
        });
        get("gift-cancel").addEventListener("click", () => giftDialog.close());
        get("gift-form").addEventListener("submit", submitGift);
        get("gift-plan").addEventListener("change", () => {
            const plan = pageData.plans?.find(item => item.id === get("gift-plan").value);
            if (plan) get("gift-quota").value = plan.quota;
        });
        return reloadActive();
    });

    async function loadOverrides() {
        const user = get("owner-filter").value.trim();
        if (!validOwner(user)) return;
        try {
            const items = await fetchJson(api + "/overrides?owner=" + encodeURIComponent(user));
            const row = items.find(item => item.planId === get("override-plan").value);
            get("override-quota").value = row ? row.quota : "";
        } catch { /* The next explicit save reports the failure. */ }
    }
})();
