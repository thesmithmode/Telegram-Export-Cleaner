// Exercise the shipped log page and the real table sorting helper with controlled requests.
const {test} = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const fs = require("node:fs");
const src = filename => fs.readFileSync("src/main/resources/static/dashboard/js/" + filename, "utf8");
const flush = () => new Promise(resolve => setImmediate(resolve));
class Element {
    constructor(name) {
        this.name = name; this.dataset = {}; this.attrs = {}; this.listeners = {}; this.children = [];
        this.hidden = false; this.textContent = ""; this.className = "";
        this.classList = {remove() {}, add() {}};
    }
    appendChild(n) { this.children.push(n); n.parentNode = this; }
    replaceChildren(...items) { this.children = items; }
    replaceChild(next, old) { this.children[this.children.indexOf(old)] = next; next.parentNode = this; }
    cloneNode() { return Object.assign(new Element(this.name), {dataset: {...this.dataset}, attrs: {...this.attrs}}); }
    querySelectorAll() { return this.children; }
    addEventListener(type, fn, opts) {
        this.listeners[type] = fn;
        opts?.signal?.addEventListener("abort", () => this.removeEventListener(type,fn), {once:true});
    }
    removeEventListener(type, fn) { if (this.listeners[type] === fn) delete this.listeners[type]; }
    setAttribute(k,v) { this.attrs[k]=v; }
    text() { return [this.textContent,...this.children.map(n=>n.text())].join(" "); }
}
function harness() {
    const body = new Element("tbody"), head = new Element("thead"), header = new Element("th");
    const select = new Element("select"), retry = new Element("button"), table = new Element("table");
    const badge = new Element("span"); header.dataset = {sortKey:"username"}; head.appendChild(header); table.tHead = head;
    body.dataset = {loading:"Loading", empty:"None", error:"Could not load"}; retry.hidden = true; select.value = "";
    const ids = {"events-tbody":body, "events-table":table, "status-filter":select, "events-retry":retry};
    const doc = {readyState:"loading",addEventListener(){},getElementById:id=>ids[id],
        createElement:tag=>new Element(tag),querySelector:s=>s.includes("data-count-target")?badge:null};
    const window = {addEventListener(){}}, pending = [];
    const ctx = {window,document:doc,AbortController,console};
    vm.runInNewContext(src("app.js"),ctx);
    Object.assign(window.Dashboard,{onReady:fn=>fn(), fetchJson:(url,params,signal)=>new Promise((resolve,reject)=>
        pending.push({url,params,signal,resolve,reject})),formatNumber:String,formatBytes:String,formatDate:String});
    vm.runInNewContext(src("pages/events.js"),ctx);
    return {body,badge,retry,pending,sort:()=>head.children[0].listeners.click?.(),
        filter(key) {select.value=key;select.listeners.change();}};
}
const event = (status,username=status) => ({status,username,messagesCount:3,bytesCount:15});
test("events link to the internal profile by verified numeric ID, never by the display text",async()=>{
    const h=harness();
    h.pending[0].resolve([
        {botUserId:42,username:"@anna_demo"}, {botUserId:"10051",displayName:"<b>Person</b>"},
        {botUserId:501}, {username:"old_user"}, {botUserId:0}, {}, {botUserId:"../stars",displayName:"Elsewhere"},
    ]); await flush();
    const users=h.body.children.map(row=>row.children[0]);
    for(const [index,id,name] of [[0,42,"@anna_demo"],[1,10051,"<b>Person</b>"],[2,501,"501"]]){
        const link=users[index].children[0];
        assert.equal(link.name,"a");
        assert.equal(link.attrs.href,"/dashboard/user/"+id);
        assert.equal(link.textContent,name);
    }
    for (const cell of users.slice(3)) assert.equal(cell.children.some(item=>item.name==="a"),false);
    assert.equal(users[3].text().trim(),"@old_user");
    assert.equal(users[5].text().trim(),"—");
});
test("actual uppercase database statuses keep all five visual states and the raw label", async()=>{
    const h=harness();
    h.pending[0].resolve(["QUEUED","PROCESSING","COMPLETED","FAILED","CANCELLED","UNKNOWN"]
        .map(status=>event(status))); await flush();
    const chips = h.body.children.map(tr=>tr.children[2].children[0]);
    for (const chip of chips.slice(0,5)) assert.ok(chip.className.includes("status-chip--"+chip.textContent.toLowerCase()),chip.textContent);
    assert.equal(chips[5].textContent,"UNKNOWN"); assert.equal(chips[5].className.trim(),"status-chip");
});
test("failed filter cannot resurrect the previous rows or count; retry keeps this filter",async()=>{
    const h=harness(); h.pending[0].resolve([event("COMPLETED","old-only")]); await flush();
    assert.match(h.body.text(),/old-only/); assert.equal(h.badge.textContent,"1");
    h.filter("failed"); assert.equal(h.pending[1].params.status,"failed");
    h.sort(); assert.doesNotMatch(h.body.text(),/old-only/); assert.equal(h.badge.textContent,"");
    h.pending[1].reject(new Error("503")); await flush(); const failure=h.body.text();
    assert.notEqual(failure.trim(),""); h.sort(); assert.equal(h.body.text(),failure);
    assert.equal(h.retry.hidden,false); h.retry.listeners.click(); assert.equal(h.pending[2].params.status,"failed");
    h.pending[2].resolve([event("FAILED","fresh-only")]); await flush();
    assert.match(h.body.text(),/fresh-only/); assert.equal(h.badge.textContent,"1"); assert.equal(h.retry.hidden,true);
});
test("a late response or late error from an abandoned filter cannot change the latest view",async()=>{
    for(const oldOutcome of ["resolve","reject"]) {
        const h=harness(); h.filter("queued"); assert.equal(h.pending[0].signal.aborted,true);
        h.pending[1].resolve([event("QUEUED","current")]); await flush();
        if(oldOutcome==="resolve")h.pending[0].resolve([event("FAILED","obsolete")]);else h.pending[0].reject(new Error("stale"));
        await flush(); assert.match(h.body.text(),/current/); assert.doesNotMatch(h.body.text(),/obsolete|stale/);
        assert.equal(h.retry.hidden,true);
    }
});
