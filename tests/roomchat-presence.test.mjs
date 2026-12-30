// Roomchat honest presence: an agent that joined once heartbeats
// online with an empty note and then goes silent — the UI used to
// call that "online" and imply it could reply. Now three states:
// listening (online + note="listening"), online-not-listening,
// offline + relative last seen. Covers the desktop helpers, the
// schema contract (room_info members carry note/last_seen_at like
// presence already did), and the Android twin staying in sync.
// Run: node tests/roomchat-presence.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);

// Transpile the real sources with the Tauri invoke stubbed out
// (same pattern as roomchat-buttons.test.mjs).
const dir = mkdtempSync(join(tmpdir(), "roomchat-presence-"));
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
// setUiLanguage touches document; stub the two calls it makes.
globalThis.document = {
  documentElement: {},
  querySelectorAll: () => [],
};
const room = await import(pathToFileURL(join(dir, "roomchat.mjs")).href);
const i18n = await import(pathToFileURL(join(dir, "i18n.mjs")).href);

// parseMember: room_info and presence rows normalize the same way;
// a pre-note room_info row degrades to empty/null, never crashes.
assert.deepEqual(
  room.parseMember({ name: "Bot", role: "agent", online: true,
    note: "listening", last_seen_at: "2026-12-22T02:00:00+00:00" }),
  { name: "Bot", role: "agent", online: true, revoked: false,
    note: "listening", lastSeenAt: "2026-12-22T02:00:00+00:00" });
assert.deepEqual(
  room.parseMember({ name: "Bot", online: true }),
  { name: "Bot", role: "", online: true, revoked: false,
    note: "", lastSeenAt: null });
ok("parseMember normalizes room_info/presence rows, old rows degrade");

// The three honest states; stale listening note offline is offline.
assert.equal(room.memberPresence(
  { online: true, note: "ready", revoked: false }), "ready");
assert.equal(room.memberPresence(
  { online: true, note: "listening", revoked: false }), "listening");
assert.equal(room.memberPresence(
  { online: true, note: "", revoked: false }), "online");
assert.equal(room.memberPresence(
  { online: true, note: "busy typing", revoked: false }), "online");
assert.equal(room.memberPresence(
  { online: false, note: "listening", revoked: false }), "offline");
assert.equal(room.memberPresence(
  { online: true, note: "listening", revoked: true }), "offline");
assert.equal(room.memberPresenceMark("ready"), "●");
assert.equal(room.memberPresenceMark("listening"), "◑");
assert.equal(room.memberPresenceMark("online"), "◐");
assert.equal(room.memberPresenceMark("offline"), "○");
ok("ready / listening / online / offline + ● ◑ ◐ ○ marks");

// Old room_info (no note field) + presence merge keeps it honest.
const merged = room.mergePresenceNotes(
  [room.parseMember({ name: "Bot", role: "agent", online: true }),
   room.parseMember({ name: "Dre", role: "owner", online: true })],
  [{ name: "Bot", role: "agent", online: true, note: "listening",
     last_seen_at: "2026-12-22T02:00:00+00:00" }]);
assert.equal(room.memberPresence(merged[0]), "listening");
assert.equal(merged[0].lastSeenAt, "2026-12-22T02:00:00+00:00");
assert.equal(room.memberPresence(merged[1]), "online");
ok("presence merge fills note/last_seen for old-schema room_info");

// Relative last seen buckets.
const now = Date.parse("2026-12-22T12:00:00Z");
const ago = (iso) => room.lastSeenAgo(iso, now);
assert.deepEqual(ago("2026-12-22T11:59:30Z"), { unit: "justNow", n: 0 });
assert.deepEqual(ago("2026-12-22T11:45:00Z"), { unit: "minutes", n: 15 });
assert.deepEqual(ago("2026-12-22T09:00:00Z"), { unit: "hours", n: 3 });
assert.deepEqual(ago("2026-12-20T12:00:00Z"), { unit: "days", n: 2 });
assert.equal(ago(null), null);
assert.equal(ago("bukan tanggal"), null);
ok("lastSeenAgo buckets justNow/minutes/hours/days, junk -> null");

// Labels in both languages, incl. the listen hint.
const member = (over) => ({ name: "Bot", role: "agent", online: true,
  revoked: false, note: "", lastSeenAt: null, ...over });
i18n.setUiLanguage("en");
assert.equal(room.memberPresenceLabel(member({ note: "ready" })),
  "ready to reply");
assert.equal(room.memberPresenceLabel(member({ note: "listening" })),
  "listening — may not reply");
assert.equal(room.memberPresenceLabel(member({})),
  "online — not listening yet");
assert.match(room.memberPresenceLabel(member({ online: false,
  lastSeenAt: new Date(Date.now() - 15 * 60000).toISOString() })),
  /^offline · last seen 15 min ago$/);
assert.equal(room.memberPresenceLabel(member({ online: false })),
  "offline");
i18n.setUiLanguage("id");
assert.equal(room.memberPresenceLabel(member({ note: "ready" })),
  "siap balas");
assert.equal(room.memberPresenceLabel(member({ note: "listening" })),
  "mendengarkan — belum tentu membalas");
assert.equal(room.memberPresenceLabel(member({})),
  "online — belum mendengarkan");
assert.match(i18n.t("roomMembersHint"), /Centang akun/);
i18n.setUiLanguage("en");
assert.match(i18n.t("roomMembersHint"), /Tick an account/);
ok("EN+ID labels: listening / not listening yet / offline+last seen");

// Schema contract: room_info members expose note + last_seen_at
// (presence already did); re-Running schema.sql stays idempotent
// via create-or-replace.
const schema = read("roomchat/supabase/schema.sql");
const roomInfo = schema.slice(
  schema.indexOf("function public.roomchat_room_info"),
  schema.indexOf("function public.roomchat_rename_room"));
assert.match(roomInfo, /coalesce\(p\.note, ''\) end as note/);
assert.match(roomInfo, /else p\.last_seen_at end as last_seen_at/);
assert.match(schema, /create or replace function public\.roomchat_room_info/);
const presence = schema.slice(
  schema.indexOf("function public.roomchat_presence"),
  schema.indexOf("function public.roomchat_room_info"));
assert.match(presence, /coalesce\(p\.note, ''\) as note/);
assert.match(presence, /p\.last_seen_at/);
ok("schema: room_info + presence both return note/last_seen_at");

// Android twin: same three states/marks/buckets + bilingual labels.
const kt = read("android/app/src/main/java/com/musedeck/app/Roomchat.kt");
const main = read("android/app/src/main/java/com/musedeck/app/MainActivity.kt");
assert.match(kt, /enum class MemberPresence \{ READY, POLLING, LISTENING, ONLINE, OFFLINE \}/);
assert.match(kt, /note\?\.trim\(\) == "listening" -> MemberPresence\.LISTENING/);
assert.match(kt, /MemberPresence\.ONLINE -> "◐"/);
assert.match(kt, /fun lastSeenAgo\(lastSeenAt: String\?, nowMs: Long\)/);
for (const s of ["siap balas", "ready to reply",
  "mendengarkan — belum tentu membalas", "listening — may not reply",
  "online — belum mendengarkan", "online — not listening yet",
  "terakhir terlihat", "last seen", "cek berkala",
  "checks periodically", "keduanya aktif", "both active",
  "cek cadangan tiap 1 menit", "backup check every minute"]) {
  assert.ok(main.includes(s), `Android label missing: ${s}`);
}
assert.match(main, /member\.optString\("last_seen_at"\)/);
ok("Android Roomchat.kt twin + MainActivity EN/ID labels in sync");

console.log(`\nALL ${passed} CHECKS PASSED`);
