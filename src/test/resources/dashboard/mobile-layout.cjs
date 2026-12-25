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
    "stats/recent": ["PROCESSING","COMPLETED"].map((status,i)=>({botUserId:42+i, username:user.username,
        chatTitle:title, topicId:173, status, messagesCount:156001+i, bytesCount:800000, startedAt:"2026-01-02T08:34:00Z"})),
    "stats/chats": [{chatTitle:title, topicId:173, ...user, exportCount:123}],
    "stars/users": page([user, {...user, owner:99, username:null, displayName:null, status:"free"}]),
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
    const page = template.replace(/<script\b[^>]*><\/script>|<link\b[^>]*>|<img\b[^>]*>/g,"")
        .replace("</head>", () => "<style>"+asset("css/app.css")+"</style></head>")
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
            const wrap = d.querySelector(".table-wrap");
            const row = wrap.querySelector("tbody tr");
            check(d.documentElement.scrollWidth <= d.documentElement.clientWidth, "page overflows");
            check(wrap.scrollWidth <= wrap.clientWidth, "table overflows by "+(wrap.scrollWidth-wrap.clientWidth));
            check(row.cells.length > 1, "missing data");
            for (const chip of d.querySelectorAll(".status-chip")) {
                check(chip.clientHeight < 30 && chip.scrollWidth <= chip.clientWidth, "broken status "+chip.textContent);
            }
            if(frame.title === "users") {
                check(row.offsetHeight <= 54, "row is "+row.offsetHeight+"px");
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
                    check(row.offsetHeight <= 54, "collapse failed");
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
    const frames = ["events","users","chats","subscriptions"].flatMap(name=>{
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
