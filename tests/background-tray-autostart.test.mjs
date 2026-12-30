// 0.5.22: aplikasi jalan di latar belakang. Close-to-tray
// default nyala, menu tray jelas (buka lagi / keluar beneran),
// room tersimpan terbuka sendiri saat startup, polling room
// tetap jalan walau panel tersembunyi/jendela di tray.
// Run: node tests/background-tray-autostart.test.mjs
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);

const store = read("src-tauri/src/store.rs");
assert.match(store,
  /#\[serde\(default = "default_true"\)\]\s*\n\s*pub close_to_tray: bool,/);
assert.match(store, /close_to_tray: true,/);
assert.ok(!store.includes("close_to_tray: false,"));
ok("close-to-tray default nyala (instalasi baru + field absen)");

const lib = read("src-tauri/src/lib.rs");
// Menutup jendela menyembunyikan ke tray, bukan keluar, selama
// setting nyala dan ikon tray ada.
assert.match(lib, /WindowEvent::CloseRequested/);
assert.match(lib,
  /if close_to_tray && app_handle\.tray_by_id\("main"\)\.is_some\(\) \{\s*\n\s*api\.prevent_close\(\);\s*\n\s*let _ = window_clone\.hide\(\);/);
// Menu tray: buka lagi + keluar beneran, status tooltip jelas.
assert.match(lib, /"show", "Buka Tim Drama Muse"/);
assert.match(lib, /"quit", "Keluar \(berhenti total\)"/);
assert.match(lib, /"show" => show_main_window\(app\)/);
assert.match(lib, /"quit" => app\.exit\(0\)/);
assert.match(lib, /jalan di latar belakang/);
ok("tray: tutup = sembunyi, menu Buka/Keluar beneran, tooltip jelas");

const room = read("src/roomchat.ts");
// Polling tidak lagi berhenti saat panel room tersembunyi.
assert.ok(!room.includes(
  'if (!force && !bridgeCfg(entry).on && $("panel-room")'));
assert.match(room, /Polling jalan terus walau panel room tersembunyi/);
assert.match(room, /export function hasSavedRoom\(\)/);
ok("polling room jalan terus di latar belakang");

const main = read("src/main.ts");
assert.match(main, /hasSavedRoom/);
assert.match(main,
  /if \(!initial\.needsOnboarding && hasSavedRoom\(\)\) setPanel\("room"\);/);
ok("startup: room tersimpan terbuka sendiri, onboarding utuh");

const i18n = read("src/i18n.ts");
assert.match(i18n, /aplikasi tetap jalan di latar belakang \(keluar beneran dari menu tray\)/);
assert.match(i18n, /app keeps running in the background \(quit for real from the tray menu\)/);
ok("label setting close-to-tray jelas dua bahasa");

console.log(`\n${passed} passed`);
