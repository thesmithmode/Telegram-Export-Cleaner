(function () {
    "use strict";
    const { fetchJson, fetchPost, onReady, createElement } = window.Dashboard || {};
    if (!fetchJson) return;
    const root = document.querySelector("[data-bot-user-id]");
    const section = document.getElementById("owner-detail");
    if (!root || !section) return;
    const el = createElement;
    const owner = root.dataset.botUserId;
    const date = value => value ? new Date(value * 1000).toLocaleString(document.documentElement.lang) : "—";
    function line(text) { return el("li", { text }); }
    function list(title, items) {
        return el("div", null, el("h3", { text: title }),
            el("ul", null, ...(items.length ? items.map(line) : [line("Нет записей")])));
    }
    async function load() {
        const status = document.getElementById("owner-detail-status");
        const content = document.getElementById("owner-detail-content");
        try {
            const [detail, rights, usage, plans] = await Promise.all([
                fetchJson(`/dashboard/api/stars/users/${encodeURIComponent(owner)}`),
                fetchJson("/dashboard/api/stars/rights", { owner, size: 100 }),
                fetchJson("/dashboard/api/stars/usage", { owner, size: 100 }),
                fetchJson("/dashboard/api/stars/plans")
            ]);
            const identity = document.getElementById("user-identity");
            if (identity) {
                const username = detail.user.username ? "@" + detail.user.username.replace(/^@+/, "") : "";
                identity.textContent = [detail.user.displayName, username, `ID ${owner}`].filter(Boolean).join(" · ");
            }
            const c = detail.counts;
            const god = detail.user.status === "god";
            const statuses = { paid: "Подписка", gift: "Подарок", history: "Вся история", free: "Бесплатный" };
            status.textContent = god ? "God mode · безлимит" : `Статус: ${statuses[detail.user.status] || detail.user.status}`;
            const controls = el("div");
            function action(label, endpoint, enabled) {
                const button = el("button", { type: "button", class: "btn", text: label });
                button.onclick = async () => {
                    if (!window.confirm(`${label} для ID ${owner}?`)) return;
                    button.disabled = true;
                    try {
                        const response = await fetchPost(`/dashboard/api/stars/${endpoint}`, { owner: Number(owner), enabled });
                        if (!response.ok) throw new Error(`HTTP ${response.status}`);
                        await load();
                    } catch (error) { status.textContent = `Ошибка: ${error.message}`; button.disabled = false; }
                };
                controls.append(button);
            }
            const hasHistory = rights.content.some(r => r.lifetimePremium);
            action(hasHistory ? "Отозвать всю историю" : "Выдать всю историю", "premium", !hasHistory);
            if (detail.modernRights) action(god ? "Отозвать God mode" : "Выдать God mode", "god-mode", !god);
            const form = el("form");
            const select = el("select", { required: true, "aria-label": "Тариф подарка" });
            for (const plan of plans.filter(p => p.id !== "free")) {
                select.append(el("option", { value: plan.id, text: plan.id }));
            }
            const quota = el("input", { type: "number", min: 1, max: 10000, required: true, placeholder: "Токены", "aria-label": "Токены" });
            const days = el("input", { type: "number", min: 1, max: 3650, required: true, placeholder: "Дней", "aria-label": "Дней" });
            const reason = el("input", { type: "text", maxLength: 500, required: true, placeholder: "Причина", "aria-label": "Причина" });
            const history = el("input", { type: "checkbox", checked: true });
            history.disabled = !detail.modernRights;
            const submit = el("button", { type: "submit", class: "btn", text: "Выдать подарок" });
            form.append(select, quota, days, reason, el("label", null, history, document.createTextNode(" Вся история")), submit);
            form.onsubmit = async event => {
                event.preventDefault();
                if (!window.confirm(`Выдать подарок пользователю ${owner}?`)) return;
                submit.disabled = true;
                try {
                    const response = await fetchPost("/dashboard/api/stars/gift", { owner: Number(owner),
                        planId: select.value, quota: Number(quota.value), days: Number(days.value),
                        reason: reason.value.trim(), fullHistory: history.checked });
                    if (!response.ok) throw new Error(`HTTP ${response.status}`);
                    await load();
                } catch (error) { status.textContent = `Ошибка: ${error.message}`; submit.disabled = false; }
            };
            const children = [controls, form, el("p", { text: `Первая покупка: ${c.firstPurchases} · Повторные: ${c.repeatPurchases} · Автопродления: ${c.renewals} · Подарки: ${c.gifts}` })];
            if (c.unknownPayments) children.push(el("p", { text: `Платежи без данных о договоре: ${c.unknownPayments}` }));
            if (!god) {
                children.push(list("Действующие права и остатки", rights.content.map(r =>
                    `${r.source} · ${r.planId} · ${r.remaining} / ${r.quota} · до ${date(r.expires)}`)));
                children.push(el("p", { text: `Потрачено: ${c.spent} · Бесплатно: ${c.freeSpent}` }));
            }
            children.push(el("p", { text: "Дата старого заказа может быть датой создания счёта, а не оплаты." }));
            children.push(list("Покупки", detail.purchases.map(p =>
                `${date(p.created)} · ${{ purchase: "покупка", renewal: "автопродление", unknown: "тип неизвестен" }[p.kind]} · ${p.plan || "—"} · ${p.price} ⭐ · ${p.refunded ? "возврат" : "оплачено"}${god ? "" : ` · ${p.remaining} / ${p.quota} · до ${date(p.expires)}`}`)));
            children.push(list("Подарки", detail.gifts.map(g =>
                `${g.plan} · до ${date(g.expires)} · ${g.revoked ? "отозван" : "выдан"}${god ? "" : ` · ${g.remaining} / ${g.quota}`}`)));
            if (!god) children.push(list("Компенсации", detail.compensations.map(g =>
                `${g.remaining} / ${g.quota} · до ${date(g.expires)} · ${g.revoked ? "отозвана" : "начислена"}`)));
            if (!god) children.push(list("Последние операции", usage.content.map(u =>
                `${date(u.created)} · ${u.kind} · ${u.planId} · ${u.delta}`)));
            if (usage.totalElements > usage.content.length) children.push(el("p", { text: `Показаны последние ${usage.content.length} операций из ${usage.totalElements}.` }));
            content.replaceChildren(...children);
        } catch (error) { status.textContent = `Ошибка загрузки: ${error.message}`; }
    }
    onReady(load);
})();
