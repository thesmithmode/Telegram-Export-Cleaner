(function () {
    "use strict";
    const root = document.getElementById("mass-compensation");
    if (!root || !window.Dashboard) return;
    const form = document.getElementById("mass-compensation-form");
    const status = document.getElementById("mass-compensation-status");
    const results = document.getElementById("mass-compensation-results");
    const issue = document.getElementById("mass-compensation-issue");
    const field = name => document.getElementById("mass-compensation-" + name);
    let reviewed = null;
    let revision = 0;
    function reset() { revision++; reviewed = null; issue.disabled = true; }
    function render(message, lines) {
        status.textContent = message;
        results.replaceChildren();
        for (const line of lines) {
            const item = document.createElement("li");
            const link = document.createElement("a");
            link.href = "/dashboard/user/" + encodeURIComponent(line.owner);
            link.textContent = (line.username ? "@" + line.username + " · " : "") + line.owner;
            item.append(link, document.createTextNode(": " + (line.reason || line.amount)));
            results.appendChild(item);
        }
    }
    async function post(action, body) {
        const response = await window.Dashboard.fetchPost("/dashboard/api/stars/mass-compensation/" + action, body);
        if (!response.ok) throw new Error(await response.text() || "Ошибка запроса");
        return response.json();
    }
    async function history() {
        const list = field("history");
        try {
            const entries = await window.Dashboard.fetchJson("/dashboard/api/stars/mass-compensation/history");
            list.replaceChildren();
            for (const entry of entries) {
                const item = document.createElement("li");
                item.textContent = `${entry.id}: ${entry.recipients} получателей, ${entry.amount} токенов; ${new Date(entry.created * 1000).toLocaleString()}`;
                list.appendChild(item);
            }
        } catch (error) { list.textContent = error.message; }
    }
    history();
    form.addEventListener("input", reset);
    form.addEventListener("submit", async event => {
        event.preventDefault();
        reset();
        const request = { incident: field("incident").value.trim(),
            start: Math.floor(new Date(field("start").value).getTime() / 1000),
            end: Math.floor(new Date(field("end").value).getTime() / 1000) };
        try {
            const current = revision;
            const expected = await post("preview", request);
            if (current !== revision) return;
            const total = expected.awards.reduce((sum, item) => sum + item.amount, 0);
            render(`Получателей: ${expected.awards.length}. Токенов: ${total}.`,
                [...expected.warnings, ...expected.awards]);
            reviewed = { request, expected, total };
            issue.disabled = expected.awards.length === 0;
        } catch (error) { render(error.message, []); }
    });
    issue.addEventListener("click", async () => {
        if (!reviewed || issue.disabled) return;
        const preview = reviewed;
        const { request, expected, total } = preview;
        const date = value => new Date(value * 1000).toLocaleString();
        const details = `${request.incident}\n${date(request.start)} — ${date(request.end)}\n`
            + `Получателей: ${expected.awards.length} · Токенов: ${total}\nСрок действия: 30 дней.`;
        if (!await window.confirmStarsAction("Начислить компенсацию", details) || reviewed !== preview) return;
        reset();
        try {
            await post("issue", { request, expected });
            render("Начисление выполнено. Повтор с тем же названием сбоя не создаст дублей.", []);
            history();
        } catch (error) { render(error.message + ". Обновите предпросмотр.", []); }
    });
}());
