// Tim Drama (Android) backup compatibility contract test. Static
// checks that the desktop Rust envelope/payload mapping stays in
// sync with Android Backup.kt + MainActivity backup payload, the
// commands are registered, and secrets never ride back to the
// frontend. Crypto round-trips are covered by cargo tests in
// src-tauri/src/backup.rs.
// Run: node tests/drama-backup-pc.test.mjs
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
const lib = read("src-tauri/src/lib.rs");
const backup = read("src-tauri/src/backup.rs");
const cargo = read("src-tauri/Cargo.toml");
const androidBackup = read(
  "android/app/src/main/java/com/musedeck/app/Backup.kt",
);
const androidMain = read(
  "android/app/src/main/java/com/musedeck/app/MainActivity.kt",
);

let passed = 0;
const ok = (label) => console.log(`PASS ${++passed} ${label}`);

// Envelope constants match Android BackupCrypto exactly.
assert.ok(androidBackup.includes('FORMAT = "timdrama-muse-backup"'));
assert.ok(backup.includes('TIMDRAMA_FORMAT: &str = "timdrama-muse-backup"'));
assert.ok(androidBackup.includes("ITERATIONS = 210_000"));
assert.ok(backup.includes("TIMDRAMA_ITERATIONS: u32 = 210_000"));
assert.ok(androidBackup.includes('"PBKDF2WithHmacSHA256"'));
assert.ok(backup.includes('"kdf": "PBKDF2WithHmacSHA256"'));
assert.match(backup, /pbkdf2_hmac::<sha2::Sha256>/);
assert.match(cargo, /^pbkdf2 = "0\.12"$/m);
ok("envelope format/kdf/iterations match Android");

// Payload keys Android writes are the keys desktop reads/writes.
for (const key of [
  "musedeckPrefs", "timdramaPrefs", "roomchat", "vpnProfiles",
  "selectedProfileId", "accountCookies", "exportedAtMs",
  "versionName", "roomsJson", "aiActivated", "talk_token",
]) {
  assert.ok(androidMain.includes(`"${key}"`), `Android payload missing ${key}`);
  assert.ok(backup.includes(`"${key}"`), `desktop backup missing ${key}`);
}
ok("payload keys in sync with Android buildBackupPayload");

// Commands exist and are registered; Argon2 backup untouched.
for (const cmd of ["import_timdrama_backup", "export_timdrama_backup"]) {
  assert.ok(lib.includes(`async fn ${cmd}`), `missing command ${cmd}`);
  assert.ok(lib.includes(`            ${cmd},`), `${cmd} not registered`);
}
assert.ok(lib.includes("async fn export_backup"));
assert.ok(lib.includes("async fn import_backup"));
assert.ok(backup.includes('BACKUP_MAGIC: &str = "muse-deck-backup"'));
assert.ok(backup.includes('"argon2id"'));
ok("timdrama commands registered, Argon2 backup intact");

// Import summary shape for the frontend, secrets excluded: the
// returned JSON carries names/status + drama/roomchat only.
for (const key of [
  "cookiesApplied", "cookiesStored", "cookiesFailed",
  "cookieAccounts", "drama", "roomchat", "rooms",
]) {
  assert.ok(lib.includes(`"${key}"`), `import summary missing ${key}`);
}
assert.ok(!lib.includes('"cookies": import.cookies'));
assert.ok(!lib.includes('"profileConfs"'));
ok("import summary shape, no conf/cookie values to frontend");

// Safety rules: auto-approve forced off, muse.ai-only cookies via
// the shared parser, wgconf whitelist, device blob never crosses.
assert.match(backup, /\.sanitized\(true\)/);
assert.ok(backup.includes("crate::cookie::parse_cookie_paste"));
assert.ok(backup.includes("crate::cookie::validate_stored"));
assert.ok(backup.includes("crate::wgconf::parse_wireguard_conf"));
assert.ok(backup.includes('key == "talk_token_enc"'));
assert.ok(lib.includes("cookie::vault_key(account_id)"));
ok("auto-approve off, cookie/wgconf guards, talk_token_enc dropped");

// Export filename matches the Android stamp shape.
assert.ok(androidMain.includes('"timdrama-backup-$stamp.json"'));
assert.ok(backup.includes('"timdrama-backup-{y:04}{m:02}{d:02}'));
ok("export filename shape matches Android");

console.log(`\n${passed} checks passed`);
