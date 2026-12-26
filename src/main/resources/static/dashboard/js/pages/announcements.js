(function () {
    "use strict";
    const dialog = document.getElementById("news");
    if (!dialog) return;
    const get = key => document.getElementById("news-" + key);
    const api = "/dashboard/api/announcements";
    const body = get("body"), check = get("check"), result = get("result"), list = get("list");
    let preview = null, busy = false, version = 0;

    function render() {
        body.readOnly = busy || !!preview;
        body.hidden = !!preview;
        get("count").textContent = body.value.length + " / 4096";
        get("preview").hidden = !!preview;
        get("preview").disabled = busy || !body.value.trim();
        get("confirm").hidden = !preview;
        get("edit").disabled = get("close").disabled = check.disabled = busy;
        get("send").disabled = busy || !preview?.total || !check.checked;
    }

    function reset(clear) {
        preview = null;
        check.checked = false;
        get("copy").textContent = "";
        if (clear) body.value = "";
        render();
    }

    async function post(suffix, data) {
        const res = await window.Dashboard.fetchPost(api + suffix, data);
        if (!res.ok || res.redirected) throw new Error(String(res.status));
        return res;
    }

    async function history() {
        const current = ++version;
        try {
            const rows = await window.Dashboard.fetchJson(api);
            if (current !== version) return;
            list.textContent = rows.length ? "" : "Рассылок пока нет";
            for (const row of rows) {
                const item = document.createElement("article");
                const meta = document.createElement("small");
                const details = document.createElement("details");
                const heading = document.createElement("summary");
                const content = document.createElement("p");
                heading.textContent = new Date(row.started * 1000).toLocaleString("ru-RU") + " · " +
                    (row.cancelled ? "Остановлена" : row.queued ? "В очереди" : "Обработана");
                content.textContent = row.text;
                details.append(heading, content);
                meta.textContent = ["Всего " + row.total, "Отправлено " + row.sent, "Отклонено " + row.rejected,
                    "Без подтверждения " + row.unknown, (row.cancelled ? "Отменено " : "Осталось ") + row.queued].join(" · ");
                item.append(details, meta);
                if (row.queued && !row.cancelled) {
                    if (row.pauseUntil * 1000 > Date.now()) {
                        const wait = document.createElement("p");
                        wait.textContent = "Пауза Telegram до " + new Date(row.pauseUntil * 1000).toLocaleTimeString("ru-RU");
                        item.append(wait);
                    }
                    const stop = document.createElement("button");
                    stop.type = "button";
                    stop.className = "btn btn--danger";
                    stop.textContent = "Остановить рассылку";
                    stop.onclick = async () => {
                        if (stop.disabled) return;
                        stop.disabled = true;
                        try {
                            const confirmed = await window.confirmStarsAction(stop.textContent,
                                "Оставшиеся отправки будут отменены · " + row.queued + "\n" + row.text,
                                { destructive: true });
                            if (!confirmed) return;
                            await post("/" + row.id + "/cancel");
                            result.textContent = "Рассылка остановлена.";
                        } catch {
                            result.textContent = "Остановка не подтверждена. Проверьте статус.";
                        } finally {
                            stop.disabled = false;
                        }
                        await history();
                    };
                    item.append(document.createElement("br"), stop);
                }
                list.append(item);
            }
        } catch {
            if (current === version) list.textContent = "Не удалось загрузить историю";
        }
    }

    get("open").onclick = () => {
        reset(true);
        result.textContent = "";
        dialog.showModal();
        body.focus();
        history();
    };
    get("close").onclick = () => dialog.close();
    dialog.oncancel = event => { if (busy) event.preventDefault(); };
    dialog.onclose = () => { version++; list.replaceChildren(); reset(true); };
    get("refresh").onclick = history;
    check.onchange = render;
    body.oninput = () => { result.textContent = ""; render(); };
    get("edit").onclick = () => { reset(false); body.focus(); };
    get("preview").onclick = async () => {
        if (busy || preview || !body.value.trim()) return;
        busy = true;
        render();
        try {
            preview = await (await post("/preview", { text: body.value })).json();
            get("copy").textContent = preview.text;
            get("audience").textContent = "Подтверждаю отправку. Получателей — " + preview.total;
            result.textContent = preview.total ? "Список зафиксирован на 10 минут." : "Нет получателей.";
        } catch {
            result.textContent = "Не удалось подготовить объявление. Проверьте текст.";
        } finally { busy = false; render(); }
    };
    get("send").onclick = async () => {
        if (busy || !preview?.total || !check.checked) return;
        busy = true;
        render();
        try {
            await post("/" + preview.id + "/start");
            result.textContent = "Объявление поставлено в очередь. Нажмите «Обновить», чтобы проверить доставку.";
            reset(true);
        } catch (error) {
            result.textContent = error.message === "409"
                ? "Есть активная рассылка или подтверждение устарело. Проверьте историю."
                : "Запуск не подтверждён. Проверьте историю перед повтором.";
            reset(false);
        } finally { busy = false; render(); history(); }
    };
})();
