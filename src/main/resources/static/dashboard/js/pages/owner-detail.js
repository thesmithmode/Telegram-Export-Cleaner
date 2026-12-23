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
    async function loadRights() {
        const url = "/dashboard/api/stars/rights";
        const first = await fetchJson(url, { owner, size: 100, page: 0 });
        const rows = first.content;
        for (let page = 1; page < first.totalPages; page++) {
            const next = await fetchJson(url, { owner, size: 100, page });
            rows.push(...next.content);
        }
        return rows;
    }
    async function load() {
        const status = document.getElementById("owner-detail-status");
        const content = document.getElementById("owner-detail-content");
        try {
            const [detail, rights, usage, plans, overrides, account] = await Promise.all([
                fetchJson(`/dashboard/api/stars/users/${encodeURIComponent(owner)}`),
                loadRights(),
                fetchJson("/dashboard/api/stars/usage", { owner, size: 100 }),
                fetchJson("/dashboard/api/stars/plans"),
                fetchJson("/dashboard/api/stars/overrides", { owner }),
                fetchJson("/dashboard/api/stars/account", { owner })
            ]);
            const identity = document.getElementById("user-identity");
            const username = detail.user.username ? "@" + detail.user.username.replace(/^@+/, "") : "";
            const recipient = [username, `ID ${owner}`].filter(Boolean).join(" · ");
            if (identity) identity.textContent = [detail.user.displayName, recipient].filter(Boolean).join(" · ");

            // Freeze the values shown in the dialog before waiting for the owner's decision.
            async function change(title, details, endpoint, payload, options) {
                if (content.inert || !await window.confirmStarsAction(title, recipient + "\n" + details)) return;
                content.inert = true;
                try {
                    const response = await fetchPost("/dashboard/api/stars/" + endpoint, payload, options);
                    if (!response.ok) {
                        status.textContent = endpoint === "gift" && (response.status === 409 || response.status >= 500)
                            ? "Выдача не подтверждена. Проверьте историю подарков перед новой выдачей."
                            : `Ошибка: HTTP ${response.status}`;
                        return;
                    }
                    await load();
                } catch (error) {
                    status.textContent = endpoint === "gift"
                        ? "Выдача не подтверждена. Проверьте историю подарков перед новой выдачей."
                        : `Ошибка: ${error.message}`;
                } finally {
                    content.inert = false;
                }
            }
            const c = detail.counts;
            const god = detail.user.status === "god";
            const statuses = { paid: "Подписка", gift: "Подарок", history: "Вся история", free: "Бесплатный" };
            status.textContent = god ? "God mode · безлимит" : `Статус: ${statuses[detail.user.status] || detail.user.status}`;
            const controls = el("div");
            function action(label, endpoint, enabled) {
                const button = el("button", { type: "button", class: "btn", text: label });
                const scope = endpoint === "god-mode" ? "Безлимитные пересказы и экспорт"
                    : "Экспорт за всю историю без ограничения срока. Баланс токенов не меняется. Бот не отправит уведомление.";
                button.onclick = () => change(label, scope, endpoint, { owner: Number(owner), enabled });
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
            // One intent per displayed form, even if the response is lost and the owner retries.
            const giftKey = window.crypto?.getRandomValues
                ? Array.from(window.crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2, "0")).join("")
                : null;
            form.onsubmit = event => {
                event.preventDefault();
                if (!giftKey) {
                    status.textContent = "Не удалось создать номер операции. Обновите браузер перед выдачей подарка.";
                    return;
                }
                const gift = { owner: Number(owner), planId: select.value, quota: Number(quota.value), days: Number(days.value),
                    reason: reason.value.trim(), fullHistory: history.checked };
                return change("Выдать подарок", `${gift.planId} · Токенов: ${gift.quota} · Дней: ${gift.days}\n`
                    + `Вся история: ${gift.fullHistory ? "да" : "нет"}\n${gift.reason}\nБот не отправит уведомление.`, "gift", gift, { idempotencyKey: giftKey });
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
            function changePersonal(reset) {
                if (!personalReason.value.trim() || (!reset && !personal.reportValidity())) return;
                const request = { owner: Number(owner), planId: personalPlan.value, quota: reset ? null : Number(personalQuota.value),
                    reset, reason: personalReason.value.trim() };
                const current = overrides.find(item => item.planId === request.planId);
                const limit = `${current?.quota ?? "по тарифу"} → ${request.quota ?? "по тарифу"}`;
                return change(reset ? "Сбросить лимит" : "Сохранить лимит",
                    `${request.planId} · ${limit}\n${request.reason}`, "override", request);
            }
            personal.onsubmit = event => { event.preventDefault(); return changePersonal(false); };
            personalReset.onclick = () => changePersonal(true);
            personal.append(personalPlan, personalQuota, personalReason, personalSave, personalReset);
            const children = [controls, form, el("h3", { text: "Персональный лимит" }), personal,
                el("p", { text: `Первая покупка: ${c.firstPurchases} · Повторные: ${c.repeatPurchases} · Автопродления: ${c.renewals} · Подарки: ${c.gifts}` })];
            if (c.unknownPayments) children.push(el("p", { text: `Платежи без данных о договоре: ${c.unknownPayments}` }));
            if (!god) {
                const balances = el("div", null, el("h3", { text: "Действующие права и остатки" }));
                balances.append(el("p", { text: `Доступно: ${account.remainingCredits} токенов · ${account.remainingFree} бесплатных вызовов` }));
                const freeEnabled = plans.some(p => p.id === "free" && p.enabled);
                for (const r of rights) {
                    const source = { free: "Бесплатный", paid: "Покупка", gift: "Подарок", compensation: "Компенсация", premium: "Вся история" }[r.source] || r.source;
                    const unavailable = (r.source === "free" && !freeEnabled) ||
                        (account.legacyBlocksOtherCredits && (r.source === "gift" || r.source === "compensation" || (r.source === "paid" && r.planId !== "legacy")));
                    const state = r.status === "QUEUED" ? "будущий, пока недоступен" : unavailable ? "сейчас недоступен" : "доступен";
                    const description = r.source === "premium" ? "Вся история · бессрочно" :
                        `${source}${r.orderRef ? " #" + r.orderRef.slice(0, 8) : ""} · ${r.planId} · ${r.remaining} / ${r.quota} · ${state}${r.expires ? ` · до ${date(r.expires)}` : ""}${r.source === "gift" ? ` · полная история: ${r.temporaryPremium ? "да" : "нет"}` : ""}`;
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
                        edit.onsubmit = event => {
                            event.preventDefault();
                            const request = { owner: Number(owner), source: r.source, planId: r.planId, expires: r.expires,
                                grantId: r.grantId, orderRef: r.orderRef, operation: operation.value, amount: Number(amount.value),
                                expectedRemaining: r.remaining, reason: why.value.trim() };
                            const next = request.operation === "set" ? request.amount :
                                r.remaining + (request.operation === "add" ? request.amount : -request.amount);
                            if (next < 0 || next > 10000) {
                                status.textContent = "Остаток должен быть от 0 до 10 000.";
                                return;
                            }
                            return change("Изменить остаток", description + `\nОстаток: ${r.remaining} → ${next}\n${request.reason}`,
                                "balance", request);
                        };
                        entry.append(edit);
                        if (r.source === "gift" && r.grantId) {
                            const revoke = el("button", { type: "button", class: "btn", text: "Отозвать подарок" });
                            revoke.onclick = () => {
                                const reason = window.prompt("Причина отзыва подарка:")?.trim();
                                if (reason) return change("Отозвать подарок", description + "\n" + reason,
                                    "gift/revoke", { owner: Number(owner), grantId: r.grantId, reason });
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
                if (!god && !p.refunded && p.expires > Date.now() / 1000 && p.expires <= Date.now() / 1000 + 2592000 && p.hasSpend !== false && p.remaining < p.quota && p.compensations < 5 && /^[0-9a-f]{32}$/.test(p.id)) {
                    const credit = el("button", { type: "button", class: "btn", text: "Компенсация +1" });
                    credit.onclick = () => change("Компенсация +1",
                        `${p.plan || "—"} · ${date(p.created)} · ${p.price} ⭐\nОстаток: ${p.remaining} → ${p.remaining + 1}\nБаланс Stars не изменится.`,
                        `${p.id}/compensate`, { remaining: p.remaining, version: p.compensations });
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
