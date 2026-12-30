// RPC timeout + media popup focus trap regression (2026-12-23).
// Roots: (1) every RPC shared one 15 s deadline, so a healthy but
// slow 512 KiB media chunk (~700 KB base64) aborted mid-transfer
// and a download restarted from chunk 0; (2) the timer was
// cleared as soon as fetch() resolved, so a body that stalled
// after the headers hung the read — and poll/upload with it —
// forever; (3) the media popup claimed aria-modal but Tab walked
// straight out into the stream behind it, and closing dropped
// focus to <body> instead of back to the card that opened it.
// Contract: deadline per RPC kind (chunk >> finish > poll), body
// read inside the timer, Tab wraps inside the popup, focus is
// restored to the opener on close.
// Run: node tests/roomchat-rpc-timeout-popup.test.mjs
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const html = readFileSync(join(root, "index.html"), "utf8");
const dir = mkdtempSync(join(tmpdir(), "roomchat-timeout-popup-"));
const transpile = (rel) => ts.transpileModule(
  readFileSync(join(root, rel), "utf8"),
  { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 } },
).outputText;
writeFileSync(join(dir, "tauri-stub.mjs"), "export const invoke = async () => null;\n");
writeFileSync(join(dir, "i18n.mjs"), transpile("src/i18n.ts"));
writeFileSync(join(dir, "room-server.mjs"), transpile("src/room-server.ts"));
writeFileSync(join(dir, "roomchat.mjs"), transpile("src/roomchat.ts")
  .replace('from "@tauri-apps/api/core"', 'from "./tauri-stub.mjs"')
  .replace('from "./i18n"', 'from "./i18n.mjs"')
  .replace('from "./room-server"', 'from "./room-server.mjs"'));

// Capture every timer roomchat registers so a 120 s deadline can
// be inspected — and fired by hand — without waiting for it.
const realSetTimeout = setTimeout;
const realClearTimeout = clearTimeout;
const sleep = (ms) => new Promise((r) => realSetTimeout(r, ms));
let timers = [];
globalThis.setTimeout = (fn, ms, ...args) => {
  const rec = { fn, ms, cleared: false, fired: false, id: null };
  rec.id = realSetTimeout(() => { rec.fired = true; fn(...args); }, ms);
  rec.id.unref?.();
  timers.push(rec);
  return rec;
};
globalThis.clearTimeout = (rec) => {
  if (rec && typeof rec === "object" && "id" in rec) {
    rec.cleared = true;
    realClearTimeout(rec.id);
  } else realClearTimeout(rec);
};

class El {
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
    this.tabIndex = ["button", "input", "select", "textarea", "a"].includes(tag) ? 0 : -1;
    const self = this;
    this.classList = { add: (...c) => c.forEach((x) => self._cls.add(x)),
      remove: (...c) => c.forEach((x) => self._cls.delete(x)),
      contains: (c) => self._cls.has(c),
      toggle: (c, f) => { const on = f === undefined ? !self._cls.has(c) : !!f;
        on ? self._cls.add(c) : self._cls.delete(c); return on; } };
  }
  get className() { return [...this._cls].join(" "); }
  set className(v) { this._cls = new Set(String(v).split(/\s+/).filter(Boolean)); }
  get textContent() { return this._text + this.children.map((c) => c.textContent).join(""); }
  set textContent(v) { this._text = String(v ?? ""); this.children = []; }
  get innerHTML() { return this._innerHTML; }
  set innerHTML(v) { this._innerHTML = String(v); if (!v) this.children = []; }
  get firstElementChild() { return this.children[0] ?? null; }
  addEventListener(t, fn) { (this._listeners[t] ??= []).push(fn); }
  removeEventListener(t, fn) { this._listeners[t] = (this._listeners[t] || []).filter((f) => f !== fn); }
  dispatch(t, ev = {}) { const e = { target: this, preventDefault() {}, stopPropagation() { this._stop = true; }, key: "", shiftKey: false, ...ev };
    let el = this; while (el && !e._stop) { for (const fn of [...(el._listeners?.[t] ?? [])]) fn(e); el = el.parentElement; } }
  click() { if (!this.disabled) this.dispatch("click"); }
  focus() { globalThis.document.activeElement = this; }
  select() {} setAttribute(k, v) { this.attrs[k] = String(v); if (k === "id") this.id = v;
    if (k === "tabindex") this.tabIndex = Number(v); }
  getAttribute(k) { return this.attrs[k] ?? null; } removeAttribute(k) { delete this.attrs[k]; }
  hasAttribute(k) { return k in this.attrs; }
  appendChild(c) { c.parentElement = this; c.isConnected = true; this.children.push(c); return c; }
  append(...cs) { cs.forEach((c) => this.appendChild(c)); }
  prepend(c) { c.parentElement = this; this.children.unshift(c); }
  before(c) { const p = this.parentElement; if (p) { c.parentElement = p; p.children.splice(p.children.indexOf(this), 0, c); } }
  after(c) { const p = this.parentElement; if (p) { c.parentElement = p; p.children.splice(p.children.indexOf(this) + 1, 0, c); } }
  insertBefore(c, ref) { c.parentElement = this; const i = ref ? this.children.indexOf(ref) : -1;
    i < 0 ? this.children.push(c) : this.children.splice(i, 0, c); return c; }
  remove() { const p = this.parentElement; if (p) p.children = p.children.filter((c) => c !== this);
    this.parentElement = null; this.isConnected = false; }
  querySelector(sel) { return this.querySelectorAll(sel)[0] ?? null; }
  querySelectorAll(sel) {
    const out = []; const match = (el) => {
      if (sel.startsWith(".")) return el._cls.has(sel.slice(1));
      if (sel.startsWith("#")) return el.id === sel.slice(1);
      return el.tagName === sel.toUpperCase(); };
    const walk = (el) => { for (const c of el.children) { if (match(c)) out.push(c); walk(c); } };
    walk(this); return out; }
  closest(sel) { let el = this; while (el) { if (sel.startsWith(".") ? el._cls?.has(sel.slice(1)) : el.tagName === sel.toUpperCase()) return el; el = el.parentElement; } return null; }
}

const PNG = Buffer.from("89504e470d0a1a0a0000000d49484452", "hex");
let scenario = 0;
// chunkMode: "ok" | "slow-body" (headers now, body later) |
// "hang-body" (body only settles when the deadline aborts it).
async function setup({ chunkMode = "ok" } = {}) {
  timers = [];
  const byId = new Map();
  for (const m of html.matchAll(/<(\w+)[^>]*\bid="([^"]+)"[^>]*>/g)) {
    const cls = /class="([^"]*)"/.exec(m[0])?.[1] ?? "";
    byId.set(m[2], new El(m[1], m[2], cls));
  }
  const body = new El("body");
  const ownerOnly = [...byId.values()].filter((e) => e._cls.has("room-owner-only"));
  const docListeners = new Map();
  globalThis.document = { activeElement: null, documentElement: new El("html"), body,
    getElementById: (id) => byId.get(id) ?? body.querySelector("#" + id) ?? null,
    createElement: (t) => new El(t),
    querySelectorAll: (s) => s === ".room-owner-only" ? ownerOnly : body.querySelectorAll(s),
    querySelector: (s) => body.querySelector(s),
    addEventListener(t, fn) { (docListeners.get(t) ?? docListeners.set(t, []).get(t)).push(fn); },
    removeEventListener(t, fn) { docListeners.set(t, (docListeners.get(t) || []).filter((f) => f !== fn)); },
    execCommand() { return true; } };
  globalThis.window = { setInterval: () => 0, setTimeout: globalThis.setTimeout,
    clearTimeout: globalThis.clearTimeout, innerHeight: 800 };
  Object.defineProperty(globalThis, "navigator",
    { value: { language: "id", clipboard: { writeText: async () => {} } }, configurable: true });
  globalThis.MutationObserver = class { observe() {} };
  const store = new Map();
  globalThis.localStorage = { getItem: (k) => store.get(k) ?? null,
    setItem: (k, v) => store.set(k, String(v)) };
  store.set("muse-deck.roomchat", JSON.stringify({ url: "https://example.supabase.co",
    anon: "sb_publishable_testkey123456",
    rooms: [{ room: "room-abc", token: "tok", name: "Dre", title: "Tes", mode: "parallel", role: "owner", closed: false, links: {} }],
    active: "room-abc\nDre", lastName: "Dre" }));
  const calls = [];
  globalThis.fetch = async (url, opts) => {
    const fn = String(url).split("/rpc/")[1];
    // rpc() registers its deadline immediately before fetch().
    calls.push({ fn, timer: timers[timers.length - 1], signal: opts?.signal });
    const bodyIn = JSON.parse(opts?.body ?? "{}");
    let out = {};
    if (fn === "roomchat_room_info") out = { title: "Tes", mode: "parallel", closed: false, role: "owner",
      members: [{ name: "Dre", role: "owner", online: true, revoked: false }] };
    else if (fn === "roomchat_check") out = { messages: (bodyIn.p_after_id ?? 0) < 1 ? [{
      id: 1, from: "alpha", body: "", created_at: "2026-12-23T04:00:00Z", reply_to: null,
      media: { id: "media-1", kind: "image", mime: "image/png", name: "a.png",
        size: PNG.length, sha256: createHash("sha256").update(PNG).digest("hex") } }] : [],
      mode: "parallel", closed: false };
    else if (fn === "roomchat_task_list") out = { tasks: [] };
    else if (fn === "roomchat_media_get_chunk") {
      out = { media_id: "media-1", seq: 0, chunks: 1, size: PNG.length,
        data_b64: PNG.toString("base64") };
      if (chunkMode === "slow-body") return { ok: true, status: 200,
        text: async () => { await sleep(300); return JSON.stringify(out); } };
      if (chunkMode === "hang-body") return { ok: true, status: 200,
        text: () => new Promise((_, rej) =>
          opts?.signal?.addEventListener?.("abort", () => rej(new Error("aborted")))) };
    }
    return { ok: true, status: 200, text: async () => JSON.stringify(out) };
  };
  const toasts = [];
  const msgsEl = byId.get("room-messages");
  byId.get("panel-room")?.classList.remove("hidden");
  const mod = await import(`${pathToFileURL(join(dir, "roomchat.mjs")).href}?s=${++scenario}`);
  mod.initRoomchat(() => [], (m) => toasts.push(m));
  await sleep(80);
  const keydown = (key, shiftKey = false) => {
    const e = { key, shiftKey, defaultPrevented: false,
      preventDefault() { this.defaultPrevented = true; } };
    for (const fn of [...(docListeners.get("keydown") || [])]) fn(e);
    return e;
  };
  return { byId, body, calls, toasts, mod, msgsEl, keydown,
    keydownCount: () => (docListeners.get("keydown") || []).length };
}

let passed = 0;
const ok = (l) => console.log(`PASS ${++passed} ${l}`);

// 1. Deadline per kind: chunk/finish 120s, begin 60s, rest short.
// (Finish/begin raised 2026-12-23: bulk-attach finalize timeout;
// the client must not abort a finalize the server still completes.)
{
  const r = await setup();
  assert.equal(typeof r.mod.rpcTimeoutMs, "function", "rpcTimeoutMs exported");
  assert.equal(r.mod.rpcTimeoutMs("roomchat_media_chunk"), 120_000, "upload chunk");
  assert.equal(r.mod.rpcTimeoutMs("roomchat_media_get_chunk"), 120_000, "download chunk");
  assert.equal(r.mod.rpcTimeoutMs("roomchat_media_finish"), 120_000, "finish hashes server-side");
  assert.equal(r.mod.rpcTimeoutMs("roomchat_media_begin"), 60_000, "begin may sweep expired uploads");
  for (const fn of ["roomchat_check", "roomchat_presence", "roomchat_heartbeat",
      "roomchat_post", "roomchat_what_is_this"])
    assert.equal(r.mod.rpcTimeoutMs(fn), 15_000, `${fn} stays short`);
  const check = r.calls.find((c) => c.fn === "roomchat_check");
  assert.equal(check.timer.ms, 15_000, "poll really armed at 15 s");
  assert.equal(check.timer.cleared, true, "poll timer cleared after body read");
  ok("deadline per kind: chunk/finish 120s, begin 60s, poll/etc 15s");
}

// 2. Slow chunk body: headers fast, body takes its time — the
//    chunk deadline must cover it without aborting, then clear.
{
  const r = await setup({ chunkMode: "slow-body" });
  const chunk = r.calls.find((c) => c.fn === "roomchat_media_get_chunk");
  assert.ok(chunk, "chunk fetch started");
  assert.equal(chunk.timer.ms, 120_000, "chunk armed at 120 s, not 15 s");
  assert.equal(chunk.timer.cleared, false,
    "timer still armed while body is streaming (body inside timer)");
  assert.equal(chunk.signal.aborted, false, "slow chunk not aborted");
  await sleep(400);
  assert.equal(chunk.timer.cleared, true, "timer cleared once body landed");
  assert.ok(r.msgsEl.children[0]?.querySelector("img"), "slow preview eventually paints");
  ok("slow chunk body survives inside its 120s deadline");
}

// 3. Hung chunk body: deadline firing must settle the read as a
//    failure (retry offered), never hang forever.
{
  const r = await setup({ chunkMode: "hang-body" });
  const chunk = r.calls.find((c) => c.fn === "roomchat_media_get_chunk");
  assert.equal(chunk.timer.cleared, false, "timer armed during hung body");
  chunk.timer.fn(); // the deadline fires
  await sleep(60);
  assert.equal(chunk.signal.aborted, true, "deadline aborted the body read");
  const row = r.msgsEl.children[0];
  assert.ok(row, "row still renders after chunk timeout");
  assert.ok(!row.querySelector(".room-media-retry").classList.contains("hidden"),
    "retry offered after chunk timeout, not a silent hang");
  ok("hung chunk body settles as failure at the deadline");
}

// 4. Popup focus trap: Tab wraps, outside focus is pulled in,
//    hidden/disabled buttons are skipped, close restores focus.
{
  const r = await setup();
  await sleep(60);
  const openBtn = r.msgsEl.children[0].querySelector(".room-media-open");
  const handlersBefore = r.keydownCount();
  openBtn.focus();
  openBtn.click();
  await sleep(40);
  const pop = r.body.querySelector(".room-media-popup");
  assert.ok(pop, "popup opens");
  const close = pop.querySelector(".room-media-popup-close");
  const download = pop.querySelector(".room-media-download");
  const retry = pop.querySelector(".room-media-retry");
  assert.ok(retry.classList.contains("hidden"), "retry hidden until a load fails");
  assert.equal(document.activeElement, close, "focus starts on close");

  // Natural Tab inside the popup is left alone.
  let e = r.keydown("Tab");
  assert.equal(e.defaultPrevented, false, "Tab close->download not intercepted");
  // Last focusable (download; hidden retry skipped) wraps to first.
  download.focus();
  e = r.keydown("Tab");
  assert.equal(e.defaultPrevented, true, "Tab on last is trapped");
  assert.equal(document.activeElement, close, "Tab wraps download -> close");
  // Shift+Tab on first wraps to last.
  e = r.keydown("Tab", true);
  assert.equal(e.defaultPrevented, true, "Shift+Tab on first is trapped");
  assert.equal(document.activeElement, download, "Shift+Tab wraps close -> download");
  // Focus that escaped (backdrop click, disabled button) is pulled back.
  openBtn.focus();
  e = r.keydown("Tab");
  assert.equal(e.defaultPrevented, true, "Tab from outside is trapped");
  assert.equal(document.activeElement, close, "outside Tab pulls to first");
  openBtn.focus();
  e = r.keydown("Tab", true);
  assert.equal(document.activeElement, download, "outside Shift+Tab pulls to last");
  // Disabled download drops out: close is the only stop left.
  download.disabled = true;
  close.focus();
  e = r.keydown("Tab");
  assert.equal(e.defaultPrevented, true, "Tab trapped with one focusable");
  assert.equal(document.activeElement, close, "focus stays on the only button");
  download.disabled = false;

  // Escape closes, unregisters the trap, restores opener focus.
  e = r.keydown("Escape");
  assert.equal(r.body.querySelector(".room-media-popup"), null, "Escape closes popup");
  assert.equal(document.activeElement, openBtn, "focus restored to opener");
  assert.equal(r.keydownCount(), handlersBefore, "trap handler unregistered");

  // Close button restores focus the same way.
  openBtn.focus();
  openBtn.click();
  await sleep(40);
  r.body.querySelector(".room-media-popup-close").click();
  assert.equal(r.body.querySelector(".room-media-popup"), null, "close button closes");
  assert.equal(document.activeElement, openBtn, "focus restored after close button");
  ok("popup Tab trap wraps, pulls outside focus in, restores opener");
}

for (const rec of timers) realClearTimeout(rec.id);
globalThis.setTimeout = realSetTimeout;
globalThis.clearTimeout = realClearTimeout;
console.log(`roomchat-rpc-timeout-popup: ${passed} passed`);
