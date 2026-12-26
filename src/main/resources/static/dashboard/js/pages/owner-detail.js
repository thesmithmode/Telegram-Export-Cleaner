(function () {
    "use strict";
    const { fetchJson, fetchPost, onReady, createElement } = window.Dashboard || {};
    if (!fetchJson) return;
    const root = document.querySelector("[data-bot-user-id]");
    const section = document.getElementById("owner-detail");
    if (!root || !section) return;
    const el = createElement;
    const owner = root.dataset.botUserId;
    const date = value => value ? new Date(value * 1000).toLocaleString("ru-RU", { timeZone: "Europe/Moscow", dateStyle: "short", timeStyle: "short" }) + " МСК" : "—";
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
                if (content.inert) return;
                const revoke = endpoint === "gift/revoke";
                const answer = await window.confirmStarsAction(title, recipient + "\n" + details,
                    { requireReason: revoke, destructive: revoke });
                if (!answer) return;
                if (revoke) payload = { ...payload, reason: answer };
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
                    if (!status.textContent.startsWith("Ошибка")) status.textContent = "Готово · " + title + ". Данные обновлены.";
                } catch (error) {
                    status.textContent = endpoint === "gift"
                        ? "Выдача не подтверждена. Проверьте историю подарков перед новой выдачей."
                        : `Ошибка: ${error.message}`;
                } finally {
                    content.inert = false;
                    status.scrollIntoView?.({ block: "nearest" });
                }
            }
            const c = detail.counts;
            const god = detail.user.status === "god";
            const hasHistory = detail.historyAccess;
            const now = Date.now() / 1000;
            const timed = detail.user.historyUntil;
            const summary = end => end ? "До " + date(end) : "Последние 7 дней";
            function after(exclude) {
                if (god && exclude !== "god-mode") return "God mode · бессрочно";
                if (hasHistory && exclude !== "premium") return "Вся история · бессрочно";
                const remaining = rights.filter(r => r.status === "ACTIVE" &&
                    (r.source === "paid" || (r.temporaryPremium && r.grantId !== exclude)));
                return summary(remaining.reduce((end, r) => Math.max(end, r.expires), 0));
            }
            const ends = detail.user.nextExpiry;
            const kinds = [["Подписка", detail.user.paidUntil], ["Подарок", detail.user.giftUntil],
                ["Компенсация", detail.user.compensationUntil]].filter(([, end]) => end === ends).map(([title]) => title);
            const metric = (title, value, urgent = false) => el("div", { class: "access-metric" },
                el("span", { text: title }), el("strong", { class: urgent ? "access-soon" : "", text: value }));
            const sameEnd = !!ends && ends === timed && !god && !hasHistory;
            const urgent = !!ends && ends - now <= 259200;
            const overview = el("div", { class: "access-overview" },
                metric(sameEnd ? "Экспорт · " + kinds.join(", ") : "Экспорт",
                    god ? "God mode · бессрочно" : hasHistory ? "Вся история · бессрочно"
                    : timed ? "Вся история до " + date(timed) : "Последние 7 дней", sameEnd && urgent),
                metric("ИИ", god ? "Безлимит" : account.remainingCredits + " ток. · бесплатно " + account.remainingFree));
            if (ends && !sameEnd) {
                overview.append(metric(kinds.join(", "), "До " + date(ends), urgent));
            }
            status.textContent = "";
            const controls = el("div", { class: "access-grid" });
            function action(label, endpoint, enabled) {
                const button = el("button", { type: "button", class: "btn", text: label });
                const scope = endpoint === "god-mode" ? "Безлимитные пересказы и экспорт"
                    : "Вся история экспорта. Баланс токенов не меняется.";
                const effect = enabled ? "Бессрочно, до ручного отзыва." : "Экспорт после отзыва: " + after(endpoint);
                button.onclick = () => change(label, scope + "\n" + effect + "\nБот не отправит уведомление.", endpoint, { owner: Number(owner), enabled });
                controls.append(el("div", { class: "access-card" },
                    el("span", { text: scope }), button));
            }
            action(hasHistory ? "Отозвать всю историю" : "Выдать всю историю", "premium", !hasHistory);
            if (detail.modernRights) action(god ? "Отозвать God mode" : "Выдать God mode", "god-mode", !god);
            const form = el("form");
            const select = el("select", { required: true, "aria-label": "Тариф подарка" });
            for (const plan of plans.filter(p => p.id !== "free")) {
                select.append(el("option", { value: plan.id, text: plan.id }));
            }
            const quota = el("input", { type: "number", min: 1, max: 10000, required: true, placeholder: "0–10 000", "aria-label": "Токены" });
            const days = el("input", { type: "number", min: 1, max: 3650, required: true, placeholder: "1–3650", "aria-label": "Дней" });
            const reason = el("input", { type: "text", maxLength: 500, required: true, placeholder: "Для журнала", "aria-label": "Причина" });
            const history = el("input", { type: "checkbox", checked: true });
            history.disabled = !detail.modernRights;
            const submit = el("button", { type: "submit", class: "btn btn--primary", text: "Выдать премиум" });
            const preview = el("p", { role: "status", class: "access-preview" });
            const proportional = el("input", { type: "checkbox" });
            const field = (name, input) => el("label", { class: "access-field" }, el("span", { text: name }), input);
            const choices = [];
            const deadline = count => date(Math.floor(Date.now() / 1000) + count * 86400);
            function recalculate() {
                const count = Number(days.value);
                const valid = Number.isInteger(count) && count >= 1 && count <= 3650;
                for (const [n, quick] of choices) quick.setAttribute("aria-pressed", String(count === n));
                const plan = plans.find(p => p.id === select.value);
                quota.min = history.checked ? 0 : 1;
                quota.readOnly = !!proportional.checked;
                if (proportional.checked) quota.value = valid && plan ? Math.ceil(plan.quota * count / 30) : "";
                submit.textContent = history.checked ? "Выдать премиум" : "Выдать токены";
                preview.textContent = valid ? "Примерно до " + deadline(count) +
                    (Number(quota.value) > 10000 ? " · Превышен лимит в 10 000 токенов" : "")
                    : "";
            }
            let manualQuota;
            proportional.onchange = () => {
                if (proportional.checked) manualQuota = quota.value;
                else if (manualQuota !== undefined && manualQuota !== "") quota.value = manualQuota;
                recalculate();
            };
            days.oninput = quota.oninput = history.onchange = select.onchange = recalculate;
            const presets = el("div", { class: "access-presets" });
            for (const n of [1, 3, 7, 14, 30]) {
                const quick = el("button", { type: "button", text: n + " дн." });
                quick.onclick = () => { days.value = String(n); recalculate(); };
                choices.push([n, quick]);
                presets.append(quick);
            }
            recalculate();
            form.append(field("Дней", days), presets, field("Тариф", select), field("Токены ИИ", quota),
                field("Причина", reason),
                el("label", null, history, document.createTextNode(" Вся история")),
                el("label", null, proportional, document.createTextNode(" Токены по дням")),
                el("div", { class: "access-submit" }, preview, submit));
            // One intent per displayed form, even if the response is lost and the owner retries.
            const giftKey = window.crypto?.getRandomValues
                ? Array.from(window.crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2, "0")).join("")
                : null;
            form.onsubmit = event => {
                event.preventDefault();
                if (Number(quota.value) > 10000) {
                    status.textContent = "Укажите до 10 000 токенов вручную или уменьшите срок.";
                    return;
                }
                if (!giftKey) {
                    status.textContent = "Не удалось создать номер операции. Обновите браузер перед выдачей подарка.";
                    return;
                }
                const gift = { owner: Number(owner), planId: select.value, quota: Number(quota.value), days: Number(days.value),
                    reason: reason.value.trim(), fullHistory: history.checked };
                return change(gift.fullHistory ? "Выдать премиум" : "Выдать токены", `${gift.planId} · Токенов: ${gift.quota} · Дней: ${gift.days}\n`
                    + `Ориентировочно до ${deadline(gift.days)}\nВся история: ${gift.fullHistory ? "да" : "нет"}\n${gift.reason}\nБот не отправит уведомление.`, "gift", gift, { idempotencyKey: giftKey });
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
            const mode = label => el("button", { type: "button", text: label });
            const timedMode = mode("На срок"), permanentMode = mode("Бессрочно");
            function selectMode(permanent) {
                timedMode.setAttribute("aria-pressed", String(!permanent));
                permanentMode.setAttribute("aria-pressed", String(permanent));
                form.hidden = permanent;
                controls.hidden = !permanent;
            }
            timedMode.onclick = () => selectMode(false);
            permanentMode.onclick = () => selectMode(true);
            selectMode(false);
            const grant = el("div", { class: "access-card", id: "access-grant" },
                el("div", { class: "access-heading" }, el("h3", { text: "Премиум" }),
                    el("div", { class: "access-mode", role: "group", "aria-label": "Срок доступа" }, timedMode, permanentMode)),
                form, controls);
            const fold = (label, ...items) => el("details", { class: "access-card" }, el("summary", { text: label }), ...items);
            const children = [overview, grant, fold("Персональный лимит", personal)];
            const shortcut = document.getElementById("open-balances");
            shortcut.hidden = god;
            shortcut.onclick = null;
            const ledger = [el("p", { text: `Первые покупки · ${c.firstPurchases}   Повторные · ${c.repeatPurchases}   Продления · ${c.renewals}   Подарки · ${c.gifts}` })];
            if (c.unknownPayments) ledger.push(el("p", { text: `Платежи без данных о договоре: ${c.unknownPayments}` }));
            if (!god) {
                const balances = fold("Доступ и остатки · " + rights.length);
                balances.id = "owner-balances";
                shortcut.onclick = () => {
                    balances.open = true;
                    balances.querySelector("summary").focus({preventScroll: true});
                    balances.scrollIntoView({block: "start"});
                };
                const freeEnabled = plans.some(p => p.id === "free" && p.enabled);
                for (const r of rights) {
                    const source = { free: "Бесплатный", paid: "Покупка", gift: "Подарок", compensation: "Компенсация", premium: "Вся история" }[r.source] || r.source;
                    const unavailable = (r.source === "free" && !freeEnabled) ||
                        (account.legacyBlocksOtherCredits && (r.source === "gift" || r.source === "compensation" || (r.source === "paid" && r.planId !== "legacy")));
                    const state = r.status === "QUEUED" ? "запланировано" : unavailable ? "сейчас недоступен" :
                        !r.quota ? "без токенов" : r.remaining ? "доступен" : "токены закончились";
                    const description = r.source === "premium" ? "Вся история · бессрочно" :
                        `${source}${r.orderRef ? " #" + r.orderRef.slice(0, 8) : ""} · ${r.planId} · ${r.remaining} / ${r.quota} · ${state}${r.expires ? ` · до ${date(r.expires)}` : ""}${r.source === "gift" ? ` · полная история: ${r.temporaryPremium ? "да" : "нет"}` : ""}`;
                    const entry = el("div", { class: "access-card" }, el("p", { text: description }));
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
                        entry.append(el("details", null, el("summary", { text: "Изменить остаток" }), edit));
                        if (r.source === "gift" && r.grantId) {
                            const revoke = el("button", { type: "button", class: "btn", text: "Отозвать подарок" });
                            revoke.onclick = () => change("Отозвать подарок",
                                description + "\nЭкспорт после отзыва: " + after(r.grantId),
                                "gift/revoke", { owner: Number(owner), grantId: r.grantId });
                            entry.append(revoke);
                        }
                    }
                    balances.append(entry);
                }
                children.push(balances);
                ledger.push(el("p", { text: `Потрачено: ${c.spent} · Бесплатно: ${c.freeSpent}` }));
            }
            if (c.unknownPayments) ledger.push(el("p", { text: "У старых заказов возможна дата счёта вместо даты оплаты." }));
            const purchases = el("div", null, el("h3", { text: "Покупки" }));
            for (const p of detail.purchases) {
                const row = el("div", null, el("p", { text: `${date(p.created)} · ${{ purchase: "покупка", renewal: "автопродление", unknown: "тип неизвестен" }[p.kind]} · ${p.plan || "—"} · ${p.price} ⭐ · ${p.refunded ? "возврат" : !p.expires ? "срок неизвестен" : p.expires <= now ? "срок истёк" : p.expires > now + 2592000 ? "запланировано" : "действует"} · до ${date(p.expires)}${god ? "" : ` · ${p.remaining} / ${p.quota}`}` }));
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
            ledger.push(purchases);
            ledger.push(list("Подарки", detail.gifts.map(g =>
                `${g.plan} · до ${date(g.expires)} · ${g.revoked ? "отозван" : g.expires <= now ? "истёк" : "действует"} · полная история: ${g.fullHistory ? "да" : "нет"}${god ? "" : ` · ${g.remaining} / ${g.quota}`}`)));
            if (!god) ledger.push(list("Компенсации", detail.compensations.map(g =>
                `${g.remaining} / ${g.quota} · до ${date(g.expires)} · ${g.revoked ? "отозвана" : g.expires <= now ? "истекла" : "действует"}`)));
            if (!god) ledger.push(list("Последние операции", usage.content.map(u =>
                `${date(u.created)} · ${u.kind} · ${u.planId} · ${u.delta}`)));
            if (usage.totalElements > usage.content.length) ledger.push(el("p", { text: `Показаны последние ${usage.content.length} операций из ${usage.totalElements}.` }));
            children.push(fold("Покупки, подарки и операции", ...ledger));
            content.replaceChildren(...children);
        } catch (error) { status.textContent = `Ошибка загрузки: ${error.message}`; }
    }
    onReady(load);
})();
