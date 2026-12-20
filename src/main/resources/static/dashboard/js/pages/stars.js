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
    const pages = { usage: 0, orders: 0, payments: 0 };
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
            if (value) get(prefix + "ledger").setAttribute("inert", "");
            else get(prefix + "ledger").removeAttribute("inert");
            if (!data) continue;
            get(prefix + "prev").disabled = value || data.number <= 0;
            get(prefix + "next").disabled = value || data.number + 1 >= data.totalPages;
        }
    }
    function notice(message, error = false) {
        get("notice").textContent = message || "";
        get("notice").dataset.error = String(error);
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
        const payments = get("section").options?.namedItem("stars-option-payments");
        if (payments) text(payments, labels.payments + (s.paymentsToReview ? " · " + number.format(s.paymentsToReview) : ""));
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
    const ledgers = {
        usage: { tab: "history", field: "history-owner", prefix: "usage-", path: "/usage",
            categories: ["summary", "question", "bonus", "compensation", "gift", "gift_revoke", "upgrade", "upgrade_refund",
                "admin_add", "admin_subtract", "admin_set", "premium_grant", "premium_revoke", "god_grant", "god_revoke",
                "override_set", "override_reset", "plan_update", "sales_paused", "sales_resumed"] },
        orders: { tab: "orders-tab", field: "orders-owner", prefix: "", path: "",
            categories: ["ACTIVE", "QUEUED", "EXPIRED", "REFUNDED"] },
        payments: { tab: "payments", field: "payment-owner", prefix: "payments-", path: "/payment-review",
            categories: ["review", "subscription", "upgrade", "legacy"] }
    };
    const filters = { usage: {}, orders: {}, payments: {} };
    const sequence = { usage: 0, orders: 0, payments: 0 };
    const compactDate = new Intl.DateTimeFormat(document.documentElement.lang, {
        day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit", timeZone: "Europe/Moscow"
    });
    function node(tag, value) {
        const element = document.createElement(tag);
        text(element, value);
        return element;
    }
    function planName(id) {
        if (id === "all") return labels.all;
        if (id === "god") return "God mode";
        return ["free", "gift", "legacy", "premium"].includes(id) ? labels[id] : id;
    }
    function categoryName(id) {
        const extra = { gift_revoke: labels.revoke + " · " + labels.gift, upgrade_refund: labels.refunded + " · " + labels.upgrade,
            god_revoke: "God mode · " + labels.disabled, god_grant: "God mode · " + labels.enabled };
        return extra[id] || labels[id.toLowerCase()] || id;
    }
    function identity(item) {
        if (item.username) return "@" + item.username.replace(/^@+/, "");
        return item.owner ? String(item.owner) : item.actor || labels.plans;
    }
    function entryRow(key, item) {
        const row = document.createElement("button");
        row.type = "button";
        row.setAttribute("aria-haspopup", "dialog");
        const kind = key === "orders" ? categoryName(item.status)
            : item.retryAfter != null ? labels.approved : categoryName(item.kind);
        const value = key === "usage" ? (item.delta > 0 ? "+" : "") + number.format(item.delta)
            : number.format(item.price) + " ★";
        const when = item.created ? compactDate.format(new Date(item.created * 1000)) : "—";
        row.append(node("strong", identity(item)), node("span", kind), node("time", when), node("bdi", value));
        row.addEventListener("click", () => showEntry(key, item));
        return row;
    }
    function showEntry(key, item) {
        const dialog = get("entry");
        const fields = get("entry-fields");
        const actions = get("entry-actions");
        fields.replaceChildren();
        actions.replaceChildren();
        const field = (name, value) => fields.append(node("dt", name), node("dd", value));
        const action = (label, run) => {
            const button = node("button", label);
            button.type = "button";
            button.className = "btn";
            button.addEventListener("click", () => { dialog.close(); return run(); });
            actions.append(button);
        };
        const person = get("entry-identity");
        person.replaceChildren();
        if (item.owner) {
            const link = node("a", identity(item) + (item.username ? " · " + item.owner : ""));
            link.href = "/dashboard/user/" + encodeURIComponent(item.owner);
            person.append(link);
        }
        text(get("entry-title"), key === "orders" ? (item.renewal ? labels.renewal : labels.subscription) : categoryName(item.kind));
        field(labels.date + " (MSK)", item.created ? date(item.created) : "—");
        if (key !== "usage") field(labels.price, number.format(item.price));
        if (key !== "payments") field(labels.plan, planName(item.planId || "legacy"));
        if (key === "usage") {
            field(labels.delta + " · " + labels.points, number.format(item.delta));
            for (const name of ["actor", "reason", "bytes", "tokens", "cached", "output"]) {
                if (item[name] || (item[name] === 0 && ["summary", "question", "bonus"].includes(item.kind))) {
                    field(labels[name], item[name]);
                }
            }
            field("ID", item.id);
        } else if (key === "orders") {
            field(labels.status, categoryName(item.status));
            field(labels.until, date(item.expires));
            field(labels.remaining, number.format(item.remaining) + " / " + number.format(item.quota));
            field(labels.grants, number.format(item.compensations) + " / 5");
            field("ID", item.id);
            fields.append(node("p", labels.limit));
            if (item.status === "ACTIVE" && item.remaining < item.quota && item.compensations < 5
                    && /^[0-9a-f]{32}$/.test(item.id)) {
                action(labels.credit, () => ask(labels.credit,
                    labels.owner + ": " + item.owner + "\n" + labels.remaining + ": " + item.remaining + " → " + (item.remaining + 1) + "\n" + labels.grant,
                    api + "/" + item.id + "/compensate", { remaining: item.remaining, version: item.version }, "post"));
            }
            action(labels.payments, () => showOwner("payments", item.owner));
        } else {
            field(labels.charge, item.charge);
            if (item.retryAfter == null) {
                action(labels.refund, () => ask(labels.refund,
                    "Telegram ID " + item.owner + " · " + item.price + " ⭐ · " + item.charge + " · " + labels.warning,
                    api + "/refund", {owner: item.owner, charge: item.charge, price: item.price}, "post"));
            } else {
                field(labels.status, labels.approved);
                if (item.retryAfter) field(labels.retry, date(item.retryAfter));
            }
        }
        if (item.owner) {
            const target = key === "usage" ? "orders" : "usage";
            action(target === "orders" ? labels.purchases : labels.history, () => showOwner(target, item.owner));
        }
        dialog.showModal();
        dialog.scrollTop = 0;
    }
    function showOwner(key, owner) {
        const ledger = ledgers[key];
        get(ledger.field).value = String(owner);
        pages[key] = 0;
        setFilters(key, {});
        get(ledger.prefix + "ledger").hidden = true;
        const loading = activateTab(ledger.tab);
        get(ledger.field).scrollIntoView?.({block: "center"});
        return loading;
    }

    function fillRows(body, rows) {
        const headers = body.closest?.("table")?.querySelectorAll("th");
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

    let editing;
    function openFilters(key) {
        editing = key;
        const current = filters[key];
        function options(id, values, format, selected) {
            const select = get(id);
            select.replaceChildren(...["", ...values].map(value => {
                const option = node("option", value ? format(value) : labels.all);
                option.value = value;
                return option;
            }));
            select.value = selected || "";
        }
        text(get("category-label"), key === "orders" ? labels.status : labels.kind);
        options("category", ledgers[key].categories, categoryName, current.category);
        const plans = new Set((pageData.plans || []).map(plan => plan.id));
        if (key === "orders") plans.delete("free");
        else for (const id of ["gift", "premium", "god"]) plans.add(id);
        plans.add("legacy");
        get("plan-field").hidden = key === "payments";
        options("plan-filter", plans, planName, current.plan);
        get("from").value = current.from || "";
        get("through").value = current.through || "";
        get("through").min = get("from").value;
        get("filter").showModal();
    }
    function setFilters(key, values) {
        filters[key] = values;
        const count = Object.values(values).filter(Boolean).length;
        const button = get("filter-" + key);
        text(button, labels.filters + (count ? " · " + count : ""));
        button.dataset.active = String(count > 0);
    }
    function applyFilters(values) {
        setFilters(editing, values);
        get("filter").close();
        return search(editing);
    }
    function search(key) {
        pages[key] = 0;
        get(ledgers[key].prefix + "ledger").hidden = true;
        notice("");
        return safeLoad(() => loadLedger(key, 0));
    }
    async function loadLedger(key, page = pages[key]) {
        const ledger = ledgers[key];
        const version = ++sequence[key];
        const value = get(ledger.field).value.trim();
        const params = new URLSearchParams({ page: String(page), size: "20" });
        if (value) {
            const numeric = /^[0-9]+$/.test(value);
            if ((numeric && !validOwner(value)) || /^@+$/.test(value)) throw new Error("owner");
            params.set(numeric ? "owner" : "username", value);
        }
        const { category, plan, from, through } = filters[key];
        if (category) params.set(key === "orders" ? "status" : "kind", category);
        if (plan) params.set("plan", plan);
        // Inclusive Moscow calendar dates become a half-open interval of Unix seconds.
        const midnight = day => Date.parse(day + "T00:00:00+03:00") / 1000;
        if (from) params.set("from", midnight(from));
        if (through) params.set("until", midnight(through) + 86400);
        const data = await fetchJson(api + ledger.path + "?" + params);
        if (version !== sequence[key]) return;
        if (key === "orders") summary(data.summary);
        if (key === "payments") get("queue-note").hidden = Boolean(value);
        const result = key === "orders" ? data.orders : data;
        if (page > 0 && page >= result.totalPages) return loadLedger(key, Math.max(0, result.totalPages - 1));
        renderPage(ledger.prefix, result, item => entryRow(key, item), key, next => safeLoad(async () => {
            await loadLedger(key, next);
            if (activeTab === ledger.tab) get(ledger.field).scrollIntoView?.({block: "center"});
        }));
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
            const requests = [activeTab === "orders-tab" ? loadLedger("orders") : loadSummary(), loadPlans()];
            if (["history", "payments"].includes(activeTab)) requests.push(loadTab(activeTab));
            await Promise.all(requests);
        } catch {
            notice(labels.error, true);
        } finally { setBusy(false); }
    }

    async function loadSummary() {
        const data = await fetchJson(api + "?page=0&size=1");
        summary(data.summary);
    }

    function loadTab(name) {
        if (name === "summary-tab") return loadSummary();
        if (name === "plans") return loadPlans();
        if (name === "compensations") return Promise.resolve();
        return loadLedger(name === "history" ? "usage" : name === "payments" ? "payments" : "orders");
    }

    function activateTab(name) {
        notice("");
        activeTab = name;
        get("section").value = name;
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
        for (const tab of ["payments", "history", "orders-tab", "summary-tab", "compensations", "plans"]) {
            const option = node("option", get("tab-" + tab).textContent.trim());
            option.id = "stars-option-" + tab;
            option.value = tab;
            get("section").append(option);
            get("tab-" + tab).addEventListener("click", () => activateTab(tab));
        }
        get("section").addEventListener("change", () => activateTab(get("section").value));
        get("entry-close").addEventListener("click", () => get("entry").close());
        get("filter-close").addEventListener("click", () => get("filter").close());
        get("clear").addEventListener("click", () => applyFilters({}));
        get("from").addEventListener("input", () => { get("through").min = get("from").value; });
        get("filter-form").addEventListener("submit", event => {
            event.preventDefault();
            return applyFilters({ category: get("category").value, plan: get("plan-filter").value,
                from: get("from").value, through: get("through").value });
        });
        for (const [key, ledger] of Object.entries(ledgers)) {
            const input = get(ledger.field);
            input.addEventListener("keydown", event => {
                if (event.key === "Enter") search(key);
            });
            input.addEventListener("input", () => {
                sequence[key]++;
                pages[key] = 0;
                get(ledger.prefix + "ledger").hidden = true;
                if (!input.value) search(key);
            });
            get("search-" + ledger.tab).addEventListener("click", () => search(key));
            get("filter-" + key).addEventListener("click", () => openFilters(key));
        }
        get("refresh").addEventListener("click", reloadActive);
        get("cancel").addEventListener("click", () => actionDialog.close());
        get("action-form").addEventListener("submit", submitAction);
        return reloadActive();
    });

})();
