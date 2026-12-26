(function () {
    "use strict";

    const { fetchJson, chatLabel, formatNumber, formatBytes, formatDate,
            setCountBadge, initSortableTable, onReady } = window.Dashboard || {};
    if (!fetchJson) { return; }

    const STATUS_CLASS = {
        completed: "status-chip--completed",
        failed: "status-chip--failed",
        processing: "status-chip--processing",
        queued: "status-chip--queued",
        cancelled: "status-chip--cancelled",
    };

    function el(tag, props, ...children) {
        const node = document.createElement(tag);
        if (props) {
            for (const [k, v] of Object.entries(props)) {
                if (k === "text") { node.textContent = v; }
                else if (k === "class") { node.className = v; }
                else if (k === "colSpan") { node.colSpan = v; }
                else { node.setAttribute(k, v); }
            }
        }
        for (const c of children) {
            if (c == null || c === false) continue;
            node.appendChild(typeof c === "string" ? document.createTextNode(c) : c);
        }
        return node;
    }

    function chip(status) {
        const code = String(status ?? "");
        const key = code.toLowerCase();
        const cls = STATUS_CLASS[key] || "";
        const label = Array.from(document.getElementById("status-filter")?.options || [])
            .find(option => key && option.value === key)?.textContent;
        return el("span", { class: `status-chip ${cls}`, text: label || code, title: code });
    }

    function userCell(e) {
        const id = String(e.botUserId ?? "");
        const valid = /^[1-9]\d*$/.test(id) && Number.isSafeInteger(Number(id));
        const username = String(e.username || "").replace(/^@+/, "");
        const text = username ? "@" + username : e.displayName || (valid ? id : "—");
        return el("td", null, valid
            ? el("a", { href: "/dashboard/user/" + id, text, dir: "auto" })
            : el("span", { text, dir: "auto" }));
    }

    function chatCell(e) {
        if (e.chatTitle) return el("td", { text: chatLabel(e) });
        if (e.canonicalChatId) return el("td", null, el("code", { text: chatLabel(e) }));
        return el("td", { text: "—" });
    }

    function row(e) {
        return el("tr", null,
            userCell(e),
            chatCell(e),
            el("td", null, chip(e.status)),
            el("td", { text: formatNumber(e.messagesCount) }),
            el("td", { text: formatBytes(e.bytesCount) }),
            el("td", { text: formatDate(e.startedAt) }));
    }

    function emptyRow(text) {
        return el("tr", null,
            el("td", { colSpan: 6, class: "dashboard-table-note", role: "status", text }));
    }

    function render(tbody, rows) {
        tbody.replaceChildren(...(rows.length ? rows.map(row) : [emptyRow(tbody.dataset.empty)]));
    }

    function sortValue(e, key) {
        if (key === "user") { return e.username || e.displayName || String(e.botUserId || ""); }
        if (key === "chat") { return chatLabel(e); }
        return e[key];
    }

    let _loadAbort = null;

    async function load(status) {
        if (_loadAbort) { _loadAbort.abort(); }
        _loadAbort = new AbortController();
        const signal = _loadAbort.signal;
        const tbody = document.getElementById("events-tbody");
        if (!tbody) { return; }
        const retry = document.getElementById("events-retry");
        if (retry) retry.hidden = true;
        setCountBadge("events", null);
        tbody.replaceChildren(emptyRow(tbody.dataset.loading));
        const params = { limit: 100 };
        if (status) { params.status = status; }
        try {
            const events = await fetchJson("/dashboard/api/stats/recent", params, signal);
            if (signal.aborted) return;
            render(tbody, events);
            setCountBadge("events", events.length);
            if (initSortableTable) {
                initSortableTable(document.getElementById("events-table"), {
                    rows: events, signal,
                    rerender: (sorted) => render(tbody, sorted),
                    getValue: sortValue,
                });
            }
        } catch (e) {
            if (signal.aborted || e.name === "AbortError") return;
            if (retry) retry.hidden = false;
            tbody.replaceChildren(el("tr", null,
                el("td", { colSpan: 6, class: "dashboard-text-danger", role: "status", text: tbody.dataset.error })));
        }
    }

    function init() {
        const select = document.getElementById("status-filter");
        if (select) {
            select.addEventListener("change", () => load(select.value));
        }
        const retry = document.getElementById("events-retry");
        retry?.addEventListener("click", () => { if (!retry.hidden) load(select?.value || ""); });
        load(select?.value || "");
    }

    onReady(init);
})();
