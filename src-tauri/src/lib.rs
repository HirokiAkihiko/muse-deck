mod altroute;
mod autoapprove;
mod autofill;
mod backup;
mod cookie;
mod diag;
mod download;
mod extlink;
mod extras;
mod forwarder;
mod ip;
mod isolation;
mod leak;
mod lock;
mod media;
mod memory;
mod organize;
mod radar;
mod route;
mod sshroute;
mod store;
mod tunnel;
mod update;
mod wgconf;

use forwarder::{Forwarder, Upstream};
use route::{
    Event, HealthAction, HealthTracker, Phase, ProbeOutcome, ReverifyTracker, RouteMachine,
    RoutePref,
};
use serde::Serialize;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use store::{Account, AltProfileMeta, Store, VpnProfileMeta, MANUAL_PASSWORD_KEY};
use tauri::webview::{
    DownloadEvent, NewWindowResponse, PageLoadEvent, PermissionKind, PermissionResponse,
    WebviewBuilder,
};
use tauri::{
    AppHandle, Emitter, LogicalPosition, LogicalSize, Manager, Url, WebviewUrl, WindowBuilder,
};
use tauri_plugin_dialog::DialogExt;

const HOME_URL: &str = "https://muse.ai/";
/// The new-side-chat page. Home is NOT this: muse.ai/ redirects
/// to the account's main chat, so navigating home for "+ New
/// side chat" landed the user in the main chat (field bug).
/// /thread/new opens a fresh side-chat composer; once created
/// (first message) it becomes /thread/<uuid>, which is what
/// the capture poll files. Android twin: NEW_SIDE_CHAT_URL in
/// Organize.kt.
const NEW_SIDE_CHAT_URL: &str = "https://muse.ai/thread/new";
/// Ultra-compact shell chrome the account webview must never
/// cover: 44px icon rail + 200px panel column, 36px top bar,
/// 22px status strip (src/styles.css grid). Keep in sync.
const SIDEBAR_WIDTH: f64 = 244.0;
const TOPBAR_HEIGHT: f64 = 36.0;
const STATUS_STRIP_HEIGHT: f64 = 22.0;
/// Browser arguments for every webview on Windows. They must be identical
/// for the shell, account, and auth webviews: WebView2 rejects a webview
/// whose environment options differ from the browser process serving the
/// shared user data folder (ERROR_INVALID_STATE, 0x8007139F). The first
/// flags repeat wry's defaults (setting additional args replaces them);
/// `--disable-quic` keeps account traffic on TCP through the SOCKS5
/// forwarder instead of UDP/QUIC, which cannot use the route.
/// Base browser arguments for every webview on Windows. They must be
/// identical for the shell, account, and auth webviews: WebView2
/// rejects a webview whose environment options differ from the browser
/// process serving the shared user data folder (ERROR_INVALID_STATE,
/// 0x8007139F). The first flags repeat wry's defaults (setting
/// additional args replaces them); `--disable-quic` keeps account
/// traffic on TCP through the SOCKS5 forwarder instead of UDP/QUIC,
/// which cannot use the route. `--accept-lang` is appended at startup
/// from the effective isolation language, so the Accept-Language
/// header matches the spoofed navigator.language; changing the
/// language setting therefore needs an app restart to update the
/// header (the JS-visible language updates immediately).
#[cfg(target_os = "windows")]
const WINDOWS_BROWSER_ARGS_BASE: &str =
    "--disable-features=msWebOOUI,msPdfOOUI,msSmartScreenProtection --disable-quic --webrtc-ip-handling-policy=disable_non_proxied_udp";

#[cfg(target_os = "windows")]
fn windows_browser_args(language: Option<&str>) -> String {
    match language {
        Some(lang) => {
            let base = lang.split('-').next().unwrap_or(lang);
            if base == lang {
                format!("{WINDOWS_BROWSER_ARGS_BASE} --accept-lang={lang}")
            } else {
                format!("{WINDOWS_BROWSER_ARGS_BASE} --accept-lang={lang},{base}")
            }
        }
        None => WINDOWS_BROWSER_ARGS_BASE.to_string(),
    }
}

/// Home URL for account pages. `MUSE_DECK_HOME_URL` may override it
/// for local smoke tests, but only to a loopback http URL — never to
/// an arbitrary site, so a stray environment variable cannot point
/// signed-in account webviews somewhere else.
fn home_url() -> String {
    if let Ok(raw) = std::env::var("MUSE_DECK_HOME_URL") {
        if let Ok(url) = Url::parse(&raw) {
            let loopback = matches!(url.host_str(), Some("127.0.0.1") | Some("localhost"));
            if url.scheme() == "http" && loopback {
                return raw;
            }
        }
    }
    HOME_URL.to_string()
}

fn test_home_active() -> bool {
    home_url() != HOME_URL
}

/// New-side-chat URL for a given home: the real
/// https://muse.ai/thread/new, or — while the loopback smoke
/// home is active — the same path on that loopback origin, so
/// smoke tests exercise the identical navigate/capture shape
/// without touching a real account. Query/fragment of a smoke
/// home never ride along.
fn new_side_chat_url_for(home: &str) -> String {
    if home == HOME_URL {
        return NEW_SIDE_CHAT_URL.to_string();
    }
    match Url::parse(home) {
        Ok(mut url) => {
            url.set_path("/thread/new");
            url.set_query(None);
            url.set_fragment(None);
            url.to_string()
        }
        // home_url() only ever returns HOME_URL or a validated
        // loopback URL, so this is unreachable in practice;
        // fall back to the real page, never to home/main chat.
        Err(_) => NEW_SIDE_CHAT_URL.to_string(),
    }
}

fn new_side_chat_url() -> String {
    new_side_chat_url_for(&home_url())
}

#[derive(Clone, Copy)]
struct Bounds {
    x: f64,
    y: f64,
    width: f64,
    height: f64,
}

impl Default for Bounds {
    fn default() -> Self {
        Bounds {
            x: SIDEBAR_WIDTH,
            y: TOPBAR_HEIGHT,
            width: 1036.0,
            height: 742.0,
        }
    }
}

/// A trusted auto-approve click awaiting page confirmation.
struct ApprovedClick {
    card: autoapprove::PendingCard,
    matched_by: autoapprove::MatchedBy,
    expires: std::time::Instant,
}

struct AppState {
    store: Mutex<Store>,
    machine: Mutex<RouteMachine>,
    engine: Mutex<Option<tunnel::Engine>>,
    bounds: Mutex<Bounds>,
    public_ip: Mutex<Option<String>>,
    direct_ip: Mutex<Option<String>>,
    message: Mutex<Option<String>>,
    route_lock: Arc<Mutex<()>>,
    generation: AtomicU64,
    forwarder: Arc<Forwarder>,
    /// True while a shell modal is open. Account webviews are native and
    /// layered above the shell, so they must stay hidden then or they
    /// cover the modal and swallow its clicks.
    modal_open: Mutex<bool>,
    /// Consecutive automatic reconnect attempts since the last manual
    /// route action or long stable connection. Capped so a flapping
    /// tunnel ends in an honest Failed state instead of looping.
    reconnect_attempts: Mutex<u32>,
    leak_port: u16,
    locked: Mutex<bool>,
    lock_attempts: Mutex<u32>,
    lockout_until: Mutex<Option<std::time::Instant>>,
    last_activity: Mutex<std::time::Instant>,
    /// "Allow once" microphone/camera grants, keyed by
    /// (account, host, kind) with an expiry. Memory only: a once
    /// grant must never survive an app restart.
    media_once: Mutex<std::collections::HashMap<(String, String, String), std::time::Instant>>,
    /// Last prompt emission per (account, host, kind), so a page
    /// retrying in a loop cannot stack permission dialogs.
    media_prompted: Mutex<std::collections::HashMap<(String, String, String), std::time::Instant>>,
    /// Live per-account agent status from page signals (memory
    /// only; unknown after restart until pages report again).
    agent_radar: Mutex<radar::Tracker>,
    /// Auto-approve cards waiting in the decision inbox (memory
    /// only; still-visible cards re-report after a restart).
    auto_approve_pending: Mutex<Vec<autoapprove::PendingCard>>,
    /// (account, fingerprint) pairs already auto-clicked this
    /// session: one click per card, even if it stays on screen.
    auto_approve_clicked: Mutex<std::collections::HashSet<(String, String)>>,
    /// Clicks Rust approved and is waiting for the page to
    /// confirm; only a confirmed click enters the log. Entries
    /// expire so a stale confirmation cannot log a phantom.
    auto_approve_approved: Mutex<std::collections::HashMap<(String, String), ApprovedClick>>,
    /// Kind of the last route that actually applied, so the
    /// activity log records route *changes* — not the startup
    /// restore or same-kind auto-reconnects.
    last_applied_route_kind: Mutex<Option<&'static str>>,
    /// One in-flight "new side chat" capture (memory only): the
    /// account was opened on the new-chat page and a poll task
    /// watches its webview URL until the created chat's URL
    /// appears, the user cancels, or it times out. Never
    /// persisted — after a restart nothing is being tracked and
    /// the shell must not claim otherwise.
    new_chat_tracking: Mutex<Option<NewChatTracking>>,
    /// Backup file picked + format-validated, waiting for its
    /// password (memory only, cleared on import attempt). The
    /// encrypted text never reaches the frontend.
    pending_backup: Mutex<Option<(backup::BackupKind, String, String)>>,
    /// Identical Windows browser args for every webview, built once
    /// at startup (includes --accept-lang from isolation settings).
    #[cfg(target_os = "windows")]
    browser_args: String,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct ProfileSnapshot {
    #[serde(flatten)]
    meta: VpnProfileMeta,
    /// Stored config missing/undecryptable: UI offers Re-import
    /// instead of a Try again that can never succeed.
    needs_reimport: bool,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct AccountSnapshot {
    #[serde(flatten)]
    account: Account,
    has_stored_cookie: bool,
    /// "active" | "may-need-sign-in" | "never-opened" — derived from
    /// the last page seen. Honest session signal; no quota numbers
    /// exist to show (no stable supported source).
    session_status: String,
    /// Heuristic agent status from page signals: "idle" |
    /// "working" | "done" | "stuck" | "waiting-approval" |
    /// "unknown" (sleeping or not yet reported). Stuck is a
    /// derivation (working, no page change > 10 min), so the
    /// shell labels the radar as an estimate.
    agent_status: radar::AgentStatus,
    // Usage (weekly_used_pct / additional_millions) rides the
    // flattened Account: persisted there, so sleep/restart keep it.
    /// Unix seconds when the current agent status began; null
    /// while unknown.
    status_since: Option<u64>,
}

/// The in-flight new-side-chat capture, as the shell banner
/// needs it. Names are resolved at start time so the banner
/// stays readable even if the project/account is renamed (or
/// deleted — the poll then ends with an honest error event).
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct NewChatTracking {
    /// Poll-task identity; a stale task whose id no longer
    /// matches must never capture into a newer tracking.
    #[serde(skip)]
    id: String,
    project_id: String,
    account_id: String,
    title: String,
    project_name: String,
    account_name: String,
    /// Unix seconds when tracking gives up (timeout event).
    expires_at: u64,
}

/// Outcome of a new-side-chat capture, emitted as
/// "new-side-chat" so the shell can toast it in the UI language.
/// `message` is a machine code ("account-gone", "project-gone",
/// "account-sleeping", "project-full", "save-failed"), never
/// prose — the shell owns the wording.
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct NewChatEvent {
    /// "captured" | "already-saved" | "timeout" | "error"
    status: String,
    project_id: String,
    chat_id: Option<String>,
    title: String,
    project_name: String,
    account_name: String,
    message: Option<String>,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct Snapshot {
    accounts: Vec<AccountSnapshot>,
    active_account_id: Option<String>,
    profiles: Vec<ProfileSnapshot>,
    selected_profile_id: Option<String>,
    route: RoutePref,
    phase: Phase,
    public_ip: Option<String>,
    direct_ip: Option<String>,
    message: Option<String>,
    encryption_available: bool,
    manual_password_needs_reentry: bool,
    warnings: Vec<String>,
    theme: String,
    version: String,
    isolation: isolation::IsolationSettings,
    effective_isolation: isolation::EffectiveIsolation,
    zoom: f64,
    check_updates: bool,
    close_to_tray: bool,
    hotkey: String,
    lock_enabled: bool,
    auto_lock_minutes: u32,
    locked: bool,
    media_permissions: Vec<media::MediaPermission>,
    ui_language: Option<String>,
    tour_done: bool,
    whats_new_seen_version: Option<String>,
    needs_onboarding: bool,
    alt_profiles: Vec<AltProfileMeta>,
    skipped_update_version: Option<String>,
    /// Path of startup-error.txt when a previous startup failure
    /// left one, so the UI can point at the file.
    startup_error_file: Option<String>,
    download_dir: Option<String>,
    notifications_enabled: bool,
    notification_sound: bool,
    sidebar_open: bool,
    /// Recent app events, oldest first, capped at 200. Machine
    /// labels only in detail — never names/e-mails/paths/hosts.
    activity: Vec<store::ActivityEntry>,
    /// Auto-approve cards waiting for a trust decision, oldest
    /// first. Empty unless an account has auto-approve on.
    /// Account folders + projects with saved side chats, in
    /// display order (see organize.rs).
    folders: Vec<organize::AccountFolder>,
    projects: Vec<organize::Project>,
    /// In-flight new-side-chat capture, if any (see
    /// NewChatTracking). The shell shows a cancel banner while
    /// this is set.
    new_chat_tracking: Option<NewChatTracking>,
    pending_auto_approve: Vec<autoapprove::PendingCard>,
    /// Auto-approve click log, oldest first, capped at 200.
    auto_approve_log: Vec<autoapprove::LogEntry>,
}

/// Effective isolation for the current store state (route + selected
/// profile decide what Auto presents).
/// Page-visible isolation values, ignoring the human source label.
/// Reloading account pages when nothing page-visible changed loses
/// composer drafts for no benefit (e.g. renaming a profile whose
/// name does not change Auto detection).
fn effective_values_changed(
    before: &isolation::EffectiveIsolation,
    after: &isolation::EffectiveIsolation,
) -> bool {
    before.timezone != after.timezone
        || before.language != after.language
        || before.geolocation != after.geolocation
        || before.latitude != after.latitude
        || before.longitude != after.longitude
        || before.block_webrtc != after.block_webrtc
}

/// Repair a loaded state file that is valid JSON but internally
/// inconsistent (hand-edited, partially written by an old version,
/// restored from a damaged backup). Backup import already
/// validates; the normal load path did not, so e.g. lock_enabled
/// without a hash stranded the user: Lock now did nothing and
/// changing the password demanded a current password that could
/// never verify. Route preference is deliberately NOT rewritten:
/// a missing alt profile must fail closed, never fall to Direct.
fn sanitize_loaded_state(state: &mut store::State) {
    if state.lock_enabled
        && state
            .lock_hash
            .as_deref()
            .map(str::trim)
            .filter(|hash| !hash.is_empty())
            .is_none()
    {
        state.lock_enabled = false;
        state.lock_hash = None;
        state.auto_lock_minutes = 0;
    }
    if !matches!(state.auto_lock_minutes, 0 | 1 | 5 | 15 | 30 | 60) {
        state.auto_lock_minutes = 0;
    }
    state.zoom = if state.zoom.is_finite() {
        state.zoom.clamp(0.5, 1.5)
    } else {
        1.0
    };
    if !matches!(state.theme.as_str(), "auto" | "light" | "dark") {
        state.theme = "auto".to_string();
    }
    state.sanitize_activity();
    if !matches!(
        state.hotkey.as_str(),
        "ctrl+alt+v" | "ctrl+shift+v" | "alt+v" | "off"
    ) {
        state.hotkey = "ctrl+alt+v".to_string();
    }
    if let Some(lang) = &state.ui_language {
        if !matches!(lang.as_str(), "en" | "id") {
            state.ui_language = None;
        }
    }
    state.isolation = state.isolation.clone().sanitized();
    if !state
        .active_account_id
        .as_ref()
        .is_some_and(|id| state.accounts.iter().any(|a| &a.id == id))
    {
        state.active_account_id = state.accounts.first().map(|a| a.id.clone());
    }
    if !state
        .selected_profile_id
        .as_ref()
        .is_some_and(|id| state.profiles.iter().any(|p| &p.id == id))
    {
        state.selected_profile_id = state.profiles.first().map(|p| p.id.clone());
    }
    let account_ids: Vec<String> = state.accounts.iter().map(|a| a.id.clone()).collect();
    state.media_permissions.retain(|permission| {
        account_ids.contains(&permission.account_id)
            && matches!(permission.decision.as_str(), "allow" | "block")
            && media::valid_kind(&permission.kind)
            && media::sanitize_host(&permission.host).is_some()
    });
    // Auto-approve: trust entries are re-validated on load. The
    // enabled flag is the user's own stored choice and survives;
    // backup import is the path that forces it off (backup.rs).
    for account in &mut state.accounts {
        account.auto_approve = std::mem::take(&mut account.auto_approve).sanitized(false);
    }
    state.auto_approve_log = autoapprove::sanitize_log(std::mem::take(&mut state.auto_approve_log));
    state
        .auto_approve_log
        .retain(|entry| account_ids.contains(&entry.account_id));
    state.sanitize_organize();
}

fn current_effective(store: &Store) -> isolation::EffectiveIsolation {
    let selected = store
        .state
        .selected_profile_id
        .as_ref()
        .and_then(|id| store.state.profiles.iter().find(|p| &p.id == id));
    isolation::effective(&store.state.isolation, &store.state.route, selected)
}

/// Effective isolation for one account: the global values plus that
/// account's microphone/camera decision state for muse.ai.
fn current_effective_for(store: &Store, account_id: &str) -> isolation::EffectiveIsolation {
    let mut eff = current_effective(store);
    eff.microphone = media::script_state(
        &store.state.media_permissions,
        account_id,
        "microphone",
        test_home_active(),
    )
    .to_string();
    eff.camera = media::script_state(
        &store.state.media_permissions,
        account_id,
        "camera",
        test_home_active(),
    )
    .to_string();
    eff
}

fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Append one activity-log entry and persist it. Best effort: the
/// in-memory entry still reaches the next snapshot/save if this
/// write fails. Callers pass machine labels only as detail —
/// never account names, e-mails, file names/paths, hosts, or IPs.
fn record_activity(app: &AppHandle, kind: &str, account_id: Option<&str>, detail: &str) {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    if store
        .state
        .record_activity(kind, account_id, detail, now_secs())
    {
        let _ = store.save_state();
    }
}

/// Apply one agent-status signal from an account page. The account
/// id comes from the webview's own Rust closure — the signal
/// itself carries no id, so a page cannot report for another
/// account. Unknown/deleted/sleeping accounts are ignored.
fn apply_agent_signal(app: &AppHandle, account_id: &str, signal: radar::PageSignal) {
    let state = app.state::<AppState>();
    let known_awake = {
        let store = state.store.lock().unwrap();
        store
            .state
            .accounts
            .iter()
            .any(|a| a.id == account_id && !a.sleeping)
    };
    if !known_awake {
        return;
    }
    if let radar::PageSignal::Usage {
        weekly_used_pct,
        additional_millions,
    } = signal
    {
        // Persist on the account itself: the token line must
        // survive sleep and restart, not live only in radar RAM.
        let mut store = state.store.lock().unwrap();
        let mut changed = false;
        if let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id) {
            // Partial scans merge (Unknown keeps the known half);
            // a complete scan that proved a section gone
            // (Absent) clears it, so an expired bonus does not
            // ghost in the row forever.
            let merged_weekly = weekly_used_pct.merge(account.weekly_used_pct);
            let merged_additional = additional_millions.merge(account.additional_millions);
            if account.weekly_used_pct != merged_weekly
                || account.additional_millions != merged_additional
            {
                account.weekly_used_pct = merged_weekly;
                account.additional_millions = merged_additional;
                changed = true;
            }
        }
        if changed {
            let _ = store.save_state();
            drop(store);
            emit_state(app);
        }
        return;
    }
    let changed = state
        .agent_radar
        .lock()
        .unwrap()
        .apply(account_id, signal, now_secs());
    if changed {
        emit_state(app);
    }
}

/// Gates that must all be open before auto-approve may click or
/// even collect a pending card: the account exists and is awake,
/// the app is unlocked, and route traffic is allowed (not
/// fail-closed blocked). The enabled flag itself is checked by
/// `autoapprove::decide`.
fn auto_approve_gates_open(app: &AppHandle, account_id: &str) -> bool {
    let state = app.state::<AppState>();
    if *state.locked.lock().unwrap() {
        return false;
    }
    if !state.machine.lock().unwrap().traffic_allowed() {
        return false;
    }
    let store = state.store.lock().unwrap();
    store
        .state
        .accounts
        .iter()
        .any(|a| a.id == account_id && !a.sleeping)
}

/// Push the on/off flag into one account page (toggle/trust
/// change, page load). The webview is never recreated; the page
/// script re-scans immediately so a waiting trusted card
/// proceeds without a reload.
fn refresh_auto_approve(app: &AppHandle, account_id: &str) {
    let enabled = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store
            .state
            .accounts
            .iter()
            .find(|a| a.id == account_id)
            .map(|a| a.auto_approve.enabled)
            .unwrap_or(false)
    };
    if let Some(webview) = app.get_webview(&account_label(account_id)) {
        let _ = webview.eval(autoapprove::update_script(enabled, test_home_active()));
    }
}

/// Forget pending/approved auto-approve state for one account
/// (sleep, delete, clear data): a stale card must not click or
/// sit in the inbox after its page is gone.
fn forget_auto_approve(app: &AppHandle, account_id: &str) {
    let state = app.state::<AppState>();
    state
        .auto_approve_pending
        .lock()
        .unwrap()
        .retain(|card| card.account_id != account_id);
    state
        .auto_approve_approved
        .lock()
        .unwrap()
        .retain(|(id, _), _| id != account_id);
}

fn clear_auto_approve_state(app: &AppHandle) {
    let state = app.state::<AppState>();
    state.auto_approve_pending.lock().unwrap().clear();
    state.auto_approve_approved.lock().unwrap().clear();
    state.auto_approve_clicked.lock().unwrap().clear();
}

/// Eval the fingerprint-bound click script into the account
/// page. The caller has already recorded the approved click;
/// the page confirms back over the signal channel and only then
/// does the click enter the log.
fn eval_auto_approve_click(app: &AppHandle, card: &autoapprove::PendingCard) {
    if let Some(webview) = app.get_webview(&account_label(&card.account_id)) {
        let _ = webview.eval(autoapprove::click_script(
            &card.fingerprint,
            &card.summary,
            test_home_active(),
        ));
    }
}

/// Re-evaluate one account's pending cards after a trust change:
/// cards that just became trusted (and are not money cards)
/// click now; the rest stay in the inbox.
fn reevaluate_pending_auto_approve(app: &AppHandle, account_id: &str) {
    if !auto_approve_gates_open(app, account_id) {
        return;
    }
    let config = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        let Some(account) = store.state.accounts.iter().find(|a| a.id == account_id) else {
            return;
        };
        account.auto_approve.clone()
    };
    let state = app.state::<AppState>();
    let mut to_click: Vec<(autoapprove::PendingCard, autoapprove::MatchedBy)> = Vec::new();
    {
        let mut pending = state.auto_approve_pending.lock().unwrap();
        pending.retain(|card| {
            if card.account_id != account_id {
                return true;
            }
            let report = autoapprove::CardReport {
                fingerprint: card.fingerprint.clone(),
                site: card.site.clone(),
                summary: card.summary.clone(),
            };
            match autoapprove::decide(&config, true, &report, &card.chat) {
                autoapprove::Decision::Click(matched_by) => {
                    to_click.push((card.clone(), matched_by));
                    false
                }
                _ => true,
            }
        });
    }
    for (card, matched_by) in to_click {
        let key = (card.account_id.clone(), card.fingerprint.clone());
        if state.auto_approve_clicked.lock().unwrap().contains(&key) {
            continue;
        }
        state.auto_approve_approved.lock().unwrap().insert(
            key,
            ApprovedClick {
                card: card.clone(),
                matched_by,
                expires: std::time::Instant::now() + std::time::Duration::from_secs(30),
            },
        );
        eval_auto_approve_click(app, &card);
    }
}

/// Apply one auto-approve signal from an account page. The
/// account id comes from the webview's own Rust closure and the
/// chat path from the webview's current URL — neither is taken
/// from the page payload, so one account's page cannot report
/// (or trust-match) for another account or another chat.
fn handle_auto_approve_signal(app: &AppHandle, account_id: &str, signal: autoapprove::Signal) {
    let state = app.state::<AppState>();
    match signal {
        autoapprove::Signal::Card(report) => {
            if !auto_approve_gates_open(app, account_id) {
                return;
            }
            let key = (account_id.to_string(), report.fingerprint.clone());
            if state.auto_approve_clicked.lock().unwrap().contains(&key)
                || state
                    .auto_approve_approved
                    .lock()
                    .unwrap()
                    .contains_key(&key)
            {
                return; // one click per card, ever, per session
            }
            let config = {
                let store = state.store.lock().unwrap();
                let Some(account) = store.state.accounts.iter().find(|a| a.id == account_id) else {
                    return;
                };
                account.auto_approve.clone()
            };
            if !config.enabled {
                return;
            }
            // Chat identity from the webview itself: only a
            // muse.ai path (or the loopback smoke home) counts.
            let chat = app
                .get_webview(&account_label(account_id))
                .and_then(|webview| webview.url().ok())
                .filter(|url| radar::signal_host_allowed(url, test_home_active()))
                .map(|url| url.path().to_string())
                .and_then(|path| autoapprove::sanitize_chat(&path))
                .unwrap_or_default();
            let card = autoapprove::PendingCard {
                account_id: account_id.to_string(),
                fingerprint: report.fingerprint.clone(),
                site: report.site.clone(),
                category: report.category().map(str::to_string),
                chat: chat.clone(),
                summary: report.summary.clone(),
                checkout: report.is_checkout(),
                first_seen: now_secs(),
            };
            match autoapprove::decide(&config, true, &report, &chat) {
                autoapprove::Decision::Click(matched_by) => {
                    state.auto_approve_approved.lock().unwrap().insert(
                        key,
                        ApprovedClick {
                            card: card.clone(),
                            matched_by,
                            expires: std::time::Instant::now() + std::time::Duration::from_secs(30),
                        },
                    );
                    // The card is being clicked; it must not also
                    // sit in the inbox.
                    state.auto_approve_pending.lock().unwrap().retain(|p| {
                        !(p.account_id == account_id && p.fingerprint == card.fingerprint)
                    });
                    eval_auto_approve_click(app, &card);
                    emit_state(app);
                }
                autoapprove::Decision::Pending { .. } => {
                    let mut pending = state.auto_approve_pending.lock().unwrap();
                    // Prune stale cards (page moved on without a
                    // gone signal) and cap per account.
                    let cutoff = now_secs().saturating_sub(30 * 60);
                    pending.retain(|p| p.first_seen >= cutoff);
                    if let Some(existing) = pending
                        .iter_mut()
                        .find(|p| p.account_id == account_id && p.fingerprint == card.fingerprint)
                    {
                        existing.site = card.site;
                        existing.category = card.category;
                        existing.chat = card.chat;
                        existing.summary = card.summary;
                        existing.checkout = card.checkout;
                    } else {
                        let mine = pending
                            .iter()
                            .filter(|p| p.account_id == account_id)
                            .count();
                        if mine < autoapprove::PENDING_CAP {
                            pending.push(card);
                        }
                    }
                    drop(pending);
                    emit_state(app);
                }
                autoapprove::Decision::Ignore => {}
            }
        }
        autoapprove::Signal::Clicked(fingerprint) => {
            let key = (account_id.to_string(), fingerprint);
            let approved = state
                .auto_approve_approved
                .lock()
                .unwrap()
                .remove(&key)
                .filter(|approved| approved.expires > std::time::Instant::now());
            // Only a click Rust approved (and the page confirmed
            // in time) is logged and marked done. A forged
            // confirmation logs nothing.
            if let Some(approved) = approved {
                state.auto_approve_clicked.lock().unwrap().insert(key);
                {
                    let mut store = state.store.lock().unwrap();
                    autoapprove::push_log(
                        &mut store.state.auto_approve_log,
                        autoapprove::LogEntry {
                            ts: now_secs(),
                            account_id: account_id.to_string(),
                            site: approved.card.site.clone(),
                            category: approved.card.category.clone(),
                            chat: approved.card.chat.clone(),
                            summary: approved.card.summary.clone(),
                            matched_by: approved.matched_by.as_str().to_string(),
                        },
                    );
                    let _ = store.save_state();
                }
                emit_state(app);
            }
        }
        autoapprove::Signal::ClickMissed(fingerprint) => {
            // Card changed/vanished before the click landed: no
            // log, and the next re-report decides afresh.
            state
                .auto_approve_approved
                .lock()
                .unwrap()
                .remove(&(account_id.to_string(), fingerprint));
        }
        autoapprove::Signal::Gone(fingerprint) => {
            let mut pending = state.auto_approve_pending.lock().unwrap();
            let before = pending.len();
            pending.retain(|p| !(p.account_id == account_id && p.fingerprint == fingerprint));
            let changed = pending.len() != before;
            drop(pending);
            if changed {
                emit_state(app);
            }
        }
    }
}

fn snapshot(app: &AppHandle) -> Snapshot {
    let state = app.state::<AppState>();
    let phase = state.machine.lock().unwrap().phase;
    let public_ip = state.public_ip.lock().unwrap().clone();
    let direct_ip = state.direct_ip.lock().unwrap().clone();
    let message = state.message.lock().unwrap().clone();
    let locked = *state.locked.lock().unwrap();
    let radar = state.agent_radar.lock().unwrap();
    let pending_auto_approve = state.auto_approve_pending.lock().unwrap().clone();
    let now = now_secs();
    let new_chat_tracking = state.new_chat_tracking.lock().unwrap().clone();
    let store = state.store.lock().unwrap();
    Snapshot {
        accounts: store
            .state
            .accounts
            .iter()
            .map(|account| {
                // Sleeping accounts have no page to report: unknown,
                // whatever the tracker last heard before the sleep.
                let (agent_status, status_since) = if account.sleeping {
                    (radar::AgentStatus::Unknown, None)
                } else {
                    radar.view(&account.id, now)
                };
                AccountSnapshot {
                    has_stored_cookie: store.vault_entry_status(&cookie::vault_key(&account.id))
                        == store::VaultEntryStatus::Ok,
                    session_status: match &account.last_url {
                        None => "never-opened".to_string(),
                        Some(url) if looks_like_sign_in_url(url) => "may-need-sign-in".to_string(),
                        Some(_) => "active".to_string(),
                    },
                    agent_status,
                    status_since,
                    account: account.clone(),
                }
            })
            .collect(),
        active_account_id: store.state.active_account_id.clone(),
        profiles: store
            .state
            .profiles
            .iter()
            .map(|meta| ProfileSnapshot {
                needs_reimport: store.profile_needs_reimport(&meta.id),
                meta: meta.clone(),
            })
            .collect(),
        selected_profile_id: store.state.selected_profile_id.clone(),
        route: store.state.route.clone(),
        phase,
        public_ip,
        direct_ip,
        message,
        encryption_available: store.encryption_available(),
        manual_password_needs_reentry: store.vault_entry_status(MANUAL_PASSWORD_KEY)
            == store::VaultEntryStatus::Undecryptable,
        warnings: store.warnings.clone(),
        theme: store.state.theme.clone(),
        version: env!("CARGO_PKG_VERSION").to_string(),
        isolation: store.state.isolation.clone(),
        effective_isolation: current_effective(&store),
        zoom: store.state.zoom,
        check_updates: store.state.check_updates,
        close_to_tray: store.state.close_to_tray,
        hotkey: store.state.hotkey.clone(),
        lock_enabled: store.state.lock_enabled,
        auto_lock_minutes: store.state.auto_lock_minutes,
        locked,
        media_permissions: store.state.media_permissions.clone(),
        ui_language: store.state.ui_language.clone(),
        tour_done: store.state.tour_done,
        whats_new_seen_version: store.state.whats_new_seen_version.clone(),
        needs_onboarding: store.fresh_install || store.state.onboarded == Some(false),
        alt_profiles: store.state.alt_profiles.clone(),
        skipped_update_version: store.state.skipped_update_version.clone(),
        startup_error_file: diag::existing_startup_error(store.data_dir())
            .map(|p| p.to_string_lossy().to_string()),
        download_dir: store.state.download_dir.clone(),
        notifications_enabled: store.state.notifications_enabled,
        notification_sound: store.state.notification_sound,
        sidebar_open: store.state.sidebar_open,
        activity: store.state.activity.clone(),
        folders: store.state.folders.clone(),
        projects: store.state.projects.clone(),
        new_chat_tracking,
        pending_auto_approve,
        auto_approve_log: store.state.auto_approve_log.clone(),
    }
}

fn emit_state(app: &AppHandle) {
    let snap = snapshot(app);
    if let Some(tray) = app.tray_by_id("main") {
        let status = if snap.locked {
            "Tim Drama Muse — terkunci, tetap jalan di latar belakang".to_string()
        } else {
            match snap.phase {
                Phase::Connected => format!(
                    "Tim Drama Muse — {} tersambung, jalan di latar belakang{}",
                    match snap.route.kind_label() {
                        "manual" => "proxy",
                        "xray" => "VLESS/VMess",
                        "ssh" => "SSH tunnel",
                        _ => "VPN",
                    },
                    snap.public_ip
                        .as_deref()
                        .map(|ip| format!(" ({ip})"))
                        .unwrap_or_default()
                ),
                Phase::Connecting => "Tim Drama Muse — menyambung…".to_string(),
                Phase::Failed => "Tim Drama Muse — rute terblokir (fail-closed)".to_string(),
                Phase::Off => "Tim Drama Muse — Direct, jalan di latar belakang".to_string(),
            }
        };
        let _ = tray.set_tooltip(Some(status));
    }
    let _ = app.emit("state-changed", snap);
}

fn toast(app: &AppHandle, text: &str) {
    let _ = app.emit("toast", text.to_string());
}

/// Hand an external http/https link to the system browser. Failures
/// are surfaced as a toast instead of dying silently — a click that
/// does nothing is the bug this replaces.
fn open_external_system(app: &AppHandle, url: &Url) {
    let Some(target) = extlink::external_target(url) else {
        return;
    };
    if let Err(error) = tauri_plugin_opener::open_url(&target, None::<&str>) {
        toast(
            app,
            &format!("Could not open the link in your browser: {error}"),
        );
    }
}

/// System notification for app events only (route drop/reconnect,
/// update available, download finished) — never chat content.
/// Respects the user's toggle; the optional sound is played by the
/// shell on the emitted event.
fn notify(app: &AppHandle, title: &str, body: &str) {
    use tauri_plugin_notification::NotificationExt;
    let (enabled, sound) = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        (
            store.state.notifications_enabled,
            store.state.notification_sound,
        )
    };
    if !enabled {
        return;
    }
    let _ = app.notification().builder().title(title).body(body).show();
    if sound {
        let _ = app.emit("notification-sound", ());
    }
}

fn user_agent() -> &'static str {
    #[cfg(target_os = "windows")]
    {
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
    #[cfg(target_os = "macos")]
    {
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}

/// Hosts allowed to navigate inside an account webview: Muse itself and
/// the identity providers its sign-in flow redirects through. The
/// policy itself lives in extlink (see `navigation_outcome` for why
/// a non-allowed navigation is denied silently, never handed to
/// the system browser).
fn navigation_allowed(url: &Url) -> bool {
    matches!(
        extlink::navigation_outcome(url, test_home_active()),
        extlink::NavigationOutcome::AllowInApp
    )
}

/// A page worth remembering as the account's last_url and reopening
/// on wake/restart: muse.ai itself (or the loopback smoke home).
/// Identity-provider URLs must never be persisted here — they carry
/// OAuth query parameters into state.json and reopening one on
/// restart lands on a stale sign-in page instead of Muse. The leak
/// page is excluded for the same reopen reason.
fn is_account_page_url(url: &Url) -> bool {
    if test_home_active()
        && url.scheme() == "http"
        && matches!(url.host_str(), Some("127.0.0.1") | Some("localhost"))
    {
        return true;
    }
    url.scheme() == "https"
        && url
            .host_str()
            .map(|host| {
                let host = host.to_ascii_lowercase();
                host == "muse.ai" || host.ends_with(".muse.ai")
            })
            .unwrap_or(false)
}

/// Last URL looks like a sign-in page: an exact path segment, so
/// /author or ?next=/login does not flag a healthy session.
fn looks_like_sign_in_url(raw: &str) -> bool {
    let Ok(url) = Url::parse(raw) else {
        return false;
    };
    url.path_segments()
        .map(|mut segments| {
            segments.any(|segment| {
                matches!(
                    segment.to_ascii_lowercase().as_str(),
                    "login" | "signin" | "sign-in" | "auth"
                )
            })
        })
        .unwrap_or(false)
}

fn account_label(account_id: &str) -> String {
    format!("account-{account_id}")
}

#[allow(dead_code)] // used on Windows/macOS profile removal
fn profile_bytes(account: &Account) -> [u8; 16] {
    uuid::Uuid::parse_str(&account.profile_id)
        .map(|u| *u.as_bytes())
        .unwrap_or([0u8; 16])
}

fn apply_profile(
    builder: WebviewBuilder<tauri::Wry>,
    store: &Store,
    account: &Account,
) -> WebviewBuilder<tauri::Wry> {
    #[cfg(any(target_os = "windows", target_os = "macos"))]
    {
        let _ = store;
        builder.profile_identifier(profile_bytes(account))
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        builder.data_directory(store.account_data_dir(&account.id))
    }
}

/// Native permission policy for account/auth webviews.
///
/// Microphone and camera are decided per account+host from the stored
/// decisions (`media.rs`); an unknown request is denied immediately —
/// the handler is synchronous on the UI thread, so it cannot wait for
/// a dialog — while the shell shows an Allow once / Always / Block
/// prompt. After allowing, the user taps the mic again and the stored
/// (or once) grant answers Allow. Only muse.ai hosts may prompt;
/// identity-provider pages in the same profile are denied silently.
/// Geolocation follows the isolation setting (native allow only for
/// System; Block/Fake are answered by the isolation script).
/// Everything else stays denied.
fn handle_permission_request(
    app: &AppHandle,
    account_id: &str,
    host: Option<&str>,
    kind: PermissionKind,
) -> PermissionResponse {
    let media_kind = match kind {
        PermissionKind::Microphone => Some("microphone"),
        PermissionKind::Camera => Some("camera"),
        PermissionKind::Geolocation => {
            // Same locked + host gates as mic/camera below: while
            // locked the hidden page's JS keeps running and must
            // not collect the real position to upload after
            // unlock, and identity-provider pages never get it.
            if *app.state::<AppState>().locked.lock().unwrap() {
                return PermissionResponse::Deny;
            }
            let host_ok = host.and_then(media::sanitize_host).is_some_and(|host| {
                media::host_may_prompt(&host)
                    || (test_home_active() && matches!(host.as_str(), "127.0.0.1" | "localhost"))
            });
            if !host_ok {
                return PermissionResponse::Deny;
            }
            let state = app.state::<AppState>();
            let store = state.store.lock().unwrap();
            return if store.state.isolation.geolocation == "system" {
                PermissionResponse::Allow
            } else {
                PermissionResponse::Deny
            };
        }
        _ => None,
    };
    let Some(media_kind) = media_kind else {
        return PermissionResponse::Deny;
    };
    // Locked: no capture at all, not even a stored Always grant.
    // The page is hidden and traffic blocked, but its JS keeps
    // running and could record now and upload after unlock.
    if *app.state::<AppState>().locked.lock().unwrap() {
        return PermissionResponse::Deny;
    }
    let Some(host) = host.and_then(media::sanitize_host) else {
        return PermissionResponse::Deny;
    };
    // Loopback may prompt only under the local smoke-test home page
    // (MUSE_DECK_HOME_URL), never in production.
    let test_loopback = test_home_active() && matches!(host.as_str(), "127.0.0.1" | "localhost");
    if !media::host_may_prompt(&host) && !test_loopback {
        return PermissionResponse::Deny;
    }
    let state = app.state::<AppState>();
    let stored = {
        let store = state.store.lock().unwrap();
        media::lookup(
            &store.state.media_permissions,
            account_id,
            &host,
            media_kind,
        )
        .map(str::to_string)
    };
    match stored.as_deref() {
        Some("allow") => return PermissionResponse::Allow,
        Some("block") => return PermissionResponse::Deny,
        _ => {}
    }
    let key = (account_id.to_string(), host.clone(), media_kind.to_string());
    let now = std::time::Instant::now();
    {
        let mut once = state.media_once.lock().unwrap();
        once.retain(|_, expiry| *expiry > now);
        if once.contains_key(&key) {
            return PermissionResponse::Allow;
        }
    }
    // Unknown: deny this attempt and ask in the shell (throttled so a
    // retrying page cannot stack dialogs).
    let should_prompt = {
        let mut prompted = state.media_prompted.lock().unwrap();
        let recent = prompted
            .get(&key)
            .is_some_and(|at| now.duration_since(*at) < std::time::Duration::from_secs(30));
        if !recent {
            prompted.insert(key, now);
        }
        !recent
    };
    if should_prompt {
        let account_name = {
            let store = state.store.lock().unwrap();
            store
                .state
                .accounts
                .iter()
                .find(|a| a.id == account_id)
                .map(|a| a.name.clone())
                .unwrap_or_else(|| "Account".to_string())
        };
        let _ = app.emit(
            "media-permission-request",
            serde_json::json!({
                "accountId": account_id,
                "accountName": account_name,
                "host": host,
                "kind": media_kind,
            }),
        );
    }
    PermissionResponse::Deny
}

/// One download policy for account views and sign-in popups alike.
///
/// The engine proposes a destination whose filename comes from the
/// page (`download` attribute / `Content-Disposition`); keep that name
/// when it means something instead of naming files after the last URL
/// segment — Muse's CDN URLs end in `/download`, which used to turn
/// every image and video into `download.bin`. On finish, the file is
/// renamed to match its actual contents (see `download::finalize`).
fn handle_download_event(
    app: &AppHandle,
    event: DownloadEvent<'_>,
    account_id: Option<&str>,
) -> bool {
    match event {
        DownloadEvent::Requested { url, destination } => {
            let custom = {
                let state = app.state::<AppState>();
                let store = state.store.lock().unwrap();
                store.state.download_dir.clone()
            };
            let custom_dir = custom.map(std::path::PathBuf::from);
            let custom_usable = custom_dir
                .as_ref()
                .map(|dir| std::fs::create_dir_all(dir).is_ok() && dir.is_dir())
                .unwrap_or(false);
            if custom_dir.is_some() && !custom_usable {
                // Never silently download somewhere else than the
                // folder the settings note still names.
                toast(
                    app,
                    "Your chosen download folder is unavailable, so this file goes to the default Downloads folder.",
                );
            }
            let dir = custom_dir
                .filter(|_| custom_usable)
                .or_else(|| app.path().download_dir().ok())
                .unwrap_or_else(std::env::temp_dir);
            let suggested = destination
                .file_name()
                .and_then(|name| name.to_str())
                .map(str::to_string);
            *destination = download::destination(&dir, &url, suggested.as_deref());
            true
        }
        DownloadEvent::Finished { path, success, .. } => {
            if let Some(path) = &path {
                download::release_destination(path);
            }
            match (success, path) {
                (true, Some(path)) if path.is_file() => {
                    let final_path = download::finalize(&path);
                    // Activity detail is the extension only: file
                    // names can carry chat titles and stay out.
                    let extension = final_path
                        .extension()
                        .map(|e| e.to_string_lossy().to_ascii_lowercase())
                        .filter(|e| {
                            !e.is_empty()
                                && e.len() <= 10
                                && e.chars().all(|c| c.is_ascii_alphanumeric())
                        })
                        .unwrap_or_default();
                    record_activity(app, "download-done", account_id, &extension);
                    emit_state(app);
                    toast(app, &format!("Downloaded to {}", final_path.display()));
                    notify(
                        app,
                        "Muse Deck — download finished",
                        &final_path
                            .file_name()
                            .map(|n| n.to_string_lossy().to_string())
                            .unwrap_or_else(|| "File".to_string()),
                    );
                }
                (false, Some(path)) if download::discard_partial(&path) => {
                    toast(app, "Download failed — partial file removed.");
                }
                _ => toast(app, "Download failed."),
            }
            true
        }
        _ => true,
    }
}

/// Build one account webview. Created exactly once per account with the
/// fixed local forwarder as its proxy; route changes flip the
/// forwarder's upstream instead of recreating webviews (recreating with
/// a different proxy is what made WebView2 fail with 0x8007139F).
fn create_account_webview(app: &AppHandle, account: &Account) -> Result<(), String> {
    // Sleeping accounts have no webview by design. Callers that mean
    // to wake one clear the flag first (switch_account); incidental
    // callers (clear data, cookie import, nav) must not silently
    // resurrect a slept account and its renderer memory.
    if account.sleeping {
        return Ok(());
    }
    let state = app.state::<AppState>();
    let window = app
        .get_window("main")
        .ok_or_else(|| "Main window is gone.".to_string())?;
    let label = account_label(&account.id);
    if app.get_webview(&label).is_some() {
        return Ok(());
    }
    let start_url = account
        .last_url
        .as_deref()
        .and_then(|u| Url::parse(u).ok())
        .filter(is_account_page_url)
        .unwrap_or_else(|| Url::parse(&home_url()).unwrap());

    let account_id = account.id.clone();
    let nav_account_id = account.id.clone();
    let app_nav = app.clone();
    let app_popup = app.clone();
    let app_download = app.clone();
    let app_load = app.clone();
    let popup_account = account.clone();

    let (init_script, zoom) = {
        let store = state.store.lock().unwrap();
        (
            format!(
                "{}{}{}{}{}",
                isolation::init_script(&current_effective_for(&store, &account.id)),
                autofill::init_script(
                    account.email.as_deref(),
                    account.email_autofill,
                    test_home_active(),
                ),
                extlink::init_script(),
                radar::init_script(),
                // Auto-approve detection; only the on/off flag is
                // seeded, trust lists never enter the page.
                autoapprove::init_script(account.auto_approve.enabled, test_home_active(),)
            ),
            store.state.zoom,
        )
    };
    let mut builder = WebviewBuilder::new(&label, WebviewUrl::External(start_url))
        .user_agent(user_agent())
        .initialization_script(init_script)
        .zoom_hotkeys_enabled(true)
        .on_navigation(move |url| {
            // Agent-status signal from the radar init script. The
            // token is whitelisted and the account id comes from
            // this closure, never from the page, so one account's
            // page cannot forge another account's status. Only
            // muse.ai hosts may report; the navigation is always
            // denied and nothing loads.
            if radar::is_signal(url) {
                if radar::signal_host_allowed(url, test_home_active()) {
                    if let Some(signal) = radar::parse_signal(url) {
                        apply_agent_signal(&app_nav, &nav_account_id, signal);
                    }
                }
                return false;
            }
            // Auto-approve card signal from the init script. Same
            // binding as the radar: muse.ai hosts only, account
            // from this closure, navigation always denied. The
            // trust decision itself is made in Rust.
            if autoapprove::is_signal(url) {
                if radar::signal_host_allowed(url, test_home_active()) {
                    if let Some(signal) = autoapprove::parse_signal(url) {
                        handle_auto_approve_signal(&app_nav, &nav_account_id, signal);
                    }
                }
                return false;
            }
            // External-link signal from the init script: open in the
            // system browser, never navigate the account page away.
            // Same host binding as radar/auto-approve: a foreign
            // iframe navigating to the signal path on its own
            // origin must not spawn a system-browser tab.
            if extlink::is_signal(url) {
                if radar::signal_host_allowed(url, test_home_active()) {
                    if let Some(target) = extlink::parse_signal(url) {
                        if let Ok(parsed) = Url::parse(&target) {
                            open_external_system(&app_nav, &parsed);
                        }
                    }
                }
                return false;
            }
            // Account-switch signal from the init script
            // (Ctrl+1..9 / Ctrl+Tab inside the page): intercept,
            // deny the navigation, switch in the shell instead.
            if let Some(target) = url.path().strip_prefix("/__muse-deck-switch/") {
                // Host-bound like the other signals: only the
                // muse.ai page itself may switch accounts.
                if !radar::signal_host_allowed(url, test_home_active()) {
                    return false;
                }
                // Only the exact signals the init script sends; any
                // other path under the prefix is not a switch.
                if !matches!(
                    target,
                    "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "prev" | "next"
                ) {
                    return false;
                }
                let target = target.to_string();
                let app_switch = app_nav.clone();
                tauri::async_runtime::spawn(async move {
                    let next_id = {
                        let state = app_switch.state::<AppState>();
                        let store = state.store.lock().unwrap();
                        let accounts = &store.state.accounts;
                        if accounts.is_empty() {
                            None
                        } else if let Ok(n) = target.parse::<usize>() {
                            accounts.get(n.saturating_sub(1)).map(|a| a.id.clone())
                        } else {
                            let current = store
                                .state
                                .active_account_id
                                .as_ref()
                                .and_then(|id| accounts.iter().position(|a| &a.id == id))
                                .unwrap_or(0);
                            let len = accounts.len();
                            let index = if target == "prev" {
                                (current + len - 1) % len
                            } else {
                                (current + 1) % len
                            };
                            accounts.get(index).map(|a| a.id.clone())
                        }
                    };
                    if let Some(next_id) = next_id {
                        let _ = switch_account(app_switch, next_id).await;
                    }
                });
                return false;
            }
            // Deny silently when not allowed in-app: this callback
            // also fires for hidden third-party iframes on macOS
            // (issue #1), so it must never open the system browser.
            // Real external clicks arrive via the extlink signal
            // above or the new-window handler below.
            navigation_allowed(url)
        })
        .on_new_window(move |url, features| {
            // A popup is a separate window: it must not appear over
            // the lock screen or a shell modal, where the account
            // page behind it is hidden on purpose.
            {
                let state = app_popup.state::<AppState>();
                if *state.locked.lock().unwrap() || *state.modal_open.lock().unwrap() {
                    return NewWindowResponse::Deny;
                }
            }
            // A new-window request is a user-gesture popup
            // (target="_blank", middle/ctrl-click, window.open the
            // init script did not claim), not a subframe load, so
            // an external target belongs in the system browser —
            // unlike the on_navigation fallback above (issue #1).
            if !navigation_allowed(&url) {
                open_external_system(&app_popup, &url);
                return NewWindowResponse::Deny;
            }
            // Auth popup: same isolated profile and same proxy as the account.
            let auth_label = format!("auth-{}", uuid::Uuid::new_v4());
            let app_close = app_popup.clone();
            let account_label_for_reload = account_label(&popup_account.id);
            let auth_label_for_close = auth_label.clone();
            // Clamp the popup to the main window so it cannot open
            // taller/wider than the screen on small displays.
            let (popup_w, popup_h) = app_popup
                .get_window("main")
                .and_then(|w| {
                    let size = w.inner_size().ok()?;
                    let scale = w.scale_factor().unwrap_or(1.0);
                    Some((
                        (size.width as f64 / scale * 0.9).min(520.0),
                        (size.height as f64 / scale * 0.9).min(720.0),
                    ))
                })
                .unwrap_or((520.0, 720.0));
            let popup_init = {
                let state = app_popup.state::<AppState>();
                let store = state.store.lock().unwrap();
                format!(
                    "{}{}{}",
                    isolation::init_script(&current_effective_for(&store, &popup_account.id)),
                    autofill::init_script(
                        popup_account.email.as_deref(),
                        popup_account.email_autofill,
                        test_home_active(),
                    ),
                    extlink::init_script()
                )
            };
            let mut window_builder = tauri::WebviewWindowBuilder::new(
                &app_popup,
                &auth_label,
                WebviewUrl::External(url),
            )
            .title("Sign in")
            .inner_size(popup_w.max(320.0), popup_h.max(420.0))
            .user_agent(user_agent())
            .initialization_script(popup_init)
            .window_features(features)
            .on_navigation(move |url| {
                if radar::is_signal(url) || autoapprove::is_signal(url) {
                    return false;
                }
                if extlink::is_signal(url) {
                    // The popup legitimately sits on identity-
                    // provider origins; a foreign iframe origin
                    // still must not signal.
                    if extlink::signal_host_allowed(url, test_home_active()) {
                        if let Some(target) = extlink::parse_signal(url) {
                            if let Ok(parsed) = Url::parse(&target) {
                                open_external_system(&app_close, &parsed);
                            }
                        }
                    }
                    return false;
                }
                if url
                    .host_str()
                    .map(|h| h == "muse.ai" || h.ends_with(".muse.ai"))
                    .unwrap_or(false)
                {
                    if let Some(win) = app_close.get_webview_window(&auth_label_for_close) {
                        let _ = win.close();
                    }
                    if let Some(webview) = app_close.get_webview(&account_label_for_reload) {
                        let _ = webview.reload();
                    }
                    return false;
                }
                // Same silent deny as the account webview: hidden
                // subframes in the auth popup must not spawn
                // system-browser tabs either (issue #1).
                navigation_allowed(url)
            });
            #[cfg(any(target_os = "windows", target_os = "macos"))]
            {
                window_builder = window_builder.profile_identifier(profile_bytes(&popup_account));
            }
            #[cfg(not(any(target_os = "windows", target_os = "macos")))]
            {
                let state = app_popup.state::<AppState>();
                let store = state.store.lock().unwrap();
                window_builder =
                    window_builder.data_directory(store.account_data_dir(&popup_account.id));
            }
            // Same fixed forwarder proxy + browser args as every other
            // webview, so WebView2 environment options always match.
            let forwarder_url = app_popup.state::<AppState>().forwarder.proxy_url();
            if let Ok(proxy_url) = Url::parse(&forwarder_url) {
                window_builder = window_builder.proxy_url(proxy_url);
            }
            #[cfg(target_os = "windows")]
            {
                let args = app_popup.state::<AppState>().browser_args.clone();
                window_builder = window_builder.additional_browser_args(&args);
            }
            // Downloads from the popup follow the same naming policy
            // as account views instead of the engine default.
            let app_popup_download = app_popup.clone();
            let popup_download_account = popup_account.id.clone();
            window_builder = window_builder.on_download(move |_webview, event| {
                handle_download_event(&app_popup_download, event, Some(&popup_download_account))
            });
            let app_popup_permission = app_popup.clone();
            let popup_permission_account = popup_account.id.clone();
            window_builder = window_builder.on_permission_request(move |webview, kind| {
                let host = webview
                    .url()
                    .ok()
                    .and_then(|url| url.host_str().map(str::to_string));
                handle_permission_request(
                    &app_popup_permission,
                    &popup_permission_account,
                    host.as_deref(),
                    kind,
                )
            });
            match window_builder.build() {
                Ok(window) => NewWindowResponse::Create { window },
                Err(_) => NewWindowResponse::Deny,
            }
        })
        .on_download({
            let download_account = account.id.clone();
            move |_webview, event| {
                handle_download_event(&app_download, event, Some(&download_account))
            }
        })
        .on_permission_request({
            let app_permission = app.clone();
            let account_permission = account.id.clone();
            move |webview, kind| {
                let host = webview
                    .url()
                    .ok()
                    .and_then(|url| url.host_str().map(str::to_string));
                handle_permission_request(
                    &app_permission,
                    &account_permission,
                    host.as_deref(),
                    kind,
                )
            }
        })
        .on_page_load(move |webview, payload| {
            if matches!(payload.event(), PageLoadEvent::Finished) {
                // Self-heal isolation: a page that booted on a stale
                // stored config (previous VPN profile) gets the
                // current config + one controlled reload, instead of
                // reporting the old timezone for the whole session.
                {
                    let state = app_load.state::<AppState>();
                    let store = state.store.lock().unwrap();
                    let eff = current_effective_for(&store, &account_id);
                    drop(store);
                    let _ = webview.eval(isolation::reassert_script(&eff));
                }
                // Only muse.ai pages become last_url (see
                // is_account_page_url): auth-provider URLs carry
                // OAuth parameters and must not persist or reopen.
                if is_account_page_url(payload.url()) {
                    let url = payload.url().to_string();
                    let state = app_load.state::<AppState>();
                    let mut store = state.store.lock().unwrap();
                    if let Some(account) =
                        store.state.accounts.iter_mut().find(|a| a.id == account_id)
                    {
                        if account.last_url.as_deref() != Some(url.as_str()) {
                            account.last_url = Some(url);
                            let _ = store.save_state();
                        }
                    }
                }
                // Re-assert the live autofill value after every
                // load: the init script's baked seed can be stale
                // (webviews outlive e-mail changes), and this eval
                // is what makes save -> reload -> filled reliable.
                refresh_autofill(&app_load);
                // Heal a stale auto-approve flag seed the same way:
                // the stored per-account setting wins on every load.
                refresh_auto_approve(&app_load, &account_id);
                emit_state(&app_load);
            }
        });

    {
        let store = state.store.lock().unwrap();
        builder = apply_profile(builder, &store, account);
    }
    let forwarder_url = state.forwarder.proxy_url();
    if let Ok(proxy_url) = Url::parse(&forwarder_url) {
        builder = builder.proxy_url(proxy_url);
    }
    #[cfg(target_os = "windows")]
    {
        builder = builder.additional_browser_args(&state.browser_args);
    }

    let bounds = *state.bounds.lock().unwrap();
    let webview = match window.add_child(
        builder,
        LogicalPosition::new(bounds.x, bounds.y),
        LogicalSize::new(bounds.width, bounds.height),
    ) {
        Ok(webview) => webview,
        Err(e) => {
            // Concurrent creators (switch + route-apply ensure) can
            // both pass the existence check; the loser must not
            // report failure for a webview that now exists.
            if app.get_webview(&label).is_some() {
                return Ok(());
            }
            return Err(format!("Could not create the account view: {e}"));
        }
    };

    let _ = webview.set_zoom(zoom.clamp(0.5, 1.5));
    let active_id = {
        let store = state.store.lock().unwrap();
        store.state.active_account_id.clone()
    };
    let modal_open = *state.modal_open.lock().unwrap();
    let locked = *state.locked.lock().unwrap();
    let traffic_allowed = state.machine.lock().unwrap().traffic_allowed() && !locked;
    if modal_open || !traffic_allowed || active_id.as_deref() != Some(account.id.as_str()) {
        let _ = webview.hide();
    } else {
        let _ = webview.set_focus();
    }
    Ok(())
}

/// Make sure every account has its (single, permanent) webview.
/// Returns the labels that already existed, so callers can reload those
/// after a route change without double-loading fresh ones.
fn ensure_account_webviews(app: &AppHandle) -> Result<Vec<String>, String> {
    let accounts = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.accounts.clone()
    };
    let mut existing = Vec::new();
    for account in &accounts {
        if account.sleeping {
            continue; // no webview, no memory; profile stays on disk
        }
        if app.get_webview(&account_label(&account.id)).is_some() {
            existing.push(account_label(&account.id));
        } else {
            create_account_webview(app, account)?;
        }
    }
    Ok(existing)
}

/// Hide every account webview. Combined with the forwarder in Blocked
/// mode this is the fail-closed state: pages neither show nor load.
/// Close every sign-in popup window. Popups are separate windows:
/// hiding account webviews left them visible and interactive over
/// the lock screen / a modal / a blocked route.
fn close_auth_popups(app: &AppHandle) {
    for (label, window) in app.webview_windows() {
        if label.starts_with("auth-") {
            let _ = window.close();
        }
    }
}

fn hide_account_webviews(app: &AppHandle) {
    let accounts = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.accounts.clone()
    };
    for account in &accounts {
        if let Some(webview) = app.get_webview(&account_label(&account.id)) {
            if let Ok(url) = webview.url() {
                if is_account_page_url(&url) {
                    let state = app.state::<AppState>();
                    let mut store = state.store.lock().unwrap();
                    if let Some(stored) =
                        store.state.accounts.iter_mut().find(|a| a.id == account.id)
                    {
                        stored.last_url = Some(url.to_string());
                    }
                    let _ = store.save_state();
                }
            }
            let _ = webview.hide();
        }
    }
}

/// Show the active account webview if traffic is allowed and no modal is
/// open; hide all others.
fn show_active_account_webview(app: &AppHandle) {
    let state = app.state::<AppState>();
    let modal_open = *state.modal_open.lock().unwrap();
    let locked = *state.locked.lock().unwrap();
    let traffic_allowed = state.machine.lock().unwrap().traffic_allowed() && !locked;
    let bounds = *state.bounds.lock().unwrap();
    let (accounts, active_id) = {
        let store = state.store.lock().unwrap();
        (
            store.state.accounts.clone(),
            store.state.active_account_id.clone(),
        )
    };
    for account in &accounts {
        if let Some(webview) = app.get_webview(&account_label(&account.id)) {
            if traffic_allowed && !modal_open && active_id.as_deref() == Some(account.id.as_str()) {
                let _ = webview.set_position(LogicalPosition::new(bounds.x, bounds.y));
                let _ = webview.set_size(LogicalSize::new(bounds.width, bounds.height));
                let _ = webview.show();
                let _ = webview.set_focus();
            } else {
                let _ = webview.hide();
            }
        }
    }
}

/// Push the current effective isolation config into every existing
/// account page and (optionally) reload them so the new timezone /
/// language / geolocation values apply. Webviews are never recreated
/// for this; the init script reads the updated config from
/// localStorage on reload.
fn refresh_isolation(app: &AppHandle, reload: bool) {
    refresh_isolation_for(app, reload, None);
}

/// `only_labels` restricts the push to webviews that already existed
/// before a route change; freshly created ones already embed the
/// current config and must not be reloaded mid-first-load.
fn refresh_isolation_for(app: &AppHandle, reload: bool, only_labels: Option<&[String]>) {
    // Per account: microphone/camera state in the config differs by
    // account, so each page gets its own script.
    let (scripts, traffic_allowed) = {
        let state = app.state::<AppState>();
        let traffic_allowed = state.machine.lock().unwrap().traffic_allowed();
        let store = state.store.lock().unwrap();
        let scripts: Vec<(String, String)> = store
            .state
            .accounts
            .iter()
            .filter(|account| {
                only_labels
                    .map(|labels| labels.contains(&account_label(&account.id)))
                    .unwrap_or(true)
            })
            .map(|account| {
                let eff = current_effective_for(&store, &account.id);
                (
                    account.id.clone(),
                    // Reload rides inside the same eval as the config
                    // write; a separate native reload races it and
                    // the page can reboot on the previous profile's
                    // timezone (v0.3.6 field bug).
                    if reload && traffic_allowed {
                        isolation::update_and_reload_script(&eff)
                    } else {
                        isolation::update_script(&eff)
                    },
                )
            })
            .collect();
        (scripts, traffic_allowed)
    };
    let _ = traffic_allowed;
    for (account_id, script) in &scripts {
        if let Some(webview) = app.get_webview(&account_label(account_id)) {
            let _ = webview.eval(script);
        }
    }
}

/// Push the current per-account e-mail autofill value into loaded
/// pages. Same delivery as isolation: eval + the init script reads
/// localStorage on reload; webviews are never recreated.
fn refresh_autofill(app: &AppHandle) {
    let scripts: Vec<(String, String)> = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store
            .state
            .accounts
            .iter()
            .map(|account| {
                (
                    account.id.clone(),
                    autofill::update_script(
                        account.email.as_deref(),
                        account.email_autofill,
                        test_home_active(),
                    ),
                )
            })
            .collect()
    };
    for (account_id, script) in &scripts {
        if let Some(webview) = app.get_webview(&account_label(account_id)) {
            let _ = webview.eval(script);
        }
    }
}

fn set_phase(app: &AppHandle, event: Event) -> Phase {
    let state = app.state::<AppState>();
    let phase = state.machine.lock().unwrap().apply(event);
    phase
}

fn set_message(app: &AppHandle, message: Option<String>) {
    let state = app.state::<AppState>();
    *state.message.lock().unwrap() = message;
}

/// App UI language for backend messages that follow it ("en" | "id").
fn ui_lang(store: &Store) -> &'static str {
    match store.state.ui_language.as_deref() {
        Some("id") => "id",
        _ => "en",
    }
}

/// Prove a loopback SOCKS5 upstream (Xray/SSH) actually carries
/// traffic and changed the public IP — the same fail-closed proof
/// the WireGuard route requires before unblocking.
fn verify_local_socks_route(
    state: &AppState,
    socks_port: u16,
    what: &str,
) -> Result<(Upstream, Option<String>), String> {
    let proxy_url = format!("socks5://127.0.0.1:{socks_port}");
    let route_ip = ip::probe_public_ip(Some(&proxy_url))
        .map_err(|e| format!("The {what} is up but traffic does not flow through it yet. {e}"))?;
    let direct_ip = state.direct_ip.lock().unwrap().clone();
    if !route::ip_proves_route_change(direct_ip.as_deref(), &route_ip) {
        return Err(format!(
            "The public IP did not change ({route_ip}), so the {what} is not actually carrying traffic. Account traffic stays blocked."
        ));
    }
    Ok((
        Upstream::Socks5 {
            host: "127.0.0.1".to_string(),
            port: socks_port,
            username: String::new(),
            password: String::new(),
        },
        Some(route_ip),
    ))
}

fn ensure_direct_baseline(state: &AppState) {
    // Refresh on every connect, not just the first: the baseline is
    // the leak reference, and a stale one (network changed, ISP
    // rotated the address) makes a leaking route look "changed"
    // forever. A failed refresh keeps the previous baseline rather
    // than dropping to the weaker unknown-baseline path.
    if let Ok(direct) = ip::probe_public_ip_quick(None) {
        *state.direct_ip.lock().unwrap() = Some(direct);
    }
}

/// Apply a route end to end. Runs on a blocking thread; serialized by
/// `route_lock`, with a generation check so a superseded attempt never
/// unblocks traffic.
fn apply_route(app: &AppHandle, pref: RoutePref, generation: u64) {
    let state = app.state::<AppState>();
    let superseded = |state: &AppState| state.generation.load(Ordering::SeqCst) != generation;
    if superseded(&state) {
        // A newer request is already queued: do not persist this
        // stale preference, flip the phase, or touch the forwarder.
        // (A crash here used to restore the superseded route.)
        return;
    }

    // Persist the desired route first: a restart must restore (and block
    // on) the same route instead of silently going direct.
    {
        let mut store = state.store.lock().unwrap();
        store.state.route = pref.clone();
        let _ = store.save_state();
    }

    if pref.is_direct() {
        set_phase(app, Event::BeginDirect);
    } else {
        set_phase(app, Event::BeginConnect);
    }
    // Keep an automatic-reconnect notice visible while it runs; any
    // other stale message is cleared. Success/failure overwrite it.
    let keep_reconnect_notice = state
        .message
        .lock()
        .unwrap()
        .as_deref()
        .map(|m| m.starts_with("Reconnecting"))
        .unwrap_or(false);
    if !keep_reconnect_notice {
        set_message(app, None);
    }
    emit_state(app);

    // Block first: the forwarder rejects everything and aborts live
    // connections, and account pages hide. Webviews themselves are
    // never destroyed for a route change.
    state.forwarder.set_mode(Upstream::Blocked);
    hide_account_webviews(app);

    let result: Result<(Upstream, Option<String>), String> = (|| {
        match &pref {
            RoutePref::Direct => {
                if let Some(mut tunnel) = state.engine.lock().unwrap().take() {
                    tunnel.stop();
                }
                let direct = ip::probe_public_ip(None).ok();
                if let Some(ip) = &direct {
                    *state.direct_ip.lock().unwrap() = Some(ip.clone());
                }
                Ok((Upstream::Direct, direct))
            }
            RoutePref::Vpn => {
                let (profile_id, conf_text) = {
                    let store = state.store.lock().unwrap();
                    let Some(profile_id) = store.state.selected_profile_id.clone() else {
                        return Err(
                            "Import a WireGuard .conf profile first, then turn the VPN on."
                                .to_string(),
                        );
                    };
                    let conf_text = match store.vault_get(&profile_id) {
                        Ok(Some(text)) => text,
                        Ok(None) => {
                            return Err("The selected VPN profile is missing its stored config. Use Re-import .conf on that profile to restore it.".to_string());
                        }
                        Err(_) => {
                            // Undecryptable stored config (e.g. sealed
                            // by v0.1.4's mock keychain). Retrying can
                            // never fix this; re-importing once can.
                            let name = store
                                .state
                                .profiles
                                .iter()
                                .find(|p| p.id == profile_id)
                                .map(|p| p.name.clone())
                                .unwrap_or_else(|| "This profile".to_string());
                            return Err(format!(
                                "\u{201c}{name}\u{201d} was stored by an older version and can no longer be decrypted. Click Re-import .conf on that profile and pick the same .conf file once — after that it survives restarts."
                            ));
                        }
                    };
                    (profile_id, conf_text)
                };
                let _ = profile_id;
                let parsed = wgconf::parse_wireguard_conf(&conf_text).map_err(|e| e.0)?;

                // Baseline direct IP before the tunnel exists.
                ensure_direct_baseline(&state);
                if superseded(&state) {
                    return Err("__superseded__".to_string());
                }
                if let Some(mut old) = state.engine.lock().unwrap().take() {
                    old.stop();
                }
                let socks_port = tunnel::pick_socks_port()?;
                let runtime_conf =
                    wgconf::build_wireproxy_conf(&parsed, socks_port).map_err(|e| e.0)?;
                let runtime_dir = {
                    let store = state.store.lock().unwrap();
                    store.runtime_dir()
                };
                let mut tunnel =
                    tunnel::Tunnel::start(app, &runtime_dir, &runtime_conf, socks_port)?;
                if superseded(&state) {
                    tunnel.stop();
                    return Err("__superseded__".to_string());
                }
                let proxy_url = format!("socks5://127.0.0.1:{socks_port}");
                let route_ip = match ip::probe_public_ip(Some(&proxy_url)) {
                    Ok(ip) => ip,
                    Err(e) => {
                        tunnel.stop();
                        return Err(format!(
                            "The tunnel is up but traffic does not flow through it yet. {e}"
                        ));
                    }
                };
                let direct_ip = state.direct_ip.lock().unwrap().clone();
                if !route::ip_proves_route_change(direct_ip.as_deref(), &route_ip) {
                    tunnel.stop();
                    return Err(format!(
                        "The public IP did not change ({route_ip}), so the VPN is not actually carrying traffic. Account traffic stays blocked."
                    ));
                }
                *state.engine.lock().unwrap() = Some(tunnel::Engine::Wireproxy(tunnel));
                Ok((
                    Upstream::Socks5 {
                        host: "127.0.0.1".to_string(),
                        port: socks_port,
                        username: String::new(),
                        password: String::new(),
                    },
                    Some(route_ip),
                ))
            }
            RoutePref::Manual {
                proxy_type,
                host,
                port,
                username,
            } => {
                if let Some(mut tunnel) = state.engine.lock().unwrap().take() {
                    tunnel.stop();
                }
                ensure_direct_baseline(&state);
                let password = {
                    let store = state.store.lock().unwrap();
                    match store.vault_get(MANUAL_PASSWORD_KEY) {
                        Ok(password) => password.unwrap_or_default(),
                        Err(_) => {
                            return Err(
                                "The saved manual-proxy password can no longer be decrypted. Enter it again in the manual proxy form and apply."
                                    .to_string(),
                            );
                        }
                    }
                };
                // Unknown types fail closed instead of silently
                // becoming SOCKS5 (crafted state/backup).
                let scheme = match proxy_type.as_str() {
                    "http" => "http",
                    "socks5" => "socks5",
                    _ => {
                        return Err(
                            "That manual proxy type is not supported. Pick SOCKS5 or HTTP and apply again. Account traffic stays blocked."
                                .to_string(),
                        );
                    }
                };
                let auth = if username.is_empty() {
                    String::new()
                } else {
                    format!(
                        "{}:{}@",
                        percent_encode(username),
                        percent_encode(&password)
                    )
                };
                // IPv6 literals need brackets in a URL but not when
                // dialing; validation allows the bare form.
                let bare_host = host.trim().trim_start_matches('[').trim_end_matches(']');
                let url_host = if bare_host.contains(':') {
                    format!("[{bare_host}]")
                } else {
                    bare_host.to_string()
                };
                let proxy_url = format!("{scheme}://{auth}{url_host}:{port}");
                let route_ip = ip::probe_public_ip(Some(&proxy_url))
                    .map_err(|e| format!("The manual proxy did not answer. {e}"))?;
                let direct_ip = state.direct_ip.lock().unwrap().clone();
                if !route::ip_proves_route_change(direct_ip.as_deref(), &route_ip) {
                    return Err(format!(
                        "The public IP did not change ({route_ip}) through this proxy. Account traffic stays blocked."
                    ));
                }
                let upstream = if proxy_type == "http" {
                    Upstream::Http {
                        host: bare_host.to_string(),
                        port: *port,
                        username: username.clone(),
                        password: password.clone(),
                    }
                } else {
                    Upstream::Socks5 {
                        host: bare_host.to_string(),
                        port: *port,
                        username: username.clone(),
                        password: password.clone(),
                    }
                };
                Ok((upstream, Some(route_ip)))
            }
            RoutePref::Xray { profile_id } => {
                let (meta, link_text, lang) = {
                    let store = state.store.lock().unwrap();
                    let Some(meta) = store
                        .state
                        .alt_profiles
                        .iter()
                        .find(|p| &p.id == profile_id)
                        .cloned()
                    else {
                        return Err(
                            "That VLESS/VMess profile no longer exists. Add it again under Other route options."
                                .to_string(),
                        );
                    };
                    let link_text = match store.vault_get(profile_id) {
                        Ok(Some(text)) => text,
                        _ => {
                            return Err(format!(
                                "The stored link for \u{201c}{}\u{201d} is missing or can no longer be decrypted. Delete that profile and paste the link again.",
                                meta.name
                            ));
                        }
                    };
                    (meta, link_text, ui_lang(&store))
                };
                let parsed = altroute::parse_link(&link_text, lang)?;
                ensure_direct_baseline(&state);
                if superseded(&state) {
                    return Err("__superseded__".to_string());
                }
                if let Some(mut old) = state.engine.lock().unwrap().take() {
                    old.stop();
                }
                let socks_port = tunnel::pick_socks_port()?;
                let config = altroute::build_xray_config(&parsed, socks_port).to_string();
                let runtime_dir = {
                    let store = state.store.lock().unwrap();
                    store.runtime_dir()
                };
                let mut engine = tunnel::XrayTunnel::start(app, &runtime_dir, &config, socks_port)?;
                if superseded(&state) {
                    engine.stop();
                    return Err("__superseded__".to_string());
                }
                match verify_local_socks_route(&state, socks_port, &meta.summary) {
                    Ok(result) => {
                        *state.engine.lock().unwrap() = Some(tunnel::Engine::Xray(engine));
                        Ok(result)
                    }
                    Err(message) => {
                        engine.stop();
                        Err(message)
                    }
                }
            }
            RoutePref::Ssh { profile_id } => {
                let (meta, secret_text, lang) = {
                    let store = state.store.lock().unwrap();
                    let Some(meta) = store
                        .state
                        .alt_profiles
                        .iter()
                        .find(|p| &p.id == profile_id)
                        .cloned()
                    else {
                        return Err(
                            "That SSH profile no longer exists. Add it again under Other route options."
                                .to_string(),
                        );
                    };
                    let secret_text = match store.vault_get(profile_id) {
                        Ok(Some(text)) => text,
                        _ => {
                            return Err(format!(
                                "The stored SSH login for \u{201c}{}\u{201d} is missing or can no longer be decrypted. Delete that profile and add it again.",
                                meta.name
                            ));
                        }
                    };
                    (meta, secret_text, ui_lang(&store))
                };
                let secret: sshroute::SshSecret =
                    serde_json::from_str(&secret_text).map_err(|_| {
                        "The stored SSH login is damaged. Delete that profile and add it again."
                            .to_string()
                    })?;
                let username = meta.username.clone().unwrap_or_default();
                ensure_direct_baseline(&state);
                if superseded(&state) {
                    return Err("__superseded__".to_string());
                }
                if let Some(mut old) = state.engine.lock().unwrap().take() {
                    old.stop();
                }
                let socks_port = tunnel::pick_socks_port()?;
                let (mut engine, fingerprint) =
                    tauri::async_runtime::block_on(sshroute::connect_ssh(
                        &meta.host,
                        meta.port,
                        &username,
                        &secret,
                        meta.host_key_fingerprint.clone(),
                        socks_port,
                        lang,
                    ))?;
                if superseded(&state) {
                    engine.stop();
                    return Err("__superseded__".to_string());
                }
                // Trust on first use: remember the fingerprint so a
                // later change blocks loudly instead of passing.
                if meta.host_key_fingerprint.is_none() {
                    let mut store = state.store.lock().unwrap();
                    if let Some(stored) = store
                        .state
                        .alt_profiles
                        .iter_mut()
                        .find(|p| &p.id == profile_id)
                    {
                        stored.host_key_fingerprint = Some(fingerprint);
                        let _ = store.save_state();
                    }
                }
                match verify_local_socks_route(&state, socks_port, "SSH tunnel") {
                    Ok(result) => {
                        *state.engine.lock().unwrap() = Some(tunnel::Engine::Ssh(engine));
                        Ok(result)
                    }
                    Err(message) => {
                        engine.stop();
                        Err(message)
                    }
                }
            }
        }
    })();

    if superseded(&state) {
        // A newer route request is queued; leave traffic blocked for it.
        return;
    }

    if *state.locked.lock().unwrap() {
        // Locked: account traffic stays blocked whatever the route
        // result was. Unlocking re-applies the route and re-verifies.
        state.forwarder.set_mode(Upstream::Blocked);
        hide_account_webviews(app);
        set_phase(app, Event::BeginConnect);
        set_message(
            app,
            Some("Locked. Unlock Muse Deck to restore the route.".to_string()),
        );
        emit_state(app);
        return;
    }

    let was_reconnecting = state
        .message
        .lock()
        .unwrap()
        .as_deref()
        .map(|m| m.starts_with("Reconnecting"))
        .unwrap_or(false);
    match result {
        Ok((upstream, public_ip)) => {
            if was_reconnecting && !pref.is_direct() {
                notify(
                    app,
                    "Muse Deck — reconnected",
                    "The route is verified again and account pages are back.",
                );
            }
            *state.public_ip.lock().unwrap() = public_ip;
            if pref.is_direct() {
                set_phase(app, Event::DirectReady);
            } else {
                set_phase(app, Event::Verified);
            }
            set_message(app, None);
            // Flip the forwarder to the verified upstream, make sure the
            // permanent account webviews exist, show the active one, and
            // reload pages that were open on the old route.
            state.forwarder.set_mode(upstream);
            // Lock may have engaged after the check above but before
            // this flip; lock_app sets locked before blocking, so a
            // recheck after the flip closes the race either way.
            if *state.locked.lock().unwrap() {
                state.forwarder.set_mode(Upstream::Blocked);
                hide_account_webviews(app);
                close_auth_popups(app);
                set_phase(app, Event::BeginConnect);
                set_message(
                    app,
                    Some("Locked. Unlock Muse Deck to restore the route.".to_string()),
                );
                emit_state(app);
                return;
            }
            match ensure_account_webviews(app) {
                Ok(existing_labels) => {
                    // Activity: a route change that actually
                    // applied. The startup restore (no previous
                    // kind) and same-kind reconnects are not
                    // changes; detail is the kind label only.
                    {
                        let kind = pref.kind_label();
                        let mut last = state.last_applied_route_kind.lock().unwrap();
                        let changed = last.is_some_and(|prev| prev != kind);
                        *last = Some(kind);
                        drop(last);
                        if changed {
                            record_activity(app, "route-change", None, kind);
                        }
                    }
                    show_active_account_webview(app);
                    // The selected profile decides what Auto isolation
                    // presents (e.g. Asia/Tokyo on a Tokyo VPN). Push
                    // the new config + reload atomically to pages that
                    // were open on the old profile, so no account keeps
                    // reporting the previous timezone; fresh webviews
                    // already embed the current config.
                    refresh_isolation_for(app, true, Some(&existing_labels));
                }
                Err(e) => {
                    // Never leave a half-open state: block again and
                    // surface Retry / Use Direct in the UI.
                    state.forwarder.set_mode(Upstream::Blocked);
                    hide_account_webviews(app);
                    *state.public_ip.lock().unwrap() = None;
                    set_phase(app, Event::Failed);
                    set_message(app, Some(e));
                }
            }
            emit_state(app);
        }
        Err(message) if message == "__superseded__" => {}
        Err(message) => {
            state.forwarder.set_mode(Upstream::Blocked);
            hide_account_webviews(app);
            // A failed auto-reconnect attempt is not the end of the
            // budget: schedule the next attempt (capped) instead of
            // landing in Failed after "attempt 1 of 3".
            if was_reconnecting
                && !pref.is_direct()
                && !*state.locked.lock().unwrap()
                && schedule_auto_reconnect(app, &pref, &message)
            {
                return;
            }
            set_phase(app, Event::Failed);
            set_message(app, Some(message));
            emit_state(app);
        }
    }
}

fn percent_encode(s: &str) -> String {
    let mut out = String::new();
    for byte in s.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(byte as char)
            }
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

fn request_route(app: AppHandle, pref: RoutePref) {
    let state = app.state::<AppState>();
    let generation = state.generation.fetch_add(1, Ordering::SeqCst) + 1;
    // Fail closed immediately, not when the queued apply eventually
    // runs: apply_route is serialized behind any in-flight attempt
    // (tunnel start + probes can take tens of seconds), and until
    // now pages kept loading on the old route after the user had
    // already switched profile/route or deleted the active one.
    if pref.is_direct() {
        set_phase(&app, Event::BeginDirect);
    } else {
        set_phase(&app, Event::BeginConnect);
    }
    state.forwarder.set_mode(Upstream::Blocked);
    hide_account_webviews(&app);
    close_auth_popups(&app);
    emit_state(&app);
    let lock = state.route_lock.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let _guard = lock.lock().unwrap();
        apply_route(&app, pref, generation);
    });
}

// ---------------------------------------------------------------- commands

#[tauri::command]
fn get_snapshot(app: AppHandle) -> Snapshot {
    snapshot(&app)
}

#[tauri::command]
async fn set_route(app: AppHandle, pref: RoutePref) -> Result<Snapshot, String> {
    if let RoutePref::Manual { host, port, .. } = &pref {
        let host = host.trim();
        if host.is_empty() || *port == 0 {
            return Err("Enter the proxy host and port first.".to_string());
        }
        if host.len() > 253
            || !host.chars().all(|c| {
                c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | ':' | '[' | ']')
            })
        {
            return Err(
                "That proxy host does not look valid. Enter a hostname or IP address without spaces or a scheme."
                    .to_string(),
            );
        }
    }
    // A manual route action resets the auto-reconnect budget.
    *app.state::<AppState>().reconnect_attempts.lock().unwrap() = 0;
    request_route(app.clone(), pref);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn retry_route(app: AppHandle) -> Result<Snapshot, String> {
    let pref = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.route.clone()
    };
    *app.state::<AppState>().reconnect_attempts.lock().unwrap() = 0;
    request_route(app.clone(), pref);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn check_ip(app: AppHandle) -> Result<Snapshot, String> {
    let (phase, proxy, generation) = {
        let state = app.state::<AppState>();
        let phase = state.machine.lock().unwrap().phase;
        let proxy = state.forwarder.proxy_url();
        (phase, proxy, state.generation.load(Ordering::SeqCst))
    };
    let app_clone = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let state = app_clone.state::<AppState>();
        // A route change during the probe makes the result stale:
        // writing it would show the old route's IP as current.
        if state.generation.load(Ordering::SeqCst) != generation {
            return;
        }
        // Recheck after the probe too: a route change mid-probe
        // makes the result describe the old route.
        let fresh = |state: &AppState| state.generation.load(Ordering::SeqCst) == generation;
        match phase {
            Phase::Connected => {
                if let Ok(ip) = ip::probe_public_ip(Some(proxy.as_str())) {
                    if fresh(&state) {
                        *state.public_ip.lock().unwrap() = Some(ip);
                    }
                }
            }
            Phase::Off => {
                if let Ok(ip) = ip::probe_public_ip(None) {
                    if fresh(&state) {
                        *state.direct_ip.lock().unwrap() = Some(ip.clone());
                        *state.public_ip.lock().unwrap() = Some(ip);
                    }
                }
            }
            _ => {}
        }
        if state.generation.load(Ordering::SeqCst) == generation {
            emit_state(&app_clone);
        }
    });
    Ok(snapshot(&app))
}

#[tauri::command]
async fn add_account(app: AppHandle, name: String) -> Result<Snapshot, String> {
    let account = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let account = Account {
            id: uuid::Uuid::new_v4().to_string(),
            name: wgconf::sanitize_name(&name, "Account"),
            profile_id: uuid::Uuid::new_v4().to_string(),
            last_url: None,
            email: None,
            email_autofill: true,
            last_active_at: None,
            sleeping: false,
            pinned: false,
            auto_approve: autoapprove::AutoApproveConfig::default(),
            folder_id: None,
            weekly_used_pct: None,
            additional_millions: None,
        };
        store.state.accounts.push(account.clone());
        store.state.active_account_id = Some(account.id.clone());
        store.save_state()?;
        account
    };
    // Create the permanent webview now; it stays hidden while the route
    // is blocked/connecting or a modal is open, and loads through the
    // forwarder once traffic is allowed.
    {
        let accounts = {
            let state = app.state::<AppState>();
            let store = state.store.lock().unwrap();
            store.state.accounts.clone()
        };
        for other in &accounts {
            if other.id != account.id {
                if let Some(webview) = app.get_webview(&account_label(&other.id)) {
                    let _ = webview.hide();
                }
            }
        }
    }
    // The account is already saved; an error here invited a retry
    // that created a duplicate. Toast and hand back real state.
    match create_account_webview(&app, &account) {
        Ok(()) => show_active_account_webview(&app),
        Err(e) => toast(
            &app,
            &format!("Account added, but its page could not open yet: {e}"),
        ),
    }
    record_activity(&app, "account-added", Some(&account.id), "");
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn switch_account(app: AppHandle, account_id: String) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let (accounts, was_sleeping) = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if !store.state.accounts.iter().any(|a| a.id == account_id) {
            return Err("That account no longer exists.".to_string());
        }
        let was_sleeping = store
            .state
            .accounts
            .iter()
            .find(|a| a.id == account_id)
            .map(|a| a.sleeping)
            .unwrap_or(false);
        store.state.active_account_id = Some(account_id.clone());
        if let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id) {
            account.sleeping = false; // switching to it wakes it
            account.last_active_at = Some(
                std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .map(|d| d.as_secs())
                    .unwrap_or(0),
            );
        }
        store.save_state()?;
        (store.state.accounts.clone(), was_sleeping)
    };
    // The permanent webview should already exist; create it if an
    // earlier attempt failed, so switching doubles as a retry.
    if let Some(account) = accounts.iter().find(|a| a.id == account_id) {
        create_account_webview(&app, account)?;
    }
    {
        // Opening the account clears its done badge; waking starts
        // from unknown until the fresh page reports.
        let state = app.state::<AppState>();
        let mut radar = state.agent_radar.lock().unwrap();
        if was_sleeping {
            radar.forget(&account_id);
        } else {
            radar.mark_viewed(&account_id, now_secs());
        }
    }
    if was_sleeping {
        record_activity(&app, "account-wake", Some(&account_id), "");
    }
    show_active_account_webview(&app);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Sleep/wake one account. Sleeping closes its webview so the OS
/// reclaims the memory; the isolated profile with the login session
/// stays on disk, so waking needs no sign-in again. Waking goes
/// through create_account_webview, i.e. the same forwarder route,
/// isolation init script, and fail-closed visibility as any account.
/// Sleeping the active account moves the view to the next awake
/// account when one exists.
#[tauri::command]
async fn set_account_sleeping(
    app: AppHandle,
    account_id: String,
    sleeping: bool,
) -> Result<Snapshot, String> {
    let (account, next_active) = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id) else {
            return Err("That account no longer exists.".to_string());
        };
        account.sleeping = sleeping;
        let account = account.clone();
        let mut next_active = None;
        if sleeping && store.state.active_account_id.as_deref() == Some(account_id.as_str()) {
            let next = store.state.accounts.iter().find(|a| !a.sleeping).cloned();
            if let Some(next) = next {
                store.state.active_account_id = Some(next.id.clone());
                next_active = Some(next);
            }
        }
        store.save_state()?;
        (account, next_active)
    };
    if sleeping {
        app.state::<AppState>()
            .agent_radar
            .lock()
            .unwrap()
            .forget(&account_id);
        forget_auto_approve(&app, &account_id);
        record_activity(&app, "account-sleep", Some(&account_id), "");
        if let Some(webview) = app.get_webview(&account_label(&account_id)) {
            let _ = webview.close();
        }
        if let Some(next) = &next_active {
            if app.get_webview(&account_label(&next.id)).is_none() {
                create_account_webview(&app, next)?;
            }
        }
    } else {
        // Wake = open it: same path as switching to the account.
        return switch_account(app, account_id).await;
    }
    let _ = account;
    show_active_account_webview(&app);
    emit_state(&app);
    Ok(snapshot(&app))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct CleanupReport {
    before_mb: Option<u64>,
    after_mb: Option<u64>,
    slept_accounts: usize,
}

/// Clear Cache Storage on every awake account page. Cookies, local
/// storage and the login session are deliberately untouched.
fn clear_page_caches(app: &AppHandle) {
    let accounts = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.accounts.clone()
    };
    for account in accounts.iter().filter(|a| !a.sleeping) {
        if let Some(webview) = app.get_webview(&account_label(&account.id)) {
            let _ = webview.eval(
                "if (window.caches) { caches.keys().then(function (ks) {                  ks.forEach(function (k) { caches.delete(k); }); }); }",
            );
        }
    }
}

/// Clean up: sleep every non-active awake account (closing its
/// webview frees the renderer), clear page caches, and report the
/// process-tree RSS before/after honestly. The active account and
/// every login session stay exactly as they were.
#[tauri::command]
async fn clean_up(app: AppHandle) -> Result<CleanupReport, String> {
    let before = memory::process_tree_rss_bytes();
    let slept_ids: Vec<String> = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let active = store.state.active_account_id.clone();
        let mut slept = Vec::new();
        for account in store.state.accounts.iter_mut() {
            if !account.sleeping && Some(&account.id) != active.as_ref() {
                account.sleeping = true;
                slept.push(account.id.clone());
            }
        }
        if !slept.is_empty() {
            store.save_state()?;
        }
        slept
    };
    for id in &slept_ids {
        app.state::<AppState>()
            .agent_radar
            .lock()
            .unwrap()
            .forget(id);
        record_activity(&app, "account-sleep", Some(id), "");
        if let Some(webview) = app.get_webview(&account_label(id)) {
            let _ = webview.close();
        }
    }
    clear_page_caches(&app);
    show_active_account_webview(&app);
    emit_state(&app);
    // Give the OS a moment to reclaim renderer processes before
    // measuring, or the after number is meaningless. (Off the
    // async executor: a blocking sleep here stalls other commands.)
    let after = tauri::async_runtime::spawn_blocking(|| {
        std::thread::sleep(std::time::Duration::from_millis(900));
        memory::process_tree_rss_bytes()
    })
    .await
    .map_err(|e| e.to_string())?;
    Ok(CleanupReport {
        before_mb: before.map(|b| b / (1024 * 1024)),
        after_mb: after.map(|b| b / (1024 * 1024)),
        slept_accounts: slept_ids.len(),
    })
}

#[tauri::command]
async fn rename_account(
    app: AppHandle,
    account_id: String,
    name: String,
) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id) else {
        return Err("That account no longer exists.".to_string());
    };
    account.name = wgconf::sanitize_name(&name, "Account");
    store.save_state()?;
    drop(store);
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn delete_account(app: AppHandle, account_id: String) -> Result<Snapshot, String> {
    let (removed, next_active) = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(index) = store.state.accounts.iter().position(|a| a.id == account_id) else {
            return Err("That account no longer exists.".to_string());
        };
        let removed = store.state.accounts.remove(index);
        store
            .state
            .media_permissions
            .retain(|p| p.account_id != account_id);
        // The click log carries card summaries: deleting the
        // account deletes its log entries too.
        store
            .state
            .auto_approve_log
            .retain(|entry| entry.account_id != account_id);
        store.state.forget_account_references(&account_id);
        let _ = store.vault_remove(&cookie::vault_key(&account_id));
        let was_active = store.state.active_account_id.as_deref() == Some(account_id.as_str());
        if was_active {
            // Prefer an awake account; deleting one account must
            // not wake a sleeping one (renderer + page reload the
            // user deliberately avoided).
            store.state.active_account_id = store
                .state
                .accounts
                .iter()
                .find(|a| !a.sleeping)
                .or_else(|| store.state.accounts.first())
                .map(|a| a.id.clone());
        }
        // Only switch when the deleted account was active: switching
        // to the (possibly sleeping) active account woke it.
        let next = if was_active {
            store.state.active_account_id.clone()
        } else {
            None
        };
        store.save_state()?;
        (removed, next)
    };
    if let Some(webview) = app.get_webview(&account_label(&account_id)) {
        let _ = webview.close();
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    let _ = &removed;
    // Delete the isolated browser profile data.
    #[cfg(any(target_os = "windows", target_os = "macos"))]
    {
        let _ = app.remove_profile(profile_bytes(&removed)).await;
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        let state = app.state::<AppState>();
        let dir = {
            let store = state.store.lock().unwrap();
            store.account_data_dir(&account_id)
        };
        let _ = std::fs::remove_dir_all(dir);
    }
    close_auth_popups(&app);
    app.state::<AppState>()
        .agent_radar
        .lock()
        .unwrap()
        .forget(&account_id);
    forget_auto_approve(&app, &account_id);
    record_activity(&app, "account-deleted", Some(&account_id), "");
    if let Some(next) = next_active {
        let sleeping = {
            let state = app.state::<AppState>();
            let store = state.store.lock().unwrap();
            store
                .state
                .accounts
                .iter()
                .find(|a| a.id == next)
                .map(|a| a.sleeping)
                .unwrap_or(false)
        };
        if sleeping {
            hide_account_webviews(&app);
        } else {
            let _ = switch_account(app.clone(), next).await;
        }
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

// ------------------------------------------------------ organize
// Folders group accounts; projects hold saved side chats. Every
// command validates in organize.rs, persists, and returns the
// fresh snapshot. Undo is restore_organize with the previous
// state the shell kept — validated like a backup, never trusted.

fn organize_save(app: &AppHandle) -> Result<Snapshot, String> {
    emit_state(app);
    Ok(snapshot(app))
}

#[tauri::command]
async fn create_folder(app: AppHandle, name: String) -> Result<Snapshot, String> {
    let name = organize::clean_name(&name)?;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if store.state.folders.len() >= organize::MAX_FOLDERS {
            return Err("That is the maximum number of folders.".to_string());
        }
        store.state.folders.push(organize::AccountFolder {
            id: uuid::Uuid::new_v4().to_string(),
            name,
            collapsed: false,
        });
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn rename_folder(
    app: AppHandle,
    folder_id: String,
    name: String,
) -> Result<Snapshot, String> {
    let name = organize::clean_name(&name)?;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(folder) = store.state.folders.iter_mut().find(|f| f.id == folder_id) else {
            return Err("That folder no longer exists.".to_string());
        };
        folder.name = name;
        store.save_state()?;
    }
    organize_save(&app)
}

/// Deleting a folder never deletes its accounts: they return to
/// the ungrouped list. The shell confirms first and offers Undo.
#[tauri::command]
async fn delete_folder(app: AppHandle, folder_id: String) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(index) = store.state.folders.iter().position(|f| f.id == folder_id) else {
            return Err("That folder no longer exists.".to_string());
        };
        store.state.folders.remove(index);
        for account in &mut store.state.accounts {
            if account.folder_id.as_deref() == Some(folder_id.as_str()) {
                account.folder_id = None;
            }
        }
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn set_folder_collapsed(
    app: AppHandle,
    folder_id: String,
    collapsed: bool,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(folder) = store.state.folders.iter_mut().find(|f| f.id == folder_id) else {
            return Err("That folder no longer exists.".to_string());
        };
        folder.collapsed = collapsed;
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn move_folder(
    app: AppHandle,
    folder_id: String,
    to_index: usize,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(from) = store.state.folders.iter().position(|f| f.id == folder_id) else {
            return Err("That folder no longer exists.".to_string());
        };
        organize::reorder(&mut store.state.folders, from, to_index)?;
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn move_account_to_folder(
    app: AppHandle,
    account_id: String,
    folder_id: Option<String>,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if let Some(id) = &folder_id {
            if !store.state.folders.iter().any(|f| &f.id == id) {
                return Err("That folder no longer exists.".to_string());
            }
        }
        let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id) else {
            return Err("That account no longer exists.".to_string());
        };
        account.folder_id = folder_id;
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn create_project(app: AppHandle, name: String) -> Result<Snapshot, String> {
    let name = organize::clean_name(&name)?;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if store.state.projects.len() >= organize::MAX_PROJECTS {
            return Err("That is the maximum number of projects.".to_string());
        }
        store.state.projects.push(organize::Project {
            id: uuid::Uuid::new_v4().to_string(),
            name,
            collapsed: false,
            chats: Vec::new(),
        });
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn rename_project(
    app: AppHandle,
    project_id: String,
    name: String,
) -> Result<Snapshot, String> {
    let name = organize::clean_name(&name)?;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(project) = store.state.projects.iter_mut().find(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        project.name = name;
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn delete_project(app: AppHandle, project_id: String) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(index) = store.state.projects.iter().position(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        store.state.projects.remove(index);
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn set_project_collapsed(
    app: AppHandle,
    project_id: String,
    collapsed: bool,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(project) = store.state.projects.iter_mut().find(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        project.collapsed = collapsed;
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn move_project(
    app: AppHandle,
    project_id: String,
    to_index: usize,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(from) = store.state.projects.iter().position(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        organize::reorder(&mut store.state.projects, from, to_index)?;
        store.save_state()?;
    }
    organize_save(&app)
}

fn check_chat_account(store: &Store, account_id: &str) -> Result<(), String> {
    if account_id.is_empty() || !store.state.accounts.iter().any(|a| a.id == account_id) {
        return Err("Choose an account that still exists for this side chat.".to_string());
    }
    Ok(())
}

#[tauri::command]
async fn add_saved_chat(
    app: AppHandle,
    project_id: String,
    title: String,
    url: String,
    account_id: String,
) -> Result<Snapshot, String> {
    let title = organize::clean_title(&title)?;
    let url = organize::validate_muse_url(&url)?;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        check_chat_account(&store, &account_id)?;
        let Some(project) = store.state.projects.iter_mut().find(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        if project.chats.len() >= organize::MAX_CHATS_PER_PROJECT {
            return Err("That project is full.".to_string());
        }
        project.chats.push(organize::SavedChat {
            id: uuid::Uuid::new_v4().to_string(),
            title,
            url,
            account_id,
        });
        store.save_state()?;
    }
    organize_save(&app)
}

/// Save the active account's current page as a side chat. The
/// link is the account's last muse.ai page (the same value the
/// app reopens on wake); a sign-in page or a never-opened account
/// is an honest error, not a saved login link.
#[tauri::command]
async fn save_current_chat(
    app: AppHandle,
    project_id: String,
    title: String,
) -> Result<Snapshot, String> {
    let title = organize::clean_title(&title)?;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(active_id) = store.state.active_account_id.clone() else {
            return Err("Open an account first, then save its chat.".to_string());
        };
        let Some(account) = store.state.accounts.iter().find(|a| a.id == active_id) else {
            return Err("Open an account first, then save its chat.".to_string());
        };
        if account.sleeping {
            return Err(
                "The active account is sleeping. Wake it and open the chat first.".to_string(),
            );
        }
        let Some(last_url) = account.last_url.clone() else {
            return Err(
                "This account has not opened a Muse page yet. Open the chat first.".to_string(),
            );
        };
        if looks_like_sign_in_url(&last_url) {
            return Err(
                "This account is on a sign-in page. Sign in and open the chat first.".to_string(),
            );
        }
        let url = organize::validate_muse_url(&last_url).map_err(|_| {
            "The current page is not a muse.ai chat page, so it cannot be saved.".to_string()
        })?;
        let Some(project) = store.state.projects.iter_mut().find(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        if project.chats.len() >= organize::MAX_CHATS_PER_PROJECT {
            return Err("That project is full.".to_string());
        }
        project.chats.push(organize::SavedChat {
            id: uuid::Uuid::new_v4().to_string(),
            title,
            url,
            account_id: active_id,
        });
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn update_saved_chat(
    app: AppHandle,
    project_id: String,
    chat_id: String,
    title: String,
    url: String,
    account_id: String,
) -> Result<Snapshot, String> {
    let title = organize::clean_title(&title)?;
    let url = organize::validate_muse_url(&url)?;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        check_chat_account(&store, &account_id)?;
        let Some(project) = store.state.projects.iter_mut().find(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        let Some(chat) = project.chats.iter_mut().find(|c| c.id == chat_id) else {
            return Err("That saved chat no longer exists.".to_string());
        };
        chat.title = title;
        chat.url = url;
        chat.account_id = account_id;
        store.save_state()?;
    }
    organize_save(&app)
}

#[tauri::command]
async fn delete_saved_chat(
    app: AppHandle,
    project_id: String,
    chat_id: String,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(project) = store.state.projects.iter_mut().find(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        let Some(index) = project.chats.iter().position(|c| c.id == chat_id) else {
            return Err("That saved chat no longer exists.".to_string());
        };
        project.chats.remove(index);
        store.save_state()?;
    }
    organize_save(&app)
}

/// Reorder inside one project, or move to another project
/// (to_index clamped to the target's end).
#[tauri::command]
async fn move_saved_chat(
    app: AppHandle,
    from_project_id: String,
    chat_id: String,
    to_project_id: String,
    to_index: usize,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if !store.state.projects.iter().any(|p| p.id == to_project_id) {
            return Err("That project no longer exists.".to_string());
        }
        let Some(from_project) = store
            .state
            .projects
            .iter_mut()
            .find(|p| p.id == from_project_id)
        else {
            return Err("That project no longer exists.".to_string());
        };
        let Some(from) = from_project.chats.iter().position(|c| c.id == chat_id) else {
            return Err("That saved chat no longer exists.".to_string());
        };
        if from_project_id == to_project_id {
            organize::reorder(&mut from_project.chats, from, to_index)?;
        } else {
            let chat = from_project.chats.remove(from);
            let target = store
                .state
                .projects
                .iter_mut()
                .find(|p| p.id == to_project_id)
                .unwrap();
            if target.chats.len() >= organize::MAX_CHATS_PER_PROJECT {
                // Put it back: a failed move must not lose the chat.
                let source = store
                    .state
                    .projects
                    .iter_mut()
                    .find(|p| p.id == from_project_id)
                    .unwrap();
                source.chats.insert(from, chat);
                return Err("That project is full.".to_string());
            }
            let at = to_index.min(target.chats.len());
            target.chats.insert(at, chat);
        }
        store.save_state()?;
    }
    organize_save(&app)
}

/// Open a saved chat in its linked account: wake/switch to that
/// account (same fail-closed route + isolation as any switch),
/// then navigate its own webview. Never the system browser. A
/// missing account is an honest error; the shell offers fix/delete.
#[tauri::command]
async fn open_saved_chat(
    app: AppHandle,
    project_id: String,
    chat_id: String,
) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let (account_id, url) = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        let Some(project) = store.state.projects.iter().find(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        let Some(chat) = project.chats.iter().find(|c| c.id == chat_id) else {
            return Err("That saved chat no longer exists.".to_string());
        };
        if chat.account_id.is_empty()
            || !store.state.accounts.iter().any(|a| a.id == chat.account_id)
        {
            return Err(
                "The account for this saved chat no longer exists. Edit it to choose another account, or delete it."
                    .to_string(),
            );
        }
        // Re-validate at open time: state on disk is not trusted.
        let url = organize::validate_muse_url(&chat.url)?;
        (chat.account_id.clone(), url)
    };
    switch_account(app.clone(), account_id.clone()).await?;
    let parsed = Url::parse(&url).map_err(|e| e.to_string())?;
    match app.get_webview(&account_label(&account_id)) {
        Some(webview) => {
            webview
                .navigate(parsed)
                .map_err(|e| format!("That chat could not be opened: {e}"))?;
        }
        None => {
            return Err(
                "That account's page could not be opened yet. Try opening the account first."
                    .to_string(),
            );
        }
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

/// How long a new-side-chat capture waits for the created chat's
/// URL before giving up honestly. Long enough to sign in, think,
/// and write a first message; the banner counts it down and
/// Cancel ends it sooner.
const NEW_CHAT_TRACKING_SECS: u64 = 10 * 60;
/// After opening the new-chat page (and after a sign-in detour),
/// URLs seen during this settle window join the baseline instead
/// of capturing: /thread/new may redirect to home/the main chat
/// (signed out, or the route changes), and filing that landing
/// page as the new side chat would be a wrong save. The created
/// /thread/<uuid> only appears after the first message, well
/// past this window; if it never appears the capture times out
/// honestly with nothing saved.
const NEW_CHAT_SETTLE: std::time::Duration = std::time::Duration::from_secs(4);

/// End the in-flight capture (only if `id` is still the current
/// one) and tell the shell how it ended.
fn finish_new_side_chat(
    app: &AppHandle,
    id: &str,
    status: &str,
    chat_id: Option<String>,
    message: Option<&str>,
) {
    let tracking = {
        let state = app.state::<AppState>();
        let mut slot = state.new_chat_tracking.lock().unwrap();
        match slot.as_ref() {
            Some(current) if current.id == id => slot.take(),
            _ => None,
        }
    };
    let Some(tracking) = tracking else {
        return; // cancelled or superseded; that path already spoke
    };
    let _ = app.emit(
        "new-side-chat",
        NewChatEvent {
            status: status.to_string(),
            project_id: tracking.project_id.clone(),
            chat_id,
            title: tracking.title.clone(),
            project_name: tracking.project_name.clone(),
            account_name: tracking.account_name.clone(),
            message: message.map(str::to_string),
        },
    );
    emit_state(app);
}

/// Poll the tracked account's webview URL until the created
/// chat's URL appears (stable across two polls), the deadline
/// passes, or the project/account goes away. The capture rule
/// itself is organize::capture_candidate (unit-tested); this
/// loop only owns timing, baseline growth, and persistence.
async fn poll_new_side_chat(app: AppHandle, id: String, mut baseline: Vec<String>) {
    let mut settle_until = std::time::Instant::now() + NEW_CHAT_SETTLE;
    let mut candidate: Option<(String, u32)> = None;
    let mut sign_in_seen = false;
    loop {
        tokio::time::sleep(std::time::Duration::from_millis(800)).await;
        let tracking = {
            let state = app.state::<AppState>();
            let current = state.new_chat_tracking.lock().unwrap().clone();
            current
        };
        let Some(tracking) = tracking.filter(|t| t.id == id) else {
            return; // cancelled / superseded / already finished
        };
        if now_secs() >= tracking.expires_at {
            finish_new_side_chat(&app, &id, "timeout", None, None);
            return;
        }
        // The project or account can be deleted/slept mid-wait;
        // end honestly instead of capturing into nothing.
        let gone = {
            let state = app.state::<AppState>();
            let store = state.store.lock().unwrap();
            if !store
                .state
                .projects
                .iter()
                .any(|p| p.id == tracking.project_id)
            {
                Some("project-gone")
            } else {
                match store
                    .state
                    .accounts
                    .iter()
                    .find(|a| a.id == tracking.account_id)
                {
                    None => Some("account-gone"),
                    Some(account) if account.sleeping => Some("account-sleeping"),
                    Some(_) => None,
                }
            }
        };
        if let Some(code) = gone {
            finish_new_side_chat(&app, &id, "error", None, Some(code));
            return;
        }
        // While locked the page is hidden and unreachable; do
        // not file a capture behind the lock screen. The
        // deadline still runs, so a long lock ends in timeout.
        if *app.state::<AppState>().locked.lock().unwrap() {
            candidate = None;
            continue;
        }
        // Fail-closed route: /thread/new cannot load yet, so
        // keep pushing the settle window out (Android's
        // newChatLoadPending does the same). Otherwise the
        // window expires while blocked and a redirect to the
        // main chat right after unblocking could capture as
        // if it were the created chat. Deadline still runs.
        if !app
            .state::<AppState>()
            .machine
            .lock()
            .unwrap()
            .traffic_allowed()
        {
            candidate = None;
            settle_until = std::time::Instant::now() + NEW_CHAT_SETTLE;
            continue;
        }
        let Some(webview) = app.get_webview(&account_label(&tracking.account_id)) else {
            continue; // still being created; deadline still applies
        };
        let Ok(url) = webview.url() else {
            continue;
        };
        let url = url.to_string();
        if looks_like_sign_in_url(&url) {
            // Sign-in detour: whatever page follows it is the
            // landing page, not the created chat — re-settle.
            sign_in_seen = true;
            candidate = None;
            if !baseline.contains(&url) {
                baseline.push(url);
            }
            settle_until = std::time::Instant::now() + NEW_CHAT_SETTLE;
            continue;
        }
        if sign_in_seen || std::time::Instant::now() < settle_until {
            sign_in_seen = false;
            if !baseline.contains(&url) {
                baseline.push(url);
            }
            continue;
        }
        let Some(found) = organize::capture_candidate(&url, &baseline, test_home_active()) else {
            candidate = None;
            continue;
        };
        // Require the same URL twice in a row: a redirect chain
        // must not file its first hop.
        let stable = match &candidate {
            Some((seen, count)) if *seen == found => *count + 1,
            _ => 1,
        };
        if stable < 2 {
            candidate = Some((found, stable));
            continue;
        }
        // Capture: re-validate and persist exactly like a pasted
        // link. Same URL already in this project = already-saved,
        // never a duplicate.
        let outcome = {
            let state = app.state::<AppState>();
            let mut store = state.store.lock().unwrap();
            match store
                .state
                .projects
                .iter_mut()
                .find(|p| p.id == tracking.project_id)
            {
                None => Err("project-gone"),
                Some(project) => {
                    if let Some(existing) = project.chats.iter().find(|c| c.url == found) {
                        Ok(("already-saved", Some(existing.id.clone())))
                    } else if project.chats.len() >= organize::MAX_CHATS_PER_PROJECT {
                        Err("project-full")
                    } else {
                        let chat_id = uuid::Uuid::new_v4().to_string();
                        project.chats.push(organize::SavedChat {
                            id: chat_id.clone(),
                            title: tracking.title.clone(),
                            url: found,
                            account_id: tracking.account_id.clone(),
                        });
                        match store.save_state() {
                            Ok(()) => Ok(("captured", Some(chat_id))),
                            Err(_) => Err("save-failed"),
                        }
                    }
                }
            }
        };
        match outcome {
            Ok((status, chat_id)) => finish_new_side_chat(&app, &id, status, chat_id, None),
            Err(code) => finish_new_side_chat(&app, &id, "error", None, Some(code)),
        }
        return;
    }
}

/// Start a new side chat for a project: wake/switch to the chosen
/// account, open the muse.ai new-side-chat page (/thread/new —
/// never home, which redirects to the main chat) in its own
/// webview, and track that webview's URL until the created
/// chat's URL (/thread/<uuid>) appears — then file
/// {title, link, account} into the project with no pasting.
/// One capture at a time; Cancel and the 10-minute timeout end
/// it honestly. Fail-closed route rules are untouched: while
/// the route is blocked the page simply does not load, and
/// tracking waits or times out.
#[tauri::command]
async fn start_new_side_chat(
    app: AppHandle,
    project_id: String,
    account_id: String,
    title: String,
) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let title = organize::clean_title(&title)?;
    if app
        .state::<AppState>()
        .new_chat_tracking
        .lock()
        .unwrap()
        .is_some()
    {
        return Err(
            "A new side chat is already being tracked. Cancel it first, or finish it.".to_string(),
        );
    }
    let (project_name, account_name, last_url) = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        check_chat_account(&store, &account_id)?;
        let Some(project) = store.state.projects.iter().find(|p| p.id == project_id) else {
            return Err("That project no longer exists.".to_string());
        };
        if project.chats.len() >= organize::MAX_CHATS_PER_PROJECT {
            return Err("That project is full.".to_string());
        }
        let account = store
            .state
            .accounts
            .iter()
            .find(|a| a.id == account_id)
            .expect("checked above");
        (
            project.name.clone(),
            account.name.clone(),
            account.last_url.clone(),
        )
    };
    // Wake/switch first (same path as opening a saved chat), so
    // the webview exists and the fail-closed visibility applies.
    switch_account(app.clone(), account_id.clone()).await?;
    let Some(webview) = app.get_webview(&account_label(&account_id)) else {
        return Err(
            "That account's page could not be opened yet. Try opening the account first."
                .to_string(),
        );
    };
    // Baseline: the new-chat page itself, home, and where the
    // account was (current webview URL + persisted last_url —
    // either may be its main chat, which must never capture).
    // The settle window in the poll adds wherever it lands.
    let mut baseline = vec![new_side_chat_url(), home_url(), HOME_URL.to_string()];
    if let Ok(url) = webview.url() {
        baseline.push(url.to_string());
    }
    if let Some(last_url) = last_url {
        baseline.push(last_url);
    }
    let id = uuid::Uuid::new_v4().to_string();
    {
        let state = app.state::<AppState>();
        *state.new_chat_tracking.lock().unwrap() = Some(NewChatTracking {
            id: id.clone(),
            project_id,
            account_id,
            title,
            project_name,
            account_name,
            expires_at: now_secs() + NEW_CHAT_TRACKING_SECS,
        });
    }
    let new_chat_page = Url::parse(&new_side_chat_url()).map_err(|e| e.to_string())?;
    if let Err(error) = webview.navigate(new_chat_page) {
        // Nothing to track if the page never opens: clear the
        // slot so the banner cannot claim a dead capture.
        let state = app.state::<AppState>();
        *state.new_chat_tracking.lock().unwrap() = None;
        emit_state(&app);
        return Err(format!("The new-chat page could not be opened: {error}"));
    }
    tauri::async_runtime::spawn(poll_new_side_chat(app.clone(), id, baseline));
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Cancel the in-flight capture. The account page stays where it
/// is; nothing is filed. No event: the shell that asked to
/// cancel shows its own confirmation.
#[tauri::command]
async fn cancel_new_side_chat(app: AppHandle) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        *state.new_chat_tracking.lock().unwrap() = None;
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Undo restore: the shell sends back the organize state from
/// before a delete/move. Validated strictly (like a backup), then
/// references repaired; account membership only for accounts that
/// still exist.
#[tauri::command]
async fn restore_organize(
    app: AppHandle,
    folders: Vec<organize::AccountFolder>,
    projects: Vec<organize::Project>,
    account_folders: Vec<(String, Option<String>)>,
) -> Result<Snapshot, String> {
    organize::validate_strict(&folders, &projects)?;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.state.folders = folders;
        store.state.projects = projects;
        for (account_id, folder_id) in &account_folders {
            if let Some(account) = store
                .state
                .accounts
                .iter_mut()
                .find(|a| &a.id == account_id)
            {
                account.folder_id = folder_id.clone();
            }
        }
        store.state.sanitize_organize();
        store.save_state()?;
    }
    organize_save(&app)
}

/// Hide account webviews while a shell modal is open (they are native
/// views layered above the shell and would cover the modal), restore the
/// active account when it closes.
#[tauri::command]
async fn set_modal_open(app: AppHandle, open: bool) -> Result<(), String> {
    {
        let state = app.state::<AppState>();
        *state.modal_open.lock().unwrap() = open;
    }
    // show_active respects both modal state and route phase.
    show_active_account_webview(&app);
    Ok(())
}

const MAX_CONF_BYTES: usize = 256 * 1024;

/// Read a user-picked text file with a hard cap enforced while
/// reading, not just by a metadata check beforehand: metadata
/// can race a swap/symlink, and a huge file must never be loaded
/// whole just to be rejected for size afterwards. `Ok(None)`
/// means the file is over the cap.
fn read_text_capped(path: &str, max_bytes: usize) -> std::io::Result<Option<String>> {
    use std::io::Read;
    let file = std::fs::File::open(path)?;
    let mut text = String::new();
    file.take(max_bytes as u64 + 1).read_to_string(&mut text)?;
    if text.len() > max_bytes {
        return Ok(None);
    }
    Ok(Some(text))
}

fn config_hash(text: &str) -> String {
    // FNV-1a over the normalized text: duplicate detection only.
    // The config contains a high-entropy private key, so the hash
    // reveals nothing usable.
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in text.replace("\r\n", "\n").trim().bytes() {
        hash ^= byte as u64;
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    format!("{hash:016x}")
}

fn import_profile_inner(
    app: &AppHandle,
    provider: String,
    name: String,
    text: String,
    target_profile_id: Option<String>,
) -> Result<Snapshot, String> {
    if text.len() > MAX_CONF_BYTES {
        return Err(
            "That file is too large to be a WireGuard .conf (limit 256 KB). Pick the config file your provider gave you."
                .to_string(),
        );
    }
    let parsed = wgconf::parse_wireguard_conf(&text).map_err(|e| e.0)?;
    let summary = wgconf::summarize(&parsed);
    let hash = config_hash(&text);
    // Decide what this import lands on:
    // - explicit Re-import target: overwrite that profile in place,
    //   keeping its id (and name unless the user typed a new one);
    // - same config as a profile that needs re-import: heal that
    //   profile instead of refusing as a duplicate;
    // - same config as a healthy profile: refuse as a duplicate;
    // - otherwise: a brand-new profile.
    let heal_target = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        if let Some(target) = &target_profile_id {
            if !store.state.profiles.iter().any(|p| &p.id == target) {
                return Err("That profile no longer exists.".to_string());
            }
        }
        match store
            .state
            .profiles
            .iter()
            .find(|p| p.config_hash.as_deref() == Some(hash.as_str()))
        {
            Some(existing)
                if Some(existing.id.as_str()) != target_profile_id.as_deref()
                    && !store.profile_needs_reimport(&existing.id) =>
            {
                return Err(format!(
                    "This exact config is already imported as \u{201c}{}\u{201d}. Select it in the profile list instead of importing it again.",
                    existing.name
                ));
            }
            Some(existing) if target_profile_id.is_none() => Some(existing.id.clone()),
            Some(existing) => {
                // Same config already belongs to another profile
                // that needs re-import; landing it on the explicit
                // target would duplicate the config across profiles.
                return Err(format!(
                    "This exact config already belongs to \u{201c}{}\u{201d}. Re-import it onto that profile instead.",
                    existing.name
                ));
            }
            None => target_profile_id.clone(),
        }
    };
    let profile_id = heal_target.unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.vault_put(&profile_id, &text)?;
        if let Some(existing) = store.state.profiles.iter_mut().find(|p| p.id == profile_id) {
            existing.provider = wgconf::sanitize_name(&provider, "WireGuard");
            existing.endpoint_host = summary.endpoint_host.clone();
            existing.endpoint_port = summary.endpoint_port;
            existing.config_hash = Some(hash);
            if !name.trim().is_empty() {
                existing.name = wgconf::sanitize_name(&name, "VPN profile");
            }
        } else {
            store.state.profiles.push(VpnProfileMeta {
                id: profile_id.clone(),
                name: wgconf::sanitize_name(&name, "VPN profile"),
                provider: wgconf::sanitize_name(&provider, "WireGuard"),
                endpoint_host: summary.endpoint_host.clone(),
                endpoint_port: summary.endpoint_port,
                config_hash: Some(hash),
            });
        }
        store.state.selected_profile_id = Some(profile_id);
        store.save_state()?;
    }
    record_activity(app, "profile-import", None, "wireguard");
    if !summary.full_tunnel {
        toast(
            app,
            "Note: this config does not route all traffic (AllowedIPs is not 0.0.0.0/0).",
        );
    }
    emit_state(app);
    let route_is_vpn = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        matches!(store.state.route, RoutePref::Vpn)
    };
    if route_is_vpn {
        // The imported profile is now selected; reconnect through it
        // instead of silently staying on the previous tunnel.
        request_route(app.clone(), RoutePref::Vpn);
    } else {
        // Selected profile changed: isolation follows it immediately,
        // VPN off included.
        refresh_isolation(app, true);
    }
    Ok(snapshot(app))
}

#[tauri::command]
async fn import_profile(
    app: AppHandle,
    provider: String,
    name: String,
    path: String,
    profile_id: Option<String>,
) -> Result<Snapshot, String> {
    let text = read_text_capped(&path, MAX_CONF_BYTES)
        .map_err(|e| format!("Could not read that file: {e}"))?
        .ok_or_else(|| {
            "That file is too large to be a WireGuard .conf (limit 256 KB). Pick the config file your provider gave you."
                .to_string()
        })?;
    import_profile_inner(&app, provider, name, text, profile_id)
}

/// Paste fallback for when the native file picker misbehaves. Same strict
/// parser and encrypted storage; the text is never logged.
#[tauri::command]
async fn import_profile_text(
    app: AppHandle,
    provider: String,
    name: String,
    text: String,
    profile_id: Option<String>,
) -> Result<Snapshot, String> {
    if text.trim().is_empty() {
        return Err("Paste the whole .conf contents first.".to_string());
    }
    import_profile_inner(&app, provider, name, text, profile_id)
}

#[tauri::command]
async fn select_profile(app: AppHandle, profile_id: String) -> Result<Snapshot, String> {
    let (route_is_vpn, isolation_changed) = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if !store.state.profiles.iter().any(|p| p.id == profile_id) {
            return Err("That profile no longer exists.".to_string());
        }
        let before = current_effective(&store);
        store.state.selected_profile_id = Some(profile_id);
        store.save_state()?;
        (
            matches!(store.state.route, RoutePref::Vpn),
            effective_values_changed(&before, &current_effective(&store)),
        )
    };
    emit_state(&app);
    // Live config follows the new profile right away; the route
    // reconnect below reloads pages atomically once verified.
    refresh_isolation(&app, false);
    if route_is_vpn {
        // Switching profile while connected must reconnect through
        // the new profile (fail-closed), never silently stay on the
        // old tunnel. The frontend used to be responsible for this;
        // the backend owns it now so no caller can forget.
        request_route(app.clone(), RoutePref::Vpn);
    } else {
        refresh_isolation(&app, isolation_changed);
    }
    Ok(snapshot(&app))
}

#[tauri::command]
async fn rename_profile(
    app: AppHandle,
    profile_id: String,
    name: String,
) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    let before = current_effective(&store);
    let Some(profile) = store.state.profiles.iter_mut().find(|p| p.id == profile_id) else {
        return Err("That profile no longer exists.".to_string());
    };
    profile.name = wgconf::sanitize_name(&name, "VPN profile");
    store.save_state()?;
    let changed = effective_values_changed(&before, &current_effective(&store));
    drop(store);
    emit_state(&app);
    // The profile name drives Auto timezone detection; reload only
    // when detection actually landed somewhere else.
    refresh_isolation(&app, changed);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn delete_profile(app: AppHandle, profile_id: String) -> Result<Snapshot, String> {
    let (reapply_vpn, isolation_changed) = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if !store.state.profiles.iter().any(|p| p.id == profile_id) {
            return Err("That profile no longer exists.".to_string());
        }
        let before = current_effective(&store);
        let was_selected = store.state.selected_profile_id.as_deref() == Some(profile_id.as_str());
        let route_is_vpn = matches!(store.state.route, RoutePref::Vpn);
        store.state.profiles.retain(|p| p.id != profile_id);
        if was_selected {
            store.state.selected_profile_id = store.state.profiles.first().map(|p| p.id.clone());
        }
        store.vault_remove(&profile_id)?;
        store.save_state()?;
        (
            was_selected && route_is_vpn,
            effective_values_changed(&before, &current_effective(&store)),
        )
    };
    emit_state(&app);
    if reapply_vpn {
        // Never keep a tunnel running on a deleted profile.
        request_route(app.clone(), RoutePref::Vpn);
    } else {
        // Selection may have fallen back to another profile (or none
        // -> neutral UTC): pages must follow at once, but only
        // reload when the presented values actually changed.
        refresh_isolation(&app, isolation_changed);
    }
    Ok(snapshot(&app))
}

#[tauri::command]
async fn set_manual_password(app: AppHandle, password: String) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    if password.is_empty() {
        store.vault_remove(MANUAL_PASSWORD_KEY)?;
    } else {
        store.vault_put(MANUAL_PASSWORD_KEY, &password)?;
    }
    drop(store);
    Ok(snapshot(&app))
}

// ------------------------------------------------- alternative routes
// (optional VLESS/VMess + SSH; WireGuard stays the default route)

/// Import a pasted vless:// or vmess:// link. The link text (which
/// contains a UUID credential) goes to the encrypted vault; only
/// non-secret metadata is kept in state and shown in the UI.
#[tauri::command]
async fn import_alt_link(app: AppHandle, name: String, link: String) -> Result<Snapshot, String> {
    let lang = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        ui_lang(&store)
    };
    let parsed = altroute::parse_link(&link, lang)?;
    let hash = config_hash(link.trim());
    let profile_id = uuid::Uuid::new_v4().to_string();
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if let Some(existing) = store
            .state
            .alt_profiles
            .iter()
            .find(|p| p.config_hash.as_deref() == Some(hash.as_str()))
        {
            return Err(if lang == "id" {
                format!(
                    "Link yang sama persis sudah ada sebagai \u{201c}{}\u{201d}. Pakai profil itu saja.",
                    existing.name
                )
            } else {
                format!(
                    "This exact link is already saved as \u{201c}{}\u{201d}. Use that profile instead.",
                    existing.name
                )
            });
        }
        store.vault_put(&profile_id, link.trim())?;
        let fallback = if parsed.name.trim().is_empty() {
            format!("{} {}", parsed.summary(), parsed.host)
        } else {
            parsed.name.clone()
        };
        store.state.alt_profiles.push(AltProfileMeta {
            id: profile_id,
            name: wgconf::sanitize_name(
                if name.trim().is_empty() {
                    &fallback
                } else {
                    &name
                },
                "Route profile",
            ),
            kind: parsed.protocol.clone(),
            host: parsed.host.clone(),
            port: parsed.port,
            summary: parsed.summary(),
            config_hash: Some(hash),
            username: None,
            host_key_fingerprint: None,
        });
        store.save_state()?;
    }
    record_activity(&app, "profile-import", None, &parsed.protocol);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Save an SSH tunnel profile. Password / private-key text goes to
/// the encrypted vault; the key file is read here in Rust so its
/// contents never pass through the frontend.
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct SshProfileInput {
    name: String,
    host: String,
    port: u16,
    username: String,
    password: Option<String>,
    key_path: Option<String>,
    key_passphrase: Option<String>,
}

#[tauri::command]
async fn save_ssh_profile(app: AppHandle, input: SshProfileInput) -> Result<Snapshot, String> {
    let SshProfileInput {
        name,
        host,
        port,
        username,
        password,
        key_path,
        key_passphrase,
    } = input;
    let lang = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        ui_lang(&store)
    };
    sshroute::validate_ssh_fields(&host, port, &username, lang)?;
    let secret = if let Some(path) = key_path.filter(|p| !p.trim().is_empty()) {
        // Capped while reading: an oversized file is rejected
        // without ever being loaded whole.
        let key_text = read_text_capped(&path, 64 * 1024)
            .map_err(|_| {
                if lang == "id" {
                    "File private key itu tidak bisa dibaca. Pilih file private key OpenSSH (bukan .pub).".to_string()
                } else {
                    "That private key file could not be read. Pick the OpenSSH private key (not the .pub file).".to_string()
                }
            })?
            .unwrap_or_default();
        if !key_text.contains("PRIVATE KEY") {
            return Err(if lang == "id" {
                "File itu sepertinya bukan private key SSH. Pilih file private key OpenSSH (bukan .pub).".to_string()
            } else {
                "That file does not look like an SSH private key. Pick the OpenSSH private key (not the .pub file).".to_string()
            });
        }
        sshroute::SshSecret {
            password: None,
            key_text: Some(key_text),
            key_passphrase: key_passphrase.filter(|p| !p.is_empty()),
        }
    } else {
        let password = password.unwrap_or_default();
        if password.is_empty() {
            return Err(if lang == "id" {
                "Isi password SSH, atau pilih file private key.".to_string()
            } else {
                "Enter the SSH password, or pick a private key file.".to_string()
            });
        }
        sshroute::SshSecret {
            password: Some(password),
            key_text: None,
            key_passphrase: None,
        }
    };
    let secret_text = serde_json::to_string(&secret).map_err(|e| e.to_string())?;
    let host = host.trim().to_string();
    let username = username.trim().to_string();
    let profile_id = uuid::Uuid::new_v4().to_string();
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.vault_put(&profile_id, &secret_text)?;
        let display_name = if name.trim().is_empty() {
            format!("SSH {host}")
        } else {
            name.clone()
        };
        store.state.alt_profiles.push(AltProfileMeta {
            id: profile_id,
            name: wgconf::sanitize_name(&display_name, "SSH profile"),
            kind: "ssh".to_string(),
            summary: format!("SSH · {username}@{host}"),
            host,
            port,
            config_hash: None,
            username: Some(username),
            host_key_fingerprint: None,
        });
        store.save_state()?;
    }
    record_activity(&app, "profile-import", None, "ssh");
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn delete_alt_profile(app: AppHandle, profile_id: String) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let reapply = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        // Validate before touching the vault: vault keys share
        // one namespace, so an unchecked id could delete the
        // manual-proxy password, a WireGuard config, or a stored
        // cookie through this command.
        if !store.state.alt_profiles.iter().any(|p| p.id == profile_id) {
            return Err("That route profile no longer exists.".to_string());
        }
        let was_active = store.state.route.alt_profile_id() == Some(profile_id.as_str());
        store.state.alt_profiles.retain(|p| p.id != profile_id);
        store.vault_remove(&profile_id)?;
        if was_active {
            store.state.route = RoutePref::Direct;
        }
        store.save_state()?;
        was_active
    };
    emit_state(&app);
    if reapply {
        // Never keep a tunnel running on a deleted profile.
        request_route(app.clone(), RoutePref::Direct);
    }
    Ok(snapshot(&app))
}

/// Forget the trusted SSH host key (after rebuilding a VPS). The
/// next connection records the new fingerprint trust-on-first-use.
#[tauri::command]
async fn reset_ssh_host_key(app: AppHandle, profile_id: String) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(profile) = store
            .state
            .alt_profiles
            .iter_mut()
            .find(|p| p.id == profile_id && p.kind == "ssh")
        else {
            return Err("That SSH profile no longer exists.".to_string());
        };
        profile.host_key_fingerprint = None;
        store.save_state()?;
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Pick an SSH private key file (path only; contents are read in
/// Rust by save_ssh_profile and never reach the frontend).
#[tauri::command]
async fn pick_ssh_key_file(app: AppHandle) -> Result<Option<String>, String> {
    let (tx, rx) = std::sync::mpsc::channel::<Option<String>>();
    let mut builder = app
        .dialog()
        .file()
        .set_title("Choose the SSH private key file");
    if let Some(window) = app.get_window("main") {
        builder = builder.set_parent(&window);
    }
    builder.pick_file(move |file| {
        let path = file
            .and_then(|f| f.into_path().ok())
            .map(|p| p.to_string_lossy().to_string());
        let _ = tx.send(path);
    });
    tauri::async_runtime::spawn_blocking(move || rx.recv().unwrap_or(None))
        .await
        .map_err(|e| format!("File picker failed: {e}"))
}

// ------------------------------------------------- account e-mail /
// layout / profile-data cleanup

/// Set, pause, or delete an account's sign-in e-mail. Only the
/// e-mail field is ever autofilled; no Muse password is stored.
#[tauri::command]
async fn set_account_email(
    app: AppHandle,
    account_id: String,
    email: Option<String>,
    autofill: bool,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let lang = ui_lang(&store);
        let cleaned = email
            .map(|e| e.trim().to_string())
            .filter(|e| !e.is_empty());
        if let Some(email) = &cleaned {
            if !autofill::valid_email(email) {
                return Err(if lang == "id" {
                    "Alamat email itu sepertinya belum benar. Cek lagi, contoh: nama@example.com."
                        .to_string()
                } else {
                    "That e-mail address does not look right. Check it, e.g. name@example.com."
                        .to_string()
                });
            }
        }
        let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id) else {
            return Err("That account no longer exists.".to_string());
        };
        account.email = cleaned;
        account.email_autofill = autofill;
        store.save_state()?;
    }
    refresh_autofill(&app);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Delete one account's isolated browser profile data (cookies,
/// storage, cache) while keeping the account itself. The account
/// will need to sign in again. Confirmation is the caller's job and
/// must say exactly that.
#[tauri::command]
async fn clear_account_data(app: AppHandle, account_id: String) -> Result<Snapshot, String> {
    let account = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store
            .state
            .accounts
            .iter()
            .find(|a| a.id == account_id)
            .cloned()
            .ok_or_else(|| "That account no longer exists.".to_string())?
    };
    if let Some(webview) = app.get_webview(&account_label(&account_id)) {
        let _ = webview.close();
    }
    close_auth_popups(&app);
    #[cfg(any(target_os = "windows", target_os = "macos"))]
    {
        let _ = app.remove_profile(profile_bytes(&account)).await;
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        let dir = {
            let state = app.state::<AppState>();
            let store = state.store.lock().unwrap();
            store.account_data_dir(&account_id)
        };
        let _ = std::fs::remove_dir_all(dir);
    }
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if let Some(stored) = store.state.accounts.iter_mut().find(|a| a.id == account_id) {
            stored.last_url = None;
        }
        store.save_state()?;
    }
    // Pending cards belonged to the wiped page; the trust config
    // itself is an app setting and stays.
    forget_auto_approve(&app, &account_id);
    // Recreate the permanent webview with a clean profile. It stays
    // hidden while the route is blocked or a modal is open.
    create_account_webview(&app, &account)?;
    show_active_account_webview(&app);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Remember "Skip this version" for the update card. The next newer
/// release is offered again; a manual check always shows its result.
#[tauri::command]
async fn skip_update_version(app: AppHandle, version: String) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.state.skipped_update_version = update::parse_version(&version)
            .map(|_| version.trim().trim_start_matches('v').to_string());
        store.save_state()?;
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Frontend-reported startup/panel failure: persist it to
/// startup-error.txt so the user has a file to attach to a report.
#[tauri::command]
async fn report_startup_error(app: AppHandle, stage: String, error: String) -> Result<(), String> {
    let state = app.state::<AppState>();
    let store = state.store.lock().unwrap();
    let stage: String = stage.chars().take(80).collect();
    let error: String = error.chars().take(500).collect();
    diag::write_startup_error(store.data_dir(), env!("CARGO_PKG_VERSION"), &stage, &error);
    Ok(())
}

// ------------------------------------------------- session cookie
// import (user's own cookie, encrypted, per account)

/// Cookie operations need the account's webview; a sleeping account
/// has none by design. Fail before touching the vault, with the
/// remedy named, instead of storing/removing and then erroring (or
/// claiming removal while the profile cookie survives).
fn ensure_account_awake(app: &AppHandle, account_id: &str) -> Result<(), String> {
    let state = app.state::<AppState>();
    let store = state.store.lock().unwrap();
    match store.state.accounts.iter().find(|a| a.id == account_id) {
        None => Err("That account no longer exists.".to_string()),
        Some(account) if account.sleeping => Err(
            "That account is asleep. Wake it first (click it in the sidebar), then try again."
                .to_string(),
        ),
        Some(_) => Ok(()),
    }
}

fn apply_cookies_to_webview(
    app: &AppHandle,
    account_id: &str,
    cookies: &[cookie::StoredCookie],
) -> Result<(), String> {
    // Re-validate at injection time: stored cookies can arrive via
    // backup import, bypassing the paste parser's muse.ai guard.
    cookie::validate_stored(cookies)?;
    let webview = app.get_webview(&account_label(account_id)).ok_or_else(|| {
        "That account view is not ready yet. Open the account once, then try again.".to_string()
    })?;
    for stored in cookies {
        let cookie =
            tauri::webview::cookie::Cookie::build((stored.name.clone(), stored.value.clone()))
                .domain(stored.domain.clone())
                .path(stored.path.clone())
                .secure(true)
                .http_only(true)
                .same_site(tauri::webview::cookie::SameSite::Lax)
                .build();
        webview
            .set_cookie(cookie)
            .map_err(|e| format!("Could not set the cookie in that account: {e}"))?;
    }
    Ok(())
}

/// Import a pasted Muse session cookie for one account: stored
/// encrypted in the vault, injected into that account's webview
/// only, then the page reloads so the session takes effect.
#[tauri::command]
async fn import_cookie(
    app: AppHandle,
    account_id: String,
    paste: String,
) -> Result<Snapshot, String> {
    ensure_account_awake(&app, &account_id)?;
    let (cookies, lang) = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        (
            cookie::parse_cookie_paste(&paste, ui_lang(&store))?,
            ui_lang(&store),
        )
    };
    let _ = lang;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let text = serde_json::to_string(&cookies).map_err(|e| e.to_string())?;
        store.vault_put(&cookie::vault_key(&account_id), &text)?;
    }
    // Make sure the permanent webview exists before injecting.
    let account = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store
            .state
            .accounts
            .iter()
            .find(|a| a.id == account_id)
            .cloned()
    };
    if let Some(account) = account {
        create_account_webview(&app, &account)?;
    }
    apply_cookies_to_webview(&app, &account_id, &cookies)?;
    if app
        .state::<AppState>()
        .machine
        .lock()
        .unwrap()
        .traffic_allowed()
    {
        if let Some(webview) = app.get_webview(&account_label(&account_id)) {
            let _ = webview.navigate(Url::parse(&home_url()).unwrap());
        }
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Re-apply the stored cookie (e.g. after clearing profile data).
/// Never happens automatically: signing out in the page must stick
/// until the user explicitly re-applies.
#[tauri::command]
async fn apply_stored_cookie(app: AppHandle, account_id: String) -> Result<Snapshot, String> {
    ensure_account_awake(&app, &account_id)?;
    let cookies: Vec<cookie::StoredCookie> = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        match store.vault_get(&cookie::vault_key(&account_id)) {
            Ok(Some(text)) => serde_json::from_str(&text).map_err(|_| {
                "The stored cookie is damaged. Remove it and import again.".to_string()
            })?,
            _ => return Err("No cookie is stored for this account.".to_string()),
        }
    };
    apply_cookies_to_webview(&app, &account_id, &cookies)?;
    if app
        .state::<AppState>()
        .machine
        .lock()
        .unwrap()
        .traffic_allowed()
    {
        if let Some(webview) = app.get_webview(&account_label(&account_id)) {
            let _ = webview.navigate(Url::parse(&home_url()).unwrap());
        }
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Delete the stored cookie copy and the cookies themselves from
/// that account's webview.
#[tauri::command]
async fn remove_stored_cookie(app: AppHandle, account_id: String) -> Result<Snapshot, String> {
    ensure_account_awake(&app, &account_id)?;
    let cookies: Vec<cookie::StoredCookie> = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let cookies = match store.vault_get(&cookie::vault_key(&account_id)) {
            Ok(Some(text)) => serde_json::from_str(&text).unwrap_or_default(),
            _ => Vec::new(),
        };
        store.vault_remove(&cookie::vault_key(&account_id))?;
        cookies
    };
    if let Some(webview) = app.get_webview(&account_label(&account_id)) {
        for stored in &cookies {
            let cookie = tauri::webview::cookie::Cookie::build((stored.name.clone(), ""))
                .domain(stored.domain.clone())
                .path(stored.path.clone())
                .build();
            let _ = webview.delete_cookie(cookie);
        }
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

// ------------------------------------------------- download folder /
// notifications

#[tauri::command]
async fn pick_download_dir(app: AppHandle) -> Result<Option<String>, String> {
    let (tx, rx) = std::sync::mpsc::channel::<Option<String>>();
    let mut builder = app.dialog().file().set_title("Choose the download folder");
    if let Some(window) = app.get_window("main") {
        builder = builder.set_parent(&window);
    }
    builder.pick_folder(move |folder| {
        let path = folder
            .and_then(|f| f.into_path().ok())
            .map(|p| p.to_string_lossy().to_string());
        let _ = tx.send(path);
    });
    tauri::async_runtime::spawn_blocking(move || rx.recv().unwrap_or(None))
        .await
        .map_err(|e| format!("Folder picker failed: {e}"))
}

/// Native save dialog for a room attachment: pick folder + name
/// first. `None` means the user cancelled — the frontend must
/// fetch and write nothing. A picked path is parked under a
/// one-time id (download::park_save_path); the frontend only
/// ever receives the id + display path, never a writable path.
#[tauri::command]
async fn pick_room_save_path(
    app: AppHandle,
    filename: String,
) -> Result<Option<serde_json::Value>, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    // The suggested name comes from a room member: keep only its
    // final component so it cannot steer the dialog elsewhere.
    // Split on both separators: a Windows-style path must not
    // survive as one component on Unix (or vice versa).
    let safe_name = filename
        .rsplit(['/', '\\'])
        .next()
        .map(str::trim)
        .filter(|n| !n.is_empty() && *n != "." && *n != "..")
        .unwrap_or("download")
        .to_string();
    let (tx, rx) = std::sync::mpsc::channel::<Option<std::path::PathBuf>>();
    let mut builder = app
        .dialog()
        .file()
        .set_title("Save attachment")
        .set_file_name(&safe_name);
    if let Some(window) = app.get_window("main") {
        builder = builder.set_parent(&window);
    }
    builder.save_file(move |file| {
        let path = file.and_then(|f| f.into_path().ok());
        let _ = tx.send(path);
    });
    let path = tauri::async_runtime::spawn_blocking(move || rx.recv().unwrap_or(None))
        .await
        .map_err(|e| format!("Save dialog failed: {e}"))?;
    Ok(path.map(|p| {
        let display = p.to_string_lossy().to_string();
        let id = download::park_save_path(p);
        serde_json::json!({ "id": id, "path": display })
    }))
}

/// Roomchat RPC lewat backend untuk server http privat
/// (Tailscale/LAN): CSP WebView hanya mengizinkan https +
/// http localhost, jadi fetch() ke http://100.x.x.x:8787
/// diblokir sebelum keluar. Backend memvalidasi ulang URL
/// dengan aturan yang sama seperti validator UI — https
/// bebas, http hanya host privat/Tailscale/LAN — dan hanya
/// fungsi roomchat_* yang boleh dipanggil.
fn roomchat_http_host_private(host: &str) -> bool {
    let h = host.to_lowercase();
    let h = h.trim_matches(|c| c == '[' || c == ']');
    if h == "localhost" || h == "::1" || h.ends_with(".ts.net")
        || h.ends_with(".local") {
        return true;
    }
    if !h.contains('.') && h.chars().all(|c| c.is_ascii_alphanumeric() || c == '-') {
        return true; // nama mesin LAN/Tailscale
    }
    let parts: Vec<&str> = h.split('.').collect();
    if parts.len() != 4 { return false; }
    let nums: Vec<u16> = match parts.iter().map(|p| p.parse::<u16>()).collect::<Result<Vec<u16>, _>>() {
        Ok(n) if n.iter().all(|n| *n <= 255) => n,
        _ => return false,
    };
    let (a, b) = (nums[0], nums[1]);
    a == 127 || a == 10 || (a == 172 && (16..=31).contains(&b))
        || (a == 192 && b == 168) || (a == 100 && (64..=127).contains(&b))
        || (a == 169 && b == 254)
}

#[tauri::command]
async fn roomchat_rpc(
    url: String,
    anon: String,
    fn_name: String,
    body_json: String,
    timeout_ms: u64,
) -> Result<(u16, String), String> {
    if !fn_name.starts_with("roomchat_")
        || !fn_name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
        return Err("fungsi RPC tidak diizinkan".into());
    }
    let parsed = Url::parse(url.trim_end_matches('/'))
        .map_err(|_| "URL server tidak valid".to_string())?;
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("URL server tidak boleh berisi userinfo".into());
    }
    let host = parsed.host_str().ok_or("URL server tanpa host")?;
    match parsed.scheme() {
        "https" => {}
        "http" if roomchat_http_host_private(host) => {}
        _ => return Err(
            "http polos ke alamat publik ditolak biar token room tidak disadap".into()),
    }
    let endpoint = format!("{}/rest/v1/rpc/{}",
        url.trim_end_matches('/'), fn_name);
    tauri::async_runtime::spawn_blocking(move || {
        let agent = ureq::AgentBuilder::new()
            .timeout(std::time::Duration::from_millis(timeout_ms.clamp(1_000, 180_000)))
            .build();
        let mut req = agent.post(&endpoint)
            .set("apikey", &anon)
            .set("Content-Type", "application/json");
        if !anon.starts_with("sb_") {
            req = req.set("Authorization", &format!("Bearer {anon}"));
        }
        match req.send_string(&body_json) {
            Ok(res) => {
                let code = res.status();
                let text = res.into_string().unwrap_or_default();
                Ok((code, text))
            }
            Err(ureq::Error::Status(code, res)) => {
                Ok((code, res.into_string().unwrap_or_default()))
            }
            Err(e) => Err(e.to_string()),
        }
    }).await.map_err(|e| e.to_string())?
}

/// Write a downloaded room attachment to the path parked by
/// pick_room_save_path. The id is one-time; an unknown or
/// expired id (cancelled dialog, stale click) writes nothing.
#[tauri::command]
async fn write_room_saved_file(
    app: AppHandle,
    id: String,
    data_b64: String,
) -> Result<String, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let path = download::write_parked_save(&id, &data_b64)?;
    Ok(path.to_string_lossy().to_string())
}

#[tauri::command]
async fn set_download_dir(app: AppHandle, path: Option<String>) -> Result<Snapshot, String> {
    // Validate now, not at download time: an unusable folder used
    // to be accepted, shown in settings, then silently bypassed.
    if let Some(path) = path.as_deref().filter(|p| !p.trim().is_empty()) {
        let dir = std::path::Path::new(path);
        std::fs::create_dir_all(dir)
            .map_err(|e| format!("That folder cannot be used for downloads: {e}"))?;
        if !dir.is_dir() {
            return Err("That path is not a folder.".to_string());
        }
    }
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.state.download_dir = path.filter(|p| !p.trim().is_empty());
        store.save_state()?;
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn set_notification_settings(
    app: AppHandle,
    enabled: bool,
    sound: bool,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.state.notifications_enabled = enabled;
        store.state.notification_sound = sound;
        store.save_state()?;
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Frontend-originated app-event notification (update available).
/// Title/body are app strings, never chat content.
#[tauri::command]
async fn send_notification(app: AppHandle, title: String, body: String) -> Result<(), String> {
    let title: String = title.chars().take(80).collect();
    let body: String = body.chars().take(200).collect();
    notify(&app, &title, &body);
    Ok(())
}

#[tauri::command]
async fn set_theme(app: AppHandle, theme: String) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    store.state.theme = match theme.as_str() {
        "light" | "dark" => theme,
        _ => "auto".to_string(),
    };
    store.save_state()?;
    drop(store);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Clamp account-webview bounds inside the window and below/right of
/// the shell chrome. The frontend reports the placeholder rect in CSS
/// pixels; if the shell viewport ever disagrees with the visible
/// window (DPI change, maximize/restore race), an unclamped rect
/// makes the native account view cover the toolbar — nav buttons
/// look dead because clicks land on the page — or extend past the
/// window edge, clipping the Muse composer. Clamping in Rust makes
/// both impossible regardless of what the frontend measured.
fn clamp_bounds(x: f64, y: f64, width: f64, height: f64, inner_w: f64, inner_h: f64) -> Bounds {
    // Non-finite input (a frontend measuring bug) must not poison
    // the stored bounds with NaN for every later show/create.
    let finite = |value: f64, fallback: f64| {
        if value.is_finite() {
            value
        } else {
            fallback
        }
    };
    let (x, y, width, height) = (
        finite(x, SIDEBAR_WIDTH),
        finite(y, TOPBAR_HEIGHT),
        finite(width, 960.0),
        finite(height, 747.0),
    );
    let inner_w = finite(inner_w, 1280.0);
    let inner_h = finite(inner_h, 800.0);
    // x may legitimately be the rail width alone: a collapsed
    // column (wide) or a closed drawer (narrow) leaves only the
    // 44px rail beside the page. The top bar (y) and the status
    // strip (bottom) stay protected, plus the window edges.
    let x = x.clamp(0.0, (inner_w - 50.0).max(0.0));
    let y = y.clamp(TOPBAR_HEIGHT, (inner_h - 50.0).max(TOPBAR_HEIGHT));
    Bounds {
        x,
        y,
        width: width.clamp(50.0, (inner_w - x).max(50.0)),
        height: height.clamp(50.0, (inner_h - y - STATUS_STRIP_HEIGHT).max(50.0)),
    }
}

#[tauri::command]
async fn set_ui_language(app: AppHandle, language: String) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    store.state.ui_language = Some(match language.as_str() {
        "id" => "id".to_string(),
        _ => "en".to_string(),
    });
    store.save_state()?;
    drop(store);
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn set_sidebar_open(app: AppHandle, open: bool) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    store.state.sidebar_open = open;
    store.save_state()?;
    drop(store);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Pin/unpin one account (pinned accounts sort first in the
/// shell; stored order is untouched).
#[tauri::command]
async fn set_account_pinned(
    app: AppHandle,
    account_id: String,
    pinned: bool,
) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    store.state.set_account_pinned(&account_id, pinned)?;
    store.save_state()?;
    drop(store);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Turn auto-approve on/off for one account. Default off.
/// First enable requires `acknowledge_warning` (the shell shows
/// the honest warning first); the backend refuses without it, so
/// no other path can switch clicking on silently.
#[tauri::command]
async fn set_auto_approve(
    app: AppHandle,
    account_id: String,
    enabled: bool,
    acknowledge_warning: bool,
    smart: Option<bool>,
) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id) else {
            return Err("That account no longer exists.".to_string());
        };
        if enabled && !account.auto_approve.warned && !acknowledge_warning {
            return Err("auto-approve-warning-required".to_string());
        }
        if acknowledge_warning {
            account.auto_approve.warned = true;
        }
        account.auto_approve.enabled = enabled;
        if let Some(smart) = smart {
            account.auto_approve.smart = smart && enabled;
        }
        if !enabled {
            account.auto_approve.smart = false;
        }
        store.save_state()?;
    }
    if !enabled {
        forget_auto_approve(&app, &account_id);
    }
    refresh_auto_approve(&app, &account_id);
    if enabled {
        reevaluate_pending_auto_approve(&app, &account_id);
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Add one trust entry (site / category / chat) for an account,
/// e.g. from a decision-inbox card. Waiting cards that just
/// became trusted click immediately; money cards never do.
#[tauri::command]
async fn trust_auto_approve(
    app: AppHandle,
    account_id: String,
    kind: String,
    value: String,
) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let cleaned = autoapprove::sanitize_trust_value(&kind, &value)
        .ok_or_else(|| "That trust value is not valid.".to_string())?;
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id) else {
            return Err("That account no longer exists.".to_string());
        };
        let list = account
            .auto_approve
            .trust_list_mut(&kind)
            .ok_or_else(|| "Unknown trust kind.".to_string())?;
        if !list.contains(&cleaned) {
            if list.len() >= autoapprove::TRUST_CAP {
                return Err("That trust list is full. Remove an entry first.".to_string());
            }
            list.push(cleaned);
        }
        store.save_state()?;
    }
    refresh_auto_approve(&app, &account_id);
    reevaluate_pending_auto_approve(&app, &account_id);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Remove one trust entry for an account.
#[tauri::command]
async fn untrust_auto_approve(
    app: AppHandle,
    account_id: String,
    kind: String,
    value: String,
) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id) else {
            return Err("That account no longer exists.".to_string());
        };
        let list = account
            .auto_approve
            .trust_list_mut(&kind)
            .ok_or_else(|| "Unknown trust kind.".to_string())?;
        list.retain(|entry| entry != &value);
        store.save_state()?;
    }
    refresh_auto_approve(&app, &account_id);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Clear one account's auto-approve click log.
#[tauri::command]
async fn clear_auto_approve_log(app: AppHandle, account_id: String) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store
            .state
            .auto_approve_log
            .retain(|entry| entry.account_id != account_id);
        store.save_state()?;
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn complete_onboarding(app: AppHandle, tour_done: bool) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    store.state.onboarded = Some(true);
    store.state.tour_done = tour_done;
    store.save_state()?;
    drop(store);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Record that the "What's new" tour for `version` was dismissed
/// (Skip or Done), so it never shows again for that version. Only
/// plain dotted versions are accepted; anything else is ignored
/// rather than stored.
#[tauri::command]
async fn mark_whats_new_seen(app: AppHandle, version: String) -> Result<Snapshot, String> {
    let valid = !version.is_empty()
        && version.len() <= 16
        && version
            .split('.')
            .all(|part| !part.is_empty() && part.bytes().all(|b| b.is_ascii_digit()));
    if valid {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.state.whats_new_seen_version = Some(version);
        store.save_state()?;
        drop(store);
        emit_state(&app);
    }
    Ok(snapshot(&app))
}

#[tauri::command]
async fn set_view_bounds(
    app: AppHandle,
    x: f64,
    y: f64,
    width: f64,
    height: f64,
) -> Result<(), String> {
    let (inner_w, inner_h) = app
        .get_window("main")
        .and_then(|w| {
            let size = w.inner_size().ok()?;
            let scale = w.scale_factor().unwrap_or(1.0);
            Some((size.width as f64 / scale, size.height as f64 / scale))
        })
        .unwrap_or((1280.0, 800.0));
    let bounds = clamp_bounds(x, y, width, height, inner_w, inner_h);
    {
        let state = app.state::<AppState>();
        *state.bounds.lock().unwrap() = bounds;
    }
    let active_id = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.active_account_id.clone()
    };
    if let Some(active_id) = active_id {
        if let Some(webview) = app.get_webview(&account_label(&active_id)) {
            let _ = webview.set_position(LogicalPosition::new(bounds.x, bounds.y));
            let _ = webview.set_size(LogicalSize::new(bounds.width, bounds.height));
        }
    }
    Ok(())
}

#[tauri::command]
async fn nav_action(app: AppHandle, action: String) -> Result<(), String> {
    let (active_account, traffic_allowed) = {
        let state = app.state::<AppState>();
        let traffic_allowed =
            state.machine.lock().unwrap().traffic_allowed() && !*state.locked.lock().unwrap();
        let store = state.store.lock().unwrap();
        let active = store
            .state
            .active_account_id
            .as_ref()
            .and_then(|id| store.state.accounts.iter().find(|a| &a.id == id).cloned());
        (active, traffic_allowed)
    };
    let Some(account) = active_account else {
        return Err("No account is selected yet.".to_string());
    };
    if !traffic_allowed {
        return Err(
            "Account pages are blocked until the route is verified. Use Try again or Use Direct."
                .to_string(),
        );
    }
    // Retry creation if the permanent webview is missing, and surface
    // the real error instead of silently doing nothing.
    create_account_webview(&app, &account)?;
    show_active_account_webview(&app);
    let webview = app
        .get_webview(&account_label(&account.id))
        .ok_or_else(|| "The account view is not ready yet. Try again in a moment.".to_string())?;
    match action.as_str() {
        "back" => {
            webview
                .eval("history.back()")
                .map_err(|e| format!("Could not go back: {e}"))?;
        }
        "forward" => {
            webview
                .eval("history.forward()")
                .map_err(|e| format!("Could not go forward: {e}"))?;
        }
        "reload" => {
            // Native reload first. If the webview reports an error,
            // fall back to a JS reload; if that also fails, navigate
            // to the current URL. A reload click must never silently
            // do nothing (field report, Windows v0.1.3) — and the
            // toast makes the action visible even when the SPA
            // restores the same-looking page.
            if webview.reload().is_err() && webview.eval("location.reload()").is_err() {
                let url = webview
                    .url()
                    .unwrap_or_else(|_| Url::parse(&home_url()).unwrap());
                webview
                    .navigate(url)
                    .map_err(|e| format!("Could not reload the account page: {e}"))?;
            }
            toast(&app, "Reloading the account page…");
        }
        "home" => {
            webview
                .navigate(Url::parse(&home_url()).unwrap())
                .map_err(|e| format!("Could not open muse.ai: {e}"))?;
        }
        _ => {}
    }
    Ok(())
}

#[tauri::command]
async fn broadcast_to_account(
    app: AppHandle,
    account_id: String,
    text: String,
) -> Result<(), String> {
    if text.trim().is_empty() {
        return Err("Message is empty.".into());
    }
    let (account, allowed) = {
        let state = app.state::<AppState>();
        let allowed =
            state.machine.lock().unwrap().traffic_allowed() && !*state.locked.lock().unwrap();
        let store = state.store.lock().unwrap();
        (
            store
                .state
                .accounts
                .iter()
                .find(|a| a.id == account_id)
                .cloned(),
            allowed,
        )
    };
    let account = account.ok_or("That account no longer exists.")?;
    if account.sleeping {
        return Err("Account is sleeping.".into());
    }
    if !allowed {
        return Err("Route is blocked (fail-closed).".into());
    }
    create_account_webview(&app, &account)?;
    let webview = app
        .get_webview(&account_label(&account.id))
        .ok_or("Account view not ready.")?;
    webview
        .eval(extras::broadcast_script(&text))
        .map_err(|e| format!("Could not deliver: {e}"))
}

#[tauri::command]
async fn find_in_page(app: AppHandle, query: String) -> Result<(), String> {
    let active = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.active_account_id.clone()
    }
    .ok_or("No account is selected yet.")?;
    let webview = app
        .get_webview(&account_label(&active))
        .ok_or("Account view not ready.")?;
    webview
        .eval(extras::find_script(&query))
        .map_err(|e| format!("Find failed: {e}"))
}

#[tauri::command]
async fn ping_profile(app: AppHandle, profile_id: String) -> Result<u128, String> {
    let profile = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store
            .state
            .profiles
            .iter()
            .find(|p| p.id == profile_id)
            .cloned()
    }
    .ok_or("That profile no longer exists.")?;
    extras::ping_endpoint(&profile.endpoint_host, profile.endpoint_port)
}

#[tauri::command]
async fn set_isolation(
    app: AppHandle,
    settings: isolation::IsolationSettings,
) -> Result<Snapshot, String> {
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.state.isolation = settings.sanitized();
        store.save_state()?;
    }
    // Apply immediately: push the new config into loaded pages and
    // reload so Intl/Date/navigator present the new values.
    refresh_isolation(&app, true);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Record the user's answer to a microphone/camera prompt.
/// `decision`: "once" (memory-only grant for a few minutes, so the
/// retried voice click works), "always", or "block" (both stored).
#[tauri::command]
async fn set_media_permission(
    app: AppHandle,
    account_id: String,
    host: String,
    kind: String,
    decision: String,
) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let host = media::sanitize_host(&host).ok_or("Invalid site host.")?;
    let test_loopback = test_home_active() && matches!(host.as_str(), "127.0.0.1" | "localhost");
    if !media::valid_kind(&kind) || (!media::host_may_prompt(&host) && !test_loopback) {
        return Err("That permission cannot be granted here.".to_string());
    }
    {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        if !store.state.accounts.iter().any(|a| a.id == account_id) {
            return Err("That account no longer exists.".to_string());
        }
    }
    match decision.as_str() {
        "once" => {
            let state = app.state::<AppState>();
            state.media_once.lock().unwrap().insert(
                (account_id.clone(), host.clone(), kind.clone()),
                std::time::Instant::now() + std::time::Duration::from_secs(300),
            );
            // A once grant overrides a stored block for its window;
            // remove the block so the script state matches.
            let mut store = state.store.lock().unwrap();
            if media::lookup(&store.state.media_permissions, &account_id, &host, &kind)
                == Some("block")
            {
                media::remove(
                    &mut store.state.media_permissions,
                    &account_id,
                    &host,
                    &kind,
                );
                store.save_state()?;
            }
        }
        "always" | "block" => {
            let state = app.state::<AppState>();
            let mut store = state.store.lock().unwrap();
            let stored = if decision == "always" {
                "allow"
            } else {
                "block"
            };
            if !media::upsert(
                &mut store.state.media_permissions,
                &account_id,
                &host,
                &kind,
                stored,
            ) {
                return Err("Could not store that permission.".to_string());
            }
            store.save_state()?;
        }
        _ => return Err("Unknown permission decision.".to_string()),
    }
    // Push the new script state (granted/denied/prompt) into pages
    // without reloading: the isolation script reads it live.
    refresh_isolation(&app, false);
    emit_state(&app);
    Ok(snapshot(&app))
}

/// Revoke a stored microphone/camera decision. The account page is
/// reloaded so a live capture track cannot outlive the revocation.
#[tauri::command]
async fn revoke_media_permission(
    app: AppHandle,
    account_id: String,
    host: String,
    kind: String,
) -> Result<Snapshot, String> {
    // Revoking is the safe direction, so it stays available
    // while locked; normalize the host so the once-grant key
    // matches however the caller spelled it.
    let host = media::sanitize_host(&host).unwrap_or(host);
    {
        let state = app.state::<AppState>();
        state
            .media_once
            .lock()
            .unwrap()
            .remove(&(account_id.clone(), host.clone(), kind.clone()));
        let mut store = state.store.lock().unwrap();
        media::remove(
            &mut store.state.media_permissions,
            &account_id,
            &host,
            &kind,
        );
        store.save_state()?;
    }
    refresh_isolation(&app, false);
    if let Some(webview) = app.get_webview(&account_label(&account_id)) {
        let _ = webview.reload();
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn set_zoom(app: AppHandle, zoom: f64) -> Result<Snapshot, String> {
    // NaN survives clamp() and serializes as null, poisoning state.
    let zoom = if zoom.is_finite() {
        zoom.clamp(0.5, 1.5)
    } else {
        1.0
    };
    let accounts = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.state.zoom = zoom;
        store.save_state()?;
        store.state.accounts.clone()
    };
    for account in &accounts {
        if let Some(webview) = app.get_webview(&account_label(&account.id)) {
            let _ = webview.set_zoom(zoom);
        }
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

// ------------------------------------------------- app settings / lock /
// backup / update / leak test commands

fn toggle_vpn(app: &AppHandle) {
    let state = app.state::<AppState>();
    if *state.locked.lock().unwrap() {
        show_main_window(app);
        return;
    }
    let (pref, has_profiles) = {
        let store = state.store.lock().unwrap();
        (store.state.route.clone(), !store.state.profiles.is_empty())
    };
    *state.reconnect_attempts.lock().unwrap() = 0;
    if matches!(pref, RoutePref::Vpn) {
        request_route(app.clone(), RoutePref::Direct);
    } else if has_profiles {
        request_route(app.clone(), RoutePref::Vpn);
    } else {
        show_main_window(app);
        toast(
            app,
            "Import a WireGuard .conf profile first, then turn the VPN on.",
        );
    }
}

fn show_main_window(app: &AppHandle) {
    if let Some(window) = app.get_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}

fn lock_app(app: &AppHandle) {
    let state = app.state::<AppState>();
    let enabled = {
        let store = state.store.lock().unwrap();
        // Enabled without a hash (damaged/imported state) can never
        // be unlocked; do not strand the app in that state.
        store.state.lock_enabled && store.state.lock_hash.is_some()
    };
    if !enabled {
        return;
    }
    *state.locked.lock().unwrap() = true;
    // Account traffic is blocked while locked; the tunnel process
    // may stay up, but nothing flows until unlock re-verifies.
    state.forwarder.set_mode(Upstream::Blocked);
    hide_account_webviews(app);
    close_auth_popups(app);
    emit_state(app);
}

#[tauri::command]
async fn set_app_settings(
    app: AppHandle,
    check_updates: bool,
    close_to_tray: bool,
    hotkey: String,
    auto_lock_minutes: u32,
) -> Result<Snapshot, String> {
    let hotkey = match hotkey.as_str() {
        "ctrl+alt+v" | "ctrl+shift+v" | "alt+v" | "off" => hotkey,
        _ => return Err("Unknown hotkey choice.".to_string()),
    };
    let auto_lock_minutes = match auto_lock_minutes {
        0 | 1 | 5 | 15 | 30 | 60 => auto_lock_minutes,
        _ => return Err("Unknown auto-lock interval.".to_string()),
    };
    // Register first: a conflict must be reported, not silently
    // saved. On failure the previous hotkey is restored —
    // register_hotkeys unregisters everything first, so a failed
    // change used to leave no working hotkey at all.
    let previous_hotkey = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.hotkey.clone()
    };
    if let Err(e) = register_hotkeys(&app, &hotkey) {
        let _ = register_hotkeys(&app, &previous_hotkey);
        return Err(e);
    }
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        store.state.check_updates = check_updates;
        store.state.close_to_tray = close_to_tray;
        store.state.hotkey = hotkey;
        store.state.auto_lock_minutes = auto_lock_minutes;
        store.save_state()?;
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

fn register_hotkeys(app: &AppHandle, hotkey: &str) -> Result<(), String> {
    use tauri_plugin_global_shortcut::GlobalShortcutExt;
    let manager = app.global_shortcut();
    let _ = manager.unregister_all();
    let result = if hotkey != "off" {
        manager.register(hotkey).map_err(|e| {
            format!("Could not register hotkey {hotkey} (already used by another app?): {e}")
        })
    } else {
        Ok(())
    };
    // Lock hotkey is always available when the lock is enabled,
    // even when the main hotkey registration just failed.
    let _ = manager.register("ctrl+alt+l");
    result
}

#[tauri::command]
async fn set_lock_password(
    app: AppHandle,
    new_password: Option<String>,
    current_password: Option<String>,
) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    let mut store = state.store.lock().unwrap();
    if store.state.lock_enabled {
        let current = current_password.unwrap_or_default();
        let hash = store.state.lock_hash.clone().unwrap_or_default();
        if !lock::verify_password(&current, &hash) {
            return Err("Current lock password is wrong.".to_string());
        }
    }
    let disabling = new_password.is_none();
    match new_password {
        Some(password) => {
            store.state.lock_hash = Some(lock::hash_password(&password)?);
            store.state.lock_enabled = true;
        }
        None => {
            store.state.lock_enabled = false;
            store.state.lock_hash = None;
            store.state.auto_lock_minutes = 0;
        }
    }
    store.save_state()?;
    let pref = store.state.route.clone();
    drop(store);
    if disabling && *state.locked.lock().unwrap() {
        // Disabling required the current password above, so it is
        // an authenticated unlock too. Without this the app stayed
        // locked with no hash left to verify against — permanently.
        *state.locked.lock().unwrap() = false;
        *state.last_activity.lock().unwrap() = std::time::Instant::now();
        emit_state(&app);
        request_route(app.clone(), pref);
        return Ok(snapshot(&app));
    }
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn unlock_app(app: AppHandle, password: String) -> Result<Snapshot, String> {
    // One unlock attempt at a time: concurrent calls used to all
    // pass the lockout check before any of them recorded a failure,
    // defeating the escalating delay (and stacking Argon2 work).
    static UNLOCK_IN_PROGRESS: std::sync::atomic::AtomicBool =
        std::sync::atomic::AtomicBool::new(false);
    if UNLOCK_IN_PROGRESS
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return Err("An unlock attempt is already in progress. Wait a moment.".to_string());
    }
    struct Guard;
    impl Drop for Guard {
        fn drop(&mut self) {
            UNLOCK_IN_PROGRESS.store(false, Ordering::SeqCst);
        }
    }
    let _guard = Guard;

    let state = app.state::<AppState>();
    if !*state.locked.lock().unwrap() {
        // Already unlocked (double submit): do not churn the route.
        return Ok(snapshot(&app));
    }
    if let Some(until) = *state.lockout_until.lock().unwrap() {
        if std::time::Instant::now() < until {
            let secs = until.duration_since(std::time::Instant::now()).as_secs() + 1;
            return Err(format!(
                "Too many wrong attempts. Wait {secs}s and try again."
            ));
        }
    }
    let hash = {
        let store = state.store.lock().unwrap();
        store.state.lock_hash.clone().unwrap_or_default()
    };
    // Argon2 is deliberately expensive; keep it off the async
    // executor threads.
    let verified =
        tauri::async_runtime::spawn_blocking(move || lock::verify_password(&password, &hash))
            .await
            .map_err(|e| e.to_string())?;
    if !verified {
        let attempts = {
            let mut guard = state.lock_attempts.lock().unwrap();
            *guard += 1;
            *guard
        };
        let delay = lock::lockout_delay_secs(attempts);
        *state.lockout_until.lock().unwrap() =
            Some(std::time::Instant::now() + std::time::Duration::from_secs(delay));
        return Err(format!("Wrong password. Next try in {delay}s."));
    }
    *state.lock_attempts.lock().unwrap() = 0;
    *state.lockout_until.lock().unwrap() = None;
    *state.locked.lock().unwrap() = false;
    *state.last_activity.lock().unwrap() = std::time::Instant::now();
    let pref = {
        let store = state.store.lock().unwrap();
        store.state.route.clone()
    };
    emit_state(&app);
    // Re-verify the route before account traffic flows again.
    request_route(app.clone(), pref);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn lock_now(app: AppHandle) -> Result<Snapshot, String> {
    lock_app(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn note_activity(app: AppHandle) -> Result<(), String> {
    let state = app.state::<AppState>();
    *state.last_activity.lock().unwrap() = std::time::Instant::now();
    Ok(())
}

/// Forgot the lock password: wipe app data. There is no recovery —
/// VPN profiles and accounts are forgotten and must be re-imported /
/// signed in again. The UI warns loudly before calling this.
#[tauri::command]
async fn reset_app_data(app: AppHandle) -> Result<Snapshot, String> {
    let old_accounts = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.accounts.clone()
    };
    for account in &old_accounts {
        if let Some(webview) = app.get_webview(&account_label(&account.id)) {
            let _ = webview.close();
        }
        #[cfg(any(target_os = "windows", target_os = "macos"))]
        {
            let _ = app.remove_profile(profile_bytes(account)).await;
        }
        #[cfg(not(any(target_os = "windows", target_os = "macos")))]
        {
            let state = app.state::<AppState>();
            let dir = {
                let store = state.store.lock().unwrap();
                store.account_data_dir(&account.id)
            };
            let _ = std::fs::remove_dir_all(dir);
        }
    }
    {
        let state = app.state::<AppState>();
        if let Some(mut tunnel) = state.engine.lock().unwrap().take() {
            tunnel.stop();
        }
        let mut store = state.store.lock().unwrap();
        store.reset()?;
        let account = Account {
            id: uuid::Uuid::new_v4().to_string(),
            name: "Account 1".to_string(),
            profile_id: uuid::Uuid::new_v4().to_string(),
            last_url: None,
            email: None,
            email_autofill: true,
            last_active_at: None,
            sleeping: false,
            pinned: false,
            auto_approve: autoapprove::AutoApproveConfig::default(),
            folder_id: None,
            weekly_used_pct: None,
            additional_millions: None,
        };
        store.state.active_account_id = Some(account.id.clone());
        store.state.accounts.push(account);
        store.save_state()?;
    }
    *app.state::<AppState>().locked.lock().unwrap() = false;
    app.state::<AppState>().agent_radar.lock().unwrap().clear();
    clear_auto_approve_state(&app);
    close_auth_popups(&app);
    // Reset state carries the default hotkey; re-register so the
    // pre-reset shortcut does not keep working until restart.
    {
        let hotkey = {
            let state = app.state::<AppState>();
            let store = state.store.lock().unwrap();
            store.state.hotkey.clone()
        };
        let _ = register_hotkeys(&app, &hotkey);
    }
    emit_state(&app);
    // apply_route creates the fresh account webview once Direct is
    // in place; creating it here would load through the old route.
    request_route(app.clone(), RoutePref::Direct);
    Ok(snapshot(&app))
}

/// Download & install the newest release in-app: verified against
/// the release SHA256SUMS.txt before anything runs, then the
/// platform installer takes over and the app exits so it can be
/// replaced (the helper relaunches Muse Deck afterwards).
#[tauri::command]
async fn install_update(app: AppHandle) -> Result<(), String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    // One install at a time: concurrent clicks used to race two
    // downloads into the same temp file and launch two installers.
    static INSTALL_IN_PROGRESS: std::sync::atomic::AtomicBool =
        std::sync::atomic::AtomicBool::new(false);
    if INSTALL_IN_PROGRESS
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return Err("An update install is already in progress.".to_string());
    }
    struct Guard;
    impl Drop for Guard {
        fn drop(&mut self) {
            INSTALL_IN_PROGRESS.store(false, Ordering::SeqCst);
        }
    }
    let _guard = Guard;
    let package = tauri::async_runtime::spawn_blocking(|| {
        update::download_verified_update(env!("CARGO_PKG_VERSION"))
    })
    .await
    .map_err(|e| e.to_string())??;
    update::launch_installer(&package)?;
    app.exit(0);
    Ok(())
}

#[tauri::command]
async fn check_update(app: AppHandle, manual: bool) -> Result<Option<update::UpdateInfo>, String> {
    let (enabled, skipped) = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        (
            store.state.check_updates,
            store.state.skipped_update_version.clone(),
        )
    };
    if !manual && !enabled {
        return Ok(None);
    }
    let result = tauri::async_runtime::spawn_blocking(|| {
        update::check_for_update(env!("CARGO_PKG_VERSION"))
    })
    .await
    .map_err(|e| e.to_string())?;
    match result {
        Ok(info) => {
            // "Skip this version": automatic checks stay quiet for
            // exactly that release; a manual check still shows it,
            // and any newer release is offered again.
            if let Some(info) = &info {
                if !update::should_offer(&info.latest_version, skipped.as_deref(), manual) {
                    return Ok(None);
                }
                // Log each found version once, not on every
                // startup check. Detail is the version only.
                let already_logged = {
                    let state = app.state::<AppState>();
                    let store = state.store.lock().unwrap();
                    store
                        .state
                        .activity
                        .iter()
                        .rev()
                        .find(|entry| entry.kind == "update-found")
                        .map(|entry| entry.detail == info.latest_version)
                        .unwrap_or(false)
                };
                if !already_logged {
                    record_activity(&app, "update-found", None, &info.latest_version);
                    emit_state(&app);
                }
            }
            Ok(info)
        }
        Err(e) => {
            if manual {
                Err(e)
            } else {
                Ok(None) // silent on startup
            }
        }
    }
}

#[tauri::command]
async fn open_leak_test(app: AppHandle) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
    if *state.locked.lock().unwrap() {
        return Err("Unlock Muse Deck first.".to_string());
    }
    let phase = state.machine.lock().unwrap().phase;
    if !matches!(phase, Phase::Off | Phase::Connected) {
        return Err(
            "The route is blocked right now, so the leak test page cannot load either (fail-closed). Connect or switch to Direct first."
                .to_string(),
        );
    }
    let (route_kind, direct_ip, expected_tz, active_id) = {
        let store = state.store.lock().unwrap();
        let eff = current_effective(&store);
        (
            match store.state.route.kind_label() {
                "manual" => "manual proxy",
                "xray" => "VLESS/VMess",
                "ssh" => "SSH tunnel",
                other => other,
            },
            state.direct_ip.lock().unwrap().clone().unwrap_or_default(),
            eff.timezone.unwrap_or_default(),
            store.state.active_account_id.clone(),
        )
    };
    let Some(active_id) = active_id else {
        return Err("No account is selected yet.".to_string());
    };
    let account = {
        let store = state.store.lock().unwrap();
        store
            .state
            .accounts
            .iter()
            .find(|a| a.id == active_id)
            .cloned()
    };
    if let Some(account) = account {
        if account.sleeping {
            // The leak test runs in the active account page; wake
            // it explicitly instead of failing on a missing webview.
            switch_account(app.clone(), account.id.clone()).await?;
        } else {
            create_account_webview(&app, &account)?;
        }
    }
    show_active_account_webview(&app);
    let url = format!(
        "http://127.0.0.1:{}/leak?route={}&directIp={}&expectedTz={}",
        state.leak_port,
        percent_encode(route_kind),
        percent_encode(&direct_ip),
        percent_encode(&expected_tz)
    );
    let webview = app
        .get_webview(&account_label(&active_id))
        .ok_or_else(|| "The account view is not ready yet.".to_string())?;
    webview
        .navigate(Url::parse(&url).map_err(|e| e.to_string())?)
        .map_err(|e| format!("Could not open the leak test: {e}"))?;
    // The isolation config lives in per-origin localStorage, and the
    // leak page is a fresh loopback origin that has never received it.
    // Push the current config into the page and reload once so the
    // values it measures are the ones muse.ai would see.
    {
        let app_thread = app.clone();
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(1200));
            let state = app_thread.state::<AppState>();
            if *state.locked.lock().unwrap() {
                return;
            }
            let script = {
                let store = state.store.lock().unwrap();
                isolation::update_script(&current_effective_for(&store, &active_id))
            };
            if let Some(webview) = app_thread.get_webview(&account_label(&active_id)) {
                let on_leak_page = webview.url().map(|u| u.path() == "/leak").unwrap_or(false);
                if on_leak_page {
                    let _ = webview.eval(&script);
                    let _ = webview.reload();
                }
            }
        });
    }
    toast(
        &app,
        "Leak test opened in the account pane. Use Back to return to Muse.",
    );
    Ok(snapshot(&app))
}

#[tauri::command]
async fn export_backup(app: AppHandle, password: String) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let (payload, skipped) = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        let (entries, skipped) = store.export_vault_entries();
        let mut state_copy = store.state.clone();
        // Never export the lock hash: a backup must not become a way
        // to carry (or crack offline) the app-lock credential.
        state_copy.lock_enabled = false;
        state_copy.lock_hash = None;
        (
            backup::BackupPayload {
                state: state_copy,
                vault_entries: entries,
            },
            skipped,
        )
    };
    let text = backup::encrypt_backup(&payload, &password)?;
    let (tx, rx) = std::sync::mpsc::channel::<Option<String>>();
    let mut builder = app
        .dialog()
        .file()
        .set_title("Save encrypted Muse Deck backup")
        .set_file_name("muse-deck-backup.json")
        .add_filter("Muse Deck backup", &["json"]);
    if let Some(window) = app.get_window("main") {
        builder = builder.set_parent(&window);
    }
    builder.save_file(move |file| {
        let path = file
            .and_then(|f| f.into_path().ok())
            .map(|p| p.to_string_lossy().to_string());
        let _ = tx.send(path);
    });
    let path = tauri::async_runtime::spawn_blocking(move || rx.recv().unwrap_or(None))
        .await
        .map_err(|e| e.to_string())?;
    let Some(path) = path else {
        return Err("Export cancelled.".to_string());
    };
    std::fs::write(&path, text).map_err(|e| format!("Could not write the backup: {e}"))?;
    if skipped > 0 {
        toast(
            &app,
            &format!("Backup saved. Note: {skipped} stored item(s) could not be decrypted and were left out (re-import them first)."),
        );
    } else {
        toast(
            &app,
            "Encrypted backup saved. Muse sign-in sessions are not included.",
        );
    }
    Ok(snapshot(&app))
}

/// Pick a backup file, read it (20 MB cap, same as Android) and
/// sniff its envelope. Returns (file name, text, kind); None when
/// the user cancels. Format errors are Indonesian and raised
/// BEFORE any password is asked.
async fn pick_backup_text(
    app: &AppHandle,
) -> Result<Option<(String, String, backup::BackupKind)>, String> {
    let (tx, rx) = std::sync::mpsc::channel::<Option<String>>();
    let mut builder = app
        .dialog()
        .file()
        .set_title("Pilih file backup Tim Drama Muse")
        .add_filter("Backup Tim Drama Muse", &["json"]);
    if let Some(window) = app.get_window("main") {
        builder = builder.set_parent(&window);
    }
    builder.pick_file(move |file| {
        let path = file
            .and_then(|f| f.into_path().ok())
            .map(|p| p.to_string_lossy().to_string());
        let _ = tx.send(path);
    });
    let path = tauri::async_runtime::spawn_blocking(move || rx.recv().unwrap_or(None))
        .await
        .map_err(|e| e.to_string())?;
    let Some(path) = path else {
        return Ok(None);
    };
    let name = std::path::Path::new(&path)
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_else(|| "backup.json".to_string());
    let text = read_text_capped(&path, 20 * 1024 * 1024)
        .map_err(|e| format!("File tidak bisa dibaca: {e}"))?
        .ok_or_else(|| {
            "File ini terlalu besar untuk backup Tim Drama Muse. Tidak ada yang diubah."
                .to_string()
        })?;
    let kind = backup::detect_backup_kind(&text)?;
    Ok(Some((name, text, kind)))
}

/// Step 1 of the unified import: pick + validate the file first.
/// The UI asks for the password only after this succeeds, so a
/// wrong-format file never looks like a wrong password.
#[tauri::command]
async fn pick_backup_file(app: AppHandle) -> Result<Option<serde_json::Value>, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Aplikasi terkunci.".to_string());
    }
    let Some((name, text, kind)) = pick_backup_text(&app).await? else {
        return Ok(None);
    };
    *app.state::<AppState>().pending_backup.lock().unwrap() = Some((kind, text, name.clone()));
    Ok(Some(serde_json::json!({
        "kind": kind.as_str(),
        "label": kind.label_id(),
        "fileName": name,
    })))
}

/// Step 2: decrypt the picked backup with its password and apply
/// it, whichever envelope it carries. Returns {kind, ...summary};
/// Tim Drama summaries carry drama/roomchat for the frontend to
/// seed, desktop summaries are just {kind:"desktop"} (the
/// frontend re-reads the snapshot).
#[tauri::command]
async fn import_picked_backup(
    app: AppHandle,
    password: String,
) -> Result<serde_json::Value, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Aplikasi terkunci.".to_string());
    }
    if password.is_empty() {
        return Err("Kata sandi backup belum diisi.".to_string());
    }
    // Clone, don't take: a wrong password must be retryable in
    // the same dialog without re-picking the file. Cleared only
    // after a successful import.
    let pending = app
        .state::<AppState>()
        .pending_backup
        .lock()
        .unwrap()
        .clone();
    let Some((kind, text, _name)) = pending else {
        return Err("Belum ada file backup dipilih. Pilih file dulu.".to_string());
    };
    let result = match kind {
        backup::BackupKind::TimDrama => {
            let mut summary = apply_timdrama_backup(&app, &text, &password)?;
            if let Some(obj) = summary.as_object_mut() {
                obj.insert("kind".to_string(), serde_json::json!("timdrama"));
            }
            summary
        }
        backup::BackupKind::Desktop => {
            apply_desktop_backup(&app, &text, &password)?;
            serde_json::json!({ "kind": "desktop" })
        }
    };
    *app.state::<AppState>().pending_backup.lock().unwrap() = None;
    Ok(result)
}

#[tauri::command]
async fn import_backup(app: AppHandle, password: String) -> Result<Snapshot, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let Some((_name, text, kind)) = pick_backup_text(&app).await? else {
        return Err("Impor dibatalkan.".to_string());
    };
    if kind != backup::BackupKind::Desktop {
        return Err("File ini backup Tim Drama; impor lewat menu Impor Backup.".to_string());
    }
    apply_desktop_backup(&app, &text, &password)
}

/// Decrypt + apply a desktop Argon2 backup (format PC lama).
fn apply_desktop_backup(
    app: &AppHandle,
    text: &str,
    password: &str,
) -> Result<Snapshot, String> {
    let mut payload = backup::decrypt_backup(text, password)?;
    backup::validate_payload(&mut payload)?;
    // Validate every profile config before touching current data.
    for profile in &payload.state.profiles {
        let Some(conf) = payload.vault_entries.get(&profile.id) else {
            return Err(format!(
                "Backup is incomplete: profile \u{201c}{}\u{201d} has no stored config. Nothing was changed.",
                profile.name
            ));
        };
        wgconf::parse_wireguard_conf(conf).map_err(|e| {
            format!(
                "Backup profile \u{201c}{}\u{201d} is invalid: {}. Nothing was changed.",
                profile.name, e.0
            )
        })?;
    }
    for profile in &payload.state.alt_profiles {
        let Some(secret) = payload.vault_entries.get(&profile.id) else {
            return Err(format!(
                "Backup is incomplete: profile \u{201c}{}\u{201d} has no stored login. Nothing was changed.",
                profile.name
            ));
        };
        let valid = if profile.kind == "ssh" {
            serde_json::from_str::<sshroute::SshSecret>(secret).is_ok()
        } else {
            altroute::parse_link(secret, "en").is_ok()
        };
        if !valid {
            return Err(format!(
                "Backup profile \u{201c}{}\u{201d} is invalid. Nothing was changed.",
                profile.name
            ));
        }
    }
    let old_accounts = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.accounts.clone()
    };
    let imported_route = payload.state.route.clone();
    {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        // Keep this machine's lock settings; the backup carries none.
        let lock_enabled = store.state.lock_enabled;
        let lock_hash = store.state.lock_hash.clone();
        let auto_lock = store.state.auto_lock_minutes;
        store.state = payload.state;
        if store.state.accounts.is_empty() {
            // Same as first run / reset: never land on a zero-account
            // app with a permanent "Preparing…" placeholder.
            let account = Account {
                id: uuid::Uuid::new_v4().to_string(),
                name: "Account 1".to_string(),
                profile_id: uuid::Uuid::new_v4().to_string(),
                last_url: None,
                email: None,
                email_autofill: true,
                last_active_at: None,
                sleeping: false,
                pinned: false,
                auto_approve: autoapprove::AutoApproveConfig::default(),
                folder_id: None,
                weekly_used_pct: None,
                additional_millions: None,
            };
            store.state.active_account_id = Some(account.id.clone());
            store.state.accounts.push(account);
        }
        store.state.lock_enabled = lock_enabled;
        store.state.lock_hash = lock_hash;
        store.state.auto_lock_minutes = auto_lock;
        store.replace_vault_entries(&payload.vault_entries)?;
        store.save_state()?;
    }
    app.state::<AppState>().agent_radar.lock().unwrap().clear();
    clear_auto_approve_state(app);
    // Imported auto-approve arrives switched off (backup.rs);
    // push the flag so existing pages stop reporting at once.
    for account in &old_accounts {
        refresh_auto_approve(app, &account.id);
    }
    // Close webviews of accounts that no longer exist, create the rest.
    let new_ids: Vec<String> = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.accounts.iter().map(|a| a.id.clone()).collect()
    };
    for account in &old_accounts {
        if !new_ids.contains(&account.id) {
            if let Some(webview) = app.get_webview(&account_label(&account.id)) {
                let _ = webview.close();
            }
        }
    }
    close_auth_popups(app);
    // Imported hotkey/zoom must take effect now, not at next restart:
    // existing webviews keep their old zoom and the OS keeps the old
    // shortcut registration otherwise.
    {
        let (hotkey, zoom, accounts) = {
            let state = app.state::<AppState>();
            let store = state.store.lock().unwrap();
            (
                store.state.hotkey.clone(),
                store.state.zoom,
                store.state.accounts.clone(),
            )
        };
        if let Err(e) = register_hotkeys(app, &hotkey) {
            toast(app, &e);
        }
        for account in &accounts {
            if let Some(webview) = app.get_webview(&account_label(&account.id)) {
                let _ = webview.set_zoom(zoom);
            }
        }
    }
    emit_state(app);
    toast(
        app,
        "Backup imported. Muse sign-in sessions are not part of a backup, so sign in again on each account.",
    );
    // Route first (request_route blocks immediately and apply_route
    // creates webviews only after verification): creating account
    // webviews before this used to load them on the *previous*
    // route, e.g. direct, while the imported route was a VPN.
    request_route(app.clone(), imported_route);
    Ok(snapshot(app))
}

// ------------------------------------------------- Tim Drama (Android)
// backup import/export. The envelope + payload mapping live in
// backup.rs; these commands are dialog + vault + webview wiring.
// Drama/roomchat come back to the frontend (it seeds localStorage)
// and are never persisted into plaintext state.json; VPN confs and
// cookies go straight to the encrypted vault, never the frontend.

/// Import a Tim Drama Muse backup (Android format). Replaces
/// accounts, folders/projects, WireGuard profiles and stored
/// cookies with the backup's, like Android restore and the desktop
/// backup import. Desktop-only data the Android format cannot
/// carry (alt-route profiles, manual proxy password, other
/// settings) is preserved. Returns a summary the frontend uses to
/// seed drama/roomchat localStorage:
/// {accounts, profiles, rooms, skippedAccounts, skippedProfiles,
///  cookiesApplied:[names], cookiesStored:[names],
///  cookiesFailed:[names], cookieAccounts:[{id,name,status}],
///  drama:{...}, roomchat:{url,anon,draft,aiActivated,roomsJson}}
/// status is "applied" (injected into the live webview now) or
/// "stored" (in the vault; apply_stored_cookie after opening the
/// account injects it).
#[tauri::command]
async fn import_timdrama_backup(
    app: AppHandle,
    password: String,
) -> Result<serde_json::Value, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let Some((_name, text, kind)) = pick_backup_text(&app).await? else {
        return Err("Impor dibatalkan.".to_string());
    };
    if kind != backup::BackupKind::TimDrama {
        return Err("File ini backup format PC lama; impor lewat menu Impor Backup.".to_string());
    }
    apply_timdrama_backup(&app, &text, &password)
}

/// Decrypt + apply a Tim Drama backup (format sekarang, HP + PC).
fn apply_timdrama_backup(
    app: &AppHandle,
    text: &str,
    password: &str,
) -> Result<serde_json::Value, String> {
    let payload = backup::decrypt_timdrama_backup(text, password)?;
    let (existing_accounts, existing_vault_ids) = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        let accounts = store
            .state
            .accounts
            .iter()
            .map(|a| (a.id.clone(), a.profile_id.clone()))
            .collect::<Vec<_>>();
        let mut vault_ids: std::collections::HashSet<String> = store
            .state
            .alt_profiles
            .iter()
            .map(|p| p.id.clone())
            .collect();
        vault_ids.insert(MANUAL_PASSWORD_KEY.to_string());
        (accounts, vault_ids)
    };
    // Everything is parsed/validated before live data is touched.
    let import = backup::parse_timdrama_payload(&payload, &existing_accounts, &existing_vault_ids)?;
    if import.accounts.is_empty() {
        return Err("That backup contains no usable accounts. Nothing was changed.".to_string());
    }
    let old_accounts = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.accounts.clone()
    };
    let route = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        // Preserve desktop-only vault entries (alt routes, manual
        // proxy password); old WireGuard confs and cookies are
        // replaced by the backup's.
        let (entries, _skipped) = store.export_vault_entries();
        let mut new_entries: std::collections::BTreeMap<String, String> = entries
            .into_iter()
            .filter(|(key, _)| existing_vault_ids.contains(key))
            .collect();
        for (profile_id, conf) in &import.profile_confs {
            new_entries.insert(profile_id.clone(), conf.clone());
        }
        for (account_id, _name, cookies) in &import.cookies {
            let text = serde_json::to_string(cookies).map_err(|e| e.to_string())?;
            new_entries.insert(cookie::vault_key(account_id), text);
        }
        store.replace_vault_entries(&new_entries)?;
        store.state.accounts = import.accounts.clone();
        store.state.active_account_id = import.active_account_id.clone();
        store.state.folders = import.folders;
        store.state.projects = import.projects;
        store.state.profiles = import.profiles;
        store.state.selected_profile_id = import.selected_profile_id.clone();
        if let Some(lang) = &import.ui_language {
            store.state.ui_language = Some(lang.clone());
        }
        store.state.sanitize_organize();
        let account_ids: std::collections::HashSet<String> =
            store.state.accounts.iter().map(|a| a.id.clone()).collect();
        store
            .state
            .media_permissions
            .retain(|perm| account_ids.contains(perm.account_id.as_str()));
        store
            .state
            .auto_approve_log
            .retain(|entry| account_ids.contains(entry.account_id.as_str()));
        // A VPN route with no imported profile cannot connect;
        // fall back to Direct instead of fail-closed forever.
        if matches!(store.state.route, RoutePref::Vpn) && store.state.profiles.is_empty() {
            store.state.route = RoutePref::Direct;
        }
        store.save_state()?;
        store.state.route.clone()
    };
    app.state::<AppState>().agent_radar.lock().unwrap().clear();
    clear_auto_approve_state(app);
    for account in &old_accounts {
        refresh_auto_approve(app, &account.id);
    }
    let new_ids: Vec<String> = import.accounts.iter().map(|a| a.id.clone()).collect();
    for account in &old_accounts {
        if !new_ids.contains(&account.id) {
            if let Some(webview) = app.get_webview(&account_label(&account.id)) {
                let _ = webview.close();
            }
        }
    }
    close_auth_popups(app);
    // Inject cookies into webviews that already exist (same account
    // was open before the import). New accounts have no webview
    // yet and creating one here would load it before the route is
    // re-verified; their cookies stay in the vault for
    // apply_stored_cookie once the account is opened. Nothing is
    // navigated: the route re-check below decides what loads.
    let mut cookies_applied: Vec<String> = Vec::new();
    let mut cookies_stored: Vec<String> = Vec::new();
    let mut cookie_accounts: Vec<serde_json::Value> = Vec::new();
    for (account_id, name, cookies) in &import.cookies {
        let sleeping = import
            .accounts
            .iter()
            .find(|a| &a.id == account_id)
            .map(|a| a.sleeping)
            .unwrap_or(true);
        let applied = !sleeping
            && app.get_webview(&account_label(account_id)).is_some()
            && apply_cookies_to_webview(app, account_id, cookies).is_ok();
        if applied {
            cookies_applied.push(name.clone());
        } else {
            cookies_stored.push(name.clone());
        }
        cookie_accounts.push(serde_json::json!({
            "id": account_id,
            "name": name,
            "status": if applied { "applied" } else { "stored" },
        }));
    }
    emit_state(app);
    toast(
        app,
        &format!(
            "Tim Drama backup imported: {} account(s), {} room(s).",
            import.accounts.len(),
            import.rooms
        ),
    );
    // Selected profile may have changed: re-verify the route
    // fail-closed before any page loads on it (same as backup
    // import). Direct stays direct.
    request_route(app.clone(), route);
    Ok(serde_json::json!({
        "accounts": import.accounts.len(),
        "profiles": import.profile_confs.len(),
        "rooms": import.rooms,
        "skippedAccounts": import.skipped_accounts,
        "skippedProfiles": import.skipped_profiles,
        "cookiesApplied": cookies_applied,
        "cookiesStored": cookies_stored,
        "cookiesFailed": import.cookies_failed,
        "cookieAccounts": cookie_accounts,
        "drama": import.drama,
        "roomchat": import.roomchat,
    }))
}

/// Export a Tim Drama Muse backup (Android format) the phone can
/// restore. The frontend passes the drama prefs + roomchat store
/// it holds in localStorage; accounts, VPN confs and stored
/// cookies are read here from state/vault plus the live muse.ai
/// session cookies of awake accounts (merged over stored, like
/// Android) and never pass through the frontend. Returns {saved,
/// accounts, profiles, cookies, liveCookieAccounts, rooms,
/// skippedProfiles, skippedCookies}.
#[tauri::command]
async fn export_timdrama_backup(
    app: AppHandle,
    password: String,
    drama: serde_json::Value,
    roomchat: serde_json::Value,
) -> Result<serde_json::Value, String> {
    if *app.state::<AppState>().locked.lock().unwrap() {
        return Err("Muse Deck is locked.".to_string());
    }
    let (state_copy, confs, mut account_cookies, awake_ids, skipped_profiles, skipped_cookies) = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        let mut confs: Vec<(String, String)> = Vec::new();
        let mut skipped_profiles = 0usize;
        for meta in &store.state.profiles {
            match store.vault_get(&meta.id) {
                Ok(Some(conf)) => confs.push((meta.id.clone(), conf)),
                // Undecryptable/missing conf: leave that profile
                // out of vpnProfiles rather than exporting a
                // broken entry Android would skip anyway.
                _ => skipped_profiles += 1,
            }
        }
        let mut account_cookies: Vec<(String, Vec<cookie::StoredCookie>)> = Vec::new();
        let mut skipped_cookies = 0usize;
        for account in &store.state.accounts {
            match store.vault_get(&cookie::vault_key(&account.id)) {
                Ok(Some(text)) => {
                    let parsed = serde_json::from_str::<Vec<cookie::StoredCookie>>(&text)
                        .map_err(|_| ())
                        .and_then(|list| {
                            cookie::validate_stored(&list)
                                .map(|()| list)
                                .map_err(|_| ())
                        });
                    match parsed {
                        Ok(list) => account_cookies.push((account.id.clone(), list)),
                        Err(()) => skipped_cookies += 1,
                    }
                }
                Ok(None) => {}
                Err(_) => skipped_cookies += 1,
            }
        }
        let awake_ids: Vec<String> = store
            .state
            .accounts
            .iter()
            .filter(|a| !a.sleeping)
            .map(|a| a.id.clone())
            .collect();
        (
            store.state.clone(),
            confs,
            account_cookies,
            awake_ids,
            skipped_profiles,
            skipped_cookies,
        )
    };
    // Live session cookies for awake accounts, merged over the
    // stored ones (Android exports live + stored the same way).
    // cookies_for_url is scoped to muse.ai and every candidate is
    // re-validated muse.ai-only before it can enter the file; the
    // values never reach the frontend. Reading cookies can block
    // (WebView2 deadlock note in Tauri docs), so it runs on a
    // blocking thread, never in this async command body. A failed
    // read for one account just leaves its stored cookies.
    let live_webviews: Vec<(String, tauri::Webview)> = awake_ids
        .iter()
        .filter_map(|id| app.get_webview(&account_label(id)).map(|w| (id.clone(), w)))
        .collect();
    let live_cookies = tauri::async_runtime::spawn_blocking(move || {
        let mut out: Vec<(String, Vec<cookie::StoredCookie>)> = Vec::new();
        for (account_id, webview) in live_webviews {
            let Ok(url) = Url::parse("https://muse.ai/") else {
                continue;
            };
            let Ok(live) = webview.cookies_for_url(url) else {
                continue;
            };
            let mut list: Vec<cookie::StoredCookie> = Vec::new();
            for raw in live {
                let candidate = cookie::StoredCookie {
                    name: raw.name().to_string(),
                    value: raw.value().to_string(),
                    domain: raw
                        .domain()
                        .unwrap_or("muse.ai")
                        .trim()
                        .trim_start_matches('.')
                        .to_ascii_lowercase(),
                    path: raw.path().unwrap_or("/").to_string(),
                };
                // Per-cookie guard: one foreign/malformed cookie
                // must not drop the account's real session.
                if cookie::validate_stored(std::slice::from_ref(&candidate)).is_ok()
                    && !list.iter().any(|c: &cookie::StoredCookie| {
                        c.name == candidate.name
                            && c.domain == candidate.domain
                            && c.path == candidate.path
                    })
                {
                    list.push(candidate);
                }
                if list.len() >= 64 {
                    break;
                }
            }
            if !list.is_empty() {
                out.push((account_id, list));
            }
        }
        out
    })
    .await
    .unwrap_or_default();
    let live_cookie_accounts = live_cookies.len();
    for (account_id, live) in live_cookies {
        match account_cookies.iter_mut().find(|(id, _)| *id == account_id) {
            Some((_, stored)) => {
                for fresh in live {
                    let pos = stored.iter().position(|c| {
                        c.name == fresh.name && c.domain == fresh.domain && c.path == fresh.path
                    });
                    match pos {
                        Some(i) => stored[i] = fresh,
                        None if stored.len() < 64 => stored.push(fresh),
                        None => {}
                    }
                }
            }
            None => account_cookies.push((account_id, live)),
        }
    }
    let exported_at_ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    let payload = backup::build_timdrama_payload(
        &state_copy,
        &confs,
        &account_cookies,
        &drama,
        &roomchat,
        exported_at_ms,
        env!("CARGO_PKG_VERSION"),
    )?;
    let accounts = state_copy.accounts.len();
    let profiles = confs.len();
    let cookies = account_cookies.len();
    let rooms = payload
        .get("roomchat")
        .and_then(|r| r.get("roomsJson"))
        .and_then(|r| r.as_str())
        .and_then(|raw| serde_json::from_str::<serde_json::Value>(raw).ok())
        .and_then(|v| v.as_array().map(|a| a.len()))
        .unwrap_or(0);
    // Encrypt before the dialog: a short password fails here, not
    // after the user picked a location.
    let text = backup::encrypt_timdrama_backup(&payload, &password)?;
    let stamp_secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let (tx, rx) = std::sync::mpsc::channel::<Option<String>>();
    let mut builder = app
        .dialog()
        .file()
        .set_title("Save Tim Drama Muse backup")
        .set_file_name(backup::timdrama_backup_filename(stamp_secs))
        .add_filter("Tim Drama backup", &["json"]);
    if let Some(window) = app.get_window("main") {
        builder = builder.set_parent(&window);
    }
    builder.save_file(move |file| {
        let path = file
            .and_then(|f| f.into_path().ok())
            .map(|p| p.to_string_lossy().to_string());
        let _ = tx.send(path);
    });
    let path = tauri::async_runtime::spawn_blocking(move || rx.recv().unwrap_or(None))
        .await
        .map_err(|e| e.to_string())?;
    let Some(path) = path else {
        return Err("Export cancelled.".to_string());
    };
    std::fs::write(&path, text).map_err(|e| format!("Could not write the backup: {e}"))?;
    toast(
        &app,
        "Tim Drama backup saved. Guard the file + password like account keys.",
    );
    Ok(serde_json::json!({
        "saved": true,
        "accounts": accounts,
        "profiles": profiles,
        "cookies": cookies,
        "liveCookieAccounts": live_cookie_accounts,
        "rooms": rooms,
        "skippedProfiles": skipped_profiles,
        "skippedCookies": skipped_cookies,
    }))
}

#[tauri::command]
async fn pick_conf_file(app: AppHandle) -> Result<Option<String>, String> {
    // Non-blocking picker with an explicit parent window so the dialog
    // reliably comes to the front on Windows instead of opening behind
    // the account webview.
    let (tx, rx) = std::sync::mpsc::channel::<Option<String>>();
    let mut builder = app
        .dialog()
        .file()
        .set_title("Choose a WireGuard .conf file")
        .add_filter("WireGuard config", &["conf", "txt"]);
    if let Some(window) = app.get_window("main") {
        builder = builder.set_parent(&window);
    }
    builder.pick_file(move |file| {
        let path = file
            .and_then(|f| f.into_path().ok())
            .map(|p| p.to_string_lossy().to_string());
        let _ = tx.send(path);
    });
    tauri::async_runtime::spawn_blocking(move || rx.recv().unwrap_or(None))
        .await
        .map_err(|e| format!("File picker failed: {e}"))
}

#[tauri::command]
async fn open_external(url: String) -> Result<(), String> {
    let parsed = Url::parse(&url).map_err(|e| e.to_string())?;
    if parsed.scheme() != "https" {
        return Err("Only https links can be opened.".to_string());
    }
    tauri_plugin_opener::open_url(url, None::<&str>).map_err(|e| e.to_string())
}

// ------------------------------------------------------------------- setup

const MAX_AUTO_RECONNECTS: u32 = 3;

/// A confirmed route drop: block everything first (fail-closed), then
/// either auto-reconnect with backoff or land in an honest Failed
/// state once the attempt budget is spent. Pages stay hidden/blocked
/// for the whole reconnect; nothing ever falls back to the real IP.
fn handle_route_drop(app: &AppHandle, reason: &str) {
    notify(
        app,
        "Muse Deck — route dropped",
        "Account traffic is blocked (fail-closed) while Muse Deck reconnects.",
    );
    let state = app.state::<AppState>();
    if let Some(mut tunnel) = state.engine.lock().unwrap().take() {
        tunnel.stop();
    }
    state.forwarder.set_mode(Upstream::Blocked);
    hide_account_webviews(app);
    close_auth_popups(app);
    let pref = {
        let store = state.store.lock().unwrap();
        store.state.route.clone()
    };
    if pref.is_direct() {
        // The user already switched to Direct while the monitor was
        // probing; a stale drop must not strand the app in Failed
        // with a direct preference. Re-apply Direct instead.
        request_route(app.clone(), pref);
        return;
    }
    if !schedule_auto_reconnect(app, &pref, reason) {
        set_phase(app, Event::Failed);
        set_message(
            app,
            Some(format!(
                "{reason} Automatic reconnect gave up after {MAX_AUTO_RECONNECTS} attempts. Account traffic stays blocked so nothing leaks on your real IP. Try again or switch to Direct."
            )),
        );
        emit_state(app);
    }
}

/// Schedule the next automatic reconnect attempt with backoff.
/// Returns false when the attempt budget is spent (caller lands in
/// Failed). Used both when a live route drops and when a reconnect
/// attempt itself fails, so the budget means total attempts.
fn schedule_auto_reconnect(app: &AppHandle, pref: &RoutePref, reason: &str) -> bool {
    let state = app.state::<AppState>();
    let attempt = {
        let mut attempts = state.reconnect_attempts.lock().unwrap();
        *attempts += 1;
        *attempts
    };
    if pref.is_direct() || attempt > MAX_AUTO_RECONNECTS {
        return false;
    }
    set_phase(app, Event::BeginConnect);
    set_message(
        app,
        Some(format!(
            "Reconnecting automatically (attempt {attempt} of {MAX_AUTO_RECONNECTS})… {reason} Account traffic stays blocked until the new IP is verified."
        )),
    );
    emit_state(app);
    let app_clone = app.clone();
    let pref = pref.clone();
    let generation = state.generation.load(Ordering::SeqCst);
    std::thread::spawn(move || {
        // Backoff: 2s, 4s, 8s. If the user picked another route in
        // the meantime, their choice wins and this attempt dies.
        // The generation check also covers switch-away-and-back to
        // the same preference, which pref+phase alone cannot see.
        std::thread::sleep(std::time::Duration::from_secs(1u64 << attempt));
        let state = app_clone.state::<AppState>();
        if state.generation.load(Ordering::SeqCst) != generation || *state.locked.lock().unwrap() {
            return;
        }
        let current_pref = {
            let store = state.store.lock().unwrap();
            store.state.route.clone()
        };
        let phase = state.machine.lock().unwrap().phase;
        if current_pref == pref && phase == Phase::Connecting {
            request_route(app_clone, pref);
        }
    });
    true
}

fn monitor_loop(app: AppHandle) {
    std::thread::spawn(move || {
        let mut health = HealthTracker::default();
        let mut reverify = ReverifyTracker::default();
        let mut tick = 0u64;
        let mut connected_ticks = 0u64;
        loop {
            std::thread::sleep(std::time::Duration::from_secs(2));
            tick += 1;
            // Every ~30 minutes, drop Cache Storage on awake pages
            // so a long-lived account page does not grow without
            // bound. Sessions/cookies are untouched.
            if tick.is_multiple_of(900) {
                clear_page_caches(&app);
            }
            let state = app.state::<AppState>();
            // Radar: derived stuck appears with time alone, so push
            // a snapshot at the crossing instead of waiting for an
            // unrelated event.
            if state
                .agent_radar
                .lock()
                .unwrap()
                .take_newly_stuck(now_secs())
            {
                emit_state(&app);
            }
            // Auto-lock after idle minutes (shell activity, account
            // page traffic through the forwarder, or URL changes all
            // count as activity via last_activity/forwarder stamps).
            {
                let (enabled, minutes) = {
                    let store = state.store.lock().unwrap();
                    (store.state.lock_enabled, store.state.auto_lock_minutes)
                };
                if enabled && minutes > 0 && !*state.locked.lock().unwrap() {
                    let shell_idle = state.last_activity.lock().unwrap().elapsed().as_secs();
                    let now_epoch = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_secs())
                        .unwrap_or(0);
                    let traffic_idle =
                        now_epoch.saturating_sub(state.forwarder.last_activity_epoch());
                    let idle = shell_idle.min(if state.forwarder.last_activity_epoch() == 0 {
                        u64::MAX
                    } else {
                        traffic_idle
                    });
                    if idle >= u64::from(minutes) * 60 {
                        lock_app(&app);
                    }
                }
            }
            let phase = state.machine.lock().unwrap().phase;
            if phase != Phase::Connected {
                connected_ticks = 0;
                health.reset();
                reverify.reset();
            } else {
                let generation = state.generation.load(Ordering::SeqCst);
                let route_changed =
                    |state: &AppState| state.generation.load(Ordering::SeqCst) != generation;
                connected_ticks += 1;
                // Five stable minutes earn a fresh reconnect budget.
                if connected_ticks == 150 {
                    *state.reconnect_attempts.lock().unwrap() = 0;
                }

                // Tunnel health. Process exit = proof of death.
                // A stale ICMP pong is only a suspicion (providers
                // drop/rate-limit ICMP; v0.1.4 dropped healthy
                // tunnels ~1 minute in on exactly this) and must be
                // cross-checked with a TCP exit-IP probe through the
                // tunnel before the route is dropped.
                let (has_tunnel, process_exited, pong_ready) = {
                    let mut tunnel_guard = state.engine.lock().unwrap();
                    match tunnel_guard.as_mut() {
                        Some(tunnel) => (true, tunnel.process_exited(), tunnel.pong_ready()),
                        None => (false, false, true), // manual proxy: no tunnel
                    }
                };
                if has_tunnel && process_exited {
                    let _ = health.observe_process_exited();
                    reverify.reset();
                    handle_route_drop(&app, "The route engine stopped.");
                    continue;
                }
                if has_tunnel && health.observe_pong(pong_ready) == HealthAction::CrossCheck {
                    let proxy = state.forwarder.proxy_url();
                    let direct_ip = state.direct_ip.lock().unwrap().clone();
                    match ip::probe_public_ip_quick(Some(proxy.as_str())) {
                        Ok(ip)
                            if !direct_ip
                                .as_deref()
                                .is_some_and(|direct| route::same_ip(direct, &ip)) =>
                        {
                            if route_changed(&state) {
                                continue;
                            }
                            // TCP through the tunnel works; only
                            // ICMP is being dropped. Stay connected.
                            *state.public_ip.lock().unwrap() = Some(ip);
                            emit_state(&app);
                        }
                        Ok(_) => {
                            if route_changed(&state) {
                                continue;
                            }
                            handle_route_drop(
                                &app,
                                "The public IP is back on your real connection, so the route is no longer carrying traffic.",
                            );
                            continue;
                        }
                        Err(_) => {
                            if route_changed(&state) {
                                continue;
                            }
                            handle_route_drop(
                                &app,
                                "The VPN tunnel stopped answering (no ICMP pong and no traffic through it).",
                            );
                            continue;
                        }
                    }
                }

                // Periodic exit-IP verification (~every 60 s). One
                // failed probe is never a drop: echo services
                // rate-limit and time out. A direct-IP result must
                // be confirmed by a second probe. Three failed
                // probes cross-check tunnel health first.
                if tick.is_multiple_of(30) {
                    let proxy = state.forwarder.proxy_url();
                    let direct_ip = state.direct_ip.lock().unwrap().clone();
                    let outcome = match ip::probe_public_ip_quick(Some(proxy.as_str())) {
                        Ok(ip) => {
                            if direct_ip
                                .as_deref()
                                .is_some_and(|direct| route::same_ip(direct, &ip))
                            {
                                ProbeOutcome::Direct
                            } else {
                                if !route_changed(&state) {
                                    *state.public_ip.lock().unwrap() = Some(ip);
                                }
                                ProbeOutcome::Changed
                            }
                        }
                        Err(_) => ProbeOutcome::Failed,
                    };
                    if route_changed(&state) {
                        continue;
                    }
                    match reverify.observe(outcome) {
                        HealthAction::Keep => {}
                        HealthAction::Drop => {
                            handle_route_drop(
                                &app,
                                "The public IP is back on your real connection, so the route is no longer carrying traffic.",
                            );
                            continue;
                        }
                        HealthAction::CrossCheck => {
                            if outcome == ProbeOutcome::Direct {
                                // Confirm immediately with a second
                                // probe before believing a leak.
                                match ip::probe_public_ip_quick(Some(proxy.as_str())) {
                                    Ok(ip)
                                        if direct_ip
                                            .as_deref()
                                            .is_some_and(|direct| route::same_ip(direct, &ip)) =>
                                    {
                                        if reverify.observe(ProbeOutcome::Direct)
                                            == HealthAction::Drop
                                        {
                                            handle_route_drop(
                                                &app,
                                                "The public IP is back on your real connection, so the route is no longer carrying traffic.",
                                            );
                                            continue;
                                        }
                                    }
                                    Ok(ip) => {
                                        if route_changed(&state) {
                                            continue;
                                        }
                                        *state.public_ip.lock().unwrap() = Some(ip);
                                        reverify.observe(ProbeOutcome::Changed);
                                    }
                                    Err(_) => {
                                        // Inconclusive: keep the
                                        // suspicion, re-check next
                                        // cycle. Traffic still routes
                                        // through the forwarder, so
                                        // nothing leaks meanwhile.
                                    }
                                }
                            } else {
                                // Repeated probe failures: drop only
                                // if the tunnel itself also looks
                                // dead; otherwise the echo services
                                // are the problem, not the route.
                                let tunnel_dead = {
                                    let mut tunnel_guard = state.engine.lock().unwrap();
                                    match tunnel_guard.as_mut() {
                                        Some(engine) => {
                                            engine.process_exited() || !engine.pong_ready()
                                        }
                                        // Manual proxy: no engine to
                                        // interrogate, and failed echo
                                        // probes alone are not proof
                                        // the proxy died (traffic fails
                                        // closed at the proxy itself).
                                        // Treating it as dead dropped
                                        // healthy manual routes whenever
                                        // echo services hiccuped 3x.
                                        None => false,
                                    }
                                };
                                if tunnel_dead {
                                    handle_route_drop(
                                        &app,
                                        "The route stopped answering (exit-IP checks keep failing and the tunnel looks dead).",
                                    );
                                    continue;
                                }
                            }
                        }
                    }
                }
            }

            // Keep the URL pill and last_url fresh for SPA navigations.
            if tick.is_multiple_of(2) && state.machine.lock().unwrap().traffic_allowed() {
                let active_id = {
                    let store = state.store.lock().unwrap();
                    store.state.active_account_id.clone()
                };
                if let Some(active_id) = active_id {
                    if let Some(webview) = app.get_webview(&account_label(&active_id)) {
                        if let Ok(url) = webview.url() {
                            if is_account_page_url(&url) {
                                let url = url.to_string();
                                let mut changed = false;
                                {
                                    let mut store = state.store.lock().unwrap();
                                    if let Some(account) =
                                        store.state.accounts.iter_mut().find(|a| a.id == active_id)
                                    {
                                        if account.last_url.as_deref() != Some(url.as_str()) {
                                            account.last_url = Some(url);
                                            changed = true;
                                        }
                                    }
                                    if changed {
                                        let _ = store.save_state();
                                    }
                                }
                                if changed {
                                    emit_state(&app);
                                }
                            }
                        }
                    }
                }
            }
        }
    });
}

/// Keep the shell webview exactly the window's client size. Do not rely
/// on auto_resize alone: if the shell viewport stays at its initial
/// 1280x800 while the window is smaller, CSS viewport units and fixed
/// overlays are computed against a taller viewport than the one
/// visible, and modal footers render below the window (field bug,
/// Windows v0.1.2). Explicitly refit on every resize/scale change.
fn fit_shell(app: &AppHandle, window: &tauri::window::Window) {
    // Physical pixels, no scale-factor arithmetic: converting through
    // LogicalSize shrank the shell below the window on Linux when the
    // reported scale factor disagreed with the webview's.
    if let Ok(size) = window.inner_size() {
        if let Some(shell) = app.get_webview("shell") {
            let _ = shell.set_position(tauri::PhysicalPosition::new(0, 0));
            let _ = shell.set_size(size);
        }
    }
    // The account pane rect changed with the window; ask the shell to
    // re-measure and resend bounds (ResizeObserver alone can miss
    // maximize/restore and DPI transitions).
    let _ = app.emit("refit-bounds", ());
}

pub fn run() {
    tauri::Builder::default()
        // Single instance: a second launch focuses the running app
        // instead of opening a rival copy that would clobber
        // state.json/vault.json on its next save.
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            if let Some(window) = app.get_window("main") {
                let _ = window.unminimize();
                let _ = window.show();
                let _ = window.set_focus();
            }
        }))
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(
            tauri_plugin_global_shortcut::Builder::new()
                .with_handler(|app, shortcut, event| {
                    use tauri_plugin_global_shortcut::ShortcutState;
                    if event.state() != ShortcutState::Pressed {
                        return;
                    }
                    if shortcut.key == tauri_plugin_global_shortcut::Code::KeyL {
                        lock_app(app);
                    } else {
                        toggle_vpn(app);
                    }
                })
                .build(),
        )
        .setup(|app| {
            // Startup diagnostics: any panel/webview failure below is
            // written to startup-error.txt in the data folder and the
            // UI points at that file instead of dying silently.
            let data_dir = match app.path().app_data_dir() {
                Ok(dir) => dir,
                Err(e) => {
                    let fallback = std::env::temp_dir().join("muse-deck");
                    diag::write_startup_error(
                        &fallback,
                        env!("CARGO_PKG_VERSION"),
                        "app data dir",
                        &e.to_string(),
                    );
                    return Err(Box::new(e));
                }
            };
            let diag_dir = data_dir.clone();
            let mut store = Store::load(data_dir);
            sanitize_loaded_state(&mut store.state);
            // Engine configs a crash left behind contain credentials;
            // clear them before any new route starts.
            tunnel::cleanup_stale_configs(&store.runtime_dir());
            if store.state.accounts.is_empty() {
                let account = Account {
                    id: uuid::Uuid::new_v4().to_string(),
                    name: "Account 1".to_string(),
                    profile_id: uuid::Uuid::new_v4().to_string(),
                    last_url: None,
                    email: None,
                    email_autofill: true,
                    last_active_at: None,
                    sleeping: false,
                    pinned: false,
                    auto_approve: autoapprove::AutoApproveConfig::default(),
                    folder_id: None,
                    weekly_used_pct: None,
                    additional_millions: None,
                };
                store.state.active_account_id = Some(account.id.clone());
                store.state.accounts.push(account);
                let _ = store.save_state();
            }
            let initial_route = store.state.route.clone();
            let start_locked = store.state.lock_enabled && store.state.lock_hash.is_some();
            let initial_hotkey = store.state.hotkey.clone();
            // The forwarder starts Blocked; the restored route must be
            // verified before any account traffic flows.
            let forwarder = match Forwarder::start() {
                Ok(forwarder) => forwarder,
                Err(e) => {
                    diag::write_startup_error(
                        &diag_dir,
                        env!("CARGO_PKG_VERSION"),
                        "route forwarder",
                        &e,
                    );
                    return Err(e.into());
                }
            };
            // Leak-test exit-IP probes go through this forwarder, the
            // exact upstream account traffic uses.
            let leak_port = leak::start_server(forwarder.proxy_url()).unwrap_or(0);
            let mut machine = RouteMachine::default();
            machine.apply(Event::BeginConnect);
            #[cfg(target_os = "windows")]
            let browser_args = {
                let selected = store
                    .state
                    .selected_profile_id
                    .as_ref()
                    .and_then(|id| store.state.profiles.iter().find(|p| &p.id == id));
                let eff =
                    isolation::effective(&store.state.isolation, &store.state.route, selected);
                windows_browser_args(eff.language.as_deref())
            };
            app.manage(AppState {
                store: Mutex::new(store),
                machine: Mutex::new(machine),
                engine: Mutex::new(None),
                bounds: Mutex::new(Bounds::default()),
                public_ip: Mutex::new(None),
                direct_ip: Mutex::new(None),
                message: Mutex::new(None),
                route_lock: Arc::new(Mutex::new(())),
                generation: AtomicU64::new(0),
                forwarder: forwarder.clone(),
                modal_open: Mutex::new(false),
                reconnect_attempts: Mutex::new(0),
                leak_port,
                locked: Mutex::new(start_locked),
                lock_attempts: Mutex::new(0),
                lockout_until: Mutex::new(None),
                last_activity: Mutex::new(std::time::Instant::now()),
                media_once: Mutex::new(std::collections::HashMap::new()),
                media_prompted: Mutex::new(std::collections::HashMap::new()),
                agent_radar: Mutex::new(radar::Tracker::default()),
                auto_approve_pending: Mutex::new(Vec::new()),
                auto_approve_clicked: Mutex::new(std::collections::HashSet::new()),
                auto_approve_approved: Mutex::new(std::collections::HashMap::new()),
                last_applied_route_kind: Mutex::new(None),
                new_chat_tracking: Mutex::new(None),
                pending_backup: Mutex::new(None),
                #[cfg(target_os = "windows")]
                browser_args: browser_args.clone(),
            });

            let window = match WindowBuilder::new(app, "main")
                .title("Muse Deck")
                .inner_size(1280.0, 800.0)
                .min_inner_size(380.0, 520.0)
                .build()
            {
                Ok(window) => window,
                Err(e) => {
                    diag::write_startup_error(
                        &diag_dir,
                        env!("CARGO_PKG_VERSION"),
                        "main window",
                        &e.to_string(),
                    );
                    return Err(Box::new(e));
                }
            };
            // On Windows the shell must use the exact same proxy +
            // browser args as the account webviews: WebView2 rejects
            // webviews whose environment options differ within the
            // shared user data folder (0x8007139F) — that mismatch was
            // the v0.1.1 "VPN connected but account page never appears"
            // bug. Chromium bypasses the proxy for *.localhost, so the
            // local shell UI and Tauri IPC are unaffected there.
            // On macOS/Linux each account has its own data store, there
            // is no shared-environment conflict, and WebKitGTK would
            // route the local shell page itself through the proxy — so
            // the shell stays proxy-free off Windows.
            #[cfg_attr(not(target_os = "windows"), allow(unused_mut))]
            // No auto_resize: it scales the shell by the window resize
            // ratio, which fights the explicit fit_shell below and can
            // leave the shell viewport smaller than the window (modal
            // backdrop ending mid-window). fit_shell owns the size.
            let mut shell = WebviewBuilder::new("shell", WebviewUrl::App("index.html".into()));
            #[cfg(target_os = "windows")]
            {
                if let Ok(proxy_url) = Url::parse(&forwarder.proxy_url()) {
                    shell = shell.proxy_url(proxy_url);
                }
                shell = shell.additional_browser_args(&browser_args);
            }
            if let Err(e) = window.add_child(
                shell,
                LogicalPosition::new(0.0, 0.0),
                LogicalSize::new(1280.0, 800.0),
            ) {
                // Most often a missing/broken WebView2 runtime on
                // Windows. The installer ships the bootstrapper;
                // this file is what support asks for first.
                diag::write_startup_error(
                    &diag_dir,
                    env!("CARGO_PKG_VERSION"),
                    "shell webview",
                    &e.to_string(),
                );
                return Err(Box::new(e));
            }
            // The shell viewport must always equal the visible window:
            // refit explicitly on resize and DPI change instead of
            // trusting auto_resize proportions (see fit_shell).
            fit_shell(app.handle(), &window);
            {
                let app_handle = app.handle().clone();
                let window_clone = window.clone();
                window.on_window_event(move |event| {
                    match event {
                        tauri::WindowEvent::Resized(_)
                        | tauri::WindowEvent::ScaleFactorChanged { .. } => {
                            fit_shell(&app_handle, &window_clone);
                        }
                        tauri::WindowEvent::CloseRequested { api, .. } => {
                            // Close-to-tray defaults ON (background
                            // worker/monitor): hide instead of
                            // quitting unless the user turned it off
                            // in Settings. Tray Quit exits for real.
                            let state = app_handle.state::<AppState>();
                            let close_to_tray = {
                                let store = state.store.lock().unwrap();
                                store.state.close_to_tray
                            };
                            if close_to_tray && app_handle.tray_by_id("main").is_some() {
                                api.prevent_close();
                                let _ = window_clone.hide();
                            }
                        }
                        _ => {}
                    }
                });
            }

            // Create the permanent account webviews once, hidden behind
            // the blocked forwarder. They load only after the restored
            // route is verified (fail-closed startup), and are never
            // recreated for route changes again.
            if let Err(e) = ensure_account_webviews(app.handle()) {
                diag::write_startup_error(
                    &diag_dir,
                    env!("CARGO_PKG_VERSION"),
                    "account webview",
                    &e,
                );
                set_message(
                    app.handle(),
                    Some(format!(
                        "{e} Details were written to {} — attach that file when reporting this.",
                        diag::startup_error_path(&diag_dir).display()
                    )),
                );
            }
            hide_account_webviews(app.handle());

            // Tray icon: best-effort. On Linux it may be unavailable
            // (no StatusNotifier host) — degrade honestly, never crash.
            {
                use tauri::menu::{Menu, MenuItem};
                use tauri::tray::TrayIconBuilder;
                let show = MenuItem::with_id(app, "show", "Buka Tim Drama Muse", true, None::<&str>);
                let toggle = MenuItem::with_id(app, "toggle-vpn", "Toggle VPN", true, None::<&str>);
                let lock = MenuItem::with_id(app, "lock", "Kunci sekarang", true, None::<&str>);
                let quit = MenuItem::with_id(app, "quit", "Keluar (berhenti total)", true, None::<&str>);
                if let (Ok(show), Ok(toggle), Ok(lock), Ok(quit)) = (show, toggle, lock, quit) {
                    if let Ok(menu) = Menu::with_items(app, &[&show, &toggle, &lock, &quit]) {
                        let mut tray = TrayIconBuilder::with_id("main")
                            .menu(&menu)
                            .tooltip("Tim Drama Muse — jalan di latar belakang")
                            .on_menu_event(|app, event| match event.id().as_ref() {
                                "show" => show_main_window(app),
                                "toggle-vpn" => toggle_vpn(app),
                                "lock" => lock_app(app),
                                "quit" => app.exit(0),
                                _ => {}
                            });
                        if let Some(icon) = app.default_window_icon().cloned() {
                            tray = tray.icon(icon);
                        }
                        if let Err(e) = tray.build(app) {
                            eprintln!("tray icon unavailable: {e}");
                        }
                    }
                }
            }
            if let Err(e) = register_hotkeys(app.handle(), &initial_hotkey) {
                set_message(app.handle(), Some(e));
            }

            monitor_loop(app.handle().clone());
            request_route(app.handle().clone(), initial_route);
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_snapshot,
            set_route,
            retry_route,
            check_ip,
            add_account,
            switch_account,
            set_account_sleeping,
            clean_up,
            rename_account,
            delete_account,
            set_modal_open,
            import_profile,
            import_profile_text,
            select_profile,
            rename_profile,
            delete_profile,
            set_manual_password,
            import_alt_link,
            save_ssh_profile,
            delete_alt_profile,
            reset_ssh_host_key,
            pick_ssh_key_file,
            set_account_email,
            clear_account_data,
            skip_update_version,
            report_startup_error,
            import_cookie,
            apply_stored_cookie,
            remove_stored_cookie,
            pick_download_dir,
            pick_room_save_path,
            write_room_saved_file,
            roomchat_rpc,
            set_download_dir,
            set_notification_settings,
            send_notification,
            set_theme,
            set_ui_language,
            set_sidebar_open,
            set_account_pinned,
            create_folder,
            rename_folder,
            delete_folder,
            set_folder_collapsed,
            move_folder,
            move_account_to_folder,
            create_project,
            rename_project,
            delete_project,
            set_project_collapsed,
            move_project,
            add_saved_chat,
            save_current_chat,
            update_saved_chat,
            delete_saved_chat,
            move_saved_chat,
            open_saved_chat,
            start_new_side_chat,
            cancel_new_side_chat,
            restore_organize,
            set_auto_approve,
            trust_auto_approve,
            untrust_auto_approve,
            clear_auto_approve_log,
            complete_onboarding,
            mark_whats_new_seen,
            set_view_bounds,
            nav_action,
            broadcast_to_account,
            find_in_page,
            ping_profile,
            set_isolation,
            set_media_permission,
            revoke_media_permission,
            set_zoom,
            pick_conf_file,
            open_external,
            set_app_settings,
            set_lock_password,
            unlock_app,
            lock_now,
            note_activity,
            reset_app_data,
            check_update,
            install_update,
            open_leak_test,
            export_backup,
            import_backup,
            pick_backup_file,
            import_picked_backup,
            export_timdrama_backup,
            import_timdrama_backup,
        ])
        .build(tauri::generate_context!())
        .expect("error while building Muse Deck")
        .run(|app, event| {
            // Every graceful exit path lands here: last window
            // closed, tray Quit (app.exit), OS shutdown. Stop the
            // wireproxy sidecar explicitly instead of relying on
            // destructors running during process teardown — an
            // orphaned sidecar locks wireproxy.exe and breaks the
            // next installer (v0.1.6 field bug). On Windows the
            // kill-on-close job object covers ungraceful exits.
            if matches!(
                event,
                tauri::RunEvent::ExitRequested { .. } | tauri::RunEvent::Exit
            ) {
                if let Some(state) = app.try_state::<AppState>() {
                    if let Some(mut tunnel) = state.engine.lock().unwrap().take() {
                        tunnel.stop();
                    }
                }
            }
        });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bounds_never_cover_chrome_or_leave_window() {
        // A rect measured against a taller viewport than the window
        // (the clipped-composer / dead-toolbar class of bug).
        let b = clamp_bounds(0.0, 0.0, 4000.0, 4000.0, 1280.0, 800.0);
        assert_eq!(b.x, 0.0);
        assert_eq!(b.y, TOPBAR_HEIGHT);
        assert_eq!(b.x + b.width, 1280.0);
        assert_eq!(b.y + b.height, 800.0 - STATUS_STRIP_HEIGHT);
        // A correct rect passes through unchanged.
        let b = clamp_bounds(244.0, 36.0, 1036.0, 742.0, 1280.0, 800.0);
        assert_eq!((b.x, b.y, b.width, b.height), (244.0, 36.0, 1036.0, 742.0));
        // Minimum window.
        let b = clamp_bounds(244.0, 36.0, 656.0, 542.0, 900.0, 600.0);
        assert_eq!(b.x + b.width, 900.0);
        assert_eq!(b.y + b.height, 600.0 - STATUS_STRIP_HEIGHT);
        // Narrow phone-like window, drawer closed: rail + page.
        let b = clamp_bounds(44.0, 36.0, 376.0, 695.0, 420.0, 753.0);
        assert_eq!((b.x, b.width), (44.0, 376.0));
        assert_eq!(b.y + b.height, 753.0 - STATUS_STRIP_HEIGHT);
    }

    #[test]
    fn bounds_survive_non_finite_input() {
        let b = clamp_bounds(f64::NAN, f64::INFINITY, f64::NAN, -1.0, 1280.0, 800.0);
        assert!(b.x.is_finite() && b.y.is_finite());
        assert!(b.width.is_finite() && b.height.is_finite());
        assert!(b.x >= 0.0 && b.y >= TOPBAR_HEIGHT);
    }

    #[test]
    fn account_page_url_excludes_auth_and_leak_pages() {
        assert!(is_account_page_url(
            &Url::parse("https://muse.ai/chat/1").unwrap()
        ));
        assert!(!is_account_page_url(
            &Url::parse("https://accounts.google.com/o/oauth2?code=secret").unwrap()
        ));
        assert!(!is_account_page_url(
            &Url::parse("http://127.0.0.1:1234/leak?directIp=1.2.3.4").unwrap()
        ));
    }

    #[test]
    fn new_side_chat_url_is_thread_new_never_home() {
        // Regression: "+ New side chat" navigated home, which
        // redirects to the main chat.
        assert_eq!(
            new_side_chat_url_for(HOME_URL),
            "https://muse.ai/thread/new"
        );
        assert_ne!(new_side_chat_url_for(HOME_URL), HOME_URL);
        // Smoke home override stays on its loopback origin,
        // same /thread/new shape, no query/fragment carried.
        assert_eq!(
            new_side_chat_url_for("http://127.0.0.1:8765/"),
            "http://127.0.0.1:8765/thread/new"
        );
        assert_eq!(
            new_side_chat_url_for("http://localhost:9000/?x=1#y"),
            "http://localhost:9000/thread/new"
        );
    }

    #[test]
    fn sign_in_url_detection_uses_path_segments() {
        assert!(looks_like_sign_in_url("https://muse.ai/login"));
        assert!(looks_like_sign_in_url("https://muse.ai/auth/callback?x=1"));
        assert!(looks_like_sign_in_url("https://muse.ai/sign-in/"));
        // Substring lookalikes must not flag a healthy session.
        assert!(!looks_like_sign_in_url("https://muse.ai/author/jane"));
        assert!(!looks_like_sign_in_url("https://muse.ai/login-help"));
        assert!(!looks_like_sign_in_url(
            "https://muse.ai/chat/1?next=/login"
        ));
        assert!(!looks_like_sign_in_url("not a url"));
    }

    #[test]
    fn damaged_loaded_state_is_repaired() {
        let mut state = store::State {
            lock_enabled: true,
            lock_hash: None,
            auto_lock_minutes: 7,
            zoom: f64::NAN,
            theme: "neon".into(),
            hotkey: "ctrl+alt+delete".into(),
            ui_language: Some("fr".into()),
            active_account_id: Some("ghost".into()),
            selected_profile_id: Some("ghost".into()),
            ..Default::default()
        };
        sanitize_loaded_state(&mut state);
        assert!(!state.lock_enabled);
        assert_eq!(state.auto_lock_minutes, 0);
        assert_eq!(state.zoom, 1.0);
        assert_eq!(state.theme, "auto");
        assert_eq!(state.hotkey, "ctrl+alt+v");
        assert!(state.ui_language.is_none());
        assert!(state.active_account_id.is_none());
        assert!(state.selected_profile_id.is_none());
    }

    #[test]
    fn duplicate_config_hash_is_stable() {
        assert_eq!(
            config_hash("[Interface]\nA=1\n"),
            config_hash("[Interface]\r\nA=1\r\n")
        );
        assert_ne!(
            config_hash("[Interface]\nA=1"),
            config_hash("[Interface]\nA=2")
        );
    }
}
