# Changelog

All notable changes to Muse Deck. Release downloads and checksums are on
[GitHub Releases](https://github.com/moccalatte/muse-deck/releases).

## Unreleased

- **Tim Drama drama20 / PC 0.5.21 — ekspor backup dari server
  lokal diperbaiki**: validator backup sebelumnya hanya
  menerima URL https, jadi ekspor dari VPS yang server room-nya
  `http://127.0.0.1:8787` selalu ditolak. Sekarang http host
  privat/lokal diterima (http publik tetap ditolak, pesan
  error bahasa Indonesia). Backup beralamat lokal yang diimpor
  di HP dialihkan ke tunnel server yang sama; di PC tetap
  diarahkan ke server lokal. Token dan sesi login tidak
  berubah.

- **Tim Drama drama19 / PC 0.5.20 — undangan peran menjangkau
  server lokal**: link undangan/setup agen tidak lagi membawa
  alamat `127.0.0.1` (poller agen di akun Muse berjalan di
  luar VPS, loopback di sana bukan server ini — peran diam
  saja) dan undangan lama Supabase yang disegarkan kini
  menunjuk tunnel HTTPS server lokal yang sama, token tetap.
  Teks setup menyuruh mengganti setup lama room ini. Aktivasi
  peran yang token tersimpannya hilang/tidak cocok tidak lagi
  buntu: satu konfirmasi mengganti token dan menyiapkan setup
  baru, akun karyawan tidak login ulang. Android kini
  memvalidasi token tersimpan sebelum mengirim setup. Mode
  pemantau memblokir aktivasi di PC seperti Android, dan kartu
  peran menyebut server tujuan setup-nya.

- **Tim Drama PC 0.5.19 — tes koneksi server lokal diperbaiki**:
  RPC ke server `http://127.0.0.1:8787` sebelumnya jatuh ke
  fetch WebView dan selalu "Failed to fetch" karena server
  room lokal tanpa CORS (preflight OPTIONS dijawab 501).
  Sekarang semua URL http, termasuk loopback, lewat backend
  Rust yang sama dengan RPC room privat lain.

- **Tim Drama drama18 / PC 0.5.18 — server room lokal jadi
  default**: instalasi baru PC menunjuk server lokal
  `http://127.0.0.1:8787`, Android lewat tunnel HTTPS ke server
  yang sama (anon `lokal`). UI selalu menyebut server yang
  dipakai (lokal/tunnel/Supabase lama/kustom). Import backup
  atau link undangan yang menunjuk Supabase lama tidak lagi
  dipakai diam-diam: aplikasi bertanya dulu, pilihan yang
  disorot server lokal/tunnel dengan token yang sama persis.
  Link undangan baru membawa server aktif; link tersimpan lama
  disegarkan alamatnya saat disalin/ditampilkan. Termasuk fix
  drama17 (import backup tidak force close).

- **Room fast replies**: setup now offers ⚡ Fast (the account
  stays on standby in a side chat and replies in seconds,
  ● ready, with the 15-minute check as fallback) or Hemat/Saver
  (checks every 15 minutes, ◔). No more waiting a quarter hour
  when you want a conversation.
- **Room poller honesty + quote replies + scenarios (desktop +
  Android)**: agents that check a room every ~15 minutes now show
  "checks periodically · last check N min ago" on Android too
  (it showed them offline most of the time), setup text starts
  the cursor at join so old history is never answered, replies
  are deduped so a retry cannot post twice, and unticking an
  account asks first because it stops its setup. Reply quotes
  the exact message; Brainstorm/Review/Plan/Decide/Handoff
  buttons fill the message box with a ready-made prompt and
  never send by themselves.
- **Android home-screen shortcut per account**: account menu ->
  Add to Home screen puts that account on the launcher; one tap
  opens it directly (VPN fail-closed rules unchanged).

- **Folders + projects (desktop + Android)**: group accounts into
  collapsible folders (drag on desktop, Move to folder menu on
  both; aggregate agent-radar badge + count per folder).
  Projects get their own full page (desktop rail entry, Android
  bottom tab) with their own search. **+ New side chat** in a
  project opens the chosen account's new-chat page and tracks
  it: send your first message and the chat is saved into the
  project by itself, no link to copy (paste-a-link and
  save-current-chat remain). Tracking shows a banner with
  cancel + time left, never files a wrong/ambiguous page, and
  times out honestly with nothing saved. Clicking a saved chat
  wakes that account and opens the chat in its own page;
  delete/move offer Undo; folders/projects travel in encrypted
  backups.
- **Room buttons fixed (desktop + Android)**: on an old
  roomchat schema, close/reopen/delete/leave/rename/member/
  task-edit buttons now say "re-Run the latest schema.sql" at
  click time instead of looking dead (confirm, then a 404 in an
  off-screen status line); every room action outcome is also
  toasted where you clicked, the room dialog can no longer be
  trapped unclickable behind another overlay, and your owner
  buttons come back even when the old schema hides your role.

## v0.4.1

- **Room & broadcast**: a full page of its own with numbered setup
  steps, an explicit **Save** + **Test connection** for the Supabase
  URL/key with a saved/connected status, secret-key rejection, and
  the agent stream in one chat box (incremental polling, no scroll
  jumps). Supabase roomchat with bot relay modes, broadcast to On
  accounts, prompt library, chat export, VPN ping, Ctrl+F.
- Fix Supabase connection test falsely reporting the publishable
  key as rejected (HTTP 401): PostgREST maps the schema's domain
  error errcode 42501 to 401 for anon callers. The app now reads
  the domain message, and schema.sql raises P0001 (HTTP 400) for
  domain errors. Re-running schema.sql is optional — the app
  accepts both.

## v0.4.0 (unified release — all platforms)

- **Ultra-compact desktop shell + agent radar + decision inbox.** Desktop is now one ultra-compact layout: a
  44px icon rail (Accounts / Internet route / Privacy /
  Settings + decision bell), a 200px account column, a 36px
  top bar with a route chip (**SG · VPN on · Asia/Singapore ·
  en-SG**), and a 22px status strip (route, verified IP,
  timezone/language following the route, last measured RAM,
  last download). Account rows are 34px — coloured avatar with
  radar dot, name, route country code, green toggle — with
  search, filter chips (All / Active / Sleep / Pinned), sort,
  pin, **Sleep idle accounts**, sleep/wake everything shown,
  and a short recent-activity list. There is a single density:
  the Comfortable/Compact toggle is gone. On Android the hub
  is its own full screen (tap the active account name, the
  bell, or **Accounts (n) ›** in the now-slim ☰ menu, which
  keeps only Internet route and Settings). A coloured radar dot per account
  shows the agent state read from that account's own page —
  working, done and unseen, waiting for your approval, or
  *possibly stuck*, which is a suspicion (working for a long
  time with no page change), not a verdict. The 🔔 decision
  inbox only collects and jumps to accounts that need you:
  approvals are never executed from the inbox, only on the
  Muse account page itself. No token/quota numbers are shown —
  there is no official source for them, so none are invented.
  The first-run tour is now 6 steps over the real UI, and
  existing users updating get a one-time 3-step "What's new"
  tour (skippable, never shown again).

- **Drawer column + phone-like windows (desktop).**
  The ☰ button hides/shows the 200px column (remembered across
  restarts; the icon rail always stays); drag the window as
  narrow as a phone (380px) and the column becomes an overlay
  drawer beside the rail — accounts, VPN, privacy and settings
  stay one tap away while the account page keeps the rest. The
  What's-new tour points it out once.

- **Notification sound on by default** for new installs
  (desktop and Android); an explicit earlier choice is kept.
  A second audit round fixed more edge cases before release:
  sign-in popups close on lock/route change, stale IP probes can
  no longer drop a freshly chosen tunnel, corrupted state files
  self-repair instead of locking the user out, Android downloads
  validate blob completeness and refuse https-to-http redirects,
  and the isolation script no longer leaks the system timezone
  through `Date.toString()`.

- **Stability and privacy audit .** A
  full expert audit of desktop and Android, fixing bugs before
  users hit them: fail-closed IP proof can no longer be fooled
  by IPv6 formatting, switching/deleting the active VPN profile
  blocks pages instantly, timezone offset no longer leaks
  through date formats, sign-in e-mail autofill stays on Muse
  pages only, backups are fully validated before import,
  downloads keep the right name/extension for every file type,
  the app lock cannot be bypassed by shortcuts, and changing
  the lock password works again. Existing users see a one-time
  "What's new" tour after updating (skippable, never shown
  again).

- **Android audit fixes .** VPN "connected" now
  requires a proven IP change (known real-IP baseline, same IP
  family); a missing selected profile at startup stays fail-closed
  instead of going direct; imported session cookies are no longer
  re-injected on every WebView creation (sign-out stays signed
  out); isolation follows only the selected profile and short
  location codes no longer match inside other words ("Super" is
  not Perth); downloads keep share intent per file, abort if the
  VPN drops mid-download, and keep the right extension/MIME
  (no `report.docx.zip`); update checks skip prereleases and
  releases without a verifiable Android package; notification
  channels no longer mute each other; font-size/theme changes
  rebuild the shell without losing account pages or the tour.

## v0.3.7 (unified release — all platforms)

- **Timezone no longer sticks to the previous VPN profile.**
  Switching profiles (e.g. Singapore → Tokyo) now updates the
  timezone/language every open account page reports, without
  restarting the app: isolation configs carry a generation so a
  stale stored config can never override the current profile,
  the config push and page reload happen atomically, and a page
  that booted with a stale config self-heals with one controlled
  reload. Login sessions are untouched. Android reloads every
  awake account on profile switch/connect, not just the active
  one, and isolation always follows the selected profile.

## v0.3.6 (unified release — all platforms)

- **Download & install updates in-app.** The update card/dialog
  now downloads the new release package for your platform,
  verifies its SHA-256 against the official SHA256SUMS.txt
  (mismatch = discarded, nothing installed), installs it, and
  restarts the app. Android hands the verified APK to the system
  installer for your confirmation. The release page link remains.
- **Broader VLESS/VMess links.** VMess without the version field
  and vmess://uuid@host:port links now parse; transports TCP
  (incl. HTTP header), WebSocket, gRPC, HTTPUpgrade, and XHTTP
  are supported, with VLESS REALITY/TLS and xtls-rprx-vision flow.
  Links that cannot work are refused with a clear reason.

## v0.3.5 (unified release — all platforms)

- **Clean up button (App, backup & lock).** Puts every non-active
  awake account to sleep (closing its webview frees the renderer;
  the login session stays on disk), clears page caches without
  touching cookies/sessions, and shows honest process-tree memory
  before → after. Page caches are also cleared automatically
  every ~30 minutes, and the WireGuard/Xray sidecars now run with
  a capped Go heap so the tunnel process stays small.

## v0.3.4 (unified release — all platforms)

- **External links open in your system browser.** Clicking a link
  to another site inside a Muse account page (a GitHub release
  link in a chat, say) now reliably opens the OS default browser
  on desktop and Android, instead of sometimes doing nothing.
  Internal muse.ai and sign-in links stay inside the account,
  downloads stay in-app, and only http/https links ever leave
  the app. If the browser cannot be opened, the app says so
  instead of failing silently.

## v0.3.3 (unified release — all platforms)

- **Leak test no longer cries LEAK on a healthy VPN.** The exit
  IP is now measured by the app through the same local route
  forwarder account traffic uses, instead of a fetch from the
  leak-test page itself — that browser path could report the
  direct IP while the tunnel was connected and healthy
  (timezone/language were already correct). While the route is
  blocked the measurement fails closed and invents no number.

## v0.3.2 (unified release — all platforms)

- **Saving media on Android is obvious now.** Long-press a
  photo/video on the Muse page → **Save to phone** or
  **Save, then share…** (Drive, WhatsApp, …). Photos save to
  the Gallery (Pictures/Muse Deck), videos to the Gallery
  (Movies/Muse Deck), other files to Downloads — with the real
  name/extension, never `download.bin`, never overwriting.
  The finished notification names the file and opens it on
  tap; large files show progress; failures offer **Try
  again** plus the workaround note (ask Muse for a download
  link, or share to Google Drive). **☰ → Settings →
  Downloads** lists recent downloads with Open/Share per file.
  All download paths (blob/data/HTTP/artifact) stay inside
  the app, so the VPN fail-closed rule covers them too.

## v0.3.1 (unified release — all platforms)

- **Timezone no longer leaks while the VPN is off.** Privacy
  isolation in Auto mode now follows the selected VPN profile's
  country at all times, including Direct/VPN-off, on desktop and
  Android — timezone and language always come as a consistent pair
  from the same profile (before, Direct presented the system
  timezone next to the profile's language, e.g. Asia/Jakarta +
  en-SG with a Singapore profile). With no profile at all, Auto
  presents the neutral UTC + en-US pair — Auto never shows the
  real system timezone/language. Custom is unchanged; System
  (real values) remains explicit opt-in with a clear warning. The leak test now flags a presented timezone that
  does not match the selected profile even on the Direct route.

## v0.3.0 (unified release — all platforms)

- **One release for every platform from now on.** Desktop
  (v0.1.9) and Android (v0.2.6) version lines merge into a
  single v0.3.0 — the first number above both, so no platform's
  version goes backwards. One tag builds the Windows/macOS/
  Linux installers and the signed Android APK and publishes
  them on one release page with one combined `SHA256SUMS.txt`.
  Separate `vX.Y.Z-android` releases are retired; the Android
  update check understands the unified tag (and still reads
  the old `-android` tags).
- **Android: ☰ side menu.** The main screen is now clean — a
  slim top bar (☰ menu button, active account name, short VPN
  status), the Muse page filling the rest, and the small
  bottom bar. Accounts (+ Add account), Internet route
  (status, IP, VPN switch, import .conf, manage profiles),
  and Settings (privacy, leak test, language, updates,
  diagnostics, download folder, notifications, replay tour)
  live in a drawer that opens with ☰ or a left-edge swipe and
  closes on outside tap, Back, or picking an account.
- **Android: tour rebuilt on the real UI.** After picking a
  language, the numbered tour points at the actual ☰ button,
  account list, + Add account, VPN switch, and Settings —
  opening the drawer on the steps that live there — with large
  Next/Back/Skip buttons. Replay it anytime from
  ☰ → Settings → Replay the tour.
- **Android media downloads fixed.** blob:/data: downloads
  (previously refused on Android) and HTTP downloads now save
  inside the app to the Downloads folder or the custom folder:
  meaningful names kept, generic names become dated
  `muse-image-…​.png` / `muse-video-…​.mp4`, extensions fixed
  from magic bytes, collisions never overwrite, partial files
  are deleted on failure, and the toast/notification name the
  file and its location. HTTP downloads follow the VPN tunnel
  (fail-closed) instead of escaping through DownloadManager.
  Emulator-verified with real PNG/JPG/MP4/artifact files
  (name, size, magic bytes).
- All previous Android features kept: fail-closed VPN,
  .conf import, privacy isolation, leak test, cookie/e-mail
  per account, notifications, downloads, update check,
  diagnostics, sleep On/Off, honest sign-in status. Verified
  in the emulator at 360dp with large font, light and dark.

## v0.2.6 (Android)

- **Main screen rebuilt simple.** The giant "Internet route"
  panel and its rows of clipped buttons ("Privacy…",
  "Language…", "Updates…", …) are gone. The top is now one slim
  bar: VPN status + IP, the VPN switch, and a full-text
  **⚙ Settings** button. Below it the compact account list
  (bounded height, scrolls), the Muse page as large as
  possible, and a small bottom bar (back / forward / Reload /
  Home). All other menus live in **⚙ Settings** as full-text
  rows — import .conf, manage VPN profiles, privacy, leak
  test, language, updates, diagnostics, download folder,
  notifications — that wrap instead of being cut off, verified
  at 360dp width with large font scale in the emulator test.
- **Every main button is click-tested** in the emulator smoke
  test (settings, every settings row, account switch, account
  … menu, back/forward/reload/home, tour Next/Skip), with
  on-screen bounds asserted so nothing can sit off-screen.
- **Honest sign-in status.** The muse.ai home page shows a
  login form when signed out, so it no longer counts as
  "Signed in". Status now comes from page evidence (login form
  = **Not signed in**, chat composer = **Signed in**) read as
  booleans only — no page text leaves the page. Account rows
  show the short status only.
- **First-run tour rewritten** in plain numbered steps that
  match the new layout, with large Next/Skip/Finish buttons.
- **Play Protect, honestly:** the APK is sideloaded outside
  the Play Store, so Play Protect warnings are expected and
  cannot be promised away. The README now walks through
  checksum verification and safe install step by step
  (English + Bahasa Indonesia). Permissions audited and kept
  minimal: Internet, network state, opt-in notifications, and
  microphone/camera only on per-account approval — no SMS,
  contacts, accessibility, or install-packages permission.
  Release signing is explicitly v2+v3.

## v0.1.9 (desktop) / v0.2.5 (Android)

- **Android moved into this repository** — one download door for
  every platform. The Android app (`android/`, Kotlin) and its CI
  (unit tests, lint, emulator smoke) now live here next to the
  desktop app, and the v0.2.4 APK is attached to the v0.1.8
  release. The Android signing key changed after v0.2.4: the next
  Android release needs a one-time uninstall before installing
  (see the README); v0.2.4 itself installs normally. Android
  v0.2.5 is the first release signed with the new key.
- **Compact account list, one mode** — the List/Grid toggle is
  gone on desktop and Android. Each account is one small row:
  avatar, name, small status (signed in / last active), a green
  **On/Off** switch (On = awake, Off = sleeping to save RAM),
  and a **…** menu holding E-mail/Cookie/Rename/Delete. This
  fixes the v0.1.8 row overflowing the sidebar and clipping the
  account name/status and buttons.

## v0.1.8

- **New (optional): VLESS/VMess and SSH routes** under Internet
  route → Other route options, collapsed by default so the
  WireGuard VPN stays the clear default. Paste a `vless://` /
  `vmess://` link (TCP/WebSocket + TLS, REALITY, or no TLS; other
  transports refused with a plain-language EN/ID message) run by the
  bundled Xray core (pinned v26.11.9, SHA-256-verified; installer
  grows by tens of MB), or tunnel through your own VPS over SSH
  (password or key file, host-key fingerprint trust-on-first-use,
  changed key blocks with a warning). Links/logins are stored
  encrypted in the vault; both routes use the existing forwarder,
  so fail-closed IP proof, isolation, and the leak test apply
  unchanged.
- **Accounts**: sleep/wake per account (webview closed, RAM freed,
  login kept in profile, wake in one click through the same
  route/isolation, persisted across restarts), small Signed in /
  Not signed in / Not opened yet status per account, list/grid
  layout (persisted), tidy-up view
  (possible duplicates, may-need-sign-in guess, confirmed clear
  profile data; no quota numbers — no stable supported source, so
  session status + last active instead), per-account sign-in e-mail
  autofill (e-mail field only, no Muse password ever stored),
  optional per-account session-cookie import (encrypted, injected
  only into that account, deletable; muse.ai cookies only),
  Ctrl+1…9 / Ctrl+Tab account switching.
- **App**: update card with Download / Later / Skip this version
  (persisted), custom download folder, system notifications +
  optional sound for app events (route drop/reconnect, update,
  download finished), startup failures written to
  `startup-error.txt` in the data folder with the UI pointing at
  it. Tour gained an optional-routes step.
- **Docs/scripts**: one-command relay installer for your own Linux
  VPS (`scripts/relay/install-relay.sh`, WireGuard and/or VLESS,
  dry-run + clean uninstall) with EN/ID guides, plus an EN/ID guide
  for running a relay inside an agent container — including when
  that honestly cannot work. README gained a numbered step-by-step
  guide (EN + Bahasa Indonesia) and FAQ entries for the new
  options.

## v0.1.7

- **Fixed: Windows installer failed over a running copy** with "Error
  opening file for writing: …\Muse Deck\wireproxy.exe — Abort / Retry /
  Ignore". The app, its tray icon, or the wireproxy VPN engine still
  held the install files open. The NSIS installer (and uninstaller)
  now closes Muse Deck first — politely, then forcibly — targeting
  only processes running from the install folder, so another app's
  wireproxy is never touched. If closing still fails, setup asks in
  plain language ("Close Muse Deck (including its tray icon), then
  click Retry") instead of showing a raw file path. You no longer
  need to quit the app before upgrading.
- **New: app language English / Bahasa Indonesia + guided tour.**
  First launch asks your language on a big clear screen, then runs a
  step-by-step tour in that language (accounts, importing a .conf,
  the VPN switch and status/IP, privacy isolation, leak test,
  backup & lock) with Next/Back/Skip and visible progress. Existing
  users updating are never forced through it — one polite pointer,
  and the tour is always available from App, backup & lock ("Take
  the tour" / "Lihat panduan"). The app language is separate from
  the language websites see in Privacy isolation, and the labels say
  so. Provider .conf guides are translated too.
- **The VPN engine can no longer outlive the app on Windows.**
  wireproxy now runs in a kill-on-close job object, and every graceful
  exit path (window close, tray Quit, OS shutdown) stops it
  explicitly — an orphaned sidecar was what kept `wireproxy.exe`
  locked for the next installer.

## v0.1.6

- **Fixed: microphone (voice input) was always blocked.** Camera/microphone permissions were denied unconditionally, so Muse's voice input failed with "Microphone access is blocked". Now the first mic/camera attempt shows an in-app prompt — **Allow once** (a few minutes, never stored), **Always allow for this account**, or **Block** — stored per account and site, revocable in the Privacy isolation section, camera decided separately from microphone. Only `muse.ai` may prompt; sign-in provider pages cannot. Isolation is unchanged: geolocation stays blocked by default and WebRTC stays blocked even while the microphone is granted, so voice input cannot leak your IP around the route. Because the native permission handler must answer immediately, the first click is denied while the prompt shows — allow, then tap the mic again.

- **Sidebar reordered:** Accounts first, then Internet route, then Privacy isolation and App/backup/lock. The toolbar IP chip now also shows the route state (Direct/VPN/Proxy/Connecting/Blocked) so it stays visible at a glance.
- **Fixed: downloads saved as `download.bin`.** Images and videos from Muse arrived with no name and a `.bin` extension (the files themselves were intact). The app was discarding the filename the webview engine had already derived from the page (`download` attribute / `Content-Disposition`) and naming every file after the last URL segment — Muse's CDN URLs end in `/download`. Now the suggested name is kept when it means something, a meaningful URL/query filename is the fallback, and after the download finishes the file's magic bytes are sniffed (PNG/JPEG/GIF/WebP/AVIF/HEIC, MP4/MOV/WebM/MKV, MP3/WAV/OGG/FLAC, PDF, ZIP and more) to correct a missing, `.bin`, or wrong extension. When no real name exists the file becomes e.g. `muse-image-20261218-074752.png` / `muse-video-…​.mp4`; name collisions never overwrite. Failed downloads no longer leave a partial `.bin` behind, downloads from sign-in popups follow the same policy, and the toast shows the final filename. Executables are deliberately never sniff-renamed to `.exe`.

## v0.1.5

- **Fixed: stored VPN profiles became undecryptable after restart** ("Could not decrypt the stored profile"). The `keyring` crate was built without its platform store features, so it silently used an in-memory mock keychain and the vault key died with the process. Real OS keychain backends are now compiled in (Windows Credential Manager / macOS Keychain / Linux Secret Service) and the stored key is read back to prove it persists. **One-time recovery:** profiles stored by 0.1.4 or earlier are marked **Needs re-import** — click **Re-import .conf** and pick the same file once; after that they survive restarts. Same for a saved manual-proxy password.
- **Fixed: "VPN tunnel dropped" ~1 minute after connecting, on repeat.** A stale ICMP pong from wireproxy's health check was treated as proof of death after ~6 s; providers that drop/rate-limit ICMP killed healthy tunnels. Process exit is now proof, a stale pong is tolerated ~40 s and cross-checked with a TCP exit-IP probe, the ICMP interval is 15 s, exit-IP re-verification tolerates failed probes and confirms direct-IP results twice, and a confirmed drop auto-reconnects up to 3 times with backoff while staying fail-closed.
- **Proton VPN Free verified** against Proton's official support pages (18 Dec 2026): free accounts can download manual WireGuard `.conf` files; free servers in 10 countries (NL, JP, RO, PL, NO, CH, SG, MX, CA, US), 1 device at a time, VPN Accelerator the only Free VPN option. Guide updated; Privacy isolation Auto recognises all ten free countries.
- Route errors show in one place only; toasts no longer block controls under them.

- **New: built-in leak test** (sidebar → App, backup & lock): opens inside
  the account pane through the same route/isolation, showing exit IP +
  approximate location, presented timezone/language, geolocation and
  WebRTC status with a verdict against the selected profile. DNS resolver
  identity is honestly not tested (needs a third-party service).
- **New: update check** against GitHub Releases on startup + manual button;
  polite notice with a link, never auto-downloads, can be turned off.
- **New: encrypted backup export/import** (Argon2id + AES-256-GCM):
  accounts, VPN profiles and settings in one password-protected file.
  Muse sign-in sessions are not included.
- **New: tray icon + global hotkey** (default Ctrl+Alt+V toggles the VPN,
  changeable/off; conflicts are reported), optional close-to-tray
  (default off), route status in the tray tooltip.
- **New: optional app lock** (off by default): password/PIN with Argon2id
  hash, auto-lock after idle, Ctrl+Alt+L / Lock now, escalating delays
  after wrong attempts, account pages hidden and traffic blocked while
  locked. No recovery — forgetting it means resetting app data.
- README reorganised: version history moved to CHANGELOG.md.

## v0.1.4

- **Privacy isolation (new sidebar section).** A Singapore exit IP no longer sits next to an Asia/Jakarta browser timezone: with **Auto** (the default), account pages present the selected VPN profile's timezone and language — detected from the profile name/endpoint, falling back to UTC when unknown. **Custom** lets you pick any listed timezone/language; **System** turns the spoof off. Geolocation is **blocked by default**, can be faked to the VPN city, or set to System. WebRTC is blocked by default. Changing a setting reloads account pages with the new values.
  - Honest limits: this covers the browser-visible signals (Intl/Date timezone, `navigator.language`, geolocation, WebRTC; on Windows the Accept-Language header too, applied at app start). It cannot change the **timezone stored on your Muse account itself** — change that in each account's Muse settings. Hardware/screen fingerprint signals are deliberately not spoofed: inconsistent values are easier to detect than honest ones.
- **Fixed: reload that silently did nothing.** The toolbar reload now falls back through native reload → JS reload → navigate, and shows a "Reloading…" toast. Ctrl+R / F5 and Alt+←/→ now also work while the account page has focus.
- **Fixed: account page could cover the toolbar or clip the composer.** Account-view bounds are now clamped in Rust inside the window and below the toolbar, and re-measured after resize/maximize/DPI changes, so nav buttons always receive clicks and the page bottom is never cut off. A page-zoom control (− / % / + in the toolbar, Ctrl+±/0) helps the Muse composer fit narrow windows, and the sidebar is denser so it fits a 900×600 window.
- **Audit fixes:** importing the same `.conf` twice is now refused with a clear message; oversized/wrong files are rejected up front; switching VPN profile while connected reconnects in the backend (no caller can forget); the exit IP is re-verified every minute while connected (sleep/resume, silent tunnel death → blocked, never leaked); manual proxy hosts are validated; sign-in popups are clamped to the window.

## v0.1.3

- **Fixed (again, properly): the import dialog could still extend below the window on Windows**, with its Cancel / Choose .conf buttons unreachable and the body refusing to scroll — windowed or maximized. The dialog layout no longer relies on CSS viewport units or grid centering: it is height-clamped in JS from the measured window size, centers with `margin: auto` inside a scrollable backdrop, and the shell webview is explicitly refit to the window on every resize/DPI change.
- **The import dialog is compact now**: provider, status, and profile name up front; the step-by-step provider guide is collapsed behind "How to get the .conf" and can no longer push the buttons off-screen.
- **Single instance**: launching Muse Deck again focuses the running app instead of opening a second copy that could overwrite your saved profiles/accounts.
- Saved state is harder to lose: unreadable state files now warn loudly instead of silently resetting, and state writes retry on filesystems that refuse rename-over-existing. Diagnostics (click the version note) now include the shell viewport size.

## v0.1.2

- **Fixed: turning the VPN on could leave the account page stuck on "Preparing your account…" forever** (Windows error `0x8007139F`). Account webviews are no longer recreated when the route changes — account pages now use one fixed local forwarder, and toggling the VPN just flips where that forwarder sends traffic. Pages reload in place; logins survive.
- **Fixed: the import dialog could be cut off** in small windows. Dialogs now cap at the viewport height, scroll their body, and always keep their buttons visible.
- Route errors always come with a working **Try again / Use Direct** exit, and a long "Connecting…" surfaces those actions instead of freezing.
- QUIC/WebRTC UDP is disabled on Windows so account traffic cannot bypass the route.

## v0.1.1

- **Fixed: dialogs could be covered by the account page** (import, add/rename/delete account) and their buttons were unclickable on Windows. Account views now hide while a dialog is open and come back when it closes.
- **Fixed: a disabled dialog button could stay disabled** in the next dialog.
- Import is more forgiving: the file picker opens in front of the app, errors show inside the dialog, and you can **paste the config text** instead if the picker misbehaves. Configs with Windows line endings (CRLF), a BOM, or inline comments now parse.
- Toasts moved over the sidebar so the account page cannot hide them; Escape closes dialogs; click the version note in the sidebar for copyable diagnostics (safe to share, no keys).

## v0.1.0

- First public release: multi-account Muse in one lightweight Rust/Tauri
  window, each account in an isolated browser profile.
- One-click built-in WireGuard VPN (global for the whole app) with
  fail-closed routing: account pages stay blocked until the tunnel is up
  and the public IP is proven changed.
- Manual WireGuard `.conf` import for Windscribe, Surfshark, NordVPN,
  Mullvad, Proton VPN, IVPN, AirVPN, hide.me, IPVanish, PrivadoVPN,
  PureVPN, VPN Unlimited and generic configs; ExpressVPN/PIA honestly
  marked not supported yet (OpenVPN-only).
- Manual SOCKS5/HTTP proxy route, dark/light/auto themes.
