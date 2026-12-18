# Muse Deck iOS — sideload prototype research (2026-12-18)

Branch `ios-prototype`, based on v0.1.7 (`36a429a`). Research +
unsigned-IPA prototype only; nothing here ships to users yet.

## Hard limits (proven from Apple/Tauri docs + field reports)

- **Embedded WireGuard VPN is impossible with a free Apple ID.**
  A packet tunnel needs the NetworkExtension entitlement
  (`com.apple.developer.networking.networkextension` =
  `packet-tunnel-provider`, plus Personal VPN
  `com.apple.developer.networking.vpn.api`). Free Personal Teams
  are refused the Network Extensions capability; AltStore/SideStore
  re-signing with the user's free Apple ID strips/refuses it.
  Embedded VPN therefore requires a **paid Apple Developer
  Program membership ($99/year)** — and even then the tunnel must
  be a native Swift `NEPacketTunnelProvider` app extension
  (WireGuardKit), not the desktop wireproxy sidecar: iOS forbids
  spawning sidecar processes.
- **App Store VPN = organization account.** App Review Guideline
  5.4: VPN apps may only be offered by developers enrolled as an
  organization (legal entity + D-U-N-S), not individuals.
  TestFlight also needs the paid program. Sideloading is the only
  individual route, and it cannot carry the VPN entitlement.
- **Sideload reality (free Apple ID):** provisioning profile
  expires after **7 days** (app stops opening until refreshed),
  max **3 sideloaded apps** per device, 10 App IDs/week.
  AltStore auto-refreshes via AltServer on the same Wi-Fi;
  SideStore refreshes on-device after one-time setup.
- **Build requirements:** macOS + Xcode + CocoaPods, Rust targets
  `aarch64-apple-ios` (device) / `aarch64-apple-ios-sim`
  (simulator), `tauri ios init --ci` generates
  `src-tauri/gen/apple`. GitHub `macos-latest` runners can build
  an **unsigned IPA**; AltStore/SideStore sign it at install.
- **Multi-account isolation is feasible:** iOS 17+
  `WKWebsiteDataStore(forIdentifier:)` gives persistent per-profile
  data stores (cookies/cache), and
  `WKWebsiteDataStore.proxyConfigurations` (iOS 17+) allows a
  per-data-store proxy — the iOS equivalent of the desktop
  forwarder routing, without recreating webviews. Tauri/wry does
  not expose data-store identifiers on iOS today, so this needs a
  small Swift plugin or wry patch — the main engineering cost.
- **Mic/camera:** standard `NSMicrophoneUsageDescription` /
  `NSCameraUsageDescription` + WKWebView media capture delegate;
  feasible, per-account decisions stay in our store.
- **Downloads:** WKWebView `WKDownload` delegate (iOS 14.5+);
  feasible with the same naming/sniffing logic.
- **Desktop-only features that do not port:** tray, global
  hotkeys, single-instance plugin, wireproxy/xray sidecars,
  close-to-tray.

## Fallback if we ship sideload-only

No embedded VPN. Honest modes: (1) rely on the system VPN the
user already runs (Windscribe/Proton/WireGuard app) — Muse Deck
accounts share that IP, isolation spoof still applies;
(2) per-data-store proxy to a user-supplied SOCKS5/HTTP proxy
(iOS 17+ `proxyConfigurations`) — closest to today's manual
proxy route, no entitlement needed. Fail-closed semantics must
be re-proven for the proxy path before claiming them.

## Distribution options

| Route | Cost | VPN embedded | Expiry | Audience |
|---|---|---|---|---|
| AltStore/SideStore sideload | free | no | 7-day refresh, 3-app cap | hobbyists |
| Paid individual + TestFlight | $99/yr | yes (entitlement) | 90-day builds | up to 10k testers |
| App Store (organization) | $99/yr + legal entity | yes | none | public, review risk 5.4 |

## Prototype in this branch

- `src-tauri/tauri.ios.conf.json`: identifier `app.musedeck.ios`,
  iOS 17 minimum, no external sidecar binaries.
- Desktop-only plugins (single-instance, global-shortcut) and the
  tray block are cfg-gated off mobile; hotkey registration is a
  mobile no-op.
- `.github/workflows/ios-prototype.yml`: macOS CI builds an
  unsigned device IPA and a simulator build + screenshot.
  Results are recorded in the branch PR/report, not assumed.

## Prototype result (2026-12-18)

CI run 50226720648 on branch `ios-prototype`: **success** both jobs.
Unsigned device IPA artifact `Muse Deck.ipa` (2.6 MB) and a simulator
screenshot prove the shell builds, installs, and renders on iPhone.
The desktop multi-webview architecture does not exist on iOS in
Tauri (23 compile errors on first attempt: `add_child`, webview
hide/show/position, tray, dialog parent) — this prototype is
shell-only on mobile with honest stubs; account pages still need
the WKWebsiteDataStore plugin described above. The desktop
two-pane layout is squeezed on a phone screen and needs a mobile
layout pass. README labels iOS **(experimental)** with the
sideload limits wherever platforms/downloads are listed.
