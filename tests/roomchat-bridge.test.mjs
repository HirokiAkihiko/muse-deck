// Agent setup (musetalk pattern): tick account -> one-paste
// instruction -> agent polls check on schedule. No DOM bridge.
// Run: node tests/roomchat-bridge.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";
const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);
const dir = mkdtempSync(join(tmpdir(), "roomchat-setup-"));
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
assert.equal(room.bridgeMemberName("Beta (work)"), "Beta-work");
assert.equal(room.bridgeMemberName("  "), "agent");
ok("member name sanitizes account names, never empty");
const id = room.setupInstruction("Alpha", "https://x/?a=b", "id");
assert.ok(id.length < 320 && !id.includes("\n"), "invite stays one short line");
assert.match(id, /SKILL\.md/); assert.match(id, /mode=both/); assert.match(id, /rahasia/);
const en = room.setupInstruction("Alpha", "https://x/?a=b", "en", "fast");
assert.match(en, /mode=fast/);
ok("short invite EN/ID: one sentence + link, detail in SKILL");
assert.equal(room.memberPresence({online:true,note:"polling",revoked:false}), "polling");
assert.equal(room.memberPresenceMark("polling"), "◔");
ok("polling presence honest, not ready");
const lib = read("src-tauri/src/lib.rs");
assert.doesNotMatch(lib, /bridge_ask/);
assert.doesNotMatch(read("src/roomchat.ts"), /bridge_ask|queueBridge|runBridge/);
assert.doesNotMatch(read("index.html"), /room-bridge-toggle/);
ok("DOM bridge retired everywhere");
console.log(`roomchat-setup: ${passed} PASS`);
