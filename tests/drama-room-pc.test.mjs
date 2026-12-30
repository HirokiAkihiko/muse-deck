// Tim Drama group parity on desktop (Android drama8/9):
// mention chips, episode progress strip synced to room tasks,
// role work status from persisted pending mentions, and per-role
// AI activation reusing the tick-account setup flow.
// Run: node tests/drama-room-pc.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const dir = mkdtempSync(join(tmpdir(), "drama-room-pc-"));
const transpile = (rel) => ts.transpileModule(
  read(rel),
  { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 } },
).outputText;
writeFileSync(join(dir, "tauri-stub.mjs"), "export const invoke = async () => null;\n");
writeFileSync(join(dir, "i18n.mjs"), transpile("src/i18n.ts"));
writeFileSync(join(dir, "room-server.mjs"), transpile("src/room-server.ts"));
writeFileSync(join(dir, "roomchat.mjs"), transpile("src/roomchat.ts")
  .replace('from "@tauri-apps/api/core"', 'from "./tauri-stub.mjs"')
  .replace('from "./i18n"', 'from "./i18n.mjs"')
  .replace('from "./room-server"', 'from "./room-server.mjs"'));
globalThis.document = { documentElement: {}, querySelectorAll: () => [] };
Object.defineProperty(globalThis, "navigator", {
  value: { language: "id" }, configurable: true,
});
const rc = await import(pathToFileURL(join(dir, "roomchat.mjs")).href);

// ---- mention chips / parsing -----------------------------------
assert.deepEqual([...rc.DRAMA_MENTIONS],
  ["@Manager", "@Naskah", "@Produksi", "@Audio", "@Branding", "@Channel", "@all"]);
assert.deepEqual(rc.DRAMA_ROLES.map((r) => [r.key, r.short]), [
  ["manager", "Manager"], ["naskah", "Naskah"], ["video", "Produksi"],
  ["audio", "Audio"], ["branding", "Branding"], ["channel", "Channel"],
]);
assert.equal(rc.insertMention("", "@Manager"), "@Manager ");
assert.equal(rc.insertMention("gas", "@Naskah"), "gas @Naskah ");
assert.equal(rc.insertMention("gas ", "@all"), "gas @all ");
assert.deepEqual(rc.mentionedDramaRoles("@Manager gas @audio"),
  ["Manager", "Audio"]);
assert.deepEqual(rc.mentionedDramaRoles("@all gas"),
  ["Manager", "Naskah", "Produksi", "Audio", "Branding", "Channel"]);
assert.deepEqual(
  rc.mentionedDramaRoles("@all gas", ["Manager", "Audio"]),
  ["Manager", "Audio"], "@all only calls roles present in the room");
assert.deepEqual(rc.mentionedDramaRoles("@Managerx a@Naskah"), [],
  "word boundaries: no partial/email mentions");
assert.deepEqual(rc.directMentionedDramaRoles("@all @Branding gas"),
  ["Branding"], "direct calls tracked even before the role joins");
ok("mention chips fixed order, insert fills, @all/@Role parsing");
assert.match(rc.jalankanTimText(), /@Manager jalankan tim/);
for (const s of ["@Naskah","@Produksi","@Audio","@Branding","@Channel"])
  assert.ok(rc.jalankanTimText().includes(s), "Jalankan Tim calls "+s);
assert.match(rc.jalankanTimText(), /Jangan menunggu @all/);
assert.match(rc.pingRoleText("Channel"), /^@Channel ping/);
assert.deepEqual(rc.directMentionedDramaRoles("@Channel upload"), ["Channel"]);
ok("drama11 Jalankan Tim + ping + @Channel parsing");

// ---- episode progress ------------------------------------------
assert.deepEqual([...rc.EPISODE_STAGES], [
  "Brief", "Naskah", "Adegan", "Audio",
  "Thumbnail", "QC", "Approve Director", "Upload",
]);
assert.equal(rc.episodeTaskTitle("QC"), "🎬 Episode · QC");
assert.equal(rc.stageFromTaskTitle("🎬 Episode · Approve Director"),
  "Approve Director");
assert.equal(rc.stageFromTaskTitle("🎬 Episode · Lainnya"), null);
assert.equal(rc.stageFromTaskTitle("tugas biasa"), null);
assert.equal(rc.stageToTaskStatus(0), "open");
assert.equal(rc.stageToTaskStatus(1), "doing");
assert.equal(rc.stageToTaskStatus(2), "done");
assert.equal(rc.taskStatusToStage("blocked"), 1);
assert.equal(rc.taskStatusToStage("done"), 2);
assert.equal(rc.taskStatusToStage("open"), 0);
assert.deepEqual([0, 1, 2].map(rc.nextStageState), [1, 2, 0],
  "chip cycle Belum -> Proses -> Selesai -> Belum");
// Server task wins over the local board; no task = local.
const merged = rc.mergedStageStates(
  { Brief: 0, Naskah: 2, Audio: 2 },
  [{ title: "🎬 Episode · Brief", status: "done" },
   { title: "🎬 Episode · Naskah", status: "doing" },
   { title: "bukan episode", status: "done" }]);
assert.equal(merged.Brief, 2);
assert.equal(merged.Naskah, 1, "server doing beats local Selesai");
assert.equal(merged.Audio, 2, "stage without task follows local");
const prog = rc.episodeProgress(merged);
assert.deepEqual([prog.done, prog.total, prog.percent, prog.currentStage],
  [2, 8, 25, "Naskah"]);
assert.equal(rc.episodeProgress({}).percent, 0);
assert.equal(rc.episodeProgress({}).currentStage, "Brief");
const allDone = Object.fromEntries(rc.EPISODE_STAGES.map((s) => [s, 2]));
assert.deepEqual(
  [rc.episodeProgress(allDone).percent,
   rc.episodeProgress(allDone).currentStage], [100, null]);
ok("stages, task title/status mapping, server-wins merge, percent");

// ---- timdrama_pc_state parsing ---------------------------------
const td = rc.parseTimdramaPcState({
  episodeTitle: " Episode 7 ",
  stageStates: { Brief: 2, Naskah: "proses", QC: "done", Audio: "junk" },
  roleAssignments: { manager: "acc1", video: { accountId: "acc3" },
    audio: { id: "acc4" }, branding: "" },
  updatedAt: 123456,
  seriesBible: "tetap",
});
assert.equal(td.episodeTitle, "Episode 7");
assert.deepEqual(
  [td.stageStates.Brief, td.stageStates.Naskah,
   td.stageStates.QC, td.stageStates.Audio], [2, 1, 2, 0]);
assert.deepEqual(td.roleAssignments,
  { manager: "acc1", video: "acc3", audio: "acc4" });
assert.equal(td.updatedAt, 123456);
assert.equal(rc.parseTimdramaPcState("junk").episodeTitle, "");
assert.equal(rc.parseTimdramaPcState(null).stageStates.Upload, 0);
ok("timdrama_pc_state tolerant parse (title/stages/assignments)");

// ---- role work status derivation -------------------------------
const now = Date.parse("2026-12-28T10:00:00Z");
const work = (over) => rc.deriveRoleWorkStatus({
  pendingSinceMs: null, lastReplyMs: null, presence: null,
  memberExists: true, nowMs: now, ...over,
});
assert.equal(work({ pendingSinceMs: now - 5 * 60000 }), "working");
assert.equal(work({ pendingSinceMs: now - 10 * 60000 }), "late",
  ">= 10 min unanswered is late");
assert.equal(work({ pendingSinceMs: now - 5 * 60000,
  lastReplyMs: now - 60000 }), "replied");
assert.equal(work({ lastReplyMs: now - 3600000 }), "replied");
assert.equal(work({ presence: "ready" }), "ready");
assert.equal(work({ presence: "polling" }), "polling");
assert.equal(work({ presence: "listening" }), "polling");
assert.equal(work({ presence: "offline" }), "offline");
assert.equal(work({ presence: "online" }), "offline");
assert.equal(work({ memberExists: false }), "not-member");
assert.equal(rc.formatClockHHmm(
  new Date(2026, 11, 28, 9, 5).getTime()), "09:05");
ok("role work: working/late>=10m/replied/standby/polling/offline");

// ---- pending work persistence shape ----------------------------
assert.equal(rc.pendingWorkKey("room-abc", "Manager"),
  "room-abc|Manager");
assert.deepEqual(rc.parsePendingWork(
  '{"room-abc|Manager":{"since":100,"baseline":5},"x":{"since":0}}'),
  { "room-abc|Manager": { since: 100, baseline: 5 } });
assert.deepEqual(rc.parsePendingWork("bukan json"), {});
const pending = {
  "room-abc|Manager": { since: 100, baseline: 5 },
  "room-abc|Naskah": { since: 100, baseline: 5 },
  "room-lain|Manager": { since: 100, baseline: 5 },
};
const clearedOld = rc.clearPendingForReplies(pending, "room-abc",
  [{ id: 5, from: "Manager" }]);
assert.deepEqual(clearedOld.cleared, [],
  "reply at/before baseline never clears");
const clearedNew = rc.clearPendingForReplies(pending, "room-abc",
  [{ id: 7, from: "manager" }]);
assert.deepEqual(clearedNew.cleared, ["room-abc|Manager"]);
assert.ok(clearedNew.pending["room-abc|Naskah"]);
assert.ok(clearedNew.pending["room-lain|Manager"],
  "other rooms untouched");
assert.ok(pending["room-abc|Manager"], "input not mutated");
ok("pending key/parse, baseline-id clearing per room+role");

// ---- AI activation derivation ----------------------------------
const act = (over) => rc.aiActivationStatus({
  assigned: true, memberExists: false, presence: null,
  persistedActivated: false, hasReplied: false, ...over,
});
assert.equal(act({ assigned: false }), "not-assigned");
assert.equal(act({}), "not-activated");
assert.equal(act({ memberExists: true }), "member-no-setup");
assert.equal(act({ persistedActivated: true, presence: "ready" }),
  "active-ready");
assert.equal(act({ persistedActivated: true, presence: "polling" }),
  "active-polling");
assert.equal(act({ persistedActivated: true, presence: "offline" }),
  "active-offline", "standby expiry never un-activates");
assert.equal(rc.activationBelongsToAccount("acc1", "acc1"), true);
assert.equal(rc.activationBelongsToAccount("acc1", "acc2"), false,
  "changing assigned account resets activation");
assert.equal(rc.activationBelongsToAccount(null, "acc1"), false);
assert.deepEqual(rc.parseAiActivations(
  '{"room-abc|Manager":{"accountId":"acc1","at":42},"bad":{}}'),
  { "room-abc|Manager": { accountId: "acc1", at: 42 } });
const setup = rc.dramaRoleSetupText(rc.DRAMA_ROLES[0],
  "musedeck://room?room=r&name=Manager&token=x", "id");
assert.match(setup, /Ikut roomchat sebagai "Manager"/);
assert.match(setup, /@Manager atau @all/);
assert.match(setup, /Jangan upload tanpa approve Director/);
ok("AI activation states, account binding/reset, role setup text");

// ---- integration: real initRoomchat on a fake DOM --------------
class El {
  constructor(tag, id = "", cls = "") {
    this.tagName = tag.toUpperCase(); this.id = id;
    this._cls = new Set(cls.split(/\s+/).filter(Boolean));
    this.dataset = {}; this.style = {}; this.children = [];
    this.parentElement = null; this._listeners = {};
    this.value = ""; this.textContent = ""; this._innerHTML = "";
    this.disabled = false; this.isConnected = true;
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
    const e = { target: this, preventDefault() {}, key: "",
      shiftKey: false, ...ev };
    for (const fn of this._listeners[type] ?? []) fn(e);
  }
  click() { if (!this.disabled) this.dispatch("click"); }
  focus() { document.activeElement = this; }
  select() {}
  setSelectionRange() {}
  appendChild(c) { c.parentElement = this; this.children.push(c); return c; }
  append(...cs) { cs.forEach((c) => this.appendChild(c)); }
  insertBefore(c) { return this.appendChild(c); }
  after(c) { this.afterEl = c; }
  before(c) { this.beforeEl = c; }
  remove() {}
  setAttribute() {} removeAttribute() {}
  querySelector() { return null; }
  querySelectorAll() { return []; }
  closest() { return null; }
}
const html = read("index.html");
const byId = new Map();
for (const m of html.matchAll(/<(\w+)[^>]*\bid="([^"]+)"[^>]*>/g)) {
  const cls = /class="([^"]*)"/.exec(m[0])?.[1] ?? "";
  byId.set(m[2], new El(m[1], m[2], cls));
}
const chatHead = new El("div", "", "room-chat-head");
const composer = new El("div", "", "room-composer");
const chatCard = new El("section", "", "room-chat-card");
const ownerOnly = [...byId.values()].filter((e) => e._cls.has("room-owner-only"));
globalThis.document = {
  activeElement: null, documentElement: new El("html"),
  body: new El("body"),
  getElementById: (id) => byId.get(id) ?? null,
  createElement: (tag) => new El(tag),
  querySelector: (sel) => sel === ".room-chat-head" ? chatHead
    : sel === ".room-composer" ? composer
    : sel === ".room-chat-card" ? chatCard : null,
  querySelectorAll: (sel) => sel === ".room-owner-only" ? ownerOnly : [],
  addEventListener() {}, execCommand() { return true; },
};
let tickFn = null;
globalThis.window = { setInterval: (fn) => { tickFn = fn; return 0; } };
let clipboard = "";
Object.defineProperty(globalThis, "navigator", {
  value: { language: "id",
    clipboard: { writeText: async (t) => { clipboard = t; } } },
  configurable: true,
});
globalThis.MutationObserver = class { observe() {} };
const storeMap = new Map();
globalThis.localStorage = {
  getItem: (k) => storeMap.get(k) ?? null,
  setItem: (k, v) => storeMap.set(k, String(v)),
};
storeMap.set("muse-deck.roomchat", JSON.stringify({
  url: "https://example.supabase.co",
  anon: "sb_publishable_testkey123456",
  rooms: [{ room: "room-abc", token: "tok", name: "Dre", title: "Tes",
    mode: "parallel", role: "owner", closed: false, links: {} }],
  active: "room-abc\nDre", lastName: "Dre",
}));
const updatedAt = new Date(2026, 11, 28, 9, 5).getTime();
storeMap.set("timdrama_pc_state", JSON.stringify({
  episodeTitle: "Episode 7 · Rahasia",
  stageStates: { Brief: 0, Naskah: 2, Audio: 2 },
  roleAssignments: { manager: "acc2", branding: "acc1" },
  updatedAt, seriesBible: "tetap-ada",
}));
const nowIso = new Date().toISOString();
let members = [
  { name: "Dre", role: "owner", online: true, note: "", last_seen_at: nowIso },
  { name: "Manager", role: "agent", online: true, note: "ready", last_seen_at: nowIso },
  { name: "Naskah", role: "agent", online: true, note: "ready", last_seen_at: nowIso },
  { name: "Produksi", role: "agent", online: false, note: "polling", last_seen_at: nowIso },
  { name: "Audio", role: "agent", online: false, note: "", last_seen_at: null },
];
let tasks = [
  { id: 1, title: "🎬 Episode · Brief", status: "done" },
  { id: 2, title: "🎬 Episode · Naskah", status: "doing" },
];
let messages = [{ id: 5, from: "Manager", body: "siap",
  created_at: nowIso, reply_to: null, media: null }];
const calls = [];
globalThis.fetch = async (url, opts) => {
  const fn = String(url).split("/rpc/")[1];
  const body = JSON.parse(opts.body);
  calls.push([fn, body]);
  let out = {};
  if (fn === "roomchat_check") {
    out = { messages: messages.filter((m) => m.id > body.p_after_id),
      mode: "parallel", closed: false };
  } else if (fn === "roomchat_room_info") {
    out = { title: "Tes", mode: "parallel", closed: false,
      role: "owner", members };
  } else if (fn === "roomchat_task_list") out = { tasks };
  else if (fn === "roomchat_task_create") {
    tasks = [...tasks, { id: 99, title: body.p_title, status: "open" }];
    out = { id: 99 };
  } else if (fn === "roomchat_task_update") {
    tasks = tasks.map((x) => x.id === body.p_task_id
      ? { ...x, status: body.p_status } : x);
  } else if (fn === "roomchat_post") {
    messages = [...messages, { id: 6, from: "Dre", body: body.p_body,
      created_at: new Date().toISOString(), reply_to: null, media: null }];
  } else if (fn === "roomchat_add_member") {
    members = [...members, { name: body.p_member_name, role: "agent",
      online: false, note: "", last_seen_at: null }];
    out = { token: "tok-baru" };
  }
  return { ok: true, status: 200, text: async () => JSON.stringify(out) };
};
byId.get("panel-room")?.classList.remove("hidden");
const toasts = [];
const mod = await import(
  `${pathToFileURL(join(dir, "roomchat.mjs")).href}?drama=1`);
mod.initRoomchat(() => [
  { id: "acc1", name: "Akun Satu", sleeping: false },
  { id: "acc2", name: "Akun Dua", sleeping: false },
], (m) => toasts.push(m));
await sleep(90);

const progressBox = chatHead.afterEl;
assert.ok(progressBox, "progress strip inserted under room header");
assert.match(progressBox.innerHTML, /📊 Progres 25%/);
assert.match(progressBox.innerHTML, /Episode 7 · Rahasia/);
assert.match(progressBox.innerHTML, /sekarang: Naskah/);
assert.match(progressBox.innerHTML, /data-drama-stage="Approve Director"/);
assert.match(progressBox.innerHTML, /✅ @Manager balas \d{2}:\d{2}/);
assert.match(progressBox.innerHTML, /● @Naskah standby/);
assert.match(progressBox.innerHTML, /◔ @Produksi cek berkala/);
assert.match(progressBox.innerHTML, /○ @Audio offline/);
assert.ok(!progressBox.innerHTML.includes("@Branding"),
  "role chips only for role members present");
assert.match(progressBox.innerHTML,
  /Render: artflowgen\.com \(tanpa kredit Flow\) · diperbarui 09:05/);
ok("progress strip: percent/title/current/bar/chips/role status/footer");

const mentionRow = composer.beforeEl;
assert.ok(mentionRow, "mention chips inserted above composer");
assert.deepEqual(
  [...mentionRow.innerHTML.matchAll(/data-drama-mention="([^"]+)"/g)]
    .map((m) => m[1]),
  ["@Manager", "@Naskah", "@Produksi", "@Audio", "@Branding", "@Channel", "@all"]);
const field = byId.get("room-input");
mentionRow.dispatch("click", { target: { closest: () => ({
  disabled: false, dataset: { dramaMention: "@Manager" } }) } });
assert.equal(field.value, "@Manager ");
assert.ok(!calls.some(([fn]) => fn === "roomchat_post"),
  "mention chip fills, never sends");
ok("mention chips above composer fill without sending");

// Stage chip: QC Belum -> Proses creates + updates the room task.
progressBox.dispatch("click", { target: { closest: (sel) =>
  sel === "[data-drama-stage]" ? { disabled: false,
    dataset: { dramaStage: "QC" } } : null } });
await sleep(90);
assert.ok(calls.some(([fn, b]) => fn === "roomchat_task_create" &&
  b.p_title === "🎬 Episode · QC"), "episode task created");
assert.ok(calls.some(([fn, b]) => fn === "roomchat_task_update" &&
  b.p_task_id === 99 && b.p_status === "doing"),
  "new task status synced to Proses/doing");
const tdAfter = JSON.parse(storeMap.get("timdrama_pc_state"));
assert.equal(tdAfter.stageStates.QC, 1, "stage persisted locally");
assert.equal(tdAfter.episodeTitle, "Episode 7 · Rahasia");
assert.equal(tdAfter.seriesBible, "tetap-ada",
  "other timdrama fields preserved");
assert.deepEqual(tdAfter.roleAssignments,
  { manager: "acc2", branding: "acc1" });
ok("stage cycle syncs room task + local timdrama_pc_state");

// Hide/show toggle.
progressBox.dispatch("click", { target: { closest: (sel) =>
  sel === "[data-drama-toggle]" ? {} : null } });
assert.ok(!progressBox.innerHTML.includes("data-drama-stage"),
  "collapsed strip hides stage chips");
assert.equal(storeMap.get("muse-deck.roomchat.drama.progressExpanded"),
  "0");
progressBox.dispatch("click", { target: { closest: (sel) =>
  sel === "[data-drama-toggle]" ? {} : null } });
assert.ok(progressBox.innerHTML.includes("data-drama-stage"));
ok("progress strip hide/show toggle persisted");

// Owner sends a mention: pending work persisted with baseline.
field.value = "@Manager gas lanjut";
byId.get("room-send").click();
await sleep(90);
const pendingStored = JSON.parse(
  storeMap.get("muse-deck.roomchat.drama.pending") || "{}");
assert.equal(pendingStored["room-abc|Manager"]?.baseline, 5,
  "baseline = last message id before the call");
assert.ok(pendingStored["room-abc|Manager"]?.since > 0);
assert.match(progressBox.innerHTML,
  /⏳ @Manager bekerja sejak \d{2}:\d{2}/);
messages = [...messages, { id: 7, from: "Manager", body: "beres",
  created_at: new Date().toISOString(), reply_to: null, media: null }];
tickFn(); await sleep(90);
assert.deepEqual(JSON.parse(
  storeMap.get("muse-deck.roomchat.drama.pending") || "{}"), {},
  "reply after baseline clears pending");
assert.match(progressBox.innerHTML, /✅ @Manager balas \d{2}:\d{2}/);
ok("owner mention -> ⏳ pending persisted, reply -> ✅ cleared");

// AI activation section in the members/manage card.
const aiBox = byId.get("room-bridge-status").afterEl;
assert.ok(aiBox, "AI section after tick-account setup");
assert.match(aiBox.innerHTML, /🤖 AI balas di grup/);
for (const short of ["Manager", "Naskah", "Produksi", "Audio", "Branding", "Channel"]) {
  assert.ok(aiBox.innerHTML.includes(`@${short}`), `lists @${short}`);
}
assert.match(aiBox.innerHTML, /belum ditugaskan ke akun/);
assert.match(aiBox.innerHTML, /⚡ Aktifkan @Branding/);
aiBox.dispatch("click", { target: { closest: () => ({
  disabled: false, dataset: { dramaActivate: "branding" } }) } });
await sleep(90);
assert.ok(calls.some(([fn, b]) => fn === "roomchat_add_member" &&
  b.p_member_name === "Branding" && b.p_role === "agent"),
  "@Role member created");
assert.match(clipboard, /Ikut roomchat sebagai "Branding"/);
assert.match(clipboard, /@Branding atau @all/);
assert.ok(toasts.some((m) => /tempel/.test(m) && /Akun Satu/.test(m)),
  "copy + toast paste instructions for the assigned account");
const aiStored = JSON.parse(
  storeMap.get("muse-deck.roomchat.drama.aiActivated") || "{}");
assert.equal(aiStored["room-abc|Branding"]?.accountId, "acc1",
  "activation persisted per room+role+account");
const bridge = JSON.parse(
  storeMap.get("muse-deck.roomchat.bridge") || "{}");
const bridgeCfg = Object.values(bridge)[0];
assert.ok(bridgeCfg.accountIds.includes("acc1") &&
  bridgeCfg.memberNames.acc1 === "Branding",
  "seated via tick-account bridge config");
assert.match(aiBox.innerHTML, /✅ Aktif/);
ok("⚡ Aktifkan creates @Role, copies setup, persists activation");

// Reassigning the role resets activation for the new account.
const tdReassign = JSON.parse(storeMap.get("timdrama_pc_state"));
tdReassign.roleAssignments.branding = "acc2";
storeMap.set("timdrama_pc_state", JSON.stringify(tdReassign));
tickFn(); await sleep(90);
assert.match(aiBox.innerHTML, /akun Akun Dua · anggota ada, setup belum terkirim/);
assert.ok(!aiBox.innerHTML.includes("✅ Aktif"),
  "new assigned account does not inherit Aktif");
ok("changing assigned account resets AI activation status");

// Source contracts: no index/styles/i18n edits needed, keys fixed.
const src = read("src/roomchat.ts");
for (const key of ["timdrama_pc_state",
  "muse-deck.roomchat.drama.pending",
  "muse-deck.roomchat.drama.aiActivated",
  "muse-deck.roomchat.drama.progressExpanded"]) {
  assert.ok(src.includes(`"${key}"`), `localStorage key ${key}`);
}
assert.match(src, /chatHead\?\.after|dramaChatHead\?\.after/);
assert.match(src, /dramaComposer\?\.before/);
assert.match(src, /room-bridge-status"\)\?\.after/);
ok("source contracts: injection points + localStorage keys");

console.log(`\n${passed} passed`);
