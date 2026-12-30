// Roomchat attachment UI regression: server stored txt/PNG/MP4/PDF
// fine (sha256 ok) but the Windows UI showed only the file name —
// no preview, nothing clickable. Root cause: kind "file" fell into
// the <img> branch (broken image) and the download button only
// existed after the bytes finished loading, so a slow/failed fetch
// left dead metadata. Contract: every kind gets a visible card +
// download button up front; preview by kind.
// Run: node tests/roomchat-media-ui.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const dir = mkdtempSync(join(tmpdir(), "roomchat-media-ui-"));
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
const { mediaRenderPlan } = await import(pathToFileURL(join(dir, "roomchat.mjs")).href);

assert.equal(typeof mediaRenderPlan, "function", "mediaRenderPlan exported");
assert.equal(mediaRenderPlan("image", "image/png", "a.png"), "image");
assert.equal(mediaRenderPlan("video", "video/mp4", "a.mp4"), "video");
assert.equal(mediaRenderPlan("file", "text/plain", "a.txt"), "text");
assert.equal(mediaRenderPlan("file", "application/pdf", "a.pdf"), "file");
assert.equal(mediaRenderPlan("file", "application/zip", "a.zip"), "file");
// A lying/unknown kind never becomes a broken <img>.
assert.equal(mediaRenderPlan("file", "image/png", "a.png"), "image");
assert.equal(mediaRenderPlan("", "", "a.bin"), "file");

const src = readFileSync(join(root, "src/roomchat.ts"), "utf8");
const render = src.slice(src.indexOf("function renderMediaInto"));
const body = render.slice(0, render.indexOf("\n  function appendMessages"));
// Download button is created before any fetch resolves.
assert.ok(body.indexOf("roomMediaDownload") < body.indexOf("fetchMedia"),
  "download button exists before fetch");
// No else-branch <img> for non-image kinds.
assert.ok(!/else \{\s*const img/.test(body), "file kind is not rendered as img");

const kt = readFileSync(join(root,
  "android/app/src/main/java/com/musedeck/app/MainActivity.kt"), "utf8");
assert.ok(kt.includes("mediaRenderPlan(meta.kind, meta.mime, meta.name)"),
  "Android preview plan uses kind+mime+extension, file-kind PNG renders");

// --- Queue B (2026-12-23): silent download, bulk attach, paste ---
const rc2 = await import(pathToFileURL(join(dir, "roomchat.mjs")).href);
// (2) Bulk: every picked file is judged; bad ones named, good ones kept.
assert.equal(typeof rc2.planAttachmentBatch, "function", "planAttachmentBatch exported");
const batch = rc2.planAttachmentBatch([
  { name: "a.png", type: "image/png", size: 10 },
  { name: "b.txt", type: "text/plain", size: 10 },
  { name: "big.png", type: "image/png", size: 9 * 1024 * 1024 },
  { name: "empty.pdf", type: "application/pdf", size: 0 },
]);
assert.deepEqual(batch.accepted.map((x) => x.name), ["a.png", "b.txt"]);
assert.deepEqual(batch.rejected.map((x) => x.name), ["big.png", "empty.pdf"]);
assert.ok(batch.rejected.every((x) => typeof x.error === "string" && x.error));
// (3) Paste: generic/unnamed clipboard files get a real unique name+ext;
// a real file name is kept as-is.
assert.equal(typeof rc2.pastedFileName, "function", "pastedFileName exported");
const when = new Date("2026-12-23T09:05:07Z");
assert.match(rc2.pastedFileName({ name: "image.png", type: "image/png" }, when, 0),
  /^pasted-\d{8}-\d{6}\.png$/);
assert.match(rc2.pastedFileName({ name: "", type: "image/jpeg" }, when, 1),
  /^pasted-\d{8}-\d{6}-2\.jpg$/);
assert.match(rc2.pastedFileName({ name: "", type: "application/pdf" }, when, 0),
  /\.pdf$/);
assert.equal(rc2.pastedFileName({ name: "laporan.pdf", type: "application/pdf" }, when, 0),
  "laporan.pdf");
// Source contracts: multi-pick, paste handler, sequential send,
// partial failure keeps the unsent queue, download announces
// success/failure with name + location (never silent).
assert.ok(src.includes(".multiple = true"), "attach input allows many files");
assert.ok(/room-input"\)[^\n]*addEventListener\("paste"/.test(src)
  || src.includes('addEventListener("paste"'), "paste handler on room input");
assert.ok(src.includes("clipboardData"), "paste reads clipboard files");
assert.ok(src.includes("roomMediaDownloadDone"), "download success announced");
assert.ok(src.includes("roomMediaDownloadFail"), "download failure announced");
const i18n2 = readFileSync(join(root, "src/i18n.ts"), "utf8");
for (const key of ["roomMediaDownloadDone", "roomMediaDownloadFail",
  "roomAttachRejected", "roomAttachCount", "roomMediaSentMany",
  "roomMediaSendPartial"]) {
  const line = i18n2.split("\n").find((l) => l.includes(`${key}:`));
  assert.ok(line && line.includes("en:") && line.includes("id:"),
    `${key} bilingual`);
}
assert.ok(/roomMediaDownloadDone:.*\{folder\}/.test(i18n2),
  "download toast names the folder the user picked");
console.log("roomchat-media-ui: PASS");
