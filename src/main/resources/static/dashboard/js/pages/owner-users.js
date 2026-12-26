(function () {
    "use strict";
    const { fetchJson, onReady, createElement, setCountBadge, readPeriodFromUrl, formatBytes, formatDate, formatNumber } = window.Dashboard || {};
    if (!fetchJson) return;
    const el = createElement;
    let page = 0;
    let request = 0;
    let direction = "asc";
    let query = "";
    const clock = new Intl.DateTimeFormat("ru-RU", { dateStyle: "short", timeStyle: "short", timeZone: "Europe/Moscow" });
    function terms(user, labels) {
        const cell = el("td", { class: "access-terms" });
        const add = (text, urgent) => cell.append(el("div", { class: urgent ? "access-soon" : "access-term", text }));
        if (user.status === "god") add("God mode · бессрочно");
        if (user.lifetimeHistory) add("Вся история · бессрочно");
        if (user.status === "free") add("Бесплатный");
        for (const [label, end] of [["Подписка", user.paidUntil], ["Подарок", user.giftUntil], ["Компенсация", user.compensationUntil]]) {
            if (!end) continue;
            const soon = end * 1000 - Date.now() <= 72 * 3600000;
            add(label + " до " + clock.format(end * 1000) + (soon ? " · ≤ 3 дн." : ""), soon);
        }
        const status = user.status === "free" && user.compensationUntil ? "compensation" : user.status;
        // nextExpiry is the earliest of all rights, which may belong to a different badge.
        const end = { paid: user.paidUntil, gift: user.giftUntil, compensation: user.compensationUntil }[status];
        const soon = end && end * 1000 - Date.now() <= 72 * 3600000;
        const badge = el("span", {
            class: "access-badge access-badge--" + status + (soon ? " is-expiring" : ""),
            text: labels[status] || status,
        });
        if (end) {
            const expiry = new Date(end * 1000);
            badge.append(el("time", {
                datetime: expiry.toISOString(),
                text: expiry.toLocaleDateString(document.documentElement.lang,
                    {day: "2-digit", month: "2-digit", timeZone: "Europe/Moscow"}),
            }));
        }
        cell.append(badge);
        return cell;
    }
    function date(value) {
        return value == null ? "—" : new Date(value * 1000).toLocaleDateString(document.documentElement.lang);
    }
    function age(value) {
        if (value == null) return "—";
        return Math.max(0, Math.floor((Date.now() / 1000 - value) / 86400)) + " дн.";
    }
    async function load() {
        const currentRequest = ++request;
        const sort = document.getElementById("owner-sort").value;
        document.getElementById("owner-direction").textContent = direction === "asc" ? "↑" : "↓";
        document.querySelectorAll("[data-owner-sort]").forEach(header => {
            if (header.dataset.ownerSort === sort) header.setAttribute("aria-sort", direction === "asc" ? "ascending" : "descending");
            else header.removeAttribute("aria-sort");
        });
        const body = document.getElementById("owner-users");
        const note = document.getElementById("owner-metric-note");
        note.textContent = readPeriodFromUrl().period === "all" ? note.dataset.all : note.dataset.period;
        const previous = document.getElementById("owner-prev");
        const next = document.getElementById("owner-next");
        const retry = document.getElementById("owner-retry");
        retry.hidden = true;
        previous.disabled = next.disabled = true;
        try {
            const data = await fetchJson("/dashboard/api/stars/users", {
                page, size: 50, sort, direction, ...(query ? { q: query } : {}), ...readPeriodFromUrl()
            });
            if (currentRequest !== request) return;
            const headers = Array.from(document.querySelectorAll(".access-table th"), th => th.textContent);
            body.replaceChildren(...data.content.map(u => {
                const username = u.username ? "@" + u.username.replace(/^@+/, "") : "—";
                const href = `/dashboard/user/${encodeURIComponent(u.owner)}`;
                const id = `ID ${u.owner}`;
                const name = u.displayName || (u.username ? username : id);
                const link = el("a", { href, text: name, dir: "auto" });
                if (name === username || name === id) link.className = "access-identity";
                const more = el("button", { type: "button", class: "access-more", "aria-expanded": "false",
                    "aria-label": body.dataset.details + " · " + id });
                const identity = [u.username && name !== username ? username : null, name !== id ? id : null].filter(Boolean).join(" · ");
                const row = el("tr", null, el("td", null, link, identity && el("div", { class: "tec-caption", text: identity }), more),
                    terms(u, body.dataset), el("td", null, u.username ? el("a", { href, text: username }) : "—"),
                    el("td", { class: "telegram-user-cell" }, window.Dashboard.telegramAction({ username: u.username, botUserId: u.owner })),
                    el("td", { text: date(u.firstPurchase) }),
                    el("td", { text: age(u.firstPurchase) }), el("td", { text: String(u.renewals) }),
                    el("td", { text: formatNumber(u.totalExports) }), el("td", { text: formatNumber(u.totalMessages) }),
                    el("td", { text: formatBytes(u.totalBytes) }), el("td", { text: formatDate(u.lastSeen) }));
                more.onclick = () => {
                    const open = row.classList.toggle("show-stats");
                    more.setAttribute("aria-expanded", String(open));
                };
                headers.forEach((name, index) => row.children[index].dataset.label = name);
                return row;
            }));
            if (!data.content.length) body.append(el("tr", null, el("td", { colSpan: 11, text: "Нет пользователей" })));
            setCountBadge("users", data.totalElements);
            document.getElementById("owner-page").textContent = data.totalPages ? `${page + 1} / ${data.totalPages}` : "0 / 0";
            previous.disabled = page === 0;
            next.disabled = page + 1 >= data.totalPages;
        } catch {
            if (currentRequest !== request) return;
            body.replaceChildren(el("tr", null, el("td", { colSpan: 11 }, el("span", { role: "status", text: note.dataset.error }))));
            document.getElementById("owner-page").textContent = "";
            previous.disabled = page === 0;
            retry.hidden = false;
        }
    }
    function saveSort() {
        const url = new URL(window.location.href);
        url.searchParams.set("sort", document.getElementById("owner-sort").value);
        url.searchParams.set("direction", direction);
        if (query) url.searchParams.set("q", query);
        else url.searchParams.delete("q");
        window.history.replaceState(null, "", url);
    }
    onReady(() => {
        const saved = new URLSearchParams(window.location.search);
        const input = document.getElementById("owner-query");
        input.value = query = saved.get("q") || "";
        document.getElementById("owner-search").onsubmit = event => {
            event.preventDefault();
            query = input.value.trim();
            page = 0; saveSort(); load();
        };
        input.oninput = () => {
            if (!input.value && query) { query = ""; page = 0; saveSort(); load(); }
        };
        const select = document.getElementById("owner-sort");
        if ([...select.options].some(option => option.value === saved.get("sort"))) select.value = saved.get("sort");
        direction = saved.get("direction") === "desc" ? "desc" : "asc";
        document.getElementById("owner-retry").onclick = load;
        document.getElementById("owner-prev").onclick = () => { page--; load(); };
        document.getElementById("owner-next").onclick = () => { page++; load(); };
        document.querySelectorAll("[data-owner-sort]").forEach(header => {
            header.tabIndex = 0;
            const sort = () => {
                direction = select.value === header.dataset.ownerSort && direction === "asc" ? "desc" : "asc";
                select.value = header.dataset.ownerSort;
                saveSort(); page = 0; load();
            };
            header.onclick = sort;
            header.onkeydown = event => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); sort(); } };
        });
        document.getElementById("owner-sort").onchange = () => { if (select.value === "expiry") direction = "asc"; saveSort(); page = 0; load(); };
        document.getElementById("owner-direction").onclick = () => {
            direction = direction === "asc" ? "desc" : "asc";
            saveSort(); page = 0; load();
        };
        load();
    });
})();
