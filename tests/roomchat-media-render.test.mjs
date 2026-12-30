// Attachment render regression (field bug 2026-12-23): 10 files
// landed server-side, Windows UI showed nothing, no popup.
// Roots proven here: (1) one malformed/old message threw inside
// appendMessages, wedging the poll cursor so the whole batch and
// everything after it never appeared; (2) room_info failing or
// hanging ran before roomchat_check, so the stream never loaded;
// (3) video/voice had no preview and clicking any attachment
// opened nothing; (4) new messages below the fold had no signal.
// Contract: every kind renders a card + Preview/Play + Download
// up front, click opens a popup, download toasts name+folder on
// success and failure, old metadata still renders.
// Run: node tests/roomchat-media-render.test.mjs
// Repro harness: real roomchat.ts + mock DOM/RPC.
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import ts from "typescript";
const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const html = readFileSync(join(root, "index.html"), "utf8");
const dir = mkdtempSync(join(tmpdir(), "media-harness-"));
const transpile = (rel) => ts.transpileModule(readFileSync(join(root, rel), "utf8"),
  { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 } }).outputText;
writeFileSync(join(dir, "tauri-stub.mjs"),
  "let picked = '';\n" +
  "export const invoke = async (cmd, args) => { " +
  "if (cmd === 'pick_room_save_path') { picked = '/home/test/Downloads/' + args.filename; " +
  "return { id: 't1', path: picked }; } " +
  "if (cmd === 'write_room_saved_file') return picked; return null; };\n");
writeFileSync(join(dir, "i18n.mjs"), transpile("src/i18n.ts"));
writeFileSync(join(dir, "room-server.mjs"), transpile("src/room-server.ts"));
writeFileSync(join(dir, "roomchat.mjs"), transpile("src/roomchat.ts")
  .replace('from "@tauri-apps/api/core"', 'from "./tauri-stub.mjs"')
  .replace('from "./i18n"', 'from "./i18n.mjs"')
  .replace('from "./room-server"', 'from "./room-server.mjs"'));
export const sleep = (ms) => new Promise(r => setTimeout(r, ms));
export class El {
  constructor(tag, id = "", cls = "") {
    this.tagName = tag.toUpperCase(); this.id = id;
    this._cls = new Set(cls.split(/\s+/).filter(Boolean));
    this.dataset = {}; this.style = {}; this.children = [];
    this.parentElement = null; this._listeners = {}; this.value = "";
    this._text = ""; this._innerHTML = ""; this.disabled = false;
    this.isConnected = true; this.options = []; this.files = []; this.open = false;
    this.scrollHeight = 1000; this.scrollTop = 1000; this.clientHeight = 400;
    this.type = tag === "input" ? "text" : ""; this.maxLength = 0;
    this.attrs = {}; this.title = ""; this.alt = ""; this.src = ""; this.href = "";
    this.download = ""; this.controls = false; this.preload = ""; this.loading = "";
    const self = this;
    this.classList = { add: (...c) => c.forEach(x => self._cls.add(x)),
      remove: (...c) => c.forEach(x => self._cls.delete(x)),
      contains: c => self._cls.has(c),
      toggle: (c, f) => { const on = f === undefined ? !self._cls.has(c) : !!f;
        on ? self._cls.add(c) : self._cls.delete(c); return on; } };
  }
  get className() { return [...this._cls].join(" "); }
  set className(v) { this._cls = new Set(String(v).split(/\s+/).filter(Boolean)); }
  get textContent() { return this._text + this.children.map(c => c.textContent).join(""); }
  set textContent(v) { this._text = String(v ?? ""); this.children = []; }
  get innerHTML() { return this._innerHTML; }
  set innerHTML(v) { this._innerHTML = String(v); if (!v) this.children = []; }
  get firstElementChild() { return this.children[0] ?? null; }
  addEventListener(t, fn) { (this._listeners[t] ??= []).push(fn); }
  removeEventListener(t, fn) { this._listeners[t] = (this._listeners[t]||[]).filter(f=>f!==fn); }
  dispatch(t, ev = {}) { const e = { target: this, preventDefault(){}, stopPropagation(){ this._stop=true; }, key:"", shiftKey:false, ...ev };
    let el=this; while(el && !e._stop){ for (const fn of [...(el._listeners?.[t] ?? [])]) fn(e); el=el.parentElement; } }
  click() { if (!this.disabled) this.dispatch("click"); }
  focus() { globalThis.document.activeElement = this; }
  select() {} setAttribute(k,v){ this.attrs[k]=String(v); if(k==="id")this.id=v; }
  getAttribute(k){ return this.attrs[k] ?? null; } removeAttribute(k){ delete this.attrs[k]; }
  appendChild(c){ c.parentElement=this; c.isConnected=true; this.children.push(c); return c; }
  append(...cs){ cs.forEach(c=>this.appendChild(c)); }
  prepend(c){ c.parentElement=this; this.children.unshift(c); }
  before(c){ const p=this.parentElement; if(p){ c.parentElement=p; p.children.splice(p.children.indexOf(this),0,c);} }
  after(c){ const p=this.parentElement; if(p){ c.parentElement=p; p.children.splice(p.children.indexOf(this)+1,0,c);} }
  insertBefore(c, ref){ c.parentElement=this; const i=ref?this.children.indexOf(ref):-1;
    i<0?this.children.push(c):this.children.splice(i,0,c); return c; }
  remove(){ const p=this.parentElement; if(p) p.children=p.children.filter(c=>c!==this);
    this.parentElement=null; this.isConnected=false; }
  querySelector(sel){ return this.querySelectorAll(sel)[0] ?? null; }
  querySelectorAll(sel){
    const out=[]; const match=(el)=>{
      if(sel.startsWith(".")) return el._cls.has(sel.slice(1));
      if(sel.startsWith("#")) return el.id===sel.slice(1);
      const m=/^\[data-([\w-]+)(?:="([^"]*)")?\]$/.exec(sel);
      if(m){ const key=m[1].replace(/-(\w)/g,(_,c)=>c.toUpperCase());
        return m[2]===undefined ? key in el.dataset : el.dataset[key]===m[2]; }
      return el.tagName===sel.toUpperCase(); };
    const walk=(el)=>{ for(const c of el.children){ if(match(c)) out.push(c); walk(c);} };
    walk(this); return out; }
  closest(sel){ let el=this; while(el){ if(sel.startsWith(".")?el._cls?.has(sel.slice(1)):el.tagName===sel.toUpperCase()) return el; el=el.parentElement; } return null; }
}
let scenario = 0;
export async function setup({ messages = [], chunks = {}, rpcExtra = {}, scrollTop = 1000 } = {}) {
  const byId = new Map();
  for (const m of html.matchAll(/<(\w+)[^>]*\bid="([^"]+)"[^>]*>/g)) {
    const cls = /class="([^"]*)"/.exec(m[0])?.[1] ?? "";
    byId.set(m[2], new El(m[1], m[2], cls));
  }
  const body = new El("body");
  const ownerOnly = [...byId.values()].filter(e => e._cls.has("room-owner-only"));
  globalThis.document = { activeElement: null, documentElement: new El("html"), body,
    getElementById: (id) => byId.get(id) ?? body.querySelector("#"+id) ?? null,
    createElement: (t) => new El(t),
    querySelectorAll: (s) => s === ".room-owner-only" ? ownerOnly : body.querySelectorAll(s),
    querySelector: (s) => body.querySelector(s),
    addEventListener(){}, removeEventListener(){}, execCommand(){ return true; } };
  let tickFn=null; globalThis.window = { setInterval: (fn)=>{tickFn=fn; return 0;}, setTimeout, clearTimeout, innerHeight: 800 };
  Object.defineProperty(globalThis, "navigator", { value: { language: "id", clipboard: { writeText: async () => {} } }, configurable: true });
  globalThis.MutationObserver = class { observe() {} };
  const store = new Map();
  globalThis.localStorage = { getItem: k => store.get(k) ?? null, setItem: (k,v)=>store.set(k,String(v)) };
  store.set("muse-deck.roomchat", JSON.stringify({ url: "https://example.supabase.co",
    anon: "sb_publishable_testkey123456",
    rooms: [{ room: "room-abc", token: "tok", name: "Dre", title: "Tes", mode: "parallel", role: "owner", closed: false, links: {} }],
    active: "room-abc\nDre", lastName: "Dre" }));
  const calls = []; let afterId = 0;
  globalThis.fetch = async (url, opts) => {
    const fn = String(url).split("/rpc/")[1]; calls.push(fn);
    const bodyIn = JSON.parse(opts?.body ?? "{}");
    if (rpcExtra[fn]) { const r = await rpcExtra[fn](bodyIn);
      if (r === "hang") return new Promise((_,rej)=>{ opts?.signal?.addEventListener?.("abort",()=>rej(new Error("aborted"))); });
      return { ok: r.status<300, status: r.status, text: async()=>JSON.stringify(r.body) }; }
    let out = {};
    if (fn === "roomchat_room_info") out = { title:"Tes", mode:"parallel", closed:false, role:"owner",
      members:[{name:"Dre",role:"owner",online:true,revoked:false}] };
    else if (fn === "roomchat_check") { const msgs = messages.filter(m=>m.id> (bodyIn.p_after_id??0));
      out = { messages: msgs, mode:"parallel", closed:false }; }
    else if (fn === "roomchat_task_list") out = { tasks: [] };
    else if (fn === "roomchat_media_get_chunk") {
      const c = chunks[bodyIn.p_media_id];
      if (!c) return { ok:false, status:400, text: async()=>JSON.stringify({message:"media not found"}) };
      if (c.delay) await sleep(c.delay);
      if (c.fail) return { ok:false, status:500, text: async()=>JSON.stringify({message:"boom chunk"}) };
      const bytes = c.bytes; const seq = bodyIn.p_seq;
      const part = bytes.subarray(seq*524288,(seq+1)*524288);
      out = { media_id: bodyIn.p_media_id, seq, chunks: Math.ceil(bytes.length/524288),
        size: bytes.length, data_b64: Buffer.from(part).toString("base64") };
    }
    return { ok:true, status:200, text: async()=>JSON.stringify(out) };
  };
  const toasts = [];
  const msgsEl = byId.get("room-messages"); msgsEl.scrollTop = scrollTop;
  byId.get("panel-room")?.classList.remove("hidden");
  const mod = await import(`file://${join(dir,"roomchat.mjs")}?s=${++scenario}`);
  mod.initRoomchat(() => [], m => toasts.push(m));
  await sleep(80);
  return { $: id => byId.get(id), byId, body, calls, toasts, mod, msgsEl, tick: async()=>{ tickFn?.(); await sleep(60); } };
}
export function mediaMsg(id, name, kind, mime, bytes, extra={}) {
  return { id, from: extra.from ?? "alpha", body: extra.body ?? "", created_at: "2026-12-23T04:00:00Z",
    reply_to: null, media: { id: `media-${id}`, kind, mime, name, size: bytes.length,
      sha256: createHash("sha256").update(bytes).digest("hex"), ...(extra.media??{}) } };
}
export const PNG = Buffer.from("89504e470d0a1a0a0000000d49484452","hex");

let passed = 0;
const ok = (l) => console.log(`PASS ${++passed} ${l}`);
const kinds = [
  [1,"a.png","image","image/png",PNG],[2,"b.jpg","image","image/jpeg",Buffer.from([255,216,255,224,1,2])],
  [3,"c.mp4","video","video/mp4",Buffer.from("....ftypisom")],[4,"d.webm","video","video/webm",Buffer.from([0x1a,0x45,0xdf,0xa3,1])],
  [5,"e.txt","file","text/plain",Buffer.from("halo teks")],[6,"f.md","file","text/markdown",Buffer.from("# judul")],
  [7,"g.pdf","file","application/pdf",Buffer.from("%PDF-1.4 x")],[8,"h.zip","file","application/zip",Buffer.from("PK\x03\x04xx")],
  [9,"voice.ogg","file","audio/ogg",Buffer.from("OggSxx")],[10,"aneh (1) [final].PNG","image","application/octet-stream",PNG],
];
const chunksOf = (list) => Object.fromEntries(list.map(k=>[`media-${k[0]}`,{bytes:k[4]}]));

// 1. All ten kinds: card + preview/play + download; click -> popup.
{
  const r = await setup({ messages: kinds.map(k=>mediaMsg(...k)), chunks: chunksOf(kinds) });
  await sleep(40);
  const rows = r.msgsEl.children;
  assert.equal(rows.length, 10, "all 10 attachment rows render");
  const popupTag = ["img","img","video","video","pre","pre",null,null,"audio","img"];
  for (let i=0;i<10;i++) {
    const row = rows[i];
    assert.ok(row.querySelector(".room-media-preview"), `row ${i+1} preview area`);
    assert.ok(row.querySelector(".room-media-open"), `row ${i+1} preview/play button`);
    assert.ok(row.querySelector(".room-media-download"), `row ${i+1} download button`);
    assert.ok(row.textContent.includes(kinds[i][1]), `row ${i+1} shows name`);
    row.querySelector(".room-media-open").click();
    await sleep(150);
    const pop = r.body.querySelector(".room-media-popup");
    assert.ok(pop, `row ${i+1} click opens popup`);
    assert.ok(pop.textContent.includes(kinds[i][1]), `popup ${i+1} names file`);
    if (popupTag[i]) assert.ok(pop.querySelector(popupTag[i]),
      `popup ${i+1} has <${popupTag[i]}> preview`);
    else assert.ok(pop.querySelector(".room-media-popup-icon"),
      `popup ${i+1} honest icon preview`);
    assert.ok(pop.querySelector(".room-media-download"), `popup ${i+1} download`);
    pop.querySelector(".room-media-popup-close").click();
    assert.equal(r.body.querySelector(".room-media-popup"), null, `popup ${i+1} closes`);
  }
  assert.ok(rows[0].querySelector("img").src.startsWith("data:image/png"),
    "inline PNG preview is data: (CSP)");
  assert.ok(rows[4].querySelector("pre").textContent.includes("halo teks"), "txt inline");
  ok("10 kinds card+preview+download, click popup per kind, close works");
}

// 2. Poison/old messages never wedge the stream.
{
  const r = await setup({ messages: [
    { id:1, from:null, body:"pesan lama", created_at:"bukan-tanggal", reply_to:null, media:null },
    { id:2, from:"alpha", body:"", created_at:"2026-12-23T04:00:00Z", reply_to:null,
      media:{ id:"media-old", kind:"file", mime:"text/plain", name:null, size:"4", sha256:null } },
    { id:3, from:"alpha", body:"", created_at:"2026-12-23T04:00:00Z", reply_to:null, media:"namasaja.txt" },
    mediaMsg(4,"after.png","image","image/png",PNG),
  ], chunks:{ "media-old":{bytes:Buffer.from("lama")}, "media-4":{bytes:PNG} } });
  await sleep(40);
  assert.equal(r.msgsEl.children.length, 4, "poison + old metadata + later attachment all render");
  assert.ok(r.msgsEl.children[1].querySelector(".room-media-download"), "old metadata card has download");
  assert.ok(r.msgsEl.children[2].textContent.includes("namasaja.txt"), "string media card names file");
  // Old metadata download learns size from chunk answer, toasts.
  r.msgsEl.children[1].querySelector(".room-media-download").click();
  await sleep(60);
  assert.ok(r.toasts.some(m=>m.includes("tersimpan di") && m.includes("Downloads")),
    `old-metadata download toast name+folder: ${r.toasts.join(" | ")}`);
  // Incomplete (no id) download fails honestly with toast.
  r.msgsEl.children[2].querySelector(".room-media-download").click();
  await sleep(60);
  assert.ok(r.toasts.some(m=>m.includes("gagal") && m.includes("namasaja.txt")),
    "incomplete download failure toasted with name");
  ok("poison/old/string metadata render; download success+fail toasted");
}

// 3. room_info 500 or hanging must not block the stream.
for (const [label, extra] of [
  ["500", { roomchat_room_info: async()=>({status:500, body:{message:"boom"}}) }],
  ["hang", { roomchat_room_info: async()=>"hang" }],
]) {
  const r = await setup({ messages:[mediaMsg(1,"x.png","image","image/png",PNG)],
    chunks:{"media-1":{bytes:PNG}}, rpcExtra: extra });
  assert.equal(r.msgsEl.children.length, 1, `info ${label}: attachment still renders`);
  ok(`room_info ${label} does not block attachments`);
}

// 4. Slow + failing fetch: card first, retry heals, download toast.
{
  const slow = { bytes: PNG, delay: 250 };
  const r = await setup({ messages:[mediaMsg(1,"slow.png","image","image/png",PNG)],
    chunks:{ "media-1": slow } });
  const row = r.msgsEl.children[0];
  assert.ok(row?.querySelector(".room-media-download"), "card+download before bytes arrive");
  assert.ok(row.textContent.includes("Memuat"), "loading state visible");
  await sleep(400);
  assert.ok(row.querySelector("img"), "slow preview eventually paints");

  const bad = { bytes: PNG, fail: true };
  const r2 = await setup({ messages:[mediaMsg(1,"bad.png","image","image/png",PNG)],
    chunks:{ "media-1": bad } });
  await sleep(40);
  const row2 = r2.msgsEl.children[0];
  assert.ok(row2.textContent.includes("gagal dimuat"), "fetch failure explained on card");
  assert.equal(row2.querySelector(".room-media-retry").classList.contains("hidden"), false,
    "retry visible after failure");
  row2.querySelector(".room-media-download").click();
  await sleep(60);
  assert.ok(r2.toasts.some(m=>m.includes("gagal") && m.includes("bad.png")),
    "download failure toasted with name");
  bad.fail = false;
  row2.querySelector(".room-media-retry").click();
  await sleep(80);
  assert.ok(row2.querySelector("img"), "retry after heal paints preview");
  ok("slow fetch card-first; fail explained + retry + fail toast");
}

// 5. Weird/reserved names download safely; success toast exact.
{
  const r = await setup({ messages:[
      mediaMsg(1,"CON.txt","file","text/plain",Buffer.from("x")),
      mediaMsg(2,"../jahat/laporan:final?.pdf","file","application/pdf",Buffer.from("%PDF")) ],
    chunks:{ "media-1":{bytes:Buffer.from("x")}, "media-2":{bytes:Buffer.from("%PDF")} } });
  await sleep(30);
  assert.equal(r.mod.safeDownloadName("CON.txt"), "_CON.txt");
  assert.equal(r.mod.safeDownloadName("../jahat/laporan:final?.pdf"), "laporan_final_.pdf");
  assert.equal(r.mod.safeDownloadName(""), "download");
  assert.equal(r.mod.mediaRenderPlan("file","audio/ogg","v.ogg"), "audio");
  assert.deepEqual(r.mod.normalizeMedia({id:7,size:"12"}),
    { id:"7", kind:"", mime:"", name:"", size:12, sha256:"" });
  r.msgsEl.children[0].querySelector(".room-media-download").click();
  await sleep(60);
  assert.ok(r.toasts.some(m=>m.includes("_CON.txt") && m.includes("Downloads")),
    `success toast saved name+folder: ${r.toasts.join(" | ")}`);
  ok("weird names safe; success toast name+Downloads folder");
}

// 6. Below-the-fold arrivals get a pill; re-poll never duplicates.
{
  const msgs = [mediaMsg(1,"x.png","image","image/png",PNG)];
  const r = await setup({ messages: msgs, chunks:{"media-1":{bytes:PNG}}, scrollTop: 0 });
  const pill = r.body.querySelector(".room-new-msg") || r.$("room-new-msg");
  assert.ok(pill && !pill.classList.contains("hidden"), "new-message pill visible");
  assert.ok(pill.textContent.includes("1"), "pill counts new messages");
  await r.tick(); await r.tick();
  assert.equal(r.msgsEl.children.length, 1, "re-poll adds no duplicate rows");
  pill.click();
  assert.ok(pill.classList.contains("hidden"), "pill click scrolls + hides");
  ok("below-fold pill + dedupe on re-poll");
}
console.log(`\nALL ${passed} CHECKS PASSED`);
process.exit(0);
