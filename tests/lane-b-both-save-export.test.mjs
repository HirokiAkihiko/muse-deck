// Lane B (2026-12-23): one both-active setup (standby in seconds
// + a backup check every minute), native save dialog for room
// attachments (cancel = nothing downloaded), complete ROOM
// export/import round-trip, and removal of the fragile Muse
// account chat DOM-scrape export (its sample file carried the
// sidebar, the chat list, and live invite tokens).
// Run: node tests/lane-b-both-save-export.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";
const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);
const dir = mkdtempSync(join(tmpdir(), "lane-b-"));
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
const rc = await import(pathToFileURL(join(dir, "roomchat.mjs")).href);
const src = read("src/roomchat.ts");
const html = read("index.html");
const i18n = read("src/i18n.ts");
const css = read("src/styles.css");
const lib = read("src-tauri/src/lib.rs");
const extras = read("src-tauri/src/extras.rs");

// ---- 1) One both-active setup, legacy modes still readable -------
const link = "musedeck://room?room=room-abc&name=Beta&token=tok" +
  "&url=https%3A%2F%2Fx.supabase.co&anon=sb_publishable_1";
const bothId = rc.setupInstruction("Beta", link, "id");
assert.match(bothId, /mode=both/, "default setup link carries mode=both");
assert.match(bothId, /standby/i); assert.match(bothId, /tiap 1 menit/);
const bothEn = rc.setupInstruction("Beta", link, "en");
assert.match(bothEn, /mode=both/); assert.match(bothEn, /every minute/);
// A stored legacy link is upgraded, not silently kept saver-only.
assert.match(rc.setupInstruction("Beta", `${link}&mode=saver`, "id"), /mode=both/);
assert.doesNotMatch(rc.setupInstruction("Beta", `${link}&mode=saver`, "id"), /mode=saver/);
// Legacy explicit modes remain readable for old invites.
assert.match(rc.setupInstruction("Beta", link, "en", "fast"), /mode=fast/);
assert.match(rc.setupInstruction("Beta", link, "en", "saver"), /mode=saver/);
assert.equal(rc.normalizeSetupMode("fast"), "fast");
assert.equal(rc.normalizeSetupMode("saver"), "saver");
assert.equal(rc.normalizeSetupMode("both"), "both");
assert.equal(rc.normalizeSetupMode("turbo"), "both");
assert.equal(rc.normalizeSetupMode(undefined), "both");
ok("setup defaults to both; legacy fast/saver still readable");

// Invite file is the same both setup in .txt and .env.
const files = rc.inviteFileContents(link, "Beta", "id");
assert.match(files.env, /MODE="both"/, "env carries MODE=both");
assert.match(files.txt, /mode=both/, "txt instruction carries mode=both");
assert.match(files.txt, /tiap 1 menit/);
const legacyFiles = rc.inviteFileContents(`${link}&mode=fast`, "Beta", "en");
assert.match(legacyFiles.env, /MODE="fast"/, "legacy invite file keeps its mode");
assert.match(legacyFiles.txt, /mode=fast/);
ok("invite .txt/.env agree on the mode");

// UI: exactly one setup copy button and one AI add button.
assert.doesNotMatch(src, /data-setup-mode/, "no Fast/Saver choice buttons");
assert.match(src, /roomSetupCopyBoth/);
assert.doesNotMatch(html, /room-ai-add-(fast|saver)/);
assert.match(html, /id="room-ai-add"/);
assert.doesNotMatch(src, /room-ai-add-(fast|saver)/);
assert.match(src, /ai-worker\.mjs --both/, "AI command runs both-active");
assert.match(src, /const shq =/, "shell escaping kept");
ok("one both setup in UI; AI agent command is --both, escaped");

// ---- 2) Attachment download: save dialog first, cancel = none ---
const dl = src.slice(src.indexOf("function downloadMedia"),
  src.indexOf("function closeMediaPopup"));
assert.ok(dl.indexOf("pick_room_save_path") > -1, "native save dialog asked");
assert.ok(dl.indexOf("pick_room_save_path") < dl.indexOf("fetchMedia"),
  "dialog opens before any bytes are fetched (cancel downloads nothing)");
assert.match(dl, /roomMediaDownloadCancelled/, "cancel is announced honestly");
assert.match(dl, /write_room_saved_file/, "bytes written to the picked path");
assert.match(dl, /roomMediaDownloadDone/, "toast names file + folder");
assert.match(lib, /fn pick_room_save_path/);
assert.match(lib, /fn write_room_saved_file/);
assert.match(lib, /save_file\(/, "native save dialog used");
// Card stays alive: hover + keyboard focus + preview + download.
assert.match(css, /\.room-media-preview:hover/, "card hover state");
assert.match(css, /\.room-media-preview:focus-visible/, "card keyboard focus");
assert.match(src, /preview\.setAttribute\("tabindex", "0"\)/);
assert.match(src, /roomMediaDownload/);
ok("save dialog first; cancel downloads nothing; card is alive");

// ---- 4) ROOM export/import: complete, validated, round-trip -----
const msgs = [
  { id: 7, from: "Dre", body: "halo **tim**", created_at: "2026-12-23T00:00:00Z",
    reply_to: null, media: null },
  { id: 9, from: "Alpha", body: "siap", created_at: "2026-12-23T00:01:00Z",
    reply_to: 7, media: { id: "m1", kind: "image", mime: "image/png",
      name: "shot -- final.png", size: 2048, sha256: "abc" } },
  { id: 9, from: "Alpha", body: "siap", created_at: "2026-12-23T00:01:00Z",
    reply_to: 7, media: { id: "m1", kind: "image", mime: "image/png",
      name: "shot -- final.png", size: 2048, sha256: "abc" } },
];
const exp = rc.buildChatExport("Tim Kerja", msgs, "2026-12-23T01:00:00Z");
assert.equal(exp.messages.length, 2, "export dedupes repeated ids");
assert.equal(exp.messages[1].reply_to, 7, "quote kept in json");
assert.deepEqual(exp.messages[1].media,
  { name: "shot -- final.png", kind: "image", mime: "image/png", size: 2048 });
assert.ok(!/token|anon|sha256/.test(JSON.stringify(exp)),
  "export carries no token/anon/hash internals");
const backJson = rc.parseChatImport(JSON.stringify(exp));
assert.equal(backJson.messages[1].id, 9);
assert.equal(backJson.messages[1].replyTo, 7);
assert.equal(backJson.messages[1].mediaName, "shot -- final.png");
assert.equal(backJson.messages[1].mediaSize, 2048);
assert.equal(backJson.messages[1].mediaMime, "image/png");
const md = rc.chatExportMarkdown("Tim Kerja", msgs, "2026-12-23T01:00:00Z");
assert.match(md, /↩/, "md shows the quote readably");
assert.match(md, /shot -- final\.png/, "md names the attachment");
const backMd = rc.parseChatImport(md);
assert.equal(backMd.messages.length, 2, "md export dedupes too");
assert.equal(backMd.messages[1].id, 9, "md round-trips id");
assert.equal(backMd.messages[1].replyTo, 7, "md round-trips quote");
assert.equal(backMd.messages[1].body, "siap");
assert.equal(backMd.messages[1].mediaSize, 2048, "md round-trips media size");
assert.equal(backMd.messages[0].body, "halo **tim**");
ok("room export/import round-trips room, time, sender, quote, media");

// Validation: secret-bearing or malformed files import nothing.
const withToken = JSON.parse(JSON.stringify(exp));
withToken.messages[0].token = "secret";
assert.equal(rc.parseChatImport(JSON.stringify(withToken)), null,
  "a file carrying token fields is rejected");
const badMedia = JSON.parse(JSON.stringify(exp));
badMedia.messages[1].media.size = -5;
assert.equal(rc.parseChatImport(JSON.stringify(badMedia)), null,
  "negative media size rejected");
const badReply = JSON.parse(JSON.stringify(exp));
badReply.messages[1].reply_to = "tujuh";
assert.equal(rc.parseChatImport(JSON.stringify(badReply)), null,
  "non-numeric reply_to rejected");
ok("import validation rejects secrets and malformed metadata");

// Anti-double: same file into same room reuses client ids.
assert.equal(typeof rc.importClientId, "function");
const a = rc.importClientId("room-abc", "Owner", "filehash", 3);
assert.equal(a, rc.importClientId("room-abc", "Owner", "filehash", 3));
assert.notEqual(a, rc.importClientId("room-lain", "Owner", "filehash", 3));
assert.notEqual(a, rc.importClientId("room-abc", "Owner", "filehash", 4));
assert.match(src, /importClientId\(/, "import posts use stable client ids");
ok("re-importing the same file cannot double-post");

// Export cap is honest, never silent.
assert.match(src, /roomExportCapped/, "export says when the cap cut history");
ok("export cap announced");

// ---- 5) Muse account chat export: deleted, no dead code --------
assert.doesNotMatch(html, /id="export-chat"/, "account export button gone");
assert.doesNotMatch(src, /invoke\("export_chat"/, "frontend handler gone");
assert.doesNotMatch(i18n, /exportChat:/, "i18n key gone");
assert.doesNotMatch(lib, /fn export_chat/, "rust command gone");
assert.doesNotMatch(extras, /export_chat_script/, "DOM scrape script gone");
ok("fragile account chat export removed end to end");

// Every new string is bilingual.
for (const key of ["roomSetupCopyBoth", "roomAiAddBoth",
  "roomMediaDownloadCancelled", "roomExportCapped"]) {
  const line = i18n.split("\n").find((l) => l.includes(`${key}:`));
  assert.ok(line && line.includes("en:") && line.includes("id:"),
    `${key} bilingual`);
}
ok("new strings EN/ID");
console.log(`lane-b: ${passed} PASS`);
