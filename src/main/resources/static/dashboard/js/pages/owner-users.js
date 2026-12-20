(function () {
    "use strict";
    const { fetchJson, onReady, createElement, setCountBadge, readPeriodFromUrl, formatBytes, formatDate, formatNumber } = window.Dashboard || {};
    if (!fetchJson) return;
    const el = createElement;
    let page = 0;
    let request = 0;
    let direction = "asc";
    const labels = { paid: "Подписка", gift: "Подарок", history: "Вся история", god: "God mode", free: "Бесплатный" };
    function date(value) {
        return value == null ? "—" : new Date(value * 1000).toLocaleDateString(document.documentElement.lang);
    }
    function age(value) {
        if (value == null) return "—";
        return Math.max(0, Math.floor((Date.now() / 1000 - value) / 86400)) + " дн.";
    }
    async function load() {
        const currentRequest = ++request;
        const body = document.getElementById("owner-users");
        const note = document.getElementById("owner-metric-note");
        note.textContent = readPeriodFromUrl().period === "all" ? note.dataset.all : note.dataset.period;
        const previous = document.getElementById("owner-prev");
        const next = document.getElementById("owner-next");
        previous.disabled = next.disabled = true;
        try {
            const data = await fetchJson("/dashboard/api/stars/users", {
                page, size: 50, sort: document.getElementById("owner-sort").value, direction, ...readPeriodFromUrl()
            });
            if (currentRequest !== request) return;
            body.replaceChildren(...data.content.map(u => {
                const username = u.username ? "@" + u.username.replace(/^@+/, "") : "—";
                const name = u.displayName || (u.username ? username : "Пользователь");
                const link = el("a", { href: `/dashboard/user/${encodeURIComponent(u.owner)}`, text: name });
                return el("tr", null, el("td", null, link, el("div", { text: `ID ${u.owner}` })),
                    el("td", { text: u.displayName ? username : "—" }),
                    el("td", { class: "telegram-user-cell" }, window.Dashboard.telegramAction({ username: u.username, botUserId: u.owner })),
                    el("td", { text: labels[u.status] || u.status }), el("td", { text: date(u.firstPurchase) }),
                    el("td", { text: age(u.firstPurchase) }), el("td", { text: String(u.renewals) }),
                    el("td", { text: formatNumber(u.totalExports) }), el("td", { text: formatNumber(u.totalMessages) }),
                    el("td", { text: formatBytes(u.totalBytes) }), el("td", { text: formatDate(u.lastSeen) }));
            }));
            if (!data.content.length) body.append(el("tr", null, el("td", { colSpan: 11, text: "Нет пользователей" })));
            setCountBadge("users", data.totalElements);
            document.getElementById("owner-page").textContent = data.totalPages ? `${page + 1} / ${data.totalPages}` : "0 / 0";
            previous.disabled = page === 0;
            next.disabled = page + 1 >= data.totalPages;
        } catch (error) {
            if (currentRequest !== request) return;
            body.replaceChildren(el("tr", null, el("td", { colSpan: 11, text: `Ошибка загрузки: ${error.message}` })));
        }
    }
    function saveSort() {
        const url = new URL(window.location.href);
        url.searchParams.set("sort", document.getElementById("owner-sort").value);
        url.searchParams.set("direction", direction);
        window.history.replaceState(null, "", url);
    }
    onReady(() => {
        const saved = new URLSearchParams(window.location.search);
        const select = document.getElementById("owner-sort");
        if ([...select.options].some(option => option.value === saved.get("sort"))) select.value = saved.get("sort");
        direction = saved.get("direction") === "desc" ? "desc" : "asc";
        document.getElementById("owner-direction").textContent = direction === "asc" ? "↑" : "↓";
        document.getElementById("owner-prev").onclick = () => { page--; load(); };
        document.getElementById("owner-next").onclick = () => { page++; load(); };
        document.querySelectorAll("[data-owner-sort]").forEach(header => {
            header.tabIndex = 0;
            const sort = () => {
                const select = document.getElementById("owner-sort");
                direction = select.value === header.dataset.ownerSort && direction === "asc" ? "desc" : "asc";
                select.value = header.dataset.ownerSort;
                document.getElementById("owner-direction").textContent = direction === "asc" ? "↑" : "↓";
                document.querySelectorAll("[data-owner-sort]").forEach(h => h.removeAttribute("aria-sort"));
                header.setAttribute("aria-sort", direction === "asc" ? "ascending" : "descending");
                saveSort(); page = 0; load();
            };
            header.onclick = sort;
            header.onkeydown = event => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); sort(); } };
        });
        document.getElementById("owner-sort").onchange = () => { saveSort(); page = 0; load(); };
        document.getElementById("owner-direction").onclick = event => {
            direction = direction === "asc" ? "desc" : "asc";
            event.currentTarget.textContent = direction === "asc" ? "↑" : "↓";
            saveSort(); page = 0; load();
        };
        load();
    });
})();
