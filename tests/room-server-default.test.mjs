// drama18: default server room lokal/tunnel, backup & link
// undangan Supabase lama wajib ditanyakan, invite baru membawa
// server aktif. Run: node tests/room-server-default.test.mjs
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import {
  PC_LOCAL_ROOM_URL, TUNNEL_ROOM_URL, LOCAL_ROOM_ANON,
  agentInviteServer,
  defaultRoomServer, inviteLinkServerUrl, isAcceptableRoomAnon,
  monitorModeServer,
  isSupabaseRoomUrl, resolveImportedRoomServer, retargetInviteLink,
  roomRpcUsesBackend, roomServerKind, roomServerLabel,
  roomUrlsNeedServerChoice,
} from "../src/room-server.ts";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);

// Default instalasi baru.
assert.deepEqual(defaultRoomServer("pc"),
  { url: "http://127.0.0.1:8787", anon: "lokal" });
assert.deepEqual(defaultRoomServer("android"),
  { url: TUNNEL_ROOM_URL, anon: "lokal" });
assert.equal(PC_LOCAL_ROOM_URL, "http://127.0.0.1:8787");
assert.equal(LOCAL_ROOM_ANON, "lokal");
ok("default PC lokal 127.0.0.1:8787, Android tunnel, anon lokal");

// Klasifikasi + label jujur.
assert.equal(roomServerKind(PC_LOCAL_ROOM_URL), "lokal");
assert.equal(roomServerKind(TUNNEL_ROOM_URL), "tunnel");
assert.equal(roomServerKind("https://abcd.supabase.co"), "supabase");
assert.equal(roomServerKind("https://room.example.com"), "kustom");
assert.equal(roomServerKind(""), "kosong");
assert.match(roomServerLabel(PC_LOCAL_ROOM_URL), /Server lokal/);
assert.match(roomServerLabel(TUNNEL_ROOM_URL), /Tunnel/);
assert.match(roomServerLabel("https://abcd.supabase.co"),
  /Supabase lama \(abcd\.supabase\.co\)/);
assert.ok(isSupabaseRoomUrl("https://x.supabase.co"));
assert.ok(!isSupabaseRoomUrl("https://supabase.co.evil.example"));
ok("klasifikasi lokal/tunnel/supabase/kustom + label");

// Deteksi backup yang wajib ditanya.
assert.ok(roomUrlsNeedServerChoice(
  [PC_LOCAL_ROOM_URL, "https://abcd.supabase.co"]));
assert.ok(!roomUrlsNeedServerChoice([PC_LOCAL_ROOM_URL, TUNNEL_ROOM_URL]));
assert.ok(!roomUrlsNeedServerChoice(["", ""]));
ok("backup supabase terdeteksi, lokal/tunnel tidak ditanya");

// Resolusi import: pilihan lokal mengalihkan, tetap = apa adanya,
// lokal/tunnel apa adanya, kosong = default.
assert.deepEqual(
  resolveImportedRoomServer("https://abcd.supabase.co", "sb_x", true, "pc"),
  defaultRoomServer("pc"));
assert.deepEqual(
  resolveImportedRoomServer("https://abcd.supabase.co", "sb_x", false, "pc"),
  { url: "https://abcd.supabase.co", anon: "sb_x" });
assert.deepEqual(
  resolveImportedRoomServer(TUNNEL_ROOM_URL, "lokal", false, "pc"),
  { url: TUNNEL_ROOM_URL, anon: "lokal" });
assert.deepEqual(
  resolveImportedRoomServer("", "", true, "android"),
  defaultRoomServer("android"));
ok("resolusi import backup/join sesuai pilihan");

// Regresi 0.5.20: backup ekspor dari VPS beralamat lokal
// http://127.0.0.1:8787. Di PC lain tetap diarahkan lokal,
// di HP dialihkan ke tunnel (loopback HP bukan VPS itu),
// token tidak berubah. Validator ekspor Rust wajib menerima
// http host privat dan menolak http publik, pesan Indonesia.
assert.deepEqual(
  resolveImportedRoomServer(PC_LOCAL_ROOM_URL, "lokal", true, "pc"),
  { url: PC_LOCAL_ROOM_URL, anon: "lokal" });
assert.deepEqual(
  resolveImportedRoomServer(PC_LOCAL_ROOM_URL, "lokal", true, "android"),
  { url: TUNNEL_ROOM_URL, anon: "lokal" });
assert.deepEqual(
  resolveImportedRoomServer("http://localhost:8787", "lokal", false, "android"),
  { url: TUNNEL_ROOM_URL, anon: "lokal" });
const backupRs = read("src-tauri/src/backup.rs");
assert.match(backupRs, /fn is_private_http_host/);
assert.match(backupRs, /"http" => u\.host_str\(\)\.is_some_and\(is_private_http_host\)/);
assert.match(backupRs, /URL server room di backup tidak valid/);
assert.ok(!backupRs.includes("invalid room server URL"));
const roomchatKt = read(
  "android/app/src/main/java/com/musedeck/app/Roomchat.kt");
assert.match(roomchatKt,
  /roomServerKind\(url\) == RoomServerKind\.LOKAL ->\s*\n\s*TUNNEL_ROOM_URL to LOCAL_ROOM_ANON/);
ok("backup lokal VPS: PC tetap lokal, HP ke tunnel, validator Rust privat");

// Invite lama dialihkan token sama; invite baru server aktif.
const oldLink = "musedeck://room?room=tim-1&name=Manager" +
  "&token=tok-uji&url=https%3A%2F%2Fabcd.supabase.co" +
  "&anon=sb_x&mode=both";
assert.equal(inviteLinkServerUrl(oldLink), "https://abcd.supabase.co");
const moved = retargetInviteLink(oldLink, PC_LOCAL_ROOM_URL, "lokal");
const u = new URL(moved);
assert.equal(u.searchParams.get("token"), "tok-uji");
assert.equal(u.searchParams.get("room"), "tim-1");
// Undangan tidak boleh beralamat 127.0.0.1: poller agen di
// akun Muse berjalan di luar VPS, loopback di sana bukan
// server ini. Target lokal selalu diwakili tunnel-nya.
assert.equal(u.searchParams.get("url"), TUNNEL_ROOM_URL);
assert.equal(u.searchParams.get("anon"), "lokal");
assert.equal(u.searchParams.get("mode"), "both");
assert.equal(retargetInviteLink("bukan link", PC_LOCAL_ROOM_URL, "lokal"),
  "bukan link");
ok("invite lama dialihkan ke tunnel, token/mode sama persis");
assert.deepEqual(agentInviteServer(PC_LOCAL_ROOM_URL, "lokal"),
  { url: TUNNEL_ROOM_URL, anon: "lokal" });
assert.deepEqual(
  agentInviteServer("https://abcd.supabase.co", "sb_x"),
  { url: "https://abcd.supabase.co", anon: "sb_x" });
assert.deepEqual(agentInviteServer(TUNNEL_ROOM_URL, "lokal"),
  { url: TUNNEL_ROOM_URL, anon: "lokal" });
ok("agentInviteServer: lokal jadi tunnel, lain apa adanya");

// Anon lokal pendek diterima hanya di server lokal/tunnel.
assert.ok(isAcceptableRoomAnon(PC_LOCAL_ROOM_URL, "lokal"));
assert.ok(isAcceptableRoomAnon(TUNNEL_ROOM_URL, "lokal"));
assert.ok(!isAcceptableRoomAnon("https://abcd.supabase.co", "lokal"));
assert.ok(isAcceptableRoomAnon(
  "https://abcd.supabase.co", "sb_publishable_1234567890"));
ok("anon lokal diterima lokal/tunnel saja");

// Wiring UI PC: default, label, dialog import + join.
const room = read("src/roomchat.ts");
const main = read("src/main.ts");
const html = read("index.html");
assert.match(room, /defaultRoomServer\("pc"\)/);
assert.match(room, /roomServerLabel\(store\.url\)/);
assert.match(room, /Link undangan menunjuk Supabase lama/);
assert.match(room, /Pakai server lokal/);
assert.match(room, /Tetap Supabase lama/);
assert.match(room, /retargetInviteLink\(rawLink, store\.url, store\.anon\)/);
assert.ok(html.includes('id="room-server-label"'));
assert.ok(html.includes('id="room-modal-extra"'));
assert.match(main, /Backup menunjuk Supabase lama/);
assert.match(main, /roomUrlsNeedServerChoice\(urls\)/);
assert.match(main, /focusOk: true/);
ok("wiring PC: default, label server, dialog import/join");

// Wiring Android: default tunnel, dialog, label.
const kt = read("android/app/src/main/java/com/musedeck/app/Roomchat.kt");
const act = read(
  "android/app/src/main/java/com/musedeck/app/MainActivity.kt");
assert.ok(kt.includes("TUNNEL_ROOM_URL"));
assert.ok(kt.includes("fun resolveImportedRoomServer"));
assert.ok(kt.includes("fun retargetInviteLink"));
assert.match(act, /Backup menunjuk Supabase lama/);
assert.match(act, /Link undangan menunjuk Supabase lama/);
assert.match(act, /Pulihkan \+ pakai tunnel/);
assert.match(act, /roomServerLabel\(sharedUrl\)/);
assert.match(act, /roomServerLabel\(effectiveUrl\(room\)\)/);
// Invite dibuat dari server efektif room (lokal/tunnel bila itu
// yang aktif), bukan hardcode Supabase.
assert.match(act, /effectiveUrl\(room\), effectiveAnon\(room\)/);
ok("wiring Android: default tunnel, dialog, label, invite efektif");

// Bug 0.5.18: RPC http loopback jatuh ke fetch WebView dan
// mati di preflight CORS (server lokal tanpa CORS, OPTIONS 501)
// -> tes koneksi selalu "Failed to fetch". Semua http wajib
// lewat backend Rust. Bug 0.5.24: tunnel HTTPS ke server lokal
// yang sama juga tanpa CORS, jadi Mode pemantau PC poll-nya
// mati senyap dan room kosong — tunnel wajib backend juga.
// Supabase punya CORS, tetap fetch biasa.
assert.ok(roomRpcUsesBackend(PC_LOCAL_ROOM_URL));
assert.ok(roomRpcUsesBackend("http://localhost:8787"));
assert.ok(roomRpcUsesBackend("http://100.64.1.2:8787"));
assert.ok(roomRpcUsesBackend(TUNNEL_ROOM_URL));
assert.ok(!roomRpcUsesBackend("https://abcd.supabase.co"));
const roomchatTs = read("src/roomchat.ts");
assert.match(roomchatTs, /if \(roomRpcUsesBackend\(store\.url\)\)/);
assert.ok(!roomchatTs.includes("localhost|127"));
ok("RPC http + tunnel lewat backend Rust, Supabase fetch");

// Aktivasi peran sembuh sendiri: token tidak cocok -> satu
// konfirmasi rotasi + setup baru, bukan buntu Advanced.
// Mode pemantau memblokir aktivasi PC seperti Android, dan
// teks setup menyuruh mengganti setup lama.
assert.match(roomchatTs, /roomchat_rotate_token/);
assert.match(roomchatTs, /Ganti token \+ siapkan setup/);
assert.match(roomchatTs,
  /if \(monitorMode\(\)\) \{ announce\(t\("roomMonitorBanner"\)\); return; \}/);
assert.match(roomchatTs, /ganti setup lama room ini/);
assert.match(roomchatTs, /agentInviteServer\(store\.url, store\.anon\)/);
assert.match(act, /confirmRotateRoleToken/);
assert.match(act, /roomchat_presence/);
assert.match(act, /ganti setup lama room ini/);
ok("aktivasi: rotasi pemulihan, guard pemantau, setup ganti lama");

// Toggle Mode pemantau PC (0.5.22): nyala otomatis menembak
// tunnel tanpa setting manual, mati kembali ke server lokal.
// Server kustom tidak pernah ditimpa; VPS pekerja yang tidak
// sengaja menyalakan pemantau pulih persis ke lokal saat mati.
assert.deepEqual(monitorModeServer(true, PC_LOCAL_ROOM_URL, "lokal"),
  { url: TUNNEL_ROOM_URL, anon: "lokal", changed: true });
assert.deepEqual(monitorModeServer(true, "http://localhost:8787", "lokal"),
  { url: TUNNEL_ROOM_URL, anon: "lokal", changed: true });
assert.deepEqual(
  monitorModeServer(true, "https://abcd.supabase.co", "sb_x"),
  { url: TUNNEL_ROOM_URL, anon: "lokal", changed: true });
assert.deepEqual(monitorModeServer(true, "", ""),
  { url: TUNNEL_ROOM_URL, anon: "lokal", changed: true });
assert.deepEqual(monitorModeServer(true, TUNNEL_ROOM_URL, "lokal"),
  { url: TUNNEL_ROOM_URL, anon: "lokal", changed: false });
assert.deepEqual(
  monitorModeServer(true, "https://room.example.com", "kunci-kustom-123456"),
  { url: "https://room.example.com", anon: "kunci-kustom-123456",
    changed: false });
assert.deepEqual(monitorModeServer(false, TUNNEL_ROOM_URL, "lokal"),
  { url: PC_LOCAL_ROOM_URL, anon: "lokal", changed: true });
assert.deepEqual(monitorModeServer(false, PC_LOCAL_ROOM_URL, "lokal"),
  { url: PC_LOCAL_ROOM_URL, anon: "lokal", changed: false });
assert.deepEqual(
  monitorModeServer(false, "https://room.example.com", "kunci-kustom-123456"),
  { url: "https://room.example.com", anon: "kunci-kustom-123456",
    changed: false });
assert.deepEqual(
  monitorModeServer(false, "https://abcd.supabase.co", "sb_x"),
  { url: "https://abcd.supabase.co", anon: "sb_x", changed: false });
// Bolak-balik toggle dari lokal pulih persis, anon tetap lokal.
const onOnce = monitorModeServer(true, PC_LOCAL_ROOM_URL, "lokal");
assert.deepEqual(monitorModeServer(false, onOnce.url, onOnce.anon),
  { url: PC_LOCAL_ROOM_URL, anon: "lokal", changed: true });
// Wiring handler: toggle menerapkan monitorModeServer, persist,
// segarkan kolom setting + label, umumkan server sekarang.
assert.match(roomchatTs,
  /const next = monitorModeServer\(on, store\.url, store\.anon\);/);
assert.match(roomchatTs,
  /store\.url = next\.url; store\.anon = next\.anon; persist\(\);/);
assert.match(roomchatTs, /fillSupabaseFields\(\);\s*\n\s*connState = "saved"; renderConn\(\);/);
assert.match(roomchatTs, /t\("roomMonitorServer"/);
assert.match(roomchatTs, /if \(next\.changed && active\(\)\) void poll\(true\);/);
const i18nTs = read("src/i18n.ts");
assert.match(i18nTs, /server otomatis ke tunnel; mati = kembali ke server lokal/);
assert.match(i18nTs, /roomMonitorServer:/);
ok("toggle pemantau PC: nyala ke tunnel, mati ke lokal, kustom aman");

// Pemantau yang sudah nyala sebelum update tidak melewati handler
// toggle: URL lama harus diselaraskan saat init + sesudah impor
// backup, kalau tidak poll gagal senyap dan room tampil kosong
// padahal riwayat ada di perangkat pekerja (keluhan client
// 31 Des 2026). Teks kosong mode pemantau tidak boleh menyuruh
// mencentang akun di perangkat pemantau.
assert.match(roomchatTs, /const reconcileMonitorServer = \(\): boolean => \{/);
assert.match(roomchatTs,
  /if \(!monitorMode\(\)\) return false;\s*\n\s*const next = monitorModeServer\(true, store\.url, store\.anon\);/);
assert.equal(
  (roomchatTs.match(/reconcileMonitorServer\(\);/g) || []).length, 2,
  "reconcile dipanggil saat init dan sesudah impor backup");
assert.match(roomchatTs,
  /monitorMode\(\) \? "roomEmptyChatMonitor" : "roomEmptyChat"/);
assert.match(i18nTs, /roomEmptyChatMonitor:/);
assert.match(i18nTs, /jangan centang akun di perangkat ini/);
ok("pemantau nyala sebelum update: URL diselaraskan, teks kosong jujur");

console.log(`\n${passed} passed`);
