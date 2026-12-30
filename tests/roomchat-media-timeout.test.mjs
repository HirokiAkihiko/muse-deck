// Bulk-attach finalize timeout regression (2026-12-23).
// Live bug: bulk attach, a 20.9 MB file intermittently died at
// finalize with a Postgres statement timeout. Roots: (1) chunks
// appended into one bytea (data = data || chunk), rewriting the
// whole TOAST value per 512 KiB chunk — O(n^2) write; (2) finish
// detoasted the full file several times (select * twice, sha256,
// magic, copy into roomchat_media, delete the upload) inside one
// statement, against the anon role's short statement_timeout
// (a function-level SET statement_timeout does NOT re-arm the
// already-running statement's timer — proven on local PG16);
// (3) neither desktop nor Android retried finish, even though a
// retry through media_begin is idempotent (duplicate/resume);
// (4) Android gave every RPC a 15 s read timeout, chunks included.
// Contract: one row per chunk (insert-only upload, finish
// reparents rows — no byte copy), metadata-only selects, bounded
// expiry cleanup, duplicate-before-closed/observer in begin so a
// lost finish response retries cleanly, and bounded client retry
// of transient failures via re-begin on desktop + Android.
// Run: node tests/roomchat-media-timeout.test.mjs
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import assert from "node:assert/strict";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0;
const ok = (label) => { passed += 1; console.log(`PASS ${label}`); };

// --- desktop predicate + deadlines (behavioural, transpiled) ---
const dir = mkdtempSync(join(tmpdir(), "roomchat-media-timeout-"));
const transpile = (rel) => ts.transpileModule(read(rel), {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
}).outputText;
writeFileSync(join(dir, "tauri-stub.mjs"), "export const invoke = async () => null;\n");
writeFileSync(join(dir, "i18n.mjs"), transpile("src/i18n.ts"));
writeFileSync(join(dir, "room-server.mjs"), transpile("src/room-server.ts"));
writeFileSync(join(dir, "roomchat.mjs"), transpile("src/roomchat.ts")
  .replace('from "@tauri-apps/api/core"', 'from "./tauri-stub.mjs"')
  .replace('from "./i18n"', 'from "./i18n.mjs"')
  .replace('from "./room-server"', 'from "./room-server.mjs"'));
const mod = await import(pathToFileURL(join(dir, "roomchat.mjs")).href);

assert.equal(typeof mod.isRetryableMediaError, "function",
  "isRetryableMediaError exported");
const retryable = [
  { status: 500, detail: "canceling statement due to statement timeout" },
  { status: 503, detail: "Service Unavailable" },
  { status: 0, detail: "network failed" },
  { status: 400, detail: "media upload not found" },
  { status: 400, detail: "media upload expired; start again" },
];
for (const e of retryable) {
  assert.equal(mod.isRetryableMediaError(e), true, JSON.stringify(e));
}
const fatal = [
  { status: 400, detail: "observers cannot post" },
  { status: 400, detail: "room is closed" },
  { status: 400, detail: "media sha256 mismatch; the received bytes are not the declared file" },
  { status: 400, detail: "file content does not match its type (image/png)" },
  { status: 404, detail: "Could not find the function public.roomchat_media_finish" },
  { status: 400, detail: "media chunk out of order (expected seq 3, got 1)" },
];
for (const e of fatal) {
  assert.equal(mod.isRetryableMediaError(e), false, JSON.stringify(e));
}
ok("desktop retry predicate: timeout/network/5xx/start-again retry, validation fatal");

assert.ok(mod.rpcTimeoutMs("roomchat_media_finish") >= 120_000,
  "finish client deadline outlives a raised server timeout");
assert.ok(mod.rpcTimeoutMs("roomchat_media_begin") >= 60_000,
  "begin (expiry cleanup) gets more than a poll");
assert.equal(mod.rpcTimeoutMs("roomchat_media_chunk"), 120_000);
assert.equal(mod.rpcTimeoutMs("roomchat_check"), 15_000);
ok("desktop deadlines: finish/begin/chunk long, poll short");

// --- schema shape (static; behaviour proven in roomchat/e2e/pg-test.py) ---
const schema = read("roomchat/supabase/schema.sql");
assert.match(schema, /create table if not exists public\.roomchat_media_chunks/,
  "one row per chunk table exists");
assert.doesNotMatch(schema, /data = data \|\|/,
  "no bytea append rewrite left");
const fnSlice = (name, next) => {
  const a = schema.indexOf(`create or replace function public.${name}`);
  assert.ok(a >= 0, `${name} exists`);
  const b = next ? schema.indexOf(`create or replace function public.${next}`, a) : schema.length;
  return schema.slice(a, b > a ? b : schema.length);
};
const begin = fnSlice("roomchat_media_begin", "roomchat_media_chunk");
const chunk = fnSlice("roomchat_media_chunk", "roomchat_media_finish");
const finish = fnSlice("roomchat_media_finish", "roomchat_media_info");
const getChunk = fnSlice("roomchat_media_get_chunk", "roomchat_task_create");
for (const [label, body] of [["begin", begin], ["chunk", chunk], ["finish", finish]]) {
  // select * from auth/meta helpers is small; the detoast trap was
  // selecting whole upload/media rows (the file bytes).
  assert.doesNotMatch(body, /select \* into \w+\s+from public\.roomchat_media/,
    `${label}: no whole-row media select (detoast)`);
}
assert.match(chunk, /insert into public\.roomchat_media_chunks/,
  "chunk inserts one row");
assert.match(finish, /string_agg\(/, "finish hashes assembled chunk rows once");
assert.match(finish, /update public\.roomchat_media_chunks\s+set media_id/,
  "finish reparents chunk rows instead of copying bytes");
assert.doesNotMatch(finish, /v_upload\.data/,
  "finish never materialises the whole upload row");
assert.match(getChunk, /roomchat_media_chunks/, "download reads chunk rows");
assert.match(getChunk, /substring\(/, "legacy finished media still downloadable");
// A finish that committed but whose response was lost must retry
// as duplicate even if the room closed / role changed meanwhile.
const dupAt = begin.indexOf("'duplicate', true");
const closedAt = begin.indexOf("room is closed");
assert.ok(dupAt >= 0 && closedAt > dupAt,
  "begin duplicate check precedes closed/observer rejection");
// Expiry cleanup inside begin must be bounded work per statement.
const cleanup = fnSlice("roomchat__cleanup_uploads", "roomchat_create_room");
assert.match(cleanup, /limit/i, "cleanup deletes a bounded batch");
ok("schema: chunk rows, no append/copy/detoast-*, duplicate-first, bounded cleanup");

// --- client retry loops (static mirror; predicate proven above) ---
const desktop = read("src/roomchat.ts");
const uploadOne = desktop.slice(desktop.indexOf("async function uploadOne"),
  desktop.indexOf("async function sendMedia"));
assert.match(uploadOne, /isRetryableMediaError/,
  "desktop uploadOne retries transient failures via re-begin");
assert.match(uploadOne, /attempt/, "desktop uploadOne has bounded attempts");

const androidRoom = read("android/app/src/main/java/com/musedeck/app/Roomchat.kt");
assert.match(androidRoom, /fun isRetryableMediaRpc\(/, "Android predicate exists");
assert.match(androidRoom, /fun rpcReadTimeoutMs\(/, "Android per-RPC deadline exists");
const androidMain = read("android/app/src/main/java/com/musedeck/app/MainActivity.kt");
assert.match(androidMain, /readTimeout = rpcReadTimeoutMs\(fn\)\.toInt\(\)|readTimeout = rpcReadTimeoutMs\(fn\)/,
  "Android postRpcRaw uses per-RPC read timeout");
const uploadPending = androidMain.slice(
  androidMain.indexOf("private fun uploadPendingMedia"),
  androidMain.indexOf("private fun canAttachMedia"));
assert.match(uploadPending, /isRetryableMediaRpc/,
  "Android upload retries transient failures via re-begin");
ok("desktop + Android bounded retry loops wired");

console.log(`roomchat-media-timeout: ${passed} passed`);
