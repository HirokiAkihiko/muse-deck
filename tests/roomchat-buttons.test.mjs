// Roomchat danger buttons (close/reopen/delete/leave) regression:
// they must never fail silently. Field report on build a031e30:
// "tombol tutup room/keluar room/hapus room dll tidak berfungsi".
// Root causes covered here:
//  1. Old Supabase schema (close/delete/leave RPCs do not exist
//     yet) + feedback only in the status line at the top of a long
//     page = confirm modal, 404, nothing visible at the button.
//     Now: gated at click time with a toast, no modal, no RPC.
//  2. Stale stored role + old schema: presence knows the real
//     role but the desktop never derived it, so owner buttons
//     stayed disabled forever. Now derived from presence.
//  3. A second askModal overwrote the first resolver, leaving its
//     handler awaiting forever. Now the first settles as cancelled.
//  4. The modal backdrop lived inside #app, which main.ts makes
//     inert while another overlay is open: visible but unclickable.
//     Now portalled to <body> like every other overlay.
//  5. Any RPC failure on these buttons is toasted, not just
//     written to the off-screen status line.
// Run: node tests/roomchat-buttons.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const html = readFileSync(join(root, "index.html"), "utf8");

// Transpile the real sources (typescript is a direct devDep) with
// the Tauri invoke stubbed out; everything else is production code.
const dir = mkdtempSync(join(tmpdir(), "roomchat-buttons-"));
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

let passed = 0;
const ok = (l) => console.log(`PASS ${++passed} ${l}`);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

class El {
  constructor(tag, id = "", cls = "") {
    this.tagName = tag.toUpperCase(); this.id = id;
    this._cls = new Set(cls.split(/\s+/).filter(Boolean));
    this.dataset = {}; this.style = {}; this.children = [];
    this.parentElement = null;
    this._listeners = {}; this.value = ""; this.textContent = "";
    this._innerHTML = ""; this.disabled = false; this.isConnected = true;
    this.options = []; this.files = []; this.open = false;
    this.scrollHeight = 0; this.scrollTop = 0; this.clientHeight = 0;
    this.type = tag === "input" ? "text" : ""; this.maxLength = 0;
    const self = this;
    this.classList = {
      add: (...c) => c.forEach((x) => self._cls.add(x)),
      remove: (...c) => c.forEach((x) => self._cls.delete(x)),
      contains: (c) => self._cls.has(c),
      toggle: (c, force) => {
        const on = force === undefined ? !self._cls.has(c) : !!force;
        if (on) self._cls.add(c); else self._cls.delete(c);
        return on;
      },
    };
  }
  get className() { return [...this._cls].join(" "); }
  set className(v) { this._cls = new Set(String(v).split(/\s+/).filter(Boolean)); }
  get innerHTML() { return this._innerHTML; }
  set innerHTML(v) { this._innerHTML = String(v); this.children = []; }
  get firstElementChild() { return this.children[0] ?? null; }
  addEventListener(type, fn) { (this._listeners[type] ??= []).push(fn); }
  dispatch(type, ev = {}) {
    const e = { target: this, preventDefault() {}, key: "", shiftKey: false, ...ev };
    for (const fn of this._listeners[type] ?? []) fn(e);
  }
  click() { if (!this.disabled) this.dispatch("click"); }
  focus() { document.activeElement = this; }
  select() {}
  appendChild(c) { c.parentElement = this; this.children.push(c); return c; }
  remove() {}
  setAttribute() {} removeAttribute() {}
  querySelector() { return null; }
  querySelectorAll() { return []; }
  closest() { return null; }
}

let scenario = 0;
/** Fresh DOM + store + fetch mock, then initRoomchat for real. */
async function setup({ storedRole, rpc }) {
  const byId = new Map();
  for (const m of html.matchAll(/<(\w+)[^>]*\bid="([^"]+)"[^>]*>/g)) {
    const cls = /class="([^"]*)"/.exec(m[0])?.[1] ?? "";
    byId.set(m[2], new El(m[1], m[2], cls));
  }
  const ownerOnly = [...byId.values()].filter((e) => e._cls.has("room-owner-only"));
  const body = new El("body");
  globalThis.document = {
    activeElement: null, documentElement: new El("html"), body,
    getElementById: (id) => byId.get(id) ?? null,
    createElement: (tag) => new El(tag),
    querySelectorAll: (sel) => (sel === ".room-owner-only" ? ownerOnly : []),
    addEventListener() {}, execCommand() {},
  };
  globalThis.window = { setInterval: () => 0 };
  Object.defineProperty(globalThis, "navigator", {
    value: { language: "id", clipboard: { writeText: async () => {} } },
    configurable: true,
  });
  globalThis.MutationObserver = class { observe() {} };
  const store = new Map();
  globalThis.localStorage = {
    getItem: (k) => store.get(k) ?? null,
    setItem: (k, v) => store.set(k, String(v)),
  };
  store.set("muse-deck.roomchat", JSON.stringify({
    url: "https://example.supabase.co", anon: "sb_publishable_testkey123456",
    rooms: [{ room: "room-abc", token: "tok", name: "Dre", title: "Tes",
              mode: "parallel", role: storedRole, closed: false, links: {} }],
    active: "room-abc\nDre", lastName: "Dre",
  }));
  const calls = [];
  globalThis.fetch = async (url) => {
    const fn = String(url).split("/rpc/")[1];
    calls.push(fn);
    const res = rpc(fn);
    return {
      ok: res.status < 300, status: res.status,
      text: async () => JSON.stringify(res.body),
    };
  };
  const toasts = [];
  const mod = await import(
    `${pathToFileURL(join(dir, "roomchat.mjs")).href}?s=${++scenario}`);
  mod.initRoomchat(() => [], (m) => toasts.push(m));
  await sleep(60); // initial poll settles
  return { $: (id) => byId.get(id), body, calls, toasts, store };
}

const newSchema = (role) => (fn) => ({
  status: 200,
  body: {
    roomchat_room_info: { title: "Tes", mode: "parallel", closed: false, role,
      members: [{ name: "Dre", role, online: true, revoked: false }] },
    roomchat_check: { messages: [], mode: "parallel", closed: false },
    roomchat_task_list: { tasks: [] },
    roomchat_close_room: { room: "room-abc", closed: true },
    roomchat_delete_room: { room: "room-abc", deleted: true },
    roomchat_leave: { room: "room-abc", revoked: true },
  }[fn] ?? {},
});

// Old schema: room_info/close/delete/leave do not exist (404);
// presence still lists Dre with the server's real role.
const oldSchema = (serverRole) => (fn) => {
  const body = {
    roomchat_presence: { members: [{ name: "Dre", role: serverRole, online: true }] },
    roomchat_check: { messages: [], mode: "parallel", closed: false },
    roomchat_task_list: { tasks: [] },
  }[fn];
  return body
    ? { status: 200, body }
    : { status: 404, body: { message: `Could not find the function public.${fn} in the schema cache` } };
};

// 1. Owner, new schema: close/delete go modal -> RPC -> toast.
{
  const { $, body, calls, toasts } = await setup({
    storedRole: "owner", rpc: newSchema("owner") });
  assert.equal($("room-close-btn").disabled, false);
  assert.equal($("room-delete-btn").disabled, false);
  assert.equal($("room-leave-btn").disabled, true, "owner cannot leave");
  $("room-close-btn").click();
  await sleep(10);
  assert.equal($("room-modal-backdrop").classList.contains("hidden"), false,
    "close opens the confirm modal");
  assert.equal($("room-modal-backdrop").parentElement, body,
    "modal backdrop is portalled to <body>, outside inert-able #app");
  $("room-modal-confirm").click();
  await sleep(40);
  assert.ok(calls.includes("roomchat_close_room"), "close RPC fired");
  assert.ok(toasts.some((m) => m.includes("ditutup")), "close outcome toasted");
  ok("owner: close modal -> RPC -> visible toast; modal outside #app");
}

// 2. Member, new schema: owner buttons disabled, leave works.
{
  const { $, calls, toasts } = await setup({
    storedRole: "agent", rpc: newSchema("agent") });
  assert.equal($("room-close-btn").disabled, true);
  assert.equal($("room-delete-btn").disabled, true);
  assert.equal($("room-leave-btn").disabled, false);
  assert.equal($("room-owner-note").classList.contains("hidden"), false,
    "non-owner sees why owner buttons are disabled");
  $("room-leave-btn").click();
  await sleep(10);
  assert.equal($("room-modal-backdrop").classList.contains("hidden"), false);
  $("room-modal-confirm").click();
  await sleep(40);
  assert.ok(calls.includes("roomchat_leave"), "leave RPC fired");
  assert.ok(toasts.some((m) => m.includes("keluar")), "leave outcome toasted");
  ok("member: owner buttons disabled+explained, leave modal -> RPC -> toast");
}

// 3. Old schema + stale stored role "agent", server says owner:
//    role is derived from presence, and close/delete/leave are
//    gated at click time (toast, no modal, no doomed RPC).
{
  const { $, calls, toasts, store } = await setup({
    storedRole: "agent", rpc: oldSchema("owner") });
  assert.equal($("room-close-btn").disabled, false,
    "owner buttons enabled once presence corrects the stale role");
  assert.equal($("room-leave-btn").disabled, true, "owner cannot leave");
  const saved = JSON.parse(store.get("muse-deck.roomchat"));
  assert.equal(saved.rooms[0].role, "owner", "corrected role persisted");
  calls.length = 0; toasts.length = 0;
  $("room-close-btn").click();
  await sleep(20);
  assert.equal($("room-modal-backdrop").classList.contains("hidden"), true,
    "no confirm modal for an RPC that cannot exist yet");
  assert.ok(!calls.includes("roomchat_close_room"), "no doomed close RPC");
  assert.ok(toasts.some((m) => m.includes("schema.sql")),
    "click explains the schema.sql re-Run in a toast");
  assert.ok($("room-status").textContent.includes("schema.sql"),
    "full instruction also in the status line");
  ok("old schema + stale role: role derived, buttons gated loudly");
}

// 4. Old schema, member: leave is gated the same way.
{
  const { $, calls, toasts } = await setup({
    storedRole: "agent", rpc: oldSchema("agent") });
  assert.equal($("room-leave-btn").disabled, false);
  calls.length = 0; toasts.length = 0;
  $("room-leave-btn").click();
  await sleep(20);
  assert.equal($("room-modal-backdrop").classList.contains("hidden"), true);
  assert.ok(!calls.includes("roomchat_leave"));
  assert.ok(toasts.some((m) => m.includes("schema.sql")));
  ok("old schema member: leave gated with toast, no silent 404");
}

// 5. RPC failure (server rejects): toasted, not silent.
{
  const rpc = (fn) => fn === "roomchat_close_room"
    ? { status: 400, body: { message: "roomchat: only the room owner can close the room" } }
    : newSchema("owner")(fn);
  const { $, toasts } = await setup({ storedRole: "owner", rpc });
  $("room-close-btn").click();
  await sleep(10);
  $("room-modal-confirm").click();
  await sleep(40);
  assert.ok(toasts.some((m) => m.includes("only the room owner")),
    "server rejection is toasted at the button");
  ok("close rejected by server: error toasted, never silent");
}

// 6. Second askModal settles the first as cancelled instead of
//    leaving its handler awaiting forever.
{
  const { $, calls } = await setup({
    storedRole: "owner", rpc: newSchema("owner") });
  $("room-close-btn").click();
  await sleep(10);
  assert.equal($("room-modal-title").textContent, "Tutup room ini?");
  // Bypass the backdrop the way a keyboard/programmatic path can.
  $("room-delete-btn").click();
  await sleep(10);
  assert.equal($("room-modal-title").textContent, "Hapus room ini selamanya?");
  $("room-modal-confirm").click();
  await sleep(40);
  assert.ok(calls.includes("roomchat_delete_room"), "second action runs");
  assert.ok(!calls.includes("roomchat_close_room"),
    "first action settled as cancelled, never fired");
  ok("double askModal: first settles cancelled, second completes");
}

console.log(`\nALL ${passed} CHECKS PASSED`);
