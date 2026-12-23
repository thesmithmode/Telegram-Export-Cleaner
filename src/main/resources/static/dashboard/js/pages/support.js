(function () {
    "use strict";
    const get = name => document.getElementById("support-" + name);
    const dialog = document.getElementById("support");
    if (!dialog) return;
    const owner = document.querySelector("[data-bot-user-id]").dataset.botUserId;
    const path = "/dashboard/api/stars/users/" + encodeURIComponent(owner) + "/messages";
    const body = get("body"), next = get("next"), edit = get("edit"), result = get("result");
    const list = get("list"), more = get("more"), info = get("info");
    const statuses = {
        SENT: "Отправлено", UNREACHABLE: "Пользователь недоступен для бота",
        REJECTED: "Telegram отклонил сообщение", RECEIVED: "Получено",
        UNKNOWN: "Отправка не подтверждена. Проверьте историю перед повторной отправкой."
    };
    const sources = { user: "Пользователь", dashboard: "Вы из панели", telegram: "Вы из Telegram",
        incident: "Вы из отчёта" };
    let draft, busy = false, cursor, generation = 0;

    async function history(before) {
        const current = ++generation;
        if (!before) list.replaceChildren();
        more.hidden = true;
        info.textContent = "Загрузка…";
        try {
            const rows = await window.Dashboard.fetchJson(path, before ? { before } : {});
            if (current !== generation) return;
            for (const row of rows) {
                const item = document.createElement("article");
                const meta = document.createElement("small");
                const content = document.createElement("p");
                const source = sources[row.source] + (row.report ? " №" + row.report : "");
                meta.textContent = [source, new Date(row.created * 1000).toLocaleString("ru-RU"),
                    statuses[row.status]].join(" · ");
                content.textContent = row.text;
                item.append(meta, content);
                list.append(item);
                cursor = row.id;
            }
            more.hidden = rows.length < 50;
            info.textContent = list.childElementCount ? "" : "Сообщений пока нет";
        } catch {
            if (current === generation) info.textContent = "Не удалось загрузить историю. Нажмите «Обновить».";
        }
    }

    function render() {
        body.readOnly = busy || !!draft;
        edit.hidden = !draft || busy;
        next.disabled = busy || !body.value.trim();
        get("close").disabled = busy;
        get("count").textContent = body.value.length + " / 4096";
        next.textContent = busy ? "Отправляем…" : draft ? "Отправить" : "Проверить";
    }
    function open(focus) {
        const identity = document.getElementById("user-identity").textContent.trim();
        const name = identity === owner ? "" : identity.replace(/(?:^| · )ID [0-9]+$/, "");
        get("target").textContent = [name, "Telegram ID " + owner].filter(Boolean).join(" · ");
        body.value = "";
        draft = null;
        result.textContent = "";
        render();
        dialog.showModal();
        get(focus).focus();
        history();
    }
    get("open").onclick = () => open("body");
    get("history").onclick = () => open("refresh");
    get("refresh").onclick = () => history();
    more.onclick = () => history(cursor);
    get("close").onclick = () => dialog.close();
    dialog.oncancel = event => { if (busy) event.preventDefault(); };
    dialog.onclose = () => {
        generation++;
        body.value = "";
        draft = null;
        list.replaceChildren();
    };
    body.oninput = () => { result.textContent = ""; render(); };
    edit.onclick = () => {
        draft = null;
        result.textContent = "";
        render();
        body.focus();
    };
    next.onclick = async event => {
        if (event.detail > 1) return;
        if (busy || !body.value.trim()) return;
        if (!draft) {
            draft = { requestId: crypto.randomUUID(), text: body.value };
            result.textContent = "Проверьте текст и получателя. Отправить от имени бота пользователю " +
                get("target").textContent + "?";
            render();
            edit.focus();
            return;
        }
        busy = true;
        render();
        try {
            const res = await window.Dashboard.fetchPost(path, draft);
            if (res.status === 400 || res.status === 404 || res.status === 503) {
                result.textContent = "Не отправлено. Проверьте получателя, текст и доступность бота.";
            } else {
                if (!res.ok) throw new Error();
                const status = (await res.json()).status;
                result.textContent = statuses[status] || statuses.UNKNOWN;
                body.value = "";
            }
        } catch {
            result.textContent = statuses.UNKNOWN;
            body.value = "";
        } finally {
            draft = null;
            busy = false;
            render();
            history();
        }
    };
})();
