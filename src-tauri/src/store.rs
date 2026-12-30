//! Persistent state and the encrypted profile vault.
//!
//! `state.json` holds accounts, VPN profile metadata, and preferences —
//! never secrets. `vault.json` holds imported `.conf` texts and the manual
//! proxy password, encrypted with AES-256-GCM using a random key kept in
//! the OS keychain (Windows Credential Manager / macOS Keychain / Linux
//! Secret Service, via the `keyring` crate's platform store features —
//! without those features keyring silently uses an in-memory mock and
//! the key dies with the process; that was the v0.1.4 field bug). If no
//! keychain is available, entries fall back to plaintext with a loud
//! flag the UI shows as a warning; the file permissions are still
//! restricted on Unix.
//!
//! Each vault entry carries its own encoding prefix (`enc1:` /
//! `plain1:`), so a keychain that appears or disappears between runs
//! can never flip the interpretation of unrelated entries. Unprefixed
//! entries are legacy (v0.1.4 and earlier) and follow the file-level
//! `encrypted` flag. An entry that cannot be decrypted is reported as
//! needing re-import instead of failing the route forever.
//!
//! Writes are atomic (tmp file + rename). A corrupt file is backed up to
//! `*.corrupt-<timestamp>` and the app starts from defaults instead of
//! crashing.

use crate::autoapprove::{AutoApproveConfig, LogEntry as AutoApproveLogEntry};
use crate::isolation::IsolationSettings;
use crate::media::MediaPermission;
use crate::organize::{AccountFolder, Project};
use crate::route::RoutePref;
use base64::Engine;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Account {
    pub id: String,
    pub name: String,
    /// UUID bytes identify the isolated browser profile
    /// (WebView2 named profile / WKWebsiteDataStore / Linux data dir).
    pub profile_id: String,
    pub last_url: Option<String>,
    /// Optional sign-in e-mail for autofill on the muse.ai login
    /// screen (e-mail field only; a Muse password is never stored).
    /// Absent in state written by v0.1.7 and earlier.
    #[serde(default)]
    pub email: Option<String>,
    /// Whether the stored e-mail may be autofilled. Deleting the
    /// e-mail removes it entirely; this switch only pauses filling.
    #[serde(default = "default_true")]
    pub email_autofill: bool,
    /// Last time this account was opened/switched to (unix secs).
    /// Shown as "last active"; Muse Deck has no stable, supported
    /// source for per-account quota/credits, so it never invents
    /// such numbers — session status + last active is the honest
    /// signal it can offer.
    #[serde(default)]
    pub last_active_at: Option<u64>,
    /// Sleeping accounts have no webview: memory is freed, the
    /// isolated profile (login session) stays on disk, and one
    /// click wakes the account through the same route/isolation.
    /// Persisted so a restart does not wake everything at once.
    #[serde(default)]
    pub sleeping: bool,
    /// Pinned accounts stay at the top of the sidebar (the shell
    /// orders pinned first; the stored order itself is untouched).
    /// Absent in older state files: unpinned.
    #[serde(default)]
    pub pinned: bool,
    /// Auto-approve for muse.ai approval cards. Off by default
    /// for every account; absent in older state files = off with
    /// empty trust lists (see `autoapprove.rs`).
    #[serde(default)]
    pub auto_approve: AutoApproveConfig,
    /// Folder this account is grouped under, or None for the
    /// ungrouped list. Deleting the folder clears this; the
    /// account itself is never deleted with its folder.
    #[serde(default)]
    pub folder_id: Option<String>,
    /// Last usage read off this account's own Muse Usage screen
    /// (weekly percent used + additional/referral millions left).
    /// Persisted: sleeping or restarting must not make the token
    /// line vanish. Null until that screen has been seen; never
    /// estimated.
    #[serde(default)]
    pub weekly_used_pct: Option<u8>,
    #[serde(default)]
    pub additional_millions: Option<u64>,
}

/// Metadata for an optional alternative-route profile (VLESS/VMess
/// link or SSH tunnel). The secret half (link text, password, private
/// key) lives in the encrypted vault under the same id; this struct
/// is safe to show in the UI.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AltProfileMeta {
    pub id: String,
    pub name: String,
    /// "vless" | "vmess" | "ssh"
    pub kind: String,
    pub host: String,
    pub port: u16,
    /// Non-secret one-liner, e.g. "VLESS · WebSocket + TLS" or
    /// "SSH · user@vps.example.com".
    pub summary: String,
    /// Hash of the stored secret, for duplicate detection.
    #[serde(default)]
    pub config_hash: Option<String>,
    /// SSH only: login username (not a secret).
    #[serde(default)]
    pub username: Option<String>,
    /// SSH only: trusted host-key fingerprint (TOFU). None until the
    /// first successful connection records it.
    #[serde(default)]
    pub host_key_fingerprint: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VpnProfileMeta {
    pub id: String,
    pub name: String,
    pub provider: String,
    pub endpoint_host: String,
    pub endpoint_port: u16,
    /// Hash of the imported config text, for duplicate detection.
    /// Absent in state written by v0.1.3 and earlier.
    #[serde(default)]
    pub config_hash: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct State {
    pub accounts: Vec<Account>,
    pub active_account_id: Option<String>,
    pub profiles: Vec<VpnProfileMeta>,
    pub selected_profile_id: Option<String>,
    pub route: RoutePref,
    pub theme: String, // "auto" | "light" | "dark"
    /// Privacy isolation (timezone/language/geolocation/WebRTC).
    /// Absent in older state files: defaults apply.
    #[serde(default)]
    pub isolation: IsolationSettings,
    /// Account page zoom factor (0.5..=1.5).
    #[serde(default = "default_zoom")]
    pub zoom: f64,
    /// Check GitHub Releases for a newer version on startup.
    #[serde(default = "default_true")]
    pub check_updates: bool,
    /// Close button hides to tray instead of quitting. Default
    /// ON: Tim Drama runs in the background (VPS worker / monitor)
    /// so closing the window must not stop the room; quitting for
    /// real is the tray menu's Quit. An explicit saved false from
    /// an older install is still respected.
    #[serde(default = "default_true")]
    pub close_to_tray: bool,
    /// Global hotkey that toggles the VPN: "ctrl+alt+v" |
    /// "ctrl+shift+v" | "alt+v" | "off".
    #[serde(default = "default_hotkey")]
    pub hotkey: String,
    /// Optional app lock (off by default). Only the Argon2id PHC
    /// hash is stored, never the password.
    #[serde(default)]
    pub lock_enabled: bool,
    #[serde(default)]
    pub lock_hash: Option<String>,
    /// Auto-lock after this many idle minutes; 0 = never.
    #[serde(default)]
    pub auto_lock_minutes: u32,
    /// Stored microphone/camera decisions per account+host+kind
    /// ("allow" | "block"). Absent in older state files.
    #[serde(default)]
    pub media_permissions: Vec<MediaPermission>,
    /// App UI language: "en" | "id". None = never chosen (the shell
    /// follows the system language until the user picks). This is
    /// only the app's own interface language, unrelated to the
    /// privacy-isolation language account pages see.
    #[serde(default)]
    pub ui_language: Option<String>,
    /// Onboarding tour finished or skipped. The tour only auto-runs
    /// on a fresh install; afterwards it is menu-only.
    #[serde(default)]
    pub tour_done: bool,
    /// Version whose "What's new" tour the user already dismissed
    /// (e.g. "0.4.0"). None in state files from before the feature:
    /// an existing user updating sees the tour once, then this is
    /// set and it never shows again for that version.
    #[serde(default)]
    pub whats_new_seen_version: Option<String>,
    /// First-run onboarding (language picker -> tour) state.
    /// `Some(false)` only on a fresh install that has not finished
    /// onboarding; `None` in state files written before v0.1.7 means
    /// an existing user, who must never be forced through it.
    #[serde(default)]
    pub onboarded: Option<bool>,
    /// Optional alternative-route profiles (VLESS/VMess/SSH). The
    /// default route stays WireGuard; these only exist when the user
    /// adds them under "Other route options".
    #[serde(default)]
    pub alt_profiles: Vec<AltProfileMeta>,
    /// Update version the user chose to skip ("Skip this version").
    /// A newer release than this is offered again; a manual check
    /// always shows the result.
    #[serde(default)]
    pub skipped_update_version: Option<String>,
    /// Custom download folder; None = the OS Downloads folder.
    #[serde(default)]
    pub download_dir: Option<String>,
    /// System notifications for app events (route drop/reconnect,
    /// update available, download finished). Never chat content.
    #[serde(default = "default_true")]
    pub notifications_enabled: bool,
    /// Short sound with those notifications (on by default; an
    /// explicit choice in an existing state file always wins).
    #[serde(default = "default_true")]
    pub notification_sound: bool,
    /// Wide-window sidebar column shown (the ☰ toggle). Narrow
    /// windows always start with the drawer closed regardless; this
    /// preference is what a wide window returns to.
    #[serde(default = "default_true")]
    pub sidebar_open: bool,
    /// Recent app events, oldest first, capped at ACTIVITY_CAP.
    /// Details are machine labels only (route kind, profile kind,
    /// update version, file extension) — never account names,
    /// e-mails, file names/paths, hosts, IPs, or chat content.
    #[serde(default)]
    pub activity: Vec<ActivityEntry>,
    /// Auto-approve click log, oldest first, capped. Unlike the
    /// activity log this one carries the card summary the user
    /// asked to be able to review; it never leaves the device.
    #[serde(default)]
    pub auto_approve_log: Vec<AutoApproveLogEntry>,
    /// Account folders (sidebar groups), in display order.
    /// Absent in older state files: no folders.
    #[serde(default)]
    pub folders: Vec<AccountFolder>,
    /// Projects with saved side chats, in display order.
    #[serde(default)]
    pub projects: Vec<Project>,
}

/// One activity-log entry. `ts` is unix seconds; `account_id` is
/// the account the event belongs to (kept after deletion so the
/// log stays truthful) or None for app-wide events.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActivityEntry {
    pub ts: u64,
    pub kind: String,
    #[serde(default)]
    pub account_id: Option<String>,
    #[serde(default)]
    pub detail: String,
}

pub const ACTIVITY_CAP: usize = 200;

/// The only activity kinds that may be recorded or loaded. A
/// whitelist keeps hand-edited/backup state from smuggling
/// arbitrary strings into the shell's activity view.
pub const ACTIVITY_KINDS: &[&str] = &[
    "account-added",
    "account-deleted",
    "account-sleep",
    "account-wake",
    "route-change",
    "profile-import",
    "update-found",
    "download-done",
];

impl State {
    pub fn set_account_pinned(&mut self, account_id: &str, pinned: bool) -> Result<(), String> {
        let Some(account) = self.accounts.iter_mut().find(|a| a.id == account_id) else {
            return Err("That account no longer exists.".to_string());
        };
        account.pinned = pinned;
        Ok(())
    }

    /// Repair folder/project data + references (load, backup,
    /// undo-restore). See organize::sanitize.
    pub fn sanitize_organize(&mut self) {
        let account_ids: std::collections::HashSet<String> =
            self.accounts.iter().map(|a| a.id.clone()).collect();
        let mut membership: Vec<(String, Option<String>)> = self
            .accounts
            .iter()
            .map(|a| (a.id.clone(), a.folder_id.clone()))
            .collect();
        crate::organize::sanitize(
            &mut self.folders,
            &mut self.projects,
            &account_ids,
            &mut membership,
        );
        for (account, (_, folder_id)) in self.accounts.iter_mut().zip(membership) {
            account.folder_id = folder_id;
        }
    }

    /// An account is gone: clear every organize reference to it.
    /// Saved chats stay (marked account-gone) so the user can fix
    /// or delete them; nothing keeps pointing at a dead id.
    pub fn forget_account_references(&mut self, account_id: &str) {
        for project in &mut self.projects {
            for chat in &mut project.chats {
                if chat.account_id == account_id {
                    chat.account_id = String::new();
                }
            }
        }
    }

    /// Append one event, dropping the oldest beyond the cap.
    /// Returns false (and records nothing) for a kind outside the
    /// whitelist. Detail is truncated and stripped of control
    /// characters as a backstop; callers only pass machine labels.
    pub fn record_activity(
        &mut self,
        kind: &str,
        account_id: Option<&str>,
        detail: &str,
        ts: u64,
    ) -> bool {
        if !ACTIVITY_KINDS.contains(&kind) {
            return false;
        }
        self.activity.push(ActivityEntry {
            ts,
            kind: kind.to_string(),
            account_id: account_id.map(str::to_string),
            detail: sanitize_activity_detail(detail),
        });
        self.trim_activity();
        true
    }

    /// Repair activity loaded from disk or a backup: known kinds
    /// only, clean details, newest ACTIVITY_CAP entries kept.
    pub fn sanitize_activity(&mut self) {
        self.activity
            .retain(|entry| ACTIVITY_KINDS.contains(&entry.kind.as_str()));
        for entry in &mut self.activity {
            entry.detail = sanitize_activity_detail(&entry.detail);
        }
        self.trim_activity();
    }

    fn trim_activity(&mut self) {
        if self.activity.len() > ACTIVITY_CAP {
            let excess = self.activity.len() - ACTIVITY_CAP;
            self.activity.drain(..excess);
        }
    }
}

fn sanitize_activity_detail(detail: &str) -> String {
    detail
        .chars()
        .filter(|c| !c.is_control())
        .take(120)
        .collect()
}

fn default_true() -> bool {
    true
}

fn default_hotkey() -> String {
    "ctrl+alt+v".to_string()
}

fn default_zoom() -> f64 {
    1.0
}

impl Default for State {
    fn default() -> Self {
        State {
            accounts: Vec::new(),
            active_account_id: None,
            profiles: Vec::new(),
            selected_profile_id: None,
            route: RoutePref::Direct,
            theme: "auto".to_string(),
            isolation: IsolationSettings::default(),
            zoom: 1.0,
            check_updates: true,
            close_to_tray: true,
            hotkey: default_hotkey(),
            lock_enabled: false,
            lock_hash: None,
            auto_lock_minutes: 0,
            media_permissions: Vec::new(),
            ui_language: None,
            tour_done: false,
            whats_new_seen_version: None,
            onboarded: None,
            alt_profiles: Vec::new(),
            skipped_update_version: None,
            download_dir: None,
            notifications_enabled: true,
            notification_sound: true,
            sidebar_open: true,
            activity: Vec::new(),
            auto_approve_log: Vec::new(),
            folders: Vec::new(),
            projects: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
struct VaultFile {
    version: u32,
    /// Legacy flag: whether *unprefixed* entries (written by v0.1.4
    /// and earlier) are encrypted. New entries carry their own
    /// `enc1:` / `plain1:` prefix and ignore this flag.
    encrypted: bool,
    /// profile id -> sealed conf text; plus "__manual_proxy_password".
    entries: BTreeMap<String, String>,
}

/// One safe path component for an account id. Ids are UUIDs the app
/// generated, but state can also arrive via backup import: an id
/// like "../../Documents" must never turn delete/clear-profile
/// into a recursive delete outside the profiles folder. Unsafe ids
/// map to a stable hashed folder instead.
pub fn safe_id_component(id: &str) -> String {
    if !id.is_empty()
        && id.len() <= 128
        && id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_'))
    {
        id.to_string()
    } else {
        // FNV-1a, same as the config-hash helper: naming only.
        let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
        for byte in id.bytes() {
            hash ^= byte as u64;
            hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
        }
        format!("invalid-{hash:016x}")
    }
}

const ENC_PREFIX: &str = "enc1:";
const PLAIN_PREFIX: &str = "plain1:";

/// Health of one vault entry, for recovery UX. `Undecryptable` means
/// the entry exists but the current key cannot open it (the v0.1.4
/// mock-keychain bug, a changed keychain, or corruption): the only
/// honest fix is re-importing that profile once.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VaultEntryStatus {
    Missing,
    Ok,
    Undecryptable,
}

pub const MANUAL_PASSWORD_KEY: &str = "__manual_proxy_password";
const KEYRING_SERVICE: &str = "muse-deck";
const KEYRING_USER: &str = "vault-key";

pub struct Store {
    dir: PathBuf,
    pub state: State,
    /// True when no state.json existed at load: a fresh install,
    /// the only case that gets the language picker + tour.
    pub fresh_install: bool,
    vault: VaultFile,
    vault_key: Option<[u8; 32]>,
    pub warnings: Vec<String>,
}

fn atomic_write(path: &Path, contents: &str) -> std::io::Result<()> {
    use std::io::Write;
    // Unique tmp name + create_new: the old fixed "<name>.tmp" was
    // a predictable path a pre-planted symlink could redirect
    // (vault contents included), and write-then-chmod left a window
    // with default permissions. fsync before rename so a crash
    // cannot leave a renamed-but-empty state/vault file.
    let dir = path.parent().unwrap_or_else(|| Path::new("."));
    let stem = path
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_else(|| "state".to_string());
    let mut tmp = None;
    let mut file = None;
    for _ in 0..16 {
        let candidate = dir.join(format!(".{stem}.{}.tmp", uuid::Uuid::new_v4().simple()));
        let mut options = std::fs::OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        match options.open(&candidate) {
            Ok(opened) => {
                tmp = Some(candidate);
                file = Some(opened);
                break;
            }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e),
        }
    }
    let (Some(tmp), Some(mut file)) = (tmp, file) else {
        return Err(std::io::Error::new(
            std::io::ErrorKind::AlreadyExists,
            "could not create a temporary file",
        ));
    };
    let write_result = file
        .write_all(contents.as_bytes())
        .and_then(|()| file.sync_all());
    drop(file);
    if let Err(e) = write_result {
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }
    match std::fs::rename(&tmp, path) {
        Ok(()) => Ok(()),
        Err(first) => {
            // Some Windows/filesystem combinations refuse to rename
            // over an existing file. Remove the destination and retry
            // once instead of silently keeping the old state.
            if path.exists() {
                let _ = std::fs::remove_file(path);
                let result = std::fs::rename(&tmp, path);
                if result.is_err() {
                    let _ = std::fs::remove_file(&tmp);
                }
                result
            } else {
                let _ = std::fs::remove_file(&tmp);
                Err(first)
            }
        }
    }
}

fn backup_corrupt(path: &Path) {
    let ts = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let backup = path.with_extension(format!("corrupt-{ts}"));
    let _ = std::fs::rename(path, backup);
}

fn load_json<T: serde::de::DeserializeOwned + Default>(
    path: &Path,
    warnings: &mut Vec<String>,
) -> T {
    match std::fs::read_to_string(path) {
        Ok(text) => match serde_json::from_str::<T>(&text) {
            Ok(value) => value,
            Err(_) => {
                backup_corrupt(path);
                warnings.push(format!(
                    "{} was corrupt and has been backed up; starting from defaults.",
                    path.file_name().unwrap_or_default().to_string_lossy()
                ));
                T::default()
            }
        },
        // A missing file is a fresh install. Any other read error must
        // be loud: silently starting from defaults would let the next
        // save overwrite the user's real profiles/accounts.
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => T::default(),
        Err(e) => {
            // Move the unreadable file aside too: starting from
            // defaults means the next save would otherwise overwrite
            // the user's real data in place, warning notwithstanding.
            backup_corrupt(path);
            warnings.push(format!(
                "{} could not be read ({e}); it was backed up and the app is starting from defaults.",
                path.file_name().unwrap_or_default().to_string_lossy()
            ));
            T::default()
        }
    }
}

/// Where the vault key lives between runs. The real implementation is
/// the OS keychain; tests use a persistent fake to prove restart
/// behaviour without touching the developer's keychain.
pub trait VaultKeyStore {
    /// Ok(Some) = stored key, Ok(None) = no entry yet,
    /// Err = store unavailable (locked, no Secret Service, ...).
    fn get(&self) -> Result<Option<String>, String>;
    fn set(&self, value: &str) -> Result<(), String>;
}

struct OsKeychain;

impl VaultKeyStore for OsKeychain {
    fn get(&self) -> Result<Option<String>, String> {
        let entry =
            keyring::Entry::new(KEYRING_SERVICE, KEYRING_USER).map_err(|e| e.to_string())?;
        match entry.get_password() {
            Ok(encoded) => Ok(Some(encoded)),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(e) => Err(e.to_string()),
        }
    }

    fn set(&self, value: &str) -> Result<(), String> {
        let entry =
            keyring::Entry::new(KEYRING_SERVICE, KEYRING_USER).map_err(|e| e.to_string())?;
        entry.set_password(value).map_err(|e| e.to_string())
    }
}

fn decode_key(encoded: &str) -> Option<[u8; 32]> {
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(encoded.trim())
        .ok()?;
    bytes.try_into().ok()
}

/// Get or create the vault key in the key store.
/// Returns None when no keychain is available (caller falls back loudly).
///
/// A stored value that is not a valid key is replaced: nothing could
/// ever be decrypted with it, and keeping it would wedge every future
/// import. A store that errors (locked keychain, no Secret Service)
/// is *not* overwritten — the real key may still be in there.
fn load_vault_key_from(store: &dyn VaultKeyStore) -> Option<[u8; 32]> {
    match store.get() {
        Ok(Some(encoded)) => {
            if let Some(key) = decode_key(&encoded) {
                return Some(key);
            }
            create_vault_key(store)
        }
        Ok(None) => create_vault_key(store),
        Err(_) => None,
    }
}

fn create_vault_key(store: &dyn VaultKeyStore) -> Option<[u8; 32]> {
    let mut key = [0u8; 32];
    rand::fill(&mut key);
    let encoded = base64::engine::general_purpose::STANDARD.encode(key);
    store.set(&encoded).ok()?;
    // Read back: a store that accepts the write but cannot return the
    // same value would silently orphan everything sealed with this
    // key on the next restart. Treat that as "no keychain".
    match store.get() {
        Ok(Some(read_back)) if decode_key(&read_back) == Some(key) => Some(key),
        _ => None,
    }
}

fn seal(key: &[u8; 32], plaintext: &str) -> Result<String, String> {
    use aes_gcm::aead::{Aead, KeyInit};
    let cipher = aes_gcm::Aes256Gcm::new_from_slice(key).map_err(|e| e.to_string())?;
    let mut nonce = [0u8; 12];
    rand::fill(&mut nonce);
    let ciphertext = cipher
        .encrypt(aes_gcm::Nonce::from_slice(&nonce), plaintext.as_bytes())
        .map_err(|_| "Encryption failed.".to_string())?;
    let mut blob = nonce.to_vec();
    blob.extend_from_slice(&ciphertext);
    Ok(base64::engine::general_purpose::STANDARD.encode(blob))
}

fn unseal(key: &[u8; 32], encoded: &str) -> Result<String, String> {
    use aes_gcm::aead::{Aead, KeyInit};
    let blob = base64::engine::general_purpose::STANDARD
        .decode(encoded)
        .map_err(|_| "Stored profile is corrupt.".to_string())?;
    if blob.len() <= 12 {
        return Err("Stored profile is corrupt.".to_string());
    }
    let cipher = aes_gcm::Aes256Gcm::new_from_slice(key).map_err(|e| e.to_string())?;
    let plaintext = cipher
        .decrypt(aes_gcm::Nonce::from_slice(&blob[..12]), &blob[12..])
        .map_err(|_| "Could not decrypt the stored profile (keychain key changed?).".to_string())?;
    String::from_utf8(plaintext).map_err(|_| "Stored profile is corrupt.".to_string())
}

impl Store {
    pub fn load(dir: PathBuf) -> Store {
        Store::load_with_key_store(dir, &OsKeychain)
    }

    pub fn load_with_key_store(dir: PathBuf, key_store: &dyn VaultKeyStore) -> Store {
        let _ = std::fs::create_dir_all(&dir);
        let mut warnings = Vec::new();
        let fresh_install = !dir.join("state.json").exists();
        let mut state: State = load_json(&dir.join("state.json"), &mut warnings);
        if fresh_install && state.onboarded.is_none() {
            // Persisted with the first save, so killing the app
            // mid-picker still resumes onboarding next launch.
            state.onboarded = Some(false);
        }
        let vault: VaultFile = load_json(&dir.join("vault.json"), &mut warnings);
        let vault_key = load_vault_key_from(key_store);
        if vault_key.is_none() {
            warnings.push(
                "OS keychain is unavailable on this device. VPN configs are stored unencrypted in the app data folder (file permissions restricted). Keep that folder private."
                    .to_string(),
            );
        }
        Store {
            dir,
            state,
            fresh_install,
            vault,
            vault_key,
            warnings,
        }
    }

    pub fn encryption_available(&self) -> bool {
        self.vault_key.is_some()
    }

    pub fn save_state(&self) -> Result<(), String> {
        let text = serde_json::to_string_pretty(&self.state).map_err(|e| e.to_string())?;
        atomic_write(&self.dir.join("state.json"), &text).map_err(|e| e.to_string())
    }

    fn save_vault(&self) -> Result<(), String> {
        let text = serde_json::to_string_pretty(&self.vault).map_err(|e| e.to_string())?;
        atomic_write(&self.dir.join("vault.json"), &text).map_err(|e| e.to_string())
    }

    pub fn vault_put(&mut self, key: &str, plaintext: &str) -> Result<(), String> {
        // Per-entry prefix: never touch the legacy file-level flag, so
        // writing one entry can never change how the others decode.
        let stored = match &self.vault_key {
            Some(k) => format!("{ENC_PREFIX}{}", seal(k, plaintext)?),
            None => format!("{PLAIN_PREFIX}{plaintext}"),
        };
        self.vault.version = 2;
        // Roll back the in-memory change when the save fails, so a
        // later unrelated save cannot persist a change the caller
        // was told had failed.
        let previous = self.vault.entries.insert(key.to_string(), stored);
        match self.save_vault() {
            Ok(()) => Ok(()),
            Err(e) => {
                match previous {
                    Some(value) => {
                        self.vault.entries.insert(key.to_string(), value);
                    }
                    None => {
                        self.vault.entries.remove(key);
                    }
                }
                Err(e)
            }
        }
    }

    fn decode_entry(&self, stored: &str) -> Result<String, String> {
        if let Some(sealed) = stored.strip_prefix(ENC_PREFIX) {
            let Some(k) = &self.vault_key else {
                return Err(
                    "This profile is encrypted but the OS keychain is unavailable right now."
                        .to_string(),
                );
            };
            unseal(k, sealed)
        } else if let Some(plain) = stored.strip_prefix(PLAIN_PREFIX) {
            Ok(plain.to_string())
        } else if self.vault.encrypted {
            // Legacy entry (v0.1.4 and earlier): file-level flag rules.
            let Some(k) = &self.vault_key else {
                return Err(
                    "This profile is encrypted but the OS keychain is unavailable right now."
                        .to_string(),
                );
            };
            unseal(k, stored)
        } else {
            Ok(stored.to_string())
        }
    }

    pub fn vault_get(&self, key: &str) -> Result<Option<String>, String> {
        let Some(stored) = self.vault.entries.get(key) else {
            return Ok(None);
        };
        Ok(Some(self.decode_entry(stored)?))
    }

    pub fn vault_entry_status(&self, key: &str) -> VaultEntryStatus {
        match self.vault.entries.get(key) {
            None => VaultEntryStatus::Missing,
            Some(stored) => match self.decode_entry(stored) {
                Ok(_) => VaultEntryStatus::Ok,
                Err(_) => VaultEntryStatus::Undecryptable,
            },
        }
    }

    /// A profile needs re-import when its stored config is missing or
    /// cannot be decrypted with the current keychain key.
    pub fn profile_needs_reimport(&self, profile_id: &str) -> bool {
        self.vault_entry_status(profile_id) != VaultEntryStatus::Ok
    }

    pub fn vault_remove(&mut self, key: &str) -> Result<(), String> {
        let previous = self.vault.entries.remove(key);
        match self.save_vault() {
            Ok(()) => Ok(()),
            Err(e) => {
                if let Some(value) = previous {
                    self.vault.entries.insert(key.to_string(), value);
                }
                Err(e)
            }
        }
    }

    /// All vault entries decrypted, for encrypted-backup export.
    /// Entries that cannot be decrypted are skipped and reported.
    pub fn export_vault_entries(&self) -> (std::collections::BTreeMap<String, String>, usize) {
        let mut out = std::collections::BTreeMap::new();
        let mut skipped = 0;
        for key in self.vault.entries.keys() {
            match self.vault_get(key) {
                Ok(Some(value)) => {
                    out.insert(key.clone(), value);
                }
                _ => skipped += 1,
            }
        }
        (out, skipped)
    }

    /// Replace all vault entries (backup import). Entries are
    /// re-sealed with the current keychain key.
    pub fn replace_vault_entries(
        &mut self,
        entries: &std::collections::BTreeMap<String, String>,
    ) -> Result<(), String> {
        // Build the sealed replacement first, then swap + save
        // once. The old clear-then-put-each version saved after
        // every entry, so a failure mid-import left a half-replaced
        // vault on disk under the old state.
        let mut sealed = std::collections::BTreeMap::new();
        for (key, value) in entries {
            let stored = match &self.vault_key {
                Some(k) => format!("{ENC_PREFIX}{}", seal(k, value)?),
                None => format!("{PLAIN_PREFIX}{value}"),
            };
            sealed.insert(key.clone(), stored);
        }
        let previous = std::mem::replace(&mut self.vault.entries, sealed);
        self.vault.version = 2;
        match self.save_vault() {
            Ok(()) => Ok(()),
            Err(e) => {
                self.vault.entries = previous;
                Err(e)
            }
        }
    }

    /// Wipe state + vault back to defaults (forgot-lock-password
    /// reset). Browser profile data is handled by the caller.
    pub fn reset(&mut self) -> Result<(), String> {
        self.state = State::default();
        self.vault = VaultFile::default();
        self.save_state()?;
        self.save_vault()
    }

    /// Directory holding one account's browser profile on Linux
    /// (Windows/macOS use profile identifiers instead).
    pub fn account_data_dir(&self, account_id: &str) -> PathBuf {
        self.dir
            .join("profiles")
            .join(safe_id_component(account_id))
    }

    pub fn runtime_dir(&self) -> PathBuf {
        self.dir.join("runtime")
    }

    pub fn data_dir(&self) -> &Path {
        &self.dir
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seal_unseal_roundtrip_and_tamper_detection() {
        let key = [7u8; 32];
        let sealed = seal(&key, "[Interface]\nPrivateKey = secret").unwrap();
        assert!(!sealed.contains("secret"));
        assert_eq!(
            unseal(&key, &sealed).unwrap(),
            "[Interface]\nPrivateKey = secret"
        );
        let wrong = [8u8; 32];
        assert!(unseal(&wrong, &sealed).is_err());
        assert!(unseal(&key, "not-base64!!").is_err());
    }

    #[test]
    fn account_data_dir_cannot_escape_profiles_folder() {
        let store = Store::load(
            std::env::temp_dir().join(format!("muse-deck-test-{}", uuid::Uuid::new_v4())),
        );
        let normal = store.account_data_dir("11111111-1111-4111-8111-111111111111");
        assert!(normal.ends_with("11111111-1111-4111-8111-111111111111"));
        for evil in ["../../Documents", "..\\..\\Windows", "/etc", "a/b", ""] {
            let dir = store.account_data_dir(evil);
            assert_eq!(
                dir.parent().unwrap().file_name().unwrap(),
                "profiles",
                "{evil:?} escaped: {dir:?}"
            );
        }
    }

    #[test]
    fn atomic_write_replaces_and_leaves_no_tmp() {
        let dir = std::env::temp_dir().join(format!("muse-deck-test-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("state.json");
        atomic_write(&path, "one").unwrap();
        atomic_write(&path, "two").unwrap();
        assert_eq!(std::fs::read_to_string(&path).unwrap(), "two");
        let leftovers: Vec<_> = std::fs::read_dir(&dir)
            .unwrap()
            .filter_map(|e| e.ok())
            .filter(|e| e.file_name().to_string_lossy().contains(".tmp"))
            .collect();
        assert!(leftovers.is_empty(), "{leftovers:?}");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(&path).unwrap().permissions().mode();
            assert_eq!(mode & 0o777, 0o600);
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn corrupt_state_is_backed_up_not_fatal() {
        let dir = std::env::temp_dir().join(format!("muse-deck-test-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("state.json"), "{broken json").unwrap();
        let mut warnings = Vec::new();
        let state: State = load_json(&dir.join("state.json"), &mut warnings);
        assert!(state.accounts.is_empty());
        assert_eq!(warnings.len(), 1);
        assert!(!dir.join("state.json").exists());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn legacy_state_with_profile_still_loads() {
        // Exact state.json shape written by v0.1.0-v0.1.2: an update
        // must never lose the imported VPN profile.
        let dir = std::env::temp_dir().join(format!("muse-deck-test-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(
            dir.join("state.json"),
            r#"{
              "accounts": [{"id":"a1","name":"Account 1","profileId":"11111111-1111-4111-8111-111111111111","lastUrl":"https://muse.ai/"}],
              "activeAccountId": "a1",
              "profiles": [{"id":"p1","name":"SG","provider":"windscribe","endpointHost":"example.invalid","endpointPort":443}],
              "selectedProfileId": "p1",
              "route": {"kind":"vpn"},
              "theme": "auto"
            }"#,
        )
        .unwrap();
        let store = Store::load(dir.clone());
        assert_eq!(store.state.profiles.len(), 1);
        assert_eq!(store.state.profiles[0].name, "SG");
        assert_eq!(store.state.selected_profile_id.as_deref(), Some("p1"));
        assert_eq!(store.state.accounts.len(), 1);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn onboarding_only_on_fresh_install() {
        // Fresh install: no state.json -> onboarding pending, and it
        // stays pending across a restart mid-picker because
        // Some(false) is persisted with the first save.
        let dir = std::env::temp_dir().join(format!("muse-deck-test-{}", uuid::Uuid::new_v4()));
        let store = Store::load(dir.clone());
        assert!(store.fresh_install);
        assert_eq!(store.state.onboarded, Some(false));
        store.save_state().unwrap();
        let store = Store::load(dir.clone());
        assert!(!store.fresh_install);
        assert_eq!(store.state.onboarded, Some(false));
        let _ = std::fs::remove_dir_all(&dir);

        // Existing user updating from a pre-v0.1.7 state file: no
        // onboarded field -> None -> never forced through onboarding.
        let dir = std::env::temp_dir().join(format!("muse-deck-test-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(
            dir.join("state.json"),
            r#"{"accounts":[],"activeAccountId":null,"profiles":[],"selectedProfileId":null,"route":{"kind":"direct"},"theme":"auto"}"#,
        )
        .unwrap();
        let store = Store::load(dir.clone());
        assert!(!store.fresh_install);
        assert_eq!(store.state.onboarded, None);
        assert_eq!(store.state.ui_language, None);
        assert!(!store.state.tour_done);
        // No What's-new marker in a pre-v0.4.0 state file: the shell
        // shows the What's-new tour once after updating.
        assert_eq!(store.state.whats_new_seen_version, None);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn saved_state_survives_reload() {
        let dir = std::env::temp_dir().join(format!("muse-deck-test-{}", uuid::Uuid::new_v4()));
        let mut store = Store::load(dir.clone());
        store.state.profiles.push(VpnProfileMeta {
            id: "p1".into(),
            name: "SG".into(),
            provider: "windscribe".into(),
            endpoint_host: "example.invalid".into(),
            endpoint_port: 443,
            config_hash: None,
        });
        store.state.selected_profile_id = Some("p1".into());
        store.save_state().unwrap();
        // Save again over the existing file (the Windows rename path).
        store.state.theme = "dark".into();
        store.save_state().unwrap();
        let reloaded = Store::load(dir.clone());
        assert_eq!(reloaded.state.profiles.len(), 1);
        assert_eq!(reloaded.state.theme, "dark");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Persistent fake keychain: survives across Store instances the
    /// way the OS keychain survives app restarts.
    #[derive(Default)]
    struct FakeKeyStore {
        value: std::cell::RefCell<Option<String>>,
        available: bool,
        drop_writes: bool,
    }

    impl FakeKeyStore {
        fn working() -> Self {
            FakeKeyStore {
                value: std::cell::RefCell::new(None),
                available: true,
                drop_writes: false,
            }
        }
    }

    impl VaultKeyStore for FakeKeyStore {
        fn get(&self) -> Result<Option<String>, String> {
            if !self.available {
                return Err("keychain unavailable".to_string());
            }
            Ok(self.value.borrow().clone())
        }
        fn set(&self, value: &str) -> Result<(), String> {
            if !self.available {
                return Err("keychain unavailable".to_string());
            }
            if !self.drop_writes {
                *self.value.borrow_mut() = Some(value.to_string());
            }
            Ok(())
        }
    }

    fn temp_dir() -> PathBuf {
        let dir = std::env::temp_dir().join(format!("muse-deck-test-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn vault_survives_restart_with_persistent_keychain() {
        // The v0.1.4 field bug: import, restart, profile undecryptable.
        // This is the release gate that was missing.
        let dir = temp_dir();
        let keychain = FakeKeyStore::working();
        {
            let mut store = Store::load_with_key_store(dir.clone(), &keychain);
            assert!(store.encryption_available());
            store
                .vault_put("p1", "[Interface]\nPrivateKey = secret")
                .unwrap();
            store.vault_put(MANUAL_PASSWORD_KEY, "hunter2").unwrap();
        }
        // Restart twice: same keychain, fresh Store each time.
        for _ in 0..2 {
            let store = Store::load_with_key_store(dir.clone(), &keychain);
            assert_eq!(
                store.vault_get("p1").unwrap().as_deref(),
                Some("[Interface]\nPrivateKey = secret")
            );
            assert_eq!(
                store.vault_get(MANUAL_PASSWORD_KEY).unwrap().as_deref(),
                Some("hunter2")
            );
            assert!(!store.profile_needs_reimport("p1"));
        }
        // The file on disk must not contain the plaintext.
        let raw = std::fs::read_to_string(dir.join("vault.json")).unwrap();
        assert!(!raw.contains("secret"));
        assert!(!raw.contains("hunter2"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn undecryptable_legacy_entry_needs_reimport_then_recovers() {
        // Simulate a v0.1.4 vault: legacy unprefixed entry sealed with
        // a key that no longer exists (mock keychain died on restart).
        let dir = temp_dir();
        let lost_key = [9u8; 32];
        let sealed = seal(&lost_key, "[Interface]\nPrivateKey = old").unwrap();
        std::fs::write(
            dir.join("vault.json"),
            serde_json::json!({
                "version": 1,
                "encrypted": true,
                "entries": { "p1": sealed }
            })
            .to_string(),
        )
        .unwrap();
        let keychain = FakeKeyStore::working();
        let mut store = Store::load_with_key_store(dir.clone(), &keychain);
        assert_eq!(
            store.vault_entry_status("p1"),
            VaultEntryStatus::Undecryptable
        );
        assert!(store.profile_needs_reimport("p1"));
        assert!(store.vault_get("p1").is_err());
        // Re-import overwrites the dead entry; restart keeps working.
        store
            .vault_put("p1", "[Interface]\nPrivateKey = new")
            .unwrap();
        drop(store);
        let store = Store::load_with_key_store(dir.clone(), &keychain);
        assert_eq!(
            store.vault_get("p1").unwrap().as_deref(),
            Some("[Interface]\nPrivateKey = new")
        );
        assert!(!store.profile_needs_reimport("p1"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn mixed_encrypted_and_plain_entries_decode_independently() {
        // Keychain appears/disappears between runs: writing one entry
        // must never change how another entry decodes.
        let dir = temp_dir();
        let keychain = FakeKeyStore::working();
        let unavailable = FakeKeyStore {
            available: false,
            ..Default::default()
        };
        {
            let mut store = Store::load_with_key_store(dir.clone(), &keychain);
            store.vault_put("enc", "sealed-value").unwrap();
        }
        {
            // Keychain gone: new entry falls back to plaintext, the
            // encrypted one must stay encrypted (and unreadable now,
            // not silently reinterpreted).
            let mut store = Store::load_with_key_store(dir.clone(), &unavailable);
            assert!(!store.encryption_available());
            store.vault_put("plain", "plain-value").unwrap();
            assert_eq!(
                store.vault_get("plain").unwrap().as_deref(),
                Some("plain-value")
            );
            assert_eq!(
                store.vault_entry_status("enc"),
                VaultEntryStatus::Undecryptable
            );
        }
        {
            // Keychain back: both decode.
            let store = Store::load_with_key_store(dir.clone(), &keychain);
            assert_eq!(
                store.vault_get("enc").unwrap().as_deref(),
                Some("sealed-value")
            );
            assert_eq!(
                store.vault_get("plain").unwrap().as_deref(),
                Some("plain-value")
            );
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn unavailable_keychain_fallback_is_persistent_and_loud() {
        let dir = temp_dir();
        let unavailable = FakeKeyStore {
            available: false,
            ..Default::default()
        };
        {
            let mut store = Store::load_with_key_store(dir.clone(), &unavailable);
            assert!(!store.encryption_available());
            assert!(store.warnings.iter().any(|w| w.contains("keychain")));
            store.vault_put("p1", "conf-text").unwrap();
        }
        let store = Store::load_with_key_store(dir.clone(), &unavailable);
        assert_eq!(store.vault_get("p1").unwrap().as_deref(), Some("conf-text"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn invalid_stored_key_is_replaced_unavailable_store_is_not() {
        let dir = temp_dir();
        let keychain = FakeKeyStore::working();
        *keychain.value.borrow_mut() = Some("not-a-key".to_string());
        let mut store = Store::load_with_key_store(dir.clone(), &keychain);
        assert!(store.encryption_available());
        store.vault_put("p1", "conf-text").unwrap();
        drop(store);
        let store = Store::load_with_key_store(dir.clone(), &keychain);
        assert_eq!(store.vault_get("p1").unwrap().as_deref(), Some("conf-text"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn key_store_that_drops_writes_is_treated_as_unavailable() {
        // The mock-store failure mode: writes appear to succeed but
        // nothing persists. Read-back verification must catch it.
        let dir = temp_dir();
        let dropping = FakeKeyStore {
            drop_writes: true,
            ..FakeKeyStore::working()
        };
        let store = Store::load_with_key_store(dir.clone(), &dropping);
        assert!(!store.encryption_available());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn state_roundtrip() {
        let mut state = State::default();
        state.accounts.push(Account {
            id: "a1".into(),
            name: "Work".into(),
            profile_id: uuid::Uuid::new_v4().to_string(),
            last_url: Some("https://muse.ai/".into()),
            email: Some("dre@example.com".into()),
            email_autofill: true,
            last_active_at: None,
            sleeping: false,
            pinned: false,
            auto_approve: AutoApproveConfig::default(),
            folder_id: None,
            weekly_used_pct: None,
            additional_millions: None,
        });
        state.route = RoutePref::Vpn;
        let text = serde_json::to_string(&state).unwrap();
        let back: State = serde_json::from_str(&text).unwrap();
        assert_eq!(back.accounts[0].name, "Work");
        assert_eq!(back.route, RoutePref::Vpn);
    }

    fn account(id: &str) -> Account {
        Account {
            id: id.into(),
            name: id.into(),
            profile_id: uuid::Uuid::new_v4().to_string(),
            last_url: None,
            email: None,
            email_autofill: true,
            last_active_at: None,
            sleeping: false,
            pinned: false,
            auto_approve: AutoApproveConfig::default(),
            folder_id: None,
            weekly_used_pct: None,
            additional_millions: None,
        }
    }

    #[test]
    fn pin_defaults_and_validation() {
        // State written before pinned/activity existed.
        let mut state: State = serde_json::from_str(
            r#"{"accounts":[{"id":"a1","name":"Work","profileId":"11111111-1111-4111-8111-111111111111","lastUrl":null}]}"#,
        )
        .unwrap();
        assert!(!state.accounts[0].pinned);
        assert!(state.activity.is_empty());

        // A legacy density field from the removed two-mode layout
        // is ignored, not an error.
        let _saved: State =
            serde_json::from_str(r#"{"accounts":[],"density":"comfortable"}"#).unwrap();

        state.set_account_pinned("a1", true).unwrap();
        assert!(state.accounts[0].pinned);
        state.set_account_pinned("a1", false).unwrap();
        assert!(!state.accounts[0].pinned);
        assert!(state.set_account_pinned("missing", true).is_err());

        // Both survive a serialize roundtrip (restart persistence).
        state.set_account_pinned("a1", true).unwrap();
        let back: State = serde_json::from_str(&serde_json::to_string(&state).unwrap()).unwrap();
        assert!(back.accounts[0].pinned);
    }

    #[test]
    fn activity_cap_whitelist_and_sanitize() {
        let mut state = State::default();
        state.accounts.push(account("a1"));
        assert!(state.record_activity("account-added", Some("a1"), "", 100));
        // Unknown kinds record nothing.
        assert!(!state.record_activity("chat-message", Some("a1"), "secret text", 101));
        assert_eq!(state.activity.len(), 1);
        assert_eq!(state.activity[0].kind, "account-added");
        assert_eq!(state.activity[0].account_id.as_deref(), Some("a1"));
        assert_eq!(state.activity[0].ts, 100);
        // Snapshot contract keys are camelCase like the rest.
        let json = serde_json::to_value(&state.activity[0]).unwrap();
        assert_eq!(json["accountId"], "a1");
        assert_eq!(json["kind"], "account-added");
        assert!(json.get("account_id").is_none());

        // Cap: oldest dropped, newest kept, order chronological.
        for ts in 0..(ACTIVITY_CAP as u64 + 50) {
            assert!(state.record_activity("route-change", None, "vpn", ts));
        }
        assert_eq!(state.activity.len(), ACTIVITY_CAP);
        assert_eq!(state.activity.first().unwrap().ts, 50);
        assert_eq!(state.activity.last().unwrap().ts, ACTIVITY_CAP as u64 + 49);

        // Loaded/backup activity is repaired: unknown kinds out,
        // control characters stripped, detail truncated, capped.
        let mut loaded: State = serde_json::from_str(
            r#"{"activity":[
                {"ts":1,"kind":"evil","accountId":null,"detail":"x"},
                {"ts":2,"kind":"download-done","accountId":"gone","detail":"png"}
            ]}"#,
        )
        .unwrap();
        loaded.activity[1].detail = format!("a\u{7}{}", "b".repeat(300));
        loaded.sanitize_activity();
        assert_eq!(loaded.activity.len(), 1);
        assert_eq!(loaded.activity[0].kind, "download-done");
        assert_eq!(loaded.activity[0].detail.len(), 120);
        assert!(!loaded.activity[0].detail.contains('\u{7}'));
    }

    #[test]
    fn notification_sound_on_by_default_but_explicit_choice_wins() {
        assert!(State::default().notification_sound);
        // State file from before the field existed: default on.
        let old: State = serde_json::from_str("{}").unwrap();
        assert!(old.notification_sound);
        // User who explicitly turned it off keeps it off.
        let off: State = serde_json::from_str(r#"{"notificationSound":false}"#).unwrap();
        assert!(!off.notification_sound);
    }
}
