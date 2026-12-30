import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { PROVIDERS, providerById } from "./providers";
import { applyStaticI18n, setUiLanguage, t, uiLanguage, type UiLanguage } from "./i18n";
import { copyTextToClipboard, hasSavedRoom, initRoomchat, reloadRoomchatFromStorage } from "./roomchat";
import { androidRoomsToDesktop, desktopRoomsToAndroid } from "./timdrama-backup-rooms";
import {
  defaultRoomServer, resolveImportedRoomServer, roomServerLabel,
  roomUrlsNeedServerChoice,
} from "./room-server";
import { renderDramaPage, toAndroidPrefs, fromAndroidPrefs, saveDramaState, loadDramaState, type DramaPageHandle } from "./drama";
import "./drama.css";
import { shouldShowWhatsNew, WHATS_NEW_VERSION } from "./whatsnew";

interface Account {
  id: string;
  name: string;
  profileId: string;
  lastUrl: string | null;
  email: string | null;
  emailAutofill: boolean;
  lastActiveAt: number | null;
  hasStoredCookie: boolean;
  sessionStatus: string;
  sleeping: boolean;
  /** Backend pin state, when the backend provides it. */
  pinned?: boolean;
  /** Agent radar state: "idle" | "working" | "done" | "stuck" |
   *  "waiting-approval" | "unknown" (heuristic, from page signals;
   *  "stuck" is derived and labelled as a guess in the UI). */
  agentStatus?: unknown;
  agent_status?: unknown;
  /** Unix seconds when the current agent status began. */
  statusSince?: number | null;
  /** Usage from the account's own Muse Usage screen; null
   *  until seen. Never estimated. */
  weeklyUsedPct?: number | null;
  additionalMillions?: number | null;
  /** Auto-approve settings for this account (off by default). */
  autoApprove?: AutoApproveConfig;
  /** Folder grouping this account, or null/undefined ungrouped. */
  folderId?: string | null;
}

interface AutoApproveConfig {
  enabled: boolean;
  smart?: boolean;
  warned: boolean;
  trustedSites: string[];
  trustedCategories: string[];
  trustedChats: string[];
}

interface PendingAutoApproveCard {
  accountId: string;
  fingerprint: string;
  site: string;
  category: string | null;
  chat: string;
  summary: string;
  checkout: boolean;
  firstSeen: number;
}

interface AutoApproveLogEntry {
  ts: number;
  accountId: string;
  site: string;
  category: string | null;
  chat: string;
  summary: string;
  matchedBy: string;
}

interface AltProfileMeta {
  id: string;
  name: string;
  kind: string; // "vless" | "vmess" | "ssh"
  host: string;
  port: number;
  summary: string;
  username: string | null;
  hostKeyFingerprint: string | null;
}

interface VpnProfileMeta {
  id: string;
  name: string;
  provider: string;
  endpointHost: string;
  endpointPort: number;
  needsReimport: boolean;
}

type RoutePref =
  | { kind: "direct" }
  | { kind: "vpn" }
  | { kind: "manual"; proxyType: string; host: string; port: number; username: string }
  | { kind: "xray"; profileId: string }
  | { kind: "ssh"; profileId: string };

interface IsolationSettings {
  timezoneMode: string;
  customTimezone: string;
  languageMode: string;
  customLanguage: string;
  geolocation: string;
  blockWebrtc: boolean;
}

interface EffectiveIsolation {
  timezone: string | null;
  language: string | null;
  geolocation: string;
  latitude: number | null;
  longitude: number | null;
  blockWebrtc: boolean;
  microphone: string;
  camera: string;
  source: string;
}

interface MediaPermission {
  accountId: string;
  host: string;
  kind: string;
  decision: string;
}

const TIMEZONES = [
  "UTC", "Asia/Singapore", "Australia/Sydney", "Australia/Melbourne",
  "Australia/Perth", "Australia/Brisbane", "Pacific/Auckland", "Asia/Tokyo",
  "Asia/Seoul", "Asia/Hong_Kong", "Asia/Taipei", "Asia/Kuala_Lumpur",
  "Asia/Jakarta", "Asia/Bangkok", "Asia/Manila", "Asia/Ho_Chi_Minh",
  "Asia/Kolkata", "Asia/Dubai", "Europe/London", "Europe/Dublin",
  "Europe/Paris", "Europe/Berlin", "Europe/Amsterdam", "Europe/Zurich",
  "Europe/Bucharest", "Europe/Warsaw", "Europe/Oslo", "America/Mexico_City",
  "Europe/Stockholm", "Europe/Madrid", "Europe/Rome", "America/New_York",
  "America/Chicago", "America/Denver", "America/Los_Angeles",
  "America/Toronto", "America/Sao_Paulo", "Africa/Johannesburg",
];

const LANGUAGES = [
  "en-SG", "en-AU", "en-NZ", "en-GB", "en-US", "en-CA", "en-HK", "en-MY",
  "en-PH", "en-IN", "en-AE", "en-IE", "en-ZA", "id-ID", "ja-JP", "ko-KR",
  "zh-TW", "th-TH", "vi-VN", "fr-FR", "de-DE", "nl-NL", "de-CH", "sv-SE",
  "ro-RO", "pl-PL", "nb-NO", "es-MX", "es-ES", "it-IT", "pt-BR",
];

interface Snapshot {
  accounts: Account[];
  activeAccountId: string | null;
  profiles: VpnProfileMeta[];
  selectedProfileId: string | null;
  route: RoutePref;
  phase: "off" | "connecting" | "connected" | "failed";
  publicIp: string | null;
  directIp: string | null;
  message: string | null;
  encryptionAvailable: boolean;
  manualPasswordNeedsReentry: boolean;
  warnings: string[];
  theme: string;
  version: string;
  isolation: IsolationSettings;
  effectiveIsolation: EffectiveIsolation;
  zoom: number;
  checkUpdates: boolean;
  closeToTray: boolean;
  hotkey: string;
  lockEnabled: boolean;
  autoLockMinutes: number;
  locked: boolean;
  mediaPermissions: MediaPermission[];
  uiLanguage: string | null;
  tourDone: boolean;
  whatsNewSeenVersion: string | null;
  needsOnboarding: boolean;
  altProfiles: AltProfileMeta[];
  skippedUpdateVersion: string | null;
  startupErrorFile: string | null;
  downloadDir: string | null;
  notificationsEnabled: boolean;
  notificationSound: boolean;
  sidebarOpen: boolean;
  /** Agent radar snapshot: map accountId -> status, or a list of
   *  { accountId/account_id/id, status }. Either naming accepted. */
  agentStatus?: unknown;
  agent_status?: unknown;
  /** Backend activity entries (oldest first, capped): machine
   *  kind labels only, never names/e-mails/paths. */
  activity?: unknown;
  activityLog?: unknown;
  activity_log?: unknown;
  /** Auto-approve cards waiting for a trust decision. */
  folders?: AccountFolder[];
  projects?: Project[];
  /** In-flight new-side-chat capture (backend poll task), if any. */
  newChatTracking?: NewChatTracking | null;
  pendingAutoApprove?: PendingAutoApproveCard[];
  /** Auto-approve click log, oldest first. */
  autoApproveLog?: AutoApproveLogEntry[];
}

const $ = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;

let snapshot: Snapshot | null = null;
let staticI18nApplied = false;
let connectingSince: number | null = null;
let connectingTimer: number | undefined;
let manualType = "socks5";
let toastTimer: number | undefined;

// ------------------------------------------------- profile hub state
// Ultra-compact account column (single density — there is no
// Comfortable mode): search/filter/sort, pins, agent radar,
// decision inbox, activity log. Pins persist via the backend
// command when it exists; localStorage is the fallback store. No
// token/quota numbers are ever shown — session + agent status only.

type PanelId = "accounts" | "projects" | "route" | "privacy" | "settings" | "room" | "drama";
type AccountFilter = "all" | "on" | "sleeping" | "pinned";
type AccountSort = "name" | "recent" | "pinned";
type AgentStatusKind = "working" | "done" | "stuck" | "waiting-approval";

interface AgentStatusInfo {
  kind: AgentStatusKind;
  since: number | null;
  detail: string | null;
}

function storageGet(key: string): string | null {
  try {
    return localStorage.getItem(key);
  } catch {
    return null;
  }
}
function storageSet(key: string, value: string) {
  try {
    localStorage.setItem(key, value);
  } catch {
    // Storage unavailable (private mode etc.): state stays in memory.
  }
}

const TZ_COUNTRY: Record<string, string> = {
  "Asia/Singapore": "SG", "Australia/Sydney": "AU",
  "Australia/Melbourne": "AU", "Australia/Perth": "AU",
  "Australia/Brisbane": "AU", "Pacific/Auckland": "NZ",
  "Asia/Tokyo": "JP", "Asia/Seoul": "KR", "Asia/Hong_Kong": "HK",
  "Asia/Taipei": "TW", "Asia/Kuala_Lumpur": "MY",
  "Asia/Jakarta": "ID", "Asia/Bangkok": "TH", "Asia/Manila": "PH",
  "Asia/Ho_Chi_Minh": "VN", "Asia/Kolkata": "IN", "Asia/Dubai": "AE",
  "Europe/London": "GB", "Europe/Dublin": "IE", "Europe/Paris": "FR",
  "Europe/Berlin": "DE", "Europe/Amsterdam": "NL",
  "Europe/Zurich": "CH", "Europe/Bucharest": "RO",
  "Europe/Warsaw": "PL", "Europe/Oslo": "NO",
  "America/Mexico_City": "MX", "Europe/Stockholm": "SE",
  "Europe/Madrid": "ES", "Europe/Rome": "IT",
  "America/New_York": "US", "America/Chicago": "US",
  "America/Denver": "US", "America/Los_Angeles": "US",
  "America/Toronto": "CA", "America/Sao_Paulo": "BR",
  "Africa/Johannesburg": "ZA",
};

/** Country code pages effectively present as: timezone first
 *  (the route location), then the language region. "" when the
 *  user picked System isolation (no spoofed location to name). */
function routeCountryCode(snap: Snapshot): string {
  const eff = snap.effectiveIsolation;
  if (eff.timezone && TZ_COUNTRY[eff.timezone]) return TZ_COUNTRY[eff.timezone];
  const region = eff.language?.split("-")[1];
  return region && /^[A-Za-z]{2}$/.test(region) ? region.toUpperCase() : "";
}

const AVATAR_COLORS = [
  "#0a84ff", "#248a3d", "#bf5af2", "#ff375f", "#c93400",
  "#0071a4", "#8e6e00", "#5e5ce6", "#ac8e68", "#30b0c7",
];
function avatarColor(account: Account): string {
  let hash = 0;
  for (const ch of account.id + account.name) {
    hash = (hash * 31 + ch.charCodeAt(0)) >>> 0;
  }
  return AVATAR_COLORS[hash % AVATAR_COLORS.length];
}

let activePanel: PanelId = "accounts";
/** Only Room is a full page. Projects is a sidebar like
 *  Accounts (wider, 340px) so the Muse stays visible. */
function isFullPagePanel(panel: PanelId): boolean {
  return panel === "room" || panel === "drama";
}
/** Route country code shown on every account row (e.g. "SG"),
 *  derived from the effective isolation timezone/language. */
let currentCountryCode = "";
/** Last memory figure actually measured by Clean up, in MB.
 *  The backend snapshot carries no live RAM number, so the status
 *  strip shows this (labelled ±) or "—" — never an invented one. */
let lastRamMb: number | null = (() => {
  const raw = Number(storageGet("muse-deck.lastRamMb"));
  return Number.isFinite(raw) && raw > 0 ? raw : null;
})();
let accountQuery = "";
let accountFilter: AccountFilter = "all";
let accountSort: AccountSort = "name";
let bulkBusy = false;
let sheetAccountId: string | null = null;
let inboxOpen = false;
let sheetReturnFocus: HTMLElement | null = null;
let inboxReturnFocus: HTMLElement | null = null;
let lastHubSig = "";
let lastAzSig = "";
let flashAccountId: string | null = null;
const prevAgentKind = new Map<string, AgentStatusKind>();

// Pin overrides: explicit local choices. They are the store when
// the backend has no set_account_pinned yet, and an optimistic
// layer (dropped once the backend agrees) when it does.
const pinOverrides = new Map<string, boolean>(
  (() => {
    try {
      const raw = JSON.parse(storageGet("muse-deck.pinnedAccounts") ?? "{}");
      if (Array.isArray(raw)) {
        // Older shape: a plain list of pinned ids.
        return raw
          .filter((x) => typeof x === "string")
          .map((id) => [id, true] as [string, boolean]);
      }
      if (raw && typeof raw === "object") {
        return Object.entries(raw).filter(
          (entry): entry is [string, boolean] => typeof entry[1] === "boolean",
        );
      }
      return [];
    } catch {
      return [];
    }
  })(),
);

function isPinned(account: Account): boolean {
  return pinOverrides.get(account.id) ?? account.pinned ?? false;
}

function savePinOverrides() {
  storageSet(
    "muse-deck.pinnedAccounts",
    JSON.stringify(Object.fromEntries(pinOverrides)),
  );
}

/** True when an invoke failure just means the backend command does
 *  not exist yet (older backend), so a local fallback is honest.
 *  Real store errors must surface instead of being masked. */
function isMissingCommand(error: unknown): boolean {
  const text = typeof error === "string" ? error : String(error ?? "");
  return /not found|unknown command|no such command/i.test(text);
}

function normalizeAgentStatus(raw: unknown): AgentStatusInfo | null {
  if (!raw) return null;
  let status = "";
  let since: number | null = null;
  let detail: string | null = null;
  if (typeof raw === "string") {
    status = raw;
  } else if (typeof raw === "object") {
    const obj = raw as Record<string, unknown>;
    status = String(obj.status ?? obj.state ?? obj.kind ?? "");
    const rawSince = obj.since ?? obj.updatedAt ?? obj.updated_at ?? obj.at;
    if (typeof rawSince === "number" && rawSince > 0) {
      // Accept seconds or milliseconds.
      since = rawSince < 1e12 ? rawSince * 1000 : rawSince;
    }
    if (typeof obj.detail === "string" && obj.detail) detail = obj.detail;
    if (typeof obj.label === "string" && obj.label) detail = obj.label;
  }
  const key = status.trim().toLowerCase().replaceAll("_", "-").replaceAll(" ", "-");
  const kind: AgentStatusKind | null =
    key === "working" || key === "running" || key === "busy"
      ? "working"
      : key === "done" || key === "finished" || key === "complete" || key === "completed"
        ? "done"
        : key === "stuck" || key === "possibly-stuck" || key === "idle-stuck"
          ? "stuck"
          : key === "waiting-approval" || key === "waiting-for-approval" ||
              key === "needs-approval" || key === "approval" || key === "waiting"
            ? "waiting-approval"
            : null;
  return kind ? { kind, since, detail } : null;
}

function agentStatusFor(snap: Snapshot, account: Account): AgentStatusInfo | null {
  const own = normalizeAgentStatus(account.agentStatus ?? account.agent_status);
  if (own) {
    if (own.since === null && account.statusSince) {
      own.since = account.statusSince * 1000;
    }
    return own;
  }
  const bag = snap.agentStatus ?? snap.agent_status;
  if (!bag) return null;
  if (Array.isArray(bag)) {
    for (const entry of bag) {
      if (!entry || typeof entry !== "object") continue;
      const obj = entry as Record<string, unknown>;
      const id = obj.accountId ?? obj.account_id ?? obj.id;
      if (id === account.id) return normalizeAgentStatus(entry);
    }
    return null;
  }
  if (typeof bag === "object") {
    return normalizeAgentStatus((bag as Record<string, unknown>)[account.id]);
  }
  return null;
}

function agentStatusLabel(kind: AgentStatusKind): string {
  return kind === "working"
    ? t("agentWorking")
    : kind === "done"
      ? t("agentDone")
      : kind === "stuck"
        ? t("agentStuck")
        : t("agentWaitingApproval");
}

/** Accounts that need the user: waiting for approval, or possibly
 *  stuck (a guess). The inbox only navigates — it never approves. */
function decisionAccounts(snap: Snapshot): Array<{ account: Account; info: AgentStatusInfo }> {
  const out: Array<{ account: Account; info: AgentStatusInfo }> = [];
  for (const account of snap.accounts) {
    const info = agentStatusFor(snap, account);
    if (info && (info.kind === "waiting-approval" || info.kind === "stuck")) {
      out.push({ account, info });
    }
  }
  // Waiting-for-approval first, then oldest first.
  out.sort((a, b) => {
    const rank = (k: AgentStatusKind) => (k === "waiting-approval" ? 0 : 1);
    return (
      rank(a.info.kind) - rank(b.info.kind) ||
      (a.info.since ?? 0) - (b.info.since ?? 0) ||
      a.account.name.localeCompare(b.account.name)
    );
  });
  return out;
}

// ------------------------------------------------- auto-approve
// Per-account, off by default. The backend decides trust and
// clicks; the shell only shows pending cards, trust lists, and
// the click log. Checkout/payment cards are never auto-clicked.

function autoApproveOf(account: Account): AutoApproveConfig {
  return (
    account.autoApprove ?? {
      enabled: false,
      warned: false,
      trustedSites: [],
      trustedCategories: [],
      trustedChats: [],
    }
  );
}

function categoryLabel(category: string | null | undefined): string {
  switch (category) {
    case "open-site": return t("catOpenSite");
    case "send-email": return t("catSendEmail");
    case "send-message": return t("catSendMessage");
    case "post": return t("catPost");
    case "download": return t("catDownload");
    case "upload": return t("catUpload");
    case "connector": return t("catConnector");
    case "device": return t("catDevice");
    default: return category ?? "";
  }
}

function pendingCards(snap: Snapshot): PendingAutoApproveCard[] {
  return snap.pendingAutoApprove ?? [];
}

/** Badge count: pending auto-approve cards plus decision
 *  accounts not already represented by a pending card. */
function decisionBadgeCount(snap: Snapshot): number {
  const pending = pendingCards(snap);
  const covered = new Set(pending.map((card) => card.accountId));
  const rest = decisionAccounts(snap).filter(
    (d) => !covered.has(d.account.id),
  ).length;
  return pending.length + rest;
}

async function setAutoApprove(account: Account, enabled: boolean) {
  const config = autoApproveOf(account);
  if (enabled && !config.warned) {
    // First enable: honest warning before anything can click.
    showModal({
      title: t("autoApproveWarningTitle", { name: account.name }),
      bodyHtml: t("autoApproveWarningBody")
        .split("\n\n")
        .map((para) => `<p>${escapeHtml(para)}</p>`)
        .join(""),
      okLabel: t("autoApproveWarningConfirm"),
      cancelLabel: t("cancel"),
      onOk: async () => {
        await invoke("set_auto_approve", {
          accountId: account.id,
          enabled: true,
          acknowledgeWarning: true,
        });
        toast(t("autoApproveEnabled", { name: account.name }));
      },
    });
    return;
  }
  await invoke("set_auto_approve", {
    accountId: account.id,
    enabled,
    acknowledgeWarning: false,
  });
  toast(
    enabled
      ? t("autoApproveEnabled", { name: account.name })
      : t("autoApproveDisabled", { name: account.name }),
  );
}

async function trustAutoApprove(
  accountId: string,
  kind: string,
  value: string,
  label: string,
) {
  await invoke("trust_auto_approve", { accountId, kind, value });
  toast(t("trustSaved", { value: label }));
}

// Activity log: small local ring buffer (names + event kinds only,
// never page content), merged with backend entries when provided.
interface ActivityEntry {
  at: number;
  key?: string;
  vars?: Record<string, string | number>;
  text?: string;
}
const activityLog: ActivityEntry[] = (() => {
  try {
    const raw = JSON.parse(storageGet("muse-deck.activityLog") ?? "[]");
    if (!Array.isArray(raw)) return [];
    return raw
      .filter((e) => e && typeof e.at === "number" && typeof e.key === "string")
      .slice(0, 40);
  } catch {
    return [];
  }
})();

function logActivity(key: string, vars?: Record<string, string | number>) {
  activityLog.unshift({ at: Date.now(), key, vars });
  if (activityLog.length > 40) activityLog.length = 40;
  storageSet(
    "muse-deck.activityLog",
    JSON.stringify(activityLog.filter((e) => e.key)),
  );
  renderActivityLog();
}

function backendActivity(snap: Snapshot): ActivityEntry[] {
  const raw = snap.activity ?? snap.activityLog ?? snap.activity_log;
  if (!Array.isArray(raw)) return [];
  const out: ActivityEntry[] = [];
  for (const entry of raw) {
    if (!entry || typeof entry !== "object") continue;
    const obj = entry as Record<string, unknown>;
    const rawAt = obj.ts ?? obj.at ?? obj.time ?? obj.timestamp ?? obj.createdAt;
    const at =
      typeof rawAt === "number" && rawAt > 0
        ? rawAt < 1e12
          ? rawAt * 1000
          : rawAt
        : Date.now();
    // Current backend contract: whitelisted machine kind labels.
    if (typeof obj.kind === "string" && obj.kind) {
      const accountId = obj.accountId ?? obj.account_id;
      const account =
        typeof accountId === "string"
          ? snap.accounts.find((a) => a.id === accountId)
          : undefined;
      const name = account?.name ?? t("accountDetails");
      const detail = typeof obj.detail === "string" ? obj.detail : "";
      const key =
        obj.kind === "account-added"
          ? "activityAccountAdded"
          : obj.kind === "account-deleted"
            ? "activityAccountDeleted"
            : obj.kind === "account-sleep"
              ? "activitySlept"
              : obj.kind === "account-wake"
                ? "activityWoke"
                : obj.kind === "route-change"
                  ? "activityRouteChange"
                  : obj.kind === "profile-import"
                    ? "activityProfileImport"
                    : obj.kind === "update-found"
                      ? "activityUpdateFound"
                      : obj.kind === "download-done"
                        ? "activityDownloadDone"
                        : null;
      if (key) {
        out.push({ at, key, vars: { name, detail } });
        continue;
      }
    }
    const text = obj.text ?? obj.message ?? obj.label;
    if (typeof text === "string" && text) out.push({ at, text });
  }
  return out;
}

function toast(text: string) {
  const el = $("toast");
  // Never stack the same message the route panel already shows.
  if (snapshot?.message && text === snapshot.message) return;
  $("toast-text").textContent = text;
  $("toast-undo").classList.add("hidden");
  el.classList.remove("has-undo");
  el.classList.remove("hidden");
  window.clearTimeout(toastTimer);
  // Long messages stay long enough to read; a repeat of the same
  // toast restarts the clock instead of expiring immediately.
  const duration = Math.min(9000, 3400 + text.length * 35);
  toastTimer = window.setTimeout(() => el.classList.add("hidden"), duration);
}

/** Toast with an Undo button (delete/move). The button is the
 *  only clickable part; it stays inside the account column so
 *  the native account webview never covers it. */
function toastUndo(text: string, onUndo: () => Promise<void>) {
  const el = $("toast");
  $("toast-text").textContent = text;
  const button = $<HTMLButtonElement>("toast-undo");
  button.textContent = t("undo");
  button.disabled = false;
  button.classList.remove("hidden");
  el.classList.add("has-undo");
  el.classList.remove("hidden");
  window.clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => el.classList.add("hidden"), 9000);
  button.onclick = async () => {
    if (button.disabled) return;
    button.disabled = true;
    window.clearTimeout(toastTimer);
    try {
      await onUndo();
    } catch (error) {
      toast(t("undoFailed", {
        error: typeof error === "string" ? error : t("somethingWrong"),
      }));
    }
  };
}

/**
 * While any overlay (modal, tour, language picker, lock screen) is
 * up, the shell behind it must not be reachable by keyboard: Tab
 * used to walk into the sidebar and Enter could toggle the VPN or
 * switch accounts behind the lock screen. `inert` blocks focus and
 * clicks on #app; overlays live outside #app and stay usable.
 */
function syncOverlayInert() {
  const overlayOpen =
    modalOpen ||
    sheetAccountId !== null ||
    inboxOpen ||
    tourIndex >= 0 ||
    !$("find-bar").classList.contains("hidden") ||
    !$("language-picker").classList.contains("hidden") ||
    !$("lock-screen").classList.contains("hidden");
  const app = $("app") as HTMLElement & { inert?: boolean };
  app.inert = overlayOpen;
  if (overlayOpen) app.setAttribute("inert", "");
  else app.removeAttribute("inert");
}

function overlayBlockingShortcuts(): boolean {
  return (
    modalOpen ||
    sheetAccountId !== null ||
    inboxOpen ||
    tourIndex >= 0 ||
    !$("language-picker").classList.contains("hidden") ||
    !$("lock-screen").classList.contains("hidden")
  );
}

function fail(error: unknown) {
  toast(typeof error === "string" ? error : t("somethingWrong"));
}

/**
 * Double-click guard for actions where a second click creates a
 * duplicate (alt/SSH profile) or repeats work (update check,
 * clean-up). The button disables until the action settles. Not used
 * for route/VPN buttons: those must stay clickable to escape a
 * connecting route.
 */

// ------------------------------------------------- Tim Drama PC page
let dramaHandle: DramaPageHandle | null = null;

function roomchatForBackup(): Record<string, unknown> {
  let store: Record<string, unknown> = {};
  try { store = JSON.parse(localStorage.getItem("muse-deck.roomchat") || "{}"); } catch { store = {}; }
  const saved = desktopRoomsToAndroid(store.rooms);
  let aiActivated = "{}";
  try { aiActivated = localStorage.getItem("muse-deck.roomchat.drama.aiActivated") || "{}"; } catch { /* keep */ }
  const d = defaultRoomServer("pc");
  return {
    url: String(store.url ?? "") || d.url,
    anon: String(store.anon ?? "") || d.anon,
    draft: "", aiActivated, roomsJson: JSON.stringify(saved),
  };
}

function seedRoomchatFromBackup(
  roomchat: Record<string, unknown>, useLocal = true,
) {
  // Backup yang menunjuk Supabase lama tidak langsung dipakai:
  // pengguna memilih dulu (dialog di applyTimdramaImportResult),
  // pilihan yang disorot server lokal. Backup lokal/tunnel
  // dipakai apa adanya. Token room tidak berubah.
  let saved: unknown = [];
  try { saved = JSON.parse(String(roomchat.roomsJson ?? "[]")); } catch { saved = []; }
  let resolved = resolveImportedRoomServer(
    String(roomchat.url ?? ""), String(roomchat.anon ?? ""),
    useLocal, "pc");
  if (!useLocal && Array.isArray(saved) &&
      !roomServerLabel(resolved.url).startsWith("Supabase lama")) {
    // Shared sudah lokal/tunnel tapi ada room ber-override
    // Supabase dan pengguna memilih tetap: pakai Supabase room
    // itu, jangan diam-diam mengalihkan ke lokal.
    for (const r of saved) {
      if (r && typeof r === "object") {
        const rec = r as Record<string, unknown>;
        if (roomServerLabel(String(rec.url ?? ""))
            .startsWith("Supabase lama")) {
          resolved = {
            url: String(rec.url), anon: String(rec.anon ?? ""),
          };
          break;
        }
      }
    }
  }
  const url = resolved.url;
  const anon = resolved.anon;
  // Exact token reuse: importing on PC must not rotate the
  // phone's owner/member tokens (see timdrama-backup-rooms.ts).
  const rooms = androidRoomsToDesktop(saved, url, anon);
  const active = rooms.length
    ? `${rooms[0].room}\n${rooms[0].name}` : "";
  localStorage.setItem("muse-deck.roomchat", JSON.stringify({
    url, anon, rooms, active,
    lastName: rooms[0]?.name ?? "",
  }));
  if (typeof roomchat.aiActivated === "string" && roomchat.aiActivated) {
    localStorage.setItem(
      "muse-deck.roomchat.drama.aiActivated", roomchat.aiActivated);
  }
}

window.addEventListener("timdrama-restore-backup", () => {
  showPanel("drama");
  dramaBackupDialog(true);
});

async function applyTimdramaImportResult(res: Record<string, unknown>) {
  if (res.drama && typeof res.drama === "object") {
    saveDramaState(fromAndroidPrefs(
      res.drama as Record<string, unknown>));
  }
  if (res.roomchat && typeof res.roomchat === "object") {
    const roomchat = res.roomchat as Record<string, unknown>;
    // Kumpulkan semua URL server di backup (bersama + per-room):
    // satu saja menunjuk Supabase lama = wajib tanya dulu.
    const urls = [String(roomchat.url ?? "")];
    try {
      const saved = JSON.parse(String(roomchat.roomsJson ?? "[]"));
      if (Array.isArray(saved)) {
        for (const r of saved) {
          if (r && typeof r === "object") {
            urls.push(String((r as Record<string, unknown>).url ?? ""));
          }
        }
      }
    } catch { /* roomsJson rusak: URL bersama saja yang dicek */ }
    if (roomUrlsNeedServerChoice(urls)) {
      const supabaseUrl = urls.find(
        (u) => roomServerLabel(u).startsWith("Supabase lama")) ?? "";
      // Akun/sesi sudah dipulihkan backend; yang dipilih di sini
      // hanya alamat server room. Menutup dialog = server lokal
      // (pilihan yang disorot), bukan diam-diam Supabase.
      const useLocal = await new Promise<boolean>((resolve) => {
        showModal({
          title: "⚠ Backup menunjuk Supabase lama",
          bodyHtml: `<p>Backup ini menunjuk <b>Supabase lama</b> (${roomServerLabel(supabaseUrl)}). Room sekarang berjalan di <b>server lokal</b> (${defaultRoomServer("pc").url}).</p><p>Pakai server lokal dengan token room yang sama persis, atau tetap pakai Supabase lama? Menutup dialog ini berarti pakai server lokal.</p>`,
          okLabel: "Pakai server lokal",
          extraLabel: "Tetap Supabase lama",
          cancelLabel: "Pakai server lokal",
          focusOk: true,
          onOk: () => resolve(true),
          onExtra: () => resolve(false),
          onCancel: () => resolve(true),
        });
      });
      seedRoomchatFromBackup(roomchat, useLocal);
    } else {
      seedRoomchatFromBackup(roomchat, true);
    }
  }
  // The Room page loaded its store at startup; reload it
  // from the seeded localStorage or it renders the empty
  // pre-import config and persist() clobbers the import.
  const roomCheck = reloadRoomchatFromStorage();
  let rolesAssigned = 0;
  try {
    rolesAssigned = Object.keys(
      loadDramaState().roleAssignments ?? {}).length;
  } catch { /* keep 0 */ }
  if (!roomCheck.supabase || roomCheck.rooms === 0) {
    toast(`⚠ Backup terimpor (${res.accounts ?? 0} akun) tapi room kosong di file backup — ekspor ulang dari HP sesudah room Drama terbuka, lalu impor lagi. Server room: ${roomServerLabel(roomCheck.url)}.`);
  }
  const applied = Array.isArray(res.cookiesApplied) ? res.cookiesApplied : [];
  const stored = Array.isArray(res.cookiesStored) ? res.cookiesStored : [];
  const failed = Array.isArray(res.cookiesFailed) ? res.cookiesFailed : [];
  toast(`✅ Backup dipulihkan & terverifikasi: ${res.accounts ?? 0} akun, ${roomCheck.rooms} room, server ${roomServerLabel(roomCheck.url)}, ${rolesAssigned} peran ditugaskan. Cookie sesi: ${applied.length} langsung aktif, ${stored.length} tersimpan (aktif saat akun dibuka)${failed.length ? `, ${failed.length} gagal (${failed.join(", ")})` : ""}.`);
  try { render(await invoke<Snapshot>("get_snapshot")); } catch { /* state-changed will catch up */ }
  dramaHandle?.refresh();
}

/// Unified import: pick the file FIRST (format is validated by
/// the backend before any password is asked), then ask for the
/// password. Accepts both the Tim Drama backup and the older
/// desktop backup — one menu entry, no wrong-door rejection.
async function unifiedBackupImport() {
  let picked: { kind: string; label: string; fileName: string } | null;
  try {
    picked = await invoke("pick_backup_file");
  } catch (error) {
    fail(error);
    return;
  }
  if (!picked) return; // user cancelled the picker
  const { kind, label, fileName } = picked;
  showModal({
    title: "💾 Impor Backup",
    bodyHtml: kind === "timdrama"
      ? `<p>File <b>${fileName}</b> terbaca sebagai ${label}. Masukkan kata sandi backup-nya. Akun, peran, room grup, Supabase, series bible, papan episode, VPN, dan cookie sesi dipulihkan; konfigurasi PC ini diganti. Auto-approve dimatikan.</p>`
      : `<p>File <b>${fileName}</b> terbaca sebagai ${label}. Masukkan kata sandi backup-nya. Ini mengganti akun, profil VPN, dan pengaturan sekarang dengan isi backup. <strong>Sesi login Muse tidak dipulihkan</strong> — kamu akan login lagi di tiap akun.</p>`,
    input: { value: "", placeholder: "Kata sandi backup", password: true },
    okLabel: "Pulihkan Backup",
    onOk: async (password) => {
      if (!password) throw "Kata sandi backup belum diisi.";
      const res = await invoke<Record<string, unknown>>(
        "import_picked_backup", { password });
      if (res.kind === "timdrama") {
        await applyTimdramaImportResult(res);
      } else {
        toast("✅ Backup terimpor. Sesi login Muse tidak ikut backup format lama, jadi login lagi di tiap akun.");
        try { render(await invoke<Snapshot>("get_snapshot")); } catch { /* state-changed will catch up */ }
        dramaHandle?.refresh();
      }
    },
  });
}

function dramaBackupDialog(importing: boolean) {
  if (importing) {
    void unifiedBackupImport();
    return;
  }
  showModal({
    title: "💾 Ekspor Backup Tim Drama",
    bodyHtml: "<p>File terenkripsi kata sandi berisi akun + peran, room grup + token, Supabase, series bible, papan episode, VPN, dan cookie sesi tersimpan. Bisa dipulihkan di HP maupun PC lewat menu Impor Backup. File setara kunci akun.</p>",
    input: { value: "", placeholder: "Kata sandi backup (min. 8 karakter)", password: true },
    okLabel: "Pilih Lokasi & Simpan",
    onOk: async (password) => {
      if (password.length < 8) throw "Kata sandi backup minimal 8 karakter.";
      const res = await invoke<Record<string, unknown>>(
        "export_timdrama_backup", {
          password,
          drama: toAndroidPrefs(loadDramaState()),
          roomchat: roomchatForBackup(),
        });
      toast(`✅ Backup Tim Drama tersimpan: ${res.accounts ?? 0} akun, ${res.rooms ?? 0} room, cookie sesi ${res.cookies ?? 0} akun.`);
    },
  });
}

function renderDrama() {
  const root = $("drama-root");
  dramaHandle = renderDramaPage(root, {
    accounts: (snapshot?.accounts ?? []).map((a) => ({
      id: a.id, name: a.name, email: a.email ?? undefined,
    })),
    activeAccountId: snapshot?.activeAccountId ?? null,
    vpnStatus: snapshot
      ? (snapshot.phase === "connected" ? "VPN terhubung"
        : snapshot.phase === "connecting" ? "VPN menghubungkan…"
        : "VPN mati / langsung")
      : "",
    lang: uiLanguage() === "en" ? "en" : "id",
    onOpenGroup: () => showPanel("room"),
    onOpenAccounts: () => showPanel("accounts"),
    onOpenChat: (accountId: string) => {
      showPanel("accounts");
      void invoke("switch_account", { accountId }).catch(fail);
    },
    toast,
    onExportBackup: () => dramaBackupDialog(false),
    onImportBackup: () => dramaBackupDialog(true),
  });
}

function busyClick(id: string, handler: () => Promise<void>) {
  const button = $<HTMLButtonElement>(id);
  button.addEventListener("click", async () => {
    if (button.disabled) return;
    button.disabled = true;
    try {
      await handler();
    } finally {
      button.disabled = false;
    }
  });
}

// --------------------------------------------------------------- modal

interface ModalOptions {
  title: string;
  bodyHtml?: string;
  input?: { value: string; placeholder: string; password?: boolean };
  okLabel?: string;
  cancelLabel?: string | null;
  /** Optional third action button between Cancel and OK. */
  extraLabel?: string;
  onExtra?: () => void | Promise<void>;
  /** Focus OK instead of Cancel (safe-default choice dialogs). */
  focusOk?: boolean;
  /** Runs when Cancel is chosen, before the modal closes. */
  onCancel?: () => void | Promise<void>;
  wide?: boolean;
  /** Return false to keep the modal open (e.g. file picker cancelled). */
  onOk?: (value: string) => void | boolean | Promise<void | boolean>;
}

let modalOpen = false;

/**
 * Clamp the modal to the *measured* viewport in JS. CSS vh/dvh units
 * proved unreliable for this in the Windows webview (footer rendered
 * below the window), so the cap that matters is computed from
 * window.innerHeight and re-applied on every resize while open.
 */
function fitModal() {
  const modal = $("modal");
  // No minimum-height floor: on a short window a floor taller than
  // the viewport pushes the footer below the fold again. The body
  // scrolls; title + actions stay inside.
  modal.style.maxHeight = `${Math.max(120, window.innerHeight - 32)}px`;
  modal.style.maxWidth = `${Math.max(240, window.innerWidth - 32)}px`;
}

/**
 * The account page is a native child webview layered above this shell, so
 * anything drawn in the shell over the account pane (modal, toast) would
 * be covered and unclickable. While a modal is open the native account
 * webviews are hidden; closing the modal restores the active one.
 */
// ------------------------------------------------------------ drawer
// Wide windows: the 200px panel column is what the ☰ button
// collapses (preference persisted in the Rust store); the 44px
// icon rail always stays. Narrow windows (<=760px, phone-like,
// down to 380px): the column becomes an overlay drawer beside
// the rail, closed by default, opened with ☰ or a rail icon,
// closed by scrim/Escape/picking an account. The persisted wide
// preference is untouched by narrow toggling, so widening the
// window returns to the remembered layout.
const NARROW_QUERY = "(max-width: 760px)";
let sidebarOpenPref = true;
let drawerOpen = false;
let wasNarrow = window.matchMedia(NARROW_QUERY).matches;
let lastNativeHidden: boolean | null = null;

function isNarrowWindow(): boolean {
  return window.matchMedia(NARROW_QUERY).matches;
}

function sidebarVisible(): boolean {
  return isNarrowWindow() ? drawerOpen : sidebarOpenPref;
}

/**
 * The native account webview layers above the shell, so anything
 * drawn over the account pane (modal, tour, narrow drawer) needs it
 * hidden. One computed desired state, invoked only on change, so
 * closing a modal opened from the drawer cannot resurrect the page
 * over the still-open drawer.
 */
document.addEventListener("musedeck-findbar", () => syncNativeViewsHidden());
function syncNativeViewsHidden() {
  const hidden =
    modalOpen ||
    sheetAccountId !== null ||
    inboxOpen ||
    tourIndex >= 0 ||
    !$("language-picker").classList.contains("hidden") ||
    isFullPagePanel(activePanel) ||
    (isNarrowWindow() && drawerOpen);
  if (hidden === lastNativeHidden) return;
  lastNativeHidden = hidden;
  void invoke("set_modal_open", { open: hidden }).catch(() => {
    lastNativeHidden = null;
  });
}

async function setNativeViewsHiddenForModal(_open: boolean) {
  syncNativeViewsHidden();
}

function syncDrawer() {
  const app = $("app");
  const narrow = isNarrowWindow();
  app.classList.toggle("sidebar-collapsed", !narrow && !sidebarOpenPref);
  app.classList.toggle("drawer-open", narrow && drawerOpen && !isFullPagePanel(activePanel));
  app.classList.toggle("room-open", activePanel === "room" || activePanel === "drama");
  app.classList.toggle("projects-open", activePanel === "projects");
  $("drawer-scrim").classList.toggle("hidden", !(narrow && drawerOpen && !isFullPagePanel(activePanel)));
  const toggle = $<HTMLButtonElement>("drawer-toggle");
  toggle.setAttribute("aria-expanded", String(sidebarVisible()));
  const sidebar = $("sidebar") as HTMLElement & { inert?: boolean };
  const visible = sidebarVisible() && !isFullPagePanel(activePanel);
  sidebar.inert = !visible;
  if (visible) sidebar.removeAttribute("inert");
  else sidebar.setAttribute("inert", "");
  sidebar.setAttribute("aria-hidden", String(!visible));
  syncNativeViewsHidden();
}

function closeDrawer(returnFocus = false) {
  if (!drawerOpen) return;
  drawerOpen = false;
  closeAccountSheet();
  syncDrawer();
  if (returnFocus) $("drawer-toggle").focus();
}

function persistSidebarPref() {
  // Persist the wide preference; revert honestly if the store write
  // fails so the UI never claims a remembered state it did not save.
  const wanted = sidebarOpenPref;
  void invoke<Snapshot>("set_sidebar_open", { open: wanted })
    .then((snap) => render(snap))
    .catch((error) => {
      sidebarOpenPref = !wanted;
      syncDrawer();
      fail(error);
    });
}

function toggleSidebar() {
  closeAccountSheet();
  // A full page replaces the column; ☰ from there goes back to
  // the accounts column instead of toggling a hidden sidebar.
  if (isFullPagePanel(activePanel)) { showPanel("accounts"); return; }
  if (isNarrowWindow()) {
    drawerOpen = !drawerOpen;
    syncDrawer();
    if (drawerOpen) $("sidebar").querySelector<HTMLElement>("button, select, input, summary")?.focus();
    else $("drawer-toggle").focus();
    return;
  }
  sidebarOpenPref = !sidebarOpenPref;
  syncDrawer();
  persistSidebarPref();
}

/** Switch panels (rail icons). Accounts/route/privacy/settings
 *  live in the 200px column; Projects is a wider 340px sidebar
 *  with the chat still visible; Room is the only full page. */
function setPanel(panel: PanelId) {
  activePanel = panel;
  if (isFullPagePanel(panel)) drawerOpen = false;
  for (const id of ["accounts", "projects", "route", "privacy", "settings", "room", "drama"] as PanelId[]) {
    $(`panel-${id}`).classList.toggle("hidden", id !== panel);
  }
  syncDrawer();
  document.querySelectorAll<HTMLButtonElement>(".rail-btn[data-panel]").forEach((button) => {
    const active = button.dataset.panel === panel;
    button.classList.toggle("active", active);
    button.setAttribute("aria-pressed", String(active));
  });
  // The virtual list measures its viewport; re-window after the
  // panel (and its height) becomes visible again.
  if (panel === "accounts") renderAccountWindow();
  if (panel === "projects" && snapshot) renderProjectsPage(snapshot);
  if (panel === "drama") renderDrama();
}

/** Make the column visible without toggling it shut: rail icons,
 *  top-bar search/settings and status-strip items land here. */
function ensureColumnVisible() {
  if (isNarrowWindow()) {
    if (!drawerOpen) {
      drawerOpen = true;
      syncDrawer();
    }
    return;
  }
  if (!sidebarOpenPref) {
    sidebarOpenPref = true;
    syncDrawer();
    persistSidebarPref();
  }
}

function showPanel(panel: PanelId) {
  setPanel(panel);
  if (!isFullPagePanel(panel)) ensureColumnVisible();
}

function wireRail() {
  document.querySelectorAll<HTMLButtonElement>(".rail-btn[data-panel]").forEach((button) => {
    button.addEventListener("click", () => {
      const panel = button.dataset.panel as PanelId;
      // Clicking the active panel's icon collapses the column
      // (wide) / closes the drawer (narrow), like the ☰ button.
      if (isFullPagePanel(panel) && panel === activePanel) {
        showPanel("accounts");
        return;
      }
      if (panel === activePanel && sidebarVisible()) {
        toggleSidebar();
        return;
      }
      showPanel(panel);
    });
  });
  $("topbar-search").addEventListener("click", () => {
    showPanel("accounts");
    const search = $<HTMLInputElement>("account-search");
    search.focus();
    search.select();
  });
  $("topbar-settings").addEventListener("click", () => showPanel("settings"));
  $("room-back").addEventListener("click", () => showPanel("accounts"));
  $("status-route").addEventListener("click", () => showPanel("route"));
  $("status-ram").addEventListener("click", () => showPanel("settings"));
  $("status-download").addEventListener("click", () => showPanel("settings"));
  $("status-warnings").addEventListener("click", () => showPanel("settings"));
}

function wireDrawer() {
  $("drawer-toggle").addEventListener("click", toggleSidebar);
  $("drawer-scrim").addEventListener("click", () => closeDrawer(true));
  document.addEventListener("keydown", (event) => {
    if (event.key !== "Escape" || overlayBlockingShortcuts()) return;
    if (isFullPagePanel(activePanel)) { showPanel("accounts"); return; }
    if (isNarrowWindow() && drawerOpen) closeDrawer(true);
  });
  window.addEventListener("resize", () => {
    const narrow = isNarrowWindow();
    if (narrow !== wasNarrow) {
      // Crossing the breakpoint always lands closed in narrow and
      // back on the remembered preference in wide; a drawer left
      // "open" across the crossing covered the page unexpectedly.
      wasNarrow = narrow;
      drawerOpen = false;
      closeAccountSheet();
    }
    syncDrawer();
  });
  syncDrawer();
}

// A modal can open another modal from its OK handler (change-lock
// asks current password, then the new one). The generation token
// stops the outer handler's close() from closing the inner modal —
// that bug made "change app lock password" impossible.
let modalGeneration = 0;
let modalBusy = false;
let pendingMediaRequests: MediaPermissionRequest[] = [];

function showModal(options: ModalOptions) {
  closeAccountSheet();
  const generation = ++modalGeneration;
  modalBusy = false;
  const backdrop = $("modal-backdrop");
  const modal = $("modal");
  const input = $<HTMLInputElement>("modal-input");
  const previouslyFocused = document.activeElement as HTMLElement | null;
  $("modal-title").textContent = options.title;
  $("modal-body").innerHTML = options.bodyHtml ?? "";
  modal.classList.toggle("wide", Boolean(options.wide));
  if (options.input) {
    input.classList.remove("hidden");
    input.value = options.input.value;
    input.placeholder = options.input.placeholder;
    input.type = options.input.password ? "password" : "text";
  } else {
    input.classList.add("hidden");
    input.value = "";
  }
  const ok = $<HTMLButtonElement>("modal-ok");
  const cancel = $<HTMLButtonElement>("modal-cancel");
  const extra = $<HTMLButtonElement>("modal-extra");
  extra.disabled = false;
  extra.classList.toggle("hidden", !options.extraLabel);
  extra.textContent = options.extraLabel ?? "";
  // Always reset button state: a previous modal (e.g. import with an
  // unsupported provider) must never leave OK disabled for the next one.
  ok.disabled = false;
  ok.style.opacity = "1";
  cancel.disabled = false;
  ok.textContent = options.okLabel ?? "OK";
  if (options.cancelLabel === null) {
    cancel.classList.add("hidden");
  } else {
    cancel.classList.remove("hidden");
    cancel.textContent = options.cancelLabel ?? t("cancel");
  }
  // Explicit <summary> toggling inside dialogs: native details
  // toggling proved unreliable in the Linux webview smoke test
  // (sidebar details toggled, modal summaries did not), so do not
  // depend on the native behaviour for the guide/paste expanders.
  // Delegated, because some dialog content (the provider guide) is
  // rendered after showModal returns.
  $("modal-body").onclick = (event) => {
    const summary = (event.target as HTMLElement).closest("summary");
    if (!summary) return;
    event.preventDefault();
    const details = summary.parentElement as HTMLDetailsElement | null;
    if (details) details.open = !details.open;
  };
  modalOpen = true;
  backdrop.classList.remove("hidden");
  fitModal();
  window.addEventListener("resize", fitModal);
  $("modal-body").scrollTop = 0;
  backdrop.scrollTop = 0;
  void setNativeViewsHiddenForModal(true);
  syncOverlayInert();
  // Focus inside the dialog: the field to fill if there is one,
  // otherwise Cancel (safe default — Enter must not delete), or OK
  // when there is no Cancel. Focus used to stay on the opener
  // behind the modal, so Enter/Space could re-trigger it.
  const bodyField = $("modal-body").querySelector<HTMLElement>(
    "input, select, textarea",
  );
  if (options.input) {
    input.focus();
    input.select();
  } else if (bodyField) {
    bodyField.focus();
  } else if (options.focusOk) {
    ok.focus();
  } else if (options.cancelLabel !== null) {
    cancel.focus();
  } else {
    ok.focus();
  }

  const close = () => {
    if (!modalOpen || generation !== modalGeneration) return;
    modalOpen = false;
    backdrop.classList.add("hidden");
    window.removeEventListener("resize", fitModal);
    ok.onclick = null;
    cancel.onclick = null;
    extra.onclick = null;
    backdrop.onclick = null;
    document.onkeydown = null;
    syncOverlayInert();
    if (pendingMediaRequests.length === 0) void setNativeViewsHiddenForModal(false);
    if (previouslyFocused?.isConnected) previouslyFocused.focus();
    // A mic/camera prompt that arrived while this modal was open
    // was queued, not dropped.
    flushPendingMedia();
  };
  cancel.onclick = async () => {
    if (modalBusy) return;
    modalBusy = true;
    try {
      await options.onCancel?.();
    } catch {
      // Closing must never be blocked by the cancel action.
    }
    modalBusy = false;
    close();
  };
  extra.onclick = async () => {
    if (extra.disabled || modalBusy) return;
    modalBusy = true;
    extra.disabled = true;
    try {
      await options.onExtra?.();
      modalBusy = false;
      close();
    } catch {
      modalBusy = false;
      if (generation === modalGeneration) extra.disabled = false;
    }
  };
  const dismiss = () => {
    // Backdrop/Escape are Cancel by another name: run onCancel
    // (the media prompt records Block there) instead of silently
    // dropping the decision and re-prompting on the next attempt.
    if (modalBusy) return;
    cancel.click();
  };
  backdrop.onclick = (event) => {
    // While OK is running (import/delete/backup) a stray backdrop
    // click or Escape must not close the dialog mid-action: the
    // action would finish invisibly behind the account page.
    if (event.target === backdrop) dismiss();
  };
  document.onkeydown = (event) => {
    if (event.key === "Escape") dismiss();
    if (event.key === "Tab") {
      // Keep Tab inside the dialog (aria-modal promise).
      const focusables = Array.from(
        modal.querySelectorAll<HTMLElement>(
          "button, input, select, textarea, summary, a[href], [tabindex]",
        ),
      ).filter(
        (el) =>
          !el.classList.contains("hidden") &&
          !(el as HTMLButtonElement).disabled &&
          el.offsetParent !== null,
      );
      if (focusables.length === 0) return;
      if (!modal.contains(document.activeElement)) {
        event.preventDefault();
        focusables[0].focus();
        return;
      }
      const first = focusables[0];
      const last = focusables[focusables.length - 1];
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    }
  };
  ok.onclick = async () => {
    if (ok.disabled || modalBusy) return;
    const value = input.value;
    const wasDisabled = ok.disabled;
    modalBusy = true;
    ok.disabled = true;
    cancel.disabled = true;
    extra.disabled = true;
    try {
      const keepOpen = (await options.onOk?.(value)) === false;
      modalBusy = false;
      if (generation !== modalGeneration) return; // a newer modal owns the UI
      if (keepOpen) {
        ok.disabled = wasDisabled;
        cancel.disabled = false;
        extra.disabled = false;
        return;
      }
      close();
    } catch (error) {
      modalBusy = false;
      if (generation !== modalGeneration) return;
      // Show the error inside the modal (visible, copyable) instead of
      // only a toast that the native account view could cover.
      const text = typeof error === "string" ? error : t("somethingWrong");
      let errorEl = document.getElementById("modal-error");
      if (!errorEl) {
        errorEl = document.createElement("p");
        errorEl.id = "modal-error";
        errorEl.className = "modal-error";
        $("modal-body").appendChild(errorEl);
      }
      errorEl.textContent = text;
      errorEl.scrollIntoView({ block: "nearest" });
      ok.disabled = wasDisabled;
      cancel.disabled = false;
      extra.disabled = false;
      // No toast here: the in-modal error is the single source.
    }
  };
  input.onkeydown = (event) => {
    if (event.key === "Enter") ok.click();
  };
}

function escapeHtml(text: string): string {
  return text
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;");
}

// --------------------------------------------------------------- render

function applyTheme(theme: string) {
  const dark =
    theme === "dark" ||
    (theme === "auto" && window.matchMedia("(prefers-color-scheme: dark)").matches);
  document.documentElement.dataset.theme = dark ? "dark" : "light";
  document.querySelectorAll<HTMLButtonElement>(".theme-seg").forEach((button) => {
    const active = button.dataset.theme === theme;
    button.classList.toggle("active", active);
    button.setAttribute("aria-pressed", String(active));
  });
}

// List rebuild signatures: render() runs on every state-changed
// event, and rebuilding the account/profile lists each time dropped
// keyboard focus and swallowed clicks that landed mid-rebuild.
// Rebuild only when what the list shows actually changed.
let lastProfileSig = "";
let lastAltSig = "";
let lastMediaSig = "";

function snapshotLanguage(snap: Snapshot): UiLanguage {
  return snap.uiLanguage === "id" || snap.uiLanguage === "en"
    ? snap.uiLanguage
    : navigator.language?.toLowerCase().startsWith("id")
      ? "id"
      : "en";
}

/** Last finished download from the backend activity log
 *  (kind "download-done", detail = file extension). The snapshot
 *  has no dedicated field, so this is the honest source; null
 *  when nothing has finished yet. */
function lastDownload(snap: Snapshot): { ext: string; at: number } | null {
  const raw = snap.activity ?? snap.activityLog ?? snap.activity_log;
  if (!Array.isArray(raw)) return null;
  let best: { ext: string; at: number } | null = null;
  for (const entry of raw) {
    if (!entry || typeof entry !== "object") continue;
    const obj = entry as Record<string, unknown>;
    if (obj.kind !== "download-done") continue;
    const rawAt = obj.ts ?? obj.at ?? obj.time ?? obj.timestamp ?? obj.createdAt;
    const at =
      typeof rawAt === "number" && rawAt > 0
        ? rawAt < 1e12 ? rawAt * 1000 : rawAt
        : 0;
    const ext = typeof obj.detail === "string" && obj.detail ? obj.detail : "";
    if (!best || at >= best.at) best = { ext, at };
  }
  return best;
}

/** 22px status strip: route state, IP proof, timezone/language
 *  following the route, last measured RAM, last download. Every
 *  value comes from the snapshot/activity log — nothing invented. */
function renderStatusStrip(snap: Snapshot) {
  const route = $("status-route");
  const routeText =
    snap.phase === "connected"
      ? snap.route.kind === "manual"
        ? t("statusProxyOn")
        : snap.route.kind === "xray"
          ? t("statusXrayOn")
          : snap.route.kind === "ssh"
            ? t("statusSshOn")
            : t("statusVpnOn")
      : snap.phase === "connecting"
        ? t("statusConnecting")
        : snap.phase === "failed"
          ? t("statusBlocked")
          : t("statusDirect");
  route.textContent = `${snap.phase === "connected" ? "● " : ""}${routeText}`;
  route.className = `status-item${
    snap.phase === "connected"
      ? " route-on"
      : snap.phase === "connecting"
        ? " route-busy"
        : snap.phase === "failed"
          ? " route-fail"
          : ""
  }`;
  $("status-ip").textContent =
    snap.phase === "connected" && snap.publicIp
      ? t("statusIpVerified", { ip: snap.publicIp })
      : snap.phase === "off" && snap.publicIp
        ? t("statusIpPublic", { ip: snap.publicIp })
        : snap.phase === "connecting" || snap.phase === "failed"
          ? t("statusIpUnverified")
          : t("statusIpUnknown");
  const eff = snap.effectiveIsolation;
  $("status-iso").textContent = t("statusFollowsRoute", {
    tz: eff.timezone ?? t("systemTimezone"),
    lang: eff.language ?? t("systemLanguage"),
  });
  const ram = $("status-ram");
  ram.textContent =
    lastRamMb !== null
      ? t("statusRamMeasured", { mb: lastRamMb })
      : t("statusRamUnknown");
  ram.title = t("statusRamTitle");
  const download = lastDownload(snap);
  $("status-download").textContent = download
    ? t("statusLastDownload", {
        ext: download.ext || "?",
        time: download.at
          ? new Date(download.at).toLocaleTimeString(undefined, {
              hour: "2-digit",
              minute: "2-digit",
            })
          : "—",
      })
    : t("statusNoDownload");
  const warnings = snap.warnings.filter((w) => !w.includes("keychain"));
  $("status-warnings-wrap").classList.toggle("hidden", warnings.length === 0);
  $("status-warnings").textContent = t("statusWarnings", { n: warnings.length });
}

function render(snap: Snapshot, force = false) {
  snapshot = snap;
  // App UI language: the stored choice wins; until the user picks,
  // follow the system language (Indonesian system -> Bahasa
  // Indonesia, anything else -> English). Separate from the
  // privacy-isolation language pages see.
  const lang = snapshotLanguage(snap);
  if (lang !== uiLanguage()) setUiLanguage(lang);
  else if (!staticI18nApplied) {
    // Static shell text must match the i18n table even when the
    // stored language equals the navigator default (setUiLanguage
    // is skipped then, and stale static labels survived).
    staticI18nApplied = true;
    applyStaticI18n();
  }
  const langSelect = $<HTMLSelectElement>("set-ui-language");
  if (force || document.activeElement !== langSelect) langSelect.value = lang;
  applyTheme(snap.theme);
  $("version-note").textContent = `Muse Deck v${snap.version} · Rust + Tauri`;
  $("version-note").title = t("diagnosticsTitle");

  const dot = $("route-dot");
  const status = $("route-status");
  const ipLine = $("route-ip");
  const message = $("route-message");
  const vpnSwitch = $<HTMLButtonElement>("vpn-switch");
  const banner = $("banner");
  const placeholderTitle = $("placeholder-title");
  const placeholderText = $("placeholder-text");
  const routeActions = $("route-actions");

  const vpnDesired = snap.route.kind === "vpn";
  vpnSwitch.setAttribute("aria-checked", String(vpnDesired && snap.phase !== "failed"));

  banner.classList.add("hidden");
  banner.classList.remove("fail");
  routeActions.classList.add("hidden");

  // Never leave "Connecting…" without an exit: if it runs long, surface
  // Try again / Use Direct even before the backend gives up.
  if (snap.phase === "connecting") {
    if (connectingSince === null) {
      connectingSince = Date.now();
      window.clearTimeout(connectingTimer);
      connectingTimer = window.setTimeout(() => {
        if (snapshot) render(snapshot);
      }, 46000);
    }
  } else {
    connectingSince = null;
    window.clearTimeout(connectingTimer);
  }
  const connectingTooLong =
    snap.phase === "connecting" &&
    connectingSince !== null &&
    Date.now() - connectingSince > 45000;
  message.classList.remove("fail");
  message.textContent = snap.message ?? "";

  if (snap.phase === "off") {
    dot.className = "dot dot-off";
    status.textContent = t("direct");
    ipLine.innerHTML = snap.publicIp
      ? `${t("publicIp")} <strong>${escapeHtml(snap.publicIp)}</strong>`
      : t("ipUnavailable");
    placeholderTitle.textContent = t("preparing");
    placeholderText.textContent = t("oneMoment");
  } else if (snap.phase === "connecting") {
    dot.className = "dot dot-busy";
    const reconnecting = snap.message?.startsWith("Reconnecting") ?? false;
    status.textContent = snap.locked
      ? t("locked")
      : reconnecting
        ? t("reconnecting")
      : snap.route.kind === "manual"
        ? t("connectingProxy")
        : snap.route.kind === "xray"
          ? t("connectingXray")
          : snap.route.kind === "ssh"
            ? t("connectingSsh")
            : t("connectingVpn");
    ipLine.textContent = t("blockedUntilVerified");
    placeholderTitle.textContent = t("connecting");
    placeholderText.textContent = t("connectingPlaceholder");
    if (connectingTooLong) {
      routeActions.classList.remove("hidden");
      message.textContent = t("connectingTooLong");
    }
  } else if (snap.phase === "connected") {
    dot.className = "dot dot-on";
    status.textContent =
      snap.route.kind === "manual"
        ? t("proxyConnected")
        : snap.route.kind === "xray"
          ? t("xrayConnected")
          : snap.route.kind === "ssh"
            ? t("sshConnected")
            : t("vpnConnected");
    ipLine.innerHTML =
      snap.directIp && snap.publicIp
        ? `<span class="from">${escapeHtml(snap.directIp)}</span> → <strong>${escapeHtml(snap.publicIp)}</strong>`
        : snap.publicIp
          ? `${t("publicIp")} <strong>${escapeHtml(snap.publicIp)}</strong>`
          : "";
    placeholderTitle.textContent = t("preparing");
    placeholderText.textContent = t("oneMoment");
  } else {
    dot.className = "dot dot-fail";
    status.textContent = t("blockedRouteFailed");
    ipLine.textContent = t("blockedNothingLeaked");
    message.classList.add("fail");
    if (!snap.message) {
      message.textContent = t("routeFailed");
    }
    // One source for the error: the route panel message above. The
    // top banner used to repeat the same text (field screenshot
    // v0.1.4 showed it three times with the toast).
    banner.classList.add("hidden");
    routeActions.classList.remove("hidden");
    placeholderTitle.textContent = t("trafficBlocked");
    placeholderText.textContent = t("trafficBlockedText");
  }

  // A profile whose stored config cannot be decrypted can never
  // connect by retrying: swap Try again for Re-import.
  const selectedProfile = snap.profiles.find((p) => p.id === snap.selectedProfileId);
  const needsReimport = Boolean(selectedProfile?.needsReimport);
  $("route-reimport").classList.toggle("hidden", !needsReimport);
  $("route-retry").classList.toggle("hidden", needsReimport && snap.route.kind === "vpn");
  if (needsReimport && snap.phase !== "connected") {
    routeActions.classList.remove("hidden");
  }
  $("manual-password-note").classList.toggle("hidden", !snap.manualPasswordNeedsReentry);

  // Any visible route error gets a working exit, whatever the phase.
  if (snap.message && snap.phase !== "connecting") {
    routeActions.classList.remove("hidden");
  }

  // Route chip in the top bar: country · route state · timezone ·
  // language, e.g. "SG · VPN on · Asia/Singapore · en-SG". Green
  // only once the tunnel + IP proof passed (phase connected);
  // click re-checks the public IP.
  currentCountryCode = routeCountryCode(snap);
  const ipChip = $("ip-chip");
  const routeLabel =
    snap.phase === "connected"
      ? snap.route.kind === "manual"
        ? "Proxy"
        : snap.route.kind === "xray"
          ? "VLESS/VMess"
          : snap.route.kind === "ssh"
            ? "SSH"
            : t("vpnOnShort")
      : snap.phase === "connecting"
        ? t("connecting").replace("…", "")
        : snap.phase === "failed"
          ? t("blocked")
          : t("vpnOffShort");
  const effForChip = snap.effectiveIsolation;
  ipChip.textContent = [
    currentCountryCode || "—",
    routeLabel,
    effForChip.timezone ?? t("systemTimezone"),
    effForChip.language ?? t("systemLanguage"),
  ].join(" · ");
  ipChip.className = `ip-chip ip-chip-${snap.phase}`;
  renderStatusStrip(snap);
  $("crypto-warning").classList.toggle("hidden", snap.encryptionAvailable);
  $("warnings").innerHTML = snap.warnings
    .filter((w) => !w.includes("keychain"))
    .map((w) => `<p class="note note-warn">${escapeHtml(w)}</p>`)
    .join("");

  // Profiles (rebuild only when the shown data changed)
  const profileSig = JSON.stringify([
    uiLanguage(),
    snap.selectedProfileId,
    snap.profiles,
  ]);
  const select = $<HTMLSelectElement>("profile-select");
  if (profileSig !== lastProfileSig) {
  lastProfileSig = profileSig;
  const selectWasFocused = document.activeElement === select;
  select.innerHTML = "";
  if (snap.profiles.length === 0) {
    const option = document.createElement("option");
    option.value = "";
    option.textContent = t("noProfileYet");
    select.appendChild(option);
  }
  for (const profile of snap.profiles) {
    const option = document.createElement("option");
    option.value = profile.id;
    option.textContent = `${profile.name} · ${providerById(profile.provider).name}${profile.needsReimport ? t("needsReimportSuffix") : ""}`;
    option.selected = profile.id === snap.selectedProfileId;
    select.appendChild(option);
  }

  const profileList = $("profile-list");
  profileList.innerHTML = "";
  for (const profile of snap.profiles) {
    const li = document.createElement("li");
    li.innerHTML = `
      <span class="p-name" title="${escapeHtml(profile.name)}">${escapeHtml(profile.name)}</span>
      <span class="p-meta" title="${escapeHtml(profile.endpointHost)}:${profile.endpointPort}">${escapeHtml(profile.endpointHost)}:${profile.endpointPort}</span>
      ${profile.needsReimport ? `<span class="badge badge-no">${t("needsReimport")}</span><button class="mini-btn" data-action="reimport">${t("reimportConf")}</button>` : ""}
      <button class="mini-btn" data-action="ping">Ping</button>
      <button class="mini-btn" data-action="rename">${t("rename")}</button>
      <button class="mini-btn danger" data-action="delete">${t("delete")}</button>`;
    li.querySelector('[data-action="reimport"]')?.addEventListener("click", () => {
      showImportFlow(profile);
    });
    li.querySelector('[data-action="ping"]')?.addEventListener("click", async (ev) => {
      const btn = ev.currentTarget as HTMLButtonElement;
      btn.textContent = "…";
      try {
        const ms = await invoke<number>("ping_profile", { profileId: profile.id });
        btn.textContent = `${ms} ms`;
      } catch { btn.textContent = "✗"; }
    });
    li.querySelector('[data-action="rename"]')?.addEventListener("click", () => {
      showModal({
        title: t("renameProfile"),
        input: { value: profile.name, placeholder: t("profileName") },
        okLabel: t("save"),
        onOk: async (value) => {
          if (!value.trim()) throw t("nameRequired");
          await invoke("rename_profile", {
            profileId: profile.id,
            name: value.trim(),
          });
        },
      });
    });
    li.querySelector('[data-action="delete"]')?.addEventListener("click", () => {
      showModal({
        title: t("deleteProfileTitle"),
        bodyHtml: `<p>${t("deleteProfileBody", { name: escapeHtml(profile.name) })}</p>`,
        okLabel: t("delete"),
        onOk: async () => {
          await invoke("delete_profile", { profileId: profile.id });
        },
      });
    });
    profileList.appendChild(li);
  }
  select.title =
    snap.profiles.find((profile) => profile.id === snap.selectedProfileId)
      ?.name ?? "";
  if (selectWasFocused) select.focus();
  }

  // Accounts: ultra-compact column (search/filter/sort, bulk
  // sleep/wake, virtual list, radar, activity log).
  renderAccountHub(snap);
  renderProjectsPage(snap);

  const active = snap.accounts.find((a) => a.id === snap.activeAccountId);
  // "Preparing…" forever is a lie when there is nothing to prepare:
  // no account yet, or the active account is asleep (restart with a
  // sleeping active account used to sit on this placeholder).
  if (snap.phase === "off" || snap.phase === "connected") {
    if (!active) {
      placeholderTitle.textContent = t("noAccountTitle");
      placeholderText.textContent = t("noAccountText");
    } else if (active.sleeping) {
      placeholderTitle.textContent = t("accountSleepingTitle");
      placeholderText.textContent = t("accountSleepingText");
    }
  }
  const urlPill = $("url-pill");
  const urlText = active?.lastUrl ?? "muse.ai";
  urlPill.textContent = urlText.replace(/^https:\/\//, "");
  urlPill.title = urlText;

  // Privacy isolation controls (do not fight the user while editing).
  const iso = snap.isolation;
  const eff = snap.effectiveIsolation;
  const setSelect = (id: string, value: string) => {
    const el = $<HTMLSelectElement>(id);
    // force = revert after a failed save, even though the control
    // still has focus (the focus guard otherwise kept the unsaved
    // value on screen as if it had stuck).
    if (force || document.activeElement !== el) el.value = value;
  };
  setSelect("iso-tz-mode", iso.timezoneMode);
  setSelect("iso-tz-custom", iso.customTimezone);
  setSelect("iso-lang-mode", iso.languageMode);
  setSelect("iso-lang-custom", iso.customLanguage);
  setSelect("iso-geo", iso.geolocation);
  const webrtc = $<HTMLInputElement>("iso-webrtc");
  if (force || document.activeElement !== webrtc) webrtc.checked = iso.blockWebrtc;
  $("iso-tz-custom").classList.toggle("hidden", iso.timezoneMode !== "custom");
  $("iso-lang-custom").classList.toggle("hidden", iso.languageMode !== "custom");
  const effTz = eff.timezone ?? t("systemTimezone");
  const effLang = eff.language ?? t("systemLanguage");
  $("privacy-summary").textContent = `· ${effTz}`;
  $("iso-effective").textContent = t("pagesSee", {
    tz: effTz,
    lang: effLang,
    geo: eff.geolocation,
    webrtc: eff.blockWebrtc ? t("webrtcBlockedSuffix") : "",
    source: eff.source,
  });
  renderMediaPermissions(snap);
  $("zoom-reset").textContent = `${Math.round(snap.zoom * 100)}%`;

  // App settings + lock screen.
  const setChecked = (id: string, value: boolean) => {
    const el = $<HTMLInputElement>(id);
    if (force || document.activeElement !== el) el.checked = value;
  };
  setChecked("set-check-updates", snap.checkUpdates);
  setChecked("set-close-tray", snap.closeToTray);
  setSelect("set-hotkey", snap.hotkey);
  setSelect("set-auto-lock", String(snap.autoLockMinutes));
  document
    .querySelectorAll<HTMLOptionElement>("#set-auto-lock option")
    .forEach((option) => {
      const n = Number(option.value);
      if (n > 1) option.textContent = t("minutes", { n });
    });
  $("lock-now").classList.toggle("hidden", !snap.lockEnabled);
  $<HTMLButtonElement>("lock-set").textContent = snap.lockEnabled
    ? t("changeAppLock")
    : t("setAppLock");
  $("lock-note").textContent = snap.lockEnabled ? t("lockNoteOn") : t("lockNoteOff");
  const lockScreen = $("lock-screen");
  const wasLocked = !lockScreen.classList.contains("hidden");
  // The account menu is fixed-position above the sidebar; left open
  // it stayed focusable behind the lock screen (Enter could open a
  // rename/delete modal while locked).
  if (snap.locked) {
    closeAccountSheet();
    closeInbox();
  }
  lockScreen.classList.toggle("hidden", !snap.locked);
  syncOverlayInert();
  if (snap.locked && !wasLocked) {
    $<HTMLInputElement>("lock-password").value = "";
    $("lock-error").classList.add("hidden");
    $<HTMLInputElement>("lock-password").focus();
  }
  if (!snap.locked && wasLocked && (modalOpen || tourIndex >= 0)) {
    // Unlocking must not resurrect the account webview over a modal
    // or tour that was open when the lock engaged.
    void setNativeViewsHiddenForModal(true);
  }
  if (!snap.locked && wasLocked) flushPendingMedia();

  renderAltProfiles(snap);
  $("download-dir-note").textContent = snap.downloadDir ?? t("downloadFolderDefault");
  // Tour forces the sidebar open locally; a snapshot must not
  // slam it shut mid-tour (spotlight would point at nothing).
  if (tourIndex < 0) sidebarOpenPref = snap.sidebarOpen;
  syncDrawer();
  setChecked("set-notifications", snap.notificationsEnabled);
  setChecked("set-notification-sound", snap.notificationSound);
  const startupNote = $("startup-error-note");
  if (snap.startupErrorFile) {
    startupNote.textContent = t("startupErrorNote", { file: snap.startupErrorFile });
    startupNote.classList.remove("hidden");
  } else {
    startupNote.classList.add("hidden");
  }

  // Prefill manual proxy form from saved route (never the password).
  if (snap.route.kind === "manual") {
    manualType = snap.route.proxyType === "http" ? "http" : "socks5";
    updateManualSegments();
    const host = $<HTMLInputElement>("manual-host");
    const port = $<HTMLInputElement>("manual-port");
    const user = $<HTMLInputElement>("manual-user");
    if (document.activeElement !== host) host.value = snap.route.host;
    if (document.activeElement !== port) port.value = String(snap.route.port);
    if (document.activeElement !== user) user.value = snap.route.username;
  }
}

// --------------------------------------------------------------- actions

function updateManualSegments() {
  for (const [id, type] of [
    ["manual-type-socks5", "socks5"],
    ["manual-type-http", "http"],
  ] as const) {
    $(id).classList.toggle("active", manualType === type);
    $(id).setAttribute("aria-pressed", String(manualType === type));
  }
}

async function setRoute(pref: RoutePref) {
  try {
    await invoke("set_route", { pref });
  } catch (error) {
    fail(error);
  }
}

function providerGuideHtml(providerId: string): string {
  const provider = providerById(providerId);
  const badge =
    provider.status === "wireguard"
      ? `<span class="badge badge-ok">${t("wireguardSupported")}</span>`
      : provider.status === "openvpn-only"
        ? `<span class="badge badge-no">${t("openvpnOnly")}</span>`
        : `<span class="badge badge-no">${t("notVerified")}</span>`;
  const stepList =
    uiLanguage() === "id" && provider.stepsId ? provider.stepsId : provider.steps;
  const steps =
    stepList.length > 0
      ? `<ol>${stepList.map((s) => `<li>${escapeHtml(s)}</li>`).join("")}</ol>`
      : "";
  const noteText =
    uiLanguage() === "id" && provider.noteId ? provider.noteId : provider.note;
  const note = noteText ? `<p class="provider-note">${escapeHtml(noteText)}</p>` : "";
  const link = provider.guideUrl
    ? `<p><a href="#" id="provider-guide-link">${t("openOfficialGuide", { name: escapeHtml(provider.name) })}</a></p>`
    : "";
  // The step-by-step guide lives in a closed <details>: it is long, and
  // it must never decide the modal's height or push the footer buttons
  // off-screen. Only the status badge shows up front.
  return `<p>${badge}</p>
    <details id="import-guide-details">
      <summary>${t("howToConf")}</summary>
      ${steps}${note}${link}
      <p class="provider-note">${t("confPrivateKeyNote")}</p>
    </details>`;
}

function showImportFlow(target?: VpnProfileMeta) {
  const options = PROVIDERS.map(
    (p) =>
      `<option value="${p.id}"${target && p.id === target.provider ? " selected" : ""}>${escapeHtml(p.name)}${p.status === "wireguard" ? "" : t("notSupportedYetSuffix")}</option>`,
  ).join("");
  showModal({
    title: target ? t("reimportTitle", { name: target.name }) : t("importProfileTitle"),
    wide: true,
    bodyHtml: `
      ${target ? `<p class="provider-note">${t("reimportNote")}</p>` : ""}
      <label class="field-label" for="import-provider">${t("provider")}</label>
      <select id="import-provider">${options}</select>
      <div id="import-guide"></div>
      <label class="field-label" for="import-name">${t("profileName")}</label>
      <input id="import-name" type="text" placeholder="${t("profileNamePlaceholder")}" autocomplete="off" value="${target ? escapeHtml(target.name) : ""}">
      <details id="import-paste-box">
        <summary>${t("pasteInstead")}</summary>
        <label class="field-label" for="import-paste">${t("pasteWhole")}</label>
        <textarea id="import-paste" rows="6" spellcheck="false" autocomplete="off" placeholder="[Interface]&#10;PrivateKey = …"></textarea>
        <p class="provider-note">${t("pasteNote")}</p>
      </details>
    `,
    okLabel: t("chooseConf"),
    onOk: async () => {
      const providerId = $<HTMLSelectElement>("import-provider").value;
      const provider = providerById(providerId);
      if (provider.status !== "wireguard") {
        toast(t("cannotImportYet", { name: provider.name }));
        return false;
      }
      const name =
        $<HTMLInputElement>("import-name").value.trim() ||
        t("profileSuffix", { name: provider.name });
      const pasted = $<HTMLTextAreaElement>("import-paste").value.trim();
      if (pasted) {
        await invoke("import_profile_text", {
          provider: providerId,
          name,
          text: pasted,
          profileId: target?.id ?? null,
        });
        toast(target ? t("reimportedToast") : t("importedToast"));
        return;
      }
      const path = await invoke<string | null>("pick_conf_file");
      if (!path) {
        toast(t("noFileChosen"));
        return false;
      }
      await invoke("import_profile", {
        provider: providerId,
        name,
        path,
        profileId: target?.id ?? null,
      });
      toast(target ? t("reimportedToast") : t("importedToast"));
    },
  });
  const select = $<HTMLSelectElement>("import-provider");
  const guide = $("import-guide");
  const update = () => {
    guide.innerHTML = providerGuideHtml(select.value);
    const link = document.getElementById("provider-guide-link");
    link?.addEventListener("click", async (event) => {
      event.preventDefault();
      const url = providerById(select.value).guideUrl;
      if (url) {
        try {
          await invoke("open_external", { url });
        } catch (error) {
          fail(error);
        }
      }
    });
    const okButton = $<HTMLButtonElement>("modal-ok");
    okButton.disabled = providerById(select.value).status !== "wireguard";
    okButton.style.opacity = okButton.disabled ? "0.45" : "1";
  };
  select.addEventListener("change", update);
  update();
  const paste = $<HTMLTextAreaElement>("import-paste");
  paste.addEventListener("input", () => {
    $<HTMLButtonElement>("modal-ok").textContent = paste.value.trim()
      ? t("importPasted")
      : t("chooseConf");
  });
}

function showDiagnostics() {
  const snap = snapshot;
  const lines = [
    `Muse Deck v${snap?.version ?? "?"}`,
    `Route: ${snap?.route.kind ?? "?"} · phase: ${snap?.phase ?? "?"}`,
    `Accounts: ${snap?.accounts.length ?? 0} · VPN profiles: ${snap?.profiles.length ?? 0} · alt profiles: ${snap?.altProfiles.length ?? 0}`,
    `Startup error file: ${snap?.startupErrorFile ?? "none"}`,
    `Encryption available: ${snap?.encryptionAvailable ? "yes" : "no"}`,
    `Profiles needing re-import: ${snap?.profiles.filter((p) => p.needsReimport).length ?? 0}`,
    `Manual password needs re-entry: ${snap?.manualPasswordNeedsReentry ? "yes" : "no"}`,
    `Shell viewport: ${window.innerWidth}x${window.innerHeight} @${window.devicePixelRatio}x`,
    `Isolation: tz=${snap?.effectiveIsolation.timezone ?? "system"} lang=${snap?.effectiveIsolation.language ?? "system"} geo=${snap?.effectiveIsolation.geolocation ?? "?"} webrtcBlocked=${snap?.effectiveIsolation.blockWebrtc ?? "?"} (${snap?.effectiveIsolation.source ?? "?"})`,
    `Zoom: ${snap ? Math.round(snap.zoom * 100) : "?"}%`,
    `Public IP shown: ${snap?.publicIp ?? "unknown"}`,
    `Last message: ${snap?.message ?? "none"}`,
    ...(snap?.warnings.map((w) => `Warning: ${w}`) ?? []),
  ];
  showModal({
    title: t("diagnostics"),
    wide: true,
    bodyHtml: `<p>${t("diagnosticsSafe")}</p>
      <pre id="diagnostics-text" class="diagnostics">${escapeHtml(lines.join("\n"))}</pre>`,
    okLabel: t("copyDiagnostics"),
    onOk: async () => {
      const copied = await copyTextToClipboard(lines.join("\n"));
      toast(t(copied ? "diagnosticsCopied" : "diagnosticsCopyFailed"));
      // Keep the modal open on failure so the text stays visible
      // for a manual copy instead of vanishing with a false toast.
      return copied ? undefined : false;
    },
  });
}

// ------------------------------------------------- alternative routes
// Optional extras under "Other route options"; WireGuard stays the
// default route and its switch/profile UI is untouched.

function renderAltProfiles(snap: Snapshot) {
  const sig = JSON.stringify([uiLanguage(), snap.route, snap.altProfiles]);
  if (sig === lastAltSig) return;
  lastAltSig = sig;
  const renderList = (listId: string, profiles: AltProfileMeta[]) => {
    const list = $(listId);
    list.innerHTML = "";
    for (const profile of profiles) {
      const inUse =
        (snap.route.kind === "xray" || snap.route.kind === "ssh") &&
        snap.route.profileId === profile.id;
      const li = document.createElement("li");
      li.className = "alt-item";
      const hostKey =
        profile.kind === "ssh"
          ? `<span class="alt-meta">${profile.hostKeyFingerprint ? `${t("hostKeyFingerprint")}: ${escapeHtml(profile.hostKeyFingerprint)}` : t("hostKeyNotYet")}</span>`
          : "";
      li.innerHTML = `
        <span class="p-main">
          <span class="p-name" title="${escapeHtml(profile.name)}">${escapeHtml(profile.name)}</span>
          <span class="alt-meta">${escapeHtml(profile.summary)} · ${escapeHtml(profile.host)}:${profile.port}</span>
          ${hostKey}
        </span>
        ${inUse ? `<span class="badge badge-ok">${t("routeInUse")}</span>` : `<button class="mini-btn" data-action="use">${t("useRoute")}</button>`}
        ${profile.kind === "ssh" && profile.hostKeyFingerprint ? `<button class="mini-btn" data-action="reset-key">${t("resetHostKey")}</button>` : ""}
        <button class="mini-btn danger" data-action="delete">${t("delete")}</button>`;
      li.querySelector('[data-action="use"]')?.addEventListener("click", async () => {
        await setRoute(
          profile.kind === "ssh"
            ? { kind: "ssh", profileId: profile.id }
            : { kind: "xray", profileId: profile.id },
        );
      });
      li.querySelector('[data-action="reset-key"]')?.addEventListener("click", () => {
        showModal({
          title: t("resetHostKeyTitle"),
          bodyHtml: `<p>${t("resetHostKeyBody")}</p>`,
          okLabel: t("resetHostKey"),
          onOk: async () => {
            await invoke("reset_ssh_host_key", { profileId: profile.id });
          },
        });
      });
      li.querySelector('[data-action="delete"]')?.addEventListener("click", () => {
        showModal({
          title: t("deleteAltTitle"),
          bodyHtml: `<p>${t("deleteAltBody", { name: escapeHtml(profile.name) })}</p>`,
          okLabel: t("delete"),
          onOk: async () => {
            await invoke("delete_alt_profile", { profileId: profile.id });
          },
        });
      });
      list.appendChild(li);
    }
  };
  renderList("alt-list", snap.altProfiles.filter((p) => p.kind !== "ssh"));
  renderList("ssh-list", snap.altProfiles.filter((p) => p.kind === "ssh"));
}

let sshAuthMethod = "password";
let sshKeyPath: string | null = null;

function updateSshAuthSegments() {
  for (const [id, method] of [
    ["ssh-auth-password", "password"],
    ["ssh-auth-key", "key"],
  ] as const) {
    $(id).classList.toggle("active", sshAuthMethod === method);
    $(id).setAttribute("aria-pressed", String(sshAuthMethod === method));
  }
  $("ssh-password-box").classList.toggle("hidden", sshAuthMethod !== "password");
  $("ssh-key-box").classList.toggle("hidden", sshAuthMethod !== "key");
}

// ------------------------------------------------- account e-mail,
// layout, tidy-up

function showEmailModal(account: Account) {
  showModal({
    title: t("emailTitle", { name: account.name }),
    bodyHtml: `
      <p>${t("emailBody")}</p>
      <label class="field-label" for="email-input">${t("accountEmail")}</label>
      <input id="email-input" type="text" autocomplete="off" spellcheck="false"
        placeholder="${t("emailPlaceholder")}" value="${escapeHtml(account.email ?? "")}">
      <label class="check-row" for="email-autofill">
        <input id="email-autofill" type="checkbox" ${account.emailAutofill ? "checked" : ""}>
        <span>${t("emailAutofillToggle")}</span>
      </label>`,
    okLabel: t("save"),
    extraLabel: account.email ? t("removeEmail") : undefined,
    onExtra: async () => {
      await invoke("set_account_email", {
        accountId: account.id,
        email: null,
        autofill: true,
      });
      toast(t("emailRemoved"));
    },
    onOk: async () => {
      const email = $<HTMLInputElement>("email-input").value.trim();
      const autofill = $<HTMLInputElement>("email-autofill").checked;
      await invoke("set_account_email", {
        accountId: account.id,
        email: email || null,
        autofill,
      });
      toast(email ? t("emailSaved") : t("emailRemoved"));
    },
  });
}

/**
 * Honest tidy-up: duplicates are detected from shared e-mail/name;
 * "may need sign-in" is only a guess from the last URL seen. The
 * dialog never deletes by itself — each action is confirmed.
 */
// ------------------------------------------------- profile hub
// Ultra-compact account column. Rows are virtualized: only the
// visible window (+ a small buffer) exists in the DOM, so 50+
// accounts scroll like five. Sleeping accounts render as rows
// only — their webviews are the backend's business and stay
// uncreated until woken (existing behaviour, untouched here).

function rowHeightPx(): number {
  const root =
    Number.parseFloat(getComputedStyle(document.documentElement).fontSize) || 16;
  // Two text lines (name + usage) need 42px at the default 16px
  // root; rem-based so large system text grows rows instead of
  // clipping/overlapping them (CSS max(42px, 2.625rem) matches).
  return Math.max(42, Math.round(2.625 * root));
}

function filteredAccounts(snap: Snapshot): Account[] {
  const query = accountQuery.trim().toLowerCase();
  const list = snap.accounts.filter((account) => {
    if (accountFilter === "on" && account.sleeping) return false;
    if (accountFilter === "sleeping" && !account.sleeping) return false;
    if (accountFilter === "pinned" && !isPinned(account)) return false;
    if (
      query &&
      !account.name.toLowerCase().includes(query) &&
      !(account.email ?? "").toLowerCase().includes(query) &&
      !(folderNameOf(snap, account) ?? "").toLowerCase().includes(query)
    ) {
      return false;
    }
    return true;
  });
  const byName = (a: Account, b: Account) =>
    a.name.localeCompare(b.name, undefined, { sensitivity: "base" });
  list.sort((a, b) => {
    // Pinned accounts always sit on top, whatever the sort.
    const pin = Number(isPinned(b)) - Number(isPinned(a));
    if (pin) return pin;
    if (accountSort === "recent") {
      return (b.lastActiveAt ?? 0) - (a.lastActiveAt ?? 0) || byName(a, b);
    }
    return byName(a, b);
  });
  return list;
}

function sessionLabel(account: Account): string {
  return account.sleeping
    ? t("sleepingNow")
    : account.sessionStatus === "active"
      ? t("sessionActive")
      : account.sessionStatus === "may-need-sign-in"
        ? t("mayNeedSignIn")
        : t("neverOpened");
}

async function switchToAccount(account: Account) {
  closeDrawer();
  const wasActive = snapshot?.activeAccountId === account.id && !account.sleeping;
  try {
    await invoke("switch_account", { accountId: account.id });
    if (!wasActive) logActivity("activitySwitched", { name: account.name });
  } catch (error) {
    fail(error);
  }
}

async function toggleAccountSleeping(account: Account) {
  try {
    await invoke("set_account_sleeping", {
      accountId: account.id,
      sleeping: !account.sleeping,
    });
    logActivity(account.sleeping ? "activityWoke" : "activitySlept", {
      name: account.name,
    });
    if (!account.sleeping) toast(t("accountSlept"));
  } catch (error) {
    fail(error);
  }
}

async function setPinned(account: Account, next: boolean) {
  const previous = pinOverrides.get(account.id);
  pinOverrides.set(account.id, next);
  savePinOverrides();
  logActivity(next ? "activityPinned" : "activityUnpinned", {
    name: account.name,
  });
  if (snapshot) renderAccountHub(snapshot);
  try {
    const result = await invoke<Snapshot | undefined>("set_account_pinned", {
      accountId: account.id,
      pinned: next,
    });
    if (result && typeof result === "object" && "accounts" in result) {
      render(result);
    }
  } catch (error) {
    if (isMissingCommand(error)) return; // local override is the store
    if (previous === undefined) pinOverrides.delete(account.id);
    else pinOverrides.set(account.id, previous);
    savePinOverrides();
    if (snapshot) renderAccountHub(snapshot);
    fail(error);
  }
}

/** Accounts that are awake but doing nothing: not the active
 *  account and no agent working / waiting / possibly stuck.
 *  "Sleep idle" targets exactly these. */
function idleTargets(snap: Snapshot): Account[] {
  return snap.accounts.filter((account) => {
    if (account.sleeping || account.id === snap.activeAccountId) return false;
    const kind = agentStatusFor(snap, account)?.kind;
    return kind !== "working" && kind !== "waiting-approval" && kind !== "stuck";
  });
}

async function runBulkSleeping(
  targets: Account[],
  sleeping: boolean,
  kind: "shown" | "idle",
) {
  if (bulkBusy || targets.length === 0) return;
  bulkBusy = true;
  if (snapshot) renderAccountHub(snapshot);
  let done = 0;
  let failed = 0;
  for (const account of targets) {
    try {
      await invoke("set_account_sleeping", {
        accountId: account.id,
        sleeping,
      });
      done += 1;
    } catch {
      failed += 1;
    }
  }
  bulkBusy = false;
  if (done > 0) {
    if (kind === "idle") {
      logActivity("activitySleepIdle", { n: done });
      toast(t("sleepIdleDone", { n: done }));
    } else {
      logActivity(sleeping ? "activityBulkSlept" : "activityBulkWoke", {
        n: done,
      });
      toast(t(sleeping ? "bulkSleepDone" : "bulkWakeDone", { n: done }));
    }
  }
  if (failed > 0) toast(t("bulkFailed", { n: failed }));
  if (snapshot) renderAccountHub(snapshot);
}

async function bulkSetSleeping(sleeping: boolean) {
  if (bulkBusy || !snapshot) return;
  const targets = filteredAccounts(snapshot).filter(
    (account) => account.sleeping !== sleeping,
  );
  if (targets.length === 0) return;
  // Waking many accounts at once loads many pages into RAM; make
  // that a deliberate choice. Sleeping is always safe to bulk-do.
  if (!sleeping && targets.length > 5) {
    showModal({
      title: t("bulkWakeConfirmTitle", { n: targets.length }),
      bodyHtml: `<p>${t("bulkWakeConfirmBody")}</p>`,
      okLabel: t("bulkWake"),
      onOk: () => runBulkSleeping(targets, sleeping, "shown"),
    });
    return;
  }
  await runBulkSleeping(targets, sleeping, "shown");
}

async function sleepIdleAccounts() {
  if (bulkBusy || !snapshot) return;
  await runBulkSleeping(idleTargets(snapshot), true, "idle");
}

function renderAccountHub(snap: Snapshot) {
  // Drop pin overrides the backend now agrees with.
  let overridesChanged = false;
  for (const account of snap.accounts) {
    if (
      typeof account.pinned === "boolean" &&
      pinOverrides.get(account.id) === account.pinned
    ) {
      pinOverrides.delete(account.id);
      overridesChanged = true;
    }
  }
  if (overridesChanged) savePinOverrides();

  // Agent radar transitions -> activity log (not the first sighting,
  // so opening the app does not flood the log).
  for (const account of snap.accounts) {
    const info = agentStatusFor(snap, account);
    if (!info) continue;
    const previous = prevAgentKind.get(account.id);
    if (previous && previous !== info.kind) {
      logActivity("activityAgent", {
        name: account.name,
        status: agentStatusLabel(info.kind),
      });
    }
    prevAgentKind.set(account.id, info.kind);
  }

  const onCount = snap.accounts.filter((a) => !a.sleeping).length;
  const sleepingCount = snap.accounts.length - onCount;
  $("account-count").textContent = String(snap.accounts.length);
  $("account-summary").textContent = t("accountSummary", {
    active: onCount,
    sleeping: sleepingCount,
  });
  $<HTMLButtonElement>("sleep-idle").disabled =
    bulkBusy || idleTargets(snap).length === 0;

  document
    .querySelectorAll<HTMLButtonElement>(".filter-seg")
    .forEach((button) => {
      const active = button.dataset.filter === accountFilter;
      button.classList.toggle("active", active);
      button.setAttribute("aria-pressed", String(active));
    });
  const sortSelect = $<HTMLSelectElement>("account-sort");
  if (document.activeElement !== sortSelect) sortSelect.value = accountSort;

  const list = filteredAccounts(snap);
  const shown = $("hub-shown");
  const isFiltered = list.length !== snap.accounts.length;
  shown.textContent = isFiltered
    ? t("shownCount", { shown: list.length, total: snap.accounts.length })
    : "";
  shown.classList.toggle("hidden", !isFiltered);
  const orgRowsNow = buildOrgRows(snap);
  const hasOrgContent = orgRowsNow.some(
    (row) => row.kind === "account" || row.kind === "folder",
  );
  $("account-empty").classList.toggle("hidden", hasOrgContent);
  const sleepTargets = list.filter((a) => !a.sleeping).length;
  const wakeTargets = list.filter((a) => a.sleeping).length;
  $<HTMLButtonElement>("bulk-sleep").disabled = bulkBusy || sleepTargets === 0;
  $<HTMLButtonElement>("bulk-wake").disabled = bulkBusy || wakeTargets === 0;

  const sig = JSON.stringify([
    uiLanguage(),
    snap.activeAccountId,
    currentCountryCode,
    accountQuery,
    accountFilter,
    accountSort,
    bulkBusy,
    organizeBusy,
    foldersOf(snap),
    snap.accounts.map((a) => {
      const info = agentStatusFor(snap, a);
      return [
        a.id, a.name, a.sleeping, a.sessionStatus, a.lastActiveAt,
        a.email, a.folderId ?? "", isPinned(a), info?.kind ?? "", info?.since ?? 0,
        a.weeklyUsedPct ?? null, a.additionalMillions ?? null,
      ];
    }),
  ]);
  // Never rebuild the rows mid-drag: replacing the drop target
  // node kills the drag (radar snapshots arrive while
  // dragging). The deferred render runs on release.
  if (sig !== lastHubSig && !dragPayload) {
    lastHubSig = sig;
    renderAccountWindow();
  }

  // Decision inbox bell (pending auto-approve cards included).
  const decisionCount = decisionBadgeCount(snap);
  const badge = $("bell-badge");
  badge.textContent = String(decisionCount);
  badge.classList.toggle("hidden", decisionCount === 0);
  const bellLabel =
    decisionCount > 0
      ? t("decisionBellCount", { n: decisionCount })
      : t("decisionInbox");
  $("decision-bell").setAttribute("aria-label", bellLabel);
  $("decision-bell").title = bellLabel;
  if (inboxOpen) renderInbox();
  if (sheetAccountId !== null) renderAccountSheet();
  renderActivityLog();
}

/** Render only the visible slice of the organize rows (+ buffer).
 *  Folder/project/chat rows share the account row height, so one
 *  virtual window covers the whole grouped list. */
function renderAccountWindow() {
  const snap = snapshot;
  if (!snap) return;
  const rows = buildOrgRows(snap);
  const viewport = $("account-viewport");
  const spacer = $("account-spacer");
  const ul = $("account-list");
  const rowHeight = rowHeightPx();
  const totalHeight = rows.length * rowHeight;
  spacer.style.height = `${totalHeight}px`;
  viewport.classList.toggle("hidden", rows.length === 0);
  if (rows.length === 0) {
    ul.innerHTML = "";
    delete ul.dataset.windowKey;
    renderAzRail([]);
    return;
  }
  const maxScroll = Math.max(0, totalHeight - viewport.clientHeight);
  if (viewport.scrollTop > maxScroll) viewport.scrollTop = maxScroll;
  const buffer = 6;
  const visible = Math.ceil(viewport.clientHeight / rowHeight) || 10;
  const start = Math.max(0, Math.floor(viewport.scrollTop / rowHeight) - buffer);
  const end = Math.min(rows.length, start + visible + buffer * 2);
  const windowKey = `${start}:${end}:${lastHubSig}:${flashAccountId ?? ""}`;
  if (ul.dataset.windowKey === windowKey) {
    maybeRenderAzRail(snap);
    return;
  }
  ul.dataset.windowKey = windowKey;
  ul.style.transform = `translateY(${start * rowHeight}px)`;
  ul.innerHTML = "";
  for (let index = start; index < end; index += 1) {
    ul.appendChild(buildOrgRow(rows[index], index));
  }
  maybeRenderAzRail(snap);
}

/** A–Z rail only for the plain ungrouped list: with folders the
 *  letters would point at the wrong rows. (Projects live on
 *  their own page now, never in this column.) */
function maybeRenderAzRail(snap: Snapshot) {
  if (foldersOf(snap).length > 0 || accountQuery) {
    renderAzRail([]);
    return;
  }
  renderAzRail(filteredAccounts(snap));
}

function usageLine(account: Account, full = false): string {
  const parts: string[] = [];
  const weekly = account.weeklyUsedPct;
  const bonus = account.additionalMillions;
  if (typeof weekly === "number") {
    const left = 100 - weekly;
    // The account-main column is ~81px in the 200px panel: the
    // full "Mingguan sisa 97% · Bonus 1B" ellipsized to
    // "Mingguan sisa …", clipping both numbers away. The row
    // shows the compact form; the full wording stays in the
    // title/aria-label (full = true).
    if (full) parts.push(t("usageWeeklyLeft", { pct: left }));
    else if (typeof bonus === "number") parts.push(`${left}%`);
    else parts.push(t("usageWeeklyShort", { pct: left }));
  }
  if (typeof bonus === "number") {
    // Short row form floors big balances to whole B ("+31B"):
    // "100% · +31.5B" ellipsizes in the ~71px main column when
    // the A–Z rail is up, clipping the number it exists to
    // show. The full title keeps the tenth, also floored —
    // the row must never claim more bonus than is left
    // (1999M is "+1B" / "1.9B", never "2B" / "2.0B").
    const amount = bonus >= 1000
      ? full && bonus % 1000
        ? `${(Math.floor(bonus / 100) / 10).toFixed(1)}B`
        : `${Math.floor(bonus / 1000)}B`
      : `${bonus}M`;
    // "+250M" next to the weekly percent: "Bonus 250M" still
    // clipped in the row; the full label is in the title.
    if (!full && typeof weekly === "number") parts.push(`+${amount}`);
    else parts.push(t("usageBonus", { amount }));
  }
  return parts.join(" · ");
}

function buildAccountRow(account: Account, index: number, inFolder = false): HTMLLIElement {
  const snap = snapshot as Snapshot;
  const li = document.createElement("li");
  const pinned = isPinned(account);
  const info = agentStatusFor(snap, account);
  li.className = [
    account.id === snap.activeAccountId ? "active" : "",
    account.sleeping ? "sleeping" : "",
    account.id === flashAccountId ? "flash" : "",
    inFolder ? "org-indent" : "",
  ]
    .filter(Boolean)
    .join(" ");
  li.dataset.accountId = account.id;
  li.dataset.index = String(index);
  li.tabIndex = 0;
  // One 42px row: coloured avatar (radar dot on its corner),
  // name, route country code, pin, green toggle, … menu. Session
  // status lives in the title/aria-label and the account sheet;
  // sleeping uses the short label so it stays readable.
  const statusText = info
    ? agentStatusLabel(info.kind)
    : account.sleeping
      ? t("chipSleeping")
      : sessionLabel(account);
  const usageFull = usageLine(account, true);
  // Never seen yet: the row itself must say how to reveal the
  // numbers. A bare "—" with the hint hiding in a tooltip read
  // as "broken" — the short form fits the column, the full
  // instruction stays in title/aria-label.
  const usageHint = uiLanguage() === "id" ? "Buka Usage" : "Open Usage";
  li.setAttribute(
    "aria-label",
    `${account.name} — ${statusText} — ${usageFull || t("usageUnknown")}`,
  );
  li.title = `${account.name} — ${statusText} — ${usageFull || t("usageUnknown")}`;
  const initial = escapeHtml(account.name.trim().charAt(0).toUpperCase() || "A");
  const on = !account.sleeping;
  li.innerHTML = `
    <span class="avatar-wrap">
      <span class="avatar" style="background:${avatarColor(account)}">${initial}</span>
      <span class="radar-dot${info ? ` radar-${info.kind}` : " radar-none"}"
        ${info ? `title="${escapeHtml(statusText)}"` : ""} aria-hidden="true"></span>
    </span>
    <span class="account-main">
      <span class="account-name">${escapeHtml(account.name)}</span>
      <span class="account-usage" title="${escapeHtml(usageFull || t("usageUnknown"))}">${escapeHtml(usageLine(account) || usageHint)}</span>
    </span>
    <span class="country-code" aria-hidden="true">${escapeHtml(currentCountryCode || "—")}</span>
    <button class="pin-btn${pinned ? " pinned" : ""}" data-action="pin" type="button"
      aria-pressed="${pinned}"
      aria-label="${escapeHtml(pinned ? t("unpinAccount") : t("pinAccount"))}"
      title="${escapeHtml(pinned ? t("unpinAccount") : t("pinAccount"))}">
      <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M9 4h6l-1 6 3 3H7l3-3z"/><path d="M12 13v7"/></svg>
    </button>
    <button class="account-switch${on ? " on" : ""}" data-action="sleep" type="button"
      role="switch" aria-checked="${on}"
      aria-label="${escapeHtml(on ? t("accountOnHint") : t("accountOffHint"))}"
      title="${escapeHtml(on ? t("accountOnHint") : t("accountOffHint"))}">
      <span class="switch-track"><span class="switch-thumb"></span></span>
    </button>
    <button class="account-menu-btn" data-action="menu" type="button"
      aria-haspopup="dialog" aria-label="${escapeHtml(t("accountMenu"))}"
      title="${escapeHtml(t("accountMenu"))}">…</button>`;
  li.addEventListener("click", (event) => {
    if ((event.target as HTMLElement).closest("button")) return;
    void switchToAccount(account);
  });
  li.addEventListener("keydown", (event) => {
    if (event.target !== li) return;
    if (event.key === "Enter" || event.key === " ") {
      event.preventDefault();
      void switchToAccount(account);
    } else if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      event.preventDefault();
      focusOrgRow(index + (event.key === "ArrowDown" ? 1 : -1));
    }
  });
  li.querySelector('[data-action="sleep"]')?.addEventListener("click", () => {
    void toggleAccountSleeping(account);
  });
  li.querySelector('[data-action="pin"]')?.addEventListener("click", () => {
    void setPinned(account, !pinned);
  });
  li.querySelector('[data-action="menu"]')?.addEventListener("click", (event) => {
    showAccountSheet(account, event.currentTarget as HTMLElement);
  });
  // Drag onto a folder header (or the No folder header) to move;
  // Move to folder in the account sheet is the accessible path.
  wireDragSource(li, { type: "account", id: account.id });
  return li;
}

/** Keyboard walk through the virtual rows: scroll the target
 *  into the rendered window first, then focus its row. */
function focusOrgRow(index: number) {
  const snap = snapshot;
  if (!snap) return;
  const rows = buildOrgRows(snap);
  if (index < 0 || index >= rows.length) return;
  const viewport = $("account-viewport");
  const rowHeight = rowHeightPx();
  const top = index * rowHeight;
  if (top < viewport.scrollTop) viewport.scrollTop = top;
  else if (top + rowHeight > viewport.scrollTop + viewport.clientHeight) {
    viewport.scrollTop = top + rowHeight - viewport.clientHeight;
  }
  renderAccountWindow();
  $("account-list")
    .querySelector<HTMLElement>(`li[data-index="${index}"]`)
    ?.focus();
}

/** A–Z fast-scroll rail, shown only when the list is long enough
 *  for it to help. Letters jump to their first account in the
 *  current filter/sort order. */
function renderAzRail(list: Account[]) {
  const rail = $("az-rail");
  const show = list.length > 18;
  rail.classList.toggle("hidden", !show);
  $("account-viewport").classList.toggle("has-az", show);
  if (!show) {
    lastAzSig = "";
    return;
  }
  const firstIndex = new Map<string, number>();
  list.forEach((account, index) => {
    const letter = account.name.trim().charAt(0).toUpperCase();
    const key = letter >= "A" && letter <= "Z" ? letter : "#";
    if (!firstIndex.has(key)) firstIndex.set(key, index);
  });
  const sig = [...firstIndex.entries()].map(([k, v]) => `${k}${v}`).join(",");
  if (sig === lastAzSig) return;
  lastAzSig = sig;
  rail.innerHTML = "";
  // Rail reads A-Z top to bottom even when pinned accounts put
  // their letters first in the list order.
  const letters = [...firstIndex.entries()].sort(([a], [b]) =>
    a === "#" ? 1 : b === "#" ? -1 : a.localeCompare(b),
  );
  for (const [letter, index] of letters) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "az-btn";
    button.textContent = letter;
    button.setAttribute("aria-label", `${t("azRailLabel")}: ${letter}`);
    button.addEventListener("click", () => {
      const viewport = $("account-viewport");
      viewport.scrollTop = index * rowHeightPx();
      renderAccountWindow();
      flashRow(list[index]?.id ?? null);
    });
    rail.appendChild(button);
  }
}

function flashRow(accountId: string | null) {
  flashAccountId = accountId;
  const ul = $("account-list");
  delete ul.dataset.windowKey;
  renderAccountWindow();
  window.setTimeout(() => {
    if (flashAccountId !== accountId) return;
    flashAccountId = null;
    ul.querySelector("li.flash")?.classList.remove("flash");
  }, 1600);
}

/** Jump to an account from the decision inbox: reveal it in the
 *  list (clearing search/filter and expanding its folder if they
 *  hide it), flash its row, and open it. Navigation only — no
 *  approval is executed. */
function jumpToAccount(accountId: string) {
  const snap = snapshot;
  if (!snap) return;
  showPanel("accounts");
  const account = snap.accounts.find((a) => a.id === accountId);
  const folder = account?.folderId
    ? foldersOf(snap).find((f) => f.id === account.folderId)
    : undefined;
  if (folder?.collapsed) {
    void invoke("set_folder_collapsed", {
      folderId: folder.id, collapsed: false,
    }).catch(() => undefined);
  }
  const findIndex = () =>
    buildOrgRows(snap).findIndex(
      (row) => row.kind === "account" && row.account.id === accountId,
    );
  let index = findIndex();
  if (index < 0) {
    accountQuery = "";
    $<HTMLInputElement>("account-search").value = "";
    accountFilter = "all";
    index = findIndex();
  }
  renderAccountHub(snap);
  if (index >= 0) {
    const viewport = $("account-viewport");
    viewport.scrollTop = Math.max(0, index * rowHeightPx() - rowHeightPx() * 2);
    flashRow(accountId);
  }
  if (account) void switchToAccount(account);
}

let lastActivitySig = "";
function renderActivityLog() {
  const backend = snapshot ? backendActivity(snapshot) : [];
  // The backend records sleep/wake itself; drop the local copy of
  // the same event so the panel never shows it twice.
  const local = activityLog.filter(
    (entry) =>
      !(
        (entry.key === "activitySlept" || entry.key === "activityWoke") &&
        backend.some(
          (b) =>
            b.key === entry.key &&
            b.vars?.name === entry.vars?.name &&
            Math.abs(b.at - entry.at) < 15000,
        )
      ),
  );
  const entries = [...local, ...backend]
    .sort((a, b) => b.at - a.at)
    .slice(0, 40);
  const sig = JSON.stringify([
    uiLanguage(),
    entries.map((e) => [e.at, e.key ?? "", e.text ?? "", e.vars ?? null]),
  ]);
  if (sig === lastActivitySig) return;
  lastActivitySig = sig;
  $("activity-count").textContent = entries.length ? `(${entries.length})` : "";
  $("activity-empty").classList.toggle("hidden", entries.length > 0);
  $("activity-list").innerHTML = entries
    .map((entry) => {
      const time = new Date(entry.at).toLocaleTimeString(undefined, {
        hour: "2-digit",
        minute: "2-digit",
      });
      const text = entry.key
        ? t(entry.key, entry.vars)
        : (entry.text ?? "");
      return `<li><span class="activity-time">${escapeHtml(time)}</span><span>${escapeHtml(text)}</span></li>`;
    })
    .join("");
}

// ------------------------------------------------- organize
// Folders group accounts (Discord-style); projects hold saved
// side chats {title, muse.ai link, linked account}. The backend
// (organize.rs) owns validation + persistence; the shell keeps
// the previous organize state only to offer Undo after a
// delete/move (restore_organize re-validates it like a backup).

interface AccountFolder {
  id: string;
  name: string;
  collapsed: boolean;
}

interface SavedChat {
  id: string;
  title: string;
  url: string;
  /** Empty = the linked account is gone; fix or delete, never open. */
  accountId: string;
}

interface Project {
  id: string;
  name: string;
  collapsed: boolean;
  chats: SavedChat[];
}

/** Rows of the Accounts column: folders + accounts only.
 *  Projects have their own full page (renderProjectsPage). */
type OrgRow =
  | { kind: "folder"; folder: AccountFolder; count: number; agg: AgentStatusKind | null }
  | { kind: "ungrouped" }
  | { kind: "account"; account: Account; inFolder: boolean }
  | { kind: "empty"; text: string; dropFolderId?: string | null };

let organizeBusy = false;
let dragPayload: { type: "account" | "folder" | "project" | "chat"; id: string; projectId?: string } | null = null;

function foldersOf(snap: Snapshot): AccountFolder[] {
  return snap.folders ?? [];
}

function projectsOf(snap: Snapshot): Project[] {
  return snap.projects ?? [];
}

function folderNameOf(snap: Snapshot, account: Account): string | null {
  if (!account.folderId) return null;
  return foldersOf(snap).find((f) => f.id === account.folderId)?.name ?? null;
}

/** Folder badge: the most urgent radar state inside wins
 *  (waiting > stuck > working > done). */
function folderAggregate(snap: Snapshot, folderId: string): AgentStatusKind | null {
  const rank: Record<AgentStatusKind, number> = {
    "waiting-approval": 0, stuck: 1, working: 2, done: 3,
  };
  let best: AgentStatusKind | null = null;
  for (const account of snap.accounts) {
    if (account.folderId !== folderId) continue;
    const kind = agentStatusFor(snap, account)?.kind;
    if (kind && (best === null || rank[kind] < rank[best])) best = kind;
  }
  return best;
}

function buildOrgRows(snap: Snapshot): OrgRow[] {
  const q = accountQuery.trim().toLowerCase();
  const searching = q.length > 0;
  const shown = filteredAccounts(snap);
  const shownIds = new Set(shown.map((a) => a.id));
  const rows: OrgRow[] = [];
  const folders = foldersOf(snap);

  for (const folder of folders) {
    const members = snap.accounts.filter((a) => a.folderId === folder.id);
    const visible = shown.filter((a) => a.folderId === folder.id);
    const folderMatches = searching && folder.name.toLowerCase().includes(q);
    if (searching && !folderMatches && visible.length === 0) continue;
    if (!searching && accountFilter !== "all" && visible.length === 0) continue;
    rows.push({
      kind: "folder",
      folder,
      count: members.length,
      agg: folderAggregate(snap, folder.id),
    });
    if (folder.collapsed && !searching) continue;
    for (const account of visible) rows.push({ kind: "account", account, inFolder: true });
    if (visible.length === 0 && accountFilter === "all") {
      rows.push({ kind: "empty", text: t("folderEmpty"), dropFolderId: folder.id });
    }
  }

  const ungrouped = shown.filter(
    (a) => !a.folderId || !folders.some((f) => f.id === a.folderId),
  );
  if (folders.length > 0 && (ungrouped.length > 0 || (!searching && accountFilter === "all"))) {
    rows.push({ kind: "ungrouped" });
  }
  for (const account of ungrouped) {
    if (shownIds.has(account.id)) rows.push({ kind: "account", account, inFolder: false });
  }

  return rows;
}

interface OrganizeCapture {
  folders: AccountFolder[];
  projects: Project[];
  accountFolders: Array<[string, string | null]>;
}

function captureOrganize(snap: Snapshot): OrganizeCapture {
  return {
    folders: foldersOf(snap).map((f) => ({ ...f })),
    projects: projectsOf(snap).map((p) => ({
      ...p,
      chats: p.chats.map((c) => ({ ...c })),
    })),
    accountFolders: snap.accounts.map((a) => [a.id, a.folderId ?? null]),
  };
}

/** Run one organize command; on success offer Undo (restore the
 *  captured state) in the toast. Errors surface honestly. */
async function organizeAction(
  before: OrganizeCapture | null,
  undoText: string | null,
  run: () => Promise<unknown>,
): Promise<boolean> {
  if (organizeBusy) return false;
  organizeBusy = true;
  if (snapshot) {
    renderAccountHub(snapshot);
    renderProjectsPage(snapshot);
  }
  try {
    await run();
    if (before && undoText) {
      toastUndo(undoText, async () => {
        await invoke("restore_organize", {
          folders: before.folders,
          projects: before.projects,
          accountFolders: before.accountFolders,
        });
        toast(t("undone"));
      });
    }
    return true;
  } catch (error) {
    fail(error);
    return false;
  } finally {
    organizeBusy = false;
    if (snapshot) {
      renderAccountHub(snapshot);
      renderProjectsPage(snapshot);
    }
  }
}

interface MenuItem {
  label: string;
  danger?: boolean;
  disabled?: boolean;
  run: () => void;
}

/** Accessible action menu as a modal list (keyboard + focus trap
 *  come from showModal). Cancel is the safe default focus. */
function actionMenu(title: string, items: MenuItem[]) {
  showModal({
    title,
    bodyHtml: `<div class="org-menu">${items
      .map(
        (item, i) =>
          `<button type="button" class="btn ${item.danger ? "btn-danger" : "btn-secondary"}" data-org-menu="${i}" ${item.disabled ? "disabled" : ""}>${escapeHtml(item.label)}</button>`,
      )
      .join("")}</div>`,
    okLabel: t("cancel"),
    cancelLabel: null,
  });
  document.querySelectorAll<HTMLButtonElement>("[data-org-menu]").forEach((button) => {
    button.addEventListener("click", () => {
      const item = items[Number(button.dataset.orgMenu)];
      $("modal-ok").click();
      item?.run();
    });
  });
}

function nameModal(
  title: string,
  placeholder: string,
  initial: string,
  onSave: (name: string) => Promise<void>,
) {
  showModal({
    title,
    input: { value: initial, placeholder },
    okLabel: t("save"),
    onOk: async (value) => {
      if (!value.trim()) throw t("nameRequired");
      await onSave(value.trim());
    },
  });
}

function clearAccountSearch() {
  if (!accountQuery) return;
  accountQuery = "";
  $<HTMLInputElement>("account-search").value = "";
}

function createFolderModal() {
  nameModal(t("newFolder"), t("folderName"), "", async (name) => {
    await invoke("create_folder", { name });
    clearAccountSearch();
    toast(t("folderCreated", { name }));
  });
}

function createProjectModal() {
  nameModal(t("newProject"), t("projectName"), "", async (name) => {
    await invoke("create_project", { name });
    // Land on the Projects page with the new project visible:
    // a search filter hiding it would read as "create failed".
    projectQuery = "";
    const search = document.getElementById("projects-search") as HTMLInputElement | null;
    if (search) search.value = "";
    showPanel("projects");
    toast(t("projectCreated", { name }));
  });
}

function folderMenu(folder: AccountFolder, index: number, total: number) {
  const snap = snapshot;
  if (!snap) return;
  const count = snap.accounts.filter((a) => a.folderId === folder.id).length;
  actionMenu(folder.name, [
    {
      label: t("renameFolder"),
      run: () =>
        nameModal(t("renameFolder"), t("folderName"), folder.name, async (name) => {
          await invoke("rename_folder", { folderId: folder.id, name });
          toast(t("folderRenamed", { name }));
        }),
    },
    {
      label: t("moveEarlier"),
      disabled: index <= 0,
      run: () => void organizeAction(null, null, () =>
        invoke("move_folder", { folderId: folder.id, toIndex: index - 1 })),
    },
    {
      label: t("moveLater"),
      disabled: index >= total - 1,
      run: () => void organizeAction(null, null, () =>
        invoke("move_folder", { folderId: folder.id, toIndex: index + 1 })),
    },
    {
      label: t("deleteFolder"),
      danger: true,
      run: () => {
        const before = snapshot ? captureOrganize(snapshot) : null;
        showModal({
          title: t("deleteFolderTitle", { name: folder.name }),
          bodyHtml: `<p>${escapeHtml(t("deleteFolderBody", { n: count }))}</p>`,
          okLabel: t("delete"),
          onOk: async () => {
            const ok = await organizeAction(
              before,
              t("folderDeleted", { name: folder.name }),
              () => invoke("delete_folder", { folderId: folder.id }),
            );
            if (!ok) throw t("somethingWrong");
          },
        });
      },
    },
  ]);
}

function projectMenu(project: Project, index: number, total: number) {
  actionMenu(project.name, [
    { label: t("newSideChat"), run: () => newSideChatModal(project) },
    { label: t("saveCurrentChat"), run: () => saveCurrentChatModal(project) },
    { label: t("addSideChat"), run: () => sideChatModal(project, null) },
    {
      label: t("renameProject"),
      run: () =>
        nameModal(t("renameProject"), t("projectName"), project.name, async (name) => {
          await invoke("rename_project", { projectId: project.id, name });
          toast(t("projectRenamed", { name }));
        }),
    },
    {
      label: t("moveEarlier"),
      disabled: index <= 0,
      run: () => void organizeAction(null, null, () =>
        invoke("move_project", { projectId: project.id, toIndex: index - 1 })),
    },
    {
      label: t("moveLater"),
      disabled: index >= total - 1,
      run: () => void organizeAction(null, null, () =>
        invoke("move_project", { projectId: project.id, toIndex: index + 1 })),
    },
    {
      label: t("deleteProject"),
      danger: true,
      run: () => {
        const before = snapshot ? captureOrganize(snapshot) : null;
        showModal({
          title: t("deleteProjectTitle", { name: project.name }),
          bodyHtml: `<p>${escapeHtml(t("deleteProjectBody", { n: project.chats.length }))}</p>`,
          okLabel: t("delete"),
          onOk: async () => {
            const ok = await organizeAction(
              before,
              t("projectDeleted", { name: project.name }),
              () => invoke("delete_project", { projectId: project.id }),
            );
            if (!ok) throw t("somethingWrong");
          },
        });
      },
    },
  ]);
}

function saveCurrentChatModal(project: Project) {
  const snap = snapshot;
  const active = snap?.accounts.find((a) => a.id === snap.activeAccountId);
  if (!snap || !active || active.sleeping || !active.lastUrl) {
    toast(t("saveCurrentNoAccount"));
    return;
  }
  showModal({
    title: t("saveCurrentChatTitle", { name: project.name }),
    bodyHtml: `<p>${escapeHtml(t("saveCurrentChatBody", { account: active.name }))}</p>`,
    input: { value: "", placeholder: t("sideChatTitlePlaceholder") },
    okLabel: t("save"),
    onOk: async (value) => {
      if (!value.trim()) throw t("sideChatTitleRequired");
      await invoke("save_current_chat", {
        projectId: project.id,
        title: value.trim(),
      });
      toast(t("sideChatSaved", { title: value.trim() }));
    },
  });
}

/** Add (chat=null) or edit one saved side chat. The link rule is
 *  checked here for a fast honest error and again in the backend. */
function sideChatModal(project: Project, chat: SavedChat | null) {
  const snap = snapshot;
  if (!snap) return;
  const options = snap.accounts
    .map(
      (a) =>
        `<option value="${escapeHtml(a.id)}" ${chat?.accountId === a.id ? "selected" : ""}>${escapeHtml(a.name)}</option>`,
    )
    .join("");
  showModal({
    title: chat ? t("editSideChat") : t("addSideChat"),
    bodyHtml: `
      <label class="field-label" for="org-chat-title">${escapeHtml(t("sideChatTitle"))}</label>
      <input id="org-chat-title" type="text" value="${escapeHtml(chat?.title ?? "")}" placeholder="${escapeHtml(t("sideChatTitlePlaceholder"))}" autocomplete="off">
      <label class="field-label" for="org-chat-url">${escapeHtml(t("sideChatLink"))}</label>
      <input id="org-chat-url" type="text" value="${escapeHtml(chat?.url ?? "")}" placeholder="${escapeHtml(t("sideChatLinkPlaceholder"))}" autocomplete="off" spellcheck="false">
      <label class="field-label" for="org-chat-account">${escapeHtml(t("sideChatAccount"))}</label>
      <select id="org-chat-account">${options}</select>`,
    okLabel: t("save"),
    onOk: async () => {
      const title = $<HTMLInputElement>("org-chat-title").value.trim();
      const url = $<HTMLInputElement>("org-chat-url").value.trim();
      const accountId = $<HTMLSelectElement>("org-chat-account").value;
      if (!title) throw t("sideChatTitleRequired");
      let parsed: URL;
      try {
        parsed = new URL(url);
      } catch {
        throw t("sideChatLinkInvalid");
      }
      if (parsed.protocol !== "https:" || parsed.hostname.toLowerCase() !== "muse.ai") {
        throw t("sideChatLinkInvalid");
      }
      if (!accountId) throw t("sideChatAccountRequired");
      if (chat) {
        await invoke("update_saved_chat", {
          projectId: project.id, chatId: chat.id, title, url, accountId,
        });
        toast(t("sideChatUpdated", { title }));
      } else {
        await invoke("add_saved_chat", {
          projectId: project.id, title, url, accountId,
        });
        toast(t("sideChatSaved", { title }));
      }
    },
  });
}

function chatMenu(project: Project, chat: SavedChat, index: number) {
  const snap = snapshot;
  if (!snap) return;
  const items: MenuItem[] = [
    { label: t("editSideChat"), run: () => sideChatModal(project, chat) },
    {
      label: t("moveEarlier"),
      disabled: index <= 0,
      run: () => void organizeAction(null, null, () =>
        invoke("move_saved_chat", {
          fromProjectId: project.id, chatId: chat.id,
          toProjectId: project.id, toIndex: index - 1,
        })),
    },
    {
      label: t("moveLater"),
      disabled: index >= project.chats.length - 1,
      run: () => void organizeAction(null, null, () =>
        invoke("move_saved_chat", {
          fromProjectId: project.id, chatId: chat.id,
          toProjectId: project.id, toIndex: index + 1,
        })),
    },
  ];
  if (projectsOf(snap).length > 1) {
    items.push({
      label: t("moveSideChatToProject"),
      run: () => {
        const before = snapshot ? captureOrganize(snapshot) : null;
        actionMenu(
          t("moveSideChatTitle", { title: chat.title }),
          projectsOf(snap)
            .filter((p) => p.id !== project.id)
            .map((target) => ({
              label: target.name,
              run: () => void organizeAction(
                before,
                t("sideChatMoved", { title: chat.title, project: target.name }),
                () => invoke("move_saved_chat", {
                  fromProjectId: project.id, chatId: chat.id,
                  toProjectId: target.id, toIndex: target.chats.length,
                }),
              ),
            })),
        );
      },
    });
  }
  items.push({
    label: t("deleteSideChat"),
    danger: true,
    run: () => {
      const before = snapshot ? captureOrganize(snapshot) : null;
      showModal({
        title: t("deleteSideChatTitle", { title: chat.title }),
        bodyHtml: `<p>${escapeHtml(t("deleteSideChatBody"))}</p>`,
        okLabel: t("delete"),
        onOk: async () => {
          const ok = await organizeAction(
            before,
            t("sideChatDeleted", { title: chat.title }),
            () => invoke("delete_saved_chat", {
              projectId: project.id, chatId: chat.id,
            }),
          );
          if (!ok) throw t("somethingWrong");
        },
      });
    },
  });
  actionMenu(chat.title, items);
}

async function openSavedChat(project: Project, chat: SavedChat) {
  const snap = snapshot;
  if (!snap) return;
  const account = snap.accounts.find((a) => a.id === chat.accountId);
  if (!account) {
    // Honest dead end with the two real choices: fix or delete.
    showModal({
      title: t("sideChatMissingTitle"),
      bodyHtml: `<p>${escapeHtml(t("sideChatMissingBody", { title: chat.title }))}</p>`,
      okLabel: t("editSideChat"),
      extraLabel: t("deleteSideChat"),
      onOk: () => sideChatModal(project, chat),
      onExtra: () => {
        const before = snapshot ? captureOrganize(snapshot) : null;
        void organizeAction(
          before,
          t("sideChatDeleted", { title: chat.title }),
          () => invoke("delete_saved_chat", {
            projectId: project.id, chatId: chat.id,
          }),
        );
      },
    });
    return;
  }
  closeDrawer();
  const ok = await organizeAction(null, null, () =>
    invoke("open_saved_chat", { projectId: project.id, chatId: chat.id }));
  // The chat loads beside the Projects sidebar (wide), so
  // stay put; only the narrow drawer closes to reveal it.
  if (ok && isNarrowWindow()) closeDrawer();
}

function moveAccountMenu(account: Account) {
  const snap = snapshot;
  if (!snap) return;
  const before = captureOrganize(snap);
  const items: MenuItem[] = [
    {
      label: `${t("noFolder")}${!account.folderId ? ` ✓ ${t("currentMark")}` : ""}`,
      disabled: !account.folderId,
      run: () => void organizeAction(
        before,
        t("accountMovedNoFolder", { name: account.name }),
        () => invoke("move_account_to_folder", {
          accountId: account.id, folderId: null,
        }),
      ),
    },
    ...foldersOf(snap).map((folder) => ({
      label: `${folder.name}${account.folderId === folder.id ? ` ✓ ${t("currentMark")}` : ""}`,
      disabled: account.folderId === folder.id,
      run: () => void organizeAction(
        before,
        t("accountMovedToFolder", { name: account.name, folder: folder.name }),
        () => invoke("move_account_to_folder", {
          accountId: account.id, folderId: folder.id,
        }),
      ),
    })),
  ];
  actionMenu(t("moveAccountToFolderTitle", { name: account.name }), items);
}

async function dropAccountOnFolder(accountId: string, folderId: string | null) {
  const snap = snapshot;
  if (!snap) return;
  const account = snap.accounts.find((a) => a.id === accountId);
  if (!account || (account.folderId ?? null) === folderId) return;
  const before = captureOrganize(snap);
  const folder = folderId ? foldersOf(snap).find((f) => f.id === folderId) : null;
  await organizeAction(
    before,
    folder
      ? t("accountMovedToFolder", { name: account.name, folder: folder.name })
      : t("accountMovedNoFolder", { name: account.name }),
    () => invoke("move_account_to_folder", { accountId, folderId }),
  );
}

/** Pointer drag source/target wiring shared by org rows.
 *  HTML5 drag-and-drop proved unreliable in the Linux webview
 *  (drag ghost shows, drop never fires), so dragging is plain
 *  pointer tracking: press, move past a threshold, release over
 *  a highlighted target. Mouse/pen only — touch keeps native
 *  list scrolling, and the menu paths remain the accessible
 *  equivalent of every drag. */
interface DropTarget {
  accepts: (payload: NonNullable<typeof dragPayload>) => boolean;
  onDrop: (payload: NonNullable<typeof dragPayload>) => void;
}
const dropTargets = new Map<HTMLElement, DropTarget>();
let suppressNextClick = false;

function wireDragSource(li: HTMLElement, payload: NonNullable<typeof dragPayload>) {
  li.addEventListener("pointerdown", (event) => {
    if (event.pointerType === "touch" || event.button !== 0) return;
    if ((event.target as HTMLElement).closest("button")) return;
    const startX = event.clientX;
    const startY = event.clientY;
    let dragging = false;
    let hovered: HTMLElement | null = null;
    const onMove = (move: PointerEvent) => {
      if (!dragging) {
        if (Math.hypot(move.clientX - startX, move.clientY - startY) < 7) return;
        dragging = true;
        dragPayload = payload;
        li.classList.add("dragging");
      }
      const under = document
        .elementFromPoint(move.clientX, move.clientY)
        ?.closest<HTMLElement>("[data-org-drop]");
      const target = under && under !== li ? dropTargets.get(under) : undefined;
      const next = target && dragPayload && target.accepts(dragPayload)
        ? under
        : null;
      if (hovered && hovered !== next) hovered.classList.remove("drop-target");
      hovered = next ?? null;
      hovered?.classList.add("drop-target");
    };
    const onUp = () => {
      document.removeEventListener("pointermove", onMove);
      document.removeEventListener("pointerup", onUp);
      document.removeEventListener("pointercancel", onUp);
      li.classList.remove("dragging");
      if (!dragging) return;
      suppressNextClick = true;
      window.setTimeout(() => { suppressNextClick = false; }, 250);
      const targetEl = hovered;
      hovered?.classList.remove("drop-target");
      const dropped = dragPayload;
      dragPayload = null;
      if (targetEl && dropped) {
        dropTargets.get(targetEl)?.onDrop(dropped);
      }
      if (snapshot) {
      renderAccountHub(snapshot);
      renderProjectsPage(snapshot);
    }
    };
    document.addEventListener("pointermove", onMove);
    document.addEventListener("pointerup", onUp);
    document.addEventListener("pointercancel", onUp);
  });
  // A drag release must not also click the row underneath.
  li.addEventListener("click", (event) => {
    if (suppressNextClick) {
      event.stopPropagation();
      event.preventDefault();
    }
  }, true);
}

function wireDropTarget(
  li: HTMLElement,
  accepts: DropTarget["accepts"],
  onDrop: DropTarget["onDrop"],
) {
  li.dataset.orgDrop = "1";
  // Rows are rebuilt on render; prune dead targets so the map
  // cannot grow without bound.
  if (dropTargets.size > 400) {
    for (const el of [...dropTargets.keys()]) {
      if (!el.isConnected) dropTargets.delete(el);
    }
  }
  dropTargets.set(li, { accepts, onDrop });
}

function orgRowKeys(li: HTMLLIElement, index: number, activate: () => void) {
  li.tabIndex = 0;
  li.addEventListener("keydown", (event) => {
    if (event.target !== li) return;
    if (event.key === "Enter" || event.key === " ") {
      event.preventDefault();
      activate();
    } else if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      event.preventDefault();
      focusOrgRow(index + (event.key === "ArrowDown" ? 1 : -1));
    }
  });
}

function buildFolderRow(
  row: Extract<OrgRow, { kind: "folder" }>,
  index: number,
): HTMLLIElement {
  const snap = snapshot as Snapshot;
  const { folder, count, agg } = row;
  const folderIndex = foldersOf(snap).findIndex((f) => f.id === folder.id);
  const li = document.createElement("li");
  li.className = "org-head";
  li.dataset.index = String(index);
  const statusText = agg ? agentStatusLabel(agg) : t("folderAccounts", { n: count });
  li.setAttribute("aria-label", t("folderStatus", {
    name: folder.name, count: t("folderAccounts", { n: count }), status: statusText,
  }));
  li.innerHTML = `
    <button class="org-chevron" type="button" aria-expanded="${!folder.collapsed}"
      aria-label="${escapeHtml(folder.collapsed ? t("expandFolder", { name: folder.name }) : t("collapseFolder", { name: folder.name }))}"
      title="${escapeHtml(folder.collapsed ? t("expandFolder", { name: folder.name }) : t("collapseFolder", { name: folder.name }))}">${folder.collapsed ? "›" : "⌄"}</button>
    <span class="org-icon" aria-hidden="true">📁</span>
    <span class="org-name">${escapeHtml(folder.name)}</span>
    ${agg ? `<span class="radar-dot org-radar radar-${agg}" title="${escapeHtml(agentStatusLabel(agg))}" aria-hidden="true"></span>` : ""}
    <span class="org-count" aria-hidden="true">${count}</span>
    <button class="account-menu-btn" type="button" aria-haspopup="dialog"
      aria-label="${escapeHtml(t("folderMenu"))}" title="${escapeHtml(t("folderMenu"))}" ${organizeBusy ? "disabled" : ""}>…</button>`;
  const toggle = () => void organizeAction(null, null, () =>
    invoke("set_folder_collapsed", { folderId: folder.id, collapsed: !folder.collapsed }));
  li.querySelector(".org-chevron")?.addEventListener("click", (e) => {
    e.stopPropagation();
    toggle();
  });
  li.querySelector(".account-menu-btn")?.addEventListener("click", (e) => {
    e.stopPropagation();
    folderMenu(folder, folderIndex, foldersOf(snap).length);
  });
  li.addEventListener("click", (event) => {
    if ((event.target as HTMLElement).closest("button")) return;
    toggle();
  });
  orgRowKeys(li, index, toggle);
  wireDragSource(li, { type: "folder", id: folder.id });
  wireDropTarget(
    li,
    (p) => p.type === "account" || (p.type === "folder" && p.id !== folder.id),
    (p) => {
      if (p.type === "account") void dropAccountOnFolder(p.id, folder.id);
      else void organizeAction(null, null, () =>
        invoke("move_folder", { folderId: p.id, toIndex: folderIndex }));
    },
  );
  return li;
}

function buildOrgRow(row: OrgRow, index: number): HTMLLIElement {
  const li = document.createElement("li");
  li.dataset.index = String(index);
  switch (row.kind) {
    case "folder":
      return buildFolderRow(row, index);
    case "account":
      return buildAccountRow(row.account, index, row.inFolder);
    case "ungrouped": {
      li.className = "org-head";
      li.innerHTML = `<span class="org-icon" aria-hidden="true">👥</span>
        <span class="org-name">${escapeHtml(t("noFolder"))}</span>`;
      li.setAttribute("aria-label", t("noFolder"));
      wireDropTarget(li, (p) => p.type === "account",
        (p) => void dropAccountOnFolder(p.id, null));
      return li;
    }
    case "empty": {
      li.className = "org-empty";
      li.textContent = row.text;
      if (row.dropFolderId !== undefined) {
        wireDropTarget(li, (p) => p.type === "account",
          (p) => void dropAccountOnFolder(p.id, row.dropFolderId ?? null));
      }
      return li;
    }
  }
}


// ------------------------------------------------- projects page
// Projects have their own rail icon and a wider sidebar
// (340px, chat stays visible); account folders stay in
// Accounts. Narrow windows get it as a drawer.
// The page skeleton is built here once; renderProjectsPage
// rebuilds only the card list when what it shows changed, so
// the search box never loses focus mid-typing.

interface NewChatTracking {
  projectId: string;
  accountId: string;
  title: string;
  projectName: string;
  accountName: string;
  /** Unix seconds when tracking times out. */
  expiresAt: number;
}

interface NewChatEvent {
  status: "captured" | "already-saved" | "timeout" | "error";
  projectId: string;
  chatId: string | null;
  title: string;
  projectName: string;
  accountName: string;
  /** Machine code for status=error; wording lives in i18n. */
  message: string | null;
}

let projectQuery = "";
let lastProjectsSig = "";

function initProjectsUi() {
  if (document.getElementById("panel-projects")) return;
  // Rail icon right under Accounts: projects are the other
  // everyday place, before route/privacy/settings.
  const railButton = document.createElement("button");
  railButton.id = "rail-projects";
  railButton.className = "rail-btn";
  railButton.type = "button";
  railButton.dataset.panel = "projects";
  railButton.innerHTML =
    '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3.5" y="4" width="7" height="16" rx="1.6"/><rect x="13.5" y="4" width="7" height="10" rx="1.6"/><path d="M13.5 17.5h7"/></svg>';
  $("rail-accounts").after(railButton);
  // Projects no longer live in the Accounts column: its
  // "+ Project" shortcut goes away with them (folders stay).
  document.getElementById("add-project")?.remove();

  const main = $("main");
  const viewHost = $("view-host");
  // Tracking banner sits above the account page (the native
  // webview shrinks to the remaining view-host rect), so the
  // wait state + Cancel stay visible while the user writes the
  // first message. It also shows above the Projects page.
  const banner = document.createElement("div");
  banner.id = "tracking-banner";
  banner.className = "tracking-banner hidden";
  banner.setAttribute("role", "status");
  banner.innerHTML = `
    <span class="tracking-dot" aria-hidden="true"></span>
    <span id="tracking-text" class="tracking-text"></span>
    <button id="tracking-cancel" class="btn btn-secondary" type="button"></button>`;
  main.insertBefore(banner, viewHost);
  $("tracking-cancel").addEventListener("click", () => void cancelTracking());

  const page = document.createElement("section");
  page.id = "panel-projects";
  page.className = "projects-page hidden";
  page.innerHTML = `
    <header class="projects-head">
      <button id="projects-back" class="btn btn-secondary" type="button"></button>
      <div class="projects-head-main">
        <h2 id="projects-title"></h2>
        <p id="projects-subtitle" class="note projects-subtitle"></p>
      </div>
      <button id="projects-new" class="btn btn-primary" type="button"></button>
    </header>
    <div class="projects-toolbar">
      <input id="projects-search" class="projects-search" type="search"
        autocomplete="off" spellcheck="false">
    </div>
    <div id="projects-list" class="projects-list"></div>`;
  $("sidebar").appendChild(page);
  $("projects-back").addEventListener("click", () => showPanel("accounts"));
  $("projects-new").addEventListener("click", createProjectModal);
  $<HTMLInputElement>("projects-search").addEventListener("input", (event) => {
    projectQuery = (event.target as HTMLInputElement).value;
    if (snapshot) renderProjectsPage(snapshot);
  });
  // The countdown ticks without a backend snapshot each second.
  window.setInterval(() => {
    const el = document.getElementById("tracking-time");
    if (el && snapshot?.newChatTracking) {
      el.textContent = trackingRemainingText(snapshot.newChatTracking);
    }
  }, 1000);
}

function trackingRemainingText(tracking: NewChatTracking): string {
  const left = Math.max(0, tracking.expiresAt - Math.floor(Date.now() / 1000));
  const minutes = Math.floor(left / 60);
  const seconds = String(left % 60).padStart(2, "0");
  return `${minutes}:${seconds}`;
}

function renderTrackingBanner(snap: Snapshot) {
  const banner = document.getElementById("tracking-banner");
  if (!banner) return;
  const tracking = snap.newChatTracking ?? null;
  banner.classList.toggle("hidden", !tracking);
  if (!tracking) return;
  // Keep the countdown span stable across renders; only the
  // surrounding sentence is rebuilt (language/names can change).
  $("tracking-text").innerHTML = escapeHtml(
    t("trackingBanner", {
      account: tracking.accountName,
      project: tracking.projectName,
      time: "\u0001",
    }),
  ).replace("\u0001", `<span id="tracking-time">${trackingRemainingText(tracking)}</span>`);
  $("tracking-cancel").textContent = t("trackingCancel");
}

async function cancelTracking() {
  try {
    render(await invoke<Snapshot>("cancel_new_side_chat"));
    toast(t("trackingCancelled"));
  } catch (error) {
    fail(error);
  }
}

/** Pick account (+ optional title), open its new-chat page, and
 *  let the backend file the created chat when its URL appears.
 *  Paste-link stays available on every card as the fallback. */
function newSideChatModal(project: Project) {
  const snap = snapshot;
  if (!snap) return;
  if (snap.newChatTracking) {
    toast(t("newSideChatBusy"));
    return;
  }
  if (snap.accounts.length === 0) {
    showModal({
      title: t("newSideChatTitle", { name: project.name }),
      bodyHtml: `<p>${escapeHtml(t("newSideChatNoAccounts"))}</p>`,
      okLabel: t("accounts"),
      onOk: () => showPanel("accounts"),
    });
    return;
  }
  const defaultAccount =
    snap.accounts.find((a) => a.id === snap.activeAccountId) ??
    snap.accounts.find((a) => !a.sleeping) ??
    snap.accounts[0];
  const options = snap.accounts
    .map(
      (a) =>
        `<option value="${escapeHtml(a.id)}" ${a.id === defaultAccount.id ? "selected" : ""}>${escapeHtml(a.name)}${a.sleeping ? ` (${escapeHtml(t("chipSleeping"))})` : ""}</option>`,
    )
    .join("");
  showModal({
    title: t("newSideChatTitle", { name: project.name }),
    bodyHtml: `
      <p>${escapeHtml(t("newSideChatBody"))}</p>
      <label class="field-label" for="new-chat-account">${escapeHtml(t("newSideChatAccount"))}</label>
      <select id="new-chat-account">${options}</select>
      <label class="field-label" for="new-chat-title">${escapeHtml(t("newSideChatTitleLabel"))}</label>
      <input id="new-chat-title" type="text" value="" placeholder="${escapeHtml(t("sideChatTitlePlaceholder"))}" autocomplete="off">`,
    okLabel: t("newSideChatStart"),
    onOk: async () => {
      const accountId = $<HTMLSelectElement>("new-chat-account").value;
      if (!accountId) throw t("sideChatAccountRequired");
      const account = snap.accounts.find((a) => a.id === accountId);
      const typed = $<HTMLInputElement>("new-chat-title").value.trim();
      const date = new Intl.DateTimeFormat(
        uiLanguage() === "id" ? "id-ID" : "en-GB",
        { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" },
      ).format(new Date());
      const title = typed || t("newSideChatDefaultTitle", { date });
      render(
        await invoke<Snapshot>("start_new_side_chat", {
          projectId: project.id,
          accountId,
          title,
        }),
      );
      // The account page is where the first message gets
      // written; the banner there carries the wait + Cancel.
      showPanel("accounts");
      toast(
        t("trackingStarted", {
          account: account?.name ?? "",
          project: project.name,
        }),
      );
    },
  });
}

/** Backend capture outcome -> honest toast in the UI language.
 *  A captured chat offers Undo (deletes just the shortcut). */
function handleNewChatEvent(event: NewChatEvent) {
  if (event.status === "captured" && event.chatId) {
    const chatId = event.chatId;
    toastUndo(
      t("trackingCaptured", { title: event.title, project: event.projectName }),
      async () => {
        await invoke("delete_saved_chat", {
          projectId: event.projectId,
          chatId,
        });
        toast(t("undone"));
      },
    );
  } else if (event.status === "already-saved") {
    toast(t("trackingAlreadySaved", { project: event.projectName }));
  } else if (event.status === "timeout") {
    toast(t("trackingTimeout"));
  } else {
    const key =
      event.message === "account-gone"
        ? "trackingErrorAccountGone"
        : event.message === "project-gone"
          ? "trackingErrorProjectGone"
          : event.message === "account-sleeping"
            ? "trackingErrorSleeping"
            : event.message === "project-full"
              ? "trackingErrorFull"
              : "trackingErrorGeneric";
    toast(t(key));
  }
}

function buildProjectChatRow(project: Project, chat: SavedChat): HTMLDivElement {
  const snap = snapshot as Snapshot;
  const account = snap.accounts.find((a) => a.id === chat.accountId);
  const chatIndex = project.chats.findIndex((c) => c.id === chat.id);
  const row = document.createElement("div");
  row.className = `proj-chat${account ? "" : " missing-account"}`;
  row.tabIndex = 0;
  row.setAttribute("role", "button");
  const accountLabel = account ? account.name : t("sideChatMissingAccount");
  row.setAttribute(
    "aria-label",
    t("openSideChat", { title: chat.title, account: accountLabel }),
  );
  row.title = `${chat.title} — ${accountLabel}\n${chat.url}`;
  row.innerHTML = `
    <span class="org-icon" aria-hidden="true">💬</span>
    <span class="proj-chat-title">${escapeHtml(chat.title)}</span>
    <span class="proj-chat-account">${escapeHtml(accountLabel)}</span>
    <button class="proj-menu-btn" type="button" aria-haspopup="dialog"
      aria-label="${escapeHtml(t("sideChatMenu"))}" title="${escapeHtml(t("sideChatMenu"))}"
      ${organizeBusy ? "disabled" : ""}>…</button>`;
  row.addEventListener("click", (event) => {
    if ((event.target as HTMLElement).closest("button")) return;
    void openSavedChat(project, chat);
  });
  row.addEventListener("keydown", (event) => {
    if (event.target !== row) return;
    if (event.key === "Enter" || event.key === " ") {
      event.preventDefault();
      void openSavedChat(project, chat);
    }
  });
  row.querySelector(".proj-menu-btn")?.addEventListener("click", (event) => {
    event.stopPropagation();
    chatMenu(project, chat, chatIndex);
  });
  wireDragSource(row, { type: "chat", id: chat.id, projectId: project.id });
  wireDropTarget(
    row,
    (p) => p.type === "chat" && p.id !== chat.id,
    (p) => {
      if (!p.projectId) return;
      const before = snapshot ? captureOrganize(snapshot) : null;
      void organizeAction(
        before,
        p.projectId === project.id
          ? null
          : t("sideChatMoved", {
              title:
                projectsOf(snap)
                  .find((x) => x.id === p.projectId)
                  ?.chats.find((c) => c.id === p.id)?.title ?? "",
              project: project.name,
            }),
        () =>
          invoke("move_saved_chat", {
            fromProjectId: p.projectId,
            chatId: p.id,
            toProjectId: project.id,
            toIndex: chatIndex,
          }),
      );
    },
  );
  return row;
}

function buildProjectCard(
  project: Project,
  index: number,
  total: number,
  visibleChats: SavedChat[],
): HTMLElement {
  const snap = snapshot as Snapshot;
  const card = document.createElement("section");
  card.className = "proj-card";
  card.setAttribute(
    "aria-label",
    `${project.name} — ${t("projectChats", { n: project.chats.length })}`,
  );
  const tracking = snap.newChatTracking ?? null;
  const noAccounts = snap.accounts.length === 0;
  const newDisabled = organizeBusy || noAccounts || tracking !== null;
  const hint = noAccounts
    ? t("newSideChatNoAccounts")
    : tracking
      ? t("newSideChatBusy")
      : "";
  card.innerHTML = `
    <div class="proj-head">
      <button class="org-chevron proj-chevron" type="button" aria-expanded="${!project.collapsed}"
        aria-label="${escapeHtml(project.collapsed ? t("expandProject", { name: project.name }) : t("collapseProject", { name: project.name }))}
        title="${escapeHtml(project.collapsed ? t("expandProject", { name: project.name }) : t("collapseProject", { name: project.name }))}">${project.collapsed ? "›" : "⌄"}</button>
      <span class="org-icon" aria-hidden="true">🗂</span>
      <h3 class="proj-name">${escapeHtml(project.name)}</h3>
      <span class="org-count" aria-hidden="true">${project.chats.length}</span>
      <button class="proj-menu-btn" type="button" aria-haspopup="dialog"
        aria-label="${escapeHtml(t("projectMenu"))}" title="${escapeHtml(t("projectMenu"))}"
        ${organizeBusy ? "disabled" : ""}>…</button>
    </div>
    <div class="proj-actions">
      <button class="btn btn-primary proj-new-chat" type="button" ${newDisabled ? "disabled" : ""}>${escapeHtml(t("newSideChat"))}</button>
      <button class="btn btn-secondary proj-paste" type="button" ${organizeBusy || noAccounts ? "disabled" : ""}>${escapeHtml(t("pasteLink"))}</button>
      ${hint ? `<span class="proj-hint">${escapeHtml(hint)}</span>` : ""}
    </div>
    <div class="proj-chats"></div>`;
  const toggle = () =>
    void organizeAction(null, null, () =>
      invoke("set_project_collapsed", {
        projectId: project.id,
        collapsed: !project.collapsed,
      }),
    );
  const head = card.querySelector<HTMLElement>(".proj-head") as HTMLElement;
  head.addEventListener("click", (event) => {
    if ((event.target as HTMLElement).closest("button")) return;
    toggle();
  });
  card.querySelector(".proj-chevron")?.addEventListener("click", toggle);
  card.querySelector(".proj-head .proj-menu-btn")?.addEventListener("click", () => {
    projectMenu(project, index, total);
  });
  card.querySelector(".proj-new-chat")?.addEventListener("click", () => {
    newSideChatModal(project);
  });
  card.querySelector(".proj-paste")?.addEventListener("click", () => {
    sideChatModal(project, null);
  });
  const chatsBox = card.querySelector<HTMLElement>(".proj-chats") as HTMLElement;
  if (project.collapsed && !projectQuery.trim()) {
    chatsBox.classList.add("hidden");
  } else if (visibleChats.length === 0) {
    const empty = document.createElement("p");
    empty.className = "note proj-empty";
    empty.textContent = t("projectEmpty");
    chatsBox.appendChild(empty);
  } else {
    for (const chat of visibleChats) {
      chatsBox.appendChild(buildProjectChatRow(project, chat));
    }
  }
  wireDragSource(head, { type: "project", id: project.id });
  wireDropTarget(
    card,
    (p) => p.type === "chat" || (p.type === "project" && p.id !== project.id),
    (p) => {
      if (p.type === "chat" && p.projectId) {
        const before = snapshot ? captureOrganize(snapshot) : null;
        void organizeAction(
          before,
          t("sideChatMoved", {
            title:
              projectsOf(snap)
                .find((x) => x.id === p.projectId)
                ?.chats.find((c) => c.id === p.id)?.title ?? "",
            project: project.name,
          }),
          () =>
            invoke("move_saved_chat", {
              fromProjectId: p.projectId,
              chatId: p.id,
              toProjectId: project.id,
              toIndex: project.chats.length,
            }),
        );
      } else {
        void organizeAction(null, null, () =>
          invoke("move_project", { projectId: p.id, toIndex: index }),
        );
      }
    },
  );
  return card;
}

function renderProjectsPage(snap: Snapshot) {
  renderTrackingBanner(snap);
  const page = document.getElementById("panel-projects");
  if (!page) return;
  page.setAttribute("aria-label", t("projectsPageTitle"));
  const railButton = document.getElementById("rail-projects");
  railButton?.setAttribute("aria-label", t("projectsPageTitle"));
  railButton?.setAttribute("title", t("projectsPageTitle"));
  $("projects-back").textContent = t("projectsBack");
  $("projects-title").textContent = t("projectsPageTitle");
  $("projects-subtitle").textContent = t("projectsSubtitle");
  $("projects-new").textContent = t("addProject");
  const search = $<HTMLInputElement>("projects-search");
  search.placeholder = t("projectsSearch");
  search.setAttribute("aria-label", t("projectsSearch"));

  const sig = JSON.stringify([
    uiLanguage(),
    projectQuery,
    organizeBusy,
    snap.newChatTracking?.projectId ?? null,
    projectsOf(snap),
    snap.accounts.map((a) => [a.id, a.name, a.sleeping]),
  ]);
  // Never rebuild mid-drag: replacing the drop target node
  // kills the drag (same rule as the account list).
  if (sig === lastProjectsSig || dragPayload) return;
  lastProjectsSig = sig;

  const list = $("projects-list");
  list.innerHTML = "";
  const projects = projectsOf(snap);
  const q = projectQuery.trim().toLowerCase();
  if (projects.length === 0) {
    const empty = document.createElement("div");
    empty.className = "proj-empty-page";
    empty.innerHTML = `
      <p class="proj-empty-title">${escapeHtml(t("projectsEmpty"))}</p>
      <button class="btn btn-primary" type="button">${escapeHtml(t("newProject"))}</button>`;
    empty.querySelector("button")?.addEventListener("click", createProjectModal);
    list.appendChild(empty);
    return;
  }
  const accountName = (id: string) =>
    snap.accounts.find((a) => a.id === id)?.name ?? "";
  let shown = 0;
  projects.forEach((project, index) => {
    const projectMatches = q.length > 0 && project.name.toLowerCase().includes(q);
    const chats = project.chats.filter(
      (chat) =>
        !q ||
        projectMatches ||
        chat.title.toLowerCase().includes(q) ||
        chat.url.toLowerCase().includes(q) ||
        accountName(chat.accountId).toLowerCase().includes(q),
    );
    if (q && !projectMatches && chats.length === 0) return;
    shown += 1;
    list.appendChild(buildProjectCard(project, index, projects.length, chats));
  });
  if (shown === 0) {
    const empty = document.createElement("div");
    empty.className = "proj-empty-page";
    empty.innerHTML = `
      <p class="proj-empty-title">${escapeHtml(t("projectsNoMatch", { query: projectQuery.trim() }))}</p>
      <button class="btn btn-secondary" type="button">${escapeHtml(t("projectsClearSearch"))}</button>`;
    empty.querySelector("button")?.addEventListener("click", () => {
      projectQuery = "";
      search.value = "";
      search.focus();
      if (snapshot) renderProjectsPage(snapshot);
    });
    list.appendChild(empty);
  }
}

// ------------------------------------------------- decision inbox
// Lists accounts waiting for approval / possibly stuck. Tapping
// one opens that account; approvals are NEVER executed here.

let lastInboxSig = "";
function renderInbox() {
  const snap = snapshot;
  if (!snap) return;
  const pending = pendingCards(snap);
  const covered = new Set(pending.map((card) => card.accountId));
  const decisions = decisionAccounts(snap).filter(
    (d) => !covered.has(d.account.id),
  );
  const sig = JSON.stringify([
    uiLanguage(),
    pending.map((c) => [
      c.accountId, c.fingerprint, c.site, c.category, c.chat,
      c.summary, c.checkout,
    ]),
    decisions.map((d) => [d.account.id, d.account.name, d.info.kind, d.info.since]),
    snap.accounts.map((a) => [a.id, a.name]),
  ]);
  if (sig === lastInboxSig) return;
  lastInboxSig = sig;
  $("inbox-empty").classList.toggle(
    "hidden",
    pending.length + decisions.length > 0,
  );
  const list = $("inbox-list");
  list.innerHTML = "";
  // Auto-approve cards that were not clicked: unknown trust or a
  // money card. Trust buttons save one entry and matching cards
  // proceed from then on; money cards get no trust buttons.
  for (const card of pending) {
    const account = snap.accounts.find((a) => a.id === card.accountId);
    if (!account) continue;
    const item = document.createElement("div");
    item.className = "inbox-card";
    const meta = [
      card.site,
      card.category ? categoryLabel(card.category) : "",
      card.chat,
    ]
      .filter(Boolean)
      .join(" · ");
    item.innerHTML = `
      <div class="inbox-card-head">
        <span class="avatar" style="background:${avatarColor(account)}">${escapeHtml(account.name.trim().charAt(0).toUpperCase() || "A")}</span>
        <span class="account-main">
          <span class="account-name">${escapeHtml(t("pendingCardTitle", { name: account.name }))}</span>
          <span class="account-sub">${escapeHtml(meta)}</span>
        </span>
      </div>
      <p class="inbox-card-summary">${escapeHtml(card.summary)}</p>
      <p class="note inbox-card-note">${escapeHtml(card.checkout ? t("pendingCardCheckout") : t("pendingCardUnknown"))}</p>
      <div class="inbox-card-actions"></div>`;
    const actions = item.querySelector(".inbox-card-actions") as HTMLElement;
    const addAction = (label: string, handler: () => void, primary = false) => {
      const button = document.createElement("button");
      button.type = "button";
      button.className = primary ? "btn btn-primary" : "btn btn-secondary";
      button.textContent = label;
      button.addEventListener("click", handler);
      actions.appendChild(button);
    };
    if (!card.checkout) {
      if (card.site) {
        addAction(t("trustThisSite"), () =>
          void trustAutoApprove(card.accountId, "site", card.site, card.site),
        );
      }
      if (card.category) {
        addAction(t("trustThisCategory"), () =>
          void trustAutoApprove(
            card.accountId,
            "category",
            card.category as string,
            categoryLabel(card.category),
          ),
        );
      }
      if (card.chat) {
        addAction(t("trustThisChat"), () =>
          void trustAutoApprove(card.accountId, "chat", card.chat, card.chat),
        );
      }
    }
    addAction(
      t("openAccount"),
      () => {
        closeInbox();
        jumpToAccount(account.id);
      },
      true,
    );
    list.appendChild(item);
  }
  for (const { account, info } of decisions) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "inbox-item";
    const initial = escapeHtml(account.name.trim().charAt(0).toUpperCase() || "A");
    button.innerHTML = `
      <span class="radar-dot radar-${info.kind}" aria-hidden="true"></span>
      <span class="avatar" style="background:${avatarColor(account)}">${initial}</span>
      <span class="account-main">
        <span class="account-name">${escapeHtml(account.name)}</span>
        <span class="account-sub">${escapeHtml(agentStatusLabel(info.kind))}</span>
      </span>
      <span class="inbox-chevron" aria-hidden="true">›</span>`;
    button.addEventListener("click", () => {
      closeInbox();
      jumpToAccount(account.id);
    });
    list.appendChild(button);
  }
}

function openInbox() {
  inboxOpen = true;
  inboxReturnFocus = document.activeElement as HTMLElement | null;
  lastInboxSig = "";
  renderInbox();
  $("decision-inbox").classList.remove("hidden");
  syncNativeViewsHidden();
  syncOverlayInert();
  $("inbox-close").focus();
}

function closeInbox() {
  if (!inboxOpen) return;
  inboxOpen = false;
  $("decision-inbox").classList.add("hidden");
  syncNativeViewsHidden();
  syncOverlayInert();
  if (inboxReturnFocus?.isConnected) inboxReturnFocus.focus();
  inboxReturnFocus = null;
}

// ------------------------------------------------- account sheet
// Full-screen detail/menu for one account (not a partial drawer):
// every action stays reachable at narrow widths and large text.

let lastSheetSig = "";
function showAccountSheet(account: Account, anchor: HTMLElement) {
  sheetAccountId = account.id;
  sheetReturnFocus = anchor;
  lastSheetSig = "";
  renderAccountSheet();
  $("account-sheet").classList.remove("hidden");
  syncNativeViewsHidden();
  syncOverlayInert();
  $("sheet-close").focus();
}

function closeAccountSheet() {
  if (sheetAccountId === null) return;
  sheetAccountId = null;
  $("account-sheet").classList.add("hidden");
  syncNativeViewsHidden();
  syncOverlayInert();
  if (sheetReturnFocus?.isConnected) sheetReturnFocus.focus();
  sheetReturnFocus = null;
}

function trustGroupHtml(
  kind: string,
  label: string,
  values: string[],
): string {
  const rows = values.length
    ? values
        .map((value) => {
          const shown = kind === "category" ? categoryLabel(value) : value;
          return `<div class="sheet-row trust-row">
            <span class="sheet-row-value trust-value">${escapeHtml(shown)}</span>
            <button type="button" class="trust-remove" data-untrust-kind="${escapeHtml(kind)}" data-untrust-value="${escapeHtml(value)}" aria-label="${escapeHtml(t("trustRemove", { value: shown }))}" title="${escapeHtml(t("trustRemove", { value: shown }))}">×</button>
          </div>`;
        })
        .join("")
    : `<div class="sheet-row"><span class="sheet-row-value">${escapeHtml(t("trustEmpty"))}</span></div>`;
  return `<div class="sheet-row trust-head"><span class="sheet-row-label">${escapeHtml(label)}</span></div>${rows}`;
}

function approveLogHtml(entries: AutoApproveLogEntry[]): string {
  if (!entries.length) {
    return `<p class="note sheet-approve-note">${escapeHtml(t("autoApproveLogEmpty"))}</p>`;
  }
  // Newest first, latest 20 in the sheet; the stored log is capped.
  return [...entries]
    .reverse()
    .slice(0, 20)
    .map((entry) => {
      const time = new Date(entry.ts * 1000).toLocaleString(undefined, {
        day: "numeric",
        month: "short",
        hour: "2-digit",
        minute: "2-digit",
      });
      const matched =
        entry.matchedBy === "site"
          ? t("matchedSite", { value: entry.site })
          : entry.matchedBy === "category"
            ? t("matchedCategory", { value: categoryLabel(entry.category) })
            : t("matchedChat");
      const line = t("autoApproveLogLine", {
        time,
        matched,
        summary: entry.summary,
      });
      return `<p class="sheet-log-line">${escapeHtml(line)}</p>`;
    })
    .join("");
}

function renderAccountSheet() {
  const snap = snapshot;
  if (!snap || sheetAccountId === null) return;
  const account = snap.accounts.find((a) => a.id === sheetAccountId);
  if (!account) {
    closeAccountSheet();
    return;
  }
  const info = agentStatusFor(snap, account);
  const pinned = isPinned(account);
  const approve = autoApproveOf(account);
  const approveLog = (snap.autoApproveLog ?? []).filter(
    (entry) => entry.accountId === account.id,
  );
  const sig = JSON.stringify([
    uiLanguage(), account.id, account.name, account.sleeping,
    account.folderId ?? "", foldersOf(snap).map((f) => [f.id, f.name]),
    account.sessionStatus, account.lastActiveAt, account.email,
    pinned, info?.kind ?? "",
    approve.enabled, approve.warned, approve.smart,
    approve.trustedSites, approve.trustedCategories, approve.trustedChats,
    approveLog.length,
    approveLog.length ? approveLog[approveLog.length - 1].ts : 0,
  ]);
  if (sig === lastSheetSig) return;
  lastSheetSig = sig;
  $("sheet-title").textContent = account.name;
  const initial = escapeHtml(account.name.trim().charAt(0).toUpperCase() || "A");
  const lastActive = account.lastActiveAt
    ? new Date(account.lastActiveAt * 1000).toLocaleString(undefined, {
        day: "numeric",
        month: "short",
        hour: "2-digit",
        minute: "2-digit",
      })
    : t("neverActive");
  const detailRow = (label: string, value: string) =>
    `<div class="sheet-row"><span class="sheet-row-label">${escapeHtml(label)}</span><span class="sheet-row-value">${escapeHtml(value)}</span></div>`;
  const actionRow = (action: string, label: string, cls = "") =>
    `<button type="button" class="sheet-action ${cls}" data-sheet="${action}">${escapeHtml(label)}</button>`;
  $("sheet-body").innerHTML = `
    <div class="sheet-hero">
      <span class="avatar avatar-large" style="background:${avatarColor(account)}">${initial}</span>
      <div class="sheet-hero-main">
        <strong>${escapeHtml(account.name)}</strong>
        <span class="account-sub">${escapeHtml(info ? agentStatusLabel(info.kind) : sessionLabel(account))}</span>
      </div>
      ${info ? `<span class="radar-dot radar-${info.kind}" title="${escapeHtml(agentStatusLabel(info.kind))}" aria-hidden="true"></span>` : ""}
    </div>
    <div class="sheet-group">
      ${detailRow(t("statusLabel"), sessionLabel(account))}
      ${info ? detailRow(t("agentStatusLabel"), agentStatusLabel(info.kind)) : ""}
      ${detailRow(t("lastActiveLabel"), lastActive)}
      ${detailRow(t("accountEmail"), account.email ?? "—")}
      ${detailRow(t("pinnedLabel"), pinned ? t("filterPinned") : "—")}
      ${detailRow(t("folderLabel"), folderNameOf(snap, account) ?? t("noFolder"))}
    </div>
    <div class="sheet-group">
      ${actionRow("open", t("openAccount"), "sheet-action-primary")}
      ${actionRow("pin", pinned ? t("unpinAccount") : t("pinAccount"))}
      ${actionRow("sleep", account.sleeping ? t("wakeAccount") : t("sleepAccount"))}
      ${actionRow("move-folder", t("moveToFolder"))}
    </div>
    <div class="sheet-group">
      ${detailRow(t("autoApprove"), approve.enabled ? t("autoApproveOn") : t("autoApproveOff"))}
      <p class="note sheet-approve-note">${escapeHtml(t("autoApproveNote"))}</p>
      ${actionRow("auto-approve", approve.enabled ? t("autoApproveTurnOff") : t("autoApproveTurnOn"), approve.enabled ? "" : "sheet-action-primary")}
      ${approve.enabled ? `<p class="note sheet-approve-note">${escapeHtml(t("autoApproveSmartNote"))}</p>${actionRow("auto-approve-smart", approve.smart ? t("autoApproveSmartOff") : t("autoApproveSmartOn"))}` : ""}
      ${trustGroupHtml("site", t("trustedSites"), approve.trustedSites)}
      ${trustGroupHtml("category", t("trustedCategories"), approve.trustedCategories)}
      ${trustGroupHtml("chat", t("trustedChats"), approve.trustedChats)}
    </div>
    <div class="sheet-group">
      ${detailRow(t("autoApproveLog"), String(approveLog.length))}
      ${approveLogHtml(approveLog)}
      ${approveLog.length ? actionRow("auto-approve-log-clear", t("autoApproveLogClear")) : ""}
    </div>
    <div class="sheet-group">
      ${actionRow("email", t("accountEmail"))}
      ${actionRow("cookie", t("cookieButton"))}
      ${actionRow("rename", t("rename"))}
      ${actionRow("clear", t("clearProfileData"))}
      ${actionRow("delete", t("delete"), "sheet-action-danger")}
    </div>`;
  const fresh = () =>
    snapshot?.accounts.find((a) => a.id === sheetAccountId) ?? account;
  const on = (action: string, handler: () => void) => {
    $("sheet-body")
      .querySelector(`[data-sheet="${action}"]`)
      ?.addEventListener("click", handler);
  };
  on("open", () => {
    const target = fresh();
    closeAccountSheet();
    void switchToAccount(target);
  });
  on("pin", () => void setPinned(fresh(), !isPinned(fresh())));
  on("move-folder", () => {
    const target = fresh();
    closeAccountSheet();
    moveAccountMenu(target);
  });
  on("sleep", () => void toggleAccountSleeping(fresh()));
  on("auto-approve", () => {
    const target = fresh();
    void setAutoApprove(target, !autoApproveOf(target).enabled);
  });
  on("auto-approve-smart", () => {
    const target = fresh();
    const cfg = autoApproveOf(target);
    if (!cfg.smart) {
      closeAccountSheet();
      showModal({
        title: t("autoApproveSmartTitle", { name: target.name }),
        bodyHtml: t("autoApproveSmartBody").split("\n\n")
          .map((para) => `<p>${escapeHtml(para)}</p>`).join(""),
        okLabel: t("autoApproveSmartConfirm"),
        cancelLabel: t("cancel"),
        onOk: async () => {
          await invoke("set_auto_approve", {
            accountId: target.id, enabled: true,
            acknowledgeWarning: false, smart: true,
          });
          toast(t("autoApproveSmartEnabled", { name: target.name }));
        },
      });
      return;
    }
    void invoke("set_auto_approve", {
      accountId: target.id, enabled: true,
      acknowledgeWarning: false, smart: false,
    }).then(() => toast(t("autoApproveSmartDisabled", { name: target.name })));
  });
  on("auto-approve-log-clear", () => {
    closeAccountSheet();
    showModal({
      title: t("autoApproveLogClearTitle"),
      bodyHtml: `<p>${escapeHtml(t("autoApproveLogClearBody"))}</p>`,
      okLabel: t("autoApproveLogClear"),
      onOk: async () => {
        await invoke("clear_auto_approve_log", { accountId: account.id });
        toast(t("autoApproveLogCleared"));
      },
    });
  });
  $("sheet-body")
    .querySelectorAll<HTMLButtonElement>("[data-untrust-kind]")
    .forEach((button) => {
      button.addEventListener("click", () => {
        const kind = button.dataset.untrustKind ?? "";
        const value = button.dataset.untrustValue ?? "";
        button.disabled = true;
        void (async () => {
          try {
            await invoke("untrust_auto_approve", {
              accountId: account.id, kind, value,
            });
            toastUndo(t("trustRemoved", { value }), async () => {
              await invoke("trust_auto_approve", {
                accountId: account.id, kind, value,
              });
              toast(t("undone"));
            });
          } catch (error) {
            button.disabled = false;
            fail(error);
          }
        })();
      });
    });
  on("email", () => {
    const target = fresh();
    closeAccountSheet();
    showEmailModal(target);
  });
  on("cookie", () => {
    const target = fresh();
    closeAccountSheet();
    showCookieModal(target);
  });
  on("rename", () => {
    const target = fresh();
    closeAccountSheet();
    showModal({
      title: t("renameAccount"),
      input: { value: target.name, placeholder: t("accountName") },
      okLabel: t("save"),
      onOk: async (value) => {
        if (!value.trim()) throw t("nameRequired");
        await invoke("rename_account", {
          accountId: target.id,
          name: value.trim(),
        });
      },
    });
  });
  on("clear", () => {
    const target = fresh();
    closeAccountSheet();
    showModal({
      title: t("clearDataTitle"),
      bodyHtml: `<p>${t("clearDataBody", { name: escapeHtml(target.name) })}</p>`,
      okLabel: t("clearProfileData"),
      onOk: async () => {
        await invoke("clear_account_data", { accountId: target.id });
        toast(t("clearDataDone"));
      },
    });
  });
  on("delete", () => {
    const target = fresh();
    closeAccountSheet();
    showModal({
      title: t("deleteAccountTitle"),
      bodyHtml: `<p>${t("deleteAccountBody", { name: escapeHtml(target.name) })}</p>`,
      okLabel: t("delete"),
      onOk: async () => {
        await invoke("delete_account", { accountId: target.id });
      },
    });
  });
}

function wireAccountHub() {
  $<HTMLInputElement>("account-search").addEventListener("input", (event) => {
    accountQuery = (event.target as HTMLInputElement).value;
    $("account-viewport").scrollTop = 0;
    if (snapshot) renderAccountHub(snapshot);
  });
  document
    .querySelectorAll<HTMLButtonElement>(".filter-seg")
    .forEach((button) => {
      button.addEventListener("click", () => {
        accountFilter = button.dataset.filter as AccountFilter;
        $("account-viewport").scrollTop = 0;
        if (snapshot) renderAccountHub(snapshot);
      });
    });
  $<HTMLSelectElement>("account-sort").addEventListener("change", (event) => {
    accountSort = (event.target as HTMLSelectElement).value as AccountSort;
    $("account-viewport").scrollTop = 0;
    if (snapshot) renderAccountHub(snapshot);
  });
  $("add-folder").addEventListener("click", createFolderModal);
  $("bulk-sleep").addEventListener("click", () => void bulkSetSleeping(true));
  $("bulk-wake").addEventListener("click", () => void bulkSetSleeping(false));
  $("sleep-idle").addEventListener("click", () => void sleepIdleAccounts());

  // Virtual window follows the viewport scroll (rAF-throttled).
  let scrollQueued = false;
  $("account-viewport").addEventListener(
    "scroll",
    () => {
      if (scrollQueued) return;
      scrollQueued = true;
      requestAnimationFrame(() => {
        scrollQueued = false;
        renderAccountWindow();
      });
    },
    { passive: true },
  );
  new ResizeObserver(() => renderAccountWindow()).observe(
    $("account-viewport"),
  );
  window.addEventListener("resize", () => renderAccountWindow());

  $("decision-bell").addEventListener("click", openInbox);
  $("inbox-close").addEventListener("click", closeInbox);
  $("sheet-close").addEventListener("click", closeAccountSheet);
  document.addEventListener("keydown", (event) => {
    if (event.key !== "Escape" || modalOpen) return;
    if (sheetAccountId !== null) closeAccountSheet();
    else if (inboxOpen) closeInbox();
  });
}

function showCookieModal(account: Account) {
  showModal({
    title: t("cookieTitle", { name: account.name }),
    wide: true,
    bodyHtml: `
      <p class="modal-error">${t("cookieWarning")}</p>
      <p>${account.hasStoredCookie ? t("cookieStored") : t("cookieNone")}</p>
      <label class="field-label" for="cookie-paste">${t("cookiePasteLabel")}</label>
      <textarea id="cookie-paste" rows="4" spellcheck="false" autocomplete="off"
        placeholder="session=…; …"></textarea>
      ${account.hasStoredCookie ? `<div class="row-gap">
        <button id="cookie-apply-stored" class="btn btn-secondary" type="button">${t("cookieApplyStored")}</button>
        <button id="cookie-remove" class="btn btn-danger" type="button">${t("cookieRemove")}</button>
      </div>` : ""}`,
    okLabel: t("cookieImportApply"),
    onOk: async () => {
      const paste = $<HTMLTextAreaElement>("cookie-paste").value;
      if (!paste.trim()) throw t("cookiePasteRequired");
      await invoke("import_cookie", { accountId: account.id, paste });
      toast(t("cookieApplied"));
    },
  });
  document.getElementById("cookie-apply-stored")?.addEventListener("click", async () => {
    try {
      await invoke("apply_stored_cookie", { accountId: account.id });
      toast(t("cookieApplied"));
      $("modal-cancel").click();
    } catch (error) {
      fail(error);
    }
  });
  document.getElementById("cookie-remove")?.addEventListener("click", async () => {
    try {
      await invoke("remove_stored_cookie", { accountId: account.id });
      toast(t("cookieRemoved"));
      $("modal-cancel").click();
    } catch (error) {
      fail(error);
    }
  });
}

function showTidyModal() {
  const snap = snapshot;
  if (!snap) return;
  const emailCounts = new Map<string, number>();
  const nameCounts = new Map<string, number>();
  for (const account of snap.accounts) {
    if (account.email) {
      const key = account.email.toLowerCase();
      emailCounts.set(key, (emailCounts.get(key) ?? 0) + 1);
    }
    const name = account.name.trim().toLowerCase();
    nameCounts.set(name, (nameCounts.get(name) ?? 0) + 1);
  }
  const rows = snap.accounts.map((account) => {
    const duplicate =
      (account.email && (emailCounts.get(account.email.toLowerCase()) ?? 0) > 1) ||
      (nameCounts.get(account.name.trim().toLowerCase()) ?? 0) > 1;
    const stale =
      !account.lastUrl || /\/(login|signin|sign-in|auth)(\/|\?|#|$)/i.test(account.lastUrl);
    return { account, duplicate, stale };
  });
  const flagged = rows.filter((row) => row.duplicate || row.stale);
  const body =
    flagged.length === 0
      ? `<p>${t("tidyAllGood")}</p>`
      : flagged
          .map(
            ({ account, duplicate, stale }) => `
        <div class="tidy-item" data-account="${escapeHtml(account.id)}">
          <strong>${escapeHtml(account.name)}</strong>
          ${account.email ? `<span class="alt-meta">${escapeHtml(account.email)}</span>` : ""}
          ${duplicate ? `<span class="badge badge-no">${t("duplicateBadge")}</span>` : ""}
          ${stale ? `<span class="badge badge-no">${account.lastUrl ? t("mayNeedSignIn") : t("neverOpened")}</span>` : ""}
          <div class="row-gap">
            <button class="btn btn-secondary" data-tidy="clear">${t("clearProfileData")}</button>
            <button class="btn btn-danger" data-tidy="delete">${t("delete")}</button>
          </div>
        </div>`,
          )
          .join("");
  showModal({
    title: t("tidyTitle"),
    wide: true,
    bodyHtml: `<p>${t("tidyNote")}</p>${body}`,
    okLabel: t("tourDone"),
    cancelLabel: null,
  });
  document.querySelectorAll<HTMLElement>(".tidy-item").forEach((item) => {
    const account = snap.accounts.find((a) => a.id === item.dataset.account);
    if (!account) return;
    item.querySelector('[data-tidy="clear"]')?.addEventListener("click", () => {
      showModal({
        title: t("clearDataTitle"),
        bodyHtml: `<p>${t("clearDataBody", { name: escapeHtml(account.name) })}</p>`,
        okLabel: t("clearProfileData"),
        onOk: async () => {
          await invoke("clear_account_data", { accountId: account.id });
          toast(t("clearDataDone"));
        },
      });
    });
    item.querySelector('[data-tidy="delete"]')?.addEventListener("click", () => {
      showModal({
        title: t("deleteAccountTitle"),
        bodyHtml: `<p>${t("deleteAccountBody", { name: escapeHtml(account.name) })}</p>`,
        okLabel: t("delete"),
        onOk: async () => {
          await invoke("delete_account", { accountId: account.id });
        },
      });
    });
  });
}

function wireEvents() {
  document
    .querySelector<HTMLLabelElement>('label[for="vpn-switch"]')
    ?.addEventListener("click", () => $("vpn-switch").click());
  $<HTMLButtonElement>("vpn-switch").addEventListener("click", async () => {
    if (!snapshot) return;
    if (snapshot.route.kind === "vpn" && snapshot.phase !== "failed") {
      await setRoute({ kind: "direct" });
    } else {
      if (snapshot.profiles.length === 0) {
        showImportFlow();
        return;
      }
      const selected = snapshot.profiles.find((p) => p.id === snapshot?.selectedProfileId);
      if (selected?.needsReimport) {
        showImportFlow(selected);
        return;
      }
      await setRoute({ kind: "vpn" });
    }
  });

  $<HTMLSelectElement>("profile-select").addEventListener("change", async (event) => {
    const profileId = (event.target as HTMLSelectElement).value;
    if (!profileId) return;
    try {
      // Backend reconnects through the new profile when the route
      // is VPN; a second set_route here raced that reconnect and
      // restarted the tunnel twice.
      await invoke("select_profile", { profileId });
    } catch (error) {
      fail(error);
    }
  });

  $("version-note").addEventListener("click", showDiagnostics);
  $("import-profile").addEventListener("click", () => showImportFlow());
  $("profile-help").addEventListener("click", () => showImportFlow());
  $("route-retry").addEventListener("click", async () => {
    try {
      await invoke("retry_route");
    } catch (error) {
      fail(error);
    }
  });
  $("route-direct").addEventListener("click", () => setRoute({ kind: "direct" }));
  $("route-reimport").addEventListener("click", () => {
    const selected = snapshot?.profiles.find((p) => p.id === snapshot?.selectedProfileId);
    if (selected) showImportFlow(selected);
  });

  $("manual-type-socks5").addEventListener("click", () => {
    manualType = "socks5";
    updateManualSegments();
  });
  $("manual-type-http").addEventListener("click", () => {
    manualType = "http";
    updateManualSegments();
  });
  $("manual-apply").addEventListener("click", async () => {
    const host = $<HTMLInputElement>("manual-host").value.trim();
    const port = Number($<HTMLInputElement>("manual-port").value);
    const username = $<HTMLInputElement>("manual-user").value.trim();
    const password = $<HTMLInputElement>("manual-pass").value;
    // Mirror the backend host rules here, before the password is
    // saved: an invalid host used to overwrite the saved password
    // and only then fail validation in set_route.
    if (
      !host ||
      host.length > 253 ||
      !/^[A-Za-z0-9._:\[\]-]+$/.test(host) ||
      !Number.isInteger(port) ||
      port < 1 ||
      port > 65535
    ) {
      toast(t("validProxy"));
      return;
    }
    try {
      if (password) {
        await invoke("set_manual_password", { password });
        $<HTMLInputElement>("manual-pass").value = "";
      }
      await setRoute({ kind: "manual", proxyType: manualType, host, port, username });
    } catch (error) {
      fail(error);
    }
  });

  // Optional alternative routes.
  busyClick("alt-add", async () => {
    const link = $<HTMLTextAreaElement>("alt-link").value.trim();
    const name = $<HTMLInputElement>("alt-name").value.trim();
    if (!link) {
      toast(t("fillRequired"));
      return;
    }
    try {
      await invoke("import_alt_link", { name, link });
      $<HTMLTextAreaElement>("alt-link").value = "";
      $<HTMLInputElement>("alt-name").value = "";
      toast(t("linkAdded"));
    } catch (error) {
      fail(error);
    }
  });
  $("ssh-auth-password").addEventListener("click", () => {
    sshAuthMethod = "password";
    updateSshAuthSegments();
  });
  $("ssh-auth-key").addEventListener("click", () => {
    sshAuthMethod = "key";
    updateSshAuthSegments();
  });
  $("ssh-key-pick").addEventListener("click", async () => {
    try {
      const path = await invoke<string | null>("pick_ssh_key_file");
      if (path) {
        sshKeyPath = path;
        $("ssh-key-state").textContent = t("sshKeyChosen");
      }
    } catch (error) {
      fail(error);
    }
  });
  busyClick("ssh-add", async () => {
    const name = $<HTMLInputElement>("ssh-name").value.trim();
    const host = $<HTMLInputElement>("ssh-host").value.trim();
    const portText = $<HTMLInputElement>("ssh-port").value.trim();
    const port = portText === "" ? 22 : Number(portText);
    const username = $<HTMLInputElement>("ssh-user").value.trim();
    if (!host || !username || !Number.isInteger(port) || port < 1 || port > 65535) {
      toast(t("fillRequired"));
      return;
    }
    try {
      await invoke("save_ssh_profile", {
        input: {
          name,
          host,
          port,
          username,
        password:
          sshAuthMethod === "password"
            ? $<HTMLInputElement>("ssh-pass").value
            : null,
        keyPath: sshAuthMethod === "key" ? sshKeyPath : null,
          keyPassphrase:
            sshAuthMethod === "key"
              ? $<HTMLInputElement>("ssh-key-pass").value || null
              : null,
        },
      });
      $<HTMLInputElement>("ssh-pass").value = "";
      $<HTMLInputElement>("ssh-key-pass").value = "";
      // Clear the whole form like the link form does: leaving it
      // filled made a second click create a duplicate profile.
      $<HTMLInputElement>("ssh-name").value = "";
      $<HTMLInputElement>("ssh-host").value = "";
      $<HTMLInputElement>("ssh-port").value = "";
      $<HTMLInputElement>("ssh-user").value = "";
      sshKeyPath = null;
      $("ssh-key-state").textContent = "";
      toast(t("sshAdded"));
    } catch (error) {
      fail(error);
    }
  });
  updateSshAuthSegments();

  $("tidy-accounts").addEventListener("click", showTidyModal);

  $("add-account").addEventListener("click", () => {
    // Smallest unused "Account N": length+1 reissued numbers after a
    // deletion, creating the duplicates Tidy up then flags.
    const taken = new Set(
      (snapshot?.accounts ?? []).map((a) => a.name.trim().toLowerCase()),
    );
    let count = 1;
    while (
      taken.has(t("accountN", { n: count }).toLowerCase()) ||
      taken.has(`account ${count}`)
    ) {
      count += 1;
    }
    showModal({
      title: t("addAccountTitle"),
      bodyHtml: `<p>${t("addAccountBody")}</p>`,
      input: { value: t("accountN", { n: count }), placeholder: t("accountName") },
      okLabel: t("add"),
      onOk: async (value) => {
        if (!value.trim()) throw t("nameRequired");
        await invoke("add_account", { name: value.trim() });
      },
    });
  });

  document.querySelectorAll<HTMLButtonElement>(".theme-seg").forEach((button) => {
    button.addEventListener("click", async () => {
      try {
        await invoke("set_theme", { theme: button.dataset.theme ?? "auto" });
      } catch (error) {
        fail(error);
      }
    });
  });

  for (const [id, action] of [
    ["nav-back", "back"],
    ["nav-forward", "forward"],
    ["nav-reload", "reload"],
    ["nav-home", "home"],
  ] as const) {
    $(id).addEventListener("click", async () => {
      try {
        await invoke("nav_action", { action });
      } catch (error) {
        fail(error);
      }
    });
  }

  busyClick("ip-chip", async () => {
    // While connecting/failed the probe cannot run (fail-closed);
    // saying "checking…" and doing nothing was a dead button.
    if (snapshot && snapshot.phase !== "off" && snapshot.phase !== "connected") {
      toast(t("blockedUntilVerified"));
      return;
    }
    try {
      await invoke("check_ip");
      toast(t("checkingIp"));
    } catch (error) {
      fail(error);
    }
  });

  // Privacy isolation controls.
  const tzCustom = $<HTMLSelectElement>("iso-tz-custom");
  for (const tz of TIMEZONES) {
    const option = document.createElement("option");
    option.value = tz;
    option.textContent = tz.replaceAll("_", " ");
    tzCustom.appendChild(option);
  }
  const langCustom = $<HTMLSelectElement>("iso-lang-custom");
  for (const lang of LANGUAGES) {
    const option = document.createElement("option");
    option.value = lang;
    option.textContent = lang;
    langCustom.appendChild(option);
  }
  // Settings applies are serialized and read the DOM when they run,
  // so rapid changes cannot persist an older value over a newer one.
  let settingsQueue: Promise<void> = Promise.resolve();
  const serializeSettings = (fn: () => Promise<void>) => {
    settingsQueue = settingsQueue.then(fn, fn);
    return settingsQueue;
  };
  const applyIsolation = () => serializeSettings(async () => {
    if (!snapshot) return;
    const settings: IsolationSettings = {
      timezoneMode: $<HTMLSelectElement>("iso-tz-mode").value,
      customTimezone: tzCustom.value,
      languageMode: $<HTMLSelectElement>("iso-lang-mode").value,
      customLanguage: langCustom.value,
      geolocation: $<HTMLSelectElement>("iso-geo").value,
      blockWebrtc: $<HTMLInputElement>("iso-webrtc").checked,
    };
    // Show/hide custom pickers immediately, before the round-trip.
    tzCustom.classList.toggle("hidden", settings.timezoneMode !== "custom");
    langCustom.classList.toggle("hidden", settings.languageMode !== "custom");
    try {
      await invoke("set_isolation", { settings });
      toast(t("isolationUpdated"));
    } catch (error) {
      fail(error);
      // Revert the controls to the saved truth; without this the
      // custom picker stayed hidden under a "Custom" select.
      if (snapshot) render(snapshot, true);
    }
  });
  for (const id of ["iso-tz-mode", "iso-tz-custom", "iso-lang-mode", "iso-lang-custom", "iso-geo", "iso-webrtc"]) {
    $(id).addEventListener("change", applyIsolation);
  }

  // Page zoom: helps the Muse composer fit in narrow windows.
  // Track the in-flight target: rapid clicks used to read the stale
  // snapshot zoom, so a double-click zoomed only one step.
  let zoomTarget: number | null = null;
  const applyZoom = async (zoom: number) => {
    const target = Math.min(1.5, Math.max(0.5, Math.round(zoom * 10) / 10));
    zoomTarget = target;
    $("zoom-reset").textContent = `${Math.round(target * 100)}%`;
    try {
      await invoke("set_zoom", { zoom: target });
    } catch (error) {
      zoomTarget = null;
      if (snapshot) render(snapshot, true);
      fail(error);
    }
  };
  const zoomBy = (delta: number) =>
    applyZoom((zoomTarget ?? snapshot?.zoom ?? 1) + delta);
  $("zoom-in").addEventListener("click", () => void zoomBy(0.1));
  $("zoom-out").addEventListener("click", () => void zoomBy(-0.1));
  $("zoom-reset").addEventListener("click", () => void applyZoom(1));

  // Keyboard navigation in the shell. Keys typed into the account
  // page are handled by the account init script (Ctrl+R / F5 /
  // Alt+arrows); the shell never receives those.
  document.addEventListener("keydown", async (event) => {
    const mod = event.ctrlKey || event.metaKey;
    const target = event.target as HTMLElement;
    const typing = ["INPUT", "TEXTAREA"].includes(target.tagName);
    // No shell shortcuts behind modal/tour/picker/lock: Ctrl+1 used
    // to switch accounts while the app was locked.
    if (overlayBlockingShortcuts()) return;
    // Account switching from the shell (inside the account page the
    // init script signals the same switch; see isolation.rs).
    if (mod && /^[1-9]$/.test(event.key) && snapshot) {
      const account = snapshot.accounts[Number(event.key) - 1];
      if (account) {
        event.preventDefault();
        try { await invoke("switch_account", { accountId: account.id }); } catch (error) { fail(error); }
      }
      return;
    }
    if (event.ctrlKey && event.key === "Tab" && snapshot && snapshot.accounts.length > 1) {
      event.preventDefault();
      const accounts = snapshot.accounts;
      const current = Math.max(0, accounts.findIndex((a) => a.id === snapshot?.activeAccountId));
      const index = event.shiftKey
        ? (current + accounts.length - 1) % accounts.length
        : (current + 1) % accounts.length;
      try { await invoke("switch_account", { accountId: accounts[index].id }); } catch (error) { fail(error); }
      return;
    }
    if ((mod && (event.key === "r" || event.key === "R")) || event.key === "F5") {
      event.preventDefault();
      try { await invoke("nav_action", { action: "reload" }); } catch (error) { fail(error); }
    } else if (event.altKey && !typing && event.key === "ArrowLeft") {
      event.preventDefault();
      try { await invoke("nav_action", { action: "back" }); } catch (error) { fail(error); }
    } else if (event.altKey && !typing && event.key === "ArrowRight") {
      event.preventDefault();
      try { await invoke("nav_action", { action: "forward" }); } catch (error) { fail(error); }
    } else if (mod && (event.key === "+" || event.key === "=")) {
      event.preventDefault();
      void zoomBy(0.1);
    } else if (mod && event.key === "-") {
      event.preventDefault();
      void zoomBy(-0.1);
    } else if (mod && event.key === "0") {
      event.preventDefault();
      void applyZoom(1);
    }
  });

  window
    .matchMedia("(prefers-color-scheme: dark)")
    .addEventListener("change", () => {
      if (snapshot) applyTheme(snapshot.theme);
    });


  // App settings, backup, lock, leak test, updates.
  const applyAppSettings = () => serializeSettings(async () => {
    try {
      await invoke("set_app_settings", {
        checkUpdates: $<HTMLInputElement>("set-check-updates").checked,
        closeToTray: $<HTMLInputElement>("set-close-tray").checked,
        hotkey: $<HTMLSelectElement>("set-hotkey").value,
        autoLockMinutes: Number($<HTMLSelectElement>("set-auto-lock").value),
      });
    } catch (error) {
      fail(error);
      if (snapshot) render(snapshot, true);
    }
  });
  for (const id of ["set-check-updates", "set-close-tray", "set-hotkey", "set-auto-lock"]) {
    $(id).addEventListener("change", applyAppSettings);
  }

  busyClick("download-dir-pick", async () => {
    try {
      const path = await invoke<string | null>("pick_download_dir");
      if (path) await invoke("set_download_dir", { path });
    } catch (error) {
      fail(error);
    }
  });
  busyClick("download-dir-default", async () => {
    try {
      await invoke("set_download_dir", { path: null });
    } catch (error) {
      fail(error);
    }
  });
  const applyNotificationSettings = () => serializeSettings(async () => {
    try {
      await invoke("set_notification_settings", {
        enabled: $<HTMLInputElement>("set-notifications").checked,
        sound: $<HTMLInputElement>("set-notification-sound").checked,
      });
    } catch (error) {
      fail(error);
      if (snapshot) render(snapshot, true);
    }
  });
  $("set-notifications").addEventListener("change", applyNotificationSettings);
  $("set-notification-sound").addEventListener("change", applyNotificationSettings);

  busyClick("clean-up", async () => {
    try {
      const report = await invoke<{
        beforeMb: number | null;
        afterMb: number | null;
        sleptAccounts: number;
      }>("clean_up");
      const note = $("cleanup-note");
      note.textContent =
        report.beforeMb !== null && report.afterMb !== null
          ? t("cleanUpDone", {
              slept: String(report.sleptAccounts),
              before: String(report.beforeMb),
              after: String(report.afterMb),
            })
          : t("cleanUpDoneNoMeasure", {
              slept: String(report.sleptAccounts),
            });
      note.classList.remove("hidden");
      // The status strip's RAM figure is this measurement (the
      // snapshot has no live RAM field); persist it so it survives
      // restarts, labelled ± because it ages.
      if (report.afterMb !== null && report.afterMb > 0) {
        lastRamMb = report.afterMb;
        storageSet("muse-deck.lastRamMb", String(report.afterMb));
        if (snapshot) renderStatusStrip(snapshot);
      }
    } catch (error) {
      fail(error);
    }
  });

  busyClick("leak-test", async () => {
    try {
      await invoke("open_leak_test");
    } catch (error) {
      fail(error);
    }
  });

  const showUpdate = (info: { latestVersion: string; releaseUrl: string } | null, manual: boolean) => {
    const note = $("update-note");
    const card = $("update-card");
    if (info) {
      note.classList.add("hidden");
      $("update-card-body").textContent = t("updateCardBody", {
        version: info.latestVersion,
      });
      card.classList.remove("hidden");
      $<HTMLButtonElement>("update-install").disabled = false;
      if (!manual) {
        void invoke("send_notification", {
          title: t("updateCardTitle"),
          body: t("updateCardBody", { version: info.latestVersion }),
        }).catch(() => {});
      }
      $<HTMLButtonElement>("update-install").onclick = async () => {
        const button = $<HTMLButtonElement>("update-install");
        button.disabled = true;
        toast(t("updateInstalling"));
        try {
          await invoke("install_update");
        } catch (error) {
          button.disabled = false;
          fail(error);
        }
      };
      $<HTMLButtonElement>("update-download").onclick = async () => {
        try {
          await invoke("open_external", { url: info.releaseUrl });
        } catch (error) {
          fail(error);
        }
      };
      $<HTMLButtonElement>("update-later").onclick = () => {
        card.classList.add("hidden");
      };
      $<HTMLButtonElement>("update-skip").onclick = async () => {
        try {
          await invoke("skip_update_version", { version: info.latestVersion });
          card.classList.add("hidden");
          toast(t("updateSkipped", { version: info.latestVersion }));
        } catch (error) {
          fail(error);
        }
      };
    } else if (manual) {
      card.classList.add("hidden");
      note.textContent = t("latestVersion");
      note.classList.remove("hidden");
    }
  };
  busyClick("check-update", async () => {
    try {
      const info = await invoke<{ latestVersion: string; releaseUrl: string } | null>(
        "check_update",
        { manual: true },
      );
      showUpdate(info, true);
    } catch (error) {
      fail(error);
    }
  });
  // Startup update check (silent unless a newer release exists).
  void invoke<{ latestVersion: string; releaseUrl: string } | null>("check_update", {
    manual: false,
  })
    .then((info) => showUpdate(info, false))
    .catch(() => {});

  const passwordModal = (
    title: string,
    bodyHtml: string,
    okLabel: string,
    onPassword: (password: string) => Promise<void | boolean>,
  ) => {
    showModal({
      title,
      bodyHtml,
      input: { value: "", placeholder: t("password"), password: true },
      okLabel,
      onOk: async (value) => onPassword(value),
    });
  };

  // One export format (Tim Drama, HP + PC) and one import entry
  // that accepts both that and the older desktop backup. Two
  // look-alike menus used to reject each other's files.
  $("backup-export").addEventListener("click", () => dramaBackupDialog(false));
  $("backup-import").addEventListener("click", () => void unifiedBackupImport());
  $("lock-set").addEventListener("click", () => {
    const enabled = snapshot?.lockEnabled ?? false;
    const askNew = (currentPassword: string | null) => {
      passwordModal(
        enabled ? t("changeLockTitle") : t("setAppLock"),
        `<p>${t("setLockBody")}</p>`,
        t("saveLockPassword"),
        async (password) => {
          if (!password) throw t("passwordRequired");
          if (password.length < 10 || /^\d+$/.test(password)) {
            const sure = window.confirm(t("weakSecretConfirm"));
            if (!sure) return false;
          }
          await invoke("set_lock_password", {
            newPassword: password,
            currentPassword,
          });
          toast(t("lockSaved"));
        },
      );
    };
    if (!enabled) {
      askNew(null);
      return;
    }
    passwordModal(
      t("appLockTitle"),
      `<p>${t("appLockBody")}</p>`,
      t("continueLabel"),
      async (current) => {
        const turnOff = window.confirm(t("turnOffLockConfirm"));
        if (turnOff) {
          await invoke("set_lock_password", {
            newPassword: null,
            currentPassword: current,
          });
          toast(t("lockTurnedOff"));
        } else {
          askNew(current);
        }
      },
    );
  });
  $("lock-now").addEventListener("click", async () => {
    try {
      await invoke("lock_now");
    } catch (error) {
      fail(error);
    }
  });

  let unlocking = false;
  const tryUnlock = async () => {
    if (unlocking) return;
    unlocking = true;
    $<HTMLButtonElement>("lock-unlock").disabled = true;
    const password = $<HTMLInputElement>("lock-password").value;
    try {
      await invoke("unlock_app", { password });
      $<HTMLInputElement>("lock-password").value = "";
      $("lock-error").classList.add("hidden");
    } catch (error) {
      const el = $("lock-error");
      el.textContent = typeof error === "string" ? error : t("wrongPassword");
      el.classList.remove("hidden");
      $<HTMLInputElement>("lock-password").select();
    } finally {
      unlocking = false;
      $<HTMLButtonElement>("lock-unlock").disabled = false;
    }
  };
  $("lock-unlock").addEventListener("click", tryUnlock);
  $<HTMLInputElement>("lock-password").addEventListener("keydown", (event) => {
    if (event.key === "Enter") void tryUnlock();
  });
  $("lock-reset").addEventListener("click", () => {
    const sure = window.confirm(t("resetConfirm1"));
    if (!sure) return;
    const really = window.confirm(t("resetConfirm2"));
    if (!really) return;
    void invoke("reset_app_data").catch(fail);
  });

  // Idle activity for auto-lock (throttled).
  let lastActivitySent = 0;
  const noteActivity = () => {
    const now = Date.now();
    if (now - lastActivitySent < 20000) return;
    lastActivitySent = now;
    void invoke("note_activity").catch(() => {});
  };
  document.addEventListener("mousemove", noteActivity);
  document.addEventListener("keydown", noteActivity);
  document.addEventListener("click", noteActivity);

  // Keep the native account webview glued to the placeholder pane.
  const host = $("view-host");
  let boundsQueued = false;
  const sendBounds = () => {
    if (boundsQueued) return;
    boundsQueued = true;
    requestAnimationFrame(async () => {
      boundsQueued = false;
      const rect = host.getBoundingClientRect();
      try {
        await invoke("set_view_bounds", {
          x: rect.x,
          y: rect.y,
          width: rect.width,
          height: rect.height,
        });
      } catch {
        // Bounds are best-effort; the next resize retries.
      }
    });
  };
  new ResizeObserver(sendBounds).observe(host);
  window.addEventListener("resize", sendBounds);
  window.addEventListener("focus", sendBounds);
  document.addEventListener("visibilitychange", sendBounds);
  // Rust asks for a re-measure after window resize/DPI/maximize,
  // transitions ResizeObserver can miss.
  void listen("refit-bounds", sendBounds);
  sendBounds();
}

function renderMediaPermissions(snap: Snapshot) {
  const sig = JSON.stringify([
    uiLanguage(),
    snap.mediaPermissions,
    snap.accounts.map((a) => [a.id, a.name]),
  ]);
  if (sig === lastMediaSig) return;
  lastMediaSig = sig;
  const box = $("media-permissions");
  if (snap.mediaPermissions.length === 0) {
    box.innerHTML = `<p class="note">${t("noMediaDecisions")}</p>`;
    return;
  }
  box.innerHTML = snap.mediaPermissions
    .map((perm) => {
      const account = snap.accounts.find((a) => a.id === perm.accountId);
      const label = `${perm.kind === "microphone" ? t("microphone") : t("camera")} · ${escapeHtml(perm.host)} · ${escapeHtml(account?.name ?? t("accounts"))} — ${perm.decision === "allow" ? t("alwaysAllowed") : t("blocked")}`;
      return `<div class="row-gap" style="align-items:center;justify-content:space-between">
        <span class="note" style="margin:0">${label}</span>
        <button class="btn btn-secondary" data-revoke="${escapeHtml(perm.accountId)}|${escapeHtml(perm.host)}|${escapeHtml(perm.kind)}">${t("revoke")}</button>
      </div>`;
    })
    .join("");
  box.querySelectorAll<HTMLButtonElement>("[data-revoke]").forEach((button) => {
    button.onclick = async () => {
      const [accountId, host, kind] = (button.dataset.revoke ?? "").split("|");
      button.disabled = true;
      const previous = snapshot?.mediaPermissions.find(
        (perm) => perm.accountId === accountId && perm.host === host && perm.kind === kind,
      );
      try {
        render(await invoke<Snapshot>("revoke_media_permission", { accountId, host, kind }));
        if (previous) {
          toastUndo(t("permissionRevoked"), async () => {
            render(await invoke<Snapshot>("set_media_permission", {
              accountId, host, kind,
              decision: previous.decision === "allow" ? "always" : "block",
            }));
            toast(t("undone"));
          });
        } else {
          toast(t("permissionRevoked"));
        }
      } catch {
        button.disabled = false;
        toast(t("revokeFailed"));
      }
    };
  });
}

interface MediaPermissionRequest {
  accountId: string;
  accountName: string;
  host: string;
  kind: string;
}

/**
 * The native permission handler is synchronous, so the first mic/camera
 * attempt is denied while this prompt asks. After allowing, the user
 * taps the mic again and the stored/once grant answers.
 */
function flushPendingMedia() {
  if (pendingMediaRequests.length === 0 || overlayBlockingShortcuts()) return;
  const request = pendingMediaRequests.shift();
  if (request) promptMediaPermission(request);
}

function promptMediaPermission(request: MediaPermissionRequest) {
  if (overlayBlockingShortcuts()) {
    // Queue it: dropping the prompt left the page waiting with no
    // explanation, and showing it now would put the modal (z 50)
    // under the tour/picker/lock overlays. Flushed when they close.
    // A queue, not one slot: mic + camera (or two accounts) asking
    // during one modal used to overwrite each other, and the 30 s
    // backend throttle then swallowed the retry too.
    const duplicate = pendingMediaRequests.some(
      (queued) =>
        queued.accountId === request.accountId &&
        queued.host === request.host &&
        queued.kind === request.kind,
    );
    if (!duplicate) pendingMediaRequests.push(request);
    return;
  }
  const device = request.kind === "microphone" ? t("micShort") : t("cameraShort");
  const deviceName = request.kind === "microphone" ? t("microphone") : t("camera");
  const decide = async (decision: string) => {
    render(
      await invoke<Snapshot>("set_media_permission", {
        accountId: request.accountId,
        host: request.host,
        kind: request.kind,
        decision,
      }),
    );
    toast(
      decision === "block"
        ? t("mediaBlockedToast", { device: deviceName })
        : t("mediaAllowedToast", { device }),
    );
  };
  showModal({
    title: request.kind === "microphone" ? t("allowMicTitle") : t("allowCameraTitle"),
    bodyHtml: `<p>${t("mediaRequestBody", { host: escapeHtml(request.host), account: escapeHtml(request.accountName), device })}</p>
      <p class="note">${t("mediaRequestNote")}</p>`,
    okLabel: t("alwaysAllow"),
    extraLabel: t("allowOnce"),
    cancelLabel: t("block"),
    onOk: () => decide("always"),
    onExtra: () => decide("once"),
    // Cancel means Block here, not "ask later".
    onCancel: () => decide("block"),
  });
}


// ------------------------------------------------- language + tour

interface TourStep {
  target: string | null;
  titleKey: string;
  bodyKey: string;
  openDetails?: string;
  /** Panel the column must show for this step's target. */
  panel?: PanelId;
}

const TOUR_STEPS: TourStep[] = [
  { target: null, titleKey: "tourWelcomeTitle", bodyKey: "tourWelcomeBody" },
  { target: "#rail", titleKey: "drawerStepTitle", bodyKey: "drawerStepBody", panel: "accounts" },
  { target: ".accounts", titleKey: "tourAccountsTitle", bodyKey: "tourAccountsBody", panel: "accounts" },
  { target: "#import-profile", titleKey: "tourImportTitle", bodyKey: "tourImportBody", panel: "route" },
  { target: "#vpn-switch", titleKey: "tourVpnTitle", bodyKey: "tourVpnBody", panel: "route" },
  {
    target: "#alt-box",
    titleKey: "tourAltTitle",
    bodyKey: "tourAltBody",
    openDetails: "alt-box",
    panel: "route",
  },
  {
    target: "#privacy-box",
    titleKey: "tourPrivacyTitle",
    bodyKey: "tourPrivacyBody",
    openDetails: "privacy-box",
    panel: "privacy",
  },
  {
    target: "#app-box",
    titleKey: "tourAppTitle",
    bodyKey: "tourAppBody",
    openDetails: "app-box",
    panel: "settings",
  },
  { target: null, titleKey: "tourFinishTitle", bodyKey: "tourFinishBody" },
];

// Existing users updating see this once (see whatsnew.ts); new
// users get the regular tour instead. v0.4.0 adds the
// ultra-compact account column, agent radar and decision inbox
// on top of the
// stability/privacy audit, so the steps point at all of it.
const WHATS_NEW_STEPS: TourStep[] = [
  { target: null, titleKey: "whatsNewTitle", bodyKey: "whatsNewBody" },
  { target: "#rail", titleKey: "drawerStepTitle", bodyKey: "drawerStepBody", panel: "accounts" },
  { target: ".accounts", titleKey: "whatsNewHubTitle", bodyKey: "whatsNewHubBody", panel: "accounts" },
  { target: "#decision-bell", titleKey: "whatsNewInboxTitle", bodyKey: "whatsNewInboxBody", panel: "accounts" },
  { target: "#decision-bell", titleKey: "whatsNewSmartTitle", bodyKey: "whatsNewSmartBody", panel: "accounts" },
  {
    target: "#privacy-box",
    titleKey: "whatsNewPrivacyTitle",
    bodyKey: "whatsNewPrivacyBody",
    openDetails: "privacy-box",
    panel: "privacy",
  },
  {
    target: "#app-box",
    titleKey: "whatsNewStabilityTitle",
    bodyKey: "whatsNewStabilityBody",
    openDetails: "app-box",
    panel: "settings",
  },
  { target: "#rail-room", titleKey: "whatsNewRoomTitle", bodyKey: "whatsNewRoomBody", panel: "accounts" },
  { target: null, titleKey: "whatsNewFinishTitle", bodyKey: "whatsNewFinishBody" },
];

let tourMode: "regular" | "whatsnew" = "regular";
function activeTourSteps(): TourStep[] {
  return tourMode === "whatsnew" ? WHATS_NEW_STEPS : TOUR_STEPS;
}

let tourIndex = -1;
// Details sections the tour opened, with their pre-tour state, so
// finishing the tour does not leave the sidebar fully expanded.
let tourOpenedDetails: Array<[string, boolean]> = [];
let tourPrevSidebar: { pref: boolean; drawer: boolean } | null = null;
let tourPrevPanel: PanelId | null = null;

function renderTourStep() {
  const steps = activeTourSteps();
  const step = steps[tourIndex];
  const spotlight = $("tour-spotlight");
  const card = $("tour-card");
  $("tour-title").textContent = t(step.titleKey);
  $("tour-body").textContent = t(step.bodyKey);
  $("tour-progress").textContent = t("tourStepOf", {
    n: tourIndex + 1,
    total: steps.length,
  });
  $("tour-bar-fill").style.width = `${((tourIndex + 1) / steps.length) * 100}%`;
  $("tour-skip").textContent = t(tourMode === "whatsnew" ? "whatsNewSkip" : "tourSkip");
  $("tour-back").textContent = t("tourBack");
  $("tour-back").classList.toggle("hidden", tourIndex === 0);
  $("tour-next").textContent =
    tourIndex === steps.length - 1 ? t("tourDone") : t("tourNext");

  if (step.panel) setPanel(step.panel);
  if (step.openDetails) {
    const details = $<HTMLDetailsElement>(step.openDetails);
    if (!tourOpenedDetails.some(([id]) => id === step.openDetails)) {
      tourOpenedDetails.push([step.openDetails, details.open]);
    }
    details.open = true;
  }
  const target = step.target
    ? document.querySelector<HTMLElement>(step.target)
    : null;
  if (target) {
    // Instant scroll: smooth scrolling a long sidebar took longer
    // than the positioning timer, so the spotlight landed on the
    // wrong place.
    target.scrollIntoView({ block: "center", behavior: "auto" });
  }
  // Spotlight hugs the sidebar target (all tour targets live in the
  // shell sidebar, never under the native account webview, which is
  // hidden during the tour anyway).
  window.setTimeout(() => {
    if (tourIndex < 0) return;
    if (target) {
      const rect = target.getBoundingClientRect();
      const pad = 6;
      spotlight.style.display = "block";
      spotlight.style.left = `${rect.left - pad}px`;
      spotlight.style.top = `${rect.top - pad}px`;
      spotlight.style.width = `${rect.width + pad * 2}px`;
      spotlight.style.height = `${rect.height + pad * 2}px`;
      const cardWidth = Math.min(380, window.innerWidth - 32);
      if (rect.right + 24 + cardWidth <= window.innerWidth - 16) {
        card.style.left = `${rect.right + 24}px`;
        card.style.top = `${Math.max(16, Math.min(rect.top, window.innerHeight - card.offsetHeight - 16))}px`;
      } else {
        // Narrow window: card centered at the bottom, never pushed
        // off the right edge or over the spotlight target.
        card.style.left = `${Math.max(16, (window.innerWidth - cardWidth) / 2)}px`;
        card.style.top = `${Math.max(16, window.innerHeight - card.offsetHeight - 16)}px`;
      }
    } else {
      spotlight.style.display = "none";
      card.style.left = `${Math.max(16, (window.innerWidth - card.offsetWidth) / 2)}px`;
      card.style.top = `${Math.max(16, (window.innerHeight - card.offsetHeight) / 2)}px`;
    }
  }, 50);
}

async function endTour() {
  tourIndex = -1;
  $("tour").classList.add("hidden");
  document.removeEventListener("keydown", tourKeys);
  window.removeEventListener("resize", tourResize);
  for (const [id, wasOpen] of tourOpenedDetails) {
    $<HTMLDetailsElement>(id).open = wasOpen;
  }
  tourOpenedDetails = [];
  if (tourPrevSidebar) {
    sidebarOpenPref = tourPrevSidebar.pref;
    drawerOpen = tourPrevSidebar.drawer;
    tourPrevSidebar = null;
  }
  if (tourPrevPanel) {
    setPanel(tourPrevPanel);
    tourPrevPanel = null;
  }
  syncDrawer();
  syncOverlayInert();
  await setNativeViewsHiddenForModal(false);
  flushPendingMedia();
  try {
    if (tourMode === "whatsnew") {
      // Skip and Done both land here: mark seen so it never shows
      // again for this version. localStorage is a belt-and-braces
      // copy in case the store write ever fails.
      try {
        localStorage.setItem("muse-deck.whatsNewSeen", WHATS_NEW_VERSION);
      } catch { /* storage unavailable; the Rust store is primary */ }
      render(
        await invoke<Snapshot>("mark_whats_new_seen", { version: WHATS_NEW_VERSION }),
      );
    } else {
      render(await invoke<Snapshot>("complete_onboarding", { tourDone: true }));
      // The regular tour already covered the new features, so a
      // new user must not get the What's-new tour on next launch.
      try {
        localStorage.setItem("muse-deck.whatsNewSeen", WHATS_NEW_VERSION);
      } catch { /* see above */ }
      render(
        await invoke<Snapshot>("mark_whats_new_seen", { version: WHATS_NEW_VERSION }),
      );
    }
  } catch {
    // Tour state is best-effort; never trap the user in the tour.
  }
  tourMode = "regular";
}

function tourKeys(event: KeyboardEvent) {
  if (tourIndex < 0) return;
  if (event.key === "Escape") void endTour();
  if (event.key === "ArrowRight") $("tour-next").click();
  if (event.key === "ArrowLeft") $("tour-back").click();
}

function tourResize() {
  // Re-anchor spotlight/card after a window resize mid-tour.
  if (tourIndex >= 0) renderTourStep();
}

function startTour(mode: "regular" | "whatsnew" = "regular") {
  if (modalOpen || tourIndex >= 0) return;
  if (!$("language-picker").classList.contains("hidden")) return;
  if (!$("lock-screen").classList.contains("hidden")) return;
  // Tour targets live in the sidebar: open it first (drawer in
  // narrow windows, un-collapse in wide without persisting, so the
  // remembered preference survives the tour).
  tourPrevSidebar = { pref: sidebarOpenPref, drawer: drawerOpen };
  tourPrevPanel = activePanel;
  if (isNarrowWindow()) drawerOpen = true;
  else sidebarOpenPref = true;
  syncDrawer();
  tourMode = mode;
  tourIndex = 0;
  tourOpenedDetails = [];
  $("tour").classList.remove("hidden");
  void setNativeViewsHiddenForModal(true);
  syncOverlayInert();
  document.addEventListener("keydown", tourKeys);
  window.addEventListener("resize", tourResize);
  renderTourStep();
  $("tour-next").focus();
}

function wireOnboarding() {
  $("tour-next").addEventListener("click", () => {
    if (tourIndex >= activeTourSteps().length - 1) {
      void endTour();
    } else {
      tourIndex += 1;
      renderTourStep();
    }
  });
  $("tour-back").addEventListener("click", () => {
    if (tourIndex > 0) {
      tourIndex -= 1;
      renderTourStep();
    }
  });
  $("tour-skip").addEventListener("click", () => void endTour());
  $("take-tour").addEventListener("click", () => startTour("regular"));

  const choose = async (language: UiLanguage) => {
    setUiLanguage(language);
    if (snapshot) render(snapshot);
    try {
      render(await invoke<Snapshot>("set_ui_language", { language }));
    } catch (error) {
      // Stay on the picker: starting the tour with an unsaved
      // language meant it silently reverted on next launch.
      fail(error);
      if (snapshot) {
        setUiLanguage(snapshotLanguage(snapshot));
        render(snapshot, true);
      }
      return;
    }
    $("language-picker").classList.add("hidden");
    syncOverlayInert();
    startTour();
  };
  $("pick-en").addEventListener("click", () => void choose("en"));
  $("pick-id").addEventListener("click", () => void choose("id"));

  $<HTMLSelectElement>("set-ui-language").addEventListener("change", async (event) => {
    const language = (event.target as HTMLSelectElement).value as UiLanguage;
    setUiLanguage(language);
    if (snapshot) render(snapshot);
    try {
      render(await invoke<Snapshot>("set_ui_language", { language }));
      // Choosing a language manually also settles onboarding for
      // existing users: no repeated tour offers after this.
      if (snapshot && !snapshot.needsOnboarding && !snapshot.tourDone) {
        render(await invoke<Snapshot>("complete_onboarding", { tourDone: true }));
      }
    } catch (error) {
      fail(error);
      if (snapshot) {
        setUiLanguage(snapshotLanguage(snapshot));
        render(snapshot, true);
      }
    }
  });
}

async function main() {
  // Panel/webview failures in the shell are persisted to
  // startup-error.txt in the data folder (see diag.rs).
  window.addEventListener("error", (event) => {
    void invoke("report_startup_error", {
      stage: "shell panel",
      error: String(event.message ?? "unknown error").slice(0, 500),
    }).catch(() => {});
  });
  initProjectsUi();
  wireEvents();
  wireAccountHub();
  wireDrawer();
  wireRail();
  initRoomchat(() => (snapshot?.accounts ?? []).map((a) => ({ ...a, active: a.id === snapshot?.activeAccountId })), toast);
  setPanel("accounts");
  wireOnboarding();
  await listen<Snapshot>("state-changed", (event) => render(event.payload));
  await listen<string>("toast", (event) => toast(event.payload));
  await listen<NewChatEvent>("new-side-chat", (event) =>
    handleNewChatEvent(event.payload),
  );
  await listen<MediaPermissionRequest>("media-permission-request", (event) =>
    promptMediaPermission(event.payload),
  );
  await listen("notification-sound", () => {
    // Short two-tone chime, generated locally; no audio asset and
    // nothing about chat content.
    try {
      const ctx = new AudioContext();
      [880, 1320].forEach((freq, i) => {
        const osc = ctx.createOscillator();
        const gain = ctx.createGain();
        osc.frequency.value = freq;
        gain.gain.setValueAtTime(0.08, ctx.currentTime + i * 0.12);
        gain.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + i * 0.12 + 0.18);
        osc.connect(gain).connect(ctx.destination);
        osc.start(ctx.currentTime + i * 0.12);
        osc.stop(ctx.currentTime + i * 0.12 + 0.2);
      });
    } catch {
      // Sound is optional decoration; never break the app for it.
    }
  });
  const initial = await invoke<Snapshot>("get_snapshot");
  render(initial);
  // Room tersimpan = perangkat pekerja/pemantau: buka panel room
  // sendiri saat aplikasi menyala (auto-start VPS tidak menunggu
  // klik). Instalasi baru/onboarding tetap urutan lama.
  if (!initial.needsOnboarding && hasSavedRoom()) setPanel("room");
  if (initial.needsOnboarding) {
    // First run ever: language first (big, clear), then the tour in
    // that language. Existing users updating never see this.
    $("language-picker").classList.remove("hidden");
    syncNativeViewsHidden();
    syncOverlayInert();
    (uiLanguage() === "id" ? $("pick-id") : $("pick-en")).focus();
  } else if (
    shouldShowWhatsNew({
      needsOnboarding: initial.needsOnboarding,
      seenVersion:
        initial.whatsNewSeenVersion ??
        (() => {
          try {
            return localStorage.getItem("muse-deck.whatsNewSeen");
          } catch {
            return null;
          }
        })(),
    })
  ) {
    // Existing user updating to a release with new features: the
    // What's-new tour, once. Wait out the lock screen / any modal
    // instead of stacking overlays; Skip marks it seen forever.
    const tryShow = () => {
      if (tourIndex >= 0) return;
      if (!$("lock-screen").classList.contains("hidden") || modalOpen) {
        window.setTimeout(tryShow, 1000);
        return;
      }
      startTour("whatsnew");
    };
    window.setTimeout(tryShow, 800);
  } else if (!initial.uiLanguage && !initial.tourDone) {
    // Existing user, first launch with these features: one polite
    // pointer, no forced picker or tour.
    window.setTimeout(() => toast(t("tourOfferToast")), 1200);
  }
}

main().catch(fail);
