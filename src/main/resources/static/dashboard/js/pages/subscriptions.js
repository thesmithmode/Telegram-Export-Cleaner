/**
 * subscriptions.js — страница /dashboard/subscriptions.
 * Загружает список подписок, рендерит таблицу, обрабатывает форму создания,
 * и действия pause/resume/delete через /dashboard/api/subscriptions/*.
 *
 * XSS-защита: все пользовательские данные вставляются через textContent/
 * setAttribute, никогда через innerHTML напрямую.
 */
(function () {
    "use strict";

    const { fetchJson, setCountBadge, initSortableTable, onReady } = window.Dashboard || {};
    if (!fetchJson) { return; }

    const csrfToken  = document.querySelector('meta[name="_csrf"]')?.content;
    const csrfHeader = document.querySelector('meta[name="_csrf_header"]')?.content;

    // i18n-строки из data-атрибутов, чтобы не дублировать переводы в JS
    const i18nEl = document.getElementById("subs-i18n");
    const I18N = {
        empty:          i18nEl?.dataset.empty         || "Подписок нет",
        stale:          i18nEl?.dataset.stale || "Расписание изменено или удалено.",
        conflict:       i18nEl?.dataset.conflict       || "Достигнут лимит активных расписаний",
        firstRun:       i18nEl?.dataset.firstRun       || "Ожидается первый запуск",
        inProgress:     i18nEl?.dataset.inProgress     || "Выполняется…",
        statusActive:   i18nEl?.dataset.statusActive   || "Активна",
        statusPaused:   i18nEl?.dataset.statusPaused   || "Приостановлена",
        statusArchived: i18nEl?.dataset.statusArchived || "Архивирована",
        pause:          i18nEl?.dataset.actionPause    || "Пауза",
        resume:         i18nEl?.dataset.actionResume   || "Возобновить",
        irreversible:   i18nEl?.dataset.irreversible   || "Это действие нельзя отменить.",
        delete:         i18nEl?.dataset.actionDelete   || "Удалить",
        period1d:       i18nEl?.dataset["period-1d"]  || "Every day",
        period2d:       i18nEl?.dataset["period-2d"]  || "Every 2 days",
        period3d:       i18nEl?.dataset["period-3d"]  || "Every 3 days",
        period7d:       i18nEl?.dataset["period-7d"]  || "Every week",
    };

    const PAGE_ROOT = document.querySelector(".subscriptions-page");
    const ROLE      = PAGE_ROOT?.dataset.role || "";

    // ── Helpers ────────────────────────────────────────────────────────────────

    /**
     * Конвертирует ISO-строку Instant в МСК (UTC+3) и возвращает HH:mm.
     * Если строка пустая/null — возвращает "—".
     */
    function formatMsk(instant) {
        if (!instant) { return "—"; }
        const d = new Date(instant);
        if (Number.isNaN(d.getTime())) { return "—"; }
        return d.toLocaleTimeString("ru-RU", {
            hour: "2-digit",
            minute: "2-digit",
            timeZone: "Europe/Moscow",
        });
    }

    /**
     * Возвращает дату в МСК: "дд.мм.гггг ЧЧ:мм".
     */
    function formatDateMsk(instant) {
        if (!instant) { return "—"; }
        const d = new Date(instant);
        if (Number.isNaN(d.getTime())) { return "—"; }
        return d.toLocaleString("ru-RU", {
            year: "numeric", month: "2-digit", day: "2-digit",
            hour: "2-digit", minute: "2-digit",
            timeZone: "Europe/Moscow",
        });
    }

    /**
     * Вычисляет следующий запуск локально в браузере.
     * Как в SubscriptionScheduler, считаем от времени старта, независимо от задержки доставки.
     * Для старых строк без времени запуска используем последнее известное событие.
     */
    const MAX_JOB_MS = 4 * 60 * 60 * 1000; // 4 часа — максимальная длительность экспорта

    function computeNextRun(sub) {
        if (sub.status !== "ACTIVE") return "—";
        const minute = 60 * 1000;
        const tick = 5 * minute;
        if (sub.restoreRunAt) {
            const earliest = Math.max(Date.parse(sub.restoreRunAt), Date.now());
            return formatDateMsk(Math.ceil(earliest / tick) * tick);
        }
        const success = sub.lastSuccessAt ? new Date(sub.lastSuccessAt).getTime() : null;
        const run     = sub.lastRunAt     ? new Date(sub.lastRunAt).getTime()     : null;
        const failure = sub.lastFailureAt ? new Date(sub.lastFailureAt).getTime() : null;

        // Отозванный запуск остаётся якорем расписания, но больше не выполняется.
        // Запуск начат, но terminal-событие не пришло → "Выполняется…"
        // Таймаут 4ч: если lastRunAt слишком давно — terminal событие потеряно, не зависаем.
        if (!sub.dispatchRevoked && run && (!success || run > success) && (!failure || run > failure)
                && (Date.now() - run) < MAX_JOB_MS) {
            return I18N.inProgress;
        }

        const anchor = run || Math.max(success || 0, failure || 0);
        if (!anchor) { return I18N.firstRun; }

        // Match the five-minute polling cadence and the overnight window.
        const scheduled = anchor + sub.periodHours * 60 * minute;
        const earliest = scheduled - tick;
        const next = Math.ceil(Math.max(earliest, Date.now()) / tick) * tick;
        const [hour, min] = sub.desiredTimeMsk.split(":").map(Number);
        const desired = hour * 60 + min;
        const start = (desired + 1440 - 5) % 1440;
        if (start > desired) {
            // A 00:00–00:04 recurring slot opens on the previous Moscow date.
            // Once open, an overdue run can catch up at the very next poll, even at noon.
            const [sh, sm] = formatMsk(scheduled).split(":").map(Number);
            const minutesSinceOpening = (sh * 60 + sm - start + 1440) % 1440;
            const opening = scheduled - (scheduled % minute) - minutesSinceOpening * minute;
            return formatDateMsk(Math.max(next, Math.ceil(opening / tick) * tick));
        }
        const end = (desired + 360) % 1440;
        const [h, m] = formatMsk(next).split(":").map(Number);
        const current = h * 60 + m;
        const open = start > end ? current >= start || current < end : current >= start;
        const wait = open ? 0 : (start - current + 1440) % 1440;
        return formatDateMsk(next + Math.ceil(wait / 5) * tick);
    }

    function statusInfo(status) {
        if (status === "ACTIVE")   { return { label: I18N.statusActive,   cls: "status-chip--completed" }; }
        if (status === "PAUSED")   { return { label: I18N.statusPaused,   cls: "status-chip--queued" }; }
        if (status === "ARCHIVED") { return { label: I18N.statusArchived, cls: "status-chip--cancelled" }; }
        return { label: status || "", cls: "" };
    }

    function periodLabel(hours) {
        if (hours === 24)  { return I18N.period1d; }
        if (hours === 48)  { return I18N.period2d; }
        if (hours === 72)  { return I18N.period3d; }
        if (hours === 168) { return I18N.period7d; }
        return `${hours}h`;
    }

    /** Создаёт кнопку действия через DOM API (без innerHTML, без XSS). */
    function makeActionBtn(label, cssClass, onClick) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = cssClass;
        btn.textContent = label;
        btn.addEventListener("click", onClick);
        return btn;
    }

    /** Создаёт TD с текстом (XSS-safe через textContent). */
    function td(text) {
        const cell = document.createElement("td");
        cell.textContent = text == null ? "—" : String(text);
        return cell;
    }

    // A sort or a polling response can replace the row while confirmation is open.
    const pendingActions = new Set();
    const actionCells = new Map();
    function syncActions(id) {
        for (const button of actionCells.get(id)?.children || []) {
            button.disabled = pendingActions.has(id);
        }
    }

    /** Строит строку таблицы через DOM API. */
    function buildRow(sub) {
        const tr = document.createElement("tr");

        tr.appendChild(td(sub.userDisplay || sub.botUserId || "—"));
        tr.appendChild(td(sub.chatDisplay || sub.chatRefId));
        tr.appendChild(td(periodLabel(sub.periodHours)));
        tr.appendChild(td(sub.desiredTimeMsk || "—"));
        tr.appendChild(td(formatDateMsk(sub.sinceDate)));

        // Статус — span с классом
        const stCell = document.createElement("td");
        const st = statusInfo(sub.status);
        const stSpan = document.createElement("span");
        stSpan.className = `status-chip ${st.cls}`;
        stSpan.textContent = st.label;
        stCell.appendChild(stSpan);
        tr.appendChild(stCell);

        tr.appendChild(td(computeNextRun(sub)));

        // Кнопки действий
        const actCell = document.createElement("td");
        actCell.className = "actions-cell";

        if (sub.status === "ACTIVE") {
            actCell.appendChild(makeActionBtn(I18N.pause, "btn btn--sm", () => changeSubscription(sub, "pause", I18N.pause)));
        }
        if (sub.status === "PAUSED" || sub.status === "ARCHIVED") {
            actCell.appendChild(makeActionBtn(I18N.resume, "btn btn--sm btn--primary", () => changeSubscription(sub, sub.status === "ARCHIVED" ? "restore" : "resume", I18N.resume)));
        }
        actCell.appendChild(makeActionBtn(I18N.delete, "btn btn--sm btn--danger", () => changeSubscription(sub, "delete", I18N.delete)));

        actionCells.set(sub.id, actCell);
        syncActions(sub.id);
        tr.appendChild(actCell);
        return tr;
    }

    // ── Render ─────────────────────────────────────────────────────────────────

    function renderRows(tbody, rows) {
        actionCells.clear();
        while (tbody.firstChild) { tbody.removeChild(tbody.firstChild); }
        if (!rows || rows.length === 0) {
            const emptyRow = document.createElement("tr");
            const emptyCell = document.createElement("td");
            emptyCell.colSpan = 8;
            emptyCell.style.textAlign = "center";
            emptyCell.style.color = "var(--muted)";
            emptyCell.textContent = I18N.empty;
            emptyRow.appendChild(emptyCell);
            tbody.appendChild(emptyRow);
        } else {
            rows.forEach(sub => tbody.appendChild(buildRow(sub)));
        }
    }

    function renderTable(rows, total) {
        const tbody = document.getElementById("subscriptions-body");
        if (!tbody) { return; }
        renderRows(tbody, rows);
        setCountBadge("subscriptions", total);
        if (initSortableTable) {
            initSortableTable(document.getElementById("subscriptions-table"), {
                rows: rows || [],
                rerender: (sorted) => renderRows(tbody, sorted),
                getValue: (sub, key) => sub[key],
            });
        }
    }

    // ── API calls ──────────────────────────────────────────────────────────────

    let _pollTimer = null;
    let _inFlight = false;
    // Sequence-id: последний выпущенный fetch выигрывает render. Если polling
    // и forceReload летят параллельно, stale ответ не затрёт свежий.
    let _seqNext = 0;
    let _page = 0;
    let _filter = "ACTIVE";

    function renderPager(totalPages) {
        const block = document.getElementById("subscriptions-table-block");
        if (!block) return;
        document.getElementById("subscriptions-pager")?.remove();
        if (totalPages <= 1) return;
        const pager = document.createElement("nav");
        pager.id = "subscriptions-pager";
        pager.className = "section-header";
        const previous = makeActionBtn("←", "btn btn--sm", () => loadSubscriptions(_page - 1));
        const next = makeActionBtn("→", "btn btn--sm", () => loadSubscriptions(_page + 1));
        previous.disabled = _page === 0;
        next.disabled = _page + 1 >= totalPages;
        const position = document.createElement("span");
        position.textContent = `${_page + 1} / ${totalPages}`;
        position.setAttribute("aria-live", "polite");
        pager.append(previous, position, next);
        block.appendChild(pager);
    }

    function schedulePollingIfNeeded(rows) {
        clearTimeout(_pollTimer);
        const hasInProgress = rows.some(sub =>
            sub.status === "ACTIVE" && computeNextRun(sub) === I18N.inProgress
        );
        if (hasInProgress && !document.hidden) {
            _pollTimer = setTimeout(loadSubscriptions, 30000);
        }
    }

    document.addEventListener("visibilitychange", function () {
        if (!document.hidden) {
            // _inFlight guard: tab flap → не дублировать fetch если предыдущий ещё летит
            if (!_inFlight) loadSubscriptions();
        } else {
            clearTimeout(_pollTimer);
        }
    });

    // После явной мутации (pause/resume/delete/create) — гарантируем что свежий
    // ответ выиграет, даже если polling-fetch уже в полёте: bumped seq инвалидирует
    // старший response.
    async function forceReload() {
        _inFlight = false;
        await loadSubscriptions();
    }

    async function loadSubscriptions(page = _page) {
        if (_inFlight) return;
        _inFlight = true;
        const mySeq = ++_seqNext;
        try {
            const params = { page, size: 100, status: _filter };
            const data = await fetchJson("/dashboard/api/subscriptions", params);
            if (mySeq !== _seqNext) return;
            const rows = Array.isArray(data) ? data : data.content;
            document.querySelectorAll("#subscription-filters [data-filter]").forEach(button => {
                const selected = button.dataset.filter === _filter;
                button.classList.toggle("btn--primary", selected);
                button.setAttribute("aria-pressed", String(selected));
                const count = button.querySelector("[data-count]");
                if (count && data.counts) count.textContent = data.counts[button.dataset.filter];
            });
            const pages = data.totalPages ?? 1;
            const usage = document.getElementById("schedule-usage");
            if (usage) {
                usage.textContent = data.scheduleUnlimited === true ? I18N.statusActive + " · " + data.activeCount
                    : data.scheduleLimit != null ? I18N.statusActive + " · " + data.activeCount + "/" + data.scheduleLimit : "";
            }
            // Deleting the final row can remove the current page.
            if (page > 0 && page >= pages) {
                _inFlight = false;
                return loadSubscriptions(Math.max(0, pages - 1));
            }
            _page = page;
            renderTable(rows, data.totalElements ?? rows.length);
            renderPager(pages);
            schedulePollingIfNeeded(rows);
        } catch (e) {
            if (mySeq !== _seqNext) return;
            const tbody = document.getElementById("subscriptions-body");
            if (tbody) {
                while (tbody.firstChild) { tbody.removeChild(tbody.firstChild); }
                const errRow = document.createElement("tr");
                const errCell = document.createElement("td");
                errCell.colSpan = 8;
                errCell.style.color = "var(--danger)";
                errCell.textContent = `Ошибка загрузки: ${e.message}`;
                errRow.appendChild(errCell);
                tbody.appendChild(errRow);
            }
        } finally {
            if (mySeq === _seqNext) _inFlight = false;
        }
    }

    async function confirmSubscription(title, message, destructive) {
        const twa = window.Telegram?.WebApp;
        if (twa?.initData && twa.showConfirm) {
            try {
                return await new Promise(resolve => twa.showConfirm(message, resolve));
            } catch {
                // Older SDKs expose showConfirm but throw when called.
            }
        }
        return window.confirmStarsAction(title, message, { destructive });
    }

    async function mutate(method, url, body) {
        const headers = { "Content-Type": "application/json", "Accept": "application/json" };
        if (csrfToken && csrfHeader) { headers[csrfHeader] = csrfToken; }
        const res = await fetch(url, { method, credentials: "same-origin", headers, body: body == null ? undefined : JSON.stringify(body) });
        if (res.status === 401 || res.status === 403) {
            window.location.href = "/dashboard/login";
            throw new Error("Unauthorized");
        }
        if (!res.ok) {
            const body = await res.json().catch(() => ({}));
            if (url.endsWith("/restore") && body.code !== "SCHEDULE_LIMIT" && [404, 409].includes(res.status)) {
                await forceReload();
                throw new Error(I18N.stale);
            }
            throw new Error(body.code === "SCHEDULE_LIMIT" ? I18N.conflict : body.message || `HTTP ${res.status}`);
        }
        return res;
    }

    async function changeSubscription(sub, action, title) {
        const id = sub.id;
        if (pendingActions.has(id)) return;
        pendingActions.add(id);
        syncActions(id);
        const error = document.getElementById("subscription-error");
        error.hidden = true;
        try {
            const remove = action === "delete";
            const target = [sub.userDisplay || sub.botUserId, sub.chatDisplay || sub.chatRefId]
                .filter(Boolean).map(value => String(value).replace(/[\r\n]+/g, " ").slice(0, 72)).join(" · ");
            const message = [title + " · #" + id + "?", target, remove && I18N.irreversible].filter(Boolean).join("\n");
            if (!await confirmSubscription(title, message, remove)) return;
            const path = `/dashboard/api/subscriptions/${id}`;
            await mutate(remove ? "DELETE" : "PATCH", remove ? path : path + "/" + action,
                action === "restore" ? { version: sub.version } : undefined);
            await forceReload();
        } catch (e) {
            showError(error, e.message);
        } finally {
            pendingActions.delete(id);
            syncActions(id);
        }
    }

    // ── Form ───────────────────────────────────────────────────────────────────

    function showError(el, message) {
        if (!el) { return; }
        el.textContent = message;
        el.hidden = false;
    }

    async function createSubscription(event) {
        event.preventDefault();
        const form      = event.target;
        const errorEl   = document.getElementById("create-error");
        const submitBtn = form.querySelector("[type=submit]");

        if (errorEl) { errorEl.hidden = true; }

        const chatIdentifier = form.querySelector("[name=chatIdentifier]")?.value?.trim();
        const periodHoursEl  = form.querySelector("[name=periodHours]:checked");
        const timeMsk        = form.querySelector("[name=desiredTimeMsk]")?.value?.trim();
        const sinceDateRaw   = form.querySelector("[name=sinceDate]")?.value?.trim();

        // Базовая клиентская валидация
        if (!chatIdentifier || !periodHoursEl || !timeMsk) {
            showError(errorEl, "Заполните все обязательные поля");
            return;
        }

        const periodHours = parseInt(periodHoursEl.value, 10);

        // Конвертируем datetime-local → ISO-8601 Instant (UTC).
        // Пустое поле — null, сервер подставит текущее время.
        let sinceDate = null;
        if (sinceDateRaw && sinceDateRaw.trim()) {
            const d = new Date(sinceDateRaw);
            if (!Number.isNaN(d.getTime())) {
                sinceDate = d.toISOString();
            }
        }

        const payload = { chatIdentifier, periodHours, desiredTimeMsk: timeMsk, sinceDate };
        const headers = { "Content-Type": "application/json", "Accept": "application/json" };
        if (csrfToken && csrfHeader) { headers[csrfHeader] = csrfToken; }

        if (submitBtn) { submitBtn.disabled = true; }
        try {
            const res = await fetch("/dashboard/api/subscriptions", {
                method: "POST",
                credentials: "same-origin",
                headers,
                body: JSON.stringify(payload),
            });

            if (res.status === 401 || res.status === 403) {
                window.location.href = "/dashboard/login";
                return;
            }
            if (res.status === 409) {
                const body = await res.json().catch(() => ({}));
                showError(errorEl, body.code === "SCHEDULE_LIMIT" ? I18N.conflict : "HTTP 409");
                return;
            }
            if (res.status === 400) {
                const body = await res.json().catch(() => ({}));
                showError(errorEl, body.message || "Ошибка валидации");
                return;
            }
            if (!res.ok) {
                showError(errorEl, `Ошибка сервера: HTTP ${res.status}`);
                return;
            }

            // Успех — сбрасываем форму и перезагружаем таблицу
            form.reset();
            await forceReload();
        } catch (e) {
            showError(errorEl, `Сетевая ошибка: ${e.message}`);
        } finally {
            if (submitBtn) { submitBtn.disabled = false; }
        }
    }

    // ── Init ───────────────────────────────────────────────────────────────────

    document.querySelectorAll("#subscription-filters [data-filter]").forEach(button => {
        button.addEventListener("click", () => {
            _filter = button.dataset.filter;
            _page = 0;
            forceReload();
        });
    });

    function init() {
        const form = document.getElementById("create-subscription-form");
        if (form && ROLE === "USER") {
            form.addEventListener("submit", createSubscription);
        }
        loadSubscriptions();
    }

    onReady(init);
})();
