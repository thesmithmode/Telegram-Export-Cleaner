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
            const [detail, rights, usage, plans, overrides, account] = await Promise.all([
                fetchJson(`/dashboard/api/stars/users/${encodeURIComponent(owner)}`),
                fetchJson("/dashboard/api/stars/rights", { owner, size: 100 }),
                fetchJson("/dashboard/api/stars/usage", { owner, size: 100 }),
                fetchJson("/dashboard/api/stars/plans"),
                fetchJson("/dashboard/api/stars/overrides", { owner }),
                fetchJson("/dashboard/api/stars/account", { owner })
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
            const hasHistory = detail.historyAccess;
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
            const personal = el("form");
            const personalPlan = el("select", { "aria-label": "Тариф для персонального лимита" });
            for (const plan of plans) personalPlan.append(el("option", { value: plan.id, text: plan.id }));
            const personalQuota = el("input", { type: "number", min: 0, max: 10000, required: true, placeholder: "Лимит", "aria-label": "Персональный лимит" });
            const personalReason = el("input", { type: "text", maxLength: 500, required: true, placeholder: "Причина" });
            const personalSave = el("button", { type: "submit", class: "btn", text: "Сохранить лимит" });
            const personalReset = el("button", { type: "button", class: "btn", text: "Сбросить лимит" });
            function selectPersonal() {
                const current = overrides.find(item => item.planId === personalPlan.value);
                personalQuota.value = current ? current.quota : "";
                personalReset.disabled = !current;
            }
            personalPlan.onchange = selectPersonal;
            selectPersonal();
            async function changePersonal(reset) {
                if (!personalReason.value.trim() || (!reset && !personal.reportValidity())) return;
                if (!window.confirm(`${reset ? "Сбросить" : "Сохранить"} персональный лимит?`)) return;
                personalSave.disabled = personalReset.disabled = true;
                try {
                    const response = await fetchPost("/dashboard/api/stars/override", { owner: Number(owner),
                        planId: personalPlan.value, quota: reset ? null : Number(personalQuota.value),
                        reset, reason: personalReason.value.trim() });
                    if (!response.ok) throw new Error(`HTTP ${response.status}`);
                    await load();
                } catch (error) { status.textContent = `Ошибка: ${error.message}`; personalSave.disabled = false; selectPersonal(); }
            }
            personal.onsubmit = event => { event.preventDefault(); changePersonal(false); };
            personalReset.onclick = () => changePersonal(true);
            personal.append(personalPlan, personalQuota, personalReason, personalSave, personalReset);
            const children = [controls, form, el("h3", { text: "Персональный лимит" }), personal,
                el("p", { text: `Первая покупка: ${c.firstPurchases} · Повторные: ${c.repeatPurchases} · Автопродления: ${c.renewals} · Подарки: ${c.gifts}` })];
            if (c.unknownPayments) children.push(el("p", { text: `Платежи без данных о договоре: ${c.unknownPayments}` }));
            if (!god) {
                const balances = el("div", null, el("h3", { text: "Действующие права и остатки" }));
                balances.append(el("p", { text: `Доступно: ${account.remainingCredits} токенов · ${account.remainingFree} бесплатных вызовов` }));
                const freeEnabled = plans.some(p => p.id === "free" && p.enabled);
                for (const r of rights.content) {
                    const source = { free: "Бесплатный", paid: "Покупка", gift: "Подарок", compensation: "Компенсация", premium: "Вся история" }[r.source] || r.source;
                    const unavailable = (r.source === "free" && !freeEnabled) ||
                        (account.legacyBlocksOtherCredits && (r.source === "gift" || r.source === "compensation" || (r.source === "paid" && r.planId !== "legacy")));
                    const state = r.status === "QUEUED" ? "будущий, пока недоступен" : unavailable ? "сейчас недоступен" : "доступен";
                    const description = r.source === "premium" ? "Вся история · бессрочно" :
                        `${source} · ${r.planId} · ${r.remaining} / ${r.quota} · ${state}${r.expires ? ` · до ${date(r.expires)}` : ""}${r.source === "gift" ? ` · полная история: ${r.temporaryPremium ? "да" : "нет"}` : ""}`;
                    const entry = el("div", null, el("p", { text: description }));
                    if (["free", "paid", "gift"].includes(r.source)) {
                        const edit = el("form");
                        const operation = el("select", { "aria-label": "Изменение остатка" },
                            el("option", { value: "add", text: "Добавить" }),
                            el("option", { value: "subtract", text: "Списать" }),
                            el("option", { value: "set", text: "Установить" }));
                        const amount = el("input", { type: "number", min: 0, max: 10000, required: true, "aria-label": "Количество" });
                        const why = el("input", { type: "text", maxLength: 500, required: true, placeholder: "Причина" });
                        const save = el("button", { type: "submit", class: "btn", text: "Изменить остаток" });
                        edit.append(operation, amount, why, save);
                        edit.onsubmit = async event => {
                            event.preventDefault();
                            if (!window.confirm(`Изменить остаток пользователя ${owner}?`)) return;
                            save.disabled = true;
                            try {
                                const response = await fetchPost("/dashboard/api/stars/balance", {
                                    owner: Number(owner), source: r.source, planId: r.planId, expires: r.expires,
                                    grantId: r.grantId, operation: operation.value, amount: Number(amount.value),
                                    expectedRemaining: r.remaining, reason: why.value.trim()
                                });
                                if (!response.ok) throw new Error(`HTTP ${response.status}`);
                                await load();
                            } catch (error) { status.textContent = `Ошибка: ${error.message}`; save.disabled = false; }
                        };
                        entry.append(edit);
                        if (r.source === "gift" && r.grantId) {
                            const revoke = el("button", { type: "button", class: "btn", text: "Отозвать подарок" });
                            revoke.onclick = async () => {
                                const reason = window.prompt("Причина отзыва подарка:");
                                if (!reason || !reason.trim() || !window.confirm("Отозвать подарок?")) return;
                                revoke.disabled = true;
                                try {
                                    const response = await fetchPost("/dashboard/api/stars/gift/revoke", {
                                        owner: Number(owner), grantId: r.grantId, reason: reason.trim()
                                    });
                                    if (!response.ok) throw new Error(`HTTP ${response.status}`);
                                    await load();
                                } catch (error) { status.textContent = `Ошибка: ${error.message}`; revoke.disabled = false; }
                            };
                            entry.append(revoke);
                        }
                    }
                    balances.append(entry);
                }
                children.push(balances);
                children.push(el("p", { text: `Потрачено: ${c.spent} · Бесплатно: ${c.freeSpent}` }));
            }
            children.push(el("p", { text: "Дата старого заказа может быть датой создания счёта, а не оплаты." }));
            const purchases = el("div", null, el("h3", { text: "Покупки" }));
            for (const p of detail.purchases) {
                const row = el("div", null, el("p", { text: `${date(p.created)} · ${{ purchase: "покупка", renewal: "автопродление", unknown: "тип неизвестен" }[p.kind]} · ${p.plan || "—"} · ${p.price} ⭐ · ${p.refunded ? "возврат" : "оплачено"}${god ? "" : ` · ${p.remaining} / ${p.quota} · до ${date(p.expires)}`}` }));
                if (!god && !p.refunded && p.expires > Date.now() / 1000 && p.expires <= Date.now() / 1000 + 2592000 && p.remaining < p.quota && p.compensations < 5 && /^[0-9a-f]{32}$/.test(p.id)) {
                    const credit = el("button", { type: "button", class: "btn", text: "Компенсация +1" });
                    credit.onclick = async () => {
                        if (!window.confirm(`Начислить +1 пользователю ${owner}?`)) return;
                        credit.disabled = true;
                        try {
                            const response = await fetchPost(`/dashboard/api/stars/${p.id}/compensate`, { remaining: p.remaining, version: p.compensations });
                            if (!response.ok) throw new Error(`HTTP ${response.status}`);
                            await load();
                        } catch (error) { status.textContent = `Ошибка: ${error.message}`; credit.disabled = false; }
                    };
                    row.append(credit);
                }
                purchases.append(row);
            }
            if (!detail.purchases.length) purchases.append(el("p", { text: "Нет записей" }));
            children.push(purchases);
            children.push(list("Подарки", detail.gifts.map(g =>
                `${g.plan} · до ${date(g.expires)} · ${g.revoked ? "отозван" : "выдан"} · полная история: ${g.fullHistory ? "да" : "нет"}${god ? "" : ` · ${g.remaining} / ${g.quota}`}`)));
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
