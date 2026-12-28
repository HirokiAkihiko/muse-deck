// Tim Drama PC module (src/drama.ts) parity with the Android
// Drama tab: roles/stages copied from DramaPage.kt +
// DramaProgress.kt, progress + move semantics matching the
// Kotlin logic, and the exact Android "timdrama" prefs keys
// (role_assignments / episode_stages JSON strings, talk_server,
// talk_token only inside the encrypted backup) round-tripping
// through toAndroidPrefs/fromAndroidPrefs. Pure functions are
// exercised for real via the typescript transpile pattern the
// other tests use; the DOM renderer is checked statically
// (textContent only, no token logging, scoped CSS).
// Run: node --test tests/drama-pc.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0;
const ok = (label) => console.log(`PASS ${++passed} ${label}`);

const dir = mkdtempSync(join(tmpdir(), "drama-pc-"));
writeFileSync(
  join(dir, "drama.mjs"),
  ts.transpileModule(read("src/drama.ts"), {
    compilerOptions: {
      module: ts.ModuleKind.ESNext,
      target: ts.ScriptTarget.ES2022,
    },
  }).outputText,
);
const drama = await import(pathToFileURL(join(dir, "drama.mjs")).href);
const kotlinPage = read(
  "android/app/src/main/java/com/musedeck/app/DramaPage.kt",
);
const kotlinProgress = read(
  "android/app/src/main/java/com/musedeck/app/DramaProgress.kt",
);

// Roles + stages are the Android ones, in order, with the
// instructions intact (spot-check fragments against the Kotlin
// source, whose strings are split across concatenated lines).
assert.deepEqual(
  drama.ROLES.map((r) => [r.key, r.short, r.title]),
  [
    ["manager", "Manager", "Muse-1 · Manager"],
    ["naskah", "Naskah", "Muse-2 · Riset & Naskah"],
    ["video", "Produksi", "Muse-3 · Produksi Video"],
    ["audio", "Audio", "Muse-4 · Audio & Musik"],
    ["branding", "Branding", "Muse-5 · Branding & Riset Kemasan"],
    ["channel", "Channel", "Muse-6 · Pengelola Channel & Riset Pasar"],
  ],
);
for (const role of drama.ROLES) {
  assert.ok(kotlinPage.includes(role.title), `Kotlin missing ${role.title}`);
  assert.ok(role.desc.length > 10 && role.instruction.length > 40);
}
assert.match(drama.ROLES[2].instruction, /artflowgen\.com \(tanpa kredit Flow\)/);
assert.match(drama.ROLES[0].instruction, /Jangan upload tanpa approve Director\./);
assert.match(drama.ROLES[0].instruction, /@Channel riset tema dulu.*@Branding riset kemasan.*@Naskah menulis/);
assert.match(drama.ROLES[4].instruction, /maksimal 3 kata.*2 opsi A\/B/);
assert.match(drama.ROLES[5].instruction, /median views.*48-72 jam.*di bawah 500 views/);
assert.doesNotMatch(drama.ROLES[5].instruction, /contoh judul dan hook/);
assert.deepEqual([...drama.STAGES], [
  "Brief", "Naskah", "Adegan", "Audio",
  "Thumbnail", "QC", "Approve Director", "Upload",
]);
for (const stage of drama.STAGES) {
  assert.ok(kotlinProgress.includes(`"${stage}"`), `Kotlin missing ${stage}`);
}
assert.match(drama.BIBLE_TEMPLATE, /CLIFFHANGER TERAKHIR:/);
ok("roles, stages, bible template match Android");

// Progress parity with DramaProgressTest.kt cases, plus the
// Kotlin current-stage rule: first in-progress stage wins over
// an earlier not-started one.
assert.deepEqual(
  drama.episodeProgress({ Brief: 2, Naskah: 2, Adegan: 1 }),
  { done: 2, total: 8, percent: 25, currentStage: "Adegan" },
);
assert.equal(
  drama.progressPercent(Object.fromEntries(drama.STAGES.map((s) => [s, 2]))),
  100,
);
assert.equal(
  drama.currentStage(Object.fromEntries(drama.STAGES.map((s) => [s, 2]))),
  null,
);
assert.equal(drama.progressPercent({}), 0);
assert.equal(drama.currentStage({}), "Brief");
assert.equal(drama.currentStage({ Brief: 0, Naskah: 1 }), "Naskah");
assert.equal(drama.progressPercent({ Brief: 2, Naskah: 2, Adegan: 2 }), 37);
ok("episodeProgress/progressPercent/currentStage match Kotlin");

// Chip cycling 0 -> 1 -> 2 -> 0, unknown stage is a no-op copy.
assert.deepEqual(drama.cycleStage({}, "Brief"), { Brief: 1 });
assert.deepEqual(drama.cycleStage({ Brief: 1 }, "Brief"), { Brief: 2 });
assert.deepEqual(drama.cycleStage({ Brief: 2 }, "Brief"), { Brief: 0 });
assert.deepEqual(drama.cycleStage({ Brief: 2 }, "Nope"), { Brief: 2 });
ok("cycleStage wraps 0->1->2->0");

// assignRole: one account one role, move semantics, clearing,
// input never mutated, unknown role ignored.
const base = drama.defaultDramaState();
const a = drama.assignRole(base, "manager", "acc-1");
assert.deepEqual(a.state.roleAssignments, { manager: "acc-1" });
assert.equal(a.movedFrom, undefined);
assert.deepEqual(base.roleAssignments, {}, "input state mutated");
const moved = drama.assignRole(a.state, "video", "acc-1");
assert.deepEqual(moved.state.roleAssignments, { video: "acc-1" });
assert.equal(moved.movedFrom, "manager");
const cleared = drama.assignRole(moved.state, "video", null);
assert.deepEqual(cleared.state.roleAssignments, {});
assert.equal(cleared.movedFrom, undefined);
assert.deepEqual(
  drama.assignRole(moved.state, "video", "acc-1").state.roleAssignments,
  { video: "acc-1" },
);
assert.deepEqual(
  drama.assignRole(moved.state, "bogus", "acc-2").state.roleAssignments,
  { video: "acc-1" },
);
ok("assignRole move/clear semantics, pure");

// Full state -> Android prefs: exact keys, JSON-string values,
// talk_server = chat id in Telegram mode, talk_token present.
const full = {
  roleAssignments: { manager: "acc-1", video: "acc-3" },
  episodeTitle: "Episode 1 — Surat Terakhir",
  stageStates: { Brief: 2, Naskah: 1 },
  episodeUpdatedAt: 1767225600000,
  seriesBible: "JUDUL SERIES: X",
  broadcastTarget: "Muse-1 · Manager",
  broadcastDraft: "Brief hari ini",
  broadcastHistory: ["• 1 Jan 09:00 → Semua peran: halo", "• lama"],
  talk: {
    mode: "Telegram",
    name: "Ruang Tim",
    url: "https://ignored.example",
    botToken: "123456:AAEabcdefghijklmnopqrstuvwxyz0123456789",
    chatId: "-100123",
    status: "✅ Setup Telegram tersimpan lokal.",
  },
};
const prefs = drama.toAndroidPrefs(full);
assert.deepEqual(Object.keys(prefs).sort(), [
  "broadcast_draft", "broadcast_history", "broadcast_target",
  "episode_stages", "episode_title", "episode_updated_at",
  "role_assignments", "series_bible", "talk_name", "talk_server",
  "talk_status", "talk_token", "talk_type",
]);
assert.deepEqual(JSON.parse(prefs.role_assignments), full.roleAssignments);
assert.deepEqual(JSON.parse(prefs.episode_stages), full.stageStates);
assert.equal(prefs.episode_title, full.episodeTitle);
assert.equal(prefs.episode_updated_at, 1767225600000);
assert.equal(
  prefs.broadcast_history,
  "• 1 Jan 09:00 → Semua peran: halo\n• lama",
);
assert.equal(prefs.talk_type, "Telegram");
assert.equal(prefs.talk_server, "-100123");
assert.equal(prefs.talk_token, full.talk.botToken);
assert.ok(!("talk_token_enc" in prefs), "device ciphertext must not export");
ok("toAndroidPrefs exact Android keys (Telegram)");

// Round-trip: the inactive url is the only loss (Android has a
// single talk_server slot); everything else survives intact.
assert.deepEqual(drama.fromAndroidPrefs(prefs), {
  ...full,
  talk: { ...full.talk, url: "" },
});

// Supabase mode: talk_server carries the URL, no token key when
// none is saved, chatId is the dropped inactive field.
const supa = drama.toAndroidPrefs({
  ...drama.defaultDramaState(),
  talk: {
    mode: "Supabase", name: "Tim", url: "https://xxxx.supabase.co",
    botToken: "", chatId: "-100123", status: "",
  },
});
assert.equal(supa.talk_server, "https://xxxx.supabase.co");
assert.ok(!("talk_token" in supa));
assert.equal(drama.fromAndroidPrefs(supa).talk.url, "https://xxxx.supabase.co");
assert.equal(drama.fromAndroidPrefs(supa).talk.chatId, "");
ok("Android prefs round-trip + Supabase talk_server");

// fromAndroidPrefs tolerates garbage: bad JSON, unknown
// role/stage keys, out-of-range stage values, duplicate account
// across roles, stray talk_token_enc, pre-parsed objects.
const messy = drama.fromAndroidPrefs({
  role_assignments: JSON.stringify({
    manager: "acc-1", video: "acc-1", bogus: "acc-9", audio: 42,
  }),
  episode_stages: { Brief: 9, Naskah: -3, Adegan: "done", Nope: 2 },
  episode_updated_at: "bukan angka",
  broadcast_target: "Target Ngawur",
  broadcast_history: "satu\n\ndua",
  talk_type: "Ngawur",
  talk_server: "-555",
  talk_token_enc: "ciphertext-dari-hp-lain",
  unknown_key: "abaikan",
});
assert.deepEqual(messy.roleAssignments, { manager: "acc-1" });
assert.deepEqual(messy.stageStates, { Brief: 2, Naskah: 0 });
assert.equal(messy.episodeUpdatedAt, 0);
assert.equal(messy.broadcastTarget, "Semua peran");
assert.deepEqual(messy.broadcastHistory, ["satu", "dua"]);
assert.equal(messy.talk.mode, "Telegram");
assert.equal(messy.talk.chatId, "-555");
assert.equal(messy.talk.botToken, "", "talk_token_enc must be ignored");
assert.deepEqual(drama.fromAndroidPrefs(null), drama.defaultDramaState());
assert.deepEqual(
  drama.fromAndroidPrefs({ role_assignments: "{rusak" }).roleAssignments,
  {},
);
ok("fromAndroidPrefs sanitizes garbage, ignores talk_token_enc");

// localStorage load/save through an injected fake storage;
// corrupt JSON and missing storage degrade to defaults.
const store = new Map();
const fake = {
  getItem: (k) => store.get(k) ?? null,
  setItem: (k, v) => store.set(k, v),
};
drama.saveDramaState(full, fake);
assert.ok(store.has("timdrama_pc_state"));
assert.deepEqual(drama.loadDramaState(fake), drama.normalizeDramaState(full));
store.set("timdrama_pc_state", "{rusak");
assert.deepEqual(drama.loadDramaState(fake), drama.defaultDramaState());
assert.deepEqual(drama.loadDramaState(null), drama.defaultDramaState());
drama.saveDramaState(full, null); // must not throw
ok("loadDramaState/saveDramaState localStorage round-trip");

// Talk validation mirrors DramaPage.validateTalk messages.
const talk = (patch) => ({
  mode: "Telegram", name: "Tim", url: "", botToken: "", chatId: "",
  status: "", ...patch,
});
assert.match(drama.validateTalk(talk({ name: " " })), /Isi nama/);
assert.match(
  drama.validateTalk(talk({ mode: "Supabase", url: "http://x.co" })),
  /https:\/\//,
);
assert.equal(
  drama.validateTalk(talk({ mode: "Cloudflare", url: "https://r.workers.dev" })),
  null,
);
assert.match(drama.validateTalk(talk({})), /token bot/);
assert.match(drama.validateTalk(talk({ botToken: "abc" })), /tidak valid/);
assert.match(
  drama.validateTalk(talk({
    botToken: "123456:AAEabcdefghijklmnopqrstuvwxyz0123456789",
    chatId: "grup-1",
  })),
  /Chat ID/,
);
assert.equal(
  drama.validateTalk(talk({
    botToken: "123456:AAEabcdefghijklmnopqrstuvwxyz0123456789",
    chatId: "-100123",
  })),
  null,
);
ok("validateTalk parity");

// Broadcast body + history cap match Android.
assert.equal(
  drama.broadcastText("Semua peran", "  halo tim  "),
  "[Broadcast Tim Drama → Semua peran]\nhalo tim",
);
const history = drama.addBroadcastHistory(
  Array.from({ length: 10 }, (_, i) => `lama-${i}`),
  "baru",
);
assert.equal(history.length, 10);
assert.equal(history[0], "baru");
assert.equal(history[9], "lama-8");
ok("broadcastText + history cap 10");

// Renderer hygiene: exported, textContent-only (no innerHTML
// anywhere), token never logged, no top-level DOM access that
// would break this Node import (already proven above), and the
// CSS is fully scoped under .drama-* with the Android palette.
assert.equal(typeof drama.renderDramaPage, "function");
const source = read("src/drama.ts");
assert.ok(!source.includes("innerHTML"), "user data must use textContent");
assert.ok(!/console\./.test(source), "bot token must never be logged");
assert.match(source, /artflowgen\.com \(tanpa kredit Flow\)/);
assert.ok(
  !/kredit|credit/i.test(
    source
      .replaceAll("tanpa kredit Flow", "")
      .replaceAll("no Flow credits", ""),
  ),
  "no Flow credit ledger on this page",
);
const css = read("src/drama.css");
for (const color of ["#0b1026", "#171d3d", "#232a52", "#7d2ae8", "#38e1ff"]) {
  assert.ok(css.includes(color), `css missing Android color ${color}`);
}
const selectors = css
  .replace(/\/\*[\s\S]*?\*\//g, "")
  .split("}")
  .map((chunk) => chunk.split("{")[0].trim())
  .filter((s) => s && !s.startsWith("@"));
for (const selector of selectors) {
  for (const part of selector.split(",")) {
    assert.ok(
      part.trim().startsWith(".drama-"),
      `unscoped CSS selector: ${part.trim()}`,
    );
  }
}
ok("renderer hygiene + scoped purple/cyan CSS");

console.log(`\n${passed} groups passed`);
