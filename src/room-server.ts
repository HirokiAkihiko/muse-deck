// Which room server this device talks to — pure logic, shared by
// the room page (roomchat.ts) and backup import (main.ts).
//
// Sejak drama18 server room pindah ke mesin sendiri: PC bicara ke
// server lokal di mesin yang sama, HP lewat tunnel HTTPS ke server
// yang sama. Supabase lama tetap didukung, tapi tidak boleh lagi
// kepakai diam-diam: instalasi baru default lokal/tunnel, backup
// atau link undangan yang menunjuk *.supabase.co wajib ditanyakan
// dulu ke pengguna (pilihan yang disorot: lokal/tunnel).

/** Server lokal di mesin PC/VPS yang sama (roomchat lokal). */
export const PC_LOCAL_ROOM_URL = "http://127.0.0.1:8787";
/** Tunnel HTTPS ke server lokal yang sama, untuk HP/Android. */
export const TUNNEL_ROOM_URL =
  "https://room-ddec65d8.hirokiakihiko.web.id";
/** Anon key server lokal/tunnel (bukan rahasia, server yang jaga token). */
export const LOCAL_ROOM_ANON = "lokal";

export type RoomServerKind =
  | "lokal" | "tunnel" | "supabase" | "kustom" | "kosong";

function hostOf(url: string): string {
  try {
    return new URL(url.trim()).hostname.toLowerCase();
  } catch {
    return "";
  }
}

export function roomServerKind(url: string): RoomServerKind {
  const host = hostOf(url);
  if (!host) return "kosong";
  if (host === "127.0.0.1" || host === "localhost" || host === "::1") {
    return "lokal";
  }
  if (host === hostOf(TUNNEL_ROOM_URL)) return "tunnel";
  if (host === "supabase.co" || host.endsWith(".supabase.co")) {
    return "supabase";
  }
  return "kustom";
}

/**
 * True bila RPC room harus lewat backend Rust, bukan fetch()
 * WebView. Semua URL http:// — termasuk loopback 127.0.0.1 —
 * wajib lewat backend: server room lokal tidak mengirim header
 * CORS dan menjawab preflight OPTIONS dengan 501, jadi fetch
 * POST berheader apikey/Content-Type JSON dari WebView selalu
 * gagal "Failed to fetch" walau CSP mengizinkan loopback.
 * Tunnel HTTPS ke server lokal yang sama persis masalahnya:
 * server di balik tunnel tetap tanpa CORS, jadi Mode pemantau
 * di PC (yang menembak tunnel) poll-nya mati senyap di
 * preflight dan room tampil kosong walau riwayat ada di VPS
 * (bug 0.5.24, Android tidak kena). Supabase punya CORS,
 * tetap fetch biasa. Backend Rust memvalidasi ulang URL
 * (http hanya host privat, https bebas) dan hanya
 * mengizinkan fungsi roomchat_*.
 */
export function roomRpcUsesBackend(url: string): boolean {
  return /^http:\/\//i.test(url.trim()) ||
    roomServerKind(url) === "tunnel";
}

export function isSupabaseRoomUrl(url: string): boolean {
  return roomServerKind(url) === "supabase";
}

/** Default instalasi baru / belum ada URL tersimpan. */
export function defaultRoomServer(
  platform: "pc" | "android",
): { url: string; anon: string } {
  return platform === "pc"
    ? { url: PC_LOCAL_ROOM_URL, anon: LOCAL_ROOM_ANON }
    : { url: TUNNEL_ROOM_URL, anon: LOCAL_ROOM_ANON };
}

/**
 * Label server yang sedang dipakai, untuk ditampilkan jelas di UI
 * supaya tidak ada lagi salah alamat diam-diam.
 */
export function roomServerLabel(url: string): string {
  const host = hostOf(url);
  switch (roomServerKind(url)) {
    case "lokal": return `Server lokal (${host}:8787)`;
    case "tunnel": return `Tunnel ke server lokal (${host})`;
    case "supabase": return `Supabase lama (${host})`;
    case "kustom": return `Server kustom (${host})`;
    default: return "Server room belum diatur";
  }
}

/**
 * True bila salah satu URL di backup/link menunjuk Supabase lama,
 * sehingga pengguna wajib ditanya dulu sebelum URL itu dipakai.
 */
export function roomUrlsNeedServerChoice(urls: Iterable<string>): boolean {
  for (const url of urls) {
    if (isSupabaseRoomUrl(url)) return true;
  }
  return false;
}

/**
 * Putuskan url/anon hasil import backup atau join link undangan.
 * - URL tunnel/kustom: dipakai apa adanya, apa pun pilihannya.
 * - URL lokal di PC: dipakai apa adanya (server di mesin ini).
 *   URL lokal di Android: dialihkan ke tunnel — loopback di HP
 *   bukan VPS itu, backup ekspor dari VPS harus bisa dipakai
 *   di HP tanpa login ulang.
 * - URL Supabase + pilihan lokal: dialihkan ke default lokal/tunnel
 *   (token room tidak berubah, hanya alamat servernya).
 * - URL Supabase + pilihan tetap: dipakai apa adanya.
 * - URL kosong: default lokal/tunnel (instalasi baru).
 */
export function resolveImportedRoomServer(
  url: string,
  anon: string,
  useLocal: boolean,
  platform: "pc" | "android",
): { url: string; anon: string } {
  const kind = roomServerKind(url);
  if (kind === "kosong") return defaultRoomServer(platform);
  if (kind === "lokal" && platform === "android") {
    return defaultRoomServer(platform);
  }
  if (kind === "supabase" && useLocal) {
    return defaultRoomServer(platform);
  }
  return { url: url.trim(), anon: anon.trim() };
}

/**
 * Toggle Mode pemantau PC: menyalakan = perangkat ini memantau
 * dari luar mesin pekerja, jadi URL otomatis menembak tunnel
 * (anon lokal) tanpa setting manual. Mematikan = perangkat ini
 * pekerja lagi, URL kembali ke server lokal 127.0.0.1:8787.
 * Hanya pasangan lokal/tunnel yang berpindah otomatis (plus
 * Supabase lama/kosong yang memang harus pindah ke lokal):
 * server kustom yang sengaja diatur pengguna tidak pernah
 * ditimpa toggle ini. Di VPS pekerja toggle yang tidak sengaja
 * menyala pun aman: peran terblokir selama pemantau nyala, dan
 * mematikannya mengembalikan persis ke server lokal.
 */
export function monitorModeServer(
  on: boolean,
  url: string,
  anon: string,
): { url: string; anon: string; changed: boolean } {
  const kind = roomServerKind(url);
  if (on) {
    if (kind === "tunnel" || kind === "kustom") {
      return { url: url.trim(), anon: anon.trim(), changed: false };
    }
    return { url: TUNNEL_ROOM_URL, anon: LOCAL_ROOM_ANON, changed: true };
  }
  if (kind === "tunnel") {
    return { url: PC_LOCAL_ROOM_URL, anon: LOCAL_ROOM_ANON, changed: true };
  }
  return { url: url.trim(), anon: anon.trim(), changed: false };
}

/**
 * Alamat server yang boleh dibawa link undangan/setup agen.
 * Undangan ditempel ke akun Muse agen, dan poller-nya berjalan
 * di luar mesin ini — 127.0.0.1 di sana bukan VPS ini, jadi
 * undangan beralamat lokal tidak akan pernah dibalas. Server
 * lokal selalu diwakili tunnel HTTPS-nya (server yang sama,
 * token yang sama); server lain dipakai apa adanya.
 */
export function agentInviteServer(
  url: string,
  anon: string,
): { url: string; anon: string } {
  if (roomServerKind(url) === "lokal") {
    return { url: TUNNEL_ROOM_URL, anon: LOCAL_ROOM_ANON };
  }
  return { url: url.trim(), anon: anon.trim() };
}

/**
 * Arahkan ulang link undangan ke server lain dengan token yang
 * sama persis. Target lokal dialihkan ke tunnel (lihat
 * agentInviteServer): undangan lama Supabase yang disegarkan di
 * VPS harus menunjuk alamat yang bisa dijangkau agen, bukan
 * 127.0.0.1. Link yang tidak terbaca dikembalikan apa adanya.
 */
export function retargetInviteLink(
  link: string,
  url: string,
  anon: string,
): string {
  try {
    const u = new URL(link.trim());
    if (!u.searchParams.get("room") || !u.searchParams.get("token")) {
      return link;
    }
    const target = agentInviteServer(url, anon);
    u.searchParams.set("url", target.url);
    u.searchParams.set("anon", target.anon);
    return u.toString();
  } catch {
    return link;
  }
}

/** URL server yang dibawa sebuah link undangan ("" bila tidak ada). */
export function inviteLinkServerUrl(link: string): string {
  try {
    return new URL(link.trim()).searchParams.get("url") || "";
  } catch {
    return "";
  }
}

/**
 * Anon key server lokal/tunnel memang pendek ("lokal") — aturan
 * minimal 20 karakter hanya untuk anon key Supabase/kustom.
 */
export function isAcceptableRoomAnon(url: string, anon: string): boolean {
  const key = anon.trim();
  if (!key) return false;
  const kind = roomServerKind(url);
  if ((kind === "lokal" || kind === "tunnel") &&
      key === LOCAL_ROOM_ANON) {
    return true;
  }
  return key.length >= 20;
}
