// Layout regression on Spring-rendered pages. Run once for all widths, without a server or network.
const assert = require("node:assert/strict");
const {spawnSync} = require("node:child_process");
const {readFileSync, writeFileSync, mkdtempSync, rmSync} = require("node:fs");
const {tmpdir} = require("node:os");
const {join} = require("node:path");
const {pathToFileURL} = require("node:url");

const asset = path => readFileSync(join("src/main/resources/static/dashboard", path), "utf8");
const title = "Канал с очень длинным названием " + "x".repeat(55);
const user = {owner:42, username:"demo_long_telegram_username", displayName:"Тестовый пользователь с длинным именем",
    totalExports:134, totalMessages:170025, totalBytes:10485760, status:"gift", lifetimeHistory:true,
    renewals:2, paidUntil:2000100000, giftUntil:2000150000, compensationUntil:2000300000};
const page = content => ({content,number:0,totalPages:1,totalElements:content.length});
const data = {
    "stats/overview": {...user, totalUsers:157, statusBreakdown:{COMPLETED:12}},
    "stats/timeseries": [{period:"2026-12-17", value:12}],
    "admin/system-health": {available:true, primary:"active", fallback:"ready"},
    "admin/cache-metrics": {available:true, pct:20, usedBytes:2000000000, limitBytes:10000000000,
        totalChats:2345, totalMessages:210098763, generatedAt:1700000000,
        heatmap:["hot","warm","cold"].map((bucket,n)=>({bucket,chatCount:n+1,sizeBytes:[1e9,7e8,3e8][n]})),
        topChats:[1,2].map(topicId=>({title,topicId,chatType:"supergroup",msgCount:412356,sizeBytes:5e8,
            pct:25,lastAccessed:1700000000}))},
    "stats/recent": ["PROCESSING","COMPLETED"].map((status,i)=>({botUserId:42+i, username:user.username,
        chatTitle:title, topicId:173, status, messagesCount:156001+i, bytesCount:800000, startedAt:"2026-01-02T08:34:00Z"})),
    "stats/chats": [{chatTitle:title, topicId:173, ...user, exportCount:123}],
    "stars/users": page([user, {...user, owner:99, username:null, displayName:null, status:"free"},
        {...user, owner:101, displayName:null}, {...user, owner:1234567890123, username:null, displayName:null}]),
    "stats/user/42": user,
    "stars/users/42": {user:{...user,historyUntil:user.giftUntil,nextExpiry:user.paidUntil},
        counts:{},modernRights:true,purchases:[],gifts:[],compensations:[]},
    "stars/rights": page([{owner:42,source:"gift",planId:"plus",grantId:"gift",quota:100,
        remaining:80,expires:2000100000,status:"ACTIVE"}]),
    "stars/plans": [{id:"free",enabled:true,quota:10},{id:"plus",enabled:true,quota:100}],
    "stars/account": {remainingCredits:80,remainingFree:10},
    "stars/usage": page([]), "stars/overrides": [],
    subscriptions: page([{id:1,userDisplay:user.username,chatDisplay:title,status:"PAUSED",periodHours:24,
        desiredTimeMsk:"14:00",sinceDate:"2026-01-02"}]),
};
function prepare(name) {
    const template = readFileSync(join(process.argv[2],name+".html"),"utf8");
    const js = Array.from(template.matchAll(/<script src="\/dashboard\/(js\/[\w./-]+\.js)"/g), match=>{
        const load = match[1] === "js/app.js"
            ? "window.Dashboard.fetchJson = async path => ("+JSON.stringify(data)+")[path.split('/api/')[1]];" : "";
        return "<script>"+asset(match[1])+"\n"+load+"</script>";
    });
    const css = Array.from(template.matchAll(/<link[^>]*href="\/dashboard\/(css\/[\w.-]+\.css)"/g), m=>asset(m[1]));
    const page = template.replace(/<script\b[^>]*><\/script>|<link\b[^>]*>|<img\b[^>]*>/g,"")
        .replace("</head>", () => "<style>"+css.join("\n")+"</style></head>")
        .replace("</body>", () => js.join("")+"</body>");
    return page.replaceAll("&","&amp;").replaceAll('"',"&quot;");
}
function checkFrames() {
    const errors = [];
    for (const frame of document.querySelectorAll("iframe")) {
        const d = frame.contentDocument;
        const check = (ok, what) => { if(!ok) errors.push(frame.title+" "+frame.width+"px "+what); };
        const visible = el => el && el.getBoundingClientRect().height > 0;
        try {
            if(frame.title === "user-42") {
                const shortcuts = ["support-open", "support-history", "open-balances"].map(id=>d.getElementById(id));
                check(shortcuts.every(visible), "missing support or balance shortcut");
                const form = d.querySelector("#access-grant form");
                check(visible(form) && form.querySelectorAll('input[type="checkbox"]').length === 2,
                    "history or proration option missing");
                const presets = [...form.querySelectorAll(".access-presets button")];
                check(presets.length === 5, "missing grant period");
                if(frame.width <= 700) {
                    check([...presets,...shortcuts].every(node=>node && node.offsetHeight >= 40), "small action button");
                    const label = d.querySelector(".access-metric span");
                    check(label.offsetHeight < 22,"split access label");
                }
                presets[2].click();
                const days = form.querySelector('input[type="number"]');
                check(days.value === "7","7 day preset");
                shortcuts[2].click();
                const balances = d.querySelector("#owner-balances");
                check(balances.open && visible(balances.querySelector("button")), "gift revocation unavailable");
                balances.querySelector("details").open = true;
                check(visible(balances.querySelector("select")) && days.value === "7", "editing balance loses grant");
                check(d.documentElement.scrollWidth <= d.documentElement.clientWidth,"profile overflows");
                continue;
            }
            if (frame.title === "overview") {
                check(visible(d.querySelector('[data-primary][data-state="active"]')), "primary status missing");
                check(visible(d.querySelector('[data-fallback][data-state="ready"]')), "reserve missing");
                check(visible(d.querySelector("#analytics")) && !visible(d.querySelector("#cache-panel")), "initial view");
                check(d.querySelectorAll("#analytics .chart-block").length === 5, "analytics chart lost");
                check(d.documentElement.scrollWidth <= d.documentElement.clientWidth, "analytics overflows");
                const kpis = d.querySelectorAll("#analytics .kpi");
                check(kpis.length === 4 && kpis[0].offsetTop === kpis[1].offsetTop, "expected two KPIs per row");
                d.querySelector('[aria-controls="cache-panel"]').click();
                check(!visible(d.querySelector("#analytics")) && visible(d.querySelector("#cache-panel")), "cache switch failed");
                const details = d.querySelector(".cache-panel details");
                details.open = true;
                check(d.querySelectorAll("#cache-panel .chart-block").length === 2, "cache chart lost");
                for(const [key, pct] of Object.entries({hot:50,warm:35,cold:15})) {
                    const bucket = d.querySelector('[data-bucket="'+key+'"]');
                    check(visible(bucket) && bucket.querySelector("[data-size]").textContent.trim() !== "—", key+" size");
                    check(bucket.scrollWidth <= bucket.clientWidth, key+" bucket overflows");
                    check(parseFloat(d.querySelector('[data-segment="'+key+'"]').style.width) === pct, key+" percent");
                }
            }
            const wrap = d.querySelector(".table-wrap");
            const row = wrap.querySelector("tbody tr");
            check(d.documentElement.scrollWidth <= d.documentElement.clientWidth, "page overflows");
            check(wrap.scrollWidth <= wrap.clientWidth, "table overflows by "+(wrap.scrollWidth-wrap.clientWidth));
            check(row.cells.length > 1, "missing data");
            if(frame.title === "overview") {
                check(row.cells.length === 7 && Array.from(row.cells).every(visible), "cache data lost");
                if(frame.width <= 700) check(d.querySelector(".mobile-sort").options.length === 13, "cache sorting lost");
                d.querySelector('[aria-controls="analytics"]').click();
                check(visible(d.querySelector("#analytics")), "cannot return to analytics");
                continue;
            }
            for (const chip of d.querySelectorAll(".status-chip")) {
                check(chip.clientHeight < 30 && chip.scrollWidth <= chip.clientWidth, "broken status "+chip.textContent);
            }
            if(frame.title === "users") {
                const closedHeight = row.offsetHeight;
                for (const owner of [101, 1234567890123]) {
                    const fallback = wrap.querySelector("tbody a[href='/dashboard/user/"+owner+"']");
                    check(visible(fallback) && fallback.scrollWidth <= fallback.clientWidth, "fallback identity clipped "+owner);
                }
                const identity = row.cells[0];
                const identityText = identity.innerText;
                check(identityText.includes("@demo_long_telegram_username") && identityText.includes("ID 42"),
                    "username or ID missing from collapsed identity");
                check(visible(identity.querySelector(".tec-caption")), "identity details hidden");
                check(identity.scrollWidth <= identity.clientWidth && identity.scrollHeight <= identity.clientHeight,
                    "identity details clipped");
                check(visible(row.querySelector("a[href='/dashboard/user/42']")), "profile missing");
                check(visible(row.querySelector(".telegram-user-link")), "Telegram shortcut missing");
                if(frame.width <= 700) {
                    const name = row.cells[0].querySelector("a");
                    check(name.offsetWidth >= row.cells[0].clientWidth - 1, "unused space beside truncated name");
                    const toggle = row.querySelector(".access-more");
                    check(visible(toggle), "expand missing");
                    toggle.click();
                    check(Array.from(row.cells).every(visible), "a field was lost");
                    check(wrap.scrollWidth <= wrap.clientWidth, "expanded row overflows");
                    toggle.click();
                    check(toggle.getAttribute("aria-expanded") === "false" && row.offsetHeight === closedHeight
                        && !visible(row.cells[2]), "collapse failed");
                    check(visible(identity.querySelector(".tec-caption")), "identity details lost after collapse");
                }
            } else if(frame.width <= 700) {
                const sort = d.querySelector(".mobile-sort");
                check(visible(sort) && sort.options.length >= 5, "sorting unavailable");
                if(frame.title === "events"){
                    check(visible(row.querySelector("a[href='/dashboard/user/42']")), "profile missing");
                    check(Array.from(row.cells).every(visible) && row.cells.length === 6,"event fields lost");
                    sort.value = "messagesCount:desc";
                    sort.dispatchEvent(new Event("change"));
                    check(!!wrap.querySelector("tbody tr:first-child a[href='/dashboard/user/43']"), "sort failed");
                }
                if(frame.title === "subscriptions") {
                    check(row.querySelectorAll("button").length===2 && [...row.querySelectorAll("button")].every(visible),
                        "resume/delete missing");
                }
            }
        } catch (e) {check(false,e.message);}
    }
    document.querySelector("output").textContent = errors.length ? JSON.stringify(errors) : "ok";
}
const dir = mkdtempSync(join(tmpdir(),"tec-layout-"));
try {
    const frames = ["events","users","chats","subscriptions","overview","user-42"].flatMap(name=>{
        const html = prepare(name);
        return [320,390,1440].map(width=>'<iframe title="'+name+'" width="'+width+'" height="844" srcdoc="'+html+'"></iframe>');
    });
    const file = join(dir,"check.html");
    writeFileSync(file, '<!doctype html><meta charset="utf-8"><output>pending</output>'+frames.join("")+
        '<script>onload = '+checkFrames.toString()+'</script>');
    const chrome = spawnSync(process.env.CHROME_BIN || "google-chrome",[
        "--headless","--disable-gpu","--disable-background-networking","--no-first-run",
        "--user-data-dir="+dir,"--dump-dom",pathToFileURL(file).href
    ], {timeout:25000, maxBuffer:8*1024*1024, encoding:"utf8"});
    if(chrome.error) throw chrome.error;
    assert.equal(chrome.status,0,chrome.stderr.slice(-800));
    assert.equal(chrome.stdout.match(/<output>(.*?)<\/output>/)?.[1],"ok");
} finally {
    rmSync(dir,{recursive:true,force:true,maxRetries:3});
}
