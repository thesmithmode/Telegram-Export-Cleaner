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
    const tabs = ["rights", "payments", "history", "plans", "compensations", "orders-tab", "summary-tab"];
    const pages = { rights: 0, usage: 0, orders: 0, payments: 0 };
    const pageData = {};
    let activeTab = "payments";
    let rightsRequest = 0;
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
        get("gift-open").disabled = value || !pageData.plans?.some(plan => plan.id !== "free");
        updatePremiumButton();
        switches();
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
    function ownerCell(row, owner) {
        const link = document.createElement("a");
        link.href = "/dashboard/user/" + encodeURIComponent(owner);
        text(link, owner);
        cell(row, "").append(link);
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
        return pageData.rights?.content.some(item => item.lifetimePremium && item.owner === Number(owner));
    }

    function updatePremiumButton() {
        get("premium").disabled = busy || Boolean(hasPremium(get("owner-filter").value.trim()));
    }

    function rightRow(item) {
        const row = document.createElement("tr");
        const lifetime = item.source === "premium";
        const link = document.createElement("a");
        link.href = "/dashboard/user/" + encodeURIComponent(item.owner);
        text(link, (item.username ? "@" + item.username + " · " : "") + item.owner);
        cell(row, "").append(link);
        cell(row, item.temporaryPremium ? "🎁 Premium" : labels[item.source] || item.source);
        cell(row, lifetime ? "—" : planName(item.planId));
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
        if (!lifetime && item.source !== "compensation") action(labels.edit, () => openBalance(item));
        if (lifetime) action(labels.revoke, () => premium(item.owner, false));
        return row;
    }

    function orderRow(order) {
        const row = document.createElement("tr");
        ownerCell(row, order.owner);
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
        ownerCell(row, item.owner);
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

    async function loadRights(page = pages.rights) {
        const value = get("owner-filter").value.trim();
        if (value && !validOwner(value)) throw new Error("owner");
        const request = ++rightsRequest;
        const [data, account] = await Promise.all([
            fetchJson(api + "/rights?" + query(value, page)),
            value ? fetchJson(api + "/account?owner=" + value) : null
        ]);
        if (request !== rightsRequest || value !== get("owner-filter").value.trim()) return;
        for (const field of ["history-owner", "payment-owner"]) get(field).value = value;
        get("usage-ledger").hidden = get("orders").hidden = get("payments-ledger").hidden = true;
        pages.usage = pages.payments = 0;
        get("account").hidden = get("personal").hidden = !account;
        if (account) {
            const totals = (credits, free) => labels.points + " · " + number.format(credits)
                + " / " + labels.calls + " · " + number.format(free);
            text(get("account-title"), "Telegram ID " + value);
            text(get("balance"), totals(account.remainingCredits, account.remainingFree));
            text(get("spent"), totals(account.spentCredits, account.spentFree));
        }

        renderPage("rights-", data, rightRow, "rights", loadRights);
        updatePremiumButton();
        if (account && get("personal").open) await loadOverrides();
    }
    async function loadUsage(page = pages.usage) {
        const value = get("history-owner").value.trim();
        if (value && !validOwner(value)) throw new Error("owner");
        const data = await fetchJson(api + "/usage?" + query(value, page));
        if (value !== get("history-owner").value.trim()) return;
        get("orders").hidden = Boolean(value);
        renderPage("usage-", data, usageRow, "usage", loadUsage);
    }
    async function loadPayments(page = pages.payments) {
        const value = get("payment-owner").value.trim();
        if (value && !validOwner(value)) throw new Error("owner");
        const data = await fetchJson(api + "/payment-review?" + query(value, page));
        if (value !== get("payment-owner").value.trim()) return;
        renderPage("payments-", data, item => {
            const row = document.createElement("tr");
            ownerCell(row, item.owner);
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
        for (const selectId of ["gift-plan", "override-plan"]) {
            const select = get(selectId);
            const old = select.value;
            select.replaceChildren(...plans.filter(plan => selectId !== "gift-plan" || plan.id !== "free").map(plan => {
                const option = document.createElement("option");
                option.value = plan.id;
                option.textContent = `${planName(plan.id)} · ${plan.quota}`;
                return option;
            }));
            if (old && !(selectId === "gift-plan" && old === "free") && plans.some(plan => plan.id === old)) select.value = old;
        }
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
        const target = get("gift-owner");
        if (!validOwner(target.value.trim())) {
            target.setCustomValidity(labels.owner);
            target.reportValidity();
            return;
        }
        setBusy(true);
        try {
            const status = await post(api + "/gift", {
                owner: Number(get("gift-owner").value), planId: get("gift-plan").value,
                quota: Number(get("gift-quota").value), days: Number(get("gift-days").value),
                reason: get("gift-reason").value.trim()
            });
            giftDialog.close();
            notice(status === 204 ? labels.done : labels.error, status !== 204);
            if (status === 204) {
                get("owner-filter").value = get("gift-owner").value.trim();
                get("gift-reason").value = "";
                pages.rights = 0;
                await activateTab("rights");
            }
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
            get("override-reason").value = "";
            await loadRights();
        } catch {
            notice(labels.unknown, true);
            await loadRights();
        } finally { setBusy(false); }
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
        return { rights: loadRights, history: loadUsage, plans: loadPlans, payments: loadPayments, compensations: () => Promise.resolve(), "orders-tab": loadOrders, "summary-tab": loadOrders }[name]();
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
        for (const [field, search] of [["owner-filter", "rights"], ["history-owner", "history"], ["payment-owner", "payments"]]) {
            get(field).addEventListener("keydown", event => {
                if (event.key === "Enter") get("search-" + search).click();
            });
        }
        get("history-owner").addEventListener("input", () => {
            get("usage-ledger").hidden = get("orders").hidden = true;
        });
        get("payment-owner").addEventListener("input", () => { get("payments-ledger").hidden = true; });
        for (const tab of tabs) get("tab-" + tab).addEventListener("click", () => activateTab(tab));
        get("refresh").addEventListener("click", reloadActive);
        get("premium").addEventListener("click", () => premium(get("owner-filter").value.trim(), true));
        get("search-payments").addEventListener("click", () => safeLoad(() => loadPayments(0)));
        get("search-rights").addEventListener("click", () => safeLoad(() => loadRights(0)));
        get("search-history").addEventListener("click", () => safeLoad(() => loadUsage(0)));
        get("owner-filter").addEventListener("input", () => {
            rightsRequest++;
            get("account").hidden = get("personal").hidden = get("rights-ledger").hidden = true;
            get("personal").open = false;
            get("override-reason").value = "";
            updatePremiumButton();
        });
        get("personal").addEventListener("toggle", () => {
            if (get("personal").open) loadOverrides();
        });
        get("override-plan").addEventListener("change", () => loadOverrides());
        get("override-form").addEventListener("submit", event => submitOverride(event));
        get("override-reset").addEventListener("click", () => submitOverride(null, true));
        get("cancel").addEventListener("click", () => actionDialog.close());
        get("action-form").addEventListener("submit", submitAction);
        get("gift-owner").addEventListener("input", event => event.target.setCustomValidity(""));
        get("gift-open").addEventListener("click", () => {
            get("gift-owner").setCustomValidity?.("");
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
        get("override-quota").value = "";
        get("override-reset").disabled = true;
        try {
            const items = await fetchJson(api + "/overrides?owner=" + encodeURIComponent(user));
            if (user !== get("owner-filter").value.trim()) return;
            const row = items.find(item => item.planId === get("override-plan").value);
            get("override-reset").disabled = !row;
            get("override-quota").value = row ? row.quota : "";
        } catch { notice(labels.error, true); }
    }
})();
