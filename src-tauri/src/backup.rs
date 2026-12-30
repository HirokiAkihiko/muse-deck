//! Encrypted backup export/import.
//!
//! One file holds account metadata, VPN profile metadata + configs,
//! the manual-proxy password, and settings — encrypted with a
//! user-chosen password (Argon2id KDF + AES-256-GCM). No home-grown
//! crypto. Muse sign-in sessions (webview cookies) are *not* in the
//! backup: they live in the OS browser profiles, so after importing
//! on another machine the user signs in again. The UI says so.

use crate::store::State;
use base64::Engine;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

pub const BACKUP_MAGIC: &str = "muse-deck-backup";

/// Which backup envelope a file carries. Two formats exist in the
/// wild: the desktop Argon2 backup ("muse-deck-backup", exported by
/// older PC builds) and the Tim Drama backup
/// ("timdrama-muse-backup", exported by Android and current PC).
/// Import accepts BOTH through one menu entry — picking the wrong
/// menu used to reject a perfectly good backup. Export writes only
/// the Tim Drama envelope (cross-platform superset: accounts,
/// roles, room + tokens, VPN, session cookies).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BackupKind {
    Desktop,
    TimDrama,
}

impl BackupKind {
    pub fn as_str(&self) -> &'static str {
        match self {
            BackupKind::Desktop => "desktop",
            BackupKind::TimDrama => "timdrama",
        }
    }
    pub fn label_id(&self) -> &'static str {
        match self {
            BackupKind::Desktop => "Backup Muse Deck (format PC lama)",
            BackupKind::TimDrama => "Backup Tim Drama Muse",
        }
    }
}

/// Sniff the envelope WITHOUT the password, so the UI can validate
/// the picked file before asking for a password. Error text is
/// Indonesian and distinguishes "not a backup" from "damaged".
pub fn detect_backup_kind(text: &str) -> Result<BackupKind, String> {
    let file: serde_json::Value = serde_json::from_str(text.trim()).map_err(|_| {
        "File ini bukan backup Tim Drama Muse (isinya bukan format backup yang dikenal). Tidak ada yang diubah.".to_string()
    })?;
    if file.get("format").and_then(|v| v.as_str()) == Some(TIMDRAMA_FORMAT) {
        if file.get("version").and_then(|v| v.as_u64()) != Some(1) {
            return Err("Versi backup Tim Drama ini tidak didukung aplikasi ini. Perbarui aplikasi lalu coba lagi.".to_string());
        }
        if file.get("kdf").and_then(|v| v.as_str()) != Some("PBKDF2WithHmacSHA256")
            || file.get("salt").and_then(|v| v.as_str()).is_none()
            || file.get("iv").and_then(|v| v.as_str()).is_none()
            || file.get("data").and_then(|v| v.as_str()).is_none()
        {
            return Err("File backup Tim Drama ini rusak (bagian enkripsinya tidak lengkap). Tidak ada yang diubah.".to_string());
        }
        return Ok(BackupKind::TimDrama);
    }
    if file.get("magic").and_then(|v| v.as_str()) == Some(BACKUP_MAGIC) {
        if file.get("version").and_then(|v| v.as_u64()) != Some(1)
            || file.get("kdf").and_then(|v| v.as_str()) != Some("argon2id")
        {
            return Err("Versi backup Muse Deck ini tidak didukung aplikasi ini. Perbarui aplikasi lalu coba lagi.".to_string());
        }
        if file.get("salt").and_then(|v| v.as_str()).is_none()
            || file.get("nonce").and_then(|v| v.as_str()).is_none()
            || file.get("ciphertext").and_then(|v| v.as_str()).is_none()
        {
            return Err("File backup Muse Deck ini rusak (bagian enkripsinya tidak lengkap). Tidak ada yang diubah.".to_string());
        }
        return Ok(BackupKind::Desktop);
    }
    Err("File ini bukan backup Tim Drama Muse (isinya bukan format backup yang dikenal). Tidak ada yang diubah.".to_string())
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BackupPayload {
    pub state: State,
    /// profile id -> .conf text; plus "__manual_proxy_password".
    pub vault_entries: BTreeMap<String, String>,
}

#[derive(Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct BackupFile {
    magic: String,
    version: u32,
    kdf: String,
    salt: String,
    nonce: String,
    ciphertext: String,
}

fn derive_key(password: &str, salt: &[u8]) -> Result<[u8; 32], String> {
    use argon2::{Algorithm, Argon2, Params, Version};
    // OWASP-ish Argon2id parameters: 19 MiB, 2 iterations, 1 lane.
    let params = Params::new(19_456, 2, 1, Some(32)).map_err(|e| e.to_string())?;
    let argon = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
    let mut key = [0u8; 32];
    argon
        .hash_password_into(password.as_bytes(), salt, &mut key)
        .map_err(|e| e.to_string())?;
    Ok(key)
}

pub fn encrypt_backup(payload: &BackupPayload, password: &str) -> Result<String, String> {
    if password.chars().count() < 8 {
        return Err("Choose a backup password of at least 8 characters.".to_string());
    }
    use aes_gcm::aead::{Aead, KeyInit};
    let plaintext = serde_json::to_vec(payload).map_err(|e| e.to_string())?;
    let mut salt = [0u8; 16];
    rand::fill(&mut salt);
    let mut nonce = [0u8; 12];
    rand::fill(&mut nonce);
    let key = derive_key(password, &salt)?;
    let cipher = aes_gcm::Aes256Gcm::new_from_slice(&key).map_err(|e| e.to_string())?;
    let ciphertext = cipher
        .encrypt(aes_gcm::Nonce::from_slice(&nonce), plaintext.as_ref())
        .map_err(|_| "Backup encryption failed.".to_string())?;
    let b64 = base64::engine::general_purpose::STANDARD;
    let file = BackupFile {
        magic: BACKUP_MAGIC.to_string(),
        version: 1,
        kdf: "argon2id".to_string(),
        salt: b64.encode(salt),
        nonce: b64.encode(nonce),
        ciphertext: b64.encode(ciphertext),
    };
    serde_json::to_string_pretty(&file).map_err(|e| e.to_string())
}

/// Validate + sanitize a decrypted backup before it replaces live
/// data. A backup is external input (it may come from another
/// machine or another person): without this, crafted ids could
/// traverse paths on profile delete, duplicate ids could mix up
/// accounts/profiles, a planted media permission could pre-grant
/// the microphone, a cookie entry could target a foreign domain,
/// and a machine-specific download folder could silently redirect
/// future downloads. Anything structurally wrong rejects the whole
/// import; soft settings are sanitized to safe values.
pub fn validate_payload(payload: &mut BackupPayload) -> Result<(), String> {
    use crate::route::RoutePref;
    use std::collections::HashSet;
    let state = &mut payload.state;
    if state.accounts.len() > 100
        || state.profiles.len() > 200
        || state.alt_profiles.len() > 200
        || payload.vault_entries.len() > 500
    {
        return Err(
            "That backup contains an implausible number of items. Nothing was changed.".into(),
        );
    }
    let mut ids: HashSet<&str> = HashSet::new();
    let mut profile_ids: HashSet<&str> = HashSet::new();
    for account in &mut state.accounts {
        if crate::store::safe_id_component(&account.id) != account.id
            || !ids.insert(account.id.as_str())
        {
            return Err(
                "That backup contains a duplicate or invalid account. Nothing was changed.".into(),
            );
        }
        // Two accounts with one profile_id share one browser
        // profile/session — the isolation the app exists for.
        if !profile_ids.insert(account.profile_id.as_str()) {
            return Err(
                "That backup contains accounts sharing one browser profile. Nothing was changed."
                    .into(),
            );
        }
        if uuid::Uuid::parse_str(&account.profile_id).is_err() {
            return Err(
                "That backup contains an account with an invalid profile. Nothing was changed."
                    .into(),
            );
        }
        // last_url is re-opened on wake; keep only muse.ai pages.
        // Sanitize rather than reject: backups exported by older
        // versions can legitimately contain an auth-provider URL
        // here (the page-load handler used to persist those).
        if let Some(url) = &account.last_url {
            let ok = url::Url::parse(url)
                .map(|u| {
                    u.scheme() == "https"
                        && u.host_str()
                            .map(|h| h == "muse.ai" || h.ends_with(".muse.ai"))
                            .unwrap_or(false)
                })
                .unwrap_or(false);
            if !ok {
                account.last_url = None;
            }
        }
    }
    // Vault keys share one namespace across profile kinds.
    let mut vault_ids: HashSet<&str> = HashSet::new();
    for profile in &state.profiles {
        if crate::store::safe_id_component(&profile.id) != profile.id
            || !vault_ids.insert(profile.id.as_str())
        {
            return Err(
                "That backup contains a duplicate or invalid VPN profile. Nothing was changed."
                    .into(),
            );
        }
    }
    for profile in &state.alt_profiles {
        if crate::store::safe_id_component(&profile.id) != profile.id
            || !vault_ids.insert(profile.id.as_str())
            || !matches!(profile.kind.as_str(), "vless" | "vmess" | "ssh")
            || profile.port == 0
        {
            return Err(
                "That backup contains a duplicate or invalid route profile. Nothing was changed."
                    .into(),
            );
        }
    }
    // Active/selected must point at something real, or the imported
    // app sits on a placeholder / "import a profile first" despite
    // having accounts and profiles.
    if !state
        .active_account_id
        .as_ref()
        .is_some_and(|active| state.accounts.iter().any(|a| &a.id == active))
    {
        state.active_account_id = state.accounts.first().map(|a| a.id.clone());
    }
    if !state
        .selected_profile_id
        .as_ref()
        .is_some_and(|selected| state.profiles.iter().any(|p| &p.id == selected))
    {
        state.selected_profile_id = state.profiles.first().map(|p| p.id.clone());
    }
    if !matches!(state.auto_lock_minutes, 0 | 1 | 5 | 15 | 30 | 60) {
        state.auto_lock_minutes = 0;
    }
    match &state.route {
        RoutePref::Manual {
            proxy_type,
            host,
            port,
            ..
        } => {
            let host_ok = !host.is_empty()
                && host.len() <= 253
                && host
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | ':'));
            // An unknown type used to fall through to SOCKS5 at
            // apply time; a backup claiming "https" must not
            // silently become a different protocol.
            if !host_ok || *port == 0 || !matches!(proxy_type.as_str(), "socks5" | "http") {
                return Err(
                    "That backup contains an invalid manual proxy route. Nothing was changed."
                        .into(),
                );
            }
        }
        // The route kind must match the profile kind: an SSH route
        // pointing at a VLESS profile (or vice versa) only failed
        // later with a misleading "stored login is damaged".
        RoutePref::Xray { profile_id }
            if !state
                .alt_profiles
                .iter()
                .any(|p| &p.id == profile_id && p.kind != "ssh") =>
        {
            state.route = RoutePref::Direct;
        }
        RoutePref::Ssh { profile_id }
            if !state
                .alt_profiles
                .iter()
                .any(|p| &p.id == profile_id && p.kind == "ssh") =>
        {
            state.route = RoutePref::Direct;
        }
        _ => {}
    }
    // Vault entries: only known keys, and cookie entries must be
    // valid muse.ai cookies (same guard as cookie import).
    for (key, value) in &payload.vault_entries {
        if key == crate::store::MANUAL_PASSWORD_KEY || vault_ids.contains(key.as_str()) {
            continue;
        }
        if let Some(account_id) = key.strip_prefix("cookie:") {
            if !state.accounts.iter().any(|a| a.id == account_id) {
                return Err(
                    "That backup contains a cookie for an unknown account. Nothing was changed."
                        .into(),
                );
            }
            let cookies: Vec<crate::cookie::StoredCookie> =
                serde_json::from_str(value).map_err(|_| {
                    "That backup contains a damaged stored cookie. Nothing was changed.".to_string()
                })?;
            crate::cookie::validate_stored(&cookies).map_err(|_| {
                "That backup contains an invalid stored cookie. Nothing was changed.".to_string()
            })?;
            continue;
        }
        return Err("That backup contains an unknown stored item. Nothing was changed.".into());
    }
    // Soft settings: sanitize instead of trusting.
    state.isolation = state.isolation.clone().sanitized();
    if !state.zoom.is_finite() {
        state.zoom = 1.0;
    }
    state.zoom = state.zoom.clamp(0.5, 1.5);
    if !matches!(state.theme.as_str(), "auto" | "light" | "dark") {
        state.theme = "auto".to_string();
    }
    // Activity entries: known kinds and clean machine-label
    // details only, capped — a backup must not smuggle arbitrary
    // strings into the shell. Account ids may legitimately point
    // at accounts deleted before the backup was made.
    state.sanitize_activity();
    if !matches!(
        state.hotkey.as_str(),
        "ctrl+alt+v" | "ctrl+shift+v" | "alt+v" | "off"
    ) {
        state.hotkey = "ctrl+alt+v".to_string();
    }
    if !matches!(state.ui_language.as_deref(), None | Some("en") | Some("id")) {
        state.ui_language = None;
    }
    // What's-new marker: keep only a plain dotted version.
    let whats_new_ok = state.whats_new_seen_version.as_deref().is_some_and(|v| {
        !v.is_empty()
            && v.len() <= 16
            && v.split('.')
                .all(|part| !part.is_empty() && part.bytes().all(|b| b.is_ascii_digit()))
    });
    if !whats_new_ok {
        state.whats_new_seen_version = None;
    }
    // Machine-specific: never import another machine's download
    // folder (it could point at a Startup folder or shared drive).
    state.download_dir = None;
    // Media grants are per-machine consent (see the retain at
    // the end: only "block" imports).
    // Auto-approve is per-machine consent to click approval
    // cards: a backup never arrives switched on, whatever it
    // claims. Trust lists are sanitized and stay inert until
    // the user enables the feature and accepts the warning.
    for account in &mut state.accounts {
        account.auto_approve = std::mem::take(&mut account.auto_approve).sanitized(true);
    }
    state.auto_approve_log =
        crate::autoapprove::sanitize_log(std::mem::take(&mut state.auto_approve_log));
    // Folders/projects/saved chats: strict structural validation
    // (duplicate ids, non-muse.ai chat links reject the backup),
    // then reference repair like the load path — a chat whose
    // account is not in this backup stays, marked account-gone.
    crate::organize::validate_strict(&state.folders, &state.projects)?;
    state.sanitize_organize();
    let account_ids: HashSet<&str> = state.accounts.iter().map(|a| a.id.as_str()).collect();
    state
        .auto_approve_log
        .retain(|entry| account_ids.contains(entry.account_id.as_str()));
    // Only "block" carries over: an "allow" is per-machine
    // consent to capture, and a backup (maybe someone else's)
    // must not pre-grant the microphone/camera here. The user
    // is simply prompted once again after import.
    state.media_permissions.retain(|perm| {
        account_ids.contains(perm.account_id.as_str())
            && crate::media::valid_kind(&perm.kind)
            && perm.decision == "block"
            && crate::media::host_may_prompt(&perm.host)
            && crate::media::sanitize_host(&perm.host).as_deref() == Some(perm.host.as_str())
    });
    Ok(())
}

pub fn decrypt_backup(text: &str, password: &str) -> Result<BackupPayload, String> {
    use aes_gcm::aead::{Aead, KeyInit};
    let file: BackupFile = serde_json::from_str(text)
        .map_err(|_| "File ini bukan backup Muse Deck. Kalau ini file timdrama-backup-*.json, impor lewat menu Impor Backup yang sama — aplikasi sekarang menerima kedua format.".to_string())?;
    if file.magic != BACKUP_MAGIC || file.version != 1 || file.kdf != "argon2id" {
        return Err(
            "Versi backup Muse Deck ini tidak didukung aplikasi ini. Perbarui aplikasi lalu coba lagi.".to_string(),
        );
    }
    let b64 = base64::engine::general_purpose::STANDARD;
    let salt = b64.decode(&file.salt).map_err(|_| {
        "File backup ini rusak (isinya tidak terbaca). Tidak ada yang diubah.".to_string()
    })?;
    let nonce = b64.decode(&file.nonce).map_err(|_| {
        "File backup ini rusak (isinya tidak terbaca). Tidak ada yang diubah.".to_string()
    })?;
    let ciphertext = b64.decode(&file.ciphertext).map_err(|_| {
        "File backup ini rusak (isinya tidak terbaca). Tidak ada yang diubah.".to_string()
    })?;
    if nonce.len() != 12 || salt.len() < 8 {
        return Err(
            "File backup ini rusak (isinya tidak terbaca). Tidak ada yang diubah.".to_string(),
        );
    }
    let key = derive_key(password, &salt)?;
    let cipher = aes_gcm::Aes256Gcm::new_from_slice(&key).map_err(|e| e.to_string())?;
    let plaintext = cipher
        .decrypt(aes_gcm::Nonce::from_slice(&nonce), ciphertext.as_ref())
        .map_err(|_| {
            "Backup tidak bisa dibuka: kata sandi salah atau file rusak. Tidak ada yang diubah."
                .to_string()
        })?;
    serde_json::from_slice(&plaintext)
        .map_err(|_| "Isi backup ini rusak. Tidak ada yang diubah.".to_string())
}

// ------------------------------------------------- Tim Drama (Android)
// backup compatibility
//
// The Android app ("Tim Drama Muse") exports one password-encrypted
// file: {format:"timdrama-muse-backup", version:1,
// kdf:"PBKDF2WithHmacSHA256", iterations:210000, salt, iv, data}
// (base64), key = PBKDF2-HMAC-SHA256(password UTF-8, salt,
// iterations, 32 bytes), AES-256-GCM with the tag appended to the
// ciphertext (Backup.kt on Android). This section reads and writes
// exactly that envelope so a backup can move phone <-> desktop.
// The desktop Argon2 backup above is untouched.
//
// Payload shape (Android MainActivity.buildBackupPayload):
// {app, exportedAtMs, versionName,
//  musedeckPrefs:{...SharedPreferences scalars; "accounts" is a
//    JSON-array *string* of Android Account objects},
//  timdramaPrefs:{role_assignments, episode_title, episode_stages,
//    series_bible, broadcast_*, talk_* (talk_token plain, only
//    inside the encrypted file)},
//  roomchat:{url, anon, draft, aiActivated (JSON string),
//    roomsJson (JSON-array string, member tokens inside)},
//  vpnProfiles:[{id, name, endpoint, conf}],
//  selectedProfileId,
//  accountCookies:{accountId: serialized-cookies string}}
// accountCookies values are Android serializeCookies output: a
// JSON-array string [{name,value,domain,path}] (CookieImport.kt);
// cookie::parse_cookie_paste accepts that shape and the header
// shape, so both directions stay readable on both platforms.
//
// Secrets rule: drama/roomchat are returned to the frontend (it
// already holds them in localStorage and seeds them back), but
// they are never persisted into state.json — roomsJson and
// talk_token are credentials and state.json is plaintext. VPN
// confs and cookies go straight to the encrypted vault and never
// reach the frontend.

pub const TIMDRAMA_FORMAT: &str = "timdrama-muse-backup";
const TIMDRAMA_ITERATIONS: u32 = 210_000;
/// Same acceptance window as Android BackupCrypto.decrypt.
const TIMDRAMA_MIN_ITERATIONS: u32 = 50_000;
const TIMDRAMA_MAX_ITERATIONS: u32 = 2_000_000;
const TIMDRAMA_MAX_ACCOUNTS: usize = 100;
const TIMDRAMA_MAX_PROFILES: usize = 200;
const TIMDRAMA_MAX_CONF_BYTES: usize = 256 * 1024;
const TIMDRAMA_MAX_DRAMA_BYTES: usize = 2 * 1024 * 1024;
const TIMDRAMA_MAX_ROOMS_BYTES: usize = 4 * 1024 * 1024;
const TIMDRAMA_MAX_ROOMS: usize = 200;

fn timdrama_derive_key(password: &str, salt: &[u8], iterations: u32) -> [u8; 32] {
    let mut key = [0u8; 32];
    pbkdf2::pbkdf2_hmac::<sha2::Sha256>(password.as_bytes(), salt, iterations, &mut key);
    key
}

/// Encrypt an Android-shaped payload into the Tim Drama envelope.
pub fn encrypt_timdrama_backup(
    payload: &serde_json::Value,
    password: &str,
) -> Result<String, String> {
    if password.chars().count() < 8 {
        return Err("Choose a backup password of at least 8 characters.".to_string());
    }
    use aes_gcm::aead::{Aead, KeyInit};
    let plaintext = serde_json::to_vec(payload).map_err(|e| e.to_string())?;
    let mut salt = [0u8; 16];
    rand::fill(&mut salt);
    let mut iv = [0u8; 12];
    rand::fill(&mut iv);
    let key = timdrama_derive_key(password, &salt, TIMDRAMA_ITERATIONS);
    let cipher = aes_gcm::Aes256Gcm::new_from_slice(&key).map_err(|e| e.to_string())?;
    let data = cipher
        .encrypt(aes_gcm::Nonce::from_slice(&iv), plaintext.as_ref())
        .map_err(|_| "Backup encryption failed.".to_string())?;
    let b64 = base64::engine::general_purpose::STANDARD;
    let file = serde_json::json!({
        "format": TIMDRAMA_FORMAT,
        "version": 1,
        "kdf": "PBKDF2WithHmacSHA256",
        "iterations": TIMDRAMA_ITERATIONS,
        "salt": b64.encode(salt),
        "iv": b64.encode(iv),
        "data": b64.encode(data),
    });
    serde_json::to_string_pretty(&file).map_err(|e| e.to_string())
}

/// Decrypt a Tim Drama backup file into its payload JSON. A foreign
/// file (including a desktop Argon2 backup) is rejected by format,
/// never by trying the password against it.
pub fn decrypt_timdrama_backup(text: &str, password: &str) -> Result<serde_json::Value, String> {
    use aes_gcm::aead::{Aead, KeyInit};
    let file: serde_json::Value = serde_json::from_str(text.trim())
        .map_err(|_| "File ini bukan backup Tim Drama Muse. Tidak ada yang diubah.".to_string())?;
    if file.get("format").and_then(|v| v.as_str()) != Some(TIMDRAMA_FORMAT) {
        return Err("File ini bukan backup Tim Drama Muse. Tidak ada yang diubah.".to_string());
    }
    if file.get("version").and_then(|v| v.as_u64()) != Some(1) {
        return Err("Versi backup Tim Drama ini tidak didukung aplikasi ini. Perbarui aplikasi lalu coba lagi.".to_string());
    }
    if file.get("kdf").and_then(|v| v.as_str()) != Some("PBKDF2WithHmacSHA256") {
        return Err("File ini bukan backup Tim Drama Muse. Tidak ada yang diubah.".to_string());
    }
    let iterations = file
        .get("iterations")
        .and_then(|v| v.as_u64())
        .and_then(|v| u32::try_from(v).ok())
        .unwrap_or(0);
    if !(TIMDRAMA_MIN_ITERATIONS..=TIMDRAMA_MAX_ITERATIONS).contains(&iterations) {
        return Err(
            "Parameter enkripsi backup ini tidak wajar, file ditolak. Tidak ada yang diubah."
                .to_string(),
        );
    }
    let b64 = base64::engine::general_purpose::STANDARD;
    let decode = |key: &str| -> Result<Vec<u8>, String> {
        let raw = file.get(key).and_then(|v| v.as_str()).ok_or_else(|| {
            "File backup ini rusak (isinya tidak terbaca). Tidak ada yang diubah.".to_string()
        })?;
        b64.decode(raw).map_err(|_| {
            "File backup ini rusak (isinya tidak terbaca). Tidak ada yang diubah.".to_string()
        })
    };
    let salt = decode("salt")?;
    let iv = decode("iv")?;
    let data = decode("data")?;
    if salt.len() < 8 || salt.len() > 64 || iv.len() != 12 || data.is_empty() {
        return Err(
            "File backup ini rusak (isinya tidak terbaca). Tidak ada yang diubah.".to_string(),
        );
    }
    let key = timdrama_derive_key(password, &salt, iterations);
    let cipher = aes_gcm::Aes256Gcm::new_from_slice(&key).map_err(|e| e.to_string())?;
    let plaintext = cipher
        .decrypt(aes_gcm::Nonce::from_slice(&iv), data.as_ref())
        .map_err(|_| {
            "Backup tidak bisa dibuka: kata sandi salah atau file rusak. Tidak ada yang diubah."
                .to_string()
        })?;
    serde_json::from_slice(&plaintext)
        .map_err(|_| "Isi backup ini rusak. Tidak ada yang diubah.".to_string())
}

/// `timdrama-backup-YYYYMMDD-HHMM.json` (UTC; Android stamps local
/// time — the name is only a label, the payload carries the real
/// exportedAtMs).
pub fn timdrama_backup_filename(unix_secs: u64) -> String {
    // Civil-from-days (Howard Hinnant's algorithm), no date crate.
    let days = (unix_secs / 86_400) as i64;
    let secs = unix_secs % 86_400;
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!(
        "timdrama-backup-{y:04}{m:02}{d:02}-{:02}{:02}.json",
        secs / 3_600,
        (secs % 3_600) / 60
    )
}

/// Android normalizeEmail (AccountEmail.kt), mirrored: trim +
/// lowercase, None when invalid. A bad e-mail is dropped, never
/// guessed.
fn normalize_email(raw: &str) -> Option<String> {
    let email = raw.trim().to_ascii_lowercase();
    if email.is_empty()
        || email.len() > 254
        || email.chars().any(|c| c.is_whitespace() || c.is_control())
    {
        return None;
    }
    let (local, domain) = email.split_once('@')?;
    if domain.contains('@')
        || local.is_empty()
        || local.len() > 64
        || local.starts_with('.')
        || local.ends_with('.')
        || local.contains("..")
        || !local
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '%' | '+' | '-'))
        || domain.is_empty()
        || !domain.contains('.')
        || domain.starts_with('.')
        || domain.ends_with('.')
        || domain.contains("..")
    {
        return None;
    }
    let labels: Vec<&str> = domain.split('.').collect();
    let labels_ok = labels.iter().all(|label| {
        !label.is_empty()
            && label.len() <= 63
            && !label.starts_with('-')
            && !label.ends_with('-')
            && label.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
    });
    let tld = labels.last()?;
    if !labels_ok || tld.len() < 2 || !tld.chars().all(|c| c.is_ascii_alphabetic()) {
        return None;
    }
    Some(email)
}

/// Sanitize the timdrama prefs object (import and export share
/// this): Android SharedPreferences scalars only. A nested object
/// from the desktop frontend (role_assignments as an object, say)
/// is JSON-stringified — that is how Android stores it anyway.
/// `talk_token_enc` never crosses: it is a device-keystore blob,
/// useless and misleading on another machine; the plain
/// `talk_token` inside the encrypted file is the transfer form.
pub fn sanitize_timdrama_drama(input: &serde_json::Value) -> Result<serde_json::Value, String> {
    let mut out = serde_json::Map::new();
    if let Some(obj) = input.as_object() {
        for (key, value) in obj.iter().take(64) {
            if key.is_empty()
                || key.len() > 64
                || !key.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
                || key == "talk_token_enc"
            {
                continue;
            }
            let cleaned = match value {
                serde_json::Value::String(s) if s.len() <= 512 * 1024 => {
                    if key == "talk_token" && s.len() > 8_192 {
                        continue;
                    }
                    serde_json::Value::String(s.clone())
                }
                serde_json::Value::Bool(_) | serde_json::Value::Number(_) => value.clone(),
                // Android string-set prefs arrive as string arrays.
                serde_json::Value::Array(items)
                    if items.len() <= 100
                        && items
                            .iter()
                            .all(|i| i.as_str().is_some_and(|s| s.len() <= 1_024)) =>
                {
                    value.clone()
                }
                serde_json::Value::Object(_) | serde_json::Value::Array(_) => {
                    let text = serde_json::to_string(value).map_err(|e| e.to_string())?;
                    if text.len() > 512 * 1024 {
                        continue;
                    }
                    serde_json::Value::String(text)
                }
                _ => continue,
            };
            out.insert(key.clone(), cleaned);
        }
    }
    let value = serde_json::Value::Object(out);
    if serde_json::to_string(&value)
        .map(|s| s.len())
        .unwrap_or(usize::MAX)
        > TIMDRAMA_MAX_DRAMA_BYTES
    {
        return Err("The drama data in that backup is implausibly large.".to_string());
    }
    Ok(value)
}

/// The Supabase secret/service_role key must never enter this app
/// (mirror of isSecretKey in src/roomchat.ts).
fn is_secret_supabase_key(key: &str) -> bool {
    let key = key.trim();
    if key.starts_with("sb_secret_") {
        return true;
    }
    let parts: Vec<&str> = key.split('.').collect();
    if parts.len() == 3 {
        use base64::Engine;
        let mut segment = parts[1].replace('-', "+").replace('_', "/");
        while segment.len() % 4 != 0 {
            segment.push('=');
        }
        if let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(segment) {
            if let Ok(payload) = serde_json::from_slice::<serde_json::Value>(&bytes) {
                return payload.get("role").and_then(|v| v.as_str()) == Some("service_role");
            }
        }
    }
    false
}

/// http polos hanya untuk host privat/lokal (loopback server
/// room di VPS, LAN, CGNAT/Tailscale, *.ts.net, *.local) —
/// cermin roomchat_http_host_private di lib.rs dan
/// isPrivateHttpHost di frontend/Android. http ke alamat
/// publik tetap ditolak: token room bisa disadap.
fn is_private_http_host(host: &str) -> bool {
    let h = host.to_lowercase();
    let h = h.trim_matches(|c| c == '[' || c == ']');
    if h == "localhost" || h == "::1" || h.ends_with(".ts.net") || h.ends_with(".local") {
        return true;
    }
    if !h.contains('.') && h.chars().all(|c| c.is_ascii_alphanumeric() || c == '-') {
        return true; // nama mesin LAN/Tailscale
    }
    let parts: Vec<&str> = h.split('.').collect();
    if parts.len() != 4 {
        return false;
    }
    let nums: Vec<u16> = match parts
        .iter()
        .map(|p| p.parse::<u16>())
        .collect::<Result<Vec<u16>, _>>()
    {
        Ok(n) if n.iter().all(|n| *n <= 255) => n,
        _ => return false,
    };
    let (a, b) = (nums[0], nums[1]);
    a == 127
        || a == 10
        || (a == 172 && (16..=31).contains(&b))
        || (a == 192 && b == 168)
        || (a == 100 && (64..=127).contains(&b))
        || (a == 169 && b == 254)
}

/// Sanitize the roomchat object into the exact Android shape
/// {url, anon, draft, aiActivated, roomsJson}. The desktop
/// frontend store shape {url, anon, rooms:[...]} is also accepted
/// on export (rooms is serialized into roomsJson). Returns the
/// normalized object and the room count. A roomsJson that does not
/// parse is an error, never a silent drop: it holds member tokens.
pub fn sanitize_timdrama_roomchat(
    input: &serde_json::Value,
) -> Result<(serde_json::Value, usize), String> {
    let get_str = |key: &str| -> String {
        input
            .get(key)
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string()
    };
    let url = get_str("url").trim().to_string();
    if !url.is_empty() {
        // https bebas; http hanya host privat/lokal. Server room
        // lokal di VPS beralamat http://127.0.0.1:8787 — backup
        // yang diekspor dari sana sah dan harus bisa diekspor.
        // Saat diimpor, HP mengarahkannya ke tunnel dan PC lain
        // ke server lokalnya (resolveImportedRoomServer).
        let ok = url.len() <= 2_048
            && url::Url::parse(&url).is_ok_and(|u| {
                u.username().is_empty()
                    && u.password().is_none()
                    && match u.scheme() {
                        "https" => u.host_str().is_some(),
                        "http" => u.host_str().is_some_and(is_private_http_host),
                        _ => false,
                    }
            });
        if !ok {
            return Err(
                "URL server room di backup tidak valid. Pakai https, atau http hanya untuk alamat lokal/privat (mis. http://127.0.0.1:8787). Tidak ada yang diubah."
                    .to_string(),
            );
        }
    }
    let anon = get_str("anon").trim().to_string();
    if anon.len() > 8_192 || is_secret_supabase_key(&anon) {
        return Err(
            "That backup contains a Supabase secret key, which this app never accepts. Nothing was changed."
                .to_string(),
        );
    }
    let draft = get_str("draft");
    if draft.len() > 64 * 1024 {
        return Err("The room draft in that backup is implausibly large.".to_string());
    }
    let ai_activated = match input.get("aiActivated") {
        Some(serde_json::Value::String(s)) if !s.trim().is_empty() => {
            if s.len() > 256 * 1024
                || serde_json::from_str::<serde_json::Value>(s)
                    .map(|v| !v.is_object())
                    .unwrap_or(true)
            {
                "{}".to_string()
            } else {
                s.clone()
            }
        }
        Some(v @ serde_json::Value::Object(_)) => {
            serde_json::to_string(v).map_err(|e| e.to_string())?
        }
        _ => "{}".to_string(),
    };
    let rooms_json = match input.get("roomsJson") {
        Some(serde_json::Value::String(s)) if !s.trim().is_empty() => s.clone(),
        _ => match input.get("rooms") {
            Some(rooms @ serde_json::Value::Array(_)) => {
                serde_json::to_string(rooms).map_err(|e| e.to_string())?
            }
            _ => "[]".to_string(),
        },
    };
    if rooms_json.len() > TIMDRAMA_MAX_ROOMS_BYTES {
        return Err("The room list in that backup is implausibly large.".to_string());
    }
    let rooms: serde_json::Value = serde_json::from_str(&rooms_json).map_err(|_| {
        "That backup contains a damaged room list. Nothing was changed.".to_string()
    })?;
    let Some(rooms) = rooms.as_array() else {
        return Err("That backup contains a damaged room list. Nothing was changed.".to_string());
    };
    if rooms.len() > TIMDRAMA_MAX_ROOMS {
        return Err("That backup contains an implausible number of rooms.".to_string());
    }
    let room_count = rooms.len();
    Ok((
        serde_json::json!({
            "url": url,
            "anon": anon,
            "draft": draft,
            "aiActivated": ai_activated,
            "roomsJson": rooms_json,
        }),
        room_count,
    ))
}

/// Everything a Tim Drama import maps onto desktop state, parsed
/// and validated before any live data is touched. Confs and
/// cookies are in here only so the command layer can vault them;
/// they must never be serialized toward the frontend.
pub struct TimdramaImport {
    pub accounts: Vec<crate::store::Account>,
    pub active_account_id: Option<String>,
    pub folders: Vec<crate::organize::AccountFolder>,
    pub projects: Vec<crate::organize::Project>,
    pub profiles: Vec<crate::store::VpnProfileMeta>,
    /// profile id -> .conf text, for the vault.
    pub profile_confs: Vec<(String, String)>,
    pub selected_profile_id: Option<String>,
    /// (account id, account name, cookies) for the vault.
    pub cookies: Vec<(String, String, Vec<crate::cookie::StoredCookie>)>,
    /// Account names (or unknown ids) whose cookies were refused.
    pub cookies_failed: Vec<String>,
    pub drama: serde_json::Value,
    pub roomchat: serde_json::Value,
    pub rooms: usize,
    pub skipped_accounts: usize,
    pub skipped_profiles: usize,
    pub ui_language: Option<String>,
}

fn json_string_list(value: Option<&serde_json::Value>) -> Vec<String> {
    value
        .and_then(|v| v.as_array())
        .map(|items| {
            items
                .iter()
                .filter_map(|i| i.as_str().map(str::to_string))
                .collect()
        })
        .unwrap_or_default()
}

/// Parse + validate a decrypted Tim Drama payload.
/// `existing_accounts` is (account id, profile_id) for accounts
/// already on this desktop: an imported account with the same id
/// keeps its browser profile (its session), and a payload
/// profileId that belongs to a *different* existing account is
/// never reused (that would share one session between accounts).
/// `existing_vault_ids` are vault keys already taken by desktop
/// alt-route profiles / the manual password: a colliding VPN
/// profile id is reminted instead of overwriting their secret.
pub fn parse_timdrama_payload(
    payload: &serde_json::Value,
    existing_accounts: &[(String, String)],
    existing_vault_ids: &std::collections::HashSet<String>,
) -> Result<TimdramaImport, String> {
    use std::collections::{HashMap, HashSet};
    let prefs = payload
        .get("musedeckPrefs")
        .cloned()
        .unwrap_or(serde_json::Value::Null);
    let prefs = prefs.as_object().cloned().unwrap_or_default();
    let pref_str = |key: &str| -> Option<String> {
        prefs.get(key).and_then(|v| v.as_str()).map(str::to_string)
    };

    // ---- accounts (musedeckPrefs.accounts: JSON-array string)
    let accounts_raw = pref_str("accounts").unwrap_or_else(|| "[]".to_string());
    let accounts_json: serde_json::Value = serde_json::from_str(&accounts_raw).map_err(|_| {
        "That backup contains a damaged account list. Nothing was changed.".to_string()
    })?;
    let Some(accounts_json) = accounts_json.as_array() else {
        return Err(
            "That backup contains a damaged account list. Nothing was changed.".to_string(),
        );
    };
    if accounts_json.len() > TIMDRAMA_MAX_ACCOUNTS {
        return Err(
            "That backup contains an implausible number of accounts. Nothing was changed."
                .to_string(),
        );
    }
    let existing_profile_by_id: HashMap<&str, &str> = existing_accounts
        .iter()
        .map(|(id, profile_id)| (id.as_str(), profile_id.as_str()))
        .collect();
    let existing_profile_ids: HashSet<&str> = existing_accounts
        .iter()
        .map(|(_, profile_id)| profile_id.as_str())
        .collect();
    let mut accounts: Vec<crate::store::Account> = Vec::new();
    let mut seen_ids: HashSet<String> = HashSet::new();
    let mut used_profile_ids: HashSet<String> = HashSet::new();
    let mut skipped_accounts = 0usize;
    for item in accounts_json {
        let Some(id) = item.get("id").and_then(|v| v.as_str()) else {
            skipped_accounts += 1;
            continue;
        };
        if crate::store::safe_id_component(id) != id || !seen_ids.insert(id.to_string()) {
            skipped_accounts += 1;
            continue;
        }
        let profile_id = match existing_profile_by_id.get(id) {
            // Same account already on this desktop: keep its
            // browser profile/session.
            Some(existing) => (*existing).to_string(),
            None => {
                // Desktop exports carry profileId as an extra
                // field (Android ignores it); reuse it only when
                // it is a valid UUID that no existing or imported
                // account already owns.
                let claimed = item.get("profileId").and_then(|v| v.as_str()).filter(|p| {
                    uuid::Uuid::parse_str(p).is_ok()
                        && !existing_profile_ids.contains(p)
                        && !used_profile_ids.contains(*p)
                });
                claimed
                    .map(str::to_string)
                    .unwrap_or_else(|| uuid::Uuid::new_v4().to_string())
            }
        };
        if !used_profile_ids.insert(profile_id.clone()) {
            skipped_accounts += 1;
            continue;
        }
        let auto_approve = crate::autoapprove::AutoApproveConfig {
            enabled: item
                .get("autoApproveEnabled")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
            smart: item
                .get("autoApproveSmart")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
            warned: item
                .get("autoApproveWarned")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
            trusted_sites: json_string_list(item.get("trustedSites")),
            trusted_categories: json_string_list(item.get("trustedCategories")),
            trusted_chats: json_string_list(item.get("trustedChats")),
        }
        // Backup import forces auto-approve off (repo rule), and
        // the warning must be accepted again on this machine.
        .sanitized(true);
        accounts.push(crate::store::Account {
            id: id.to_string(),
            name: crate::wgconf::sanitize_name(
                item.get("name").and_then(|v| v.as_str()).unwrap_or(""),
                "Account",
            ),
            profile_id,
            last_url: None,
            email: item
                .get("email")
                .and_then(|v| v.as_str())
                .and_then(normalize_email),
            email_autofill: item
                .get("emailAutofill")
                .and_then(|v| v.as_bool())
                .unwrap_or(true),
            last_active_at: item
                .get("lastActiveMs")
                .and_then(|v| v.as_u64())
                .filter(|ms| *ms > 0)
                .map(|ms| ms / 1_000),
            sleeping: item
                .get("sleeping")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
            pinned: item
                .get("pinned")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
            auto_approve,
            folder_id: item
                .get("folderId")
                .and_then(|v| v.as_str())
                .filter(|f| !f.is_empty() && crate::store::safe_id_component(f) == *f)
                .map(str::to_string),
            weekly_used_pct: None,
            additional_millions: None,
        });
    }
    let active_account_id = pref_str("activeAccountId")
        .filter(|active| accounts.iter().any(|a| &a.id == active))
        .or_else(|| accounts.first().map(|a| a.id.clone()));

    // ---- folders / projects (JSON-array strings in prefs)
    let parse_organize = |key: &str| -> serde_json::Value {
        pref_str(key)
            .and_then(|raw| serde_json::from_str(&raw).ok())
            .unwrap_or_else(|| serde_json::json!([]))
    };
    let mut folders: Vec<crate::organize::AccountFolder> =
        serde_json::from_value(parse_organize("accountFolders")).unwrap_or_default();
    let mut projects: Vec<crate::organize::Project> =
        serde_json::from_value(parse_organize("projects")).unwrap_or_default();
    if folders.len() > crate::organize::MAX_FOLDERS
        || projects.len() > crate::organize::MAX_PROJECTS
        || crate::organize::validate_strict(&folders, &projects).is_err()
    {
        // Organization is display metadata: a crafted folder/chat
        // list must not reject the whole restore (accounts, rooms
        // and sessions matter more), but it also must not smuggle
        // a non-muse.ai chat link in. Drop it, keep the rest.
        folders.clear();
        projects.clear();
        for account in &mut accounts {
            account.folder_id = None;
        }
    }

    // ---- VPN profiles (metadata + conf for the vault)
    let vpn_json = payload
        .get("vpnProfiles")
        .and_then(|v| v.as_array())
        .cloned()
        .unwrap_or_default();
    if vpn_json.len() > TIMDRAMA_MAX_PROFILES {
        return Err(
            "That backup contains an implausible number of VPN profiles. Nothing was changed."
                .to_string(),
        );
    }
    let mut profiles: Vec<crate::store::VpnProfileMeta> = Vec::new();
    let mut profile_confs: Vec<(String, String)> = Vec::new();
    let mut id_remap: HashMap<String, String> = HashMap::new();
    let mut skipped_profiles = 0usize;
    for item in &vpn_json {
        let conf = item.get("conf").and_then(|v| v.as_str()).unwrap_or("");
        if conf.is_empty() || conf.len() > TIMDRAMA_MAX_CONF_BYTES {
            skipped_profiles += 1;
            continue;
        }
        // The strict wgconf whitelist is the only config entry
        // point; a broken/hostile conf skips that profile instead
        // of failing the whole restore (Android does the same).
        let Ok(parsed) = crate::wgconf::parse_wireguard_conf(conf) else {
            skipped_profiles += 1;
            continue;
        };
        let summary = crate::wgconf::summarize(&parsed);
        let claimed_id = item.get("id").and_then(|v| v.as_str()).unwrap_or("");
        let id = if crate::store::safe_id_component(claimed_id) == claimed_id
            && !claimed_id.is_empty()
            && !existing_vault_ids.contains(claimed_id)
            && !profiles.iter().any(|p| p.id == claimed_id)
        {
            claimed_id.to_string()
        } else {
            uuid::Uuid::new_v4().to_string()
        };
        if !claimed_id.is_empty() {
            id_remap.insert(claimed_id.to_string(), id.clone());
        }
        profiles.push(crate::store::VpnProfileMeta {
            id: id.clone(),
            name: crate::wgconf::sanitize_name(
                item.get("name").and_then(|v| v.as_str()).unwrap_or(""),
                "VPN profile",
            ),
            // Android stores no provider; the conf is the truth.
            provider: "WireGuard".to_string(),
            endpoint_host: summary.endpoint_host,
            endpoint_port: summary.endpoint_port,
            config_hash: Some(crate::config_hash(conf)),
        });
        profile_confs.push((id, conf.to_string()));
    }
    let selected_profile_id = payload
        .get("selectedProfileId")
        .and_then(|v| v.as_str())
        .and_then(|selected| id_remap.get(selected).cloned())
        .filter(|selected| profiles.iter().any(|p| &p.id == selected))
        .or_else(|| profiles.first().map(|p| p.id.clone()));

    // ---- cookies per account (vault only, muse.ai only)
    let mut cookies = Vec::new();
    let mut cookies_failed = Vec::new();
    if let Some(map) = payload.get("accountCookies").and_then(|v| v.as_object()) {
        if map.len() > TIMDRAMA_MAX_ACCOUNTS {
            return Err(
                "That backup contains an implausible number of cookie entries. Nothing was changed."
                    .to_string(),
            );
        }
        for (account_id, raw) in map {
            let Some(account) = accounts.iter().find(|a| &a.id == account_id) else {
                cookies_failed.push(account_id.clone());
                continue;
            };
            let parsed = raw
                .as_str()
                .ok_or_else(|| "not a string".to_string())
                .and_then(|text| crate::cookie::parse_cookie_paste(text, "en"))
                .and_then(|list| crate::cookie::validate_stored(&list).map(|()| list));
            match parsed {
                Ok(list) => cookies.push((account.id.clone(), account.name.clone(), list)),
                Err(_) => cookies_failed.push(account.name.clone()),
            }
        }
    }

    let drama = sanitize_timdrama_drama(
        payload
            .get("timdramaPrefs")
            .unwrap_or(&serde_json::Value::Null),
    )?;
    let (roomchat, rooms) =
        sanitize_timdrama_roomchat(payload.get("roomchat").unwrap_or(&serde_json::Value::Null))?;
    let ui_language = pref_str("uiLanguage").filter(|lang| matches!(lang.as_str(), "en" | "id"));

    Ok(TimdramaImport {
        accounts,
        active_account_id,
        folders,
        projects,
        profiles,
        profile_confs,
        selected_profile_id,
        cookies,
        cookies_failed,
        drama,
        roomchat,
        rooms,
        skipped_accounts,
        skipped_profiles,
        ui_language,
    })
}

/// Build the Android-shaped payload from desktop state. Confs and
/// cookies are read from the vault by the command layer and passed
/// in; they land only inside the encrypted file.
pub fn build_timdrama_payload(
    state: &State,
    profile_confs: &[(String, String)],
    account_cookies: &[(String, Vec<crate::cookie::StoredCookie>)],
    drama: &serde_json::Value,
    roomchat: &serde_json::Value,
    exported_at_ms: u64,
    version_name: &str,
) -> Result<serde_json::Value, String> {
    let accounts: Vec<serde_json::Value> = state
        .accounts
        .iter()
        .map(|account| {
            serde_json::json!({
                "id": account.id,
                "name": account.name,
                "email": account.email.clone().unwrap_or_default(),
                "emailAutofill": account.email_autofill,
                "lastActiveMs": account.last_active_at.map(|s| s * 1_000).unwrap_or(0),
                "sessionStatus": "NOT_OPENED",
                "sleeping": account.sleeping,
                "pinned": account.pinned,
                // Android import forces this off; exported as-is.
                "autoApproveEnabled": account.auto_approve.enabled,
                "autoApproveWarned": account.auto_approve.warned,
                "autoApproveSmart": account.auto_approve.smart,
                "trustedSites": account.auto_approve.trusted_sites,
                "trustedCategories": account.auto_approve.trusted_categories,
                "trustedChats": account.auto_approve.trusted_chats,
                "folderId": account.folder_id.clone().unwrap_or_default(),
                // Extra field Android ignores (its loader reads
                // known keys only); lets a desktop re-import keep
                // the same browser profile.
                "profileId": account.profile_id,
            })
        })
        .collect();
    let endpoint_label = |meta: &crate::store::VpnProfileMeta| -> String {
        if meta.endpoint_host.contains(':') {
            format!("[{}]:{}", meta.endpoint_host, meta.endpoint_port)
        } else {
            format!("{}:{}", meta.endpoint_host, meta.endpoint_port)
        }
    };
    let profiles_meta: Vec<serde_json::Value> = state
        .profiles
        .iter()
        .map(|meta| {
            serde_json::json!({
                "id": meta.id,
                "name": meta.name,
                "endpoint": endpoint_label(meta),
            })
        })
        .collect();
    let conf_by_id: std::collections::HashMap<&str, &str> = profile_confs
        .iter()
        .map(|(id, conf)| (id.as_str(), conf.as_str()))
        .collect();
    let vpn_profiles: Vec<serde_json::Value> = state
        .profiles
        .iter()
        .filter_map(|meta| {
            conf_by_id.get(meta.id.as_str()).map(|conf| {
                serde_json::json!({
                    "id": meta.id,
                    "name": meta.name,
                    "endpoint": endpoint_label(meta),
                    "conf": conf,
                })
            })
        })
        .collect();
    let mut cookies_obj = serde_json::Map::new();
    for (account_id, cookies) in account_cookies {
        if cookies.is_empty() || !state.accounts.iter().any(|a| &a.id == account_id) {
            continue;
        }
        // Android serializeCookies shape (JSON-array string), so
        // domain/path survive; its parser also accepts headers.
        let text = serde_json::to_string(cookies).map_err(|e| e.to_string())?;
        cookies_obj.insert(account_id.clone(), serde_json::Value::String(text));
    }
    let (roomchat, _rooms) = sanitize_timdrama_roomchat(roomchat)?;
    // Android applies musedeckPrefs wholesale into
    // SharedPreferences: omit empty optionals instead of writing
    // "" over a real value on the phone.
    let mut prefs = serde_json::Map::new();
    prefs.insert(
        "accounts".to_string(),
        serde_json::Value::String(serde_json::to_string(&accounts).map_err(|e| e.to_string())?),
    );
    if let Some(active) = &state.active_account_id {
        prefs.insert(
            "activeAccountId".to_string(),
            serde_json::Value::String(active.clone()),
        );
    }
    prefs.insert(
        "profiles".to_string(),
        serde_json::Value::String(
            serde_json::to_string(&profiles_meta).map_err(|e| e.to_string())?,
        ),
    );
    if let Some(selected) = &state.selected_profile_id {
        prefs.insert(
            "selectedProfileId".to_string(),
            serde_json::Value::String(selected.clone()),
        );
    }
    prefs.insert(
        "accountFolders".to_string(),
        serde_json::Value::String(
            serde_json::to_string(&state.folders).map_err(|e| e.to_string())?,
        ),
    );
    prefs.insert(
        "projects".to_string(),
        serde_json::Value::String(
            serde_json::to_string(&state.projects).map_err(|e| e.to_string())?,
        ),
    );
    if let Some(lang) = &state.ui_language {
        prefs.insert(
            "uiLanguage".to_string(),
            serde_json::Value::String(lang.clone()),
        );
    }
    Ok(serde_json::json!({
        "app": "Tim Drama Muse",
        "exportedAtMs": exported_at_ms,
        "versionName": version_name,
        "musedeckPrefs": prefs,
        "timdramaPrefs": sanitize_timdrama_drama(drama)?,
        "roomchat": roomchat,
        "vpnProfiles": vpn_profiles,
        "selectedProfileId": state.selected_profile_id.clone().unwrap_or_default(),
        "accountCookies": cookies_obj,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::{Account, VpnProfileMeta};

    fn payload() -> BackupPayload {
        let mut state = State::default();
        state.accounts.push(Account {
            id: "a1".into(),
            name: "Work".into(),
            profile_id: "11111111-1111-4111-8111-111111111111".into(),
            last_url: None,
            email: None,
            email_autofill: true,
            last_active_at: None,
            sleeping: false,
            pinned: false,
            auto_approve: crate::autoapprove::AutoApproveConfig::default(),
            folder_id: None,
            weekly_used_pct: None,
            additional_millions: None,
        });
        state.profiles.push(VpnProfileMeta {
            id: "p1".into(),
            name: "NL-FREE".into(),
            provider: "proton".into(),
            endpoint_host: "185.159.157.131".into(),
            endpoint_port: 51820,
            config_hash: None,
        });
        let mut vault_entries = BTreeMap::new();
        vault_entries.insert(
            "p1".to_string(),
            "[Interface]\nPrivateKey = super-secret-key".to_string(),
        );
        BackupPayload {
            state,
            vault_entries,
        }
    }

    #[test]
    fn backup_roundtrip_and_no_plaintext() {
        let text = encrypt_backup(&payload(), "correct horse battery").unwrap();
        assert!(!text.contains("super-secret-key"));
        assert!(!text.contains("PrivateKey"));
        let back = decrypt_backup(&text, "correct horse battery").unwrap();
        assert_eq!(back.state.accounts[0].name, "Work");
        assert_eq!(back.state.profiles[0].name, "NL-FREE");
        assert!(back.vault_entries["p1"].contains("super-secret-key"));
    }

    #[test]
    fn crafted_backup_is_rejected_or_sanitized() {
        // Path-traversal account id.
        let mut bad = payload();
        bad.state.accounts[0].id = "../../Documents".into();
        assert!(validate_payload(&mut bad).is_err());
        // Duplicate profile id across vault namespace.
        let mut bad = payload();
        bad.state.alt_profiles.push(crate::store::AltProfileMeta {
            id: "p1".into(),
            name: "dup".into(),
            kind: "vless".into(),
            host: "example.com".into(),
            port: 443,
            summary: String::new(),
            config_hash: None,
            username: None,
            host_key_fingerprint: None,
        });
        assert!(validate_payload(&mut bad).is_err());
        // Foreign-domain cookie entry.
        let mut bad = payload();
        bad.vault_entries.insert(
            "cookie:a1".into(),
            r#"[{"name":"s","value":"x","domain":"google.com","path":"/"}]"#.into(),
        );
        assert!(validate_payload(&mut bad).is_err());
        // Unknown vault key.
        let mut bad = payload();
        bad.vault_entries.insert("surprise".into(), "x".into());
        assert!(validate_payload(&mut bad).is_err());
        // Soft settings sanitize; download dir never imports.
        let mut soft = payload();
        soft.state.download_dir = Some("C:\\Startup".into());
        soft.state.zoom = 99.0;
        soft.state.hotkey = "ctrl+alt+delete".into();
        soft.state
            .media_permissions
            .push(crate::media::MediaPermission {
                account_id: "a1".into(),
                host: "evil.example".into(),
                kind: "microphone".into(),
                decision: "allow".into(),
            });
        validate_payload(&mut soft).unwrap();
        assert!(soft.state.download_dir.is_none());
        assert_eq!(soft.state.zoom, 1.5);
        assert_eq!(soft.state.hotkey, "ctrl+alt+v");
        assert!(soft.state.media_permissions.is_empty());
        // A media "allow" is per-machine consent: a backup must not
        // pre-grant the microphone on the importing machine. A
        // "block" is safe to carry over.
        let mut soft = payload();
        for decision in ["allow", "block"] {
            soft.state
                .media_permissions
                .push(crate::media::MediaPermission {
                    account_id: "a1".into(),
                    host: "muse.ai".into(),
                    kind: "microphone".into(),
                    decision: decision.into(),
                });
        }
        validate_payload(&mut soft).unwrap();
        assert_eq!(soft.state.media_permissions.len(), 1);
        assert_eq!(soft.state.media_permissions[0].decision, "block");
        // Two accounts sharing one profile_id would share one
        // browser session; reject like duplicate account ids.
        let mut bad = payload();
        let mut twin = bad.state.accounts[0].clone();
        twin.id = "a2".into();
        bad.state.accounts.push(twin);
        assert!(validate_payload(&mut bad).is_err());
        // An unknown manual proxy type must not silently become
        // SOCKS5 at apply time.
        let mut bad = payload();
        bad.state.route = crate::route::RoutePref::Manual {
            proxy_type: "https".into(),
            host: "proxy.example".into(),
            port: 8080,
            username: String::new(),
        };
        assert!(validate_payload(&mut bad).is_err());
        // Missing active/selected fall back to real entries, a bogus
        // auto-lock interval resets, and a route kind pointing at the
        // wrong profile kind falls back to Direct instead of failing
        // later with a misleading damaged-login error.
        let mut soft = payload();
        soft.state.active_account_id = None;
        soft.state.selected_profile_id = None;
        soft.state.auto_lock_minutes = 7;
        soft.state.alt_profiles.push(crate::store::AltProfileMeta {
            id: "alt1".into(),
            name: "ssh box".into(),
            kind: "ssh".into(),
            host: "example.com".into(),
            port: 22,
            summary: String::new(),
            config_hash: None,
            username: None,
            host_key_fingerprint: None,
        });
        soft.state.route = crate::route::RoutePref::Xray {
            profile_id: "alt1".into(),
        };
        validate_payload(&mut soft).unwrap();
        assert_eq!(soft.state.active_account_id.as_deref(), Some("a1"));
        assert_eq!(soft.state.selected_profile_id.as_deref(), Some("p1"));
        assert_eq!(soft.state.auto_lock_minutes, 0);
        assert!(matches!(soft.state.route, crate::route::RoutePref::Direct));
    }

    #[test]
    fn folders_and_projects_roundtrip_and_validate() {
        let mut p = payload();
        p.state.folders.push(crate::organize::AccountFolder {
            id: "f1".into(),
            name: "Work".into(),
            collapsed: true,
        });
        p.state.accounts[0].folder_id = Some("f1".into());
        p.state.projects.push(crate::organize::Project {
            id: "p1".into(),
            name: "Launch".into(),
            collapsed: false,
            chats: vec![crate::organize::SavedChat {
                id: "c1".into(),
                title: "Plan".into(),
                url: "https://muse.ai/chat/abc".into(),
                account_id: "a1".into(),
            }],
        });
        let text = encrypt_backup(&p, "correct horse battery").unwrap();
        let mut back = decrypt_backup(&text, "correct horse battery").unwrap();
        validate_payload(&mut back).unwrap();
        assert_eq!(back.state.folders[0].name, "Work");
        assert!(back.state.folders[0].collapsed);
        assert_eq!(back.state.accounts[0].folder_id.as_deref(), Some("f1"));
        assert_eq!(back.state.projects[0].chats[0].title, "Plan");
        // A crafted non-muse.ai saved chat rejects the backup.
        back.state.projects[0].chats[0].url = "https://evil.example/".into();
        assert!(validate_payload(&mut back).is_err());
        // A chat whose account is missing stays, marked gone.
        let mut orphan = payload();
        orphan.state.projects.push(crate::organize::Project {
            id: "p1".into(),
            name: "Launch".into(),
            collapsed: false,
            chats: vec![crate::organize::SavedChat {
                id: "c1".into(),
                title: "Plan".into(),
                url: "https://muse.ai/chat/abc".into(),
                account_id: "gone".into(),
            }],
        });
        validate_payload(&mut orphan).unwrap();
        assert_eq!(orphan.state.projects[0].chats[0].account_id, "");
    }

    #[test]
    fn wrong_password_and_corrupt_file_fail_cleanly() {
        let text = encrypt_backup(&payload(), "correct horse battery").unwrap();
        let err = decrypt_backup(&text, "wrong password").unwrap_err();
        assert!(err.contains("kata sandi salah"));
        assert!(decrypt_backup("not json", "whatever123").is_err());
        assert!(decrypt_backup("{\"magic\":\"other\"}", "whatever123").is_err());
        // Tampered ciphertext must not decrypt.
        let tampered = text.replacen("ciphertext\": \"", "ciphertext\": \"AAAA", 1);
        assert!(decrypt_backup(&tampered, "correct horse battery").is_err());
        assert!(encrypt_backup(&payload(), "short").is_err());
    }
    // ---- Tim Drama (Android) compatibility ----

    fn timdrama_payload() -> serde_json::Value {
        // Throwaway WireGuard keys (same fixtures as wgconf tests).
        let conf = "[Interface]\nPrivateKey = uCTIK+56CPyCvwJxmU5dBfuyJvPuSXAq1FzHdnIxe1Q=\nAddress = 10.200.200.2/32\n[Peer]\nPublicKey = QP+A67Z2UBrMgvNIdHv8gPel5URWNLS4B3ZQ2hQIZlg=\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = nl.example.com:51820\n";
        let accounts = serde_json::json!([
            {
                "id": "acc-1", "name": "Sutradara", "email": "A@Example.com",
                "emailAutofill": true, "lastActiveMs": 1_700_000_000_000u64,
                "sessionStatus": "MUSE_LOADED", "sleeping": false, "pinned": true,
                "autoApproveEnabled": true, "autoApproveWarned": true,
                "autoApproveSmart": true, "trustedSites": ["example.com"],
                "trustedCategories": ["open-site"], "trustedChats": [],
                "folderId": "f1"
            },
            { "id": "../evil", "name": "Traversal" },
            { "id": "acc-2", "name": "Penulis", "email": "not-an-email", "folderId": "" }
        ]);
        serde_json::json!({
            "app": "Tim Drama Muse",
            "exportedAtMs": 1_700_000_000_000u64,
            "versionName": "1.0",
            "musedeckPrefs": {
                "accounts": accounts.to_string(),
                "activeAccountId": "acc-2",
                "accountFolders": "[{\"id\":\"f1\",\"name\":\"Tim\",\"collapsed\":false}]",
                "projects": "[]",
                "uiLanguage": "id"
            },
            "timdramaPrefs": {
                "role_assignments": "{\"Sutradara\":\"acc-1\"}",
                "episode_title": "Ep 1",
                "talk_token": "talk-secret",
                "talk_token_enc": "device-blob"
            },
            "roomchat": {
                "url": "https://example.supabase.co",
                "anon": "sb_publishable_example",
                "draft": "",
                "aiActivated": "{}",
                "roomsJson": "[{\"id\":\"r1\",\"name\":\"Room\",\"token\":\"member-secret\"}]"
            },
            "vpnProfiles": [
                { "id": "vpn-1", "name": "NL", "endpoint": "nl.example.com:51820", "conf": conf },
                { "id": "vpn-bad", "name": "Broken", "endpoint": "", "conf": "not a conf" }
            ],
            "selectedProfileId": "vpn-1",
            "accountCookies": {
                "acc-1": "[{\"name\":\"session\",\"value\":\"abc123\",\"domain\":\".muse.ai\",\"path\":\"/\"}]",
                "acc-2": "[{\"name\":\"session\",\"value\":\"x\",\"domain\":\".google.com\",\"path\":\"/\"}]",
                "ghost": "session=zzz"
            }
        })
    }

    #[test]
    fn timdrama_roundtrip_and_no_plaintext() {
        let payload = timdrama_payload();
        let text = encrypt_timdrama_backup(&payload, "correct horse battery").unwrap();
        assert!(!text.contains("talk-secret"));
        assert!(!text.contains("member-secret"));
        assert!(!text.contains("PrivateKey"));
        assert!(!text.contains("abc123"));
        let envelope: serde_json::Value = serde_json::from_str(&text).unwrap();
        assert_eq!(envelope["format"], "timdrama-muse-backup");
        assert_eq!(envelope["version"], 1);
        assert_eq!(envelope["kdf"], "PBKDF2WithHmacSHA256");
        assert_eq!(envelope["iterations"], 210_000);
        let back = decrypt_timdrama_backup(&text, "correct horse battery").unwrap();
        assert_eq!(back, payload);
        assert!(encrypt_timdrama_backup(&payload, "short").is_err());
    }

    #[test]
    fn timdrama_wrong_password_and_foreign_file() {
        let text = encrypt_timdrama_backup(&timdrama_payload(), "correct horse battery").unwrap();
        let err = decrypt_timdrama_backup(&text, "wrong password").unwrap_err();
        assert!(err.contains("kata sandi salah"));
        assert!(decrypt_timdrama_backup("not json", "whatever123").is_err());
        assert!(decrypt_timdrama_backup("{\"format\":\"other\"}", "whatever123").is_err());
        // A desktop Argon2 backup is foreign here, and vice versa.
        let desktop = encrypt_backup(&payload(), "correct horse battery").unwrap();
        assert!(decrypt_timdrama_backup(&desktop, "correct horse battery").is_err());
        assert!(decrypt_backup(&text, "correct horse battery").is_err());
        // Tampered ciphertext must not decrypt.
        let tampered = text.replacen("\"data\": \"", "\"data\": \"AAAA", 1);
        assert!(decrypt_timdrama_backup(&tampered, "correct horse battery").is_err());
        // Absurd iteration counts are rejected before deriving.
        let mut envelope: serde_json::Value = serde_json::from_str(&text).unwrap();
        envelope["iterations"] = serde_json::json!(10);
        assert!(decrypt_timdrama_backup(&envelope.to_string(), "correct horse battery").is_err());
    }

    #[test]
    fn detect_accepts_both_formats_before_password() {
        // Fixture format lama client: envelope Tim Drama hasil
        // ekspor Android/PC (format/version/kdf/iterations/salt/iv/data).
        let timdrama =
            encrypt_timdrama_backup(&timdrama_payload(), "correct horse battery").unwrap();
        assert_eq!(detect_backup_kind(&timdrama).unwrap(), BackupKind::TimDrama);
        let desktop = encrypt_backup(&payload(), "correct horse battery").unwrap();
        assert_eq!(detect_backup_kind(&desktop).unwrap(), BackupKind::Desktop);
        // Bukan backup vs rusak dibedakan, sebelum kata sandi diminta.
        let err = detect_backup_kind("{\"data\":\"AAAA\"}").unwrap_err();
        assert!(err.contains("bukan backup"), "{err}");
        let err = detect_backup_kind("bukan json").unwrap_err();
        assert!(err.contains("bukan backup"), "{err}");
        let err = detect_backup_kind(
            "{\"format\":\"timdrama-muse-backup\",\"version\":1,\"kdf\":\"PBKDF2WithHmacSHA256\"}",
        )
        .unwrap_err();
        assert!(err.contains("rusak"), "{err}");
        // Roundtrip format ekspor sekarang (Tim Drama) utuh.
        let back = decrypt_timdrama_backup(&timdrama, "correct horse battery").unwrap();
        assert_eq!(back, timdrama_payload());
        let err = decrypt_timdrama_backup(&timdrama, "salah sandi").unwrap_err();
        assert!(err.contains("kata sandi salah"), "{err}");
        let err = decrypt_backup(&desktop, "salah sandi").unwrap_err();
        assert!(err.contains("kata sandi salah"), "{err}");
    }

    #[test]
    fn timdrama_payload_maps_to_desktop_state() {
        let import =
            parse_timdrama_payload(&timdrama_payload(), &[], &std::collections::HashSet::new())
                .unwrap();
        // Traversal id skipped, the rest mapped.
        assert_eq!(import.accounts.len(), 2);
        assert_eq!(import.skipped_accounts, 1);
        let first = &import.accounts[0];
        assert_eq!(first.name, "Sutradara");
        assert_eq!(first.email.as_deref(), Some("a@example.com"));
        assert_eq!(first.last_active_at, Some(1_700_000_000));
        assert!(first.pinned);
        assert_eq!(first.folder_id.as_deref(), Some("f1"));
        // Auto-approve forced off + warning reset, trust list kept.
        assert!(!first.auto_approve.enabled);
        assert!(!first.auto_approve.smart);
        assert!(!first.auto_approve.warned);
        assert_eq!(first.auto_approve.trusted_sites, vec!["example.com"]);
        // Fresh browser profile UUID generated (Android has none).
        assert!(uuid::Uuid::parse_str(&first.profile_id).is_ok());
        assert_ne!(first.profile_id, import.accounts[1].profile_id);
        // Bad e-mail dropped, not guessed.
        assert!(import.accounts[1].email.is_none());
        assert_eq!(import.active_account_id.as_deref(), Some("acc-2"));
        assert_eq!(import.folders.len(), 1);
        assert_eq!(import.ui_language.as_deref(), Some("id"));
        // Broken conf skipped; good profile meta from parsed conf.
        assert_eq!(import.profiles.len(), 1);
        assert_eq!(import.skipped_profiles, 1);
        assert_eq!(import.profiles[0].endpoint_host, "nl.example.com");
        assert_eq!(import.profiles[0].endpoint_port, 51820);
        assert_eq!(import.selected_profile_id.as_deref(), Some("vpn-1"));
        assert_eq!(import.profile_confs.len(), 1);
        // Cookies: muse.ai stored, foreign domain + ghost refused.
        assert_eq!(import.cookies.len(), 1);
        assert_eq!(import.cookies[0].0, "acc-1");
        assert_eq!(import.cookies[0].2[0].domain, "muse.ai");
        assert_eq!(import.cookies_failed.len(), 2);
        // Drama/roomchat sanitized; device blob never crosses.
        assert_eq!(import.drama["talk_token"], "talk-secret");
        assert!(import.drama.get("talk_token_enc").is_none());
        assert_eq!(import.rooms, 1);
        assert_eq!(import.roomchat["anon"], "sb_publishable_example");
    }

    #[test]
    fn timdrama_existing_profile_and_vault_collisions() {
        // acc-1 already on desktop: its browser profile is kept.
        let existing = vec![(
            "acc-1".to_string(),
            "22222222-2222-4222-8222-222222222222".to_string(),
        )];
        // vpn-1 collides with a desktop alt-route vault entry.
        let vault_ids: std::collections::HashSet<String> =
            ["vpn-1".to_string()].into_iter().collect();
        let import = parse_timdrama_payload(&timdrama_payload(), &existing, &vault_ids).unwrap();
        assert_eq!(
            import.accounts[0].profile_id,
            "22222222-2222-4222-8222-222222222222"
        );
        assert_ne!(import.profiles[0].id, "vpn-1");
        assert_eq!(
            import.selected_profile_id.as_deref(),
            Some(import.profiles[0].id.as_str())
        );
        assert_eq!(import.profile_confs[0].0, import.profiles[0].id);
    }

    #[test]
    fn timdrama_export_payload_is_android_shaped() {
        let mut state = State::default();
        state.accounts.push(Account {
            id: "acc-1".into(),
            name: "Sutradara".into(),
            profile_id: "11111111-1111-4111-8111-111111111111".into(),
            last_url: None,
            email: Some("a@example.com".into()),
            email_autofill: true,
            last_active_at: Some(1_700_000_000),
            sleeping: false,
            pinned: false,
            auto_approve: crate::autoapprove::AutoApproveConfig::default(),
            folder_id: None,
            weekly_used_pct: None,
            additional_millions: None,
        });
        state.active_account_id = Some("acc-1".into());
        state.profiles.push(VpnProfileMeta {
            id: "vpn-1".into(),
            name: "NL".into(),
            provider: "proton".into(),
            endpoint_host: "nl.example.com".into(),
            endpoint_port: 51820,
            config_hash: None,
        });
        state.selected_profile_id = Some("vpn-1".into());
        let confs = vec![(
            "vpn-1".to_string(),
            "[Interface]\nPrivateKey = x".to_string(),
        )];
        let cookies = vec![(
            "acc-1".to_string(),
            vec![crate::cookie::StoredCookie {
                name: "session".into(),
                value: "abc123".into(),
                domain: "muse.ai".into(),
                path: "/".into(),
            }],
        )];
        // Frontend shapes: drama with a nested object, roomchat
        // with a rooms array instead of roomsJson.
        let drama = serde_json::json!({
            "role_assignments": { "Sutradara": "acc-1" },
            "episode_title": "Ep 1",
            "talk_token_enc": "device-blob"
        });
        let roomchat = serde_json::json!({
            "url": "https://example.supabase.co",
            "anon": "sb_publishable_example",
            "rooms": [{ "id": "r1", "token": "member-secret" }]
        });
        let payload = build_timdrama_payload(
            &state,
            &confs,
            &cookies,
            &drama,
            &roomchat,
            1_700_000_000_000,
            "0.4.1",
        )
        .unwrap();
        assert_eq!(payload["app"], "Tim Drama Muse");
        assert_eq!(payload["selectedProfileId"], "vpn-1");
        let accounts: serde_json::Value =
            serde_json::from_str(payload["musedeckPrefs"]["accounts"].as_str().unwrap()).unwrap();
        assert_eq!(accounts[0]["id"], "acc-1");
        assert_eq!(accounts[0]["lastActiveMs"], 1_700_000_000_000u64);
        assert_eq!(accounts[0]["sessionStatus"], "NOT_OPENED");
        assert_eq!(
            payload["vpnProfiles"][0]["endpoint"],
            "nl.example.com:51820"
        );
        assert!(payload["vpnProfiles"][0]["conf"]
            .as_str()
            .unwrap()
            .contains("PrivateKey"));
        // Nested drama object stringified like Android prefs.
        assert_eq!(
            payload["timdramaPrefs"]["role_assignments"],
            "{\"Sutradara\":\"acc-1\"}"
        );
        assert!(payload["timdramaPrefs"].get("talk_token_enc").is_none());
        assert!(payload["roomchat"]["roomsJson"]
            .as_str()
            .unwrap()
            .contains("member-secret"));
        // Cookie string is the Android serializeCookies shape and
        // round-trips through the desktop parser.
        let cookie_text = payload["accountCookies"]["acc-1"].as_str().unwrap();
        let parsed = crate::cookie::parse_cookie_paste(cookie_text, "en").unwrap();
        assert_eq!(parsed[0].value, "abc123");
        // Full circle: encrypt -> decrypt -> parse keeps profileId.
        let text = encrypt_timdrama_backup(&payload, "correct horse battery").unwrap();
        let back = decrypt_timdrama_backup(&text, "correct horse battery").unwrap();
        let import = parse_timdrama_payload(&back, &[], &std::collections::HashSet::new()).unwrap();
        assert_eq!(
            import.accounts[0].profile_id,
            "11111111-1111-4111-8111-111111111111"
        );
        assert_eq!(import.cookies.len(), 1);
        assert_eq!(import.rooms, 1);
    }

    #[test]
    fn timdrama_roomchat_rejects_secret_key_and_bad_rooms() {
        let secret = serde_json::json!({
            "url": "https://example.supabase.co",
            "anon": "sb_secret_example",
            "roomsJson": "[]"
        });
        assert!(sanitize_timdrama_roomchat(&secret).is_err());
        let bad_rooms = serde_json::json!({ "roomsJson": "not json" });
        assert!(sanitize_timdrama_roomchat(&bad_rooms).is_err());
        let bad_url = serde_json::json!({ "url": "http://example.com", "roomsJson": "[]" });
        assert!(sanitize_timdrama_roomchat(&bad_url).is_err());
    }

    #[test]
    fn timdrama_roomchat_accepts_local_http_server() {
        // Regresi 0.5.20: ekspor dari VPS (server lokal
        // http://127.0.0.1:8787) ditolak "invalid room server
        // URL" karena validator hanya menerima https.
        for url in [
            "http://127.0.0.1:8787",
            "http://localhost:8787",
            "http://100.64.1.2:8787",
            "http://192.168.1.10:8787",
            "http://mesin-vps.ts.net:8787",
            "https://room-ddec65d8.hirokiakihiko.web.id",
            "https://example.supabase.co",
        ] {
            let input = serde_json::json!({
                "url": url, "anon": "lokal", "roomsJson": "[]"
            });
            let (out, _) = sanitize_timdrama_roomchat(&input)
                .unwrap_or_else(|e| panic!("{url} harus diterima: {e}"));
            assert_eq!(out["url"], url);
        }
        // http publik, userinfo, dan skema lain tetap ditolak,
        // pesannya bahasa Indonesia.
        for url in [
            "http://example.com",
            "http://8.8.8.8:8787",
            "https://user:pass@example.supabase.co",
            "http://127.0.0.1@evil.example",
            "ftp://127.0.0.1",
        ] {
            let input = serde_json::json!({ "url": url, "roomsJson": "[]" });
            let err = sanitize_timdrama_roomchat(&input).unwrap_err();
            assert!(err.contains("tidak valid"), "{url}: {err}");
            assert!(err.contains("Tidak ada yang diubah"), "{url}: {err}");
        }
    }

    #[test]
    fn timdrama_filename_stamp() {
        // 2023-11-14T22:13:20Z
        assert_eq!(
            timdrama_backup_filename(1_700_000_000),
            "timdrama-backup-20231114-2213.json"
        );
        assert_eq!(
            timdrama_backup_filename(0),
            "timdrama-backup-19700101-0000.json"
        );
    }
}
