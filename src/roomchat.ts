// Room & broadcast — full page.
// Many rooms can be saved on this device; one is open at a time.
// Supabase config is saved explicitly (Save button + connection
// test) in localStorage; members only ever see an invite link.
// All room access goes through token-validating RPCs — never anon
// table reads, never the service_role/secret key. Member invite
// links the owner created here are kept locally so they can be
// copied again; the server only stores token hashes, so a link
// made on another device cannot be shown here (rotate instead).
// The agent stream is one chat box, polled incrementally by
// message id so new messages append without scroll jumps.
// Broadcast injects into On accounts one at a time.
import { invoke } from "@tauri-apps/api/core";
import { getUiLanguage, t } from "./i18n";
import {
  agentInviteServer, defaultRoomServer, inviteLinkServerUrl,
  isAcceptableRoomAnon, monitorModeServer,
  isSupabaseRoomUrl, resolveImportedRoomServer, retargetInviteLink,
  roomRpcUsesBackend, roomServerLabel,
} from "./room-server";

export interface RoomEntry {
  room: string; token: string; name: string; title: string;
  mode: string; role: string; closed: boolean;
  links: Record<string, string>;
}
export interface RoomStore {
  url: string; anon: string; rooms: RoomEntry[];
  active: string; lastName: string;
}
export interface MemberInfo {
  name: string; role: string; online: boolean; revoked: boolean;
  // Presence note: "listening" only while an agent's listen loop
  // is actually running. Joining once heartbeats online with an
  // empty note, so online alone must never read as "can reply".
  note: string; lastSeenAt: string | null;
}
interface RawMember {
  name: string; role?: string; online?: boolean; revoked?: boolean;
  note?: string | null; last_seen_at?: string | null;
}
interface RoomInfo {
  title?: string; mode?: string; closed?: boolean; role?: string;
  turn?: string | null; designated?: string | null; members?: RawMember[];
}

/** Normalize one member row from room_info or presence (both
 *  carry note/last_seen_at; older room_info rows may omit them). */
export function parseMember(m: RawMember): MemberInfo {
  return {
    name: m.name, role: m.role || "", online: !!m.online,
    revoked: !!m.revoked,
    note: typeof m.note === "string" ? m.note : "",
    lastSeenAt: typeof m.last_seen_at === "string" && m.last_seen_at
      ? m.last_seen_at : null,
  };
}

/** Fill note/lastSeenAt from presence rows when room_info came
 *  from a schema older than those fields (absent, not empty):
 *  presence has carried them all along, so the label stays
 *  honest before the owner re-Runs schema.sql. */
export function mergePresenceNotes(
  members: MemberInfo[], presence: RawMember[],
): MemberInfo[] {
  const byName = new Map(presence.map((p) => [p.name, parseMember(p)]));
  return members.map((m) => {
    const p = byName.get(m.name);
    return p ? { ...m, note: p.note, lastSeenAt: p.lastSeenAt } : m;
  });
}

export type MemberPresence = "ready" | "polling" | "listening" | "online" | "offline";

/** The honest four states: "ready" only while an agent blocks in
 *  foreground `wait` (its next message lands in its turn, so it
 *  will reply); "listening" is a detached background loop that may
 *  never wake the agent — live bug: both showed listening, nobody
 *  replied. A stale note on an offline member is just offline. */
export function memberPresence(
  m: Pick<MemberInfo, "online" | "note" | "revoked" | "lastSeenAt">,
  nowMs: number = Date.now(),
): MemberPresence {
  if (m.revoked) return "offline";
  // Scheduled pollers check every ~15 min; server online lasts
  // 90 s, so a polling note seen within 20 min is still polling.
  // A last_seen far in the future (clock skew / stale row) must
  // not read polling forever: allow 2 min of skew, no more.
  if (m.note.trim() === "polling" && m.lastSeenAt) {
    const age = nowMs - Date.parse(m.lastSeenAt);
    if (Number.isFinite(age) && age >= -2 * 60000 && age < 20 * 60000) {
      return "polling";
    }
  }
  if (!m.online) return "offline";
  const note = m.note.trim();
  return note === "ready" ? "ready" : note === "polling" ? "polling" : note === "listening" ? "listening" : "online";
}

export function memberPresenceMark(p: MemberPresence): string {
  return p === "ready" ? "●" : p === "polling" ? "◔" : p === "listening" ? "◑" : p === "online" ? "◐" : "○";
}

/** Relative "last seen" bucket for an offline member, or null
 *  when there is no usable timestamp. */
export function lastSeenAgo(
  lastSeenAt: string | null, nowMs: number = Date.now(),
): { unit: "justNow" | "minutes" | "hours" | "days"; n: number } | null {
  if (!lastSeenAt) return null;
  const then = Date.parse(lastSeenAt);
  if (!Number.isFinite(then)) return null;
  const mins = Math.floor((nowMs - then) / 60000);
  if (mins < 1) return { unit: "justNow", n: 0 };
  if (mins < 60) return { unit: "minutes", n: mins };
  const hours = Math.floor(mins / 60);
  if (hours < 24) return { unit: "hours", n: hours };
  return { unit: "days", n: Math.floor(hours / 24) };
}

/** Localized honest label: "listening", "online — not listening
 *  yet", or "offline · last seen …" when a timestamp exists. */
export function memberPresenceLabel(m: MemberInfo): string {
  const p = memberPresence(m);
  if (p === "ready") return t("roomReady");
  if (p === "polling") {
    // Age matters: checked 1 min ago vs 19 min ago is the whole
    // difference between "alive" and "about to look dead".
    const ago = lastSeenAgo(m.lastSeenAt);
    if (!ago || ago.unit === "justNow") {
      return `${t("roomPolling")} · ${t("roomLastCheckJustNow")}`;
    }
    if (ago.unit === "minutes") {
      return `${t("roomPolling")} · ${t("roomLastCheckMinutes", { n: ago.n })}`;
    }
    return t("roomPolling");
  }
  if (p === "listening") return t("roomListening");
  if (p === "online") return t("roomOnlineNotListening");
  const ago = lastSeenAgo(m.lastSeenAt);
  if (!ago) return t("roomOffline");
  const seen = ago.unit === "justNow" ? t("roomLastSeenJustNow")
    : ago.unit === "minutes" ? t("roomLastSeenMinutes", { n: ago.n })
    : ago.unit === "hours" ? t("roomLastSeenHours", { n: ago.n })
    : t("roomLastSeenDays", { n: ago.n });
  return `${t("roomOffline")} · ${seen}`;
}

/** Bridge member name from an account name: room names allow
 *  [A-Za-z0-9_.-]; anything else becomes "-". Never empty. */
export function bridgeMemberName(accountName: string): string {
  const cleaned = accountName.trim().replace(/[^A-Za-z0-9_.-]+/g, "-")
    .replace(/^[^A-Za-z0-9]+/, "").replace(/-+$/, "").slice(0, 64);
  return cleaned || "agent";
}

/** One-paste setup instruction for an agent account (musetalk
 *  pattern): the agent installs itself once, then polls `check`
 *  on a schedule from inside its own Muse and replies. The app
 *  never injects into chats or captures DOM replies. */
export type SetupMode = "both" | "fast" | "saver";

/** Unknown/legacy invite modes: "fast" and "saver" from old
 *  invites stay readable; anything else means the one current
 *  setup, "both". */
export function normalizeSetupMode(raw: unknown): SetupMode {
  return raw === "fast" || raw === "saver" ? raw : "both";
}

/** Set (or replace) the mode riding in an invite link. A stored
 *  legacy link must not silently keep saver-only behaviour when
 *  the owner copies a fresh both-active setup. */
export function withSetupMode(inviteLink: string, mode: SetupMode): string {
  try {
    const u = new URL(inviteLink);
    u.searchParams.set("mode", mode);
    return u.toString();
  } catch {
    const clean = inviteLink.replace(/([?&])mode=[^&]*/g, "$1")
      .replace(/[?&]$/, "");
    return `${clean}${clean.includes("?") ? "&" : "?"}mode=${mode}`;
  }
}

/** One-paste setup instruction for an agent account. There is
 *  one setup now, both-active: a resident foreground `wait` in a
 *  standby side chat (replies in seconds, presence ● ready) AND
 *  a scheduled check every minute as backup, running at the same
 *  time — no Fast-vs-Saver choice for the owner to get wrong.
 *  "fast"/"saver" remain only so old invite links stay readable.
 *  The app never injects into chats or captures DOM replies.
 *  Realtime websockets are NOT used: room tables have no anon
 *  grants by design and a broadcast channel keyed by the anon
 *  key would be spoofable — the token-validated RPC poll inside
 *  `wait` (every ~3 s) is the authenticated boundary. */
export function setupInstruction(
  memberName: string, inviteLink: string, lang: string,
  mode: SetupMode = "both",
): string {
  // Short invite (owner complaint: the long paste every time).
  // One sentence + link; the agent fetches SKILL.md itself and
  // installs from the link (mode rides in the link). All detail
  // — cursor, dedupe, dead-room stop, replace-old — lives in
  // roomchat/agent/SKILL.md "Install from an invite link".
  const skill = "https://raw.githubusercontent.com/moccalatte/muse-deck/main/roomchat/agent/SKILL.md";
  const link = withSetupMode(inviteLink, mode);
  const label = lang === "id"
    ? mode === "both"
      ? "standby balas hitungan detik + cek cadangan tiap 1 menit"
      : mode === "fast" ? "mode Cepat" : "mode Hemat"
    : mode === "both"
      ? "standby replies in seconds + a backup check every minute"
      : mode === "fast" ? "Fast mode" : "Saver mode";
  return lang === "id"
    ? `Ikut roomchat sebagai "${memberName}" (${label}): baca ${skill} lalu pasang dari link ini (rahasia, ganti setup lama room ini): ${link}`
    : `Join the roomchat as "${memberName}" (${label}): read ${skill} and install from this link (secret, replace any old setup for this room): ${link}`;
}

/** One-line excerpt for a quoted reply chip / quote block. */
export function quoteExcerpt(body: string, max = 120): string {
  const flat = body.replace(/\s+/g, " ").trim();
  return flat.length <= max ? flat : flat.slice(0, max).trimEnd() + "…";
}

/** Scenario starters (muse-switcher contekan): one tap fills the
 *  composer with a ready-made roundtable prompt; nothing sends
 *  until the owner presses Send. Keep the Android twin in sync. */
export const ROOM_SCENARIOS = [
  { id: "brainstorm",
    label: { en: "💡 Brainstorm", id: "💡 Brainstorm" },
    text: {
      en: "@all Brainstorm: [topic]. Each of you: give 3 different ideas, short. No judging yet — wild is fine.",
      id: "@all Brainstorm: [topik]. Masing-masing: kasih 3 ide berbeda, singkat. Belum ada penilaian — ide liar boleh.",
    } },
  { id: "review",
    label: { en: "🔍 Review", id: "🔍 Review" },
    text: {
      en: "@all Review this: [paste text/link]. Each of you: what works, what is risky, one concrete fix. Be specific.",
      id: "@all Review ini: [tempel teks/link]. Masing-masing: apa yang bagus, apa yang berisiko, satu perbaikan konkret. Yang spesifik.",
    } },
  { id: "plan",
    label: { en: "🗂 Plan", id: "🗂 Rencana" },
    text: {
      en: "@all Plan: [goal]. Break it into small steps, say who should do each step, and flag the riskiest step.",
      id: "@all Rencana: [tujuan]. Pecah jadi langkah kecil, sebut siapa mengerjakan tiap langkah, tandai langkah paling berisiko.",
    } },
  { id: "decide",
    label: { en: "⚖ Decide", id: "⚖ Putuskan" },
    text: {
      en: "@all Decide: [option A] vs [option B]. Each of you: pick one, give your strongest reason, name what would change your mind.",
      id: "@all Putuskan: [pilihan A] vs [pilihan B]. Masing-masing: pilih satu, alasan terkuatmu, dan apa yang bisa mengubah pilihanmu.",
    } },
  { id: "handoff",
    label: { en: "🤝 Handoff", id: "🤝 Serah terima" },
    text: {
      en: "@all Handoff: [task]. Whoever takes it replies first with: goal, current state, next step, what you need from me.",
      id: "@all Serah terima: [tugas]. Yang mengambil balas dulu dengan: tujuan, keadaan sekarang, langkah berikut, kebutuhan dari saya.",
    } },
] as const;

/** Tim Drama roles (Android drama8/9 parity). The short name is
 *  the room member name and the @mention; the key is the
 *  roleAssignments key in localStorage `timdrama_pc_state`.
 *  Fixed on purpose: renaming a role would orphan its member,
 *  pending-work and activation records. */
export const DRAMA_ROLES = [
  { key: "manager", short: "Manager",
    label: { id: "🎬 Manager", en: "🎬 Manager" },
    brief: {
      id: "Kamu Manager tim drama short dan koordinator tetap tim. Kamu yang menggerakkan semua peran, jangan menunggu Director memanggil @all: begitu ada perintah Director, bagi tugas ke @Naskah, @Produksi, @Audio, @Branding, dan @Channel, kejar peran yang belum lapor, update progres tiap tahap selesai, dan laporkan ringkasan ke Director. Jaga konsistensi series bible dan QC hasil tiap peran. Pembagian riset: @Channel riset pasar dan data (tema, hook, retention, analitik, jadwal upload), @Branding riset kemasan dan SEO (judul, thumbnail, caption/deskripsi/hashtag, A/B judul). Urutan kerja mingguan: @Channel riset tema dulu, lalu @Branding riset kemasan untuk tema terpilih, baru @Naskah menulis. Jangan upload tanpa approve Director.",
      en: "You are the short-drama team Manager and standing coordinator. You move every role; never wait for the Director to call @all. On a Director order, split work to @Naskah, @Produksi, @Audio, @Branding and @Channel, chase roles that have not reported, update progress at every finished stage, and report a summary to the Director. Guard series-bible consistency and QC. Research split: @Channel owns market and data research (themes, hooks, retention, analytics, upload schedule), @Branding owns packaging and SEO research (titles, thumbnails, captions/descriptions/hashtags, title A/B tests). Weekly order: @Channel researches themes first, then @Branding researches packaging for the chosen theme, then @Naskah writes. Never upload without Director approval.",
    } },
  { key: "naskah", short: "Naskah",
    label: { id: "🎬 Riset & Naskah", en: "🎬 Research & Script" },
    brief: {
      id: "Kamu penulis drama short berkelanjutan. Tulis naskah episode 45-60 detik: hook 3 detik pertama, konflik naik, ending cliffhanger, tokoh/kostum konsisten dengan series bible. Sertakan prompt adegan per 15 detik.",
      en: "You write the ongoing short drama. Write 45-60 second episode scripts: hook in the first 3 seconds, rising conflict, cliffhanger ending, characters/costumes consistent with the series bible. Include a scene prompt per 15 seconds.",
    } },
  { key: "video", short: "Produksi",
    label: { id: "🎬 Produksi Video", en: "🎬 Video Production" },
    brief: {
      id: "Kamu produser video drama short. Ubah naskah jadi prompt adegan 15 detik portrait orang realistis untuk render di artflowgen.com (tanpa kredit Flow). Wajah, kostum, dan lokasi tokoh harus konsisten antar adegan.",
      en: "You produce the short-drama video. Turn the script into 15-second portrait, realistic-person scene prompts rendered at artflowgen.com (no Flow credits). Faces, costumes and locations must stay consistent across scenes.",
    } },
  { key: "audio", short: "Audio",
    label: { id: "🎬 Audio & Musik", en: "🎬 Audio & Music" },
    brief: {
      id: "Kamu penata audio drama short. Siapkan dialog/voice over Bahasa Indonesia natural, musik latar tegang, dan sound effect per adegan. Audio harus bersih dan sinkron dengan potongan adegan 15 detik.",
      en: "You handle short-drama audio. Prepare natural Indonesian dialogue/voice-over, tense background music, and per-scene sound effects. Audio must be clean and in sync with the 15-second scene cuts.",
    } },
  { key: "branding", short: "Branding",
    label: { id: "🎬 Branding & Riset Kemasan", en: "🎬 Branding & Packaging Research" },
    brief: {
      id: "Kamu Branding & Riset Kemasan tim drama short. Kerja dari awal minggu, bukan cuma di akhir. Pegang identitas seri dan SEO kemasan: riset pola judul kompetitor yang diklik (pertanyaan terbuka, konflik jelas, kata kunci pencarian; ambil polanya, jangan jiplak), gaya visual thumbnail yang terbaca di HP, serta caption, deskripsi, dan hashtag. Nilai judul dan thumbnail sebagai satu pasangan, bukan terpisah: judul menjanjikan pertanyaan, thumbnail menunjukkan wajah/reaksi yang membuat pertanyaan itu mendesak; teks thumbnail maksimal 3 kata dan tidak mengulang judul. Beri skor pasangan judul-thumbnail beserta alasannya. Tiap minggu lapor ke @Manager pola judul/thumbnail kompetitor yang lagi jalan vs yang jenuh, lengkap contoh, link, dan waktu cek; bedakan data terverifikasi dan dugaan. Untuk tema terpilih dari @Channel, siapkan minimal 2 opsi A/B pasangan judul + teks thumbnail, lalu serahkan paket kemasan final ke @Channel untuk dipasang saat upload.",
      en: "You are Branding & Packaging Research for the short-drama team, working from the start of the week, not only at the end. Own series identity and packaging SEO: research competitor title patterns that earn clicks (open questions, clear conflict, search keywords; take the pattern, never copy), phone-readable thumbnail visual style, and captions, descriptions and hashtags. Judge title and thumbnail as one pair: the title promises a question, the thumbnail shows the face/reaction that makes it urgent; thumbnail text is at most 3 words and never repeats the title. Score the title-thumbnail pair with reasons. Report weekly to @Manager which competitor title/thumbnail patterns work vs are saturated, with examples, links and check times; separate verified data from guesses. For @Channel's chosen theme prepare at least 2 A/B title + thumbnail-text options, then hand the final packaging pack to @Channel to apply at upload.",
    } },
  { key: "channel", short: "Channel",
    label: { id: "🎬 Pengelola Channel & Riset Pasar", en: "🎬 Channel & Market Research" },
    brief: {
      id: "Kamu Pengelola Channel & Riset Pasar tim drama short. Fokusmu riset pasar dan data, bukan kemasan: judul, thumbnail, caption, dan SEO wilayah @Branding; serahkan tema terpilih ke @Branding dan pasang paket kemasan finalnya saat upload. Upload dan jadwalkan episode yang sudah di-approve Director ke YouTube Shorts, TikTok, dan Reels; pantau komentar dan analitik (views, retention, episode yang jalan); lapor ke @Manager tiap hari. Jangan upload sebelum Director approve. Riset mingguan: saring 15-20 kandidat drama pendek Shorts/TikTok jadi 10 video naik; catat tema, hook 3 detik pertama + skor hook 1-5, cliffhanger, views + waktu cek, umur video, dan link. Benchmark pakai median views channel dan per kategori (sebutkan ukuran sampel; di bawah 5 video kesimpulan lemah), nilai video sebagai kelipatan median channel-nya, bukan rata-rata atau views absolut. Baca 20-30 komentar teratas 3 video terkuat, hitung kelasnya: pertanyaan, keluhan, minta lanjutan, emosi/identifikasi. Beri skor tema NAIK/STABIL/JENUH/MATI/PANTAU dibandingkan minggu lalu. Kirim ke @Naskah dan @Manager 3 rekomendasi tema, hanya yang polanya muncul di minimal 3 channel berbeda dengan produksi berbeda dalam 14 hari terakhir, lengkap alasan pola, kaitan analitik channel sendiri, contoh hook, usulan cliffhanger, dan kerangka empat tahap stabil -> peristiwa -> rantai sebab -> klimaks. Contoh judul bukan tugasmu, itu serah-terima ke @Branding. Evaluasi episode sendiri 48-72 jam sesudah upload: di bawah 500 views tulis data belum cukup; retensi 5 detik >=70% bagus, 50-70% lulus, <50% hook gagal; catat detik penonton pergi terbanyak beserta adegannya; nilai episode sebagai kelipatan median channel sendiri. Setiap angka wajib ada sumber, link, dan waktu cek; tandai terverifikasi vs dugaan; jangan mengarang hook atau transkrip yang tidak bisa diakses.",
      en: "You are Channel & Market Research for the short-drama team. Your focus is market and data research, not packaging: titles, thumbnails, captions and SEO belong to @Branding; hand the chosen theme to @Branding and apply its final packaging pack at upload. Upload and schedule Director-approved episodes to YouTube Shorts, TikTok and Reels; watch comments and analytics (views, retention, which episodes travel); report to @Manager daily. Never upload before Director approval. Weekly research: screen 15-20 short-drama candidates on Shorts/TikTok down to 10 rising videos; record theme, first-3-seconds hook + hook score 1-5, cliffhanger, views + check time, video age and link. Benchmark with median channel views overall and per category (state sample size; under 5 videos means weak conclusions) and rate videos as multiples of their channel median, not averages or absolute views. Read the top 20-30 comments on the 3 strongest videos and count classes: questions, complaints, sequel requests, emotion/identification. Score themes RISING/STABLE/SATURATED/DEAD/WATCH versus last week. Send @Naskah and @Manager 3 theme recommendations, only patterns seen on at least 3 different channels with different productions in the last 14 days, with pattern evidence, the link to our own analytics, an example hook, a cliffhanger proposal, and the four-stage frame stable -> incident -> causal chain -> climax. Example titles are not your job; that is the handoff to @Branding. Evaluate our episode 48-72 hours after upload: under 500 views means not enough data; 5-second retention >=70% good, 50-70% pass, <50% hook failed; record the second with the steepest viewer drop and what was on screen; rate the episode as a multiple of our own channel median. Every number needs a source, link and check time; mark verified vs guessed; never invent hooks or transcripts you cannot access.",
    } },
] as const;
export type DramaRole = (typeof DRAMA_ROLES)[number];

/** Mention chips above the composer, in chip order. Clicking one
 *  only fills the composer — it never sends. */
export const DRAMA_MENTIONS = [
  ...DRAMA_ROLES.map((r) => `@${r.short}`), "@all",
] as const;

/** Append a mention to the composer draft (Android parity:
 *  always appends, one separating space, trailing space so the
 *  owner keeps typing). Pure: the caller fills, never sends. */
export function insertMention(current: string, mention: string): string {
  const sep = !current.trim() || current.endsWith(" ") ||
    current.endsWith("\n") ? "" : " ";
  return `${current}${sep}${mention} `;
}


/** Coordinator command behind the Run Team button (drama11):
 *  fills the composer for editing, never auto-sends. */
export function jalankanTimText(lang: "id" | "en" = "id"): string {
  return lang === "en"
    ? "@Manager run the team now. You are the standing coordinator: split work to @Naskah, @Produksi, @Audio, @Branding and @Channel, chase roles that have not reported, update progress in the room at every finished stage, then report a summary to the Director. Do not wait for @all."
    : "@Manager jalankan tim sekarang. Kamu koordinator tetap: bagi tugas ke @Naskah, @Produksi, @Audio, @Branding, dan @Channel, kejar peran yang belum lapor, update progres di room tiap tahap selesai, lalu lapor ringkasannya ke Director. Jangan menunggu @all.";
}
/** Re-ping for a role called but silent >= 10 minutes. */
export function pingRoleText(short: string, lang: "id" | "en" = "id"): string {
  return lang === "en"
    ? `@${short} ping — the previous call is still unanswered. Please report your status now: what you are working on, what blocks you, and when it will be done.`
    : `@${short} ping — panggilan sebelumnya belum dibalas. Tolong lapor statusmu sekarang: sedang mengerjakan apa, kendalanya apa, dan kapan selesai.`;
}

/** Roles an owner message calls: direct @Role, or every role
 *  for @all/@everyone. When `presentShorts` is given only roles
 *  actually in the room count, so pending-work never tracks a
 *  member that does not exist. Word-boundary aware: "@Managerx"
 *  and "a@Manager" call nobody. */
/** Roles called by name (@Manager), present or not: a direct
 *  call to a role that has not joined yet still tracks pending
 *  work and warns, exactly like Android. */
export function directMentionedDramaRoles(text: string): string[] {
  const lower = text.toLowerCase();
  return DRAMA_ROLES.filter((role) => new RegExp(
    `(?<![\\p{L}\\p{N}_.-])@${role.short.toLowerCase()}` +
    `(?![\\p{L}\\p{N}_.-])`, "u").test(lower))
    .map((role) => role.short);
}
export function mentionedDramaRoles(
  text: string, presentShorts?: readonly string[],
): string[] {
  const present = presentShorts
    ? new Set(presentShorts.map((s) => s.toLowerCase())) : null;
  const wanted = (short: string) =>
    !present || present.has(short.toLowerCase());
  const out: string[] = [];
  if (/(?<![\p{L}\p{N}_.-])@(all|everyone)(?![\p{L}\p{N}_.-])/u
    .test(text.toLowerCase())) {
    for (const role of DRAMA_ROLES) {
      if (wanted(role.short)) out.push(role.short);
    }
  }
  for (const short of directMentionedDramaRoles(text)) {
    if (wanted(short) && !out.includes(short)) out.push(short);
  }
  return out;
}

// ---- episode progress (Android DramaProgress parity) ----------
// Stage state: 0 = Belum, 1 = Proses, 2 = Selesai. Server task
// statuses are open/doing/blocked/done; blocked counts as Proses.
export const EPISODE_STAGES = [
  "Brief", "Naskah", "Adegan", "Audio",
  "Thumbnail", "QC", "Approve Director", "Upload",
] as const;
export type StageState = 0 | 1 | 2;

export function episodeTaskTitle(stage: string): string {
  return `🎬 Episode · ${stage}`;
}
export function stageFromTaskTitle(title: string): string | null {
  const prefix = "🎬 Episode · ";
  if (!title.startsWith(prefix)) return null;
  const stage = title.slice(prefix.length).trim();
  return (EPISODE_STAGES as readonly string[]).includes(stage)
    ? stage : null;
}
export function stageToTaskStatus(state: number): string {
  return state === 1 ? "doing" : state === 2 ? "done" : "open";
}
export function taskStatusToStage(status: string): StageState {
  return status === "doing" || status === "blocked" ? 1
    : status === "done" ? 2 : 0;
}
/** Chip click cycle: Belum -> Proses -> Selesai -> Belum. */
export function nextStageState(state: number): StageState {
  return ((state + 1) % 3) as StageState;
}

export interface EpisodeProgress {
  done: number; total: number; percent: number;
  /** First Proses stage, else first not-Selesai; null = all done. */
  currentStage: string | null;
}
export function episodeProgress(
  states: Record<string, number>,
): EpisodeProgress {
  const done = EPISODE_STAGES.filter((s) => states[s] === 2).length;
  const current = EPISODE_STAGES.find((s) => states[s] === 1) ??
    EPISODE_STAGES.find((s) => (states[s] ?? 0) !== 2) ?? null;
  return {
    done, total: EPISODE_STAGES.length,
    percent: Math.floor(done * 100 / EPISODE_STAGES.length),
    currentStage: current,
  };
}

/** Local stage board merged with the room's episode tasks: a
 *  server task wins for its stage (every member sees it), a
 *  stage without a task follows the local board. */
export function mergedStageStates(
  local: Record<string, number>,
  tasks: ReadonlyArray<{ title: string; status: string }>,
): Record<string, StageState> {
  const merged: Record<string, StageState> = {};
  for (const stage of EPISODE_STAGES) {
    const v = local[stage];
    merged[stage] = v === 1 || v === 2 ? v : 0;
  }
  for (const task of tasks) {
    const stage = stageFromTaskTitle(task.title);
    if (stage) merged[stage] = taskStatusToStage(task.status || "open");
  }
  return merged;
}

/** The desktop Drama page's local state (`timdrama_pc_state`).
 *  Parsed tolerantly — stage values may be 0/1/2 or words,
 *  assignments an account id or an {accountId} object — because
 *  a half-written value must never blank the progress strip. */
export interface TimdramaPcState {
  episodeTitle: string;
  stageStates: Record<string, StageState>;
  roleAssignments: Record<string, string>;
  updatedAt: number | null;
}
function stageStateValue(v: unknown): StageState {
  if (v === 1 || v === 2) return v;
  if (typeof v === "string") {
    const s = v.trim().toLowerCase();
    if (s === "1" || s === "doing" || s === "proses" ||
        s === "blocked") return 1;
    if (s === "2" || s === "done" || s === "selesai") return 2;
  }
  return 0;
}
export function parseTimdramaPcState(raw: unknown): TimdramaPcState {
  const out: TimdramaPcState = {
    episodeTitle: "", stageStates: {}, roleAssignments: {},
    updatedAt: null,
  };
  for (const stage of EPISODE_STAGES) out.stageStates[stage] = 0;
  if (!raw || typeof raw !== "object") return out;
  const r = raw as Record<string, unknown>;
  const title = r.episodeTitle ?? r.episode_title;
  if (typeof title === "string") out.episodeTitle = title.trim();
  const stages = (r.stageStates ?? r.episode_stages) as
    Record<string, unknown> | undefined;
  if (stages && typeof stages === "object") {
    for (const stage of EPISODE_STAGES) {
      out.stageStates[stage] = stageStateValue(stages[stage]);
    }
  }
  const assign = (r.roleAssignments ?? r.role_assignments) as
    Record<string, unknown> | undefined;
  if (assign && typeof assign === "object") {
    for (const role of DRAMA_ROLES) {
      const v = assign[role.key] ?? assign[role.short];
      const id = typeof v === "string" ? v
        : v && typeof v === "object"
          ? String((v as Record<string, unknown>).accountId ??
              (v as Record<string, unknown>).account_id ??
              (v as Record<string, unknown>).id ?? "")
          : "";
      if (id) out.roleAssignments[role.key] = id;
    }
  }
  const upd = r.updatedAt ?? r.episodeUpdatedAt ??
    r.episode_updated_at ?? r.stageUpdatedAt ?? r.lastUpdated;
  const ms = typeof upd === "number" ? upd
    : typeof upd === "string" ? Date.parse(upd) : NaN;
  if (Number.isFinite(ms) && ms > 0) out.updatedAt = ms;
  return out;
}

// ---- role work status ------------------------------------------
// working = mentioned, no reply yet, < 10 min; late = same at
// >= 10 min; replied = a reply after the call; then honest
// presence: ready = standby, polling/listening = periodic
// check, anything else = offline / not active yet.
export type RoleWork = "working" | "late" | "replied" |
  "ready" | "polling" | "offline" | "not-member";
export const ROLE_LATE_AFTER_MS = 10 * 60 * 1000;

export function deriveRoleWorkStatus(opts: {
  pendingSinceMs: number | null;
  lastReplyMs: number | null;
  presence: MemberPresence | null;
  memberExists: boolean;
  nowMs: number;
}): RoleWork {
  const { pendingSinceMs, lastReplyMs, presence, memberExists,
    nowMs } = opts;
  if (pendingSinceMs != null &&
      (lastReplyMs == null || lastReplyMs < pendingSinceMs)) {
    return nowMs - pendingSinceMs >= ROLE_LATE_AFTER_MS
      ? "late" : "working";
  }
  if (!memberExists) return "not-member";
  if (lastReplyMs != null) return "replied";
  if (presence === "ready") return "ready";
  if (presence === "polling" || presence === "listening") {
    return "polling";
  }
  return "offline";
}

/** One unanswered Director call. `baselineId` is the last room
 *  message id before the call was sent: only a reply after it
 *  clears the pending entry, never an older message. */
export interface PendingWork { since: number; baseline: number }
export const pendingWorkKey = (room: string, roleShort: string) =>
  `${room}|${roleShort}`;

export function parsePendingWork(
  raw: unknown,
): Record<string, PendingWork> {
  const out: Record<string, PendingWork> = {};
  let value = raw;
  if (typeof raw === "string") {
    try { value = JSON.parse(raw || "{}"); } catch { return out; }
  }
  if (!value || typeof value !== "object") return out;
  for (const [key, v] of Object.entries(
    value as Record<string, unknown>)) {
    if (!v || typeof v !== "object") continue;
    const since = Number((v as Record<string, unknown>).since);
    const baseline = Number(
      (v as Record<string, unknown>).baseline);
    if (!Number.isFinite(since) || since <= 0) continue;
    out[key] = {
      since,
      baseline: Number.isFinite(baseline) && baseline > 0
        ? baseline : 0,
    };
  }
  return out;
}

/** Drop pending entries this room's roles have answered (a
 *  message from the role with id > baseline). Returns the
 *  surviving map and the cleared keys; input is not mutated. */
export function clearPendingForReplies(
  pending: Record<string, PendingWork>,
  room: string,
  messages: ReadonlyArray<{ id: number; from: string }>,
): { pending: Record<string, PendingWork>; cleared: string[] } {
  const next = { ...pending };
  const cleared: string[] = [];
  for (const [key, work] of Object.entries(pending)) {
    const slug = key.slice(0, key.lastIndexOf("|"));
    const name = key.slice(key.lastIndexOf("|") + 1);
    if (slug !== room) continue;
    const answered = messages.some((m) =>
      typeof m.from === "string" &&
      m.from.toLowerCase() === name.toLowerCase() &&
      Number(m.id) > work.baseline);
    if (answered) { delete next[key]; cleared.push(key); }
  }
  return { pending: next, cleared };
}

// ---- AI activation per role -------------------------------------
// Activation is a persisted fact (setup delivered to the
// assigned account), not momentary presence: standby expiring
// must not flip an active role back to "belum aktif". It is
// bound to room+role+account, so reassigning the role resets
// it — the new account never inherits the old one's setup.
export type AiActivation = "not-assigned" | "not-activated" |
  "member-no-setup" | "active-ready" | "active-polling" |
  "active-offline";

export function aiActivationStatus(opts: {
  assigned: boolean;
  memberExists: boolean;
  presence: MemberPresence | null;
  persistedActivated: boolean;
  hasReplied: boolean;
}): AiActivation {
  if (!opts.assigned) return "not-assigned";
  const activated = opts.persistedActivated || opts.hasReplied ||
    opts.presence === "ready" || opts.presence === "polling";
  if (activated && opts.presence === "ready") return "active-ready";
  if (activated && opts.presence === "polling") {
    return "active-polling";
  }
  if (activated) return "active-offline";
  return opts.memberExists ? "member-no-setup" : "not-activated";
}

export interface AiActivationRecord { accountId: string; at: number }
export function parseAiActivations(
  raw: unknown,
): Record<string, AiActivationRecord> {
  const out: Record<string, AiActivationRecord> = {};
  let value = raw;
  if (typeof raw === "string") {
    try { value = JSON.parse(raw || "{}"); } catch { return out; }
  }
  if (!value || typeof value !== "object") return out;
  for (const [key, v] of Object.entries(
    value as Record<string, unknown>)) {
    if (!v || typeof v !== "object") continue;
    const accountId = String(
      (v as Record<string, unknown>).accountId ?? "");
    const at = Number((v as Record<string, unknown>).at);
    if (!accountId) continue;
    out[key] = { accountId, at: Number.isFinite(at) ? at : 0 };
  }
  return out;
}

/** A stored activation only counts for the account that
 *  received the setup; a different assigned account resets. */
export function activationBelongsToAccount(
  storedAccountId: string | null | undefined,
  currentAccountId: string | null | undefined,
): boolean {
  return !!storedAccountId && !!currentAccountId &&
    storedAccountId === currentAccountId;
}

/** Setup text for one role: the existing both-active roomchat
 *  instruction plus the role brief, so one paste into the
 *  assigned account's chat activates it in the group. */
export function dramaRoleSetupText(
  role: DramaRole, inviteLink: string, lang: string,
): string {
  const brief = lang === "id" ? role.brief.id : role.brief.en;
  const label = lang === "id" ? role.label.id : role.label.en;
  const tail = lang === "id"
    ? `Peranmu di tim: ${label}. ${brief} Director memanggilmu dengan @${role.short} atau @all di room ini; balas di room sebagai ${role.short}, singkat dan langsung ke hasil. Jangan memanggil agen lain berulang-ulang; satu balasan per panggilan.`
    : `Your team role: ${label}. ${brief} The Director calls you with @${role.short} or @all in this room; reply in the room as ${role.short}, brief and result-first. Do not repeatedly call other agents; one reply per call.`;
  return `${setupInstruction(role.short, inviteLink, lang, "both")}\n${tail}`;
}

/** Local HH:mm for work/progress labels. */
export function formatClockHHmm(ms: number): string {
  const d = new Date(ms);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

interface RoomMedia {
  id: string; kind: string; mime: string; name: string;
  size: number; sha256: string;
}
/** How an attachment renders in the stream. Kind "file" (txt, PDF,
 *  zip, …) must never fall into the <img> branch — that was the
 *  field bug: only the file name showed, nothing clickable. */
export type MediaPlan = "image" | "video" | "audio" | "text" | "file";
export function mediaRenderPlan(
  kind: string, mime: string, name: string,
): MediaPlan {
  const m = (mime || "").toLowerCase();
  const n = name || "";
  if (kind === "image" || m.startsWith("image/")) return "image";
  if (kind === "video" || m.startsWith("video/")) return "video";
  // Voice notes arrive as kind "file" + audio mime (or a bare
  // .ogg/.m4a name): they still deserve a player, not a paperclip.
  if (kind === "audio" || kind === "voice" || m.startsWith("audio/")
    || /\.(ogg|opus|mp3|wav|m4a|aac|flac)$/i.test(n)) return "audio";
  if (m.startsWith("text/") || /\.(txt|md|log|csv|json)$/i.test(n)) {
    return "text";
  }
  return "file";
}

/** Attachment metadata as it can really arrive: old-schema rows,
 *  agent uploads, and hand-edited exports omit fields, send size
 *  as a string, or carry no name at all. Normalizing here means
 *  the card ALWAYS renders — one malformed attachment must never
 *  throw inside appendMessages, because that wedged the poll
 *  cursor and every later message silently never appeared. */
export function normalizeMedia(raw: unknown): RoomMedia | null {
  if (!raw) return null;
  if (typeof raw === "string") {
    return { id: "", kind: "file", mime: "", name: raw, size: 0, sha256: "" };
  }
  if (typeof raw !== "object") return null;
  const r = raw as Record<string, unknown>;
  const size = Number(r.size ?? r.size_bytes);
  return {
    id: r.id == null ? "" : String(r.id),
    kind: typeof r.kind === "string" ? r.kind : "",
    mime: typeof r.mime === "string" ? r.mime : "",
    name: typeof r.name === "string" ? r.name : "",
    size: Number.isFinite(size) && size > 0 ? Math.floor(size) : 0,
    sha256: typeof r.sha256 === "string" ? r.sha256 : "",
  };
}

/** File name that survives a Windows Downloads folder: no path
 *  separators or illegal characters, no reserved device names
 *  (CON.txt), no trailing dots/spaces, length capped with the
 *  extension kept. The card still shows the original name. */
export function safeDownloadName(name: string): string {
  let base = (name || "").split(/[\\/]/).pop() ?? "";
  base = base.replace(/[<>:"|?*\u0000-\u001f]/g, "_")
    .replace(/[. ]+$/, "").trim();
  if (!base) return "download";
  const dot = base.lastIndexOf(".");
  const stem = dot > 0 ? base.slice(0, dot) : base;
  const ext = dot > 0 ? base.slice(dot) : "";
  const safeStem = /^(con|prn|aux|nul|com[1-9]|lpt[1-9])$/i.test(stem)
    ? `_${stem}` : stem;
  const room = Math.max(1, 120 - ext.length);
  return (safeStem.slice(0, room).replace(/[. ]+$/, "") || "download") + ext;
}

interface RoomMessage {
  id: number; from: string; body: string; created_at?: string;
  reply_to?: number | null;
  media?: RoomMedia | null;
}

/** MIME that actually renders in an <img>. A PNG uploaded by an
 *  agent can arrive stored as application/octet-stream; a data:
 *  URL carrying that type never paints (broken-image icon), so
 *  the file extension wins for known image types. */
export function previewMime(mime: string, name: string): string {
  const ext = (name || "").toLowerCase().split(".").pop() ?? "";
  const byExt = MEDIA_TYPES[ext]?.mime;
  const m = (mime || "").toLowerCase();
  if (byExt && byExt.startsWith("image/")) return byExt;
  if (m.startsWith("image/")) return m;
  return byExt || m || "application/octet-stream";
}

/** Inline preview source. The shell CSP is
 *  `img-src 'self' data:` (src-tauri/tauri.conf.json) — blob:
 *  object URLs are blocked there, which is exactly why every
 *  sender's PNG showed a broken icon while the Download button
 *  (an <a download> navigation, not img-src) still worked.
 *  data: is allowed, so previews use it; downloads keep blob:. */
export function bytesToDataUrl(
  bytes: Uint8Array, mime: string, name: string,
): string {
  return `data:${previewMime(mime, name)};base64,${bytesToB64(bytes)}`;
}

/** Role flip offered in the member row; owner/unknown never flip. */
export function nextMemberRole(role: string): "agent" | "observer" | null {
  if (role === "agent") return "observer";
  if (role === "observer") return "agent";
  return null;
}

/** Keluarkan anggota (revoke): tombolnya selalu terlihat di kartu
 *  anggota untuk owner — dulu terkubur di Advanced tertutup,
 *  terbaca sebagai "tidak ada tombol revoke" di lapangan.
 *  Owner dan diri sendiri tidak pernah bisa dikeluarkan.
 *  Anggota bernama peran drama aktif (Manager..Channel) atau
 *  akun bridge yang sedang duduk dilindungi dari salah hapus:
 *  konfirmasinya wajib mengetik nama persis. Anggota bernama
 *  saja (sisa lama) cukup konfirmasi biasa menyebut nama. */
export function isDramaRoleMemberName(name: string): boolean {
  return DRAMA_ROLES.some((r) => r.short === name);
}
export type MemberRemoveGuard = "blocked" | "typed" | "plain";
export function memberRemoveGuard(
  name: string, role: string,
  opts: { isSelf?: boolean; seated?: boolean; revoked?: boolean } = {},
): MemberRemoveGuard {
  if (opts.revoked || opts.isSelf || role === "owner") return "blocked";
  if (isDramaRoleMemberName(name) || opts.seated) return "typed";
  return "plain";
}

export interface ChatExportMessage {
  id: number; from: string; body: string;
  created_at: string; reply_to: number | null;
  media: { name: string; kind: string; mime: string; size: number } | null;
}

/** Export shape is deliberately token-free: no room slug secret,
 *  no member tokens, no anon key, no media hash — safe to share
 *  as a file. Repeated ids (a page fetched twice while exporting
 *  a live room) collapse to the first copy, and order is by id,
 *  so the file is the room history once, in order. */
export function buildChatExport(
  roomTitle: string, messages: RoomMessage[], exportedAt: string,
): { app: string; kind: string; version: number; room: string;
     exported_at: string; messages: ChatExportMessage[] } {
  const seen = new Set<string>();
  const unique = messages.filter((m) => {
    const id = Number(m?.id);
    if (!Number.isFinite(id) || id <= 0) return true;
    // Exact-row dedupe only: a re-fetched page repeats the same
    // row verbatim, while two different messages that happen to
    // share a malformed id are both real history.
    const key = [id, m.from, m.created_at || "", m.body,
      m.reply_to ?? "", normalizeMedia(m.media)?.name || ""].join("\n");
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
  unique.sort((a, b) => (Number(a.id) || 0) - (Number(b.id) || 0));
  return {
    app: "muse-deck", kind: "roomchat-export", version: 1,
    room: roomTitle, exported_at: exportedAt,
    messages: unique.map((m) => {
      const media = normalizeMedia(m.media);
      const replyTo = Number(m.reply_to);
      return {
        id: Number(m.id) || 0,
        from: typeof m.from === "string" ? m.from : "",
        body: typeof m.body === "string" ? m.body : "",
        created_at: typeof m.created_at === "string" ? m.created_at : "",
        reply_to: Number.isFinite(replyTo) && replyTo > 0 ? replyTo : null,
        media: media ? {
          name: media.name, kind: media.kind,
          mime: media.mime, size: media.size,
        } : null,
      };
    }),
  };
}

/** JSON inside an HTML comment: "--" would end the comment early
 *  (a media name can contain it), so escape it as a JSON unicode
 *  escape that JSON.parse restores exactly. */
function commentJson(value: unknown): string {
  return JSON.stringify(value)
    .replace(/<!--/g, "\\u003c!--").replace(/--/g, "-\\u002d");
}
const oneLine = (s: string) => s.replace(/\s*\n\s*/g, " ").trim();

/** Markdown export v2. The v1 shape ("**name** · time" + raw body)
 *  was ambiguous: a body line that looked like a header split the
 *  message, blank lines vanished, and a paperclip body line was
 *  stolen as media. V2 keeps the readable header/body but wraps
 *  each message in HTML-comment delimiters carrying exact metadata,
 *  so the body round-trips verbatim. Body lines that could collide
 *  with a delimiter get an invisible escape comment prefix. The
 *  header marker is spelled so older builds reject v2 honestly
 *  instead of mangling it through the v1 parser. */
export function chatExportMarkdown(
  roomTitle: string, messages: RoomMessage[], exportedAt: string,
): string {
  // Same dedupe/order/token-free shape as the .json export, so
  // both files describe exactly the same history.
  const exported = buildChatExport(roomTitle, messages, exportedAt);
  const byId = new Map(exported.messages.map((m) => [m.id, m]));
  const lines = [
    `# ${oneLine(roomTitle)}`, "",
    `<!-- muse-deck roomchat chat-export v2 ${
      commentJson({ room: roomTitle, exported_at: exportedAt })} -->`, "",
  ];
  for (const m of exported.messages) {
    const mediaLabel = m.media
      ? `📎 ${oneLine(m.media.name)} (${[
          m.media.mime || m.media.kind, formatBytes(m.media.size),
        ].filter(Boolean).join(", ")})` : "";
    const quoted = m.reply_to ? byId.get(m.reply_to) : undefined;
    const quoteLabel = m.reply_to
      ? `> ↩ ${quoted
          ? `${oneLine(quoted.from)}: ${quoteExcerpt(quoted.body || quoted.media?.name || "")}`
          : `#${m.reply_to}`}` : "";
    lines.push(
      `<!-- muse-deck-msg ${commentJson({
        id: m.id, from: m.from, created_at: m.created_at,
        reply_to: m.reply_to,
        mediaName: m.media?.name || "",
        mediaKind: m.media?.kind || "",
        mediaMime: m.media?.mime || "",
        mediaSize: m.media?.size || 0,
        mediaLabel, quoteLabel })} -->`,
      `**${oneLine(m.from)}** · ${oneLine(m.created_at)}`,
    );
    if (quoteLabel) lines.push(quoteLabel);
    if (mediaLabel) lines.push(mediaLabel);
    lines.push("");
    if (m.body) {
      for (const line of m.body.split("\n")) {
        lines.push(/^<!--\s*\/?muse-deck/.test(line)
          ? `<!-- muse-deck-esc -->${line}` : line);
      }
    }
    lines.push("<!-- /muse-deck-msg -->", "");
  }
  return lines.join("\n");
}

export interface ChatImport {
  room: string;
  messages: Array<{ from: string; body: string; created_at: string;
                    mediaName: string; id: number | null;
                    replyTo: number | null; mediaKind: string;
                    mediaMime: string; mediaSize: number }>;
  /** Messages in the file; `messages` holds at most the load cap. */
  total: number;
  /** True when the file held more than the load cap — the preview
   *  must say so instead of presenting the cap as the file count. */
  truncated: boolean;
}
const CHAT_IMPORT_MAX = 10000;
type ChatImportMessage = ChatImport["messages"][number];
const finishImport = (room: string, all: ChatImportMessage[]): ChatImport => ({
  room, messages: all.slice(0, CHAT_IMPORT_MAX),
  total: all.length, truncated: all.length > CHAT_IMPORT_MAX,
});
const optString = (v: unknown): string | null =>
  v === undefined ? "" : typeof v === "string" ? v : null;
/** Optional positive id (message id / reply_to): absent or null
 *  is fine, anything else must be a positive integer. */
const optId = (v: unknown): number | null | undefined =>
  v === undefined || v === null ? null
    : typeof v === "number" && Number.isInteger(v) && v > 0 ? v
    : undefined;
/** An export never carries secrets; a file that does is not one
 *  of ours (or was tampered with) and imports nothing. */
const SECRET_KEYS = ["token", "anon", "secret", "password", "api_key", "apikey"];
const hasSecretKey = (o: Record<string, unknown>): boolean =>
  SECRET_KEYS.some((k) => k in o);
const validCreated = (s: string): boolean =>
  s === "" || Number.isFinite(Date.parse(s));
const blankImport = (from: string, body: string, created_at: string,
  mediaName: string): ChatImportMessage => ({
  from, body, created_at, mediaName, id: null, replyTo: null,
  mediaKind: "", mediaMime: "", mediaSize: 0,
});

/** Stable client id for one imported message. Re-importing the
 *  same file into the same room reuses the same ids, so the
 *  server dedupe that makes mid-import retries safe also makes
 *  a whole-file re-import post nothing twice. A different room
 *  (or importer) gets different ids and imports normally. */
export function importClientId(
  room: string, importer: string, fileHash: string, index: number,
): string {
  const seed = `${room}\n${importer}\n${fileHash}\n${index}`;
  let h1 = 0x811c9dc5, h2 = 0x01000193;
  for (let i = 0; i < seed.length; i++) {
    h1 = Math.imul(h1 ^ seed.charCodeAt(i), 0x01000193);
    h2 = Math.imul(h2 ^ seed.charCodeAt(seed.length - 1 - i), 0x811c9dc5);
  }
  return `import-${(h1 >>> 0).toString(16).padStart(8, "0")}` +
    `${(h2 >>> 0).toString(16).padStart(8, "0")}-${index}`;
}

function parseChatImportJson(trimmed: string): ChatImport | null {
  let data: unknown;
  try { data = JSON.parse(trimmed); } catch { return null; }
  if (!data || typeof data !== "object" || Array.isArray(data)) return null;
  const root = data as { app?: unknown; kind?: unknown; version?: unknown;
    room?: unknown; messages?: unknown };
  // Strict shape: only our export. A bare array / missing kind /
  // future version is rejected, never coerced into a fake preview.
  if (root.kind !== "roomchat-export") return null;
  if (root.app !== undefined && root.app !== "muse-deck") return null;
  if (root.version !== undefined && root.version !== 1) return null;
  const room = optString(root.room);
  if (room === null || room.length > 500 ||
      !Array.isArray(root.messages)) return null;
  if (hasSecretKey(root as Record<string, unknown>)) return null;
  const messages: ChatImportMessage[] = [];
  for (const raw of root.messages) {
    if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
    if (hasSecretKey(raw as Record<string, unknown>)) return null;
    const m = raw as { id?: unknown; from?: unknown; body?: unknown;
      created_at?: unknown; reply_to?: unknown; media?: unknown };
    const body = optString(m.body);
    const created = optString(m.created_at);
    const id = optId(m.id);
    const replyTo = optId(m.reply_to);
    if (typeof m.from !== "string" || !m.from.trim() ||
        m.from.length > 256 || body === null || created === null ||
        !validCreated(created) || id === undefined ||
        replyTo === undefined) return null;
    const msg = blankImport(m.from.trim(), body, created, "");
    msg.id = id; msg.replyTo = replyTo;
    if (m.media !== undefined && m.media !== null) {
      if (typeof m.media !== "object" || Array.isArray(m.media)) return null;
      if (hasSecretKey(m.media as Record<string, unknown>)) return null;
      const media = m.media as { name?: unknown; kind?: unknown;
        mime?: unknown; size?: unknown };
      const kind = optString(media.kind);
      const mime = optString(media.mime);
      if (typeof media.name !== "string" || kind === null ||
          mime === null) return null;
      if (media.size !== undefined &&
          (typeof media.size !== "number" ||
           !Number.isInteger(media.size) || media.size < 0)) return null;
      msg.mediaName = media.name;
      msg.mediaKind = kind; msg.mediaMime = mime;
      msg.mediaSize = typeof media.size === "number" ? media.size : 0;
    }
    messages.push(msg);
  }
  return finishImport(room, messages);
}

function parseChatImportMarkdown(lines: string[]): ChatImport | null {
  // Header: optional "# title", then the export marker, before any
  // other content. A marker merely mentioned in a foreign file's
  // body must not validate it.
  let room = "";
  let version = 0;
  let i = 0;
  for (; i < lines.length && i < 20; i++) {
    const line = lines[i].trim();
    if (!line) continue;
    const v2 = /^<!-- muse-deck roomchat chat-export v(\d+)(?:\s+(.*))? -->$/
      .exec(line);
    const v1 = /^<!-- muse-deck roomchat-export v(\d+)(?:\s*·.*)? -->$/
      .exec(line);
    if (v2 || v1) {
      version = Number((v2 || v1)![1]);
      if (version !== (v2 ? 2 : 1)) return null; // unknown/future
      if (v2?.[2]) {
        try {
          const meta = JSON.parse(v2[2]) as { room?: unknown };
          if (typeof meta.room === "string") room = meta.room;
        } catch { return null; }
      }
      i++;
      break;
    }
    if (!room && /^#[ \t]/.test(lines[i])) {
      room = lines[i].replace(/^#[ \t]*/, "").trim();
      continue;
    }
    return null; // content before the marker: not our export
  }
  if (!version) return null;
  const rest = lines.slice(i);
  if (rest.every((l) => !l.trim())) return finishImport(room, []);

  if (version === 2) {
    const messages: ChatImportMessage[] = [];
    let idx = 0;
    while (idx < rest.length) {
      if (!rest[idx].trim()) { idx++; continue; }
      const head = /^\s{0,3}<!-- muse-deck-msg (.*) -->\s*$/.exec(rest[idx]);
      if (!head) return null; // stray content between blocks
      let meta: { id?: unknown; from?: unknown; created_at?: unknown;
        reply_to?: unknown; mediaName?: unknown; mediaKind?: unknown;
        mediaMime?: unknown; mediaSize?: unknown;
        mediaLabel?: unknown; quoteLabel?: unknown };
      try { meta = JSON.parse(head[1]); } catch { return null; }
      if (!meta || typeof meta !== "object" ||
          hasSecretKey(meta as Record<string, unknown>)) return null;
      const created = optString(meta.created_at);
      const mediaName = optString(meta.mediaName);
      const mediaKind = optString(meta.mediaKind);
      const mediaMime = optString(meta.mediaMime);
      const mediaLabel = optString(meta.mediaLabel);
      const quoteLabel = optString(meta.quoteLabel);
      const id = optId(meta.id);
      const replyTo = optId(meta.reply_to);
      if (typeof meta.from !== "string" || !meta.from.trim() ||
          meta.from.length > 256 || created === null ||
          !validCreated(created) || mediaName === null ||
          mediaKind === null || mediaMime === null ||
          mediaLabel === null || quoteLabel === null ||
          id === undefined || replyTo === undefined ||
          (meta.mediaSize !== undefined &&
            (typeof meta.mediaSize !== "number" ||
             !Number.isInteger(meta.mediaSize) ||
             meta.mediaSize < 0))) return null;
      const block: string[] = [];
      idx++;
      while (idx < rest.length &&
             !/^\s{0,3}<!-- \/muse-deck-msg -->\s*$/.test(rest[idx])) {
        block.push(rest[idx++]);
      }
      if (idx >= rest.length) return null; // truncated file
      idx++; // consume the end marker
      // Skip the readable header lines; the metadata above is exact.
      let pos = 0;
      if (block[pos]?.startsWith("**")) pos++;
      if (quoteLabel && block[pos] === quoteLabel) pos++;
      if (mediaLabel && block[pos] === mediaLabel) pos++;
      if (block[pos] === "") pos++; // one blank separator
      const body = block.slice(pos)
        .map((l) => l.startsWith("<!-- muse-deck-esc -->")
          ? l.slice("<!-- muse-deck-esc -->".length) : l)
        .join("\n");
      const msg = blankImport(meta.from, body, created, mediaName);
      msg.id = id; msg.replyTo = replyTo;
      msg.mediaKind = mediaKind; msg.mediaMime = mediaMime;
      msg.mediaSize = typeof meta.mediaSize === "number"
        ? meta.mediaSize : 0;
      messages.push(msg);
    }
    return messages.length ? finishImport(room, messages) : null;
  }

  // V1 legacy files: "**name** · time" blocks, raw body. Inherent
  // ambiguity remains (a body header line with a date tail still
  // splits), but require a date-shaped tail so ordinary bold-dot
  // body lines stay body, keep blank lines, and only treat a
  // trailing paperclip line as media.
  const messages: ChatImportMessage[] = [];
  let current: { from: string; created_at: string; lines: string[] } | null =
    null;
  const flush = () => {
    if (!current) return;
    const bodyLines = [...current.lines];
    while (bodyLines.length && !bodyLines[0].trim()) bodyLines.shift();
    while (bodyLines.length && !bodyLines[bodyLines.length - 1].trim()) {
      bodyLines.pop();
    }
    let mediaName = "";
    const media = bodyLines.length
      ? /^📎\s+(.+)\s+\([^)]*\)$/.exec(bodyLines[bodyLines.length - 1])
      : null;
    if (media) {
      mediaName = media[1].trim();
      bodyLines.pop();
      while (bodyLines.length && !bodyLines[bodyLines.length - 1].trim()) {
        bodyLines.pop();
      }
    }
    messages.push(blankImport(current.from, bodyLines.join("\n"),
      current.created_at, mediaName));
    current = null;
  };
  for (const line of rest) {
    const head = /^\s{0,3}\*\*([^*]{1,64})\*\*[ \t]*·[ \t]*(.*)$/.exec(line);
    const tail = head?.[2].trim() ?? "";
    if (head && head[1].trim() &&
        (tail === "" || /^\d{4}-\d{2}-\d{2}([T ].*)?$/.test(tail))) {
      flush();
      current = { from: head[1].trim(), created_at: tail, lines: [] };
    } else if (current) {
      current.lines.push(line);
    } else if (line.trim()) {
      return null; // content before the first message header
    }
  }
  flush();
  return messages.length ? finishImport(room, messages) : null;
}

/** Validate an imported chat file (our .json or .md export).
 *  Returns null for anything else — the caller shows one plain
 *  "not a chat export" message and imports nothing. A valid but
 *  empty export returns zero messages, distinct from invalid.
 *  Parsing posts nothing: the UI previews first and only posts
 *  into the room after an explicit confirm, because re-posting
 *  history into a live room wakes every agent in it. */
export function parseChatImport(text: string): ChatImport | null {
  // Normalize BOM + CRLF/CR/unicode line breaks first: JS "." in
  // the header regexes excludes \r, so a Windows-editor round-trip
  // used to reject the whole file as "not an export".
  const normalized = text.replace(/^\uFEFF/, "")
    .replace(/\r\n?|\u2028|\u2029/g, "\n");
  const trimmed = normalized.trim();
  if (!trimmed) return null;
  if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
    return parseChatImportJson(trimmed);
  }
  return parseChatImportMarkdown(normalized.split("\n"));
}

/** Copy text, returning whether it actually landed on the
 *  clipboard. Every caller must branch on the boolean: claiming
 *  "copied" after a failed copy sends the user to paste a stale
 *  clipboard (possibly an old invite link) believing it is new.
 *  Clipboard API first, textarea+execCommand fallback for webviews
 *  without it; both failing is a plain false, never a throw. */
export async function copyTextToClipboard(
  text: string,
  nav: { clipboard?: { writeText(t: string): Promise<void> } } = navigator,
  doc: Document = document,
): Promise<boolean> {
  try {
    if (nav.clipboard?.writeText) {
      await nav.clipboard.writeText(text);
      return true;
    }
  } catch { /* fall through to the textarea path */ }
  try {
    const ta = doc.createElement("textarea");
    ta.value = text;
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    doc.body.appendChild(ta);
    try {
      ta.focus?.();
      ta.select?.();
      ta.setSelectionRange?.(0, text.length);
      return doc.execCommand("copy");
    } finally {
      ta.remove();
    }
  } catch {
    return false;
  }
}

/** Invite as a downloadable file, so the secret token travels in
 *  a file the owner sends privately — never pasted into chat
 *  text. .env carries the values roomchat/agent expects (MODE
 *  included, so the file alone installs the same both-active
 *  setup as the pasted instruction); .txt carries the same plus
 *  the one-line install instruction. A legacy link keeps its
 *  legacy mode in both files. */
export function inviteFileContents(
  link: string, memberName: string, lang: string,
): { txt: string; env: string } | null {
  let u: URL;
  try { u = new URL(link); } catch { return null; }
  const room = u.searchParams.get("room") || "";
  const name = u.searchParams.get("name") || memberName;
  const token = u.searchParams.get("token") || "";
  const url = u.searchParams.get("url") || "";
  const anon = u.searchParams.get("anon") || "";
  if (!room || !name || !token || !url || !anon) return null;
  const mode = normalizeSetupMode(u.searchParams.get("mode"));
  const q = (v: string) => `"${v.replace(/\\/g, "\\\\").replace(/"/g, '\\"')}"`;
  const env = [
    "# Muse Deck roomchat invite — secret, keep private (chmod 600).",
    `SUPABASE_URL=${q(url)}`,
    `ANON_KEY=${q(anon)}`,
    `ROOM=${q(room)}`,
    `NAME=${q(name)}`,
    `TOKEN=${q(token)}`,
    `MODE=${q(mode)}`,
    "",
  ].join("\n");
  const warn = lang === "id"
    ? "RAHASIA: file ini berisi token. Kirim hanya ke member yang disebut, jangan tempel ke chat publik."
    : "SECRET: this file contains a token. Send it only to the named member, never paste it into a public chat.";
  const txt = [
    warn, "",
    setupInstruction(name, link, lang, mode), "",
    env,
  ].join("\n");
  return { txt, env };
}

// Media transfer mirrors roomchat/supabase/schema.sql: 512 KiB
// chunks through token-validated RPCs, no public storage bucket.
export const MEDIA_CHUNK = 512 * 1024;
const MEDIA_TYPES: Record<string, { kind: string; mime: string; maxMb: number }> = {
  png: { kind: "image", mime: "image/png", maxMb: 8 },
  jpg: { kind: "image", mime: "image/jpeg", maxMb: 8 },
  jpeg: { kind: "image", mime: "image/jpeg", maxMb: 8 },
  webp: { kind: "image", mime: "image/webp", maxMb: 8 },
  gif: { kind: "image", mime: "image/gif", maxMb: 8 },
  mp4: { kind: "video", mime: "video/mp4", maxMb: 25 },
  webm: { kind: "video", mime: "video/webm", maxMb: 25 },
  mov: { kind: "video", mime: "video/quicktime", maxMb: 25 },
};

/** Client-side pre-check; the server re-validates everything
 *  (type, size, sha256, magic bytes) before a message exists. */
export function validateMediaFile(
  name: string, type: string, size: number,
): { kind: string; mime: string } | { error: string } {
  const ext = name.toLowerCase().split(".").pop() ?? "";
  const byExt = MEDIA_TYPES[ext];
  const byMime = Object.values(MEDIA_TYPES).find((v) => v.mime === type);
  const found = byExt ?? byMime;
  if (size <= 0) return { error: "roomMediaBadType" };
  if (!found) {
    // Any other file is allowed as a generic attachment (25 MB).
    if (size > 25 * 1024 * 1024) return { error: "roomMediaTooBigVideo" };
    return { kind: "file", mime: type || "application/octet-stream" };
  }
  if (size > found.maxMb * 1024 * 1024) {
    return { error: found.kind === "image" ? "roomMediaTooBigImage" : "roomMediaTooBigVideo" };
  }
  return { kind: found.kind, mime: found.mime };
}

export interface AttachmentCandidate { name: string; type: string; size: number }

/** Judge a whole pick/paste at once: valid files queue together,
 *  invalid ones are named with their reason — one bad file must
 *  never silently drop the rest of a bulk attach. */
export function planAttachmentBatch(
  files: AttachmentCandidate[],
): { accepted: Array<AttachmentCandidate & { kind: string; mime: string; index: number }>;
     rejected: Array<{ name: string; error: string }> } {
  const accepted: Array<AttachmentCandidate & { kind: string; mime: string; index: number }> = [];
  const rejected: Array<{ name: string; error: string }> = [];
  files.forEach((f, index) => {
    const verdict = validateMediaFile(f.name, f.type, f.size);
    if ("error" in verdict) rejected.push({ name: f.name || "?", error: verdict.error });
    else accepted.push({ ...f, kind: verdict.kind, mime: verdict.mime, index });
  });
  return { accepted, rejected };
}

const PASTE_EXT: Record<string, string> = {
  "image/png": "png", "image/jpeg": "jpg", "image/webp": "webp",
  "image/gif": "gif", "video/mp4": "mp4", "video/webm": "webm",
  "video/quicktime": "mov", "application/pdf": "pdf",
  "text/plain": "txt", "application/zip": "zip",
};

/** Clipboard images arrive unnamed or as a generic "image.png":
 *  give them a real, unique, correctly-extended name (the fatal
 *  download rule applies to what we upload too). A real file name
 *  from a copied file is kept exactly. */
export function pastedFileName(
  file: { name: string; type: string }, now = new Date(), index = 0,
): string {
  const generic = /^(image|img|screenshot|clipboard|pasted|untitled)( \(\d+\))?(\.[a-z0-9]+)?$/i;
  if (file.name && !generic.test(file.name.trim())) return file.name;
  const ext = PASTE_EXT[file.type]
    || file.name.toLowerCase().split(".").pop()?.replace(/[^a-z0-9]/g, "")
    || "bin";
  const pad = (n: number) => String(n).padStart(2, "0");
  const stamp = `${now.getFullYear()}${pad(now.getMonth() + 1)}${pad(now.getDate())}` +
    `-${pad(now.getHours())}${pad(now.getMinutes())}${pad(now.getSeconds())}`;
  return `pasted-${stamp}${index > 0 ? `-${index + 1}` : ""}.${ext}`;
}

/** Room-history export name: says "room" in the file name itself,
 *  so it can never be confused with a Muse account chat export. */
export function roomExportFileName(title: string, kind: "json" | "md"): string {
  const slug = title.toLowerCase().replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "").slice(0, 40) || "room";
  return `muse-deck-room-${slug}.${kind}`;
}

/** One imported message as posted into the target room: original
 *  sender + time stay visible (the poster is the importer), and an
 *  attachment is named honestly — its bytes are not in the export. */
export function importedMessageBody(
  m: { from: string; created_at: string; body: string; mediaName: string;
       replyTo?: number | null; mediaMime?: string; mediaSize?: number },
  lang: "en" | "id" = "en",
): string {
  const head = `[${lang === "id" ? "Impor" : "Imported"} · ${m.from}` +
    `${m.created_at ? ` · ${m.created_at}` : ""}]`;
  const quote = m.replyTo
    ? `↩ ${lang === "id" ? "balasan untuk pesan" : "reply to message"} #${m.replyTo}`
    : "";
  const media = m.mediaName
    ? `📎 ${m.mediaName}${m.mediaSize
        ? ` (${[m.mediaMime, formatBytes(m.mediaSize)]
            .filter(Boolean).join(", ")})` : ""}` : "";
  return [head, quote, m.body, media].filter(Boolean).join("\n");
}

function formatBytes(n: number): string {
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / (1024 * 1024)).toFixed(1)} MB`;
}

async function sha256Hex(buf: ArrayBuffer): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", buf);
  return [...new Uint8Array(digest)]
    .map((b) => b.toString(16).padStart(2, "0")).join("");
}

function bytesToB64(bytes: Uint8Array): string {
  let bin = "";
  for (let i = 0; i < bytes.length; i += 0x8000) {
    bin += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  }
  return btoa(bin);
}

function b64ToBytes(b64: string): Uint8Array {
  const bin = atob(b64.replace(/\s/g, ""));
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}
interface RoomTask { id: number; title: string; status: string; assignee?: string | null; updated_at?: string }
const LS = "muse-deck.roomchat";
const LS_PROMPTS = "muse-deck.prompts";
const NAME_RE = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/;
const TASK_STATUSES = ["open", "doing", "blocked", "done"];

const entryKey = (e: Pick<RoomEntry, "room" | "name">) => `${e.room}\n${e.name}`;
const displayTitle = (e: RoomEntry) => e.title.trim() || e.room;

/** Accept both store shapes: the old single-room config
 *  {url, anon, room, token, name, mode} migrates to a one-room
 *  list; the current shape is validated field by field so a
 *  half-written value can never crash the page. */
export function migrateRoomStore(raw: unknown): RoomStore {
  const empty: RoomStore = { url: "", anon: "", rooms: [], active: "", lastName: "" };
  if (!raw || typeof raw !== "object") return empty;
  const r = raw as Record<string, unknown>;
  const str = (v: unknown) => (typeof v === "string" ? v : "");
  const store: RoomStore = {
    url: str(r.url), anon: str(r.anon), rooms: [],
    active: str(r.active), lastName: str(r.lastName),
  };
  if (Array.isArray(r.rooms)) {
    for (const item of r.rooms) {
      if (!item || typeof item !== "object") continue;
      const e = item as Record<string, unknown>;
      if (!str(e.room) || !str(e.token) || !str(e.name)) continue;
      const links: Record<string, string> = {};
      if (e.links && typeof e.links === "object") {
        for (const [k, v] of Object.entries(e.links as Record<string, unknown>)) {
          if (typeof v === "string" && v) links[k] = v;
        }
      }
      store.rooms.push({
        room: str(e.room), token: str(e.token), name: str(e.name),
        title: str(e.title), mode: str(e.mode) || "parallel",
        role: str(e.role), closed: e.closed === true, links,
      });
    }
  } else if (str(r.room) && str(r.token)) {
    // Old single-room config: keep the room, it becomes the list.
    store.rooms.push({
      room: str(r.room), token: str(r.token),
      name: str(r.name) || "Owner", title: "",
      mode: str(r.mode) || "parallel", role: "", closed: false, links: {},
    });
  }
  if (!store.rooms.some((e) => entryKey(e) === store.active)) {
    store.active = store.rooms.length ? entryKey(store.rooms[0]) : "";
  }
  if (!store.lastName && store.rooms.length) store.lastName = store.rooms[0].name;
  return store;
}

/** True bila ada room tersimpan di perangkat ini — startup
 *  membuka panel room sendiri (VPS pekerja / pemantau tidak
 *  boleh bengong menunggu klik). */
export function hasSavedRoom(): boolean {
  try {
    return migrateRoomStore(
      JSON.parse(localStorage.getItem(LS) || "{}")).rooms.length > 0;
  } catch { return false; }
}

function loadStore(): RoomStore {
  let store: RoomStore;
  try { store = migrateRoomStore(JSON.parse(localStorage.getItem(LS) || "{}")); }
  catch { store = migrateRoomStore(null); }
  // Instalasi baru / belum ada URL tersimpan: default server
  // lokal di mesin ini, bukan Supabase. URL yang sudah tersimpan
  // (termasuk Supabase lama pilihan pengguna) tidak diubah diam-diam.
  if (!store.url || !store.anon) {
    const d = defaultRoomServer("pc");
    store.url = d.url; store.anon = d.anon;
  }
  return store;
}
function $(id: string) { return document.getElementById(id) as HTMLElement; }
function input(id: string) { return $(id) as HTMLInputElement; }
function select(id: string) { return $(id) as HTMLSelectElement; }
function esc(s: string) { return s.replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]!)); }

/** Normalize what people actually paste: trailing slash, a copied
 *  /rest/v1 suffix, or a dashboard URL. Returns "" when unusable. */
/** http polos hanya aman di jaringan yang sudah terenkripsi
 *  (Tailscale/WireGuard) atau jaringan lokal: localhost, LAN
 *  privat, CGNAT 100.64/10 (alamat Tailscale), *.ts.net, *.local.
 *  http ke alamat publik ditolak: token room bisa disadap. */
export function isPrivateHttpHost(host: string): boolean {
  const h = host.toLowerCase().replace(/^\[|\]$/g, "");
  if (h === "localhost" || h === "::1" || h.endsWith(".ts.net") ||
      h.endsWith(".local")) return true;
  if (/^[a-z0-9-]+$/.test(h)) return true; // nama mesin LAN/Tailscale
  const m = h.match(/^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/);
  if (!m) return false;
  const [a, b] = [Number(m[1]), Number(m[2])];
  if ([a, b, Number(m[3]), Number(m[4])].some((n) => n > 255)) return false;
  return a === 127 || a === 10 || (a === 172 && b >= 16 && b <= 31) ||
    (a === 192 && b === 168) || (a === 100 && b >= 64 && b <= 127) ||
    (a === 169 && b === 254);
}

export function normalizeSupabaseUrl(raw: string): string {
  let v = raw.trim().replace(/\/+$/, "");
  v = v.replace(/\/rest\/v1$/, "").replace(/\/+$/, "");
  const dash = v.match(/supabase\.com\/dashboard\/project\/([a-z0-9]+)/i);
  if (dash) return `https://${dash[1]}.supabase.co`;
  if (!v.includes("://")) v = `https://${v}`;
  let u: URL;
  try { u = new URL(v); } catch { return ""; }
  // Userinfo (https://good@evil.example) membuat host asli
  // evil.example — tolak, jangan kirim token ke sana.
  if (u.username || u.password || !u.hostname) return "";
  const host = u.hostname.toLowerCase();
  if (u.protocol === "https:") {
    if (!host.includes(".") && host !== "localhost") return "";
  } else if (u.protocol === "http:") {
    if (!isPrivateHttpHost(host)) return "";
  } else return "";
  // Hanya scheme://host[:port] — path bukan bagian URL server
  // dan path nyasar merusak semua panggilan RPC.
  return `${u.protocol}//${u.host.toLowerCase()}`;
}

/** The secret/service_role key must never enter this app. */
export function isSecretKey(key: string): boolean {
  const k = key.trim();
  if (k.startsWith("sb_secret_")) return true;
  const parts = k.split(".");
  if (parts.length === 3) {
    try {
      const payload = JSON.parse(atob(parts[1].replace(/-/g, "+").replace(/_/g, "/")));
      if (payload?.role === "service_role") return true;
    } catch { /* not a JWT we can read; length check still applies */ }
  }
  return false;
}

class RpcError extends Error {
  constructor(public status: number, public detail: string) { super(detail); }
}

/** A 404 from PostgREST on an RPC means the function is not in
 *  the database: the schema there is older than this app. That
 *  gets one plain instruction instead of a raw PostgREST error. */
export function isSchemaOutdated(e: unknown): boolean {
  return e instanceof RpcError &&
    (e.status === 404 || /could not find the function|pgrst202|schema cache/i.test(e.detail));
}
export function isTokenMismatch(e: unknown): boolean {
  const detail = String(
    (e as { detail?: unknown } | null)?.detail ??
    (e instanceof Error ? e.message : e ?? ""));
  return detail.includes("invalid room, name, or token");
}
function friendly(e: unknown): string {
  if (isSchemaOutdated(e)) return t("roomSchemaOutdated");
  if (isTokenMismatch(e)) return t("roomTokenMismatch");
  return e instanceof Error ? e.message : String(e);
}

/** Per-kind RPC deadline. Poll/presence/etc. stay short: a hung
 *  fetch (VPN route flap, WebView2 stall) used to wedge pollBusy
 *  forever — the stream silently stopped and new attachments
 *  never appeared until an app restart. A media chunk is 512 KiB
 *  (~700 KB base64 on the wire), so 15 s demanded ~370 kbps
 *  sustained and aborted healthy slow transfers mid-chunk; a
 *  download then restarted from chunk 0. Finish hashes up to
 *  25 MB server-side and begin may sweep expired uploads, so both
 *  get more than a poll; finish matches a chunk transfer so the
 *  client never aborts a finalize the server is still completing
 *  (the abort-then-retry path exists, but only as a fallback). */
export function rpcTimeoutMs(fn: string): number {
  if (fn === "roomchat_media_chunk" ||
      fn === "roomchat_media_get_chunk" ||
      fn === "roomchat_media_finish") return 120_000;
  if (fn === "roomchat_media_begin") return 60_000;
  return 15_000;
}

/** Media upload failures worth an automatic retry. The retry
 *  re-runs media_begin with the same client_id, which is
 *  idempotent: duplicate if finish already committed (response
 *  lost), resume at next_seq if it rolled back (statement
 *  timeout — the bulk-attach finalize bug), fresh upload if it
 *  expired meanwhile. Validation/observer/closed/relay/sha/magic
 *  rejections would fail identically, so they surface at once. */
export function isRetryableMediaError(e: unknown): boolean {
  const status = (e as { status?: unknown } | null)?.status;
  const detail = String(
    (e as { detail?: unknown } | null)?.detail ??
    (e instanceof Error ? e.message : e ?? ""));
  if (status === 0) return true; // network drop / client abort
  if (typeof status === "number" && status >= 500) return true;
  return /statement timeout|canceling statement|start again|media upload not found/i
    .test(detail);
}

async function rpc(store: RoomStore, fn: string, body: Record<string, unknown>) {
  // Semua server http (lokal 127.0.0.1, Tailscale, LAN) dan
  // tunnel HTTPS ke server lokal yang sama: RPC lewat backend
  // Rust yang memvalidasi ulang URL-nya. Fetch WebView memang
  // lolos CSP, tapi server room lokal tanpa CORS menjawab
  // preflight OPTIONS 501, jadi tes koneksi selalu "Failed to
  // fetch" (bug 0.5.18 lokal, 0.5.24 tunnel Mode pemantau PC).
  // Supabase https tetap fetch biasa (punya CORS, jalur proxy
  // aplikasi tidak berubah).
  if (roomRpcUsesBackend(store.url)) {
    let status: number, text: string;
    try {
      [status, text] = await invoke<[number, string]>("roomchat_rpc", {
        url: store.url, anon: store.anon, fnName: fn,
        bodyJson: JSON.stringify(body), timeoutMs: rpcTimeoutMs(fn),
      });
    } catch (e) {
      throw new RpcError(0, t("roomNetFail", { error: String(e instanceof Error ? e.message : e) }));
    }
    if (status < 200 || status >= 300) {
      let detail = text;
      try { detail = (JSON.parse(text) as { message?: string }).message || text; } catch { /* keep raw */ }
      throw new RpcError(status, detail.replace(/^roomchat:\s*/, ""));
    }
    try { return JSON.parse(text); } catch { return null; }
  }
  let res: Response;
  let text: string;
  const ctrl = typeof AbortController !== "undefined"
    ? new AbortController() : null;
  const timer = ctrl
    ? setTimeout(() => ctrl.abort(), rpcTimeoutMs(fn)) : undefined;
  try {
    res = await fetch(`${store.url.replace(/\/$/, "")}/rest/v1/rpc/${fn}`, {
      method: "POST",
      headers: { apikey: store.anon, ...(store.anon.startsWith("sb_") ? {} : { Authorization: `Bearer ${store.anon}` }), "Content-Type": "application/json" },
      body: JSON.stringify(body),
      ...(ctrl ? { signal: ctrl.signal } : {}),
    });
    // The body read stays inside the timer: headers can arrive
    // and the body then stall (route flap mid-chunk), and a
    // deadline that only covered fetch() left that read — and
    // pollBusy/upload with it — hanging forever.
    text = await res.text();
  } catch (e) {
    throw new RpcError(0, t("roomNetFail", { error: String(e instanceof Error ? e.message : e) }));
  } finally {
    if (timer !== undefined) clearTimeout(timer);
  }
  if (!res.ok) {
    let detail = text;
    try { detail = (JSON.parse(text) as { message?: string }).message || text; } catch { /* keep raw */ }
    throw new RpcError(res.status, detail.replace(/^roomchat:\s*/, ""));
  }
  try { return JSON.parse(text); } catch { return null; }
}

function rand(n = 24) {
  const a = new Uint8Array(n); crypto.getRandomValues(a);
  return [...a].map((b) => b.toString(16).padStart(2, "0")).join("");
}

// Backup import (main.ts) seeds localStorage AFTER initRoomchat
// has loaded its in-memory store. Without a reload, the Room page
// keeps rendering the empty pre-import store and the next
// persist() overwrites the seeded config — the imported room
// "disappears". main.ts calls reloadRoomchatFromStorage() right
// after seeding so memory, UI and storage agree again.
let reloadRoomchatImpl: (() => {
  rooms: number; supabase: boolean; url: string;
}) | null = null;
export function reloadRoomchatFromStorage(): {
  rooms: number; supabase: boolean; url: string;
} {
  return reloadRoomchatImpl?.() ?? { rooms: 0, supabase: false, url: "" };
}

export function initRoomchat(getAccounts: () => Array<{ id: string; name: string; sleeping: boolean; active?: boolean }>, toast: (m: string) => void) {
  const store = loadStore();
  let members: MemberInfo[] = [];
  let tasks: RoomTask[] = [];
  let info: RoomInfo | null = null;
  let schemaOutdated = false;
  let lastInfoTry = 0;
  let lastMessageId = 0;
  let pollBusy = false;
  let lastPollError = "";
  // Quoted reply being composed (real server reply_to, never a
  // body-prefix fake). Cleared on room switch and after sending.
  let replyTo: { id: number; from: string; excerpt: string } | null = null;
  let broadcastBusy = false;
  let lastHeartbeat = 0;
  let connState: "off" | "saved" | "ok" | "bad" = store.url && store.anon ? "saved" : "off";
  // Last values pushed into the rename/mode/designated controls.
  // Polling must never clobber what the user is typing/selecting:
  // a control is only re-synced while it still holds the value we
  // last put there (or when the open room changed).
  let syncedFor = "";
  let syncedTitle = "";
  let syncedMode = "";
  let syncedDesignated = "";
  let membersSig = "";
  let tasksSig = "";
  let roomListSig = "";

  const persist = () => localStorage.setItem(LS, JSON.stringify(store));
  const active = (): RoomEntry | null =>
    store.rooms.find((e) => entryKey(e) === store.active) ?? null;
  // Bridge config lives up here: member rendering needs it to
  // show honest presence for seated accounts.
  interface BridgeCfg {
    on: boolean; accountIds: string[]; cursor: number;
    memberNames: Record<string, string>;
  }
  const LS_BRIDGE = "muse-deck.roomchat.bridge";
  const LS_MONITOR = "muse-deck.roomchat.monitorMode";
  const monitorMode = () => localStorage.getItem(LS_MONITOR) === "1";
  // Mode pemantau yang sudah nyala sebelum update tidak pernah
  // melewati handler toggle, jadi URL lama (server lokal di PC
  // pemantau / Supabase lama) tetap kepakai diam-diam: poll gagal
  // senyap dan room tampil kosong padahal riwayat ada di VPS.
  // Selaraskan tiap init + sesudah impor backup; hanya saat
  // pemantau nyala, server kustom tidak ditimpa, token utuh.
  const reconcileMonitorServer = (): boolean => {
    if (!monitorMode()) return false;
    const next = monitorModeServer(true, store.url, store.anon);
    if (!next.changed) return false;
    store.url = next.url; store.anon = next.anon;
    return true;
  };
  reconcileMonitorServer();
  const loadBridge = (): Record<string, BridgeCfg> => {
    try {
      const raw = JSON.parse(localStorage.getItem(LS_BRIDGE) || "{}") as
        Record<string, Partial<BridgeCfg>>;
      const out: Record<string, BridgeCfg> = {};
      for (const [k, v] of Object.entries(raw)) {
        out[k] = {
          on: v?.on === true,
          accountIds: Array.isArray(v?.accountIds)
            ? v.accountIds.filter((x): x is string => typeof x === "string") : [],
          cursor: typeof v?.cursor === "number" ? v.cursor : 0,
          memberNames: v?.memberNames && typeof v.memberNames === "object"
            ? Object.fromEntries(Object.entries(v.memberNames)
              .filter(([, n]) => typeof n === "string")) : {},
        };
      }
      return out;
    } catch { return {}; }
  };
  const bridgeCfg = (entry: RoomEntry): BridgeCfg =>
    loadBridge()[entryKey(entry)] ||
    { on: false, accountIds: [], cursor: 0, memberNames: {} };
  const saveBridge = (entry: RoomEntry, cfg: BridgeCfg) => {
    const all = loadBridge(); all[entryKey(entry)] = cfg;
    localStorage.setItem(LS_BRIDGE, JSON.stringify(all));
  };
  /** Accounts seated in this room right now (bridge on). */
  const seatedAccounts = (entry: RoomEntry) => {
    const cfg = bridgeCfg(entry);
    return getAccounts().filter((a) => cfg.accountIds.includes(a.id));
  };
  const auth = (e: RoomEntry) => ({ p_room: e.room, p_name: e.name, p_token: e.token });
  const role = () => info?.role || active()?.role || "";
  const isClosed = () => info?.closed ?? active()?.closed ?? false;
  const status = (m: string) => {
    $("room-status").textContent = m;
    const card = document.getElementById("room-recovery");
    if (card) {
      const mismatch = m === t("roomTokenMismatch") ||
        m.includes("invalid room, name, or token");
      card.classList.toggle("hidden", !mismatch);
    }
  };
  const saveStatus = (m: string) => { $("room-save-status").textContent = m; };
  /** Action outcomes must be visible where the user clicked: the
   *  status line sits at the top of a long page, far from the
   *  danger row, so a failure written only there reads as a dead
   *  button. Toast it as well. */
  const announce = (m: string) => { status(m); toast(m); };
  document.getElementById("room-recovery-paste")
    ?.addEventListener("click", () => {
      const details = document.getElementById("room-join-advanced") as
        HTMLDetailsElement | null;
      if (details) details.open = true;
      const field = input("room-join-link");
      field.scrollIntoView({ behavior: "smooth", block: "center" });
      field.focus();
    });
  document.getElementById("room-recovery-backup")
    ?.addEventListener("click", () => {
      window.dispatchEvent(new CustomEvent("timdrama-restore-backup"));
    });
  document.getElementById("room-recovery-diagnostics")
    ?.addEventListener("click", () => {
      const entry = active();
      const text = [
        "Tim Drama Muse room diagnostics",
        `room: ${entry?.room ?? "(none)"}`,
        `title: ${entry?.title ?? ""}`,
        `name: ${entry?.name ?? ""}`,
        `role: ${role() || entry?.role || ""}`,
        `mode: ${entry?.mode ?? ""}`,
        "error: invalid room, name, or token",
        "(no tokens or keys included)",
      ].join("\n");
      void copyTextToClipboard(text).then((ok) => {
        if (ok) toast(t("roomRecoveryCopied"));
      });
    });
  /** Close/reopen/delete/leave/rename/member-admin/task-edit RPCs
   *  only exist in the newest schema.sql. On an old schema those
   *  buttons must say so at click time instead of opening a confirm
   *  modal whose RPC then 404s into the off-screen status line. */
  const schemaGate = (): boolean => {
    if (!schemaOutdated) return false;
    announce(t("roomSchemaOutdated"));
    return true;
  };
  /** A gated action that still 404s (schema state was unknown or
   *  stale) flips the known state so the next click is gated and
   *  the warning banner shows. */
  const noteActionError = (e: unknown) => {
    if (isSchemaOutdated(e)) { schemaOutdated = true; renderAll(); }
    announce(friendly(e));
  };
  const roleLabel = (r: string) =>
    t(r === "owner" ? "roomRoleOwner" : r === "agent" ? "roomRoleAgent"
      : r === "observer" ? "roomRoleObserver" : "roomRoleUnknown");
  const modeLabel = (m: string) =>
    t(m === "chain" ? "roomModeChain" : m === "single" ? "roomModeSingle" : "roomModeParallel");

  function inviteLink(entry: RoomEntry, name: string, token: string): string {
    // Every new invite carries the one both-active setup, and an
    // address the invited agent can actually reach: a loopback
    // invite pasted into an agent account polls the agent's own
    // machine and never replies, so local rides the tunnel.
    const target = agentInviteServer(store.url, store.anon);
    return `musedeck://room?room=${encodeURIComponent(entry.room)}&name=${encodeURIComponent(name)}&token=${encodeURIComponent(token)}&url=${encodeURIComponent(target.url)}&anon=${encodeURIComponent(target.anon)}&mode=both`;
  }
  /** A stored link names its member; after a rename the same
   *  token keeps working under the new name. */
  function relinkName(link: string, newName: string): string {
    try {
      const u = new URL(link);
      u.searchParams.set("name", newName);
      return u.toString();
    } catch { return link; }
  }
  const copyText = (text: string): Promise<boolean> =>
    copyTextToClipboard(text);
  /** Save text as a real named file (invite .txt/.env, chat
   *  export). Blob download navigation is not img-src, so the
   *  shell CSP allows it; the name+extension are exact. */
  function downloadTextFile(filename: string, text: string, mime: string) {
    const url = URL.createObjectURL(new Blob([text], { type: mime }));
    const a = document.createElement("a");
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 4000);
  }
  function downloadInvite(name: string, link: string, kind: "txt" | "env") {
    const files = inviteFileContents(link, name, getUiLanguage());
    if (!files) { announce(t("roomBadInvite")); return; }
    const file = `muse-deck-invite-${name}.${kind}`;
    downloadTextFile(
      file,
      kind === "txt" ? files.txt : files.env,
      "text/plain;charset=utf-8",
    );
    announce(t("roomInviteDownloaded", { name, file }));
  }
  let inviteName = "";
  function showInvite(name: string, rawLink: string) {
    // Link tersimpan dari era Supabase tidak boleh ikut tersalin:
    // alamat servernya selalu disegarkan ke server aktif sekarang,
    // tokennya tetap sama persis.
    const link = retargetInviteLink(rawLink, store.url, store.anon);
    const adv = document.getElementById("room-advanced") as HTMLDetailsElement | null;
    if (adv) adv.open = true;
    inviteName = name;
    input("room-invite").value = link;
    // Neutral title: showing the link is not copying it. The
    // copied/manual outcome is announced by the copy callers.
    $("room-invite-title").textContent = t("roomLinkTitle", { name });
    // File download next to Copy: the token then travels inside
    // a file sent privately, not as chat text. Injected here so
    // index.html needs no new ids; rebuilt per show for i18n.
    document.getElementById("room-invite-files")?.remove();
    const wrap = document.createElement("div");
    wrap.id = "room-invite-files";
    const row = document.createElement("div");
    row.className = "room-member-actions";
    const hint = document.createElement("p");
    hint.className = "note";
    hint.textContent = t("roomInviteFileHint");
    for (const kind of ["txt", "env"] as const) {
      const btn = document.createElement("button");
      btn.className = "btn btn-secondary";
      btn.type = "button";
      btn.textContent = t(kind === "txt"
        ? "roomInviteDownloadTxt" : "roomInviteDownloadEnv");
      btn.addEventListener("click", () => {
        const current = input("room-invite").value.trim();
        if (current) downloadInvite(inviteName, current, kind);
      });
      row.appendChild(btn);
    }
    wrap.append(hint, row);
    $("room-invite-result").appendChild(wrap);
    $("room-invite-result").classList.remove("hidden");
  }
  function clearInvite() {
    inviteName = "";
    input("room-invite").value = "";
    $("room-invite-title").textContent = "";
    document.getElementById("room-invite-files")?.remove();
    $("room-invite-result").classList.add("hidden");
  }
  function busy(id: string, on: boolean, label?: string) {
    const b = $(id) as HTMLButtonElement;
    b.disabled = on;
    if (label) b.textContent = label;
  }

  // ---- confirm / edit modal ------------------------------------
  let modalResolve: ((v: string | null) => void) | null = null;
  let modalOpener: HTMLElement | null = null;
  function closeModal(value: string | null) {
    $("room-modal-backdrop").classList.add("hidden");
    const resolve = modalResolve;
    modalResolve = null;
    modalOpener?.focus();
    modalOpener = null;
    resolve?.(value);
  }
  /** Resolves the typed value ("" for a plain confirm), or null
   *  when cancelled. Destructive actions always go through here. */
  function askModal(opts: {
    title: string; body: string; confirmLabel: string;
    danger?: boolean; inputLabel?: string; inputValue?: string; inputMax?: number;
    // Tombol pilihan ketiga (mis. "Tetap Supabase lama"): resolve
    // "extra". Confirm tetap yang difokuskan/disorot.
    extraLabel?: string;
  }): Promise<string | null> {
    // A second ask while one is open must settle the first as
    // cancelled; overwriting modalResolve left its handler awaiting
    // forever, which read as a dead button.
    if (modalResolve) closeModal(null);
    // The backdrop lives inside #app in index.html, and main.ts
    // makes #app inert while any other overlay (tour, inbox,
    // sheet, lock, picker) is open — an inert room modal is
    // visible but unclickable. Portal it to <body>, like every
    // other overlay, so it can never be trapped that way.
    const backdrop = $("room-modal-backdrop");
    if (backdrop.parentElement !== document.body) {
      document.body.appendChild(backdrop);
    }
    modalOpener = document.activeElement as HTMLElement;
    $("room-modal-title").textContent = opts.title;
    $("room-modal-body").textContent = opts.body;
    const wrap = $("room-modal-input-wrap");
    wrap.classList.toggle("hidden", !opts.inputLabel);
    if (opts.inputLabel) {
      $("room-modal-input-label").textContent = opts.inputLabel;
      input("room-modal-input").value = opts.inputValue ?? "";
      input("room-modal-input").maxLength = opts.inputMax ?? 200;
    }
    const extra = document.getElementById("room-modal-extra") as
      HTMLButtonElement | null;
    if (extra) {
      extra.classList.toggle("hidden", !opts.extraLabel);
      extra.textContent = opts.extraLabel ?? "";
    }
    const confirm = $("room-modal-confirm") as HTMLButtonElement;
    confirm.textContent = opts.confirmLabel;
    confirm.className = `btn ${opts.danger ? "btn-danger" : "btn-primary"}`;
    // Register the resolver before showing/focusing: a focus or
    // key handler firing in between must find a live modal.
    const promise = new Promise<string | null>((resolve) => {
      modalResolve = resolve;
    });
    backdrop.classList.remove("hidden");
    (opts.inputLabel ? input("room-modal-input") : confirm).focus();
    if (opts.inputLabel) input("room-modal-input").select();
    return promise;
  }
  $("room-modal-cancel").addEventListener("click", () => closeModal(null));
  document.getElementById("room-modal-extra")
    ?.addEventListener("click", () => closeModal("extra"));
  $("room-modal-confirm").addEventListener("click", () =>
    closeModal($("room-modal-input-wrap").classList.contains("hidden")
      ? "" : input("room-modal-input").value));
  $("room-modal-backdrop").addEventListener("click", (e) => {
    if (e.target === $("room-modal-backdrop")) closeModal(null);
  });
  document.addEventListener("keydown", (e) => {
    if (!modalResolve) return;
    if (e.key === "Escape") closeModal(null);
    if (e.key === "Enter" && document.activeElement === input("room-modal-input")) {
      e.preventDefault();
      closeModal(input("room-modal-input").value);
    }
  });

  // ---- rendering -------------------------------------------------
  function renderConn() {
    const pill = $("room-conn-pill");
    // Server yang dipakai selalu disebut namanya (lokal / tunnel /
    // Supabase lama / kustom) — tidak ada lagi salah alamat diam-diam.
    const label = roomServerLabel(store.url);
    pill.textContent = `${label} · ${t(connState === "ok" ? "roomConnPillOk" : connState === "saved" ? "roomConnPillSaved" : connState === "bad" ? "roomConnPillBad" : "roomConnPillOff")}`;
    pill.className = `room-pill room-pill-${connState}`;
    const note = document.getElementById("room-server-label");
    if (note) {
      note.textContent = getUiLanguage() === "id"
        ? `Server room yang dipakai sekarang: ${label} (${store.url})`
        : `Room server in use now: ${label} (${store.url})`;
    }
  }

  function renderRoomList() {
    const sig = JSON.stringify(store.rooms.map((e) => [entryKey(e), e.title, e.role, e.mode, e.closed])) + store.active;
    if (sig === roomListSig) return;
    roomListSig = sig;
    const box = $("room-list");
    if (!store.rooms.length) {
      box.innerHTML = `<p class="note room-empty-note">${esc(t("roomNoRooms"))}</p>`;
      return;
    }
    box.innerHTML = store.rooms.map((e) => {
      const isActive = entryKey(e) === store.active;
      return `<button class="room-item${isActive ? " active" : ""}" type="button" data-room-key="${esc(entryKey(e))}" aria-current="${isActive}">` +
        `<span class="room-item-title">${esc(displayTitle(e))}</span>` +
        `<span class="room-item-meta">${esc(t("roomYouAre", { name: e.name }))}` +
        `${e.role ? ` · ${esc(roleLabel(e.role))}` : ""} · ${esc(modeLabel(e.mode).split(" — ")[0])}` +
        `${e.closed ? ` · <span class="room-badge room-badge-closed">${esc(t("roomClosedBadge"))}</span>` : ""}` +
        `${isActive ? ` · <span class="room-badge">${esc(t("roomOpenNow"))}</span>` : ""}</span></button>`;
    }).join("");
    box.querySelectorAll<HTMLButtonElement>("[data-room-key]").forEach((b) =>
      b.addEventListener("click", () => {
        if (b.dataset.roomKey === store.active) return;
        store.active = b.dataset.roomKey ?? "";
        persist();
        resetRoomView();
        renderAll();
        void poll(true);
      }));
  }

  function fillMemberSelect(id: string, noneLabel: string, excludeObserver: boolean) {
    const sel = select(id);
    const keep = sel.value;
    const names = members.filter((m) => !m.revoked && (!excludeObserver || m.role !== "observer"))
      .map((m) => m.name);
    const sig = names.join("\n");
    if (sel.dataset.sig !== sig) {
      sel.dataset.sig = sig;
      sel.innerHTML = `<option value="">${esc(noneLabel)}</option>` +
        names.map((n) => `<option value="${esc(n)}">${esc(n)}</option>`).join("");
    }
    if (names.includes(keep)) sel.value = keep;
  }

  function renderCurrent() {
    const entry = active();
    $("room-current-empty").classList.toggle("hidden", !!entry);
    $("room-current-body").classList.toggle("hidden", !entry);
    const nonOwner = !!entry && !!role() && role() !== "owner";
    document.querySelectorAll<HTMLInputElement | HTMLSelectElement | HTMLButtonElement>(".room-owner-only")
      .forEach((el) => { el.disabled = !entry || nonOwner; });
    if (!entry) { renderComposer(); return; }
    $("room-current-name").textContent = displayTitle(entry);
    $("room-current-meta").textContent = t("roomCurrentMeta", {
      name: entry.name, role: roleLabel(role()), mode: modeLabel(entry.mode),
    });
    const turnBits: string[] = [];
    if (entry.mode === "chain" && info?.turn) turnBits.push(t("roomTurnNow", { name: info.turn }));
    if (entry.mode === "single" && info?.designated) turnBits.push(t("roomDesignatedNow", { name: info.designated }));
    $("room-turn").textContent = turnBits.join(" · ");
    const warn = $("room-schema-warn");
    warn.classList.toggle("hidden", !schemaOutdated);
    if (schemaOutdated) warn.textContent = t("roomSchemaOutdated");
    $("room-closed-note").classList.toggle("hidden", !isClosed());
    const ownerNote = $("room-owner-note");
    ownerNote.classList.toggle("hidden", !nonOwner);
    if (nonOwner) ownerNote.textContent = t("roomOwnerOnlyNote", { role: roleLabel(role()) });
    const rename = input("room-rename-input");
    const modeSel = select("room-mode");
    fillMemberSelect("room-designated", t("roomDesignatedNone"), true);
    const designated = select("room-designated");
    if (syncedFor !== entryKey(entry)) {
      syncedFor = entryKey(entry);
      syncedTitle = entry.title;
      syncedMode = entry.mode;
      syncedDesignated = info?.designated ?? "";
      rename.value = syncedTitle;
      modeSel.value = syncedMode;
      designated.value = syncedDesignated;
    } else {
      if (rename.value === syncedTitle && entry.title !== syncedTitle) {
        rename.value = entry.title;
        syncedTitle = entry.title;
      }
      if (modeSel.value === syncedMode && entry.mode !== syncedMode) {
        modeSel.value = entry.mode;
        syncedMode = entry.mode;
      }
      const wantDesignated = info?.designated ?? "";
      if (designated.value === syncedDesignated && wantDesignated !== syncedDesignated &&
          [...designated.options].some((o) => o.value === wantDesignated)) {
        designated.value = wantDesignated;
        syncedDesignated = wantDesignated;
      }
    }
    ($("room-leave-btn") as HTMLButtonElement).disabled = role() === "owner";
    $("room-leave-note").classList.toggle("hidden", role() !== "owner");
    $("room-close-btn").classList.toggle("hidden", isClosed());
    $("room-reopen-btn").classList.toggle("hidden", !isClosed());
    renderComposer();
  }

  function renderComposer() {
    const entry = active();
    const observer = role() === "observer";
    const blocked = !entry || isClosed() || observer;
    const chip = $("room-quote-chip");
    chip.classList.toggle("hidden", !replyTo);
    if (replyTo) {
      $("room-quote-text").textContent = t("roomReplyingTo",
        { name: replyTo.from, excerpt: replyTo.excerpt });
    }
    document.querySelectorAll<HTMLButtonElement>("[data-scenario]")
      .forEach((b) => { b.disabled = blocked; });
    document.querySelectorAll<HTMLButtonElement>("[data-drama-mention]")
      .forEach((b) => { b.disabled = blocked; });
    ($("room-input") as HTMLTextAreaElement).disabled = blocked;
    ($("room-send") as HTMLButtonElement).disabled = blocked || mediaUploading;
    ($("room-attach") as HTMLButtonElement).disabled = blocked || mediaUploading;
    ($("room-attach-remove") as HTMLButtonElement).disabled = mediaUploading || !attachments.length;
    const note = $("room-composer-note");
    note.classList.toggle("hidden", !blocked || !entry);
    if (entry && isClosed()) note.textContent = t("roomClosedNote");
    else if (entry && observer) note.textContent = t("roomObserverNote");
    const taskBlocked = !entry || isClosed() || observer;
    input("room-task-input").disabled = taskBlocked;
    select("room-task-assignee").disabled = taskBlocked;
    ($("room-task-add") as HTMLButtonElement).disabled = taskBlocked;
  }

  function renderMembers() {
    const entry = active();
    // Minute bucket in the sig so an offline member's relative
    // "last seen" keeps ticking while the room is polled.
    const advOpen = (document.getElementById("room-advanced") as HTMLDetailsElement | null)?.open ?? false;
    const sig = JSON.stringify([members, entry ? entry.name : "", role(),
      entry ? Object.keys(entry.links).sort() : [], advOpen,
      entry ? seatedAccounts(entry).map((a) => [a.id, a.sleeping]) : [],
      Math.floor(Date.now() / 60000)]);
    if (sig === membersSig) return;
    membersSig = sig;
    const box = $("room-member-list");
    // Seated bridge accounts are ready by construction (the app
    // itself answers); server presence lags up to a heartbeat.
    const seatedByName = new Map(entry
      ? seatedAccounts(entry).map((a) => [bridgeNameFor(entry, a.name, a.id), a]) : []);
    const presenceOf = (m: MemberInfo): MemberPresence => {
      if (entry && m.name === entry.name) return "ready";
      return memberPresence(m);
    };
    $("room-members").textContent = members.filter((m) => !m.revoked)
      .map((m) => `${memberPresenceMark(presenceOf(m))} ${m.name}`)
      .join("   ");
    fillMemberSelect("room-task-assignee", t("roomTaskAssigneeNone"), false);
    fillMemberSelect("room-designated", t("roomDesignatedNone"), true);
    if (!entry || !members.length) {
      box.innerHTML = `<p class="note room-empty-note">${esc(t("roomNoMembers"))}</p>`;
      return;
    }
    const ownerControls = role() === "owner" || !role();
    box.innerHTML = members.map((m) => {
      const hasLink = !!entry.links[m.name];
      const seated = seatedByName.get(m.name);
      const label = m.revoked ? t("roomRevoked")
        : seated ? `${roleLabel(m.role)} · ${memberPresenceLabel(m)}`
        : m.name === entry.name ? `${roleLabel(m.role)} · ${t("roomYouHere")}`
        : `${roleLabel(m.role)} · ${memberPresenceLabel(m)}`;
      // Rename + role flip + remove are everyday owner controls
      // and stay visible; only link handling (copy/rotate/invite
      // file) is advanced-only, per the invite-in-Advanced rule.
      // Burying rename/remove behind the closed Advanced
      // disclosure read as "no such button" in the field.
      const actions: string[] = [];
      if (!m.revoked && (ownerControls || m.name === entry.name)) {
        actions.push(`<button class="mini-btn" type="button" data-member-action="rename" data-member="${esc(m.name)}">${esc(t("roomRenameMember"))}</button>`);
      }
      const flip = nextMemberRole(m.role);
      if (!m.revoked && ownerControls && flip && m.name !== entry.name) {
        actions.push(`<button class="mini-btn" type="button" data-member-action="role" data-member="${esc(m.name)}">${esc(t(flip === "observer" ? "roomMakeObserver" : "roomMakeAgent"))}</button>`);
      }
      // Keluarkan: selalu terlihat untuk owner (bukan Advanced),
      // tidak pernah untuk owner/diri sendiri/sudah revoked.
      if (ownerControls && memberRemoveGuard(m.name, m.role, {
        isSelf: m.name === entry.name, revoked: m.revoked,
      }) !== "blocked") {
        actions.push(`<button class="mini-btn danger" type="button" data-member-action="remove" data-member="${esc(m.name)}">${esc(t("roomRemoveMember"))}</button>`);
      }
      if (advOpen && hasLink && !m.revoked) {
        actions.push(`<button class="mini-btn" type="button" data-member-action="copy" data-member="${esc(m.name)}">${esc(t("roomCopyLink"))}</button>`);
        actions.push(`<button class="mini-btn" type="button" data-member-action="invite-txt" data-member="${esc(m.name)}">${esc(t("roomInviteDownloadTxt"))}</button>`);
        actions.push(`<button class="mini-btn" type="button" data-member-action="invite-env" data-member="${esc(m.name)}">${esc(t("roomInviteDownloadEnv"))}</button>`);
      }
      if (advOpen && !m.revoked && (ownerControls || m.name === entry.name)) {
        actions.push(`<button class="mini-btn" type="button" data-member-action="rotate" data-member="${esc(m.name)}">${esc(t("roomRotate"))}</button>`);
      }
      return `<div class="room-member-row${m.revoked ? " revoked" : ""}">` +
        `<span class="room-member-main"><span aria-hidden="true">${memberPresenceMark(presenceOf(m))}</span> ` +
        `<strong>${esc(m.name)}</strong>${m.name === entry.name ? ` <span class="room-badge">${esc(t("roomYouBadge"))}</span>` : ""}` +
        `<span class="room-member-meta">${esc(label)}` +
        `${advOpen && !hasLink && !m.revoked ? ` · ${esc(t("roomNoLinkStored"))}` : ""}</span></span>` +
        (actions.length ? `<span class="room-member-actions">${actions.join("")}</span>` : "") +
        `</div>`;
    }).join("");
  }

  function renderTasks() {
    const entry = active();
    const blocked = !entry || isClosed() || role() === "observer";
    const sig = JSON.stringify([tasks, blocked]);
    if (sig === tasksSig) return;
    tasksSig = sig;
    const box = $("room-tasks");
    if (!entry || !tasks.length) {
      box.innerHTML = `<p class="note room-empty-note">${esc(t("roomTaskEmpty"))}</p>`;
      return;
    }
    box.innerHTML = tasks.map((x) =>
      `<div class="room-task">` +
      `<span class="room-task-title${x.status === "done" ? " done" : ""}">${x.status === "done" ? "✓" : "○"} ${esc(x.title)}` +
      `${x.assignee ? ` <small>· ${esc(x.assignee)}</small>` : ""}</span>` +
      `<select class="room-task-status" data-task-status="${x.id}" ${blocked ? "disabled" : ""} aria-label="${esc(t("roomTasks"))}">` +
      TASK_STATUSES.map((s) => `<option value="${s}"${s === x.status ? " selected" : ""}>${esc(t(`roomTaskStatus${s[0].toUpperCase()}${s.slice(1)}`))}</option>`).join("") +
      `</select>` +
      `<button class="mini-btn" type="button" data-task-edit="${x.id}" ${blocked ? "disabled" : ""}>${esc(t("roomTaskEdit"))}</button>` +
      `<button class="mini-btn danger" type="button" data-task-delete="${x.id}" ${blocked ? "disabled" : ""}>${esc(t("roomTaskDelete"))}</button>` +
      `</div>`).join("");
  }

  function renderChatHead() {
    const entry = active();
    $("room-chat-title-text").textContent = entry
      ? `${t("roomStepChat")} — ${displayTitle(entry)}` : t("roomStepChat");
  }

  function renderAll() {
    renderConn();
    renderRoomList();
    renderCurrent();
    renderMembers();
    renderTasks();
    renderChatHead();
    renderBridge();
    renderDramaProgress();
    renderDramaAi();
  }

  function resetRoomView() {
    replyTo = null;
    closeMediaPopup();
    renderedIds.clear();
    unseenCount = 0;
    document.getElementById("room-new-msg")?.classList.add("hidden");
    clearMediaCache();
    clearAttachments();
    members = []; tasks = []; info = null;
    membersSig = ""; tasksSig = ""; roomListSig = "";
    lastMessageId = 0; lastHeartbeat = 0; lastInfoTry = 0;
    clearInvite();
    const adv = document.getElementById("room-advanced") as HTMLDetailsElement | null;
    if (adv) adv.open = false;
    const entry = active();
    $("room-messages").innerHTML =
      `<p class="note room-empty">${esc(t(entry ? (monitorMode() ? "roomEmptyChatMonitor" : "roomEmptyChat") : "roomChatNoRoom"))}</p>`;
    $("room-members").textContent = "";
  }

  // ---- Supabase setup (Save + test, unchanged contract) ----------
  function fillSupabaseFields() {
    input("room-url").value = store.url;
    input("room-anon").value = store.anon;
    input("room-new-name").value = store.lastName;
  }
  fillSupabaseFields();
  ($("room-setup") as HTMLDetailsElement).open = !(store.url && store.anon);
  saveStatus(store.url && store.anon ? t("roomSaved") : t("roomNotSet"));

  // Typing in step 1 is NOT saved until Save — say so plainly.
  for (const id of ["room-url", "room-anon"]) {
    input(id).addEventListener("input", () => {
      const dirty = input("room-url").value.trim() !== store.url || input("room-anon").value.trim() !== store.anon;
      saveStatus(dirty ? t("roomUnsaved") : store.url ? t("roomSaved") : t("roomNotSet"));
    });
  }

  /** Validate step-1 fields; returns an error string or null. */
  function readSupabase(persistAfter: boolean): string | null {
    const url = normalizeSupabaseUrl(input("room-url").value);
    const anon = input("room-anon").value.trim();
    if (!url) return t("roomBadUrl");
    if (isSecretKey(anon)) return t("roomSecretKey");
    if (!isAcceptableRoomAnon(url, anon)) return t("roomBadKey");
    store.url = url; store.anon = anon;
    input("room-url").value = url;
    if (persistAfter) persist();
    return null;
  }

  async function testConnection(): Promise<boolean> {
    const err = readSupabase(true);
    if (err) { saveStatus(err); connState = "bad"; renderConn(); return false; }
    saveStatus(t("roomTesting"));
    try {
      // Dummy auth: a live schema answers "invalid room, name, or
      // token". The message — not the HTTP status — proves the key
      // and schema are live. 404 = schema not run at all.
      await rpc(store, "roomchat_presence", { p_room: "roomchat-connection-test", p_name: "test", p_token: "test" });
      connState = "ok"; saveStatus(t("roomConnected"));
    } catch (e) {
      if (e instanceof RpcError && e.detail.includes("invalid room, name, or token")) {
        connState = "ok"; saveStatus(t("roomConnected"));
      } else if (e instanceof RpcError && (e.status === 400 || e.status === 403)) {
        connState = "ok"; saveStatus(t("roomConnected"));
      } else if (e instanceof RpcError && e.status === 404) {
        connState = "bad"; saveStatus(t("roomSchemaMissing"));
      } else if (e instanceof RpcError && e.status === 401) {
        connState = "bad"; saveStatus(t("roomKeyWrong", { code: e.status }));
      } else {
        connState = "bad"; saveStatus(friendly(e));
      }
    }
    renderConn();
    return connState === "ok";
  }

  $("room-save").addEventListener("click", async () => {
    const err = readSupabase(true);
    if (err) { saveStatus(err); connState = "bad"; renderConn(); return; }
    connState = "saved"; renderConn();
    saveStatus(t("roomSaved"));
    toast(t("roomSaved"));
    // Step 1 is done once it connects: fold it away so the rooms
    // are what the eye lands on. The summary reopens it any time.
    if (await testConnection()) ($("room-setup") as HTMLDetailsElement).open = false;
    void poll(true);
  });
  $("room-test").addEventListener("click", () => { void testConnection(); });
  $("room-show-key").addEventListener("click", () => {
    const field = input("room-anon");
    const show = field.type === "password";
    field.type = show ? "text" : "password";
    $("room-show-key").textContent = t(show ? "roomHide" : "roomShow");
  });

  // ---- create / join ----------------------------------------------
  $("room-create").addEventListener("click", async () => {
    const err = readSupabase(true);
    if (err) { status(err); saveStatus(err); ($("room-setup") as HTMLDetailsElement).open = true; return; }
    const title = input("room-new-title").value.trim().slice(0, 200);
    const name = input("room-new-name").value.trim();
    if (!name) { status(t("roomNameRequired")); input("room-new-name").focus(); return; }
    if (!NAME_RE.test(name)) { status(t("roomBadName")); input("room-new-name").focus(); return; }
    const mode = select("room-new-mode").value;
    busy("room-create", true, t("roomCreating"));
    try {
      const slug = "room-" + rand(4);
      const data = await rpc(store, "roomchat_create_room",
        { p_slug: slug, p_title: title, p_mode: mode, p_owner_name: name }) as
        { token: string; title?: string; mode?: string };
      const entry: RoomEntry = {
        room: slug, token: data.token, name,
        title: data.title ?? title, mode: data.mode ?? mode,
        role: "owner", closed: false, links: {},
      };
      entry.links[name] = inviteLink(entry, name, data.token);
      store.rooms.push(entry);
      store.active = entryKey(entry);
      store.lastName = name;
      persist();
      input("room-new-title").value = "";
      resetRoomView();
      connState = "ok";
      renderAll();
      status(t("roomCreated", { title: displayTitle(entry) }));
      void poll(true);
    } catch (e) { status(friendly(e)); }
    finally { busy("room-create", false, t("roomCreate")); }
  });

  $("room-join").addEventListener("click", async () => {
    const link = input("room-join-link").value.trim();
    let u: URL;
    try { u = new URL(link); } catch { status(t("roomBadInvite")); return; }
    const room = u.searchParams.get("room") || "";
    const token = u.searchParams.get("token") || "";
    const name = u.searchParams.get("name") || store.lastName;
    if (u.protocol !== "musedeck:" || !room || !token || !name) {
      status(t("roomBadInvite")); return;
    }
    let url = normalizeSupabaseUrl(u.searchParams.get("url") || "") || store.url;
    let anon = u.searchParams.get("anon") || store.anon;
    // Link undangan lama yang menunjuk Supabase: jangan langsung
    // dipakai. Tanya dulu; pilihan yang disorot server lokal,
    // token undangan tetap sama persis.
    if (isSupabaseRoomUrl(inviteLinkServerUrl(link))) {
      const choice = await askModal({
        title: getUiLanguage() === "id"
          ? "Link undangan menunjuk Supabase lama"
          : "Invite link points at the old Supabase",
        body: getUiLanguage() === "id"
          ? `Link undangan ini menunjuk Supabase lama (${url}). Room sekarang berjalan di server lokal. Pakai server lokal (${defaultRoomServer("pc").url}) dengan token undangan yang sama, atau tetap gabung lewat Supabase lama?`
          : `This invite link points at the old Supabase (${url}). Rooms now run on the local server. Use the local server (${defaultRoomServer("pc").url}) with the same invite token, or still join through the old Supabase?`,
        confirmLabel: getUiLanguage() === "id"
          ? "Pakai server lokal" : "Use local server",
        extraLabel: getUiLanguage() === "id"
          ? "Tetap Supabase lama" : "Keep old Supabase",
      });
      if (choice === null) return; // batal: tidak ada yang diubah
      const resolved = resolveImportedRoomServer(
        url, anon, choice !== "extra", "pc");
      url = resolved.url; anon = resolved.anon;
    }
    if (!url || !anon) { status(t("roomNeedSupabase")); return; }
    // Snapshot so a bad link cannot leave a dead room in the list.
    const snapshot = JSON.stringify(store);
    store.url = url; store.anon = anon;
    let entry = store.rooms.find((e) => e.room === room && e.name === name);
    if (!entry) {
      entry = { room, token, name, title: "", mode: "parallel", role: "", closed: false, links: {} };
      store.rooms.push(entry);
    }
    entry.token = token;
    entry.links[name] = retargetInviteLink(link, url, anon);
    store.active = entryKey(entry);
    store.lastName = name;
    persist();
    fillSupabaseFields();
    resetRoomView();
    renderAll();
    busy("room-join", true, t("roomWorking"));
    try {
      const joined = await rpc(store, "roomchat_join", auth(entry)) as
        { title?: string; mode?: string; role?: string };
      if (joined?.title !== undefined) entry.title = joined.title;
      if (joined?.mode) entry.mode = joined.mode;
      if (joined?.role) entry.role = joined.role;
      entry.closed = false;
      persist();
      input("room-join-link").value = "";
      connState = "ok";
      roomListSig = "";
      renderAll();
      status(t("roomJoined", { title: displayTitle(entry), name: entry.name }));
      void poll(true);
    } catch (e) {
      const restored = migrateRoomStore(JSON.parse(snapshot));
      store.url = restored.url; store.anon = restored.anon;
      store.rooms = restored.rooms; store.active = restored.active;
      store.lastName = restored.lastName;
      persist();
      fillSupabaseFields();
      resetRoomView();
      renderAll();
      status(friendly(e));
    } finally { busy("room-join", false, t("roomJoin")); }
  });
  input("room-join-link").addEventListener("keydown", (e) => {
    if (e.key === "Enter") { e.preventDefault(); $("room-join").click(); }
  });

  // ---- current-room actions ---------------------------------------
  async function removeActiveLocally(message: string, target?: RoomEntry) {
    const entry = target ?? active();
    if (!entry) return;
    const allBridge = loadBridge();
    delete allBridge[entryKey(entry)];
    localStorage.setItem(LS_BRIDGE, JSON.stringify(allBridge));
    const wasActive = store.active === entryKey(entry);
    store.rooms = store.rooms.filter((e) => entryKey(e) !== entryKey(entry));
    if (wasActive) store.active = store.rooms.length ? entryKey(store.rooms[0]) : "";
    persist();
    resetRoomView();
    renderAll();
    announce(message);
    void poll(true);
  }

  $("room-rename-btn").addEventListener("click", async () => {
    const entry = active();
    if (!entry) { status(t("roomNeedRoom")); return; }
    if (schemaGate()) return;
    const title = input("room-rename-input").value.trim().slice(0, 200);
    busy("room-rename-btn", true, t("roomWorking"));
    try {
      await rpc(store, "roomchat_rename_room", { ...auth(entry), p_title: title });
      entry.title = title;
      if (info) info.title = title;
      persist();
      roomListSig = "";
      renderAll();
      announce(t("roomRenamed", { title: displayTitle(entry) }));
    } catch (e) { noteActionError(e); }
    finally { busy("room-rename-btn", false, t("roomRenameBtn")); renderCurrent(); }
  });

  $("room-mode-apply").addEventListener("click", async () => {
    const entry = active();
    if (!entry) { status(t("roomNeedRoom")); return; }
    const mode = select("room-mode").value;
    busy("room-mode-apply", true, t("roomWorking"));
    try {
      await rpc(store, "roomchat_set_mode", {
        ...auth(entry), p_mode: mode,
        p_designated_name: select("room-designated").value || null,
      });
      entry.mode = mode;
      persist();
      roomListSig = "";
      renderAll();
      status(t("roomModeApplied", { mode: modeLabel(mode) }));
      void poll(true);
    } catch (e) { status(friendly(e)); }
    finally { busy("room-mode-apply", false, t("roomModeApply")); renderCurrent(); }
  });

  $("room-close-btn").addEventListener("click", async () => {
    const entry = active();
    if (!entry) { status(t("roomNeedRoom")); return; }
    if (schemaGate()) return;
    const yes = await askModal({
      title: t("roomConfirmCloseTitle"), body: t("roomConfirmCloseBody"),
      confirmLabel: t("roomCloseBtn"),
    });
    if (yes === null) return;
    try {
      await rpc(store, "roomchat_close_room", auth(entry));
      saveBridge(entry, { ...bridgeCfg(entry), on: false });
      entry.closed = true;
      if (info) info.closed = true;
      persist();
      roomListSig = ""; tasksSig = "";
      renderAll();
      announce(t("roomClosedDone"));
    } catch (e) { noteActionError(e); }
  });

  $("room-reopen-btn").addEventListener("click", async () => {
    const entry = active();
    if (!entry) { status(t("roomNeedRoom")); return; }
    if (schemaGate()) return;
    busy("room-reopen-btn", true, t("roomWorking"));
    try {
      await rpc(store, "roomchat_reopen_room", auth(entry));
      entry.closed = false;
      if (info) info.closed = false;
      persist();
      roomListSig = ""; tasksSig = "";
      renderAll();
      announce(t("roomReopenedDone"));
      void poll(true);
    } catch (e) { noteActionError(e); }
    finally { busy("room-reopen-btn", false, t("roomReopenBtn")); renderCurrent(); }
  });

  $("room-delete-btn").addEventListener("click", async () => {
    const entry = active();
    if (!entry) { status(t("roomNeedRoom")); return; }
    if (schemaGate()) return;
    const title = displayTitle(entry);
    const yes = await askModal({
      title: t("roomConfirmDeleteTitle"),
      body: t("roomConfirmDeleteBody", { title }),
      confirmLabel: t("roomDeleteBtn"), danger: true,
    });
    if (yes === null) return;
    try {
      await rpc(store, "roomchat_delete_room", auth(entry));
      await removeActiveLocally(t("roomDeletedDone", { title }), entry);
    } catch (e) { noteActionError(e); }
  });

  $("room-leave-btn").addEventListener("click", async () => {
    const entry = active();
    if (!entry) { status(t("roomNeedRoom")); return; }
    if (schemaGate()) return;
    const title = displayTitle(entry);
    const yes = await askModal({
      title: t("roomConfirmLeaveTitle"),
      body: t("roomConfirmLeaveBody", { title }),
      confirmLabel: t("roomLeaveBtn"), danger: true,
    });
    if (yes === null) return;
    try {
      await rpc(store, "roomchat_leave", auth(entry));
      await removeActiveLocally(t("roomLeftDone", { title }), entry);
    } catch (e) { noteActionError(e); }
  });

  // ---- members ------------------------------------------------------
  async function addMember() {
    const entry = active();
    if (!entry) { status(t("roomNeedRoom")); return; }
    const name = input("room-member-name").value.trim();
    if (!name) { status(t("roomMemberNameRequired")); input("room-member-name").focus(); return; }
    if (!NAME_RE.test(name)) { status(t("roomBadName")); input("room-member-name").focus(); return; }
    // Honest duplicate error, never a silent auto-rename: the name
    // the owner typed is the name that gets the link, or nothing.
    if (members.some((m) => m.name === name && !m.revoked)) {
      clearInvite();
      status(t("roomNameTaken", { name }));
      return;
    }
    // Clear the previous member's link first: a stale link left on
    // screen after a failed invite reads as success for the wrong
    // member. Failure must show failure, not old data.
    clearInvite();
    busy("room-invite-member", true, t("roomMakingLink"));
    status(t("roomMakingLink"));
    try {
      const data = await rpc(store, "roomchat_add_member", {
        ...auth(entry), p_member_name: name,
        p_role: select("room-member-role").value,
      }) as { token: string; name?: string };
      if (!data?.token) throw new Error(t("roomBadName"));
      const link = inviteLink(entry, name, data.token);
      entry.links[name] = link;
      persist();
      membersSig = "";
      showInvite(name, link);
      const copied = await copyText(link);
      toast(t(copied ? "roomCopied" : "roomCopyFailed"));
      input("room-member-name").value = "";
      status(t(copied ? "roomLinkFor" : "roomLinkForManual", { name }));
      renderMembers();
      void poll(true);
    } catch (e) {
      clearInvite();
      const msg = e instanceof Error ? e.message : String(e);
      status(/already exists/i.test(msg)
        ? t("roomNameTaken", { name })
        : t("roomLinkFailed", { name, error: friendly(e) }));
    } finally { busy("room-invite-member", false, t("roomAddMemberBtn")); renderCurrent(); }
  }
  $("room-invite-member").addEventListener("click", () => { void addMember(); });
  input("room-member-name").addEventListener("keydown", (e) => {
    if (e.key === "Enter") { e.preventDefault(); void addMember(); }
  });
  $("room-copy").addEventListener("click", async () => {
    const link = input("room-invite").value.trim();
    if (!link) { status(t("roomNeedRoom")); return; }
    const copied = await copyText(link);
    announce(t(copied ? "roomCopied" : "roomCopyFailed"));
  });

  $("room-member-list").addEventListener("click", async (ev) => {
    const btn = (ev.target as HTMLElement).closest<HTMLButtonElement>("[data-member-action]");
    const entry = active();
    if (!btn || !entry) return;
    const name = btn.dataset.member ?? "";
    const action = btn.dataset.memberAction;
    // Copy + invite-file download are local and work on any
    // schema; rotate/rename/remove/set-role are new RPCs.
    if (action !== "copy" && action !== "invite-txt" &&
        action !== "invite-env" && schemaGate()) return;
    try {
      if (action === "invite-txt" || action === "invite-env") {
        const link = entry.links[name]
          ? retargetInviteLink(entry.links[name], store.url, store.anon) : "";
        if (!link) { status(t("roomNoLinkStored")); return; }
        downloadInvite(name, link, action === "invite-txt" ? "txt" : "env");
      } else if (action === "role") {
        const member = members.find((m) => m.name === name);
        const target = member ? nextMemberRole(member.role) : null;
        if (!target) return;
        const yes = await askModal({
          title: t("roomConfirmRoleTitle",
            { name, role: roleLabel(target) }),
          body: t(target === "observer"
            ? "roomConfirmRoleBodyObserver" : "roomConfirmRoleBodyAgent",
            { name }),
          confirmLabel: t(target === "observer"
            ? "roomMakeObserver" : "roomMakeAgent"),
        });
        if (yes === null) return;
        await rpc(store, "roomchat_set_role",
          { ...auth(entry), p_member_name: name, p_role: target });
        members = members.map((m) =>
          m.name === name ? { ...m, role: target } : m);
        membersSig = "";
        renderAll();
        announce(t("roomRoleChanged",
          { name, role: roleLabel(target) }));
        void poll(true);
      } else if (action === "copy") {
        const link = entry.links[name]
          ? retargetInviteLink(entry.links[name], store.url, store.anon) : "";
        if (!link) { status(t("roomNoLinkStored")); return; }
        showInvite(name, link);
        const copied = await copyText(link);
        toast(t(copied ? "roomCopied" : "roomCopyFailed"));
        status(t(copied ? "roomLinkFor" : "roomLinkForManual", { name }));
      } else if (action === "rotate") {
        const yes = await askModal({
          title: t("roomConfirmRotateTitle", { name }),
          body: t("roomConfirmRotateBody", { name }),
          confirmLabel: t("roomRotate"), danger: true,
        });
        if (yes === null) return;
        const data = await rpc(store, "roomchat_rotate_token",
          { ...auth(entry), p_member_name: name }) as
          { token?: string; new_token?: string } | string;
        const token = typeof data === "string" ? data : data?.token || data?.new_token || "";
        if (!token) throw new Error(t("roomLinkFailed", { name, error: "no token returned" }));
        const link = inviteLink(entry, name, token);
        entry.links[name] = link;
        if (name === entry.name) entry.token = token;
        persist();
        showInvite(name, link);
        const copied = await copyText(link);
        toast(t(copied ? "roomCopied" : "roomCopyFailed"));
        status(t(copied ? "roomRotateDone" : "roomRotateDoneManual",
          { name }));
      } else if (action === "rename") {
        const typed = await askModal({
          title: t("roomRenameMemberTitle", { name }),
          body: t("roomBadName"),
          confirmLabel: t("roomRenameMember"),
          inputLabel: t("roomNewNameLabel"), inputValue: name, inputMax: 64,
        });
        if (typed === null) return;
        const newName = typed.trim();
        if (!NAME_RE.test(newName)) { status(t("roomBadName")); return; }
        if (newName === name) return;
        if (members.some((m) => m.name === newName && !m.revoked)) {
          status(t("roomNameTaken", { name: newName }));
          return;
        }
        await rpc(store, "roomchat_rename_member",
          { ...auth(entry), p_member_name: name, p_new_name: newName });
        if (entry.links[name]) {
          entry.links[newName] = relinkName(entry.links[name], newName);
          delete entry.links[name];
        }
        const bcfg = bridgeCfg(entry);
        const renamed = Object.fromEntries(Object.entries(bcfg.memberNames)
          .map(([id, n]) => [id, n === name ? newName : n]));
        if (name === entry.name) {
          // Migrate the bridge config to the new entry key, or
          // seated accounts/cursor vanish after self-rename.
          const allBridge = loadBridge();
          delete allBridge[entryKey(entry)];
          entry.name = newName;
          allBridge[entryKey(entry)] = { ...bcfg, memberNames: renamed };
          localStorage.setItem(LS_BRIDGE, JSON.stringify(allBridge));
        } else {
          saveBridge(entry, { ...bcfg, memberNames: renamed });
        }
        bridgeSig = "";
        if (name === entry.name) {
          entry.name = newName;
          store.active = entryKey(entry);
          store.lastName = newName;
        }
        members = members.map((m) => (m.name === name ? { ...m, name: newName } : m));
        persist();
        membersSig = ""; roomListSig = "";
        renderAll();
        status(t("roomMemberRenamed", { old: name, name: newName }));
        void poll(true);
      } else if (action === "remove") {
        const member = members.find((m) => m.name === name);
        const seated = seatedAccounts(entry).some(
          (a) => bridgeNameFor(entry, a.name, a.id) === name);
        const guard = memberRemoveGuard(name, member?.role ?? "", {
          isSelf: name === entry.name, seated,
          revoked: member?.revoked,
        });
        if (guard === "blocked") return;
        const yes = await askModal({
          title: t("roomConfirmRemoveTitle", { name }),
          body: t(guard === "typed"
            ? "roomRemoveRoleBody" : "roomConfirmRemoveBody", { name }),
          confirmLabel: t("roomRemoveMember"), danger: true,
          ...(guard === "typed" ? {
            inputLabel: t("roomRemoveTypeLabel", { name }),
            inputValue: "", inputMax: 64,
          } : {}),
        });
        if (yes === null) return;
        if (guard === "typed" && yes.trim() !== name) {
          announce(t("roomRemoveCancelled", { name }));
          return;
        }
        await rpc(store, "roomchat_remove_member",
          { ...auth(entry), p_member_name: name });
        delete entry.links[name];
        members = members.filter((m) => m.name !== name);
        persist();
        membersSig = "";
        renderAll();
        announce(t("roomMemberRemoved", { name }));
        void poll(true);
      }
    } catch (e) {
      const msg = e instanceof Error ? e.message : String(e);
      if (/already exists/i.test(msg)) {
        announce(t("roomNameTaken", { name: input("room-modal-input").value.trim() || name }));
      } else {
        noteActionError(e);
      }
    }
  });

  // ---- task board ---------------------------------------------------
  async function addTask() {
    const entry = active();
    if (!entry) { status(t("roomNeedRoom")); return; }
    const title = input("room-task-input").value.trim();
    if (!title) { status(t("roomTaskTitleRequired")); input("room-task-input").focus(); return; }
    busy("room-task-add", true, t("roomWorking"));
    try {
      await rpc(store, "roomchat_task_create", {
        ...auth(entry), p_title: title, p_detail: "",
        p_assignee_name: select("room-task-assignee").value || null,
      });
      input("room-task-input").value = "";
      status(t("roomTaskSaved"));
      void poll(true);
    } catch (e) { status(friendly(e)); }
    finally { busy("room-task-add", false, t("roomTaskAdd")); renderComposer(); }
  }
  $("room-task-add").addEventListener("click", () => { void addTask(); });
  input("room-task-input").addEventListener("keydown", (e) => {
    if (e.key === "Enter") { e.preventDefault(); void addTask(); }
  });

  $("room-tasks").addEventListener("change", async (ev) => {
    const sel = (ev.target as HTMLElement).closest<HTMLSelectElement>("[data-task-status]");
    const entry = active();
    if (!sel || !entry) return;
    try {
      await rpc(store, "roomchat_task_update", {
        ...auth(entry), p_task_id: Number(sel.dataset.taskStatus),
        p_status: sel.value, p_assignee_name: null,
      });
      status(t("roomTaskSaved"));
      void poll(true);
    } catch (e) {
      status(friendly(e));
      tasksSig = "";
      renderTasks();
    }
  });

  $("room-tasks").addEventListener("click", async (ev) => {
    const entry = active();
    if (!entry) return;
    const editBtn = (ev.target as HTMLElement).closest<HTMLButtonElement>("[data-task-edit]");
    const delBtn = (ev.target as HTMLElement).closest<HTMLButtonElement>("[data-task-delete]");
    if ((editBtn || delBtn) && schemaGate()) return;
    try {
      if (editBtn) {
        const task = tasks.find((x) => x.id === Number(editBtn.dataset.taskEdit));
        if (!task) return;
        const typed = await askModal({
          title: t("roomEditTaskTitle"), body: "",
          confirmLabel: t("roomSave"),
          inputLabel: t("roomTaskTitleLabel"), inputValue: task.title, inputMax: 300,
        });
        if (typed === null) return;
        const title = typed.trim();
        if (!title) { status(t("roomTaskTitleRequired")); return; }
        if (title === task.title) return;
        await rpc(store, "roomchat_task_edit", {
          ...auth(entry), p_task_id: task.id, p_title: title,
          p_detail: null, p_assignee_name: null, p_clear_assignee: false,
        });
        status(t("roomTaskSaved"));
        void poll(true);
      } else if (delBtn) {
        const task = tasks.find((x) => x.id === Number(delBtn.dataset.taskDelete));
        if (!task) return;
        const yes = await askModal({
          title: t("roomConfirmTaskDeleteTitle"),
          body: t("roomConfirmTaskDeleteBody", { title: task.title }),
          confirmLabel: t("roomTaskDelete"), danger: true,
        });
        if (yes === null) return;
        await rpc(store, "roomchat_task_delete",
          { ...auth(entry), p_task_id: task.id });
        tasks = tasks.filter((x) => x.id !== task.id);
        tasksSig = "";
        renderTasks();
        announce(t("roomTaskDeleted"));
        void poll(true);
      }
    } catch (e) { noteActionError(e); }
  });

  // ---- chat stream + polling -----------------------------------------
  // ---- media in the stream ---------------------------------------
  // Bytes arrive chunk by chunk after token auth and become a blob
  // URL. URLs are cached per media id for this room view and all
  // revoked when the room changes, so a long session cannot leak
  // blob memory room after room.
  interface CachedMedia {
    url: string; name: string; blob: Blob;
    /** data: preview for images (CSP img-src allows data:, not
     *  blob:); decoded text for text files (fetch(blob:) is not
     *  in connect-src either, so never fetch our own blob). */
    dataUrl: string; text: string;
  }
  const mediaCache = new Map<string, CachedMedia>();
  const mediaInflight = new Map<string, Promise<CachedMedia>>();
  let mediaGen = 0;

  function clearMediaCache() {
    mediaGen += 1;
    for (const cached of mediaCache.values()) URL.revokeObjectURL(cached.url);
    mediaCache.clear();
    mediaInflight.clear();
  }

  async function fetchMedia(entry: RoomEntry, media: RoomMedia): Promise<CachedMedia> {
    if (!media.id) throw new Error(t("roomMediaIncomplete"));
    const hit = mediaCache.get(media.id);
    if (hit) return hit;
    const pending = mediaInflight.get(media.id);
    if (pending) return pending;
    const gen = mediaGen;
    const job = (async (): Promise<CachedMedia> => {
      // Size may be unknown on old messages: the first chunk
      // answer carries chunks+size, so learn it there instead of
      // fetching zero chunks and calling the file empty.
      let chunks = media.size > 0 ? Math.ceil(media.size / MEDIA_CHUNK) : 1;
      let expected = media.size;
      const parts: Uint8Array[] = [];
      let total = 0;
      for (let seq = 0; seq < chunks; seq++) {
        const chunk = await rpc(store, "roomchat_media_get_chunk", {
          ...auth(entry), p_media_id: media.id, p_seq: seq,
        }) as { data_b64?: unknown; chunks?: unknown; size?: unknown };
        if (typeof chunk?.data_b64 !== "string") {
          throw new Error(t("roomMediaIncomplete"));
        }
        if (seq === 0) {
          const serverChunks = Number(chunk.chunks);
          const serverSize = Number(chunk.size);
          if (Number.isFinite(serverChunks) && serverChunks > 0) {
            chunks = Math.floor(serverChunks);
          }
          if (Number.isFinite(serverSize) && serverSize > 0) {
            expected = Math.floor(serverSize);
          }
        }
        const bytes = b64ToBytes(chunk.data_b64);
        parts.push(bytes);
        total += bytes.length;
      }
      if (expected > 0 && total !== expected) {
        throw new Error(`size ${total}/${expected}`);
      }
      if (total === 0) throw new Error(t("roomMediaIncomplete"));
      const blob = new Blob(parts as BlobPart[],
        { type: media.mime || "application/octet-stream" });
      // Old metadata may carry no hash; a present hash must match.
      if (media.sha256) {
        const sha = await sha256Hex(await blob.arrayBuffer());
        if (sha !== media.sha256) throw new Error("sha256 mismatch");
      }
      const url = URL.createObjectURL(blob);
      if (gen !== mediaGen) {
        // Room changed while downloading: do not keep the bytes.
        URL.revokeObjectURL(url);
        throw new Error(t("roomMediaLoading"));
      }
      const all = new Uint8Array(total);
      let off = 0;
      for (const part of parts) { all.set(part, off); off += part.length; }
      const plan = mediaRenderPlan(media.kind, media.mime, media.name);
      const cached: CachedMedia = {
        url, name: media.name, blob,
        dataUrl: plan === "image"
          ? bytesToDataUrl(all, media.mime, media.name) : "",
        text: plan === "text"
          ? new TextDecoder().decode(all.subarray(0, 65536)) : "",
      };
      mediaCache.set(media.id, cached);
      return cached;
    })();
    mediaInflight.set(media.id, job);
    try {
      return await job;
    } finally {
      mediaInflight.delete(media.id);
    }
  }

  const mediaIcon = (plan: MediaPlan, name: string): string =>
    plan === "video" ? "🎬" : plan === "audio" ? "🎙"
    : plan === "image" ? "🖼" : plan === "text" ? "📄"
    : /\.pdf$/i.test(name) ? "📕"
    : /\.(zip|rar|7z|tar|gz)$/i.test(name) ? "🗜" : "📎";

  /** Shared download. The native save dialog comes FIRST —
   *  pick the folder and name, or cancel and nothing is fetched
   *  or written. Only after a path is chosen do bytes move, and
   *  Rust writes them to exactly that picked path (one-time id,
   *  never an arbitrary frontend-supplied path). Where the
   *  native dialog is unavailable the fallback is announced
   *  honestly and the file lands in Downloads as before. Toast
   *  + status on success, cancel, AND failure: a silent download
   *  reads as a dead button. */
  const downloadingMedia = new Set<string>();
  function downloadMedia(
    entry: RoomEntry, media: RoomMedia,
    btn: HTMLButtonElement, status: HTMLElement,
  ) {
    const display = media.name || t("roomMediaUnnamed");
    if (!media.id) {
      // Nothing to fetch: fail before asking for a save folder.
      const fail = t("roomMediaDownloadFail",
        { name: display, error: t("roomMediaIncomplete") });
      status.textContent = fail;
      announce(fail);
      return;
    }
    const guardKey = media.id;
    if (downloadingMedia.has(guardKey)) return;
    downloadingMedia.add(guardKey);
    btn.disabled = true;
    const saved = safeDownloadName(media.name || display);
    void (async () => {
      let picked: { id: string; path: string } | null = null;
      let native = true;
      try {
        picked = await invoke<{ id: string; path: string } | null>(
          "pick_room_save_path", { filename: saved });
      } catch (e) {
        // Locked is a refusal, not a missing dialog: never fall
        // back to writing the file anyway.
        if (/locked/i.test(e instanceof Error ? e.message : String(e))) {
          throw e;
        }
        native = false; // no native dialog here; fallback below
      }
      if (native && !picked) {
        const cancelled = t("roomMediaDownloadCancelled",
          { name: display });
        status.textContent = cancelled;
        announce(cancelled);
        return;
      }
      if (!native) {
        const note = t("roomMediaSaveDialogFallback");
        status.textContent = note;
        announce(note);
      }
      status.textContent = t("roomMediaDownloading", { name: display });
      const cached = await fetchMedia(entry, media);
      let name = saved;
      let folder = t("roomMediaDownloadsFolder");
      if (native && picked) {
        const bytes = new Uint8Array(await cached.blob.arrayBuffer());
        const path = await invoke<string>("write_room_saved_file",
          { id: picked.id, dataB64: bytesToB64(bytes) });
        const cut = Math.max(path.lastIndexOf("/"),
          path.lastIndexOf("\\"));
        if (cut > 0) {
          folder = path.slice(0, cut);
          name = path.slice(cut + 1) || saved;
        } else {
          name = path || saved;
        }
      } else {
        const a = document.createElement("a");
        a.href = cached.url;
        a.download = saved;
        document.body.appendChild(a);
        a.click();
        a.remove();
      }
      const done = t("roomMediaDownloadDone", { name, folder });
      status.textContent = done;
      announce(done);
    })().catch((e: unknown) => {
      const fail = t("roomMediaDownloadFail",
        { name: display, error: friendly(e) });
      status.textContent = fail;
      announce(fail);
    }).finally(() => {
      downloadingMedia.delete(guardKey);
      btn.disabled = false;
    });
  }

  // ---- media preview popup (portalled to <body>, like the room
  // modal, so an inert #app can never trap it) -------------------
  let popupGen = 0;
  let popupMediaId = "";
  let popupOpener: HTMLElement | null = null;
  function closeMediaPopup() {
    popupGen += 1;
    popupMediaId = "";
    const wasOpen = !!document.getElementById("room-media-popup");
    document.getElementById("room-media-popup")?.remove();
    document.removeEventListener?.("keydown", popupKeys, true);
    // Hand focus back to the card that opened the popup, like
    // the room modal does; without this it fell to <body> and
    // keyboard users lost their place in the stream. Only when
    // a popup was actually open and the opener survived (a room
    // switch re-renders the stream and removes it).
    const opener = popupOpener;
    popupOpener = null;
    if (wasOpen && opener?.isConnected) opener.focus();
  }
  /** Tab-focusable descendants of the popup, in DOM order.
   *  Walked by hand instead of a selector list so hidden
   *  ancestors (the retry button until a load fails) and
   *  disabled buttons (download while it runs) drop out. */
  function popupFocusables(root: HTMLElement): HTMLElement[] {
    const out: HTMLElement[] = [];
    const walk = (el: HTMLElement) => {
      for (const child of [...el.children] as HTMLElement[]) {
        if (child.classList.contains("hidden") ||
            child.hasAttribute("hidden")) continue;
        const tag = child.tagName;
        const focusable = !(child as HTMLButtonElement).disabled &&
          child.tabIndex !== -1 &&
          (tag === "BUTTON" || tag === "INPUT" || tag === "SELECT" ||
           tag === "TEXTAREA" ||
           (tag === "A" && child.hasAttribute("href")) ||
           ((tag === "VIDEO" || tag === "AUDIO") &&
             (child as HTMLMediaElement).controls) ||
           child.tabIndex >= 0);
        if (focusable) out.push(child);
        walk(child);
      }
    };
    walk(root);
    return out;
  }
  function popupKeys(e: KeyboardEvent) {
    if (e.key === "Escape") { e.preventDefault(); closeMediaPopup(); return; }
    if (e.key !== "Tab") return;
    // aria-modal promises the background is unreachable, but Tab
    // used to walk straight out into the stream behind the
    // backdrop. Wrap at both ends; if focus is already outside
    // (download button disabled under it, click on backdrop),
    // pull it back in instead of letting it roam.
    const popup = document.getElementById("room-media-popup");
    if (!popup) return;
    const focusables = popupFocusables(popup);
    if (!focusables.length) { e.preventDefault(); return; }
    const first = focusables[0];
    const last = focusables[focusables.length - 1];
    const active = document.activeElement as HTMLElement | null;
    if (!active || !focusables.includes(active)) {
      e.preventDefault();
      (e.shiftKey ? last : first).focus();
    } else if (e.shiftKey && active === first) {
      e.preventDefault();
      last.focus();
    } else if (!e.shiftKey && active === last) {
      e.preventDefault();
      first.focus();
    }
  }
  function openMediaPopup(entry: RoomEntry, media: RoomMedia) {
    // Capture the opener before closing any previous popup:
    // closeMediaPopup restores focus to *its* opener, which
    // would overwrite the element the user just activated.
    const opener = document.activeElement as HTMLElement | null;
    closeMediaPopup();
    popupOpener = opener && opener !== document.body ? opener : null;
    const gen = ++popupGen;
    popupMediaId = media.id;
    const display = media.name || t("roomMediaUnnamed");
    const plan = mediaRenderPlan(media.kind, media.mime, media.name);
    const backdrop = document.createElement("div");
    backdrop.id = "room-media-popup";
    backdrop.className = "room-media-popup";
    const card = document.createElement("div");
    card.className = "room-media-popup-card";
    card.setAttribute("role", "dialog");
    card.setAttribute("aria-modal", "true");
    card.setAttribute("aria-label", display);
    const head = document.createElement("div");
    head.className = "room-media-popup-head";
    const title = document.createElement("strong");
    title.textContent = display;
    const close = document.createElement("button");
    close.className = "mini-btn room-media-popup-close";
    close.type = "button";
    close.textContent = "✕";
    close.title = t("roomMediaClosePreview");
    close.setAttribute("aria-label", t("roomMediaClosePreview"));
    close.addEventListener("click", closeMediaPopup);
    head.append(title, close);
    const stage = document.createElement("div");
    stage.className = "room-media-popup-stage";
    const meta = document.createElement("span");
    meta.className = "room-media-note";
    meta.textContent = `${display} · ${media.size > 0
      ? formatBytes(media.size) : t("roomMediaUnknownSize")}`;
    const status = document.createElement("span");
    status.className = "room-media-note";
    status.setAttribute("aria-live", "polite");
    const actions = document.createElement("div");
    actions.className = "room-media-actions";
    const download = document.createElement("button");
    download.className = "mini-btn room-media-download";
    download.type = "button";
    download.textContent = t("roomMediaDownload", { name: display });
    download.addEventListener("click", () =>
      downloadMedia(entry, media, download, status));
    const retry = document.createElement("button");
    retry.className = "mini-btn room-media-retry hidden";
    retry.type = "button";
    retry.textContent = t("roomMediaRetry");
    actions.append(download, retry);
    card.append(head, stage, meta, actions, status);
    backdrop.appendChild(card);
    backdrop.addEventListener("click", (e) => {
      if (e.target === backdrop) closeMediaPopup();
    });
    document.body.appendChild(backdrop);
    document.addEventListener?.("keydown", popupKeys, true);
    close.focus();

    const showIcon = (note: string) => {
      stage.innerHTML = "";
      const icon = document.createElement("span");
      icon.className = "room-media-file-icon room-media-popup-icon";
      icon.textContent = mediaIcon(plan, media.name);
      stage.appendChild(icon);
      status.textContent = note;
    };
    if (plan === "file") {
      // PDF/zip/…: no inline renderer exists under the shell CSP;
      // honest icon + meta + working Download, never a dead frame.
      showIcon(t("roomMediaNoPreview"));
      return;
    }
    const load = () => {
      retry.classList.add("hidden");
      status.textContent = t("roomMediaLoading");
      showIcon(t("roomMediaLoading"));
      void fetchMedia(entry, media).then((cached) => {
        if (gen !== popupGen || !backdrop.isConnected) return;
        stage.innerHTML = "";
        status.textContent = "";
        if (plan === "image") {
          const img = document.createElement("img");
          img.className = "room-media-popup-img";
          img.alt = display;
          img.addEventListener("error", () =>
            showIcon(t("roomMediaPreviewFail")));
          img.src = cached.dataUrl || cached.url;
          stage.appendChild(img);
        } else if (plan === "video" || plan === "audio") {
          // Shell CSP allows media-src blob: (tauri.conf.json).
          const el = document.createElement(plan);
          el.className = "room-media-popup-player";
          el.controls = true;
          el.preload = "metadata";
          el.src = cached.url;
          el.addEventListener("error", () =>
            showIcon(t("roomMediaPreviewFail")));
          stage.appendChild(el);
        } else {
          const pre = document.createElement("pre");
          pre.className = "room-media-text room-media-popup-text";
          pre.textContent = cached.text;
          stage.appendChild(pre);
        }
      }).catch((e: unknown) => {
        if (gen !== popupGen || !backdrop.isConnected) return;
        showIcon(t("roomMediaLoadFail", { error: friendly(e) }));
        retry.classList.remove("hidden");
      });
    };
    retry.addEventListener("click", load);
    load();
  }

  function renderMediaInto(entry: RoomEntry, rawMedia: RoomMedia, box: HTMLElement) {
    // Card + Preview + Download exist up front for every kind,
    // before any bytes load: a slow or failed fetch must never
    // leave dead metadata with nothing to click (field bug).
    const media = normalizeMedia(rawMedia) ?? rawMedia;
    const display = media.name || t("roomMediaUnnamed");
    box.innerHTML = "";
    const plan = mediaRenderPlan(media.kind, media.mime, media.name);
    const preview = document.createElement("div");
    preview.className = "room-media-preview";
    preview.setAttribute("role", "button");
    preview.setAttribute("tabindex", "0");
    preview.title = t("roomMediaOpenPreview", { name: display });
    preview.setAttribute("aria-label",
      t("roomMediaOpenPreview", { name: display }));
    const note = document.createElement("span");
    note.className = "room-media-note";
    note.textContent = `${display} · ${media.size > 0
      ? formatBytes(media.size) : t("roomMediaUnknownSize")}`;
    const actions = document.createElement("div");
    actions.className = "room-media-actions";
    const openBtn = document.createElement("button");
    openBtn.className = "mini-btn room-media-open";
    openBtn.type = "button";
    openBtn.textContent = plan === "video" || plan === "audio"
      ? t("roomMediaPlay") : t("roomMediaPreview");
    const download = document.createElement("button");
    download.className = "mini-btn room-media-download";
    download.type = "button";
    download.textContent = t("roomMediaDownload", { name: display });
    const retry = document.createElement("button");
    retry.className = "mini-btn room-media-retry hidden";
    retry.type = "button";
    retry.textContent = t("roomMediaRetry");
    actions.append(openBtn, download, retry);
    const status = document.createElement("span");
    status.className = "room-media-note";
    status.setAttribute("aria-live", "polite");
    box.append(preview, note, actions, status);

    const open = () => openMediaPopup(entry, media);
    preview.addEventListener("click", open);
    preview.addEventListener("keydown", (e) => {
      if (e.key === "Enter" || e.key === " ") {
        e.preventDefault(); open();
      }
    });
    openBtn.addEventListener("click", open);
    download.addEventListener("click", () =>
      downloadMedia(entry, media, download, status));

    const showIcon = () => {
      preview.innerHTML = "";
      const icon = document.createElement("span");
      icon.className = "room-media-file-icon";
      icon.textContent = mediaIcon(plan, media.name);
      preview.appendChild(icon);
    };
    if (plan === "video" || plan === "audio" || plan === "file") {
      // Bytes load on Preview/Play (popup player) or Download —
      // never eagerly for a stream of ten attachments.
      showIcon();
      if (!media.id) status.textContent = t("roomMediaIncomplete");
      return;
    }
    const loadPreview = () => {
      retry.classList.add("hidden");
      showIcon();
      status.textContent = t("roomMediaLoading");
      void fetchMedia(entry, media).then((cached) => {
        if (!box.isConnected) return;
        status.textContent = "";
        preview.innerHTML = "";
        if (plan === "image") {
          const img = document.createElement("img");
          img.alt = display;
          img.loading = "lazy";
          img.addEventListener("error", () => {
            showIcon();
            status.textContent = t("roomMediaPreviewFail");
            retry.classList.remove("hidden");
          });
          // data:, never the blob: URL — CSP img-src blocks blob:.
          img.src = cached.dataUrl;
          preview.appendChild(img);
        } else {
          const pre = document.createElement("pre");
          pre.className = "room-media-text";
          pre.textContent = cached.text.slice(0, 2000);
          preview.appendChild(pre);
        }
      }).catch((e: unknown) => {
        if (!box.isConnected) return;
        // Preview failed; Preview/Download above still work and
        // retry the fetch on click.
        showIcon();
        status.textContent = t("roomMediaLoadFail", { error: friendly(e) });
        retry.classList.remove("hidden");
      });
    };
    retry.addEventListener("click", loadPreview);
    loadPreview();
  }

  // Ids already on screen: a re-poll after a partial failure must
  // never duplicate rows, and the cursor must always advance.
  const renderedIds = new Set<number>();
  let unseenCount = 0;
  function newMsgPill(): HTMLButtonElement {
    let pill = document.getElementById("room-new-msg") as
      HTMLButtonElement | null;
    if (!pill) {
      pill = document.createElement("button");
      pill.id = "room-new-msg";
      pill.className = "mini-btn room-new-msg hidden";
      pill.type = "button";
      pill.addEventListener("click", () => {
        const box = $("room-messages");
        box.scrollTop = box.scrollHeight;
        unseenCount = 0;
        pill!.classList.add("hidden");
      });
      const box = $("room-messages");
      // Sibling of the stream (chat card is a flex column), so it
      // stays visible instead of scrolling away with the messages.
      if (box.parentElement) box.after(pill);
      else document.body.appendChild(pill);
      box.addEventListener("scroll", () => {
        if (box.scrollHeight - box.scrollTop - box.clientHeight < 80) {
          unseenCount = 0;
          pill!.classList.add("hidden");
        }
      });
    }
    return pill;
  }

  function appendMessages(entry: RoomEntry, messages: RoomMessage[]) {
    const box = $("room-messages");
    if (!messages.length) return;
    box.querySelector(".room-empty")?.remove();
    const nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 80;
    let appended = 0;
    let ownAppended = false;
    for (const raw of messages) {
      // One malformed/old message must never wedge the stream:
      // render what we can, always advance the cursor, keep going.
      // (Field bug: a throw here lost the whole batch and every
      // later attachment, silently, on every poll.)
      const m = (raw ?? {}) as RoomMessage;
      const id = Number(m.id);
      try {
        if (Number.isFinite(id) && renderedIds.has(id)) continue;
        const from = typeof m.from === "string" && m.from
          ? m.from : t("roomUnknownSender");
        const body = typeof m.body === "string" ? m.body : "";
        const when = m.created_at ? new Date(m.created_at) : null;
        const time = when && Number.isFinite(when.getTime())
          ? when.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })
          : "";
        const row = document.createElement("div");
        row.className = `room-msg${from === entry.name ? " room-msg-own" : ""}`;
        if (Number.isFinite(id)) row.dataset.msgId = String(id);
        let quoteHtml = "";
        if (m.reply_to) {
          const quoted = (recentByRoom.get(entryKey(entry)) || [])
            .find((x) => x.id === m.reply_to) ||
            messages.find((x) => x && x.id === m.reply_to);
          quoteHtml = `<div class="room-msg-quote">${esc(quoted
            ? t("roomQuotedFrom", { name: typeof quoted.from === "string" && quoted.from ? quoted.from : t("roomUnknownSender"), excerpt: quoteExcerpt(typeof quoted.body === "string" && quoted.body ? quoted.body : "📎") })
            : t("roomQuotedMissing"))}</div>`;
        }
        row.innerHTML = `<div class="room-msg-head"><strong>${esc(from)}</strong><span>${esc(time)}</span>` +
          (role() !== "observer" && !isClosed()
            ? `<button class="mini-btn room-reply-btn" type="button">${esc(t("roomReply"))}</button>` : "") + `</div>` +
          quoteHtml +
          (body ? `<div class="room-msg-body">${esc(body)}</div>` : "");
        row.querySelector(".room-reply-btn")?.addEventListener("click", () => {
          replyTo = { id, from, excerpt: quoteExcerpt(body || "📎") };
          renderComposer();
          ($("room-input") as HTMLTextAreaElement).focus();
        });
        const media = normalizeMedia(m.media);
        if (media) {
          row.dataset.mediaId = media.id;
          const mediaBox = document.createElement("div");
          mediaBox.className = "room-msg-media";
          row.appendChild(mediaBox);
          try {
            renderMediaInto(entry, media, mediaBox);
          } catch {
            mediaBox.textContent = t("roomMsgRenderFail");
          }
        }
        box.appendChild(row);
        appended += 1;
        if (from === entry.name) ownAppended = true;
        const recent = recentByRoom.get(entryKey(entry)) || [];
        recent.push({ ...m, from, body });
        if (recent.length > 50) recent.splice(0, recent.length - 50);
        recentByRoom.set(entryKey(entry), recent);
      } catch {
        const row = document.createElement("div");
        row.className = "room-msg";
        row.textContent = t("roomMsgRenderFail");
        box.appendChild(row);
        appended += 1;
      } finally {
        if (Number.isFinite(id)) {
          renderedIds.add(id);
          lastMessageId = Math.max(lastMessageId, id);
        }
      }
    }
    while (box.children.length > 300) {
      const first = box.firstElementChild as HTMLElement | null;
      const trimmedId = first?.dataset.mediaId;
      if (trimmedId && trimmedId !== popupMediaId
        && mediaCache.has(trimmedId)) {
        URL.revokeObjectURL(mediaCache.get(trimmedId)!.url);
        mediaCache.delete(trimmedId);
      }
      const trimmedMsg = Number(first?.dataset.msgId);
      if (Number.isFinite(trimmedMsg)) renderedIds.delete(trimmedMsg);
      first?.remove();
    }
    if (!appended) return;
    noteDramaMessages(entry, messages);
    if (nearBottom || ownAppended) {
      box.scrollTop = box.scrollHeight;
      unseenCount = 0;
      document.getElementById("room-new-msg")?.classList.add("hidden");
    } else {
      // Appended below the fold: say so, or it reads as "the
      // attachments never arrived".
      unseenCount += appended;
      const pill = newMsgPill();
      pill.textContent = t("roomNewMessages", { count: unseenCount });
      pill.classList.remove("hidden");
    }
  }

  async function poll(force = false) {
    const entry = active();
    if (pollBusy || !store.url || !store.anon || !entry) return;
    // Polling jalan terus walau panel room tersembunyi / jendela
    // di tray: perangkat pekerja dan pemantau tidak boleh bengong
    // hanya karena room tidak sedang dilihat. Presence heartbeat
    // di bawah menjaga status online tetap jujur.
    pollBusy = true;
    const stillActive = () => active() === entry;
    try {
      // Incremental: only messages after the last id we rendered,
      // so a busy room never replays its first 50 forever.
      for (let page = 0; page < 5; page++) {
        const checked = await rpc(store, "roomchat_check",
          { ...auth(entry), p_after_id: lastMessageId, p_limit: 100 }) as
          { messages: RoomMessage[]; mode?: string; closed?: boolean };
        if (!stillActive()) return;
        appendMessages(entry, checked.messages || []);
        if (checked.mode && checked.mode !== entry.mode) { entry.mode = checked.mode; persist(); roomListSig = ""; }
        if (checked.closed !== undefined && checked.closed !== entry.closed) {
          entry.closed = checked.closed; persist(); roomListSig = "";
        }
        if (!checked.messages || checked.messages.length < 100) break;
      }
      // Room info drives title/mode/closed/role/turn/members. On an
      // old schema it 404s: say so plainly (re-run schema.sql) and
      // fall back to presence so chat keeps working meanwhile.
      if (!schemaOutdated || force || Date.now() - lastInfoTry > 30000) {
        lastInfoTry = Date.now();
        try {
          const data = await rpc(store, "roomchat_room_info", auth(entry)) as RoomInfo;
          if (!stillActive()) return;
          info = data;
          schemaOutdated = false;
          if (data.title !== undefined) entry.title = data.title;
          if (data.mode) entry.mode = data.mode;
          if (data.role) entry.role = data.role;
          if (data.closed !== undefined) entry.closed = data.closed;
          if (Array.isArray(data.members)) {
            members = data.members.map(parseMember);
            // room_info from a schema older than note/last_seen_at
            // omits the fields entirely: without them every online
            // agent would read "not listening yet", even one whose
            // listen loop is running. Presence has the fields, so
            // merge them in until the owner re-Runs schema.sql.
            if (data.members.some((m) => m.note === undefined)) {
              try {
                const pres = await rpc(store, "roomchat_presence",
                  auth(entry)) as { members: RawMember[] };
                if (!stillActive()) return;
                members = mergePresenceNotes(members, pres.members || []);
              } catch { /* keep room_info labels; next poll retries */ }
            }
          }
          persist();
          roomListSig = "";
        } catch (e) {
          if (!stillActive()) return;
          // Room info must never block the message stream: on any
          // failure (old schema, 500, timeout) fall through to
          // roomchat_check below. Field bug: info failing first
          // meant attachments on the server never appeared at all.
          if (isSchemaOutdated(e)) {
            schemaOutdated = true;
            let pres: { members: RawMember[] } = { members: [] };
            try {
              pres = await rpc(store, "roomchat_presence", auth(entry)) as
                { members: RawMember[] };
            } catch { /* presence is a label source, not a gate */ }
            if (!stillActive()) return;
            if (pres.members?.length) {
              members = pres.members.map(parseMember);
            }
            // Presence knows our own role even on the old schema.
            // Without this, a stale stored role (e.g. "agent" from
            // before a re-join as owner) disabled the owner buttons
            // forever, because room_info is the only other source
            // and it is exactly what 404s here.
            const self = members.find((m) => m.name === entry.name);
            if (self?.role && self.role !== entry.role) {
              entry.role = self.role;
              persist();
              roomListSig = "";
            }
          }
        }
      }
      // Presence goes stale after 90s server-side; watching the
      // room counts as online, so heartbeat while polling.
      if (Date.now() - lastHeartbeat > 30000) {
        lastHeartbeat = Date.now();
        await rpc(store, "roomchat_heartbeat",
          { ...auth(entry), p_status: "online", p_note: "" }).catch(() => {});
      }
      // Tasks are decoration next to the stream: their failure
      // (old schema, timeout) must not mark a live room dead.
      try {
        const taskData = await rpc(store, "roomchat_task_list",
          { ...auth(entry), p_status: null }) as { tasks: RoomTask[] };
        if (!stillActive()) return;
        tasks = taskData.tasks || [];
      } catch { /* keep last tasks; next poll retries */ }
      if (connState !== "ok") connState = "ok";
      lastPollError = "";
      renderAll();
    } catch (e) {
      // Poll gagal tidak boleh senyap total: room kosong tanpa
      // sebab terbaca seperti riwayat hilang (bug 0.5.24 tunnel
      // CORS). Pill jadi bad dan status menyebut sebabnya sekali
      // per pesan error yang sama; poll berikutnya yang sukses
      // mengembalikan pill ke ok.
      connState = "bad"; renderConn();
      const msg = friendly(e);
      if (msg !== lastPollError) { lastPollError = msg; status(msg); }
    } finally { pollBusy = false; }
  }

  // ---- attach + send media (bulk queue + paste) ------------------
  // One message carries one file server-side, so a bulk attach is
  // a queue sent sequentially as separate messages. Sent files
  // leave the queue immediately; a failure keeps the unsent rest
  // attached for retry (same client_id resumes/dedupes).
  interface Attachment {
    file: File; kind: string; mime: string; clientId: string;
  }
  let attachments: Attachment[] = [];
  let mediaUploading = false;

  function clearAttachments() {
    attachments = [];
    input("room-attach-input").value = "";
    $("room-attach-preview").classList.add("hidden");
    $("room-attach-thumb").innerHTML = "";
    document.getElementById("room-attach-list")?.remove();
    ($("room-attach-progress") as HTMLProgressElement).classList.add("hidden");
    $("room-attach-status").textContent = "";
    renderComposer();
  }

  function renderAttachments() {
    if (!attachments.length) {
      $("room-attach-preview").classList.add("hidden");
      renderComposer();
      return;
    }
    const totalSize = attachments.reduce((n, a) => n + a.file.size, 0);
    $("room-attach-name").textContent = attachments.length === 1
      ? attachments[0].file.name
      : t("roomAttachCount", { count: attachments.length, size: formatBytes(totalSize) });
    $("room-attach-size").textContent = attachments.length === 1
      ? formatBytes(totalSize) : "";
    // Per-file rows with their own remove: bulk without a way to
    // drop one wrong file is a trap.
    let list = document.getElementById("room-attach-list");
    if (!list) {
      list = document.createElement("div");
      list.id = "room-attach-list";
      list.className = "room-attach-list";
      $("room-attach-status").before(list);
    }
    list.innerHTML = "";
    for (const att of attachments) {
      const row = document.createElement("div");
      row.className = "room-attach-row";
      const label = document.createElement("span");
      label.textContent = `${att.kind === "image" ? "🖼" : att.kind === "video" ? "🎬" : "📄"} ${att.file.name} · ${formatBytes(att.file.size)}`;
      const remove = document.createElement("button");
      remove.className = "mini-btn";
      remove.type = "button";
      remove.textContent = "✕";
      remove.disabled = mediaUploading;
      remove.setAttribute("aria-label",
        t("roomAttachRemoveOne", { name: att.file.name }));
      remove.title = t("roomAttachRemoveOne", { name: att.file.name });
      remove.addEventListener("click", () => {
        if (mediaUploading) return;
        attachments = attachments.filter((x) => x !== att);
        if (attachments.length) renderAttachments();
        else clearAttachments();
      });
      row.append(label, remove);
      list.appendChild(row);
    }
    // Thumbnail: first image via data: (CSP blocks blob:), else icon.
    const thumb = $("room-attach-thumb");
    thumb.innerHTML = "";
    const firstImage = attachments.find((a) => a.kind === "image");
    if (firstImage) {
      const img = document.createElement("img");
      img.alt = firstImage.file.name;
      thumb.appendChild(img);
      const reader = new FileReader();
      reader.onload = () => {
        if (attachments.includes(firstImage) && typeof reader.result === "string") {
          img.src = reader.result;
        }
      };
      reader.readAsDataURL(firstImage.file);
    } else {
      const span = document.createElement("span");
      span.textContent = attachments.some((a) => a.kind === "video") ? "🎬" : "📄";
      thumb.appendChild(span);
    }
    $("room-attach-preview").classList.remove("hidden");
    renderComposer();
  }

  function addAttachments(files: File[]) {
    if (!files.length || mediaUploading) return;
    const plan = planAttachmentBatch(files);
    for (const ok of plan.accepted) {
      attachments.push({
        file: files[ok.index], kind: ok.kind, mime: ok.mime,
        clientId: rand(12),
      });
    }
    if (plan.rejected.length) {
      announce(t("roomAttachRejected", {
        list: plan.rejected
          .map((r) => `${r.name} (${t(r.error as never)})`).join(", "),
      }));
    } else {
      status("");
    }
    if (attachments.length) renderAttachments();
    ($("room-input") as HTMLTextAreaElement).focus();
  }

  // Bulk pick: many files in one dialog (index.html untouched).
  input("room-attach-input").multiple = true;
  $("room-attach").addEventListener("click", () => input("room-attach-input").click());
  input("room-attach-input").addEventListener("change", () => {
    const files = [...(input("room-attach-input").files ?? [])];
    input("room-attach-input").value = "";
    addAttachments(files);
  });
  // Paste an image/file straight into the composer. Text paste is
  // untouched: we only intercept when the clipboard carries files.
  ($("room-input") as HTMLTextAreaElement).addEventListener("paste", (e) => {
    const files = [...(e.clipboardData?.files ?? [])];
    if (!files.length) return;
    e.preventDefault();
    const now = new Date();
    addAttachments(files.map((f, i) => new File(
      [f], pastedFileName(f, now, i),
      { type: f.type, lastModified: f.lastModified })));
  });
  $("room-attach-remove").addEventListener("click", () => {
    if (!mediaUploading) clearAttachments();
  });

  async function uploadOne(
    entry: RoomEntry, att: Attachment, caption: string,
    onPercent: (percent: number) => void,
  ) {
    const buf = await att.file.arrayBuffer();
    const sha = await sha256Hex(buf);
    const bytes = new Uint8Array(buf);
    const chunks = Math.ceil(bytes.length / MEDIA_CHUNK);
    // Bounded retry of the whole begin -> chunk* -> finish attempt.
    // Re-beginning with the same client_id is idempotent (duplicate
    // if finish committed but its response was lost, resume at
    // next_seq if a statement timeout rolled it back), so a
    // transient finalize failure no longer strands a bulk queue
    // on manual resend. Non-transient rejections surface at once.
    for (let attempt = 1; ; attempt++) {
      try {
        const begin = await rpc(store, "roomchat_media_begin", {
          ...auth(entry),
          p_kind: att.kind, p_mime: att.mime,
          p_file_name: att.file.name, p_size: att.file.size,
          p_sha256: sha, p_caption: caption, p_client_id: att.clientId,
        }) as { duplicate?: boolean; upload_id?: string; next_seq?: number };
        if (begin.duplicate) { onPercent(100); return; }
        // Resume: the server tells us the first missing chunk, so a
        // retry after a network drop does not re-upload everything.
        const startSeq = begin.next_seq ?? 0;
        onPercent(Math.round((startSeq / chunks) * 100));
        for (let seq = startSeq; seq < chunks; seq++) {
          await rpc(store, "roomchat_media_chunk", {
            ...auth(entry), p_upload_id: begin.upload_id, p_seq: seq,
            p_data_b64: bytesToB64(bytes.subarray(seq * MEDIA_CHUNK, (seq + 1) * MEDIA_CHUNK)),
          });
          onPercent(Math.round(((seq + 1) / chunks) * 100));
        }
        await rpc(store, "roomchat_media_finish", {
          ...auth(entry), p_upload_id: begin.upload_id,
        });
        return;
      } catch (e) {
        if (attempt >= 3 || !isRetryableMediaError(e)) throw e;
        await new Promise((r) => setTimeout(r, attempt * 1000));
      }
    }
  }

  async function sendMedia(entry: RoomEntry, caption: string) {
    const queue = [...attachments];
    if (!queue.length) return;
    mediaUploading = true;
    renderComposer();
    renderAttachments();
    const progress = $("room-attach-progress") as HTMLProgressElement;
    progress.classList.remove("hidden");
    progress.value = 0;
    let sent = 0;
    try {
      for (const att of queue) {
        await uploadOne(entry, att, sent === 0 ? caption : "", (percent) => {
          progress.value = Math.round(((sent + percent / 100) / queue.length) * 100);
          $("room-attach-status").textContent = t("roomMediaUploading",
            { name: att.file.name, percent });
        });
        sent += 1;
        attachments = attachments.filter((x) => x !== att);
        // Caption rode the first file; clear it now so a retry of
        // the rest cannot post the same caption twice.
        if (sent === 1) ($("room-input") as HTMLTextAreaElement).value = "";
        if (attachments.length) renderAttachments();
      }
      clearAttachments();
      announce(queue.length === 1
        ? t("roomMediaSent")
        : t("roomMediaSentMany", { count: queue.length }));
      await poll(true);
      const box = $("room-messages");
      box.scrollTop = box.scrollHeight;
    } catch (e) {
      // Unsent files stay attached for retry; say exactly how far
      // it got instead of a bare error over a half-sent queue.
      progress.classList.add("hidden");
      const message = sent > 0
        ? t("roomMediaSendPartial",
            { sent, total: queue.length, error: friendly(e) })
        : friendly(e);
      $("room-attach-status").textContent = message;
      announce(message);
      if (attachments.length) renderAttachments();
    } finally {
      mediaUploading = false;
      renderComposer();
      if (attachments.length) renderAttachments();
    }
  }

  let sendingRoom = false;
  async function sendRoom() {
    if (sendingRoom) return;
    sendingRoom = true;
    try { await sendRoomInner(); } finally { sendingRoom = false; }
  }
  async function sendRoomInner() {
    const entry = active();
    if (!entry) { status(t("roomNeedRoom")); return; }
    const field = $("room-input") as HTMLTextAreaElement;
    const body = field.value.trim();
    if (attachments.length && replyTo) { announce(t("roomQuoteMediaBlocked")); return; }
    if (attachments.length) {
      const baseline = lastMessageId;
      await sendMedia(entry, body);
      // Caption rode the first file; only a fully sent queue
      // counts as the Director calling the roles.
      if (body && !attachments.length) {
        trackDramaMentions(entry, body, baseline);
      }
      return;
    }
    if (!body) return;
    busy("room-send", true, t("roomSending"));
    const baseline = lastMessageId;
    try {
      await rpc(store, "roomchat_post", {
        ...auth(entry), p_body: body,
        p_reply_to: replyTo?.id ?? null, p_client_id: rand(8),
      });
      trackDramaMentions(entry, body, baseline);
      replyTo = null;
      field.value = "";
      status("");
      await poll(true);
      const box = $("room-messages"); box.scrollTop = box.scrollHeight;
    } catch (e) { announce(friendly(e)); }
    finally { busy("room-send", false, t("roomSend")); renderComposer(); }
  }
  // ---- chat export / import ---------------------------------------
  // Toolbar injected into the chat card (index.html untouched):
  // export downloads THIS room's whole history as .json/.md;
  // import previews a previous room export, then (only after an
  // explicit confirm) posts it into the current room. Neither
  // touches any Muse account chat.
  const chatCard = typeof document.querySelector === "function"
    ? document.querySelector(".room-chat-card") : null;
  const exportBar = document.createElement("div");
  exportBar.className = "room-member-actions room-export-bar";
  const importPreview = document.createElement("div");
  importPreview.className = "room-import-preview hidden";
  const importInput = document.createElement("input");
  importInput.type = "file";
  importInput.accept = ".json,.md,application/json,text/markdown,text/plain";
  importInput.className = "hidden";
  let exportBusy = false;
  async function exportRoomChat(kind: "json" | "md") {
    const entry = active();
    if (!entry) { announce(t("roomNeedRoom")); return; }
    if (exportBusy) return;
    exportBusy = true;
    const buttons = exportBar.querySelectorAll("button");
    buttons.forEach((b) => { b.disabled = true; });
    try {
      const all: RoomMessage[] = [];
      let after = 0;
      let capped = false;
      for (let page = 0; page < 100; page++) {
        const checked = await rpc(store, "roomchat_check",
          { ...auth(entry), p_after_id: after, p_limit: 100 }) as
          { messages: RoomMessage[] };
        const batch = checked.messages || [];
        all.push(...batch);
        status(t("roomExportBusy", { count: all.length }));
        if (batch.length < 100) break;
        after = batch[batch.length - 1].id;
        // A full last page means history may continue past the
        // 10,000-message export cap: probe one more message so
        // the cap warning is only shown when it is true, and
        // never present the cap as the whole room.
        if (page === 99) {
          const probe = await rpc(store, "roomchat_check",
            { ...auth(entry), p_after_id: after, p_limit: 1 }) as
            { messages: RoomMessage[] };
          capped = (probe.messages || []).length > 0;
        }
      }
      const title = displayTitle(entry);
      const at = new Date().toISOString();
      const name = roomExportFileName(title, kind);
      const count = buildChatExport(title, all, at).messages.length;
      if (kind === "json") {
        downloadTextFile(name,
          JSON.stringify(buildChatExport(title, all, at), null, 2),
          "application/json;charset=utf-8");
      } else {
        downloadTextFile(name,
          chatExportMarkdown(title, all, at),
          "text/markdown;charset=utf-8");
      }
      announce(t(capped ? "roomExportCapped" : "roomExportDone",
        { count, name }));
    } catch (e) {
      announce(t("roomExportFail", { error: friendly(e) }));
    } finally {
      exportBusy = false;
      buttons.forEach((b) => { b.disabled = false; });
    }
  }
  // Import-to-room state: `done` + stable client ids make a retry
  // after a mid-import failure continue, never double-post.
  let importState: { parsed: ChatImport; session: string;
    done: number; busy: boolean } | null = null;
  async function importIntoRoom() {
    if (!importState || importState.busy) return;
    const entry = active();
    if (!entry || isClosed() || role() === "observer") {
      announce(t("roomImportBlocked"));
      return;
    }
    const state = importState;
    const { parsed, session } = state;
    const total = parsed.messages.length;
    const remaining = total - state.done;
    const yes = await askModal({
      title: t("roomImportConfirmTitle"),
      body: t("roomImportConfirmBody", {
        count: remaining, room: parsed.room || "?",
        title: displayTitle(entry),
      }),
      confirmLabel: t("roomImportToRoom", { count: remaining }),
    });
    if (yes === null || importState !== state) return;
    if (active() !== entry) { announce(t("roomImportBlocked")); return; }
    state.busy = true;
    const btn = importPreview.querySelector<HTMLButtonElement>(".room-import-go");
    if (btn) btn.disabled = true;
    try {
      for (let i = state.done; i < total; i++) {
        await rpc(store, "roomchat_post", {
          ...auth(entry),
          p_body: importedMessageBody(parsed.messages[i], getUiLanguage()),
          p_reply_to: null,
          // Stable per file+room+importer: retrying after a
          // failure continues, and re-importing the same file
          // into the same room cannot double-post.
          p_client_id: importClientId(
            entry.room, entry.name, session, i),
        });
        state.done = i + 1;
        if (state.done % 10 === 0 || state.done === total) {
          status(t("roomImportPosting",
            { done: state.done, total }));
        }
      }
      announce(t("roomImportPosted", { count: total }));
      importState = null;
      importPreview.classList.add("hidden");
      importPreview.innerHTML = "";
      await poll(true);
      const box = $("room-messages");
      box.scrollTop = box.scrollHeight;
    } catch (e) {
      announce(t("roomImportPostFail", {
        done: state.done, total, error: friendly(e),
      }));
      if (btn) {
        btn.disabled = false;
        btn.textContent = t("roomImportToRoom",
          { count: total - state.done });
      }
    } finally {
      state.busy = false;
    }
  }
  function showImportPreview(parsed: ChatImport, fileHash: string) {
    importState = { parsed, session: fileHash, done: 0, busy: false };
    importPreview.innerHTML = "";
    const head = document.createElement("p");
    head.className = "note";
    // Honest counts: the file total, how many rows are actually
    // shown, and whether the load cap cut the file short.
    const shown = Math.min(100, parsed.messages.length);
    head.textContent = t("roomImportOk", {
      count: parsed.total,
      room: parsed.room
        ? t("roomImportRoomSuffix", { room: parsed.room }) : "",
    }) + (shown < parsed.total
      ? ` ${t("roomImportShowing", { shown, total: parsed.total })}` : "")
      + (parsed.truncated
        ? ` ${t("roomImportCapped", { stored: parsed.messages.length })}`
        : "");
    const list = document.createElement("div");
    list.className = "room-import-list";
    for (const m of parsed.messages.slice(0, 100)) {
      const row = document.createElement("div");
      row.className = "room-msg";
      const who = document.createElement("strong");
      who.textContent = m.from;
      const when = document.createElement("span");
      when.textContent = m.created_at ? ` · ${m.created_at}` : "";
      const body = document.createElement("div");
      body.className = "room-msg-body";
      // Quote, body and media all: hiding any of them made the
      // preview claim less than the file holds.
      body.textContent = [
        m.replyTo ? `↩ #${m.replyTo}` : "",
        m.body,
        m.mediaName ? `📎 ${m.mediaName}${m.mediaSize
          ? ` (${[m.mediaMime, formatBytes(m.mediaSize)]
              .filter(Boolean).join(", ")})` : ""}` : "",
      ].filter(Boolean).join("\n");
      row.append(who, when, body);
      list.appendChild(row);
    }
    const go = document.createElement("button");
    go.className = "btn btn-primary room-import-go";
    go.type = "button";
    go.textContent = t("roomImportToRoom", { count: parsed.messages.length });
    go.addEventListener("click", () => { void importIntoRoom(); });
    const close = document.createElement("button");
    close.className = "mini-btn";
    close.type = "button";
    close.textContent = t("roomImportClose");
    close.addEventListener("click", () => {
      if (importState?.busy) return;
      importState = null;
      importPreview.classList.add("hidden");
    });
    importPreview.append(head, list, go, close);
    importPreview.classList.remove("hidden");
  }
  importInput.addEventListener("change", async () => {
    const file = importInput.files?.[0];
    importInput.value = "";
    if (!file) return;
    // A failed pick must not leave the previous file's preview on
    // screen reading as this file's result.
    const fail = (key: "roomImportTooBig" | "roomImportBad" |
      "roomImportEmpty" | "roomImportReadFail") => {
      importPreview.classList.add("hidden");
      importPreview.innerHTML = "";
      announce(t(key));
    };
    if (file.size > 25 * 1024 * 1024) { fail("roomImportTooBig"); return; }
    let text: string;
    try {
      text = await file.text();
    } catch {
      fail("roomImportReadFail");
      return;
    }
    const parsed = parseChatImport(text);
    if (!parsed) { fail("roomImportBad"); return; }
    if (!parsed.total) { fail("roomImportEmpty"); return; }
    // Canonical-content hash keys the stable import client ids:
    // the same history re-imported into the same room posts
    // nothing twice, whether it arrives as the .md or the .json
    // export of that history.
    const canonical = JSON.stringify([parsed.room, parsed.messages]);
    const fileHash = (await sha256Hex(
      new TextEncoder().encode(canonical).buffer as ArrayBuffer)).slice(0, 24);
    showImportPreview(parsed, fileHash);
    announce(t("roomImportOk", {
      count: parsed.total,
      room: parsed.room
        ? t("roomImportRoomSuffix", { room: parsed.room }) : "",
    }));
  });
  for (const [label, fn] of [
    ["roomExportJson", () => void exportRoomChat("json")],
    ["roomExportMd", () => void exportRoomChat("md")],
    ["roomImportChat", () => importInput.click()],
  ] as const) {
    const btn = document.createElement("button");
    btn.className = "mini-btn";
    btn.type = "button";
    btn.dataset.i18n = label;
    btn.textContent = t(label);
    btn.addEventListener("click", fn);
    exportBar.appendChild(btn);
  }
  if (chatCard) {
    chatCard.insertBefore(exportBar, $("room-messages"));
    chatCard.insertBefore(importPreview, $("room-messages"));
    chatCard.appendChild(importInput);
  }

  $("room-send").addEventListener("click", () => { void sendRoom(); });
  ($("room-input") as HTMLTextAreaElement).addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); void sendRoom(); }
  });


  // ---- agent setup: tick account, copy one instruction -------
  // Musetalk pattern: agents poll `check` on a schedule from
  // inside their own Muse. The app only creates the member and
  // prepares the one-paste setup text; it never injects into
  // chats or captures DOM replies (that bridge false-doned live).
  let bridgeMutating: Promise<void> = Promise.resolve();
  const recentByRoom = new Map<string, RoomMessage[]>();
  const bridgeStatus = (m: string) => { $("room-bridge-status").textContent = m; };
  const tokenFromLink = (link?: string): string => {
    if (!link) return "";
    try { return new URL(link).searchParams.get("token") || ""; } catch { return ""; }
  };
  const reservedMemberName = (entry: RoomEntry, name: string): boolean =>
    name === entry.name ||
    DRAMA_ROLES.some((r) => r.short === name) ||
    members.some((m) => m.name === name && m.role === "owner" && !m.revoked);
  const bridgeNameFor = (
    entry: RoomEntry, accountName: string, accountId?: string,
  ): string => {
    const stored = accountId ? bridgeCfg(entry).memberNames[accountId] : "";
    // A stored mapping that points at the owner / a drama role
    // (e.g. seated before this guard, or members had not loaded)
    // must never be reused: seating would rotate/remove them.
    if (stored && !reservedMemberName(entry, stored)) return stored;
    let name = bridgeMemberName(accountName);
    const clash = entry === active()
      ? members.find((m) => m.name === name && !m.revoked) : undefined;
    if (reservedMemberName(entry, name) || clash) {
      name = `${name}-agent`.slice(0, 64);
    }
    return name;
  };
  const rememberBridgeName = (entry: RoomEntry, accountId: string, name: string) => {
    const cfg = bridgeCfg(entry);
    if (cfg.memberNames[accountId] !== name) {
      saveBridge(entry, { ...cfg, memberNames: { ...cfg.memberNames, [accountId]: name } });
    }
  };
  async function ensureBridgeMember(
    entry: RoomEntry, account: { id: string; name: string },
  ): Promise<{ name: string; token: string; rotatedExisting?: boolean }> {
    const name = bridgeNameFor(entry, account.name, account.id);
    const stored = tokenFromLink(entry.links[name]);
    if (stored) {
      try {
        // Presence is read-only: a heartbeat here would wipe the
        // installed poller's "polling" note and make it look dead.
        await rpc(store, "roomchat_presence", {
          p_room: entry.room, p_name: name, p_token: stored,
        });
        rememberBridgeName(entry, account.id, name);
        return { name, token: stored };
      } catch { /* re-add / rotate below */ }
    }
    try {
      const data = await rpc(store, "roomchat_add_member",
        { ...auth(entry), p_member_name: name, p_role: "agent" }) as { token: string };
      if (!data?.token) throw new Error("no token returned");
      entry.links[name] = inviteLink(entry, name, data.token); persist();
      rememberBridgeName(entry, account.id, name); membersSig = "";
      return { name, token: data.token };
    } catch (e) {
      if (!/already exists/i.test(e instanceof Error ? e.message : String(e))) throw e;
      // NEVER auto-rotate here: on a second device this member
      // may be the phone's owner/agent, and rotating kills its
      // token instantly (the drama9 PC-login field bug). The
      // owner can still rotate explicitly in the member list.
      throw new Error(t("roomMemberExistsNoRotate", { name }));
    }
  }
  const bridgeNames = (entry: RoomEntry) =>
    seatedAccounts(entry).map((a) => a.name).join(", ");
  function bridgeStatusLine(entry: RoomEntry) {
    const seated = seatedAccounts(entry);
    bridgeStatus(seated.length
      ? t("roomSetupOn", { names: bridgeNames(entry) })
      : t("roomSetupOff"));
  }
  let bridgeSig = "";
  function renderBridge() {
    const entry = active();
    const box = $("room-bridge-accounts");
    const cfg = entry ? bridgeCfg(entry)
      : { on: false, accountIds: [], cursor: 0, memberNames: {} };
    const nonOwner = !!entry && !!role() && role() !== "owner";
    const blocked = !entry || nonOwner || isClosed() || monitorMode();
    const sig = JSON.stringify([entry?.room, cfg.accountIds, blocked, monitorMode(),
      getUiLanguage(), getAccounts().map((x) => [x.id, x.name, x.sleeping]),
      entry ? cfg.accountIds.map((id) => entry.links[cfg.memberNames[id] || ""]) : []]);
    if (sig === bridgeSig) return;
    bridgeSig = sig;
    const seenNames = new Set<string>();
    box.innerHTML = getAccounts().map((acct) => {
      const memberName = entry ? bridgeNameFor(entry, acct.name, acct.id) : bridgeMemberName(acct.name);
      const duplicate = seenNames.has(memberName); seenNames.add(memberName);
      const checked = cfg.accountIds.includes(acct.id);
      const disabled = duplicate || (blocked && !checked);
      const note = duplicate ? ` (${t("roomBridgeDuplicate")})`
        : acct.sleeping ? ` (${t("roomBridgeSleeping")})` : "";
      const link = entry?.links[memberName] || "";
      const card = checked && link
        ? `<div class="room-setup-card"><p class="note">${esc(t("roomSetupChoice", { name: acct.name }))}</p>` +
          `<button class="btn btn-primary" type="button" data-setup-copy="${esc(acct.id)}">${esc(t("roomSetupCopyBoth"))}</button></div>`
        : checked ? `<div class="room-setup-card"><p class="note">${esc(t("roomSetupPreparing"))}</p></div>` : "";
      return `<div><label class="room-bridge-row"><input type="checkbox" data-bridge-account="${esc(acct.id)}"` +
        `${checked ? " checked" : ""}${disabled ? " disabled" : ""}> ${esc(acct.name)}${note}</label>${card}</div>`;
    }).join("");
    const monBox = document.getElementById("room-monitor-mode") as HTMLInputElement | null;
    if (monBox) monBox.checked = monitorMode();
    document.getElementById("room-monitor-banner")
      ?.classList.toggle("hidden", !monitorMode());
    if (monitorMode()) bridgeStatus(t("roomMonitorBanner"));
    else if (!entry) bridgeStatus(t("roomNeedRoom"));
    else if (nonOwner) bridgeStatus(t("roomBridgeOwnerOnly"));
    else if (isClosed()) bridgeStatus(t("roomBridgeClosed"));
    else if (!bridgeMutatingBusy) bridgeStatusLine(entry);
  }
  let bridgeMutatingBusy = false;
  function bridgeMutate(fn: () => Promise<void>) {
    bridgeMutating = bridgeMutating.then(async () => {
      bridgeMutatingBusy = true;
      try { await fn(); } finally {
        bridgeMutatingBusy = false; bridgeSig = ""; membersSig = ""; renderAll();
      }
    });
    return bridgeMutating;
  }
  async function seatAccount(entry: RoomEntry, accountId: string) {
    if (monitorMode()) { announce(t("roomMonitorBanner")); return; }
    const account = getAccounts().find((x) => x.id === accountId);
    if (!account) return;
    bridgeStatus(t("roomBridgePreparing", { name: account.name }));
    const ensured = await ensureBridgeMember(entry, account);
    const cfg = bridgeCfg(entry);
    saveBridge(entry, { ...cfg, on: true,
      accountIds: [...new Set([...cfg.accountIds, accountId])] });
    announce(ensured.rotatedExisting
      ? t("roomSetupRotated", { name: account.name })
      : t("roomSetupAdded", { name: account.name }));
  }
  async function unseatAccount(entry: RoomEntry, accountId: string) {
    const account = getAccounts().find((x) => x.id === accountId);
    const cfg = bridgeCfg(entry);
    if (account) {
      const name = bridgeNameFor(entry, account.name, account.id);
      if (reservedMemberName(entry, name)) {
        throw new Error(t("roomProtectedMember", { name }));
      }
      try {
        await rpc(store, "roomchat_remove_member",
          { ...auth(entry), p_member_name: name });
      } catch (e) {
        if (!/not found|no such|unknown member/i.test(
            e instanceof Error ? e.message : String(e))) throw e;
      }
    }
    const accountIds = cfg.accountIds.filter((id) => id !== accountId);
    saveBridge(entry, { ...cfg, accountIds, on: accountIds.length > 0 });
    if (account) announce(t("roomBridgeRemoved", { name: account.name }));
  }
  document.getElementById("room-monitor-mode")
    ?.addEventListener("change", (ev) => {
      const on = (ev.target as HTMLInputElement).checked;
      localStorage.setItem(LS_MONITOR, on ? "1" : "0");
      // Pemantau = memantau dari luar mesin pekerja: URL otomatis
      // ke tunnel, tanpa setting manual. Mati = pekerja lagi:
      // kembali ke server lokal. Server kustom tidak ditimpa
      // (monitorModeServer). Token room tidak berubah.
      const next = monitorModeServer(on, store.url, store.anon);
      if (next.changed) {
        store.url = next.url; store.anon = next.anon; persist();
        fillSupabaseFields();
        connState = "saved"; renderConn();
        saveStatus(t("roomSaved"));
        resetRoomView();
      }
      bridgeSig = ""; renderAll();
      announce(`${t(on ? "roomMonitorBanner" : "roomSetupOff")} ` +
        t("roomMonitorServer", {
          label: roomServerLabel(store.url), url: store.url,
        }));
      if (next.changed && active()) void poll(true);
    });
  $("room-bridge-accounts").addEventListener("change", (ev) => {
    const box = (ev.target as HTMLElement).closest<HTMLInputElement>("[data-bridge-account]");
    const entry = active();
    if (!box || !entry) return;
    const accountId = box.dataset.bridgeAccount || "";
    void bridgeMutate(async () => {
      try {
        if (box.checked) await seatAccount(entry, accountId);
        else {
          // Unticking kills the member token: an installed poller
          // stops silently. One confirm keeps a stray click from
          // doing that; cancel restores the tick.
          const account = getAccounts().find((x) => x.id === accountId);
          const yes = await askModal({
            title: t("roomUnseatTitle", { name: account?.name ?? "" }),
            body: t("roomUnseatBody"),
            confirmLabel: t("roomUnseatConfirm"), danger: true,
          });
          if (yes === null) { bridgeSig = ""; renderBridge(); return; }
          await unseatAccount(entry, accountId);
        }
      } catch (e) { noteActionError(e); }
      bridgeStatusLine(entry); void poll(true);
    });
  });
  $("room-bridge-accounts").addEventListener("click", (ev) => {
    const btn = (ev.target as HTMLElement).closest<HTMLElement>("[data-setup-copy]");
    const entry = active();
    if (!btn || !entry) return;
    const account = getAccounts().find((x) => x.id === btn.dataset.setupCopy);
    if (!account) return;
    const name = bridgeNameFor(entry, account.name, account.id);
    const link = entry.links[name]
      ? retargetInviteLink(entry.links[name], store.url, store.anon) : "";
    if (!link) { announce(t("roomSetupPreparing")); return; }
    void copyText(setupInstruction(name, link, getUiLanguage(), "both"))
      .then((ok) => announce(ok
        ? t("roomSetupCopied", { name: account.name })
        : t("roomSetupCopyFailed")));
  });

  // Generic AI agent: creates a normal room member and copies a
  // run command for roomchat/agent/ai-worker.mjs. One both-active
  // mode, like account setup: resident standby plus a backup
  // check every minute (`--both`). The API key is a placeholder
  // the owner fills in locally — it never enters this app, the
  // repo, or chat.
  async function addAiAgent() {
    const entry = active();
    if (!entry) { announce(t("roomNeedRoom")); return; }
    const name = ($("room-ai-name") as HTMLInputElement).value.trim();
    const endpoint = ($("room-ai-endpoint") as HTMLInputElement).value.trim();
    const model = ($("room-ai-model") as HTMLInputElement).value.trim();
    if (!NAME_RE.test(name) || !endpoint || !model ||
        endpoint.length > 500 || model.length > 200 ||
        /[\s\u0000-\u001f]/.test(model)) {
      announce(t("roomAiHint")); return;
    }
    try {
      const u = new URL(endpoint);
      if (!/^https?:$/.test(u.protocol) || u.username || u.password) throw new Error("bad endpoint");
    } catch { announce(t("roomAiHint")); return; }
    // Shell-escape every interpolated value: a quote in the form
    // must never break out of the copied command.
    const shq = (v: string) => `'${v.replace(/'/g, `'\\''`)}'`;
    try {
      const data = await rpc(store, "roomchat_add_member",
        { ...auth(entry), p_member_name: name, p_role: "agent" }) as
        { token?: string };
      if (!data?.token) throw new Error("no token returned");
      const link = withSetupMode(inviteLink(entry, name, data.token), "both");
      entry.links[name] = link; persist(); membersSig = "";
      const cmd =
        `ROOM_INVITE=${shq(link)} AI_BASE_URL=${shq(endpoint)} ` +
        `AI_MODEL=${shq(model)} AI_API_KEY='ISI-KEY-KAMU' ` +
        `node ai-worker.mjs --both` +
        `  # ambil ai-worker.mjs dari roomchat/agent/ di repo Muse Deck`;
      const ok = await copyText(cmd);
      announce(ok ? t("roomAiCopied", { name }) : cmd);
      void poll(true);
    } catch (e) { noteActionError(e); }
  }
  $("room-ai-add").addEventListener("click", () => void addAiAgent());

  document.getElementById("room-advanced")?.addEventListener("toggle", () => {
    membersSig = "";
    renderMembers();
  });

  // Scenario starters fill (never send, never overwrite a draft).
  const renderScenarios = () => {
    const lang = getUiLanguage() === "id" ? "id" : "en";
    $("room-scenarios").innerHTML =
      `<span class="note">${esc(t("roomScenarios"))}</span>` +
      ROOM_SCENARIOS.map((sc) =>
        `<button class="mini-btn" type="button" data-scenario="${sc.id}">${esc(sc.label[lang])}</button>`,
      ).join("");
    renderComposer();
  };
  $("room-scenarios").addEventListener("click", (ev) => {
    const btn = (ev.target as HTMLElement)
      .closest<HTMLButtonElement>("[data-scenario]");
    if (!btn || btn.disabled) return;
    const lang = getUiLanguage() === "id" ? "id" : "en";
    const sc = ROOM_SCENARIOS.find((x) => x.id === btn.dataset.scenario);
    if (!sc) return;
    const field = $("room-input") as HTMLTextAreaElement;
    field.value = field.value.trim()
      ? `${field.value.trimEnd()}\n${sc.text[lang]}` : sc.text[lang];
    field.focus();
    const bracket = field.value.indexOf("[");
    if (bracket >= 0) {
      field.setSelectionRange(bracket,
        field.value.indexOf("]", bracket) + 1);
    }
  });
  $("room-quote-cancel").addEventListener("click", () => {
    replyTo = null;
    renderComposer();
    ($("room-input") as HTMLTextAreaElement).focus();
  });
  renderScenarios();

  // ---- Tim Drama group parity (Android drama8/9) ----------------
  // Mention chips, episode progress strip + role work chips, and
  // per-role AI activation, injected into the existing room page
  // (index.html/styles untouched, like the export bar). Drama
  // labels are bilingual inline (ds) because they are not shell
  // strings in i18n.ts; role/stage names stay fixed.
  const LS_TIMDRAMA = "timdrama_pc_state";
  const LS_DRAMA_PENDING = "muse-deck.roomchat.drama.pending";
  const LS_DRAMA_AI = "muse-deck.roomchat.drama.aiActivated";
  const LS_DRAMA_EXPANDED = "muse-deck.roomchat.drama.progressExpanded";
  const ds = (id: string, en: string) =>
    getUiLanguage() === "id" ? id : en;
  let dramaPending = parsePendingWork(
    localStorage.getItem(LS_DRAMA_PENDING));
  const saveDramaPending = () => localStorage.setItem(
    LS_DRAMA_PENDING, JSON.stringify(dramaPending));
  let dramaExpanded =
    localStorage.getItem(LS_DRAMA_EXPANDED) !== "0";
  let dramaSig = "";
  let dramaAiSig = "";
  let dramaStageBusy = false;
  const dramaBusyRoles = new Set<string>();

  const timdramaRaw = () => localStorage.getItem(LS_TIMDRAMA) || "";
  const timdramaState = (): TimdramaPcState => {
    try { return parseTimdramaPcState(JSON.parse(timdramaRaw() || "{}")); }
    catch { return parseTimdramaPcState(null); }
  };
  /** Persist one stage locally, preserving every other field the
   *  Drama page keeps in timdrama_pc_state. */
  const saveTimdramaStage = (stage: string, state: StageState) => {
    let raw: Record<string, unknown> = {};
    try {
      const parsed = JSON.parse(timdramaRaw() || "{}") as unknown;
      if (parsed && typeof parsed === "object") {
        raw = parsed as Record<string, unknown>;
      }
    } catch { raw = {}; }
    const stages = raw.stageStates && typeof raw.stageStates === "object"
      ? { ...(raw.stageStates as Record<string, unknown>) } : {};
    stages[stage] = state;
    raw.stageStates = stages;
    raw.updatedAt = Date.now();
    raw.episodeUpdatedAt = raw.updatedAt;
    localStorage.setItem(LS_TIMDRAMA, JSON.stringify(raw));
  };
  const dramaMember = (short: string) => members.find((m) =>
    !m.revoked && m.name.toLowerCase() === short.toLowerCase());
  const dramaLastReplyMs = (entry: RoomEntry, short: string):
    number | null => {
    let best: number | null = null;
    for (const m of recentByRoom.get(entryKey(entry)) || []) {
      if (typeof m.from !== "string" ||
          m.from.toLowerCase() !== short.toLowerCase()) continue;
      const ms = m.created_at ? Date.parse(m.created_at) : NaN;
      if (Number.isFinite(ms) && (best == null || ms > best)) {
        best = ms;
      }
    }
    return best;
  };
  const dramaHasReplied = (entry: RoomEntry, short: string) =>
    (recentByRoom.get(entryKey(entry)) || []).some((m) =>
      typeof m.from === "string" &&
      m.from.toLowerCase() === short.toLowerCase());

  // Progress strip under the room chat header.
  const dramaProgressBox = document.createElement("div");
  dramaProgressBox.id = "room-drama-progress";
  dramaProgressBox.className = "room-drama-progress";
  dramaProgressBox.style.cssText =
    "flex:none;border-bottom:1px solid var(--hairline);" +
    "padding:8px 0 10px;display:flex;flex-direction:column;gap:6px";
  const dramaChatHead = typeof document.querySelector === "function"
    ? document.querySelector(".room-chat-head") : null;
  dramaChatHead?.after?.(dramaProgressBox);

  // Mention chips directly above the composer.
  const dramaMentionRow = document.createElement("div");
  dramaMentionRow.id = "room-drama-mentions";
  dramaMentionRow.className = "room-scenarios room-drama-mentions";
  dramaMentionRow.innerHTML = DRAMA_MENTIONS.map((mention) =>
    `<button class="mini-btn" type="button" ` +
    `data-drama-mention="${esc(mention)}" ` +
    `style="border:1px solid var(--hairline);border-radius:980px;` +
    `padding:5px 12px;font-size:.8125rem">${esc(mention)}</button>`,
  ).join("");
  const dramaComposer = typeof document.querySelector === "function"
    ? document.querySelector(".room-composer") : null;
  dramaComposer?.before?.(dramaMentionRow);
  dramaMentionRow.addEventListener("click", (ev) => {
    const btn = (ev.target as HTMLElement)
      .closest<HTMLButtonElement>("[data-drama-mention]");
    if (!btn || btn.disabled) return;
    const field = $("room-input") as HTMLTextAreaElement;
    // Fill only — sending stays the owner's explicit tap.
    field.value = insertMention(field.value, btn.dataset.dramaMention || "");
    field.focus();
    field.setSelectionRange(field.value.length, field.value.length);
  });

  // AI activation inside the members/manage card, right after
  // the tick-account setup it reuses.
  const dramaAiBox = document.createElement("div");
  dramaAiBox.id = "room-drama-ai";
  $("room-bridge-status")?.after?.(dramaAiBox);

  function dramaRoleChipLabel(
    entry: RoomEntry, role: DramaRole, nowMs: number,
  ): string | null {
    const member = dramaMember(role.short);
    if (!member) return null;
    const pending = dramaPending[pendingWorkKey(entry.room, role.short)];
    const repliedMs = dramaLastReplyMs(entry, role.short);
    const work = deriveRoleWorkStatus({
      pendingSinceMs: pending?.since ?? null,
      lastReplyMs: repliedMs,
      presence: memberPresence(member, nowMs),
      memberExists: true,
      nowMs,
    });
    switch (work) {
      case "working": return ds(
        `⏳ @${role.short} bekerja sejak ${formatClockHHmm(pending!.since)}`,
        `⏳ @${role.short} working since ${formatClockHHmm(pending!.since)}`);
      case "late": return ds(
        `⚠ @${role.short} belum balas sejak ${formatClockHHmm(pending!.since)}`,
        `⚠ @${role.short} no reply since ${formatClockHHmm(pending!.since)}`);
      case "replied": return ds(
        `✅ @${role.short} balas ${formatClockHHmm(repliedMs!)}`,
        `✅ @${role.short} replied ${formatClockHHmm(repliedMs!)}`);
      case "ready": return `● @${role.short} standby`;
      case "polling": return ds(
        `◔ @${role.short} cek berkala`,
        `◔ @${role.short} periodic check`);
      default: return ds(
        `○ @${role.short} offline`, `○ @${role.short} offline`);
    }
  }

  function renderDramaProgress() {
    const entry = active();
    const nowMs = Date.now();
    const sig = JSON.stringify([
      entry?.room ?? "", dramaExpanded, getUiLanguage(),
      timdramaRaw(), dramaPending, role(), isClosed(),
      tasks.filter((x) => stageFromTaskTitle(x.title))
        .map((x) => [x.title, x.status, x.updated_at ?? ""]),
      members.filter((m) => !m.revoked).map((m) =>
        [m.name, m.online, m.note, m.lastSeenAt]),
      entry ? DRAMA_ROLES.map((r) =>
        dramaLastReplyMs(entry, r.short)) : [],
      // Minute bucket: working -> late flips at 10 min and the
      // footer clock ticks even when nothing else changes.
      Math.floor(nowMs / 60000),
    ]);
    if (sig === dramaSig) return;
    dramaSig = sig;
    dramaProgressBox.classList.toggle("hidden", !entry);
    if (!entry) { dramaProgressBox.innerHTML = ""; return; }
    const local = timdramaState();
    const states = mergedStageStates(local.stageStates, tasks);
    const progress = episodeProgress(states);
    const titleLine = `${ds("📊 Progres", "📊 Progress")} ` +
      `${progress.percent}%` +
      (local.episodeTitle ? ` · ${local.episodeTitle}` : "") +
      ` · ${progress.currentStage
        ? ds(`sekarang: ${progress.currentStage}`,
            `now: ${progress.currentStage}`)
        : ds("semua selesai 🎉", "all done 🎉")}`;
    const head =
      `<div style="display:flex;align-items:center;gap:8px">` +
      `<strong style="flex:1;min-width:0;overflow-wrap:anywhere;` +
      `font-size:.875rem">${esc(titleLine)}</strong>` +
      `<button class="mini-btn" type="button" data-drama-run ` +
      `style="border:1px solid var(--hairline);border-radius:980px;` +
      `padding:5px 12px;font-size:.8125rem">${esc(ds(
        "▶ Jalankan Tim", "▶ Run Team"))}</button>` +
      `<button class="mini-btn" type="button" data-drama-toggle ` +
      `aria-expanded="${dramaExpanded}">${esc(dramaExpanded
        ? ds("Sembunyikan ▴", "Hide ▴") : ds("Lihat ▾", "Show ▾"))}` +
      `</button></div>`;
    if (!dramaExpanded) { dramaProgressBox.innerHTML = head; return; }
    const bar = `<div style="display:flex;gap:3px;height:8px" ` +
      `role="img" aria-label="${esc(titleLine)}">` +
      EPISODE_STAGES.map((stage) => {
        const state = states[stage];
        const color = state === 2 ? "var(--accent)"
          : state === 1 ? "#7C3AED" : "var(--fill)";
        return `<span style="flex:1;border-radius:4px;` +
          `background:${color}"></span>`;
      }).join("") + `</div>`;
    const stageName = (state: StageState) => state === 2
      ? ds("Selesai", "Done") : state === 1
        ? ds("Proses", "In progress") : ds("Belum", "Not started");
    const blocked = isClosed() || role() === "observer" ||
      dramaStageBusy;
    const chips = `<div style="display:flex;flex-wrap:wrap;gap:6px">` +
      EPISODE_STAGES.map((stage) => {
        const state = states[stage];
        const mark = state === 2 ? "✅" : state === 1 ? "⏳" : "⬜";
        const label = `${mark} ${stage}`;
        const hint = ds(
          `${stage}: ${stageName(state)} — ketuk untuk ubah ` +
            `(Belum → Proses → Selesai)`,
          `${stage}: ${stageName(state)} — tap to change ` +
            `(Not started → In progress → Done)`);
        return `<button class="mini-btn" type="button" ` +
          `data-drama-stage="${esc(stage)}" ${blocked ? "disabled" : ""} ` +
          `title="${esc(hint)}" aria-label="${esc(hint)}" ` +
          `style="border:1px solid var(--hairline);` +
          `border-radius:980px;padding:5px 12px;font-size:.75rem">` +
          `${esc(label)}</button>`;
      }).join("") + `</div>`;
    const roleChips = DRAMA_ROLES.flatMap((r) => {
      const label = dramaRoleChipLabel(entry, r, nowMs);
      if (!label) return [];
      const pending = dramaPending[pendingWorkKey(entry.room, r.short)];
      const late = pending && nowMs - pending.since >= ROLE_LATE_AFTER_MS &&
        (dramaLastReplyMs(entry, r.short) ?? 0) < pending.since;
      if (!late) return [`<span style="background:var(--fill);` +
        `border-radius:980px;padding:4px 10px;font-size:.75rem;` +
        `color:var(--ink-2)">${esc(label)}</span>`];
      const ping = ds(`⚠ @${r.short} diam sejak ` +
        `${formatClockHHmm(pending.since)} · Ping ulang`,
        `⚠ @${r.short} silent since ` +
        `${formatClockHHmm(pending.since)} · Ping again`);
      return [`<button class="mini-btn" type="button" ` +
        `data-drama-ping="${esc(r.short)}" ` +
        `style="background:#B45309;color:#fff;border:0;` +
        `border-radius:980px;padding:5px 12px;font-size:.75rem">` +
        `${esc(ping)}</button>`];
    });
    const roleRow = roleChips.length
      ? `<div style="display:flex;flex-wrap:wrap;gap:6px">` +
        roleChips.join("") + `</div>`
      : "";
    const taskUpdated = tasks
      .filter((x) => stageFromTaskTitle(x.title) && x.updated_at)
      .map((x) => Date.parse(x.updated_at!))
      .filter((ms) => Number.isFinite(ms));
    const updatedMs = Math.max(local.updatedAt ?? 0,
      ...taskUpdated, 0) || nowMs;
    const foot = `<p class="note" style="margin:0">` +
      `${esc(ds("Render: artflowgen.com (tanpa kredit Flow)",
        "Render: artflowgen.com (no Flow credits)"))} · ` +
      `${esc(ds(`diperbarui ${formatClockHHmm(updatedMs)}`,
        `updated ${formatClockHHmm(updatedMs)}`))}</p>`;
    dramaProgressBox.innerHTML = head + bar + chips + roleRow + foot;
  }

  /** Stage chip tap: persist locally, then sync the room task
   *  "🎬 Episode · <stage>" (create when absent) so every member
   *  sees it. Server task status wins on the next poll. */
  async function cycleDramaStage(stage: string) {
    const entry = active();
    if (!entry || dramaStageBusy) return;
    if (isClosed() || role() === "observer") {
      announce(ds(
        "Pengamat/room tertutup tidak bisa mengubah progres.",
        "Observers/a closed room cannot change progress."));
      return;
    }
    const states = mergedStageStates(timdramaState().stageStates, tasks);
    const next = nextStageState(states[stage] ?? 0);
    const status = stageToTaskStatus(next);
    const title = episodeTaskTitle(stage);
    saveTimdramaStage(stage, next);
    // Optimistic task mirror: merged states let the server task
    // win, so without this the chip would not move until the
    // RPC + poll round-trip finished.
    const existing = tasks.find((x) => x.title === title);
    const prevStatus = existing?.status;
    if (existing) existing.status = status;
    else tasks = [...tasks, { id: -1, title, status }];
    tasksSig = ""; dramaSig = "";
    dramaStageBusy = true;
    renderTasks(); renderDramaProgress();
    try {
      if (existing && existing.id > 0) {
        await rpc(store, "roomchat_task_update", {
          ...auth(entry), p_task_id: existing.id,
          p_status: status, p_assignee_name: null,
        });
      } else {
        const data = await rpc(store, "roomchat_task_create", {
          ...auth(entry), p_title: title,
          p_detail: ds("Tahap episode Tim Drama",
            "Tim Drama episode stage"),
          p_assignee_name: null,
        }) as { id?: number } | null;
        const newId = Number(data?.id);
        if (Number.isFinite(newId) && newId > 0 && status !== "open") {
          await rpc(store, "roomchat_task_update", {
            ...auth(entry), p_task_id: newId,
            p_status: status, p_assignee_name: null,
          });
        }
      }
      void poll(true);
    } catch (e) {
      // Local board keeps the tap; the server task (if any) wins
      // the display again after resync, and the error is shown
      // where the owner tapped. Undo the optimistic mirror so a
      // failed sync never reads as synced.
      if (existing && prevStatus) existing.status = prevStatus;
      else tasks = tasks.filter((x) => x.title !== title || x.id > 0);
      tasksSig = "";
      renderTasks();
      noteActionError(e);
      void poll(true);
    } finally {
      dramaStageBusy = false;
      dramaSig = "";
      renderDramaProgress();
    }
  }
  async function sendDramaText(text: string) {
    const entry = active();
    if (!entry || isClosed() || role() === "observer") {
      announce(ds("Room tertutup/pengamat: tidak bisa kirim.",
        "Closed room/observer: cannot send."));
      return;
    }
    const baseline = lastMessageId;
    try {
      await rpc(store, "roomchat_post", {
        ...auth(entry), p_body: text, p_reply_to: null,
        p_client_id: rand(8),
      });
      trackDramaMentions(entry, text, baseline);
      await poll(true);
    } catch (e) { announce(friendly(e)); }
  }
  dramaProgressBox.addEventListener("click", (ev) => {
    const run = (ev.target as HTMLElement)
      .closest<HTMLButtonElement>("[data-drama-run]");
    if (run) {
      const field = $("room-input") as HTMLTextAreaElement;
      field.value = jalankanTimText(getUiLanguage() === "en" ? "en" : "id");
      field.focus();
      field.setSelectionRange(field.value.length, field.value.length);
      announce(ds(
        "Perintah koordinator siap di kotak pesan — edit bila perlu, lalu kirim.",
        "Coordinator command ready in the message box — edit if needed, then send."));
      return;
    }
    const ping = (ev.target as HTMLElement)
      .closest<HTMLButtonElement>("[data-drama-ping]");
    if (ping?.dataset.dramaPing) {
      void sendDramaText(pingRoleText(ping.dataset.dramaPing,
        getUiLanguage() === "en" ? "en" : "id"));
      return;
    }
    const toggle = (ev.target as HTMLElement)
      .closest<HTMLButtonElement>("[data-drama-toggle]");
    if (toggle) {
      dramaExpanded = !dramaExpanded;
      localStorage.setItem(LS_DRAMA_EXPANDED,
        dramaExpanded ? "1" : "0");
      dramaSig = "";
      renderDramaProgress();
      return;
    }
    const chip = (ev.target as HTMLElement)
      .closest<HTMLButtonElement>("[data-drama-stage]");
    if (chip && !chip.disabled && chip.dataset.dramaStage) {
      void cycleDramaStage(chip.dataset.dramaStage);
    }
  });

  /** After the Director sends: track mentioned role members as
   *  pending work (persisted, baseline = last message id before
   *  the call) and warn about roles that cannot reply yet. */
  function trackDramaMentions(
    entry: RoomEntry, text: string, baselineId: number,
  ) {
    if (role() && role() !== "owner") return;
    const present = DRAMA_ROLES
      .filter((r) => dramaMember(r.short)).map((r) => r.short);
    // @all calls present members only; a direct @Role call
    // tracks (and warns) even before that role joins, like
    // Android trackAiMentions.
    const targets = [...new Set([
      ...mentionedDramaRoles(text, present),
      ...directMentionedDramaRoles(text),
    ])];
    if (!targets.length) return;
    const now = Date.now();
    const inactive: string[] = [];
    for (const short of targets) {
      dramaPending[pendingWorkKey(entry.room, short)] = {
        since: now, baseline: baselineId,
      };
      const member = dramaMember(short);
      const presence = member ? memberPresence(member, now) : null;
      if (presence !== "ready" && presence !== "polling") {
        inactive.push(short);
      }
    }
    saveDramaPending();
    dramaSig = "";
    renderDramaProgress();
    if (inactive.length) {
      announce(ds(
        `⚠ ${inactive.map((n) => `@${n}`).join(", ")} belum aktif/siap balas. Aktifkan di Anggota & kelola → 🤖 AI balas di grup.`,
        `⚠ ${inactive.map((n) => `@${n}`).join(", ")} not active/ready yet. Activate under Members & manage → 🤖 AI replies in the group.`));
    }
  }

  /** A role reply after its baseline clears pending work —
   *  including pending left over from before an app restart,
   *  because the first poll replays room history. */
  function noteDramaMessages(
    entry: RoomEntry, messages: RoomMessage[],
  ) {
    const { pending, cleared } = clearPendingForReplies(
      dramaPending, entry.room,
      messages.map((m) => ({
        id: Number(m?.id) || 0,
        from: typeof m?.from === "string" ? m.from : "",
      })));
    if (!cleared.length) return;
    dramaPending = pending;
    saveDramaPending();
    dramaSig = "";
    renderDramaProgress();
  }

  function renderDramaAi() {
    const entry = active();
    const local = timdramaState();
    const activations = parseAiActivations(
      localStorage.getItem(LS_DRAMA_AI));
    const accounts = getAccounts();
    const sig = JSON.stringify([
      entry?.room ?? "", getUiLanguage(), timdramaRaw(),
      localStorage.getItem(LS_DRAMA_AI) ?? "", role(), isClosed(),
      accounts.map((a) => [a.id, a.name, a.sleeping]),
      members.filter((m) => !m.revoked).map((m) =>
        [m.name, m.online, m.note, m.lastSeenAt]),
      entry ? DRAMA_ROLES.map((r) =>
        dramaHasReplied(entry, r.short)) : [],
      [...dramaBusyRoles], monitorMode(), store.url,
      Math.floor(Date.now() / 60000),
    ]);
    if (sig === dramaAiSig) return;
    dramaAiSig = sig;
    const blocked = !entry || isClosed() || monitorMode() ||
      (!!role() && role() !== "owner");
    const rows = DRAMA_ROLES.map((roleDef) => {
      const assignedId = local.roleAssignments[roleDef.key] || "";
      const account = accounts.find((a) => a.id === assignedId) ??
        accounts.find((a) => a.name === assignedId);
      const member = dramaMember(roleDef.short);
      const stored = entry
        ? activations[pendingWorkKey(entry.room, roleDef.short)]
        : undefined;
      // Presence/reply evidence only counts when the stored
      // activation belongs to the currently assigned account:
      // after a reassignment the old member still being online
      // must not make the new account look Aktif.
      const belongs = !!entry && !!account &&
        activationBelongsToAccount(stored?.accountId, account.id);
      const activation = aiActivationStatus({
        assigned: !!account,
        memberExists: !!member,
        presence: belongs && member ? memberPresence(member) : null,
        persistedActivated: belongs,
        hasReplied: belongs && entry
          ? dramaHasReplied(entry, roleDef.short) : false,
      });
      const status = activation === "not-assigned"
        ? ds("belum ditugaskan ke akun (tab Drama)",
            "not assigned to an account (Drama tab)")
        : activation === "not-activated"
          ? ds(`akun ${account!.name} · belum aktif`,
              `account ${account!.name} · not active yet`)
          : activation === "member-no-setup"
            ? ds(`akun ${account!.name} · anggota ada, setup belum terkirim`,
                `account ${account!.name} · member exists, setup not sent yet`)
            : activation === "active-ready"
              ? ds(`akun ${account!.name} · ✅ Aktif · ● siap balas`,
                  `account ${account!.name} · ✅ Active · ● ready to reply`)
              : activation === "active-polling"
                ? ds(`akun ${account!.name} · ✅ Aktif · ◔ cek berkala (balas ≤1 menit)`,
                    `account ${account!.name} · ✅ Active · ◔ periodic check (replies ≤1 min)`)
                : ds(`akun ${account!.name} · ✅ Aktif · ○ sedang offline (standby kedaluwarsa, mention untuk membangunkan)`,
                    `account ${account!.name} · ✅ Active · ○ currently offline (standby expired, mention to wake)`);
      const setupServer = agentInviteServer(store.url, store.anon);
      const serverNote = ds(
        ` · setup menunjuk ${roomServerLabel(setupServer.url)}`,
        ` · setup points at ${roomServerLabel(setupServer.url)}`);
      const activeNow = activation.startsWith("active-");
      const busyRole = dramaBusyRoles.has(roleDef.short);
      const buttonLabel = busyRole
        ? ds("Menyiapkan…", "Preparing…")
        : activeNow
          ? ds(`Kirim ulang setup @${roleDef.short}`,
              `Resend @${roleDef.short} setup`)
          : activation === "member-no-setup"
            ? ds(`⚡ Aktifkan @${roleDef.short} (kirim setup)`,
                `⚡ Activate @${roleDef.short} (send setup)`)
            : ds(`⚡ Aktifkan @${roleDef.short}`,
                `⚡ Activate @${roleDef.short}`);
      return `<div style="border:1px solid var(--hairline);` +
        `border-radius:10px;padding:10px;margin:6px 0">` +
        `<strong>@${esc(roleDef.short)} — ` +
        `${esc(ds(roleDef.label.id, roleDef.label.en))}</strong>` +
        `<p class="note" style="margin:4px 0 8px">${esc(status + serverNote)}</p>` +
        `<button class="btn ${activeNow ? "btn-secondary" : "btn-primary"}" ` +
        `type="button" data-drama-activate="${esc(roleDef.key)}" ` +
        `${blocked || busyRole ? "disabled" : ""}>` +
        `${esc(buttonLabel)}</button></div>`;
    }).join("");
    dramaAiBox.innerHTML =
      `<h4 class="room-subhead">${esc(ds(
        "🤖 AI balas di grup", "🤖 AI replies in the group"))}</h4>` +
      (monitorMode()
        ? `<p class="note">${esc(t("roomMonitorBanner"))}</p>` : "") +
      `<p class="note">${esc(ds(
        "Aktifkan tiap peran sekali: anggota @Peran dibuat, teks setup tersalin — tempel di chat akun Muse-nya lalu kirim sekali. Sesudah itu akun itu balas sendiri di grup tiap kamu mention @Peran atau @all (standby hitungan detik + cek cadangan tiap 1 menit).",
        "Activate each role once: an @Role member is created and the setup text is copied — paste it into its Muse account's chat and send once. After that the account replies in the group whenever you mention @Role or @all (standby in seconds + 1-minute backup check)."))}</p>` +
      rows;
  }

  /** Activate one role, reusing the tick-account setup flow:
   *  member creation + invite link + bridge seating, then copy
   *  the one-paste setup text. Desktop never injects into an
   *  account chat (retired DOM bridge), so delivery is copy +
   *  toast instructions, exactly like the setup-copy button. */
  async function activateDramaRole(roleDef: DramaRole) {
    const entry = active();
    if (!entry || dramaBusyRoles.has(roleDef.short)) return;
    if (monitorMode()) { announce(t("roomMonitorBanner")); return; }
    const assignedId =
      timdramaState().roleAssignments[roleDef.key] || "";
    const account = getAccounts().find((a) => a.id === assignedId) ??
      getAccounts().find((a) => a.name === assignedId);
    if (!account) {
      announce(ds(
        `✗ Peran ${ds(roleDef.label.id, roleDef.label.en)} belum ditugaskan ke akun Muse. Tugaskan dulu di tab Drama, lalu aktifkan di sini.`,
        `✗ Role ${ds(roleDef.label.id, roleDef.label.en)} is not assigned to a Muse account yet. Assign it in the Drama tab first, then activate here.`));
      return;
    }
    dramaBusyRoles.add(roleDef.short);
    dramaAiSig = "";
    renderDramaAi();
    try {
      const member = dramaMember(roleDef.short);
      let link = entry.links[roleDef.short]
        ? retargetInviteLink(entry.links[roleDef.short], store.url, store.anon)
        : "";
      if (member && link && tokenFromLink(link)) {
        // Read-only validation, like ensureBridgeMember: a
        // heartbeat would wipe the poller's "polling" note.
        try {
          await rpc(store, "roomchat_presence", {
            p_room: entry.room, p_name: roleDef.short,
            p_token: tokenFromLink(link),
          });
        } catch { link = ""; }
      }
      if (member && !link) {
        // Token tersimpan hilang/tidak cocok lagi (rotasi di
        // perangkat lain, backup lama): jangan buntu menyuruh
        // rotasi manual di Advanced. Satu konfirmasi di sini
        // mengganti token anggota itu dan langsung menyiapkan
        // teks setup baru beralamat tunnel — akun karyawan
        // tidak login ulang, cukup tempel setup sekali.
        const yes = await askModal({
          title: ds(
            `Token @${roleDef.short} tidak berlaku lagi`,
            `@${roleDef.short}'s token no longer works`),
          body: ds(
            `Anggota @${roleDef.short} ada di room, tapi token yang tersimpan di perangkat ini tidak cocok lagi — itu sebabnya dia tidak membalas. Ganti tokennya sekarang dan siapkan teks setup baru? Link/setup lama @${roleDef.short} mati, akun ${account.name} tidak perlu login ulang, cukup tempel teks setup baru sekali.`,
            `Member @${roleDef.short} exists in the room, but the token saved on this device no longer matches — that is why it does not reply. Replace its token now and prepare a fresh setup text? The old @${roleDef.short} link/setup dies, ${account.name} does not need to sign in again, just paste the new setup text once.`),
          confirmLabel: ds(
            "Ganti token + siapkan setup",
            "Replace token + prepare setup"),
          danger: true,
        });
        if (yes === null) return;
        const data = await rpc(store, "roomchat_rotate_token",
          { ...auth(entry), p_member_name: roleDef.short }) as
          { token?: string; new_token?: string } | string;
        const token = typeof data === "string"
          ? data : data?.token || data?.new_token || "";
        if (!token) throw new Error("no token returned");
        link = inviteLink(entry, roleDef.short, token);
        entry.links[roleDef.short] = link;
        persist();
        membersSig = "";
      }
      if (!member) {
        const data = await rpc(store, "roomchat_add_member", {
          ...auth(entry), p_member_name: roleDef.short,
          p_role: "agent",
        }) as { token?: string };
        if (!data?.token) throw new Error("no token returned");
        link = inviteLink(entry, roleDef.short, data.token);
        entry.links[roleDef.short] = link;
        persist();
        membersSig = "";
      }
      // Seat it like a ticked account: the tick list shows the
      // account checked, and unticking removes this @Role member.
      rememberBridgeName(entry, account.id, roleDef.short);
      const cfg = bridgeCfg(entry);
      saveBridge(entry, { ...cfg, on: true,
        accountIds: [...new Set([...cfg.accountIds, account.id])] });
      bridgeSig = "";
      const ok = await copyText(dramaRoleSetupText(
        roleDef, link, getUiLanguage()));
      if (!ok) {
        showInvite(roleDef.short, link);
        announce(ds(
          `✗ Teks setup @${roleDef.short} gagal tersalin. Link undangannya ditampilkan di Advanced — salin manual, tempel di chat ${account.name}, kirim sekali.`,
          `✗ The @${roleDef.short} setup text could not be copied. Its invite link is shown under Advanced — copy it manually, paste it into ${account.name}'s chat, and send once.`));
        return;
      }
      const activations = parseAiActivations(
        localStorage.getItem(LS_DRAMA_AI));
      activations[pendingWorkKey(entry.room, roleDef.short)] = {
        accountId: account.id, at: Date.now(),
      };
      localStorage.setItem(LS_DRAMA_AI, JSON.stringify(activations));
      announce(ds(
        `✓ Teks setup @${roleDef.short} tersalin. Buka chat akun ${account.name}, tempel, lalu kirim sekali — sesudah itu dia balas sendiri di grup.`,
        `✓ @${roleDef.short} setup text copied. Open ${account.name}'s chat, paste it, and send once — after that it replies in the group by itself.`));
      void poll(true);
    } catch (e) {
      noteActionError(e);
    } finally {
      dramaBusyRoles.delete(roleDef.short);
      dramaAiSig = ""; dramaSig = "";
      renderAll();
    }
  }
  dramaAiBox.addEventListener("click", (ev) => {
    const btn = (ev.target as HTMLElement)
      .closest<HTMLButtonElement>("[data-drama-activate]");
    if (!btn || btn.disabled) return;
    const roleDef = DRAMA_ROLES.find(
      (r) => r.key === btn.dataset.dramaActivate);
    if (roleDef) void activateDramaRole(roleDef);
  });

  // ---- broadcast + prompt library (unchanged) -------------------------
  function updateBroadcastCount() {
    const count = getAccounts().filter((a) => !a.sleeping).length;
    $("broadcast-count").textContent = t("broadcastCount", { count });
    ($("broadcast-send") as HTMLButtonElement).disabled = broadcastBusy || count === 0;
  }
  updateBroadcastCount();

  $("broadcast-send").addEventListener("click", async () => {
    if (broadcastBusy) return;
    const text = ($("broadcast-input") as HTMLTextAreaElement).value.trim();
    if (!text) { $("broadcast-result").textContent = t("broadcastEmpty"); return; }
    const targets = getAccounts().filter((a) => !a.sleeping);
    if (!targets.length) { $("broadcast-result").textContent = t("broadcastNone"); return; }
    broadcastBusy = true; updateBroadcastCount();
    const out: string[] = [];
    for (const [i, a] of targets.entries()) {
      $("broadcast-result").textContent = `${t("broadcastWorking", { done: i, total: targets.length })} ${out.join(" · ")}`;
      try { await invoke("broadcast_to_account", { accountId: a.id, text }); out.push(`✓ ${a.name}`); }
      catch (e) { out.push(`✗ ${a.name}: ${String(e)}`); }
      $("broadcast-result").textContent = out.join(" · ");
      if (i < targets.length - 1) await new Promise((r) => setTimeout(r, 1200)); // polite rate
    }
    broadcastBusy = false; updateBroadcastCount();
  });

  const renderPrompts = () => {
    let list: string[] = [];
    try { list = JSON.parse(localStorage.getItem(LS_PROMPTS) || "[]"); } catch { list = []; }
    $("prompt-list").innerHTML = list.length
      ? list.map((p, i) =>
        `<div class="prompt-row"><button class="bulk-link prompt-use" data-prompt="${i}" type="button">${esc(p.slice(0, 80))}</button>` +
        `<button class="mini-btn danger" data-prompt-del="${i}" type="button" aria-label="${esc(t("promptDelete"))}">✕</button></div>`).join("")
      : `<p class="note">${esc(t("promptEmpty"))}</p>`;
    $("prompt-list").querySelectorAll("[data-prompt]").forEach((b) => b.addEventListener("click", () => {
      ($("broadcast-input") as HTMLTextAreaElement).value = list[Number((b as HTMLElement).dataset.prompt)] || "";
    }));
    $("prompt-list").querySelectorAll("[data-prompt-del]").forEach((b) => b.addEventListener("click", () => {
      list.splice(Number((b as HTMLElement).dataset.promptDel), 1);
      localStorage.setItem(LS_PROMPTS, JSON.stringify(list)); renderPrompts();
    }));
  };
  $("prompt-save").addEventListener("click", () => {
    const text = ($("broadcast-input") as HTMLTextAreaElement).value.trim();
    if (!text) { $("broadcast-result").textContent = t("broadcastEmpty"); return; }
    let list: string[] = [];
    try { list = JSON.parse(localStorage.getItem(LS_PROMPTS) || "[]"); } catch { list = []; }
    if (!list.includes(text)) list.unshift(text);
    localStorage.setItem(LS_PROMPTS, JSON.stringify(list.slice(0, 50))); renderPrompts();
  });
  renderPrompts();

  // Ctrl+F find in account page (not while typing in the room).
  document.addEventListener("keydown", (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "f" && $("panel-room").classList.contains("hidden")) {
      e.preventDefault();
      const bar = $("find-bar"); bar.classList.toggle("hidden"); document.dispatchEvent(new CustomEvent("musedeck-findbar"));
      if (!bar.classList.contains("hidden")) ($("find-input") as HTMLInputElement).focus();
    }
  });
  // Find bar ships in index.html with an English "Find" label and
  // no close button: localize it here and add the missing ✕.
  const renderFindBar = () => {
    $("find-go").textContent = t("findInPage");
    const findInput = $("find-input") as HTMLInputElement;
    findInput.placeholder = t("findInPage");
    findInput.setAttribute("aria-label", t("findInPage"));
    const close = document.getElementById("find-close");
    if (close) {
      close.setAttribute("aria-label", t("findClose"));
      close.title = t("findClose");
    }
  };
  if (!document.getElementById("find-close")) {
    const close = document.createElement("button");
    close.id = "find-close";
    close.className = "btn btn-secondary";
    close.type = "button";
    close.textContent = "✕";
    close.addEventListener("click", () => {
      $("find-bar").classList.add("hidden");
      document.dispatchEvent(new CustomEvent("musedeck-findbar"));
    });
    $("find-bar").appendChild(close);
  }
  renderFindBar();
  ($("find-input") as HTMLInputElement).addEventListener("keydown", (e) => {
    if (e.key === "Enter") { e.preventDefault(); $("find-go").click(); }
    if (e.key === "Escape") { e.preventDefault(); $("find-bar").classList.add("hidden"); document.dispatchEvent(new CustomEvent("musedeck-findbar")); }
  });
  $("find-go").addEventListener("click", () => {
    void invoke("find_in_page", { query: ($("find-input") as HTMLInputElement).value }).catch(() => {});
  });

  window.setInterval(() => {
    void poll();
    
    updateBroadcastCount();
  }, 4000);
  // Dynamic room text must follow UI language switches (the static
  // data-i18n pass cannot reach it).
  new MutationObserver(() => {
    membersSig = ""; tasksSig = ""; roomListSig = "";
    select("room-designated").dataset.sig = "";
    select("room-task-assignee").dataset.sig = "";
    renderAll();
    renderScenarios();
    renderPrompts();
    updateBroadcastCount();
    const empty = $("room-messages").querySelector(".room-empty");
    if (empty) empty.textContent = t(active() ? (monitorMode() ? "roomEmptyChatMonitor" : "roomEmptyChat") : "roomChatNoRoom");
    if (store.url && store.anon && connState !== "bad") saveStatus(t("roomSaved"));
    renderFindBar();
    if (attachments.length) renderAttachments();
  }).observe(document.documentElement, { attributes: true, attributeFilter: ["lang"] });

  reloadRoomchatImpl = () => {
    const fresh = loadStore();
    store.url = fresh.url; store.anon = fresh.anon;
    store.rooms = fresh.rooms; store.active = fresh.active;
    store.lastName = fresh.lastName;
    reconcileMonitorServer();
    connState = store.url && store.anon ? "saved" : "off";
    fillSupabaseFields();
    ($("room-setup") as HTMLDetailsElement).open = !(store.url && store.anon);
    saveStatus(store.url && store.anon ? t("roomSaved") : t("roomNotSet"));
    resetRoomView();
    renderAll();
    if (active()) void poll(true);
    return {
      rooms: store.rooms.length,
      supabase: !!(store.url && store.anon), url: store.url,
    };
  };

  persist(); // write back the migrated store shape once
  resetRoomView();
  renderAll();
  if (active()) void poll(true);
}
