mod backup;
mod download;
mod forwarder;
mod ip;
mod isolation;
mod leak;
mod lock;
mod media;
mod route;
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
use store::{Account, Store, VpnProfileMeta, MANUAL_PASSWORD_KEY};
use tauri::webview::{
    DownloadEvent, NewWindowResponse, PageLoadEvent, PermissionKind, PermissionResponse,
    WebviewBuilder,
};
use tauri::{
    AppHandle, Emitter, LogicalPosition, LogicalSize, Manager, Url, WebviewUrl, WindowBuilder,
};
use tauri_plugin_dialog::DialogExt;

const HOME_URL: &str = "https://muse.ai/";
const SIDEBAR_WIDTH: f64 = 320.0;
const TOPBAR_HEIGHT: f64 = 53.0;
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
            width: 960.0,
            height: 747.0,
        }
    }
}

struct AppState {
    store: Mutex<Store>,
    machine: Mutex<RouteMachine>,
    tunnel: Mutex<Option<tunnel::Tunnel>>,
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
struct Snapshot {
    accounts: Vec<Account>,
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
    needs_onboarding: bool,
}

/// Effective isolation for the current store state (route + selected
/// profile decide what Auto presents).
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
    eff.microphone =
        media::script_state(&store.state.media_permissions, account_id, "microphone").to_string();
    eff.camera =
        media::script_state(&store.state.media_permissions, account_id, "camera").to_string();
    eff
}

fn snapshot(app: &AppHandle) -> Snapshot {
    let state = app.state::<AppState>();
    let phase = state.machine.lock().unwrap().phase;
    let public_ip = state.public_ip.lock().unwrap().clone();
    let direct_ip = state.direct_ip.lock().unwrap().clone();
    let message = state.message.lock().unwrap().clone();
    let locked = *state.locked.lock().unwrap();
    let store = state.store.lock().unwrap();
    Snapshot {
        accounts: store.state.accounts.clone(),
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
        needs_onboarding: store.fresh_install || store.state.onboarded == Some(false),
    }
}

fn emit_state(app: &AppHandle) {
    let snap = snapshot(app);
    #[cfg(not(any(target_os = "android", target_os = "ios")))]
    if let Some(tray) = app.tray_by_id("main") {
        let status = if snap.locked {
            "Muse Deck — locked".to_string()
        } else {
            match snap.phase {
                Phase::Connected => format!(
                    "Muse Deck — {} connected{}",
                    if snap.route.kind_is_manual() {
                        "proxy"
                    } else {
                        "VPN"
                    },
                    snap.public_ip
                        .as_deref()
                        .map(|ip| format!(" ({ip})"))
                        .unwrap_or_default()
                ),
                Phase::Connecting => "Muse Deck — connecting…".to_string(),
                Phase::Failed => "Muse Deck — route blocked (fail-closed)".to_string(),
                Phase::Off => "Muse Deck — Direct".to_string(),
            }
        };
        let _ = tray.set_tooltip(Some(status));
    }
    let _ = app.emit("state-changed", snap);
}

fn toast(app: &AppHandle, text: &str) {
    let _ = app.emit("toast", text.to_string());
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
/// the identity providers its sign-in flow redirects through.
fn navigation_allowed(url: &Url) -> bool {
    match url.scheme() {
        "about" | "data" | "blob" => return true,
        "https" => {}
        // Local smoke-test home page (see home_url()) and the
        // built-in leak-test page on loopback.
        "http"
            if matches!(url.host_str(), Some("127.0.0.1") | Some("localhost"))
                && (test_home_active() || url.path() == "/leak") =>
        {
            return true
        }
        _ => return false,
    }
    let Some(host) = url.host_str() else {
        return false;
    };
    let host = host.to_ascii_lowercase();
    const ALLOWED: &[&str] = &[
        "muse.ai",
        "accounts.google.com",
        "facebook.com",
        "appleid.apple.com",
        "login.microsoftonline.com",
        "meta.com",
        "instagram.com",
    ];
    ALLOWED
        .iter()
        .any(|domain| host == *domain || host.ends_with(&format!(".{domain}")))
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
fn handle_download_event(app: &AppHandle, event: DownloadEvent<'_>) -> bool {
    match event {
        DownloadEvent::Requested { url, destination } => {
            let dir = app
                .path()
                .download_dir()
                .unwrap_or_else(|_| std::env::temp_dir());
            let suggested = destination
                .file_name()
                .and_then(|name| name.to_str())
                .map(str::to_string);
            *destination = download::destination(&dir, &url, suggested.as_deref());
            true
        }
        DownloadEvent::Finished { path, success, .. } => {
            match (success, path) {
                (true, Some(path)) => {
                    let final_path = download::finalize(&path);
                    toast(app, &format!("Downloaded to {}", final_path.display()));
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
#[cfg(any(target_os = "android", target_os = "ios"))]
fn create_account_webview(_app: &AppHandle, _account: &Account) -> Result<(), String> {
    // iOS prototype: Tauri multi-webview child views are desktop-only.
    // Account pages need a WKWebsiteDataStore plugin (see
    // docs/IOS-PROTOTYPE.md); the shell alone proves the IPA builds.
    Ok(())
}

#[cfg(not(any(target_os = "android", target_os = "ios")))]
fn create_account_webview(app: &AppHandle, account: &Account) -> Result<(), String> {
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
        .filter(navigation_allowed)
        .unwrap_or_else(|| Url::parse(&home_url()).unwrap());

    let account_id = account.id.clone();
    let app_popup = app.clone();
    let app_download = app.clone();
    let app_load = app.clone();
    let popup_account = account.clone();

    let (init_script, zoom) = {
        let store = state.store.lock().unwrap();
        (
            isolation::init_script(&current_effective_for(&store, &account.id)),
            store.state.zoom,
        )
    };
    let mut builder = WebviewBuilder::new(&label, WebviewUrl::External(start_url))
        .user_agent(user_agent())
        .initialization_script(init_script)
        .zoom_hotkeys_enabled(true)
        .on_navigation(move |url| {
            if navigation_allowed(url) {
                true
            } else {
                let _ = tauri_plugin_opener::open_url(url.as_str(), None::<&str>);
                false
            }
        })
        .on_new_window(move |url, features| {
            if !navigation_allowed(&url) {
                let _ = tauri_plugin_opener::open_url(url.as_str(), None::<&str>);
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
                isolation::init_script(&current_effective_for(&store, &popup_account.id))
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
                if navigation_allowed(url) {
                    true
                } else {
                    let _ = tauri_plugin_opener::open_url(url.as_str(), None::<&str>);
                    false
                }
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
            window_builder = window_builder.on_download(move |_webview, event| {
                handle_download_event(&app_popup_download, event)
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
        .on_download(move |_webview, event| handle_download_event(&app_download, event))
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
        .on_page_load(move |_webview, payload| {
            if matches!(payload.event(), PageLoadEvent::Finished) {
                let url = payload.url().to_string();
                let state = app_load.state::<AppState>();
                let mut store = state.store.lock().unwrap();
                if let Some(account) = store.state.accounts.iter_mut().find(|a| a.id == account_id)
                {
                    if account.last_url.as_deref() != Some(url.as_str()) {
                        account.last_url = Some(url);
                        let _ = store.save_state();
                    }
                }
                drop(store);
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
    let webview = window
        .add_child(
            builder,
            LogicalPosition::new(bounds.x, bounds.y),
            LogicalSize::new(bounds.width, bounds.height),
        )
        .map_err(|e| format!("Could not create the account view: {e}"))?;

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
#[cfg(any(target_os = "android", target_os = "ios"))]
fn hide_account_webviews(_app: &AppHandle) {}

#[cfg(not(any(target_os = "android", target_os = "ios")))]
fn hide_account_webviews(app: &AppHandle) {
    let accounts = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.accounts.clone()
    };
    for account in &accounts {
        if let Some(webview) = app.get_webview(&account_label(&account.id)) {
            if let Ok(url) = webview.url() {
                if navigation_allowed(&url) {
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
#[cfg(any(target_os = "android", target_os = "ios"))]
fn show_active_account_webview(_app: &AppHandle) {}

#[cfg(not(any(target_os = "android", target_os = "ios")))]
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
            .map(|account| {
                (
                    account.id.clone(),
                    isolation::update_script(&current_effective_for(&store, &account.id)),
                )
            })
            .collect();
        (scripts, traffic_allowed)
    };
    for (account_id, script) in &scripts {
        if let Some(webview) = app.get_webview(&account_label(account_id)) {
            let _ = webview.eval(script);
            if reload && traffic_allowed {
                let _ = webview.reload();
            }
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

/// Apply a route end to end. Runs on a blocking thread; serialized by
/// `route_lock`, with a generation check so a superseded attempt never
/// unblocks traffic.
fn apply_route(app: &AppHandle, pref: RoutePref, generation: u64) {
    let state = app.state::<AppState>();
    let superseded = |state: &AppState| state.generation.load(Ordering::SeqCst) != generation;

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
                if let Some(mut tunnel) = state.tunnel.lock().unwrap().take() {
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
                if state.direct_ip.lock().unwrap().is_none() {
                    if let Ok(direct) = ip::probe_public_ip(None) {
                        *state.direct_ip.lock().unwrap() = Some(direct);
                    }
                }
                if superseded(&state) {
                    return Err("__superseded__".to_string());
                }
                if let Some(mut old) = state.tunnel.lock().unwrap().take() {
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
                *state.tunnel.lock().unwrap() = Some(tunnel);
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
                if let Some(mut tunnel) = state.tunnel.lock().unwrap().take() {
                    tunnel.stop();
                }
                if state.direct_ip.lock().unwrap().is_none() {
                    if let Ok(direct) = ip::probe_public_ip(None) {
                        *state.direct_ip.lock().unwrap() = Some(direct);
                    }
                }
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
                let scheme = if proxy_type == "http" {
                    "http"
                } else {
                    "socks5"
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
                let proxy_url = format!("{scheme}://{auth}{host}:{port}");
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
                        host: host.clone(),
                        port: *port,
                        username: username.clone(),
                        password: password.clone(),
                    }
                } else {
                    Upstream::Socks5 {
                        host: host.clone(),
                        port: *port,
                        username: username.clone(),
                        password: password.clone(),
                    }
                };
                Ok((upstream, Some(route_ip)))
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

    match result {
        Ok((upstream, public_ip)) => {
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
            // The route decides what Auto isolation presents (e.g.
            // Asia/Singapore on a Singapore VPN), so push the new
            // config before the reload below applies it.
            refresh_isolation(app, false);
            match ensure_account_webviews(app) {
                Ok(existing_labels) => {
                    show_active_account_webview(app);
                    for label in existing_labels {
                        if let Some(webview) = app.get_webview(&label) {
                            let _ = webview.reload();
                        }
                    }
                }
                Err(e) => {
                    // Never leave a half-open state: block again and
                    // surface Retry / Use Direct in the UI.
                    state.forwarder.set_mode(Upstream::Blocked);
                    hide_account_webviews(app);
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
            || !host
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | ':'))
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
    let (phase, proxy) = {
        let state = app.state::<AppState>();
        let phase = state.machine.lock().unwrap().phase;
        let proxy = state.forwarder.proxy_url();
        (phase, proxy)
    };
    let app_clone = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let state = app_clone.state::<AppState>();
        match phase {
            Phase::Connected => {
                if let Ok(ip) = ip::probe_public_ip(Some(proxy.as_str())) {
                    *state.public_ip.lock().unwrap() = Some(ip);
                }
            }
            Phase::Off => {
                if let Ok(ip) = ip::probe_public_ip(None) {
                    *state.direct_ip.lock().unwrap() = Some(ip.clone());
                    *state.public_ip.lock().unwrap() = Some(ip);
                }
            }
            _ => {}
        }
        emit_state(&app_clone);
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
                #[cfg(not(any(target_os = "android", target_os = "ios")))]
                if let Some(webview) = app.get_webview(&account_label(&other.id)) {
                    let _ = webview.hide();
                }
            }
        }
    }
    create_account_webview(&app, &account)?;
    show_active_account_webview(&app);
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn switch_account(app: AppHandle, account_id: String) -> Result<Snapshot, String> {
    let accounts = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if !store.state.accounts.iter().any(|a| a.id == account_id) {
            return Err("That account no longer exists.".to_string());
        }
        store.state.active_account_id = Some(account_id.clone());
        store.save_state()?;
        store.state.accounts.clone()
    };
    // The permanent webview should already exist; create it if an
    // earlier attempt failed, so switching doubles as a retry.
    if let Some(account) = accounts.iter().find(|a| a.id == account_id) {
        create_account_webview(&app, account)?;
    }
    show_active_account_webview(&app);
    emit_state(&app);
    Ok(snapshot(&app))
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
        if store.state.active_account_id.as_deref() == Some(account_id.as_str()) {
            store.state.active_account_id = store.state.accounts.first().map(|a| a.id.clone());
        }
        let next = store.state.active_account_id.clone();
        store.save_state()?;
        (removed, next)
    };
    #[cfg(not(any(target_os = "android", target_os = "ios")))]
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
    if let Some(next) = next_active {
        let _ = switch_account(app.clone(), next).await;
    }
    emit_state(&app);
    Ok(snapshot(&app))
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
            _ => target_profile_id.clone(),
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
    if let Ok(meta) = std::fs::metadata(&path) {
        if meta.len() > MAX_CONF_BYTES as u64 {
            return Err(
                "That file is too large to be a WireGuard .conf (limit 256 KB). Pick the config file your provider gave you."
                    .to_string(),
            );
        }
    }
    let text =
        std::fs::read_to_string(&path).map_err(|e| format!("Could not read that file: {e}"))?;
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
    let route_is_vpn = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        if !store.state.profiles.iter().any(|p| p.id == profile_id) {
            return Err("That profile no longer exists.".to_string());
        }
        store.state.selected_profile_id = Some(profile_id);
        store.save_state()?;
        matches!(store.state.route, RoutePref::Vpn)
    };
    emit_state(&app);
    if route_is_vpn {
        // Switching profile while connected must reconnect through
        // the new profile (fail-closed), never silently stay on the
        // old tunnel. The frontend used to be responsible for this;
        // the backend owns it now so no caller can forget.
        request_route(app.clone(), RoutePref::Vpn);
    } else {
        refresh_isolation(&app, true);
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
    let Some(profile) = store.state.profiles.iter_mut().find(|p| p.id == profile_id) else {
        return Err("That profile no longer exists.".to_string());
    };
    profile.name = wgconf::sanitize_name(&name, "VPN profile");
    store.save_state()?;
    drop(store);
    emit_state(&app);
    // The profile name drives Auto timezone detection.
    refresh_isolation(&app, true);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn delete_profile(app: AppHandle, profile_id: String) -> Result<Snapshot, String> {
    let reapply_vpn = {
        let state = app.state::<AppState>();
        let mut store = state.store.lock().unwrap();
        let was_selected = store.state.selected_profile_id.as_deref() == Some(profile_id.as_str());
        let route_is_vpn = matches!(store.state.route, RoutePref::Vpn);
        store.state.profiles.retain(|p| p.id != profile_id);
        if was_selected {
            store.state.selected_profile_id = store.state.profiles.first().map(|p| p.id.clone());
        }
        store.vault_remove(&profile_id)?;
        store.save_state()?;
        was_selected && route_is_vpn
    };
    emit_state(&app);
    if reapply_vpn {
        // Never keep a tunnel running on a deleted profile.
        request_route(app.clone(), RoutePref::Vpn);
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
    let x = x.clamp(SIDEBAR_WIDTH, (inner_w - 50.0).max(SIDEBAR_WIDTH));
    let y = y.clamp(TOPBAR_HEIGHT, (inner_h - 50.0).max(TOPBAR_HEIGHT));
    Bounds {
        x,
        y,
        width: width.clamp(50.0, (inner_w - x).max(50.0)),
        height: height.clamp(50.0, (inner_h - y).max(50.0)),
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
        #[cfg(not(any(target_os = "android", target_os = "ios")))]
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
        let traffic_allowed = state.machine.lock().unwrap().traffic_allowed();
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
    let host = media::sanitize_host(&host).ok_or("Invalid site host.")?;
    let test_loopback = test_home_active() && matches!(host.as_str(), "127.0.0.1" | "localhost");
    if !media::valid_kind(&kind) || (!media::host_may_prompt(&host) && !test_loopback) {
        return Err("That permission cannot be granted here.".to_string());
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
    let zoom = zoom.clamp(0.5, 1.5);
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
        #[cfg(not(any(target_os = "android", target_os = "ios")))]
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}

fn lock_app(app: &AppHandle) {
    let state = app.state::<AppState>();
    let enabled = {
        let store = state.store.lock().unwrap();
        store.state.lock_enabled
    };
    if !enabled {
        return;
    }
    *state.locked.lock().unwrap() = true;
    // Account traffic is blocked while locked; the tunnel process
    // may stay up, but nothing flows until unlock re-verifies.
    state.forwarder.set_mode(Upstream::Blocked);
    hide_account_webviews(app);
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
    // Register first: a conflict must be reported, not silently saved.
    register_hotkeys(&app, &hotkey)?;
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

#[cfg(any(target_os = "android", target_os = "ios"))]
fn register_hotkeys(_app: &AppHandle, _hotkey: &str) -> Result<(), String> {
    // No global hotkeys on mobile; the in-app buttons remain.
    Ok(())
}

#[cfg(not(any(target_os = "android", target_os = "ios")))]
fn register_hotkeys(app: &AppHandle, hotkey: &str) -> Result<(), String> {
    use tauri_plugin_global_shortcut::GlobalShortcutExt;
    let manager = app.global_shortcut();
    let _ = manager.unregister_all();
    if hotkey != "off" {
        manager.register(hotkey).map_err(|e| {
            format!("Could not register hotkey {hotkey} (already used by another app?): {e}")
        })?;
    }
    // Lock hotkey is always available when the lock is enabled.
    let _ = manager.register("ctrl+alt+l");
    Ok(())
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
    drop(store);
    emit_state(&app);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn unlock_app(app: AppHandle, password: String) -> Result<Snapshot, String> {
    let state = app.state::<AppState>();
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
    if !lock::verify_password(&password, &hash) {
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
        #[cfg(not(any(target_os = "android", target_os = "ios")))]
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
        if let Some(mut tunnel) = state.tunnel.lock().unwrap().take() {
            tunnel.stop();
        }
        let mut store = state.store.lock().unwrap();
        store.reset()?;
        let account = Account {
            id: uuid::Uuid::new_v4().to_string(),
            name: "Account 1".to_string(),
            profile_id: uuid::Uuid::new_v4().to_string(),
            last_url: None,
        };
        store.state.active_account_id = Some(account.id.clone());
        store.state.accounts.push(account);
        store.save_state()?;
    }
    *app.state::<AppState>().locked.lock().unwrap() = false;
    let _ = ensure_account_webviews(&app);
    emit_state(&app);
    request_route(app.clone(), RoutePref::Direct);
    Ok(snapshot(&app))
}

#[tauri::command]
async fn check_update(app: AppHandle, manual: bool) -> Result<Option<update::UpdateInfo>, String> {
    let enabled = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.check_updates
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
        Ok(info) => Ok(info),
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
            match store.state.route {
                RoutePref::Direct => "direct",
                RoutePref::Vpn => "vpn",
                RoutePref::Manual { .. } => "manual proxy",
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
        create_account_webview(&app, &account)?;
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
    #[cfg(not(any(target_os = "android", target_os = "ios")))]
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

#[tauri::command]
async fn import_backup(app: AppHandle, password: String) -> Result<Snapshot, String> {
    let (tx, rx) = std::sync::mpsc::channel::<Option<String>>();
    let mut builder = app
        .dialog()
        .file()
        .set_title("Choose a Muse Deck backup")
        .add_filter("Muse Deck backup", &["json"]);
    #[cfg(not(any(target_os = "android", target_os = "ios")))]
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
        return Err("Import cancelled.".to_string());
    };
    let text =
        std::fs::read_to_string(&path).map_err(|e| format!("Could not read that file: {e}"))?;
    let payload = backup::decrypt_backup(&text, &password)?;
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
        store.state.lock_enabled = lock_enabled;
        store.state.lock_hash = lock_hash;
        store.state.auto_lock_minutes = auto_lock;
        store.replace_vault_entries(&payload.vault_entries)?;
        store.save_state()?;
    }
    // Close webviews of accounts that no longer exist, create the rest.
    let new_ids: Vec<String> = {
        let state = app.state::<AppState>();
        let store = state.store.lock().unwrap();
        store.state.accounts.iter().map(|a| a.id.clone()).collect()
    };
    for account in &old_accounts {
        if !new_ids.contains(&account.id) {
            #[cfg(not(any(target_os = "android", target_os = "ios")))]
            if let Some(webview) = app.get_webview(&account_label(&account.id)) {
                let _ = webview.close();
            }
        }
    }
    let _ = ensure_account_webviews(&app);
    emit_state(&app);
    toast(
        &app,
        "Backup imported. Muse sign-in sessions are not part of a backup, so sign in again on each account.",
    );
    request_route(app.clone(), imported_route);
    Ok(snapshot(&app))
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
    #[cfg(not(any(target_os = "android", target_os = "ios")))]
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
    let state = app.state::<AppState>();
    if let Some(mut tunnel) = state.tunnel.lock().unwrap().take() {
        tunnel.stop();
    }
    state.forwarder.set_mode(Upstream::Blocked);
    hide_account_webviews(app);
    let pref = {
        let store = state.store.lock().unwrap();
        store.state.route.clone()
    };
    let attempt = {
        let mut attempts = state.reconnect_attempts.lock().unwrap();
        *attempts += 1;
        *attempts
    };
    if pref.is_direct() || attempt > MAX_AUTO_RECONNECTS {
        set_phase(app, Event::Failed);
        set_message(
            app,
            Some(format!(
                "{reason} Automatic reconnect gave up after {MAX_AUTO_RECONNECTS} attempts. Account traffic stays blocked so nothing leaks on your real IP. Try again or switch to Direct."
            )),
        );
        emit_state(app);
        return;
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
    std::thread::spawn(move || {
        // Backoff: 2s, 4s, 8s. If the user picked another route in
        // the meantime, their choice wins and this attempt dies.
        std::thread::sleep(std::time::Duration::from_secs(1u64 << attempt));
        let state = app_clone.state::<AppState>();
        let current_pref = {
            let store = state.store.lock().unwrap();
            store.state.route.clone()
        };
        let phase = state.machine.lock().unwrap().phase;
        if current_pref == pref && phase == Phase::Connecting {
            request_route(app_clone, pref);
        }
    });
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
            let state = app.state::<AppState>();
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
                    let mut tunnel_guard = state.tunnel.lock().unwrap();
                    match tunnel_guard.as_mut() {
                        Some(tunnel) => (true, tunnel.process_exited(), tunnel.pong_ready()),
                        None => (false, false, true), // manual proxy: no tunnel
                    }
                };
                if has_tunnel && process_exited {
                    let _ = health.observe_process_exited();
                    reverify.reset();
                    handle_route_drop(&app, "The VPN engine stopped.");
                    continue;
                }
                if has_tunnel && health.observe_pong(pong_ready) == HealthAction::CrossCheck {
                    let proxy = state.forwarder.proxy_url();
                    let direct_ip = state.direct_ip.lock().unwrap().clone();
                    match ip::probe_public_ip_quick(Some(proxy.as_str())) {
                        Ok(ip) if direct_ip.as_deref() != Some(ip.as_str()) => {
                            // TCP through the tunnel works; only
                            // ICMP is being dropped. Stay connected.
                            *state.public_ip.lock().unwrap() = Some(ip);
                            emit_state(&app);
                        }
                        Ok(_) => {
                            handle_route_drop(
                                &app,
                                "The public IP is back on your real connection, so the route is no longer carrying traffic.",
                            );
                            continue;
                        }
                        Err(_) => {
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
                            if direct_ip.as_deref() == Some(ip.as_str()) {
                                ProbeOutcome::Direct
                            } else {
                                *state.public_ip.lock().unwrap() = Some(ip);
                                ProbeOutcome::Changed
                            }
                        }
                        Err(_) => ProbeOutcome::Failed,
                    };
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
                                    Ok(ip) if direct_ip.as_deref() == Some(ip.as_str()) => {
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
                                    let mut tunnel_guard = state.tunnel.lock().unwrap();
                                    match tunnel_guard.as_mut() {
                                        Some(tunnel) => {
                                            tunnel.process_exited() || !tunnel.pong_ready()
                                        }
                                        None => true,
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
                            if navigation_allowed(&url) {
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
    #[cfg(not(any(target_os = "android", target_os = "ios")))]
    if let Ok(size) = window.inner_size() {
        if let Some(shell) = app.get_webview("shell") {
            let _ = shell.set_position(tauri::PhysicalPosition::new(0, 0));
            let _ = shell.set_size(size);
        }
    }
    #[cfg(any(target_os = "android", target_os = "ios"))]
    let _ = window;
    // The account pane rect changed with the window; ask the shell to
    // re-measure and resend bounds (ResizeObserver alone can miss
    // maximize/restore and DPI transitions).
    let _ = app.emit("refit-bounds", ());
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let builder = tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_opener::init());
    // Single-instance + global hotkeys are desktop-only plugins; on
    // mobile the OS owns the single task and there is no global key
    // capture. iOS prototype: shell must compile without them.
    #[cfg(not(any(target_os = "android", target_os = "ios")))]
    let builder = builder
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            if let Some(window) = app.get_window("main") {
                let _ = window.unminimize();
                let _ = window.show();
                let _ = window.set_focus();
            }
        }))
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
        );
    builder
        .setup(|app| {
            let data_dir = app.path().app_data_dir().expect("app data dir must exist");
            let mut store = Store::load(data_dir);
            if store.state.accounts.is_empty() {
                let account = Account {
                    id: uuid::Uuid::new_v4().to_string(),
                    name: "Account 1".to_string(),
                    profile_id: uuid::Uuid::new_v4().to_string(),
                    last_url: None,
                };
                store.state.active_account_id = Some(account.id.clone());
                store.state.accounts.push(account);
                let _ = store.save_state();
            }
            let initial_route = store.state.route.clone();
            let start_locked = store.state.lock_enabled;
            let initial_hotkey = store.state.hotkey.clone();
            let leak_port = leak::start_server().unwrap_or(0);
            // The forwarder starts Blocked; the restored route must be
            // verified before any account traffic flows.
            let forwarder = Forwarder::start().expect("local route forwarder must start");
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
                tunnel: Mutex::new(None),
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
                #[cfg(target_os = "windows")]
                browser_args: browser_args.clone(),
            });

            #[cfg(any(target_os = "android", target_os = "ios"))]
            let window = tauri::WebviewWindowBuilder::new(
                app,
                "main",
                WebviewUrl::App("index.html".into()),
            )
            .title("Muse Deck")
            .build()?;
            let window = app
                .get_window("main")
                .expect("main window exists after build");
            #[cfg(not(any(target_os = "android", target_os = "ios")))]
            let window = WindowBuilder::new(app, "main")
                .title("Muse Deck")
                .inner_size(1280.0, 800.0)
                .min_inner_size(900.0, 600.0)
                .build()?;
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
            let mut shell = WebviewBuilder::<tauri::Wry>::new("shell", WebviewUrl::App("index.html".into()));
            #[cfg(target_os = "windows")]
            {
                if let Ok(proxy_url) = Url::parse(&forwarder.proxy_url()) {
                    shell = shell.proxy_url(proxy_url);
                }
                shell = shell.additional_browser_args(&browser_args);
            }
            #[cfg(not(any(target_os = "android", target_os = "ios")))]
            window.add_child(
                shell,
                LogicalPosition::new(0.0, 0.0),
                LogicalSize::new(1280.0, 800.0),
            )?;
            #[cfg(any(target_os = "android", target_os = "ios"))]
            let _ = shell;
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
                            // Close-to-tray is opt-in (default off):
                            // only hide instead of quitting when the
                            // user enabled it and a tray icon exists.
                            let state = app_handle.state::<AppState>();
                            let close_to_tray = {
                                let store = state.store.lock().unwrap();
                                store.state.close_to_tray
                            };
                            #[cfg(not(any(target_os = "android", target_os = "ios")))]
                            let tray_exists = app_handle.tray_by_id("main").is_some();
                            #[cfg(any(target_os = "android", target_os = "ios"))]
                            let tray_exists = false;
                            if close_to_tray && tray_exists {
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
                set_message(app.handle(), Some(e));
            }
            hide_account_webviews(app.handle());

            // Tray icon: best-effort. On Linux it may be unavailable
            // (no StatusNotifier host) — degrade honestly, never crash.
            // Desktop only: iOS/Android have no system tray.
            #[cfg(not(any(target_os = "android", target_os = "ios")))]
            {
                use tauri::menu::{Menu, MenuItem};
                use tauri::tray::TrayIconBuilder;
                let show = MenuItem::with_id(app, "show", "Show Muse Deck", true, None::<&str>);
                let toggle = MenuItem::with_id(app, "toggle-vpn", "Toggle VPN", true, None::<&str>);
                let lock = MenuItem::with_id(app, "lock", "Lock now", true, None::<&str>);
                let quit = MenuItem::with_id(app, "quit", "Quit", true, None::<&str>);
                if let (Ok(show), Ok(toggle), Ok(lock), Ok(quit)) = (show, toggle, lock, quit) {
                    if let Ok(menu) = Menu::with_items(app, &[&show, &toggle, &lock, &quit]) {
                        let mut tray = TrayIconBuilder::with_id("main")
                            .menu(&menu)
                            .tooltip("Muse Deck")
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
            rename_account,
            delete_account,
            set_modal_open,
            import_profile,
            import_profile_text,
            select_profile,
            rename_profile,
            delete_profile,
            set_manual_password,
            set_theme,
            set_ui_language,
            complete_onboarding,
            set_view_bounds,
            nav_action,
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
            open_leak_test,
            export_backup,
            import_backup,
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
                    if let Some(mut tunnel) = state.tunnel.lock().unwrap().take() {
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
        assert_eq!(b.x, SIDEBAR_WIDTH);
        assert_eq!(b.y, TOPBAR_HEIGHT);
        assert_eq!(b.x + b.width, 1280.0);
        assert_eq!(b.y + b.height, 800.0);
        // A correct rect passes through unchanged.
        let b = clamp_bounds(320.0, 53.0, 960.0, 747.0, 1280.0, 800.0);
        assert_eq!((b.x, b.y, b.width, b.height), (320.0, 53.0, 960.0, 747.0));
        // Minimum window.
        let b = clamp_bounds(320.0, 53.0, 580.0, 547.0, 900.0, 600.0);
        assert_eq!(b.x + b.width, 900.0);
        assert_eq!(b.y + b.height, 600.0);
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
