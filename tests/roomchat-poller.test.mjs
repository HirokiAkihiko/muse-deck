// Roomchat scheduled-poller audit regressions + quote/templates.
// Live: Alpha installed as a 15-min poller and replied to #11.
// Remaining root causes pinned here: Android had no 20-min polling
// presence window (desktop did), a future last_seen showed polling
// forever, `check` heartbeated before proving the check worked,
// post/join wiped the polling note, retries duplicated replies
// (random client_id), and setup text never said where the cursor
// starts (history could be answered) or to run single-flight.
// Run: node tests/roomchat-poller.test.mjs
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);

// --- desktop pure helpers -------------------------------------------
const dir = mkdtempSync(join(tmpdir(), "roomchat-poller-"));
const transpile = (rel) => ts.transpileModule(read(rel),
  { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 } }).outputText;
writeFileSync(join(dir, "tauri-stub.mjs"), "export const invoke = async () => null;\n");
writeFileSync(join(dir, "i18n.mjs"), transpile("src/i18n.ts"));
writeFileSync(join(dir, "room-server.mjs"), transpile("src/room-server.ts"));
writeFileSync(join(dir, "roomchat.mjs"), transpile("src/roomchat.ts")
  .replace('from "@tauri-apps/api/core"', 'from "./tauri-stub.mjs"')
  .replace('from "./i18n"', 'from "./i18n.mjs"')
  .replace('from "./room-server"', 'from "./room-server.mjs"'));
globalThis.document = { documentElement: {}, querySelectorAll: () => [] };
const room = await import(pathToFileURL(join(dir, "roomchat.mjs")).href);
const i18n = await import(pathToFileURL(join(dir, "i18n.mjs")).href);

const now = Date.parse("2026-12-22T12:00:00Z");
const poller = (iso, online = false) => ({
  online, note: "polling", revoked: false, lastSeenAt: iso,
});
assert.equal(room.memberPresence(poller("2026-12-22T11:45:00Z"), now), "polling");
assert.equal(room.memberPresence(poller("2026-12-22T11:39:00Z"), now), "offline");
assert.equal(room.memberPresence(poller("2026-12-23T12:00:00Z"), now), "offline",
  "future last_seen must not read polling forever");
assert.equal(room.memberPresence(poller("2026-12-22T12:01:00Z"), now), "polling",
  "small clock skew still counts");
assert.equal(room.memberPresence(
  { online: false, note: "polling", revoked: true, lastSeenAt: "2026-12-22T11:59:00Z" }, now),
  "offline");
ok("polling window 20m, future clamped, revoked offline");

i18n.setUiLanguage("en");
assert.match(room.memberPresenceLabel(
  { name: "A", role: "agent", ...poller(new Date(Date.now() - 5 * 60000).toISOString()) }),
  /^checks periodically · last check 5 min ago$/);
i18n.setUiLanguage("id");
assert.match(room.memberPresenceLabel(
  { name: "A", role: "agent", ...poller(new Date(Date.now() - 5 * 60000).toISOString()) }),
  /^cek berkala · cek terakhir 5 mnt lalu$/);
ok("polling label shows last-check age EN+ID");

// Short invite: one sentence + link (mode in link); all detail
// lives in SKILL.md, which the agent fetches itself.
for (const lang of ["en", "id"]) {
  for (const mode of ["fast", "saver"]) {
    const text = room.setupInstruction("Alpha",
      "musedeck://room?token=x", lang, mode);
    assert.ok(text.length < 320, `invite too long: ${text.length}`);
    assert.equal(text.split("\n").length, 1);
    assert.match(text, /SKILL\.md/);
    assert.match(text, new RegExp(`mode=${mode}`));
    assert.doesNotMatch(text, /last_message_id|--client-id|scheduled task tiap|every 15 minutes, one run/);
  }
}
const skill = read("roomchat/agent/SKILL.md");
for (const needle of ["Install from an invite link", "last_message_id",
  "--client-id reply-", "single-flight", "wait --timeout 0",
  "Replace old setup", 'type: "dead"', "greet-v1"]) {
  assert.ok(skill.includes(needle), `SKILL missing ${needle}`);
}
const mainKt = read("android/app/src/main/java/com/musedeck/app/MainActivity.kt");
assert.match(mainKt, /Ikut roomchat sebagai/);
assert.doesNotMatch(mainKt, /MODE CEPAT: spawn|FAST MODE: spawn/);
ok("short invite desktop+Android, detail in SKILL");

// Scenario templates + quote excerpt (desktop/Android twins).
assert.deepEqual(room.ROOM_SCENARIOS.map((s) => s.id),
  ["brainstorm", "review", "plan", "decide", "handoff"]);
for (const s of room.ROOM_SCENARIOS) {
  for (const lang of ["en", "id"]) {
    assert.ok(s.label[lang].length > 2, `${s.id} label ${lang}`);
    assert.match(s.text[lang], /@all/);
    assert.match(s.text[lang], /\[[^\]]+\]/, `${s.id} placeholder ${lang}`);
  }
}
assert.equal(room.quoteExcerpt("  halo\n\n dunia  "), "halo dunia");
assert.ok(room.quoteExcerpt("x".repeat(300)).length <= 121);
assert.ok(room.quoteExcerpt("x".repeat(300)).endsWith("…"));
ok("5 scenario templates EN/ID with @all + placeholder; quote excerpt");

// Android twin presence window + templates + shortcut + quote UI.
const kt = read("android/app/src/main/java/com/musedeck/app/Roomchat.kt");
const main = read("android/app/src/main/java/com/musedeck/app/MainActivity.kt");
assert.match(kt, /POLLING_WINDOW_MS|20 \* 60/);
assert.match(kt, /fun roomScenarios|ROOM_SCENARIOS|scenarioText/);
assert.match(kt, /fun quoteExcerpt/);
assert.match(main, /requestPinShortcut/);
assert.match(main, /EXTRA_OPEN_ACCOUNT_ID|open_account_id/);
assert.match(main, /Tambahkan ke layar utama|Add to Home screen/);
assert.match(main, /"p_reply_to" to if \(replyToId > 0L\)/);
ok("Android: polling window, templates, quote send, home shortcut");

// Desktop quote UI wired to real reply_to, never body-prefix faking.
const tsRoom = read("src/roomchat.ts");
assert.match(tsRoom, /p_reply_to: replyTo\?\.id \?\? null/);
assert.match(read("index.html"), /room-quote-chip/);
assert.match(read("index.html"), /room-scenarios/);
assert.doesNotMatch(tsRoom, /roomchat_heartbeat", \{\s*p_room: entry\.room, p_name: name/,
  "validating a seated member must not heartbeat-clobber its note");
ok("desktop quote chip + scenario row; member validation is read-only");

// --- CLI against a mock RPC server -----------------------------------
const state = {
  notes: {}, posts: [], checkFails: false, heartbeatCount: 0,
  messages: [
    { id: 10, from: "dre", body: "@all pendapat?", reply_to: null },
    { id: 11, from: "beta", body: "@all setuju", reply_to: null },
    { id: 12, from: "alpha", body: "catatanku @alpha", reply_to: null },
    { id: 13, from: "dre", body: "mail a@alpha.example saja", reply_to: null },
    { id: 14, from: "dre", body: "@Alpha tolong cek", reply_to: 10 },
  ],
};
const roles = { dre: "owner", alpha: "agent", beta: "agent" };
const server = createServer((req, res) => {
  let raw = ""; req.on("data", (c) => raw += c);
  req.on("end", () => {
    const fn = req.url.split("/").pop();
    const a = JSON.parse(raw || "{}");
    let out;
    try {
      if (fn === "roomchat_check") {
        if (state.checkFails) throw new Error("boom");
        out = { mode: "parallel", closed: false,
          messages: state.messages.filter((m) => m.id > a.p_after_id)
            .slice(0, a.p_limit) };
      } else if (fn === "roomchat_room_info") out = {
        mode: "parallel", closed: false, turn: null, designated: null,
        last_message_id: 14,
        members: Object.entries(roles).map(([name, role]) => ({ name, role })),
      };
      else if (fn === "roomchat_heartbeat") {
        state.heartbeatCount += 1;
        state.notes[a.p_name] = a.p_note; out = { ok: true };
      } else if (fn === "roomchat_join") out = {
        room: "r", title: "", name: a.p_name, role: roles[a.p_name],
        mode: "parallel", turn: null, designated: null, closed: false,
        last_message_id: 14,
      };
      else if (fn === "roomchat_post") {
        const dup = state.posts.find((p) => p.p_client_id === a.p_client_id);
        if (dup) { out = { id: dup.id, duplicate: true }; }
        else {
          const m = { id: 100 + state.posts.length, ...a };
          state.posts.push(m);
          state.notes[a.p_name] = ""; // schema touch_presence wipes note
          out = { id: m.id, duplicate: false };
        }
      } else throw new Error(`unknown rpc ${fn}`);
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify(out));
    } catch (e) {
      res.writeHead(400, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ message: e.message }));
    }
  });
});
await new Promise((r) => server.listen(0, "127.0.0.1", r));
const url = `http://127.0.0.1:${server.address().port}`;
const cli = join(root, "roomchat/agent/roomchat.mjs");
function run(args, name = "alpha") {
  return new Promise((resolve, reject) => {
    const p = spawn("node", [cli, ...args], {
      env: { ...process.env, SUPABASE_URL: url, ANON_KEY: "anon",
        ROOM: "r", NAME: name, TOKEN: "t" },
    });
    let out = "", err = "";
    p.stdout.on("data", (c) => out += c);
    p.stderr.on("data", (c) => err += c);
    p.on("error", reject);
    p.on("close", (code) => resolve({ code, out: out.trim(), err }));
  });
}

// check annotates who must reply: owner message yes (human to the
// room; email-like @ in it still not a mention), agent @all no
// (echo loop), own message no, direct @Alpha yes.
const chk = await run(["check", "--after", "9", "--json"]);
assert.equal(chk.code, 0, chk.err);
const chkJ = JSON.parse(chk.out);
assert.equal(chkJ.cursor, 14);
assert.equal(chkJ.has_more, false);
assert.deepEqual(chkJ.messages.map((m) => [m.id, m.for_me]),
  [[10, true], [11, false], [12, false], [13, true], [14, true]]);
assert.equal(state.notes.alpha, "polling");
ok("check: for_me annotation, cursor, polling note after success");

// Cursor ahead of the room (wrong room / reset) is named, not silent.
const ahead = JSON.parse((await run(["check", "--after", "99", "--json"])).out);
assert.equal(ahead.cursor_ahead, true);
assert.equal(ahead.last_message_id, 14);
ok("check: cursor_ahead named with last_message_id");

// Failed check must not claim polling presence.
state.checkFails = true;
const before = state.heartbeatCount;
const failed = await run(["check", "--after", "9"]);
assert.notEqual(failed.code, 0);
assert.equal(state.heartbeatCount, before);
state.checkFails = false;
ok("check failure sends no polling heartbeat");

// Invalid cursor/limit/reply-to are usage errors, never NaN RPCs.
for (const args of [["check", "--after", "abc"], ["check", "--limit", "0"],
  ["check", "--limit", "9999"], ["post", "hi", "--reply-to", "x"]]) {
  const r = await run(args);
  assert.equal(r.code, 2, `${args.join(" ")} -> ${r.code} ${r.err}`);
}
ok("invalid --after/--limit/--reply-to rejected as usage errors");

// Reply dedupe + presence restore: same client-id twice = one post,
// and the polling note survives the post's note wipe.
state.notes.alpha = "polling";
const p1 = await run(["post", "siap", "--reply-to", "14",
  "--client-id", "reply-14", "--note", "polling", "--json"]);
assert.equal(p1.code, 0, p1.err);
assert.equal(state.notes.alpha, "polling");
const p2 = await run(["post", "siap", "--reply-to", "14",
  "--client-id", "reply-14", "--note", "polling", "--json"]);
assert.equal(JSON.parse(p2.out).duplicate, true);
assert.equal(state.posts.length, 1);
assert.equal(state.posts[0].p_reply_to, 14);
ok("post --client-id dedupes retry; --note polling restored");

// join --once --note polling restores presence after join's wipe.
state.notes.alpha = "";
const j = await run(["join", "--once", "--note", "polling"]);
assert.equal(j.code, 0, j.err);
assert.equal(state.notes.alpha, "polling");
ok("join --once --note polling keeps honest presence");

// Latency E2E: resident wait (default interval) wakes in seconds,
// not on the 15-minute schedule, with for_me annotation.
state.messages = state.messages.filter((m) => m.id <= 14);
const waitStart = Date.now();
const waiting = run(["wait", "--after", "14", "--timeout", "30"]);
await new Promise((r) => setTimeout(r, 400));
state.messages.push({ id: 15, from: "dre", body: "@Alpha cepat", reply_to: null });
const waited = await waiting;
const elapsed = Date.now() - waitStart;
assert.equal(waited.code, 0, waited.err);
const waitedJ = JSON.parse(waited.out);
assert.equal(waitedJ.type, "message");
assert.equal(waitedJ.messages[0].for_me, true);
assert.ok(elapsed < 6000, `wait latency ${elapsed}ms must be seconds`);
console.log(`  wait latency: ${elapsed}ms`);
ok("resident wait latency is seconds, for_me annotated");

server.close();
console.log(`\nALL ${passed} CHECKS PASSED`);
