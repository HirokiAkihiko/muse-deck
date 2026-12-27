// Token preservation across phone <-> PC backup conversion, and
// the no-auto-rotate guard that keeps a second device from
// killing the first device's room token.
// Run: node tests/timdrama-token-preservation.test.mjs
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import {
  androidRoomsToDesktop,
  desktopRoomsToAndroid,
  tokenFromInviteLink,
} from "../src/timdrama-backup-rooms.ts";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => readFileSync(join(root, rel), "utf8");
let passed = 0;
const ok = (label) => console.log(`PASS ${++passed} ${label}`);

const android = [{
  slug: "drama-abc", title: "Drama", myName: "Boz",
  myToken: "owner-token-1", myRole: "owner", mode: "both",
  closed: false, url: "", anon: "", draft: "", lastOpenedMs: 5,
  memberTokens: { Manager: "manager-token-1", Naskah: "naskah-token-1" },
}];
const desktop = androidRoomsToDesktop(
  android, "https://x.supabase.co", "sb_publishable_x");
assert.equal(desktop[0].token, "owner-token-1");
assert.equal(desktop[0].name, "Boz");
assert.equal(tokenFromInviteLink(desktop[0].links.Manager),
  "manager-token-1");
assert.equal(tokenFromInviteLink(desktop[0].links.Naskah),
  "naskah-token-1");
ok("Android -> PC import reuses owner/member tokens exactly");

const back = desktopRoomsToAndroid(desktop);
assert.equal(back[0].myToken, "owner-token-1");
assert.equal(back[0].myName, "Boz");
assert.equal(back[0].memberTokens.Manager, "manager-token-1");
assert.equal(back[0].memberTokens.Boz, "owner-token-1");
ok("PC -> Android export round-trips tokens, self token seeded");

// A stale self invite link must not resurrect an old owner token.
const stale = desktopRoomsToAndroid([{
  room: "drama-abc", token: "owner-token-2", name: "Boz",
  title: "Drama", mode: "both", role: "owner", closed: false,
  links: {
    Boz: "musedeck://room?room=drama-abc&name=Boz&token=owner-token-1",
  },
}]);
assert.equal(stale[0].memberTokens.Boz, "owner-token-2");
ok("stale self link cannot overwrite the active owner token");

const roomchat = read("src/roomchat.ts");
const ensure = roomchat.slice(
  roomchat.indexOf("async function ensureBridgeMember"),
  roomchat.indexOf("const bridgeNames"));
assert.ok(!ensure.includes("roomchat_rotate_token"),
  "ensureBridgeMember must never auto-rotate an existing member");
assert.ok(ensure.includes("roomMemberExistsNoRotate"));
ok("seating an account never auto-rotates an existing member");

assert.ok(roomchat.includes("reservedMemberName"));
assert.ok(roomchat.includes("roomProtectedMember"));
const main = read("src/main.ts");
assert.ok(main.includes("androidRoomsToDesktop"));
assert.ok(main.includes("desktopRoomsToAndroid"));
ok("reserved owner/role names guarded; main uses pure conversion");

const androidMain = read(
  "android/app/src/main/java/com/musedeck/app/MainActivity.kt");
assert.ok(androidMain.includes("renderRecoveryCard"));
assert.ok(androidMain.includes("tokenMismatch"));
const index = read("index.html");
assert.ok(index.includes("room-recovery-paste"));
assert.ok(index.includes("room-recovery-backup"));
assert.ok(index.includes("room-recovery-diagnostics"));
ok("token-mismatch recovery card on Android and PC");
