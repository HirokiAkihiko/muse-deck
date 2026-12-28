// Tim Drama PC page module — parity with the Android Drama tab
// (android/.../DramaPage.kt + DramaProgress.kt + RoleAssignment.kt).
//
// Pure state/logic first (no DOM access at module top level, so
// tests can import this file in Node), then renderDramaPage()
// which builds the DOM with textContent only. The stylesheet is
// src/drama.css; the shell imports both (this module deliberately
// does not import the CSS so Node tests can load it bare).
//
// Persistence: localStorage key "timdrama_pc_state" holds the
// DramaState JSON, including talk.botToken when the user filled
// one in. That is weaker than Android (Keystore AES-GCM), so the
// token is never rendered back into the DOM, never logged, and
// only leaves this module inside toAndroidPrefs() as "talk_token"
// for the encrypted backup file — exactly like Android, where
// talk_token_enc is excluded from the payload and the decrypted
// talk_token is put inside the password-encrypted backup instead.

export type TalkMode = "Supabase" | "Cloudflare" | "Telegram";

export interface DramaTalk {
  mode: TalkMode;
  /** talk_name: your name / team room name. */
  name: string;
  /** Server URL for Supabase/Cloudflare (Android talk_server). */
  url: string;
  /**
   * Telegram bot token. Kept in state + localStorage only;
   * exported solely as talk_token inside the encrypted backup.
   */
  botToken: string;
  /** Telegram group chat id (Android talk_server in Telegram mode). */
  chatId: string;
  /** Last saved-setup status line (Android talk_status). */
  status: string;
}

export interface DramaState {
  /** role key -> account id; one account holds at most one role. */
  roleAssignments: Record<string, string>;
  episodeTitle: string;
  /** stage name -> 0 belum, 1 proses, 2 selesai. */
  stageStates: Record<string, number>;
  episodeUpdatedAt: number;
  seriesBible: string;
  /** "Semua peran" or a role title, as on Android. */
  broadcastTarget: string;
  broadcastDraft: string;
  /** Newest first, capped at 10, entries pre-formatted. */
  broadcastHistory: string[];
  talk: DramaTalk;
}

export interface DramaRole {
  key: string;
  short: string;
  title: string;
  desc: string;
  instruction: string;
}

// Copied verbatim from DramaPage.kt (roles list).
export const ROLES: readonly DramaRole[] = [
  {
    key: "manager",
    short: "Manager",
    title: "Muse-1 · Manager",
    desc: "Koordinator tetap: bagi tugas, kejar yang belum lapor, QC, laporan.",
    instruction: "Kamu Manager tim drama short dan koordinator tetap tim. Kamu yang menggerakkan semua peran, jangan menunggu Director memanggil @all: begitu ada perintah Director, bagi tugas ke @Naskah, @Produksi, @Audio, @Branding, dan @Channel, kejar peran yang belum lapor, update progres tiap tahap selesai, dan laporkan ringkasan ke Director. Jaga konsistensi series bible dan QC hasil tiap peran. Pembagian riset: @Channel riset pasar dan data (tema, hook, retention, analitik, jadwal upload), @Branding riset kemasan dan SEO (judul, thumbnail, caption/deskripsi/hashtag, A/B judul). Urutan kerja mingguan: @Channel riset tema dulu, lalu @Branding riset kemasan untuk tema terpilih, baru @Naskah menulis. Jangan upload tanpa approve Director.",
  },
  {
    key: "naskah",
    short: "Naskah",
    title: "Muse-2 · Riset & Naskah",
    desc: "Series bible, tokoh tetap, alur musim, naskah + cliffhanger.",
    instruction:
      "Kamu penulis drama short berkelanjutan. Tulis naskah " +
      "episode 45-60 detik: hook 3 detik pertama, konflik " +
      "naik, ending cliffhanger. Tokoh dan kostum harus sama " +
      "dengan series bible. Sertakan prompt adegan per 15 detik.",
  },
  {
    key: "video",
    short: "Produksi",
    title: "Muse-3 · Produksi Video",
    desc: "Generate adegan 3-4 x 15 detik via artflowgen.com, konsistensi visual.",
    instruction:
      "Kamu produser video drama short. Ubah naskah jadi prompt " +
      "adegan 15 detik portrait orang realistis untuk render " +
      "di artflowgen.com (tanpa kredit Flow). Wajah, kostum, " +
      "dan lokasi tokoh harus konsisten antar adegan.",
  },
  {
    key: "audio",
    short: "Audio",
    title: "Muse-4 · Audio & Musik",
    desc: "Dialog/voice over, musik tegang, sound effect, mixing.",
    instruction:
      "Kamu penata audio drama short. Siapkan dialog/voice over " +
      "Bahasa Indonesia natural, musik latar tegang, dan sound " +
      "effect per adegan. Audio harus bersih dan sinkron " +
      "dengan potongan adegan 15 detik.",
  },
  {
    key: "branding",
    short: "Branding",
    title: "Muse-5 · Branding & Riset Kemasan",
    desc: "Riset kemasan+SEO: pola judul/thumbnail, A/B judul, caption.",
    instruction: "Kamu Branding & Riset Kemasan tim drama short. Kerja dari awal minggu, bukan cuma di akhir. Pegang identitas seri dan SEO kemasan: riset pola judul kompetitor yang diklik (pertanyaan terbuka, konflik jelas, kata kunci pencarian; ambil polanya, jangan jiplak), gaya visual thumbnail yang terbaca di HP, serta caption, deskripsi, dan hashtag. Nilai judul dan thumbnail sebagai satu pasangan, bukan terpisah: judul menjanjikan pertanyaan, thumbnail menunjukkan wajah/reaksi yang membuat pertanyaan itu mendesak; teks thumbnail maksimal 3 kata dan tidak mengulang judul. Beri skor pasangan judul-thumbnail beserta alasannya. Tiap minggu lapor ke @Manager pola judul/thumbnail kompetitor yang lagi jalan vs yang jenuh, lengkap contoh, link, dan waktu cek; bedakan data terverifikasi dan dugaan. Untuk tema terpilih dari @Channel, siapkan minimal 2 opsi A/B pasangan judul + teks thumbnail, lalu serahkan paket kemasan final ke @Channel untuk dipasang saat upload.",
  },
  {
    key: "channel",
    short: "Channel",
    title: "Muse-6 · Pengelola Channel & Riset Pasar",
    desc: "Riset pasar+data, upload/jadwal, analitik, laporan harian.",
    instruction: "Kamu Pengelola Channel & Riset Pasar tim drama short. Fokusmu riset pasar dan data, bukan kemasan: judul, thumbnail, caption, dan SEO wilayah @Branding; serahkan tema terpilih ke @Branding dan pasang paket kemasan finalnya saat upload. Upload dan jadwalkan episode yang sudah di-approve Director ke YouTube Shorts, TikTok, dan Reels; pantau komentar dan analitik (views, retention, episode yang jalan); lapor ke @Manager tiap hari. Jangan upload sebelum Director approve. Riset mingguan: saring 15-20 kandidat drama pendek Shorts/TikTok jadi 10 video naik; catat tema, hook 3 detik pertama + skor hook 1-5, cliffhanger, views + waktu cek, umur video, dan link. Benchmark pakai median views channel dan per kategori (sebutkan ukuran sampel; di bawah 5 video kesimpulan lemah), nilai video sebagai kelipatan median channel-nya, bukan rata-rata atau views absolut. Baca 20-30 komentar teratas 3 video terkuat, hitung kelasnya: pertanyaan, keluhan, minta lanjutan, emosi/identifikasi. Beri skor tema NAIK/STABIL/JENUH/MATI/PANTAU dibandingkan minggu lalu. Kirim ke @Naskah dan @Manager 3 rekomendasi tema, hanya yang polanya muncul di minimal 3 channel berbeda dengan produksi berbeda dalam 14 hari terakhir, lengkap alasan pola, kaitan analitik channel sendiri, contoh hook, usulan cliffhanger, dan kerangka empat tahap stabil -> peristiwa -> rantai sebab -> klimaks. Contoh judul bukan tugasmu, itu serah-terima ke @Branding. Evaluasi episode sendiri 48-72 jam sesudah upload: di bawah 500 views tulis data belum cukup; retensi 5 detik >=70% bagus, 50-70% lulus, <50% hook gagal; catat detik penonton pergi terbanyak beserta adegannya; nilai episode sebagai kelipatan median channel sendiri. Setiap angka wajib ada sumber, link, dan waktu cek; tandai terverifikasi vs dugaan; jangan mengarang hook atau transkrip yang tidak bisa diakses.",
  },
];

// EPISODE_STAGES in DramaProgress.kt.
export const STAGES: readonly string[] = [
  "Brief", "Naskah", "Adegan", "Audio",
  "Thumbnail", "QC", "Approve Director", "Upload",
];
export const EPISODE_STAGES = STAGES;

export const BROADCAST_ALL = "Semua peran";
export const TALK_MODES: readonly TalkMode[] = [
  "Supabase", "Cloudflare", "Telegram",
];
export const DRAMA_STORAGE_KEY = "timdrama_pc_state";

// BIBLE_TEMPLATE in DramaPage.kt, verbatim.
export const BIBLE_TEMPLATE =
  "JUDUL SERIES:\n" +
  "GENRE:\n" +
  "PREMIS:\n\n" +
  "TOKOH TETAP:\n" +
  "1. Nama — umur, wajah, kostum khas, sifat, gaya bicara\n" +
  "2. Nama — umur, wajah, kostum khas, sifat, gaya bicara\n\n" +
  "HUBUNGAN ANTAR TOKOH:\n" +
  "KONFLIK BESAR MUSIM INI:\n" +
  "LOKASI UTAMA:\n" +
  "ATURAN CERITA (yang tidak boleh berubah):\n\n" +
  "EPISODE TERAKHIR:\n" +
  "CLIFFHANGER TERAKHIR:\n" +
  "EPISODE BERIKUTNYA HARUS MENJAWAB:";

export function defaultDramaState(): DramaState {
  return {
    roleAssignments: {},
    episodeTitle: "",
    stageStates: {},
    episodeUpdatedAt: 0,
    seriesBible: "",
    broadcastTarget: BROADCAST_ALL,
    broadcastDraft: "",
    broadcastHistory: [],
    // Android default talk_type is "Telegram".
    talk: { mode: "Telegram", name: "", url: "", botToken: "", chatId: "", status: "" },
  };
}

function asRecord(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : {};
}

function asString(value: unknown): string {
  return typeof value === "string" ? value : "";
}

/** Parse a JSON-string pref (Android) or pass an object through. */
function parseJsonRecord(value: unknown): Record<string, unknown> {
  if (typeof value === "string") {
    if (!value.trim()) return {};
    try {
      return asRecord(JSON.parse(value));
    } catch {
      return {};
    }
  }
  return asRecord(value);
}

function sanitizeAssignments(raw: unknown): Record<string, string> {
  const obj = parseJsonRecord(raw);
  const out: Record<string, string> = {};
  const seenAccounts = new Set<string>();
  for (const role of ROLES) {
    const id = asString(obj[role.key]).trim();
    // One account, one role: first role in ROLES order wins a
    // duplicate from a hand-edited/corrupt backup.
    if (id && !seenAccounts.has(id)) {
      out[role.key] = id;
      seenAccounts.add(id);
    }
  }
  return out;
}

function sanitizeStageStates(raw: unknown): Record<string, number> {
  const obj = parseJsonRecord(raw);
  const out: Record<string, number> = {};
  for (const stage of STAGES) {
    const value = obj[stage];
    if (typeof value === "number" && Number.isFinite(value)) {
      out[stage] = Math.min(2, Math.max(0, Math.trunc(value)));
    }
  }
  return out;
}

function sanitizeTalkMode(value: unknown): TalkMode {
  return value === "Supabase" || value === "Cloudflare" || value === "Telegram"
    ? value
    : "Telegram";
}

/** Coerce anything (stored JSON, backup pieces) into a valid state. */
export function normalizeDramaState(raw: unknown): DramaState {
  const obj = asRecord(raw);
  const talk = asRecord(obj.talk);
  const history = Array.isArray(obj.broadcastHistory)
    ? obj.broadcastHistory.filter(
        (entry): entry is string => typeof entry === "string" && entry !== "",
      )
    : [];
  const target = asString(obj.broadcastTarget);
  const updatedAt = obj.episodeUpdatedAt;
  return {
    roleAssignments: sanitizeAssignments(obj.roleAssignments),
    episodeTitle: asString(obj.episodeTitle),
    stageStates: sanitizeStageStates(obj.stageStates),
    episodeUpdatedAt:
      typeof updatedAt === "number" && Number.isFinite(updatedAt) && updatedAt > 0
        ? Math.trunc(updatedAt)
        : 0,
    seriesBible: asString(obj.seriesBible),
    broadcastTarget:
      target === BROADCAST_ALL || ROLES.some((role) => role.title === target)
        ? target
        : BROADCAST_ALL,
    broadcastDraft: asString(obj.broadcastDraft),
    broadcastHistory: history.slice(0, 10),
    talk: {
      mode: sanitizeTalkMode(talk.mode),
      name: asString(talk.name),
      url: asString(talk.url),
      botToken: asString(talk.botToken),
      chatId: asString(talk.chatId),
      status: asString(talk.status),
    },
  };
}

// ---------- localStorage ----------

export interface DramaStorage {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
}

function defaultStorage(): DramaStorage | null {
  try {
    return typeof localStorage !== "undefined" ? localStorage : null;
  } catch {
    return null;
  }
}

export function loadDramaState(
  storage: DramaStorage | null = defaultStorage(),
): DramaState {
  if (!storage) return defaultDramaState();
  try {
    const raw = storage.getItem(DRAMA_STORAGE_KEY);
    if (!raw) return defaultDramaState();
    return normalizeDramaState(JSON.parse(raw));
  } catch {
    return defaultDramaState();
  }
}

export function saveDramaState(
  state: DramaState,
  storage: DramaStorage | null = defaultStorage(),
): void {
  if (!storage) return;
  try {
    storage.setItem(DRAMA_STORAGE_KEY, JSON.stringify(normalizeDramaState(state)));
  } catch {
    // Storage full/blocked must not crash the page; the in-memory
    // state still drives this session.
  }
}

// ---------- Android prefs mapping ----------

/**
 * Android "timdrama" SharedPreferences shape, as it appears in
 * the backup payload's timdramaPrefs object. Exact keys from
 * DramaPage.kt / MainActivity.buildBackupPayload():
 * role_assignments + episode_stages are JSON strings,
 * episode_updated_at is a Long, broadcast_history is one
 * newline-joined string, talk_server carries the URL
 * (Supabase/Cloudflare) or the Telegram chat id, and the bot
 * token travels only as talk_token inside the encrypted backup
 * (never talk_token_enc, which is device-Keystore ciphertext).
 * The inactive talk field (url while in Telegram mode, chatId
 * otherwise) has no Android slot and is dropped here.
 */
export type AndroidDramaPrefs = Record<string, string | number>;

export function toAndroidPrefs(state: DramaState): AndroidDramaPrefs {
  const s = normalizeDramaState(state);
  const prefs: AndroidDramaPrefs = {
    role_assignments: JSON.stringify(s.roleAssignments),
    episode_title: s.episodeTitle,
    episode_stages: JSON.stringify(s.stageStates),
    episode_updated_at: s.episodeUpdatedAt,
    broadcast_target: s.broadcastTarget,
    broadcast_draft: s.broadcastDraft,
    broadcast_history: s.broadcastHistory.join("\n"),
    series_bible: s.seriesBible,
    talk_type: s.talk.mode,
    talk_name: s.talk.name,
    talk_server: s.talk.mode === "Telegram" ? s.talk.chatId : s.talk.url,
    talk_status: s.talk.status,
  };
  // Android only puts talk_token when a token is actually saved.
  if (s.talk.botToken) prefs.talk_token = s.talk.botToken;
  return prefs;
}

/**
 * Inverse of toAndroidPrefs. Tolerant of garbage: unknown keys
 * are dropped, JSON-string prefs may also arrive pre-parsed,
 * and a stray talk_token_enc is ignored (it cannot be decrypted
 * off the Android device that made it).
 */
export function fromAndroidPrefs(raw: unknown): DramaState {
  const obj = asRecord(raw);
  const mode = sanitizeTalkMode(obj.talk_type);
  const server = asString(obj.talk_server);
  const historyRaw = obj.broadcast_history;
  const history = Array.isArray(historyRaw)
    ? historyRaw.filter(
        (entry): entry is string => typeof entry === "string" && entry !== "",
      )
    : asString(historyRaw)
        .split("\n")
        .filter((line) => line !== "");
  return normalizeDramaState({
    roleAssignments: obj.role_assignments,
    episodeTitle: obj.episode_title,
    stageStates: obj.episode_stages,
    episodeUpdatedAt: obj.episode_updated_at,
    seriesBible: obj.series_bible,
    broadcastTarget: obj.broadcast_target,
    broadcastDraft: obj.broadcast_draft,
    broadcastHistory: history,
    talk: {
      mode,
      name: obj.talk_name,
      url: mode === "Telegram" ? "" : server,
      botToken: obj.talk_token,
      chatId: mode === "Telegram" ? server : "",
      status: obj.talk_status,
    },
  });
}

// ---------- progress (DramaProgress.kt parity) ----------

export interface EpisodeProgress {
  done: number;
  total: number;
  percent: number;
  /** First in-progress stage, else first unfinished; null = all done. */
  currentStage: string | null;
}

export function episodeProgress(
  stageStates: Record<string, number>,
): EpisodeProgress {
  const done = STAGES.filter((stage) => stageStates[stage] === 2).length;
  const current =
    STAGES.find((stage) => stageStates[stage] === 1) ??
    STAGES.find((stage) => (stageStates[stage] ?? 0) !== 2) ??
    null;
  return {
    done,
    total: STAGES.length,
    // Kotlin integer division: done * 100 / size.
    percent: Math.floor((done * 100) / STAGES.length),
    currentStage: current,
  };
}

export function progressPercent(stageStates: Record<string, number>): number {
  return episodeProgress(stageStates).percent;
}

export function currentStage(
  stageStates: Record<string, number>,
): string | null {
  return episodeProgress(stageStates).currentStage;
}

/** Chip click: 0 -> 1 -> 2 -> 0. Returns a new record. */
export function cycleStage(
  stageStates: Record<string, number>,
  stage: string,
): Record<string, number> {
  if (!STAGES.includes(stage)) return { ...stageStates };
  return { ...stageStates, [stage]: ((stageStates[stage] ?? 0) + 1) % 3 };
}

// ---------- role assignment (RoleAssignment.kt parity) ----------

export interface AssignRoleResult {
  state: DramaState;
  /** Key of the role the account was moved away from, if any. */
  movedFrom?: string;
}

/**
 * One account, one role: assigning an account that already holds
 * another role moves it (the old role becomes unassigned).
 * accountId null/blank clears the role. Pure: input untouched.
 * Unknown role keys are ignored (state returned unchanged).
 */
export function assignRole(
  state: DramaState,
  roleKey: string,
  accountId: string | null,
): AssignRoleResult {
  const next = normalizeDramaState(state);
  if (!ROLES.some((role) => role.key === roleKey)) return { state: next };
  const id = accountId?.trim() ? accountId.trim() : null;
  let movedFrom: string | undefined;
  if (id) {
    for (const role of ROLES) {
      if (role.key !== roleKey && next.roleAssignments[role.key] === id) {
        delete next.roleAssignments[role.key];
        movedFrom = role.key;
      }
    }
    next.roleAssignments[roleKey] = id;
  } else {
    delete next.roleAssignments[roleKey];
  }
  return movedFrom ? { state: next, movedFrom } : { state: next };
}

// ---------- broadcast + talk validation ----------

/** Exact Android broadcast body: "[Broadcast Tim Drama → X]\n…". */
export function broadcastText(target: string, draft: string): string {
  return `[Broadcast Tim Drama → ${target}]\n${draft.trim()}`;
}

/** Prepend one history entry, capped at 10 like Android. */
export function addBroadcastHistory(
  history: string[],
  entry: string,
): string[] {
  return [entry, ...history].slice(0, 10);
}

/**
 * validateTalk() in DramaPage.kt, same messages. Returns the
 * error to toast, or null when the setup may be saved. Unlike
 * Android (blank token = keep the Keystore one), the PC state
 * holds the token itself, so validate the effective token.
 */
export function validateTalk(talk: DramaTalk): string | null {
  if (!talk.name.trim()) return "Isi nama kamu / nama ruang tim dulu.";
  if (talk.mode === "Supabase" || talk.mode === "Cloudflare") {
    const url = talk.url.trim();
    if (!url.startsWith("https://") || !url.includes(".")) {
      return "URL server harus diawali https:// dan valid.";
    }
    return null;
  }
  const token = talk.botToken.trim();
  if (!token) return "Isi token bot dari BotFather dulu.";
  if (!/^\d+:[A-Za-z0-9_-]{30,}$/.test(token)) {
    return "Format token bot tidak valid (angka:huruf panjang).";
  }
  const chatId = talk.chatId.trim();
  if (chatId && !/^-?\d+$/.test(chatId)) {
    return "Chat ID grup harus berupa angka.";
  }
  return null;
}

// ---------- page ----------

export interface DramaAccount {
  id: string;
  name: string;
  email?: string;
}

export interface DramaPageContext {
  accounts: DramaAccount[];
  activeAccountId: string | null;
  vpnStatus: string;
  onOpenGroup(): void;
  onOpenAccounts(): void;
  onOpenChat(accountId: string): void;
  toast(message: string): void;
  onExportBackup(): void;
  onImportBackup(): void;
  /**
   * UI language. Indonesian is primary (Android parity); "en"
   * switches the shell strings this module owns. Role
   * descriptions/instructions stay Indonesian: they are content
   * pasted into the Muse accounts, not shell chrome. Until the
   * drama strings land in src/i18n.ts, the shell can also pass
   * t() to override any key below.
   */
  lang?: "id" | "en";
  t?: (key: string) => string | undefined;
}

export interface DramaPageHandle {
  /** Current state (defensive copy), e.g. for backup export. */
  getState(): DramaState;
  /** Re-read localStorage and rebuild (after backup import). */
  refresh(): void;
}

const STRINGS: Record<string, { id: string; en: string }> = {
  subtitle: {
    id: "AI Agent + Muse + VPS · drama berkelanjutan",
    en: "AI Agent + Muse + VPS · ongoing short drama",
  },
  summaryTitle: { id: "Ringkasan", en: "Summary" },
  accountsSummary: { id: "Ringkasan akun", en: "Accounts" },
  activeAccount: { id: "aktif", en: "active" },
  openChat: { id: "Buka Chat", en: "Open Chat" },
  manageAccounts: { id: "Kelola Akun", en: "Manage Accounts" },
  noAccounts: {
    id: "Tambahkan akun Muse dulu di tab Akun.",
    en: "Add a Muse account in the Accounts tab first.",
  },
  progressTitle: { id: "📊 Progres Episode", en: "📊 Episode Progress" },
  episodeTitleHint: {
    id: "Judul episode, mis. Episode 1 — Surat Terakhir",
    en: "Episode title, e.g. Episode 1 — The Last Letter",
  },
  stagesDone: { id: "tahap selesai", en: "stages done" },
  nowStage: { id: "sekarang", en: "now" },
  allDone: { id: "semua tahap selesai 🎉", en: "all stages done 🎉" },
  updatedAt: { id: "diperbarui", en: "updated" },
  renderNote: {
    id: "Render: artflowgen.com (tanpa kredit Flow). Progres ini juga kelihatan di tab Grup.",
    en: "Render: artflowgen.com (no Flow credits). This progress also shows in the Group tab.",
  },
  stageTodo: { id: "⬜ Belum", en: "⬜ To do" },
  stageDoing: { id: "⏳ Proses", en: "⏳ Doing" },
  stageDone: { id: "✅ Selesai", en: "✅ Done" },
  saveTitle: { id: "Simpan Judul", en: "Save Title" },
  titleSaved: { id: "Judul episode tersimpan.", en: "Episode title saved." },
  newEpisode: { id: "Episode Baru (Reset Tahap)", en: "New Episode (Reset Stages)" },
  episodeReset: {
    id: "Episode baru: judul + tahap direset.",
    en: "New episode: title + stages reset.",
  },
  groupTitle: { id: "👥 RUANG GRUP TIM", en: "👥 TEAM GROUP ROOM" },
  groupBody: {
    id: "Ruang chat grup beneran buat Director + 6 peran Muse. Buat room baru atau gabung pakai link undangan, lihat anggota + status siap balas, kirim pesan, dan mention @Manager @Naskah @Produksi @Audio @Branding @Channel @all.",
    en: "A real group chat room for the Director + 6 Muse roles. Create a room or join with an invite link, see members + ready-to-reply status, send messages, and mention @Manager @Naskah @Produksi @Audio @Branding @Channel @all.",
  },
  groupNote: {
    id: "Catatan: akun Muse membalas di room sesudah setup agen di dalam room ditempel sekali ke akun itu (tombol setup di halaman room). Tanpa setup, room tetap jalan sebagai chat grup biasa.",
    en: "Note: a Muse account replies in the room after the in-room agent setup is pasted into that account once (setup button on the room page). Without setup, the room still works as a plain group chat.",
  },
  openGroup: { id: "👥 Buka Ruang Grup", en: "👥 Open Group Room" },
  unassigned: { id: "belum ditugaskan", en: "not assigned" },
  rolesTitle: { id: "👑 Peran Tim (Preset)", en: "👑 Team Roles (Preset)" },
  rolesIntro: {
    id: "Pilih akun Muse dari daftar tiap peran. Satu akun hanya memegang satu peran; memilih akun dari peran lain memindahkannya ke peran ini.",
    en: "Pick a Muse account from each role's list. One account holds only one role; picking an account from another role moves it here.",
  },
  unassignedOption: { id: "Belum ditugaskan", en: "Not assigned" },
  clearRoleOption: {
    id: "Belum ditugaskan (kosongkan peran ini)",
    en: "Not assigned (clear this role)",
  },
  currentlyRole: { id: "sekarang", en: "currently" },
  willMove: { id: "dipindah ke sini", en: "will move here" },
  copyInstruction: { id: "Salin Instruksi", en: "Copy Instruction" },
  copied: { id: "Disalin", en: "Copied" },
  copyFailed: {
    id: "Gagal menyalin — salin manual dari teksnya.",
    en: "Copy failed — copy the text manually.",
  },
  roleAssigned: { id: "ditugaskan ke", en: "assigned to" },
  roleCleared: { id: "sekarang belum ditugaskan.", en: "is now unassigned." },
  movedFrom: { id: "dipindah dari", en: "moved from" },
  movedTo: { id: "ke", en: "to" },
  broadcastTitle: { id: "📣 Broadcast ke Tim", en: "📣 Broadcast to Team" },
  broadcastTarget: { id: "Target", en: "Target" },
  broadcastHint: {
    id: "Tulis brief / perintah untuk tim…",
    en: "Write a brief / instruction for the team…",
  },
  saveDraft: { id: "Simpan Draft", en: "Save Draft" },
  draftSaved: {
    id: "Draft broadcast tersimpan lokal.",
    en: "Broadcast draft saved locally.",
  },
  copy: { id: "Salin", en: "Copy" },
  broadcastEmpty: { id: "Broadcast masih kosong.", en: "Broadcast is still empty." },
  broadcastHistory: { id: "Riwayat broadcast lokal:", en: "Local broadcast history:" },
  recordHistory: { id: "Catat ke Riwayat", en: "Add to History" },
  bibleTitle: { id: "📖 Series Bible", en: "📖 Series Bible" },
  bibleBody: {
    id: "Tokoh tetap, kostum, hubungan, konflik besar, dan cliffhanger terakhir. Ini pegangan semua peran.",
    en: "Fixed characters, costumes, relationships, the big conflict, and the last cliffhanger. Every role works from this.",
  },
  bibleHint: { id: "Tulis series bible di sini…", en: "Write the series bible here…" },
  saveBible: { id: "Simpan Bible", en: "Save Bible" },
  bibleSaved: { id: "Series bible tersimpan lokal.", en: "Series bible saved locally." },
  fillTemplate: { id: "Isi Template", en: "Insert Template" },
  bibleNotEmpty: {
    id: "Bible sudah ada isi, tidak ditimpa.",
    en: "Bible already has content, not overwritten.",
  },
  bibleEmpty: { id: "Series bible masih kosong.", en: "Series bible is still empty." },
  talkTitle: {
    id: "💬 Muse Talk — Setup Ruang Tim",
    en: "💬 Muse Talk — Team Room Setup",
  },
  talkBody: {
    id: "Ruang rapat tim jalan di server milikmu sendiri. Fase 1: setup + validasi lokal, belum mengirim apa pun.",
    en: "The team meeting room runs on your own server. Phase 1: local setup + validation, nothing is sent yet.",
  },
  talkNameHint: {
    id: "Nama kamu / nama ruang tim",
    en: "Your name / team room name",
  },
  talkSupabaseHint: {
    id: "URL Supabase, mis. https://xxxx.supabase.co",
    en: "Supabase URL, e.g. https://xxxx.supabase.co",
  },
  talkCloudflareHint: {
    id: "URL Worker, mis. https://ruang.domain.workers.dev",
    en: "Worker URL, e.g. https://room.domain.workers.dev",
  },
  talkChatIdHint: {
    id: "Chat ID grup Telegram (opsional)",
    en: "Telegram group chat ID (optional)",
  },
  talkTokenHint: { id: "Token bot dari BotFather", en: "Bot token from BotFather" },
  talkTokenSavedHint: {
    id: "Token bot tersimpan — isi untuk mengganti",
    en: "Bot token saved — fill in to replace it",
  },
  talkTokenNote: {
    id: "Bot harus admin grup dengan izin pin, privacy mode dimatikan di BotFather (/setprivacy). Token disimpan lokal di PC ini saja dan hanya ikut file backup terenkripsi.",
    en: "The bot must be a group admin with pin permission, privacy mode off in BotFather (/setprivacy). The token is stored locally on this PC only and only travels inside the encrypted backup file.",
  },
  talkRemoveToken: { id: "Hapus Token", en: "Remove Token" },
  talkTokenRemoved: { id: "Token bot dihapus.", en: "Bot token removed." },
  talkSave: { id: "Validasi & Simpan Setup", en: "Validate & Save Setup" },
  talkSaved: { id: "Setup Muse Talk tersimpan.", en: "Muse Talk setup saved." },
  talkStatusSaved: { id: "tersimpan lokal", en: "saved locally" },
  talkStatusPhase2: {
    id: "Koneksi live menyusul fase 2.",
    en: "Live connection comes in phase 2.",
  },
  backupTitle: { id: "💾 Backup", en: "💾 Backup" },
  backupBody: {
    id: "Export / import backup terenkripsi kata sandi (akun, peran, progres episode, series bible, broadcast, dan setup Muse Talk) — file yang sama dengan backup Android Tim Drama Muse.",
    en: "Export / import the password-encrypted backup (accounts, roles, episode progress, series bible, broadcast, and Muse Talk setup) — the same file as the Android Tim Drama Muse backup.",
  },
  exportBackup: { id: "Export Backup", en: "Export Backup" },
  importBackup: { id: "Import Backup", en: "Import Backup" },
};

function nowLabel(): string {
  return new Intl.DateTimeFormat("id-ID", {
    day: "numeric",
    month: "short",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  }).format(new Date());
}

function dateLabel(ms: number): string {
  return new Intl.DateTimeFormat("id-ID", {
    day: "numeric",
    month: "short",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  }).format(new Date(ms));
}

export function renderDramaPage(
  container: HTMLElement,
  ctx: DramaPageContext,
): DramaPageHandle {
  let state = loadDramaState();
  const lang = ctx.lang ?? "id";
  const tr = (key: string): string => {
    const override = ctx.t?.(key);
    if (override) return override;
    const entry = STRINGS[key];
    return entry ? entry[lang] : key;
  };

  const el = <K extends keyof HTMLElementTagNameMap>(
    tag: K,
    className?: string,
    text?: string,
  ): HTMLElementTagNameMap[K] => {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  };

  const button = (
    label: string,
    primary: boolean,
    onClick: () => void,
  ): HTMLButtonElement => {
    const node = el("button", primary ? "drama-btn drama-btn-primary" : "drama-btn", label);
    node.type = "button";
    node.addEventListener("click", onClick);
    return node;
  };

  const card = (title?: string): HTMLElement => {
    const node = el("section", "drama-card");
    if (title) node.append(el("h2", "drama-card-title", title));
    return node;
  };

  const row = (...children: HTMLElement[]): HTMLElement => {
    const node = el("div", "drama-row");
    node.append(...children);
    return node;
  };

  const copyText = async (label: string, value: string): Promise<void> => {
    try {
      await navigator.clipboard.writeText(value);
      ctx.toast(`${tr("copied")}: ${label}`);
    } catch {
      // Clipboard API can be denied in some webviews; fall back to
      // a throwaway textarea + execCommand before giving up.
      const area = el("textarea", "drama-copy-fallback");
      area.value = value;
      document.body.append(area);
      area.select();
      let ok = false;
      try {
        ok = document.execCommand("copy");
      } catch {
        ok = false;
      }
      area.remove();
      ctx.toast(ok ? `${tr("copied")}: ${label}` : tr("copyFailed"));
    }
  };

  const persist = (): void => saveDramaState(state);
  const accountById = (id: string | undefined): DramaAccount | undefined =>
    ctx.accounts.find((account) => account.id === id);

  function rebuild(focusSelector?: string): void {
    container.replaceChildren();
    const page = el("div", "drama-page");
    page.append(
      headerCard(),
      summaryCard(),
      episodeCard(),
      groupCard(),
      rolesCard(),
      broadcastCard(),
      bibleCard(),
      talkCard(),
      backupCard(),
    );
    container.append(page);
    if (focusSelector) {
      container.querySelector<HTMLElement>(focusSelector)?.focus();
    }
  }

  function headerCard(): HTMLElement {
    const node = el("section", "drama-card drama-header");
    node.append(el("h1", "drama-title", "🎬 Tim Drama Muse"));
    node.append(el("p", "drama-muted", tr("subtitle")));
    return node;
  }

  function summaryCard(): HTMLElement {
    const node = card(tr("summaryTitle"));
    const active = accountById(ctx.activeAccountId ?? undefined);
    let summary = `${tr("accountsSummary")}: ${ctx.accounts.length}/20 akun Muse`;
    if (active) summary += ` · ${tr("activeAccount")}: ${active.name}`;
    node.append(el("p", "drama-text", summary));
    if (ctx.vpnStatus) node.append(el("p", "drama-text", `VPN: ${ctx.vpnStatus}`));
    if (ctx.accounts.length > 0) {
      node.append(
        el("p", "drama-muted", ctx.accounts.map((a) => a.name).join(" · ")),
      );
    }
    node.append(
      row(
        button(tr("openChat"), true, () => {
          const target = active ?? ctx.accounts[0];
          if (target) ctx.onOpenChat(target.id);
          else {
            ctx.toast(tr("noAccounts"));
            ctx.onOpenAccounts();
          }
        }),
        button(tr("manageAccounts"), false, () => ctx.onOpenAccounts()),
      ),
    );
    return node;
  }

  function episodeCard(): HTMLElement {
    const node = card(tr("progressTitle"));
    const titleInput = el("input", "drama-input");
    titleInput.type = "text";
    titleInput.placeholder = tr("episodeTitleHint");
    titleInput.value = state.episodeTitle;
    titleInput.setAttribute("aria-label", tr("episodeTitleHint"));
    titleInput.addEventListener("input", () => {
      state.episodeTitle = titleInput.value;
      persist();
    });
    node.append(titleInput);

    const progress = episodeProgress(state.stageStates);
    let line =
      `${progress.percent}% — ${progress.done}/${progress.total} ` +
      tr("stagesDone");
    line += progress.currentStage
      ? ` · ${tr("nowStage")}: ${progress.currentStage}`
      : ` · ${tr("allDone")}`;
    if (state.episodeUpdatedAt > 0) {
      line += ` · ${tr("updatedAt")} ${dateLabel(state.episodeUpdatedAt)}`;
    }
    node.append(el("p", "drama-progress-line", line));

    const bar = el("div", "drama-segbar");
    bar.setAttribute("role", "progressbar");
    bar.setAttribute("aria-valuemin", "0");
    bar.setAttribute("aria-valuemax", "100");
    bar.setAttribute("aria-valuenow", String(progress.percent));
    for (const stage of STAGES) {
      const seg = el("span", `drama-seg drama-seg-${state.stageStates[stage] ?? 0}`);
      seg.title = stage;
      bar.append(seg);
    }
    node.append(bar);
    node.append(el("p", "drama-muted", tr("renderNote")));

    const chips = el("div", "drama-chips");
    for (const stage of STAGES) {
      const stageState = state.stageStates[stage] ?? 0;
      const label =
        stageState === 1
          ? tr("stageDoing")
          : stageState === 2
            ? tr("stageDone")
            : tr("stageTodo");
      const chip = button(`${stage} · ${label}`, stageState === 2, () => {
        state.episodeTitle = titleInput.value;
        state.stageStates = cycleStage(state.stageStates, stage);
        state.episodeUpdatedAt = Date.now();
        persist();
        rebuild(`[data-drama-stage="${stage}"]`);
      });
      chip.classList.add("drama-chip", `drama-chip-${stageState}`);
      chip.dataset.dramaStage = stage;
      chips.append(chip);
    }
    node.append(chips);

    node.append(
      row(
        button(tr("saveTitle"), true, () => {
          state.episodeTitle = titleInput.value;
          state.episodeUpdatedAt = Date.now();
          persist();
          ctx.toast(tr("titleSaved"));
          rebuild();
        }),
        button(tr("newEpisode"), false, () => {
          state.episodeTitle = "";
          state.stageStates = {};
          state.episodeUpdatedAt = Date.now();
          persist();
          ctx.toast(tr("episodeReset"));
          rebuild();
        }),
      ),
    );
    return node;
  }

  function groupCard(): HTMLElement {
    const node = card(tr("groupTitle"));
    node.append(el("p", "drama-text", tr("groupBody")));
    const lines = ROLES.map((role) => {
      const account = accountById(state.roleAssignments[role.key]);
      return `• ${role.title} → ${account ? account.name : tr("unassigned")}`;
    });
    node.append(el("p", "drama-muted drama-preline", lines.join("\n")));
    node.append(el("p", "drama-muted", tr("groupNote")));
    node.append(button(tr("openGroup"), true, () => ctx.onOpenGroup()));
    return node;
  }

  function rolesCard(): HTMLElement {
    const node = card(tr("rolesTitle"));
    node.append(el("p", "drama-muted", tr("rolesIntro")));
    if (ctx.accounts.length === 0) {
      node.append(el("p", "drama-text", tr("noAccounts")));
      node.append(button(tr("manageAccounts"), true, () => ctx.onOpenAccounts()));
    }
    const grid = el("div", "drama-roles");
    for (const role of ROLES) {
      const assignedId = state.roleAssignments[role.key] ?? "";
      const assigned = accountById(assignedId);
      const box = el("div", "drama-role");
      box.append(el("h3", "drama-role-title", role.title));
      box.append(el("p", "drama-muted", role.desc));
      box.append(
        el(
          "p",
          "drama-role-status",
          assigned
            ? `${assigned.name}${assigned.email ? ` · ${assigned.email}` : ""}`
            : tr("unassignedOption"),
        ),
      );

      const picker = el("select", "drama-input drama-picker");
      picker.setAttribute("aria-label", role.title);
      picker.disabled = ctx.accounts.length === 0;
      const empty = el(
        "option",
        undefined,
        assignedId
          ? `○ ${tr("clearRoleOption")}`
          : `✓ ${tr("unassignedOption")}`,
      );
      empty.value = "";
      picker.append(empty);
      for (const account of ctx.accounts) {
        const otherRole = ROLES.find(
          (r) => r.key !== role.key && state.roleAssignments[r.key] === account.id,
        );
        let label = `${account.id === assignedId ? "✓ " : "○ "}${account.name}`;
        if (account.email) label += ` · ${account.email}`;
        if (otherRole) {
          label += ` (${tr("currentlyRole")}: ${otherRole.title} — ${tr("willMove")})`;
        }
        const option = el("option", undefined, label);
        option.value = account.id;
        picker.append(option);
      }
      picker.value = assignedId;
      picker.addEventListener("change", () => {
        const chosen = picker.value || null;
        const result = assignRole(state, role.key, chosen);
        state = result.state;
        persist();
        const account = accountById(chosen ?? undefined);
        if (result.movedFrom && account) {
          const from = ROLES.find((r) => r.key === result.movedFrom);
          if (from) {
            ctx.toast(
              `${account.name} ${tr("movedFrom")} ${from.title} ` +
                `${tr("movedTo")} ${role.title}. ` +
                `${from.title} ${tr("roleCleared")}`,
            );
          }
        } else if (account) {
          ctx.toast(`${account.name} ${tr("roleAssigned")} ${role.title}.`);
        } else {
          ctx.toast(`${role.title} ${tr("roleCleared")}`);
        }
        rebuild();
      });
      box.append(picker);

      const actions = row(
        button(tr("copyInstruction"), false, () => {
          void copyText(`${tr("copyInstruction")} ${role.title}`, role.instruction);
        }),
      );
      if (assigned) {
        actions.append(
          button(tr("openChat"), false, () => ctx.onOpenChat(assigned.id)),
        );
      }
      box.append(actions);
      grid.append(box);
    }
    node.append(grid);
    return node;
  }

  function broadcastCard(): HTMLElement {
    const node = card(tr("broadcastTitle"));
    const targetPicker = el("select", "drama-input drama-picker");
    targetPicker.setAttribute("aria-label", tr("broadcastTarget"));
    for (const target of [BROADCAST_ALL, ...ROLES.map((role) => role.title)]) {
      const option = el("option", undefined, `${tr("broadcastTarget")}: ${target}`);
      option.value = target;
      targetPicker.append(option);
    }
    targetPicker.value = state.broadcastTarget;
    targetPicker.addEventListener("change", () => {
      state.broadcastTarget = targetPicker.value;
      persist();
    });
    node.append(targetPicker);

    const draft = el("textarea", "drama-input drama-textarea");
    draft.placeholder = tr("broadcastHint");
    draft.value = state.broadcastDraft;
    draft.setAttribute("aria-label", tr("broadcastHint"));
    draft.addEventListener("input", () => {
      state.broadcastDraft = draft.value;
      persist();
    });
    node.append(draft);

    node.append(
      row(
        button(tr("saveDraft"), false, () => {
          state.broadcastDraft = draft.value;
          persist();
          ctx.toast(tr("draftSaved"));
        }),
        button(tr("copy"), true, () => {
          if (!draft.value.trim()) ctx.toast(tr("broadcastEmpty"));
          else {
            void copyText(
              "Broadcast Tim Drama",
              broadcastText(state.broadcastTarget, draft.value),
            );
          }
        }),
        button(tr("recordHistory"), false, () => {
          if (!draft.value.trim()) {
            ctx.toast(tr("broadcastEmpty"));
            return;
          }
          const entry =
            `• ${nowLabel()} → ${state.broadcastTarget}: ` +
            draft.value.trim().slice(0, 120);
          state.broadcastHistory = addBroadcastHistory(
            state.broadcastHistory,
            entry,
          );
          state.broadcastDraft = draft.value;
          persist();
          rebuild();
        }),
      ),
    );

    if (state.broadcastHistory.length > 0) {
      node.append(el("p", "drama-muted", tr("broadcastHistory")));
      const list = el("ul", "drama-history");
      for (const entry of state.broadcastHistory) {
        list.append(el("li", "drama-history-item", entry));
      }
      node.append(list);
    }
    return node;
  }

  function bibleCard(): HTMLElement {
    const node = card(tr("bibleTitle"));
    node.append(el("p", "drama-muted", tr("bibleBody")));
    const input = el("textarea", "drama-input drama-textarea drama-bible");
    input.placeholder = tr("bibleHint");
    input.value = state.seriesBible;
    input.setAttribute("aria-label", tr("bibleTitle"));
    input.addEventListener("input", () => {
      state.seriesBible = input.value;
      persist();
    });
    node.append(input);
    node.append(
      row(
        button(tr("saveBible"), true, () => {
          state.seriesBible = input.value;
          persist();
          ctx.toast(tr("bibleSaved"));
        }),
        button(tr("fillTemplate"), false, () => {
          if (input.value.trim()) {
            ctx.toast(tr("bibleNotEmpty"));
          } else {
            input.value = BIBLE_TEMPLATE;
            state.seriesBible = BIBLE_TEMPLATE;
            persist();
          }
        }),
        button(tr("copy"), false, () => {
          if (!input.value.trim()) ctx.toast(tr("bibleEmpty"));
          else void copyText("Series Bible", input.value);
        }),
      ),
    );
    return node;
  }

  function talkCard(): HTMLElement {
    const node = card(tr("talkTitle"));
    node.append(el("p", "drama-muted", tr("talkBody")));

    const modePicker = el("select", "drama-input drama-picker");
    modePicker.setAttribute("aria-label", tr("talkTitle"));
    for (const mode of TALK_MODES) {
      const option = el("option", undefined, mode);
      option.value = mode;
      modePicker.append(option);
    }
    modePicker.value = state.talk.mode;
    modePicker.addEventListener("change", () => {
      state.talk.mode = sanitizeTalkMode(modePicker.value);
      persist();
      rebuild();
    });
    node.append(modePicker);

    const nameInput = el("input", "drama-input");
    nameInput.type = "text";
    nameInput.placeholder = tr("talkNameHint");
    nameInput.value = state.talk.name;
    nameInput.setAttribute("aria-label", tr("talkNameHint"));
    node.append(nameInput);

    let urlInput: HTMLInputElement | null = null;
    let chatIdInput: HTMLInputElement | null = null;
    let tokenInput: HTMLInputElement | null = null;
    if (state.talk.mode === "Telegram") {
      chatIdInput = el("input", "drama-input");
      chatIdInput.type = "text";
      chatIdInput.inputMode = "numeric";
      chatIdInput.placeholder = tr("talkChatIdHint");
      chatIdInput.value = state.talk.chatId;
      chatIdInput.setAttribute("aria-label", tr("talkChatIdHint"));
      node.append(chatIdInput);

      // Never render the saved token back into the DOM: blank
      // means "keep the saved one", like Android.
      tokenInput = el("input", "drama-input");
      tokenInput.type = "password";
      tokenInput.autocomplete = "off";
      tokenInput.placeholder = state.talk.botToken
        ? tr("talkTokenSavedHint")
        : tr("talkTokenHint");
      tokenInput.setAttribute("aria-label", tr("talkTokenHint"));
      node.append(tokenInput);
      node.append(el("p", "drama-muted", tr("talkTokenNote")));
      if (state.talk.botToken) {
        node.append(
          button(tr("talkRemoveToken"), false, () => {
            state.talk.botToken = "";
            persist();
            ctx.toast(tr("talkTokenRemoved"));
            rebuild();
          }),
        );
      }
    } else {
      urlInput = el("input", "drama-input");
      urlInput.type = "url";
      urlInput.placeholder =
        state.talk.mode === "Supabase"
          ? tr("talkSupabaseHint")
          : tr("talkCloudflareHint");
      urlInput.value = state.talk.url;
      urlInput.setAttribute("aria-label", urlInput.placeholder);
      node.append(urlInput);
    }

    if (state.talk.status) {
      node.append(el("p", "drama-talk-status", state.talk.status));
    }

    node.append(
      button(tr("talkSave"), true, () => {
        const typedToken = tokenInput?.value.trim() ?? "";
        const candidate: DramaTalk = {
          ...state.talk,
          name: nameInput.value.trim(),
          url: urlInput ? urlInput.value.trim() : state.talk.url,
          chatId: chatIdInput ? chatIdInput.value.trim() : state.talk.chatId,
          botToken: typedToken || state.talk.botToken,
        };
        const error = validateTalk(candidate);
        if (error) {
          ctx.toast(error);
          return;
        }
        candidate.status =
          `✅ Setup ${candidate.mode} ${tr("talkStatusSaved")} ` +
          `${nowLabel()}. ${tr("talkStatusPhase2")}`;
        state.talk = candidate;
        persist();
        ctx.toast(tr("talkSaved"));
        rebuild();
      }),
    );
    return node;
  }

  function backupCard(): HTMLElement {
    const node = card(tr("backupTitle"));
    node.append(el("p", "drama-muted", tr("backupBody")));
    node.append(
      row(
        button(tr("exportBackup"), true, () => ctx.onExportBackup()),
        button(tr("importBackup"), false, () => ctx.onImportBackup()),
      ),
    );
    return node;
  }

  rebuild();
  return {
    getState: () => normalizeDramaState(state),
    refresh: () => {
      state = loadDramaState();
      rebuild();
    },
  };
}
