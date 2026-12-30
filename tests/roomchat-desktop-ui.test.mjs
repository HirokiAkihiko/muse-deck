// Desktop room UI: PNG preview (CSP blob: trap), visible rename +
// observer role flip, chat export/import, invite file download.
// Root cause of the broken PNG icon: shell CSP img-src 'self'
// data: blocks blob: object URLs, while <a download> still works.
// Run: node tests/roomchat-desktop-ui.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const dir = mkdtempSync(join(tmpdir(), "roomchat-desktop-ui-"));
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

// (2) Preview MIME + data URL: extension rescues octet-stream PNG.
assert.equal(rc.previewMime("application/octet-stream", "shot.PNG"), "image/png");
assert.equal(rc.previewMime("image/png", "shot.png"), "image/png");
assert.equal(rc.previewMime("", "a.jpg"), "image/jpeg");
const png = new Uint8Array([0x89, 0x50, 0x4e, 0x47]);
assert.ok(rc.bytesToDataUrl(png, "application/octet-stream", "x.png")
  .startsWith("data:image/png;base64,"));

// (4) Role flip only agent<->observer.
assert.equal(rc.nextMemberRole("agent"), "observer");
assert.equal(rc.nextMemberRole("observer"), "agent");
assert.equal(rc.nextMemberRole("owner"), null);
assert.equal(rc.nextMemberRole(""), null);

// (5) Export round-trips through import validation, token-free.
const msgs = [
  { id: 1, from: "Dre", body: "halo", created_at: "2026-12-23T00:00:00Z",
    reply_to: null, media: null },
  { id: 2, from: "Alpha", body: "", created_at: "2026-12-23T00:01:00Z",
    reply_to: 1, media: { id: "m1", kind: "image", mime: "image/png",
      name: "shot.png", size: 2048, sha256: "abc" } },
];
const exp = rc.buildChatExport("Tim", msgs, "2026-12-23T01:00:00Z");
assert.equal(exp.kind, "roomchat-export");
assert.ok(!JSON.stringify(exp).includes("sha256"), "no media internals");
const backJson = rc.parseChatImport(JSON.stringify(exp));
assert.equal(backJson.room, "Tim");
assert.equal(backJson.messages.length, 2);
assert.equal(backJson.messages[1].mediaName, "shot.png");
const md = rc.chatExportMarkdown("Tim", msgs, "2026-12-23T01:00:00Z");
const backMd = rc.parseChatImport(md);
assert.equal(backMd.messages.length, 2);
assert.equal(backMd.messages[0].body, "halo");
assert.equal(backMd.messages[1].mediaName, "shot.png");
// Garbage / foreign files import nothing.
assert.equal(rc.parseChatImport("hello world"), null);
assert.equal(rc.parseChatImport('{"kind":"other","messages":[]}'), null);
assert.equal(rc.parseChatImport('{"messages":[{"body":"x"}]}'), null);
assert.equal(rc.parseChatImport(""), null);

// (8) Invite file: env carries the five agent values, txt warns.
const link = "musedeck://room?room=room-abc&name=Beta&token=sekret123" +
  "&url=https%3A%2F%2Fx.supabase.co&anon=sb_publishable_1";
const files = rc.inviteFileContents(link, "Beta", "id");
assert.ok(files.env.includes('SUPABASE_URL="https://x.supabase.co"'));
assert.ok(files.env.includes('ROOM="room-abc"'));
assert.ok(files.env.includes('NAME="Beta"'));
assert.ok(files.env.includes('TOKEN="sekret123"'));
assert.ok(files.txt.includes("RAHASIA"));
assert.equal(rc.inviteFileContents("https://example.com", "Beta", "en"), null);

// Source contracts.
const src = readFileSync(join(root, "src/roomchat.ts"), "utf8");
// No blob: <img> anywhere in preview paths.
assert.ok(!/img\.src = cached\.url/.test(src), "stream img not blob:");
assert.ok(!/img\.src = previewUrl/.test(src), "attach img not blob:");
assert.ok(src.includes("img.src = cached.dataUrl"), "stream img data:");
assert.ok(src.includes("readAsDataURL"), "attach img data:");
// (3)+(4) Rename/role buttons are not gated behind advOpen.
const memberRender = src.slice(src.indexOf("function renderMembers"),
  src.indexOf("function renderTasks"));
const renameAt = memberRender.indexOf('data-member-action="rename"');
const advGateAt = memberRender.indexOf("if (advOpen");
assert.ok(renameAt > -1 && renameAt < advGateAt,
  "rename visible without opening Advanced");
assert.ok(memberRender.includes('data-member-action="role"'));
assert.ok(src.includes('"roomchat_set_role"'), "set-role RPC used");
// (5)+(8) Buttons exist and are wired.
for (const key of ["roomExportJson", "roomExportMd", "roomImportChat",
  "roomInviteDownloadTxt", "roomInviteDownloadEnv"]) {
  assert.ok(src.includes(key), `${key} wired in roomchat.ts`);
}
const i18n = readFileSync(join(root, "src/i18n.ts"), "utf8");
for (const key of ["roomMakeObserver", "roomMakeAgent", "roomExportJson",
  "roomImportBad", "roomInviteDownloaded", "roomMediaPreviewFail"]) {
  const line = i18n.split("\n").find((l) => l.includes(`${key}:`));
  assert.ok(line && line.includes("en:") && line.includes("id:"),
    `${key} bilingual`);
}

// --- Queue B (2026-12-23): ROOM import/export, clearly not Muse ---
assert.equal(typeof rc.roomExportFileName, "function", "roomExportFileName exported");
assert.equal(rc.roomExportFileName("Tim Kerja!", "json"),
  "muse-deck-room-tim-kerja.json");
assert.equal(rc.roomExportFileName("", "md"), "muse-deck-room-room.md");
assert.equal(typeof rc.importedMessageBody, "function", "importedMessageBody exported");
const impBody = rc.importedMessageBody(
  { from: "Alpha", created_at: "2026-12-23T00:01:00Z", body: "halo", mediaName: "shot.png" });
assert.ok(impBody.includes("Alpha") && impBody.includes("2026-12-23")
  && impBody.includes("halo") && impBody.includes("shot.png"),
  "imported body keeps sender, time, text, attachment name");
assert.ok(rc.importedMessageBody(
  { from: "Dre", created_at: "", body: "", mediaName: "a.pdf" }).includes("a.pdf"));
// Labels must say ROOM (this room's history), never bare "chat"
// that reads as the Muse account chat export next door.
for (const key of ["roomExportJson", "roomExportMd", "roomImportChat"]) {
  const line = i18n.split("\n").find((l) => l.includes(`${key}:`));
  assert.ok(line && /room/i.test(line), `${key} label says room`);
}
for (const key of ["roomImportConfirmTitle", "roomImportConfirmBody",
  "roomImportPosting", "roomImportPosted", "roomImportPostFail",
  "roomImportToRoom", "roomImportBlocked"]) {
  const line = i18n.split("\n").find((l) => l.includes(`${key}:`));
  assert.ok(line && line.includes("en:") && line.includes("id:"),
    `${key} bilingual`);
}
assert.ok(/roomExportDone:.*\{name\}.*Downloads/.test(i18n),
  "export toast names file + Downloads folder");
// Import actually posts into the current room, behind a confirm,
// with a stable per-message client id so a retry cannot double-post.
assert.ok(src.includes("roomImportToRoom"), "import-to-room button wired");
assert.ok(src.includes("askModal"), "import confirm modal");
assert.ok(/import-\$\{/.test(src), "stable import client ids");
const importSlice = src.slice(src.indexOf("async function importIntoRoom"));
assert.ok(importSlice.includes('"roomchat_post"'), "import posts to room");
assert.ok(importSlice.includes("roomImportBlocked"),
  "observer/closed/no-room import is explained, not silent");

// --- UI/UX sweep (2026-12-23): find bar, dark badge, narrow attach ---
const css = readFileSync(join(root, "src/styles.css"), "utf8");
assert.ok(i18n.includes("findInPage:"), "find bar label bilingual key");
assert.ok(src.includes('t("findInPage")'), "find bar label localized in JS");
assert.ok(src.includes("find-close"), "find bar has a close button");
assert.ok(/\.find-bar\{[^}]*max-width:min\(/.test(css.replace(/\s+/g, "")),
  "find bar cannot overflow a narrow window");
assert.ok(css.includes(".find-bar input"), "find input themed (dark-safe)");
assert.ok(/@media \(max-width: 480px\) \{[^}]*\.room-attach-preview/.test(css),
  "attach preview wraps on narrow windows");
console.log("roomchat-desktop-ui: PASS");
