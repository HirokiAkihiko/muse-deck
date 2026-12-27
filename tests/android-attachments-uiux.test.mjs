// Android attachments + UI/UX sweep contracts (Bagian C).
// Pins confirmed gaps found in the Standard-tier scan:
//  download failure naming/location/notification, bulk room
//  attach, clipboard/rich-content paste, ROOM import/export
//  labels + desktop-compatible formats, and all-screen UI/UX
//  (nav label clipping, silent dead header buttons, status
//  truncation, light-mode contrast, decision-inbox overflow,
//  tour card, hub empty-state escape).
// Run: node tests/android-attachments-uiux.test.mjs
import assert from "node:assert";
import { readFileSync } from "node:fs";

const read = (p) =>
  readFileSync(new URL(`../${p}`, import.meta.url), "utf8");
const main = read(
  "android/app/src/main/java/com/musedeck/app/MainActivity.kt",
);
const room = read(
  "android/app/src/main/java/com/musedeck/app/Roomchat.kt",
);
const notif = read(
  "android/app/src/main/java/com/musedeck/app/EventNotifications.kt",
);
const downloads = read(
  "android/app/src/main/java/com/musedeck/app/DownloadFiles.kt",
);

let passed = 0;
const ok = (label) => console.log(`PASS ${++passed} ${label}`);

// ---- download: success AND failure name + location -----------
assert.match(downloads, /fun downloadOutcomeMessage\(/);
assert.match(downloads, /fun downloadDisplayLabel\(/);
assert.match(notif, /fun notifyDownloadFailed\(/);
assert.match(main, /notifyDownloadFailed\(/);
assert.match(main, /downloadOutcomeMessage\(/);
// Failure paths carry the suggested name through, not a bare
// "Download failed" with no file identity.
assert.match(main, /onDownloadFailed\(\s*e,\s*suggested/);
assert.match(main, /pending\.suggestedName/);
// Room attachment download offers a real save to the download
// folder (not only an internal cache), named in the button.
assert.match(main, /Simpan \$\{meta\.name\} ke/);
ok("download success/failure toast+notification carry name+location");

// ---- bulk attach (room) + WebView chooser multiple -----------
assert.match(main, /OpenMultipleDocuments\(\)/);
assert.match(main, /onMediaPicked\(uris: List<Uri>\)/);
assert.match(main, /pendingMediaList/);
// Per-file removal + honest partial-failure summary.
assert.match(main, /Hapus lampiran \$\{pending\.name\}/);
assert.match(main, /lampiran terkirim/);
// The page file chooser keeps the page's own multiple mode.
// SAF OPEN_DOCUMENT (one tap picks) instead of GET_CONTENT,
// which on Samsung opens My Files checkbox mode where a tap
// only ticks and Batal silently attaches nothing.
assert.match(main, /Intent\.ACTION_OPEN_DOCUMENT/);
assert.match(main, /EXTRA_ALLOW_MULTIPLE, multiple/);
assert.match(main, /fileChooserMimeSpec\(/);
// Capture + fallback still use the platform intent.
assert.match(main, /fileChooserParams\?\.createIntent\(\)/);
// Picker outcome is never silent: selected/cancelled/empty toast.
assert.match(main, /fileChooserOutcome\(/);
assert.match(main, /Pemilihan file dibatalkan/);
ok("bulk multi-file attach: picker, list, per-file remove, partial summary");

// ---- paste attachment -----------------------------------------
assert.match(main, /Tempel lampiran dari clipboard/);
assert.match(main, /setOnReceiveContentListener/);
assert.match(main, /primaryClip/);
// Honest when the clipboard holds only text / nothing.
assert.match(main, /Clipboard tidak berisi file/);
ok("paste attachment via clipboard button + rich-content, honest empty case");

// ---- ROOM import/export: labels + formats ---------------------
assert.match(main, /Ekspor chat ROOM ini \(\.json\)/);
assert.match(main, /Ekspor chat ROOM ini \(\.md\)/);
assert.match(main, /Impor chat ROOM dari file ekspor \(\.json\/\.md\)/);
assert.match(room, /fun buildRoomExportMarkdown\(/);
// Desktop-compatible envelope so a phone export imports on
// desktop and vice versa (src/roomchat.ts parseChatImport).
assert.match(room, /"kind", "roomchat-export"|put\("kind", "roomchat-export"\)/);
assert.match(room, /muse-deck roomchat chat-export v2/);
ok("ROOM export/import labels clear, json+md, desktop-compatible");

// ---- UI/UX sweep ----------------------------------------------
// Bottom-nav label must shrink-to-fit instead of clipping at
// large font scale / narrow screens, and announce selection.
assert.match(main, /setAutoSizeTextTypeUniformWithConfiguration/);
assert.match(main, /tab terpilih|selected tab/);
// Chat header nav buttons explain themselves when blocked or
// when there is no history, instead of silently doing nothing.
assert.match(main, /Tidak ada halaman sebelumnya/);
assert.match(main, /Halaman ditahan \(fail-closed\)/);
// Route chip / privacy status / IP are not capped at 2-3 lines.
assert.doesNotMatch(
  main.slice(main.indexOf("routeChip = label"), main.indexOf("routeChip = label") + 500),
  /maxLines = 2/,
);
// Account-row status wraps instead of ellipsizing the agent
// state away on narrow screens / large fonts.
const bind = main.slice(main.indexOf("private fun bindHolder"));
assert.doesNotMatch(bind.slice(0, 4000), /holder\.status\.isSingleLine = true/);
// Light-mode warning/danger text meets contrast (dark variants).
assert.match(main, /#b25000/);
assert.match(main, /#d70015/);
// Decision-inbox actions stack vertically (no off-screen row).
const inbox = main.slice(main.indexOf("Panel kartu pending"));
assert.match(inbox.slice(0, 6000), /orientation = LinearLayout\.VERTICAL/);
// Tour: skip is full-width on step 1 (no empty half), card cap
// leaves room for buttons in landscape.
assert.match(main, /skipButton.*layoutParams|tourSkipButton/);
// Hub empty state offers an escape (clear search/filter).
assert.match(main, /Hapus pencarian & saringan/);
// Files page does not claim Gallery/Downloads when a custom
// folder overrides every download.
assert.match(main, /Semua unduhan masuk folder custom/);
// Settings rows say what they actually open.
assert.match(main, /Bahasa tampilan \(Indonesia\/English\)/);
ok("UI/UX: nav, header feedback, wrap, contrast, inbox, tour, hub, files, settings");

console.log(`android-attachments-uiux PASS (${passed})`);
