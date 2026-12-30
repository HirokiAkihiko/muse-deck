// Keluarkan anggota (revoke) regression, PC 0.5.23/drama22:
// tombol Remove dulu terkubur di Advanced tertutup di PC dan
// Android, terbaca sebagai "tidak ada tombol revoke" saat owner
// mau mengeluarkan anggota bernama saja (Mawar/Anton/Juna).
// Sekarang: tombol Keluarkan selalu terlihat di kartu anggota
// untuk owner, owner/diri sendiri tidak pernah bisa dikeluarkan,
// peran drama aktif/akun duduk wajib ketik nama persis.
// Run: node tests/roomchat-remove-member.test.mjs
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);

// Pure guard from the real transpiled source.
const dir = mkdtempSync(join(tmpdir(), "roomchat-remove-"));
const transpile = (rel) => ts.transpileModule(
  read(rel),
  { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 } },
).outputText;
writeFileSync(join(dir, "tauri-stub.mjs"), "export const invoke = async () => null;\n");
writeFileSync(join(dir, "i18n.mjs"), transpile("src/i18n.ts"));
writeFileSync(join(dir, "room-server.mjs"), transpile("src/room-server.ts"));
writeFileSync(join(dir, "roomchat.mjs"), transpile("src/roomchat.ts")
  .replaceAll("@tauri-apps/api/core", "./tauri-stub.mjs")
  .replaceAll('"./i18n"', '"./i18n.mjs"')
  .replaceAll('"./room-server"', '"./room-server.mjs"'));
const rc = await import(pathToFileURL(join(dir, "roomchat.mjs")).href);

assert.equal(typeof rc.memberRemoveGuard, "function");
for (const name of ["Mawar", "Anton", "Juna", "Sulis", "Santi"]) {
  assert.equal(rc.memberRemoveGuard(name, "agent"), "plain", name);
}
for (const name of ["Manager", "Naskah", "Produksi", "Audio", "Branding", "Channel"]) {
  assert.equal(rc.memberRemoveGuard(name, "agent"), "typed", name);
  assert.equal(rc.isDramaRoleMemberName(name), true, name);
}
assert.equal(rc.memberRemoveGuard("Mawar", "agent", { seated: true }), "typed");
assert.equal(rc.memberRemoveGuard("Boz-Hayakana", "owner"), "blocked");
assert.equal(rc.memberRemoveGuard("Mawar", "agent", { isSelf: true }), "blocked");
assert.equal(rc.memberRemoveGuard("Mawar", "agent", { revoked: true }), "blocked");
assert.equal(rc.isDramaRoleMemberName("Mawar"), false);
ok("guard: bernama saja plain, peran aktif typed, owner/diri blocked");

// PC: tombol remove tidak lagi di balik advOpen.
const src = read("src/roomchat.ts");
const memberRender = src.slice(src.indexOf("function renderMembers"),
  src.indexOf("function renderTasks"));
const removeAt = memberRender.indexOf('data-member-action="remove"');
const advGateAt = memberRender.indexOf("if (advOpen");
assert.ok(removeAt > -1 && removeAt < advGateAt,
  "tombol Keluarkan terlihat tanpa membuka Advanced");
assert.equal(memberRender.split('data-member-action="remove"').length - 1, 1,
  "satu tombol remove saja");
assert.match(memberRender, /memberRemoveGuard\(m\.name, m\.role/);
ok("PC tombol Keluarkan di kartu anggota, bukan Advanced");

// PC handler: typed confirm + RPC + announce di tempat klik.
const handler = src.slice(src.indexOf('action === "remove"'));
assert.match(handler.slice(0, 1600), /roomRemoveRoleBody/);
assert.match(handler.slice(0, 1600), /roomRemoveTypeLabel/);
assert.match(handler.slice(0, 1600), /roomRemoveCancelled/);
assert.match(handler.slice(0, 1600), /"roomchat_remove_member"/);
assert.match(handler.slice(0, 1600), /announce\(t\("roomMemberRemoved"/);
ok("PC konfirmasi ketik nama untuk peran aktif, hasil diumumkan");

// i18n bilingual + label Keluarkan.
const i18n = read("src/i18n.ts");
for (const key of ["roomRemoveMember", "roomConfirmRemoveTitle",
  "roomConfirmRemoveBody", "roomRemoveRoleBody",
  "roomRemoveTypeLabel", "roomRemoveCancelled", "roomMemberRemoved"]) {
  const line = i18n.split("\n").find((l) => l.includes(`${key}:`));
  assert.ok(line && line.includes("en:") && line.includes("id:"),
    `${key} bilingual`);
}
assert.match(i18n, /roomRemoveMember: \{ en: "Remove", id: "Keluarkan" \}/);
ok("label Keluarkan bilingual");

// Android: tombol di luar advancedOpen, guard cermin PC.
const main = read(
  "android/app/src/main/java/com/musedeck/app/MainActivity.kt");
const roomchatKt = read(
  "android/app/src/main/java/com/musedeck/app/Roomchat.kt");
assert.match(roomchatKt, /fun memberRemoveGuard\(/);
assert.match(roomchatKt, /DRAMA_ROLE_MEMBER_NAMES/);
const membersKt = main.slice(main.indexOf("private fun renderMembers"),
  main.indexOf("private fun renderTasks"));
const keluarAt = membersKt.indexOf("Keluarkan $name dari room");
const advKtAt = membersKt.indexOf("if (advancedOpen)");
assert.ok(keluarAt > -1 && keluarAt < advKtAt,
  "Android tombol Keluarkan tanpa membuka Advanced");
assert.ok(!membersKt.includes("Hapus $name dari room"),
  "tombol Hapus lama di Advanced sudah pergi");
assert.match(membersKt, /memberRemoveGuard\(/);
assert.match(membersKt, /Ketik \$name persis/);
assert.match(main, /"roomchat_remove_member"/);
ok("Android tombol Keluarkan + ketik nama peran aktif");

// Skema + server lokal: RPC owner-only, owner dilindungi,
// riwayat tetap (revoke hanya stamp revoked_at).
const schema = read("roomchat/supabase/schema.sql");
const rpcSql = schema.slice(
  schema.indexOf("create or replace function public.roomchat_remove_member"));
assert.match(rpcSql.slice(0, 1400), /only the room owner can remove members/);
assert.match(rpcSql.slice(0, 1400), /the owner cannot be removed/);
assert.match(rpcSql.slice(0, 1400), /member already revoked/);
ok("skema roomchat_remove_member owner-only, owner dilindungi");

console.log(`\n${passed} groups passed`);
