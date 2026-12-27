// Regression: PC backup import seeded localStorage but the Room
// page kept its empty in-memory store and persist() clobbered
// the import ("Supabase belum diisi" after a successful import).
import assert from "node:assert";
import { readFileSync } from "node:fs";
const room = readFileSync(new URL("../src/roomchat.ts", import.meta.url), "utf8");
const main = readFileSync(new URL("../src/main.ts", import.meta.url), "utf8");
assert.ok(room.includes("export function reloadRoomchatFromStorage"));
assert.ok(room.includes("reloadRoomchatImpl = () => {"));
assert.ok(room.includes("const fresh = loadStore();"));
assert.ok(room.includes("fillSupabaseFields();"));
const seedAt = main.indexOf("seedRoomchatFromBackup(res.roomchat");
const reloadAt = main.indexOf("reloadRoomchatFromStorage()", seedAt);
assert.ok(seedAt > 0 && reloadAt > seedAt, "reload after seed");
assert.ok(main.includes("terverifikasi"), "verification toast");
assert.ok(main.includes('invoke<Snapshot>("get_snapshot")'), "snapshot refresh");
console.log("timdrama-import-reload: ok");
