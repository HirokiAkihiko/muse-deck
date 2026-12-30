// drama21: bug scroll roomchat Android — masuk room mendarat di
// pesan terbaru sesudah layout, pesan baru tidak menarik pembaca
// riwayat, tombol lompat ke bawah saat jauh dari bawah.
// Run: node tests/roomchat-scroll-android.test.mjs
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0; const ok = (l) => console.log(`PASS ${++passed} ${l}`);

const main = read(
  "android/app/src/main/java/com/musedeck/app/MainActivity.kt");
const roomchat = read(
  "android/app/src/main/java/com/musedeck/app/Roomchat.kt");

// Akar bug lama tidak boleh kembali: fullScroll diposting
// sebelum layout daftar pesan selesai.
assert.ok(!main.includes(".fullScroll("),
  "fullScroll lama masih ada di MainActivity");
ok("tidak ada fullScroll sebelum layout");

// Posisi diterapkan sesudah layout final.
assert.match(main, /fun applyChatScrollAfterLayout/);
assert.match(main, /OnGlobalLayoutListener/);
assert.match(main, /chatRestoredScrollY\(/);
ok("posisi scroll diterapkan sesudah layout");

// Masuk room: muat pertama wajib ke pesan terbaru.
assert.match(main, /chatPendingInitialScroll = true/);
assert.match(roomchat, /fun chatShouldStickToBottom/);
ok("muat pertama menempel ke pesan terbaru");

// Pembaca di atas: posisi dipertahankan + tombol lompat.
assert.match(main, /savedChatScrollY/);
assert.match(main, /jumpToBottomButton/);
assert.match(main, /Pesan terbaru/);
assert.match(main, /Latest messages/);
assert.match(roomchat, /fun chatShowJumpToBottom/);
ok("posisi baca dipertahankan, tombol lompat dua bahasa");

// Pesan sendiri terkirim: lompat ke bawah sekali.
assert.match(main, /chatForceBottomOnce = true/);
ok("pesan sendiri lompat ke bawah");

// Keyboard naik tidak menarik pembaca riwayat.
const keyboard = main.slice(main.indexOf("fun onKeyboardShown"));
assert.match(keyboard.slice(0, 600), /chatStickToBottom/);
ok("keyboard menghormati posisi baca");

console.log(`\n${passed} groups passed`);
