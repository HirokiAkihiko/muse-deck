// Chat import robustness + honest copy feedback (desktop).
// Root causes pinned here:
//  - .md v1 parser rejected CRLF files outright (JS "." excludes \r),
//    split messages on bold-dot body lines, dropped blank lines,
//    stole paperclip body lines as media, accepted the export marker
//    anywhere in a foreign file, called an empty export "not an
//    export", and silently truncated past 10k messages.
//  - copy callers ignored copyText()'s boolean and always toasted
//    success; diagnostics copy had no fallback and no failure path.
// Run: node tests/chat-import-copy.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const dir = mkdtempSync(join(tmpdir(), "chat-import-copy-"));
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
const rc = await import(pathToFileURL(join(dir, "roomchat.mjs")).href);
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);

const msg = (from, body, extra = {}) => ({ id: 1, from, body,
  created_at: "2026-12-23T00:00:00Z", reply_to: null, media: null, ...extra });
const media = { id: "m1", kind: "image", mime: "image/png",
  name: "shot.png", size: 2048, sha256: "abc" };

// ---- .md v2 export round-trips body verbatim -------------------
const tricky = [
  msg("Dre", "lihat:\n**Penting** · 2026-12-23 bukan pengirim\n\npara dua\n\n\npara tiga"),
  msg("Alpha", "📎 ini body, bukan lampiran (serius)\nbaris dua"),
  msg("Beta", "<!-- /muse-deck-msg -->\n<!-- muse-deck-msg {\"from\":\"Palsu\"} -->"),
  msg("Gamma", "", { media }),
  msg("Delta", "ada body dan media", { media }),
  msg("Epsilon", "trailing blanks\n\n"),
  msg("Zeta", "\nleading blank"),
];
const md2 = rc.chatExportMarkdown("Tim **inti**\nbaris2", tricky, "2026-12-23T01:00:00Z");
const back2 = rc.parseChatImport(md2);
assert.ok(back2, "v2 md parses");
assert.equal(back2.room, "Tim **inti**\nbaris2");
assert.equal(back2.messages.length, tricky.length);
for (let i = 0; i < tricky.length; i++) {
  assert.equal(back2.messages[i].from, tricky[i].from, `from[${i}]`);
  assert.equal(back2.messages[i].body, tricky[i].body, `body[${i}] verbatim`);
  assert.equal(back2.messages[i].created_at, tricky[i].created_at);
}
assert.equal(back2.messages[3].mediaName, "shot.png");
assert.equal(back2.messages[4].mediaName, "shot.png");
assert.equal(back2.total, tricky.length);
assert.equal(back2.truncated, false);
ok("md v2 round-trip: phantom heads, blanks, paperclip, markers, media verbatim");

// CRLF / CR / BOM survive (Windows editor round-trip).
for (const [label, text] of [
  ["CRLF", md2.replace(/\n/g, "\r\n")],
  ["CR", md2.replace(/\n/g, "\r")],
  ["BOM", "\uFEFF" + md2],
]) {
  const parsed = rc.parseChatImport(text);
  assert.ok(parsed, `${label} parses`);
  assert.equal(parsed.messages.length, tricky.length, label);
  assert.equal(parsed.messages[0].body, tricky[0].body, label);
}
ok("md v2 CRLF/CR/BOM");

// Empty export is empty, not "not an export" (md and json agree).
const emptyMd = rc.parseChatImport(rc.chatExportMarkdown("Tim", [], "t"));
assert.deepEqual(emptyMd.messages, []);
assert.equal(emptyMd.room, "Tim");
const emptyJson = rc.parseChatImport(
  JSON.stringify(rc.buildChatExport("Tim", [], "t")));
assert.deepEqual(emptyJson.messages, []);
ok("empty export parses as empty");

// ---- .md v1 (already-exported files) parses robustly -----------
const v1 = [
  "# Tim", "",
  "<!-- muse-deck roomchat-export v1 · 2026-12-23T01:00:00Z -->", "",
  "**Dre** · 2026-12-23T00:00:00Z",
  "lihat ini:",
  "**Penting** · jangan lupa",
  "",
  "para dua",
  "📎 catatan di tengah (bukan media)",
  "masih body",
  "",
  "**Alpha** · 2026-12-23T00:01:00Z",
  "📎 shot.png (2.0 KB)",
  "",
].join("\n");
for (const [label, text] of [["v1", v1], ["v1 CRLF", v1.replace(/\n/g, "\r\n")],
                            ["v1 BOM", "\uFEFF" + v1]]) {
  const parsed = rc.parseChatImport(text);
  assert.ok(parsed, `${label} parses`);
  assert.equal(parsed.room, "Tim", label);
  assert.equal(parsed.messages.length, 2, `${label}: no phantom split`);
  assert.equal(parsed.messages[0].body,
    "lihat ini:\n**Penting** · jangan lupa\n\npara dua\n" +
    "📎 catatan di tengah (bukan media)\nmasih body", label);
  assert.equal(parsed.messages[0].mediaName, "", label);
  assert.equal(parsed.messages[1].mediaName, "shot.png", label);
  assert.equal(parsed.messages[1].body, "", label);
}
ok("md v1 legacy: CRLF/BOM, no phantom, blanks kept, mid-body paperclip kept");

// Validation: marker must head the file, version must be known,
// stray content with zero messages is invalid (not "empty").
assert.equal(rc.parseChatImport(
  "# Catatan\n\nsoal muse-deck roomchat-export kemarin\n\n**Budi** · kemarin\nisi\n"),
  null, "marker mentioned in foreign file");
assert.equal(rc.parseChatImport(v1.replace("export v1", "export v99")),
  null, "unknown future version");
assert.equal(rc.parseChatImport(
  "# Tim\n\n<!-- muse-deck roomchat-export v1 · t -->\n\nteks bebas tanpa pesan\n"),
  null, "marker + stray content, zero messages");
assert.equal(rc.parseChatImport("hello world"), null);
assert.equal(rc.parseChatImport(""), null);
assert.equal(rc.parseChatImport("   \n\n"), null);
ok("md validation: anchored marker, known version, stray content rejected");

// ---- JSON validation is strict, not coercive -------------------
const goodJson = JSON.stringify(rc.buildChatExport("Tim", [msg("Dre", "halo")], "t"));
assert.equal(rc.parseChatImport(goodJson).messages[0].body, "halo");
assert.equal(rc.parseChatImport('[{"from":"X","body":"hi"}]'), null, "bare array");
assert.equal(rc.parseChatImport('{"messages":[{"from":"X","body":"hi"}]}'),
  null, "missing kind");
assert.equal(rc.parseChatImport(
  '{"app":"other","kind":"roomchat-export","version":1,"messages":[]}'),
  null, "wrong app");
assert.equal(rc.parseChatImport(
  '{"app":"muse-deck","kind":"roomchat-export","version":99,"messages":[]}'),
  null, "future version");
assert.equal(rc.parseChatImport(
  '{"kind":"roomchat-export","messages":[{"from":"  ","body":"hi"}]}'),
  null, "whitespace sender");
assert.equal(rc.parseChatImport(
  '{"kind":"roomchat-export","messages":[{"from":"X","body":123}]}'),
  null, "non-string body not silently blanked");
assert.equal(rc.parseChatImport(
  '{"kind":"roomchat-export","messages":[{"from":"X","body":"hi","media":{"name":7}}]}'),
  null, "non-string media name");
assert.equal(rc.parseChatImport('{"kind":"roomchat-export","messages":"nope"}'),
  null, "messages not array");
assert.equal(rc.parseChatImport('{"kind":"roomchat-export",'), null, "broken json");
ok("json validation strict");

// ---- Truncation is reported, never silent ----------------------
const many = Array.from({ length: 10005 }, (_, i) => msg("Dre", `m${i}`));
for (const [label, text] of [
  ["md", rc.chatExportMarkdown("Tim", many, "t")],
  ["json", JSON.stringify(rc.buildChatExport("Tim", many, "t"))],
]) {
  const parsed = rc.parseChatImport(text);
  assert.equal(parsed.total, 10005, `${label} total honest`);
  assert.equal(parsed.truncated, true, `${label} truncated flag`);
  assert.ok(parsed.messages.length < 10005, `${label} stored capped`);
  assert.equal(parsed.messages[0].body, "m0", label);
}
ok("over-cap import reports total + truncated");

// ---- copyTextToClipboard: boolean tells the truth --------------
assert.equal(typeof rc.copyTextToClipboard, "function");
const fakeDoc = (execResult) => ({
  createElement: () => ({ style: {}, value: "", select() {},
    setSelectionRange() {}, remove() {} }),
  body: { appendChild() {} },
  execCommand: () => {
    if (execResult === "throw") throw new Error("denied");
    return execResult;
  },
});
assert.equal(await rc.copyTextToClipboard("x",
  { clipboard: { writeText: async () => {} } }, fakeDoc(false)), true,
  "clipboard success");
assert.equal(await rc.copyTextToClipboard("x",
  { clipboard: { writeText: async () => { throw new Error("denied"); } } },
  fakeDoc(true)), true, "fallback execCommand success");
assert.equal(await rc.copyTextToClipboard("x",
  { clipboard: { writeText: async () => { throw new Error("denied"); } } },
  fakeDoc(false)), false, "both fail -> false");
assert.equal(await rc.copyTextToClipboard("x", {}, fakeDoc(false)), false,
  "no clipboard API + exec fail -> false");
assert.equal(await rc.copyTextToClipboard("x", {}, fakeDoc("throw")), false,
  "execCommand throws -> false");
ok("copyTextToClipboard honest boolean on every path");

// ---- Source contracts: no unconditional success toast -----------
const room = readFileSync(join(root, "src/roomchat.ts"), "utf8");
const main = readFileSync(join(root, "src/main.ts"), "utf8");
const i18n = readFileSync(join(root, "src/i18n.ts"), "utf8");
assert.ok(!/await copyText\([^)]*\);\s*\n\s*toast\(t\("roomCopied"\)\)/.test(room),
  "no unconditional roomCopied toast after copyText");
assert.ok((room.match(/roomCopyFailed/g) || []).length >= 4,
  "every invite-link copy path has a failure message");
assert.ok(room.includes("roomLinkForManual"), "add/copy status honest on failure");
assert.ok(room.includes("roomRotateDoneManual"), "rotate status honest on failure");
assert.ok(!main.includes("navigator.clipboard.writeText"),
  "diagnostics uses shared honest copy helper");
assert.ok(main.includes("copyTextToClipboard"), "diagnostics copy helper wired");
assert.ok(main.includes("diagnosticsCopyFailed"), "diagnostics failure message");
// Preview honesty: shown-vs-total note, body+media both, stale
// preview hidden on failure, unreadable file announced.
assert.ok(room.includes("roomImportShowing"), "preview says first X of Y");
assert.ok(room.includes("roomImportCapped"), "preview says load cap hit");
assert.ok(!/m\.body \|\|\s*\n?\s*\(m\.mediaName/.test(room),
  "preview does not hide media behind body");
assert.ok(room.includes("roomImportReadFail"), "unreadable file announced");
for (const key of ["roomCopyFailed", "roomLinkForManual", "roomRotateDoneManual",
  "diagnosticsCopyFailed", "roomImportShowing", "roomImportCapped",
  "roomImportReadFail"]) {
  const line = i18n.split("\n").find((l) => l.includes(`${key}:`));
  assert.ok(line && line.includes("en:") && line.includes("id:"),
    `${key} bilingual`);
}
ok("source contracts: honest copy + preview, bilingual strings");
console.log(`chat-import-copy: PASS (${passed} groups)`);
