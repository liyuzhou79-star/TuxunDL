<p align="center"><a href="README.md">简体中文</a> | <b>English</b></p>

<p align="center">
  <img src="docs/assets/icon.webp" width="120" alt="TuxunDL icon">
</p>

<h1 align="center">TuxunDL</h1>

<p align="center">
  One repository, four platforms — an open-source proxy client built around deep customization.<br>
  Android, Windows, Linux and Mac, developed and released together on the mihomo core: from theme colors to rule details, everything is yours to tune.
</p>

<p align="center">
  <a href="https://github.com/liyuzhou79-star/TuxunDL/releases/tag/v1.7.43"><img src="https://img.shields.io/badge/Android-1.7.43-3DDC84" alt="Android 1.7.43"></a>
  <a href="https://github.com/liyuzhou79-star/TuxunDL/releases/tag/win-v1.6.23"><img src="https://img.shields.io/badge/Windows-1.6.23-0078D6" alt="Windows 1.6.23"></a>
  <a href="https://github.com/liyuzhou79-star/TuxunDL/releases/tag/linux-v1.1.3"><img src="https://img.shields.io/badge/Linux-1.1.3-FCC624" alt="Linux 1.1.3"></a>
  <a href="https://github.com/liyuzhou79-star/TuxunDL/releases/tag/mac-v1.0.3"><img src="https://img.shields.io/badge/macOS-1.0.3-555555" alt="Mac 1.0.3"></a>
  <a href="https://github.com/liyuzhou79-star/TuxunDL/releases"><img src="https://img.shields.io/github/downloads/liyuzhou79-star/TuxunDL/total" alt="Downloads"></a>
  <a href="https://github.com/liyuzhou79-star/TuxunDL/actions/workflows/build-debug.yaml"><img src="https://img.shields.io/github/actions/workflow/status/liyuzhou79-star/TuxunDL/build-debug.yaml?branch=main&label=build" alt="Build status"></a>
  <img src="https://img.shields.io/badge/Android-5.0%2B-3DDC84" alt="Android 5.0+">
  <img src="https://img.shields.io/badge/Windows-10%2F11-0078D6" alt="Windows 10/11">
  <img src="https://img.shields.io/badge/Linux-64bit-FCC624" alt="Linux 64-bit">
  <img src="https://img.shields.io/badge/macOS-Apple%20Silicon-555555" alt="macOS Apple Silicon">
  <img src="https://img.shields.io/badge/Kotlin-2.1-7F52FF" alt="Kotlin">
  <img src="https://img.shields.io/badge/license-GPL--3.0-blue" alt="GPL-3.0">
  <a href="https://github.com/liyuzhou79-star/TuxunDL/commits/main"><img src="https://img.shields.io/github/last-commit/liyuzhou79-star/TuxunDL" alt="Last commit"></a>
</p>

<p align="center">
  <a href="https://github.com/liyuzhou79-star/TuxunDL/releases/latest"><b>Download the latest version</b></a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#features">Features</a> ·
  <a href="#editions">Editions</a> ·
  <a href="#changelog">Changelog</a> ·
  <a href="CONTRIBUTING.md">Contributing</a>
</p>

---

<p align="center">
  <img src="docs/assets/screenshot-home.png" width="300" alt="TuxunDL home screen">
</p>

## About

TuxunDL is a fully open-source (GPL-3.0) proxy client powered by the [mihomo](https://github.com/MetaCubeX/mihomo) core. Two things set it apart from most tools of its kind:

- **One repository, four platforms**: **Android, Windows, Linux and Mac** are developed side by side in this single repository, and every release ships the installers for all four platforms together — plus an Android TV edition. Switch devices without switching habits; your data and subscriptions travel with you.
- **Customization, all the way down**: theme colors, home layout, card toggles, node favorites and ordering, rule editing, DNS overrides, per-app proxying — if it can be opened up, it is open, so you can shape the client exactly the way you like it.

It is fully featured, too: real-time traffic monitoring with long-term statistics, scheduled on/off and night mode, an app lock with privacy controls, automatic backups, and subscription expiry reminders on every platform. Every installer is built publicly by GitHub Actions and the code is fully open — safe to use, free to modify.

The Android edition is built with Kotlin + Jetpack Compose + Material 3, with a little antenna robot as its mascot. The desktop editions (Windows / Linux / Mac) are written from scratch (code in the `desktop/` directory, fully original), use a window-shaped mascot, and also run on mihomo — the core is bundled in the installer, so it works right after installation.

## Quick start

New here? Three steps and you are connected:

1. Pick your platform's installer in the Download section below, install it, and open the app.
2. Add a subscription: paste your subscription link, scan a QR code, or import from a file.
3. Back on the home screen, pick a node and tap the big button in the middle — you are connected.

Everything else lives in Settings whenever you feel like tinkering: themes, home-screen cards, scheduled and night modes, per-app proxying, and more.

## Download

Go to [Releases](https://github.com/liyuzhou79-star/TuxunDL/releases) and open the latest release page for your platform. **Every release page carries the latest installers for all four platforms — Android, Windows, Linux and Mac** — so even when a release only updates one platform, the current versions of the others are attached on the same page. No need to dig through old pages.

**Latest version of each platform (direct links to the release pages):**

- Android: [1.7.43](https://github.com/liyuzhou79-star/TuxunDL/releases/tag/v1.7.43)
- Windows: [1.6.23](https://github.com/liyuzhou79-star/TuxunDL/releases/tag/win-v1.6.23)
- Linux: [1.1.3](https://github.com/liyuzhou79-star/TuxunDL/releases/tag/linux-v1.1.3)
- Mac: [1.0.3](https://github.com/liyuzhou79-star/TuxunDL/releases/tag/mac-v1.0.3)
- Android TV: [1.0.0](https://github.com/liyuzhou79-star/TuxunDL/releases/tag/tv-v1.0.0) (separate release page, not shared with the phone edition)

### Android

| Edition | File | Package name | For |
| --- | --- | --- | --- |
| Standard | `tuxundl-<version>-arm64-v8a.apk` | `com.tuxundl.android` | 64-bit devices (Android 5.0+); the right pick for almost every phone |
| Legacy | `tuxundl-<version>-armeabi-v7a.apk` | `com.tuxundl.android` | 32-bit older devices |

Both packages are feature-identical with the same package name; they differ only in CPU architecture. Install the one that matches your phone.

> ⚠️ **Upgrading from 1.7.40 or earlier?** Do not jump straight to 1.7.43 — first update to 1.7.41 or 1.7.42 and open the app once (your subscription Age keys and Tor bridges move to the new storage automatically), then update to the latest. Jumping straight from an old version leaves un-migrated Age keys and bridges unreadable. If you have already opened 1.7.41/1.7.42, or this is a fresh install, you are fine.

The app has a built-in update check (manual check in Settings, or a full-screen prompt when a new version is available) and picks the right installer for your edition automatically. All versions are signed with the same fixed signing key, so upgrades install directly over the old version.

Archives of every version are also available from [GitHub Packages](https://github.com/liyuzhou79-star/TuxunDL/pkgs) (GitHub login required to download).

### Windows

| File | For |
| --- | --- |
| `TuxunDL-<version>.msi` | Windows 10 / 11, 64-bit (MSI installer) |
| `TuxunDL-<version>.exe` | Windows 10 / 11, 64-bit (EXE installer) |

Pick either one. The mihomo core is bundled; no separate download is needed. System-proxy mode needs no administrator rights; TUN mode must run as administrator. The Windows edition checks only `win-v` Windows releases for updates.

### Linux

| File | For |
| --- | --- |
| `TuxunDL-<version>.deb` | Debian / Ubuntu family, 64-bit (deb package, installs to `/opt/com.tuxundl.linux`) |
| `TuxunDL-<version>.AppImage` | Most mainstream distributions, 64-bit (no installation; add the executable permission and run) |

Shares the same desktop codebase as the Windows edition (independent version numbers, starting at 1.0.0), with the mihomo core bundled. Automatic system-proxy setup supports the GNOME desktop (on other desktops, set 127.0.0.1:7890 manually); TUN mode uses pkexec to run only the core as root — the app itself stays unprivileged. The Linux edition checks only `linux-v` Linux releases for updates.

### Mac

| File | For |
| --- | --- |
| `TuxunDL-<version>-arm64.dmg` | macOS 11 or later, Apple Silicon (M-series chips), 64-bit (DMG disk image) |

Shares the same desktop codebase as the Windows / Linux editions (independent version numbers, starting at 1.0.0), with the mihomo core bundled. System proxy is configured through `networksetup` (for the active network service, usually Wi-Fi; an administrator account is required); TUN mode is not supported yet. The Mac edition checks only `mac-v` Mac releases for updates. Intel Macs are not supported yet.

**First launch (unsigned and not notarized — one manual approval):** open the DMG and drag `TuxunDL.app` into Applications. Since macOS 15, right-click → Open no longer bypasses Gatekeeper. Instead: double-click the app once and let macOS block it, then open **System Settings → Privacy & Security**, find the blocked-app notice under Security, and click **Open Anyway** (the button stays available for about an hour after the block; if it is gone, double-click the app again). After this one approval, double-clicking works normally. Alternatively, run `xattr -dr com.apple.quarantine /Applications/TuxunDL.app` in Terminal to clear the quarantine flag. On macOS 14 and earlier, the old right-click → Open still works.

## Features

### Android edition

#### Connections & nodes
- Import subscriptions by link / config file, or by scanning a QR code from the photo album
- Node search, favorites pinned on top, latency sorting (untested nodes sink to the bottom)
- Speed tests: every node shows "testing…" during a full test, timeouts are marked in red, and tapping a latency value re-tests that node alone
- Routing modes: Rule / Global / Direct, one tap to switch; Rule mode ships with built-in mainland-China direct-routing data (domain + IP rule sets bundled in the app, no download needed), so domestic apps and sites go direct automatically
- Subscription updates can be fetched through the proxy: while connected they use the current node, while disconnected the app asks first — never silently direct
- Per-app proxy: search + third-party apps filter

#### Traffic statistics
- Live chart on the home screen: smooth curve for the last 2 minutes with peak markers
- Advanced mode (tap the stats card): hourly traffic for the last 24 hours, connection duration, connection quality rating (average latency / jitter / failure rate / stutter count)
- Daily and weekly statistics, and connection bookmarks (save a connection's node, duration, traffic and quality as a record card)
- Subscription traffic and expiry reminders (warning at 80% usage, reminder 3 days before expiry)
- Subscription traffic trend: tap the line-chart icon on a subscription card for its own trend page — upload and download lines over time, drag to pan, pinch to zoom, tap any day for that day's numbers; recording starts from the first version with this feature

#### Personalization
- Robot mascot with tap Easter eggs (total traffic / connection time / days used)
- Four-state animation on the big round start button: breathing when disconnected, spinning handshake while connecting, halo heartbeat when connected, a little shake on error
- App-wide spring animation system, tuned per element; switchable animation styles in Appearance: Spring / Soft / Reduced
- Long-press drag to rearrange the home screen: tiles and cards go where you want them
- Custom theme colors: 16 curated colors + HSL sliders for any color; dark mode; home card toggles

#### Privacy
- A dedicated "More privacy" page, with the everyday items right on the settings screen: hide the app icon (recovery code is yours to set; dial it to get a notification and the icon back), hide from recents, app lock with fingerprint and timeout, screenshot/recording blocking, hidden notification details
- DNS leak protection: queries go over encrypted DNS; subscription updates through the proxy, likewise
- Kill switch: if the core dies unexpectedly, traffic stops instead of leaking; manual disconnect never triggers it; recover or disconnect from the notification or the home banner
- Encrypted backups: export with a password, restore by entering it; old plain backups still import
- Trace clearing: one-tap record clearing by category, automatic log cleanup, clipboard auto-clear after 60 seconds, and a "don't record traffic history" switch
- The IPv6 switch sits right on the settings screen, no submenu digging
- Everything stays on your phone: fully open source, no information collected, and diagnostic or crash records are never uploaded to any server

#### Advanced
- Visual routing-rule editor (no need to edit subscription files)
- Custom DNS overrides (Nameserver / Fallback, fully revertible)
- Home-screen widget: one-tap start/stop, current node and live speed
- Settings backup & restore: profiles, rules, DNS, favorites, appearance and privacy settings, export / restore in one tap with a preview before importing
- Log search and level filtering

### Windows edition

- Big round start button on the home page; once connected it shows the current node and live up/down speeds
- Two connection modes: system proxy / TUN, switchable in Settings; the local mixed port is changeable
- Subscription management: add, update and switch subscriptions; settings are stored locally
- Nodes page: nodes grouped by provider group, tap to switch, per-node latency test
- Rules and Logs pages: see the active rules plus app and core logs
- System tray: closing the window keeps it running; quitting from the tray restores the system proxy automatically
- Update checks only follow Windows releases (`win-v` tags), never mixing with the Android edition

### Linux edition

- The same desktop program as the Windows edition, with the same features: big round start button, subscription management, grouped nodes with latency tests, Rules and Logs pages, first-run guide, changeable data directory
- Automatic system-proxy setup supports the GNOME desktop (via gsettings); on other desktops, follow the manual instructions in Settings
- TUN mode uses pkexec to run only the core as root — the app itself stays unprivileged
- Autostart uses XDG autostart; the default data directory is `~/.local/share/tuxundl`
- Update checks only follow Linux releases (`linux-v` tags)

### Mac edition

- The same desktop program as the Windows edition, with the same features: big round start button, subscription management, grouped nodes with latency tests, Rules and Logs pages, first-run guide, changeable data directory
- System proxy is configured automatically through `networksetup`; autostart uses a LaunchAgent; the default data directory is `~/Library/Application Support/tuxundl`
- Apple Silicon only for now (macOS 11 or later); unsigned and not notarized, so first launch needs one manual approval: on macOS 15+, double-click once to get blocked, then **System Settings → Privacy & Security → Open Anyway** (valid for about an hour), or run `xattr -dr com.apple.quarantine /Applications/TuxunDL.app`; right-click → Open only works on macOS 14 and earlier
- TUN mode is not supported yet — please use system-proxy mode
- Update checks only follow Mac releases (`mac-v` tags)

### Android TV edition

- A TV branch of the same codebase as the phone app, with its own package name `com.tuxundl.android.tv` — it can be installed alongside the phone edition and shows the same TuxunDL name
- Supports both Google TV and domestic Chinese TV systems: no Google services required, remote-control D-pad focus navigation with the confirm key to select, installers for both 32-bit and 64-bit TVs
- The 1.0.0 release downloads from its own release page, [tv-v1.0.0](https://github.com/liyuzhou79-star/TuxunDL/releases/tag/tv-v1.0.0): `tuxundl-tv-1.0.0-arm64.apk` (64-bit) and `tuxundl-tv-1.0.0-armeabi-v7a.apk` (32-bit), sideloaded; the earlier Beta installs over directly. The TV edition does not check for updates yet

## Editions

- **Android standard & legacy editions**: identical features; they differ only in CPU architecture and package name. Every Android version ships both editions — neither is ever skipped.
- **Windows edition**: independent version numbers starting at 1.0.0, release tags use `win-v<version>` (Android uses `v<version>`).
- **Linux edition**: independent version numbers starting at 1.0.0, release tags use `linux-v<version>`.
- **Mac edition**: independent version numbers starting at 1.0.0, release tags use `mac-v<version>`; Apple Silicon only for now.
- **Android TV edition**: separate package name `com.tuxundl.android.tv`, independent version numbers, release tags use `tv-v<version>` (for example `tv-v1.0.0`) on a separate release page that is not shared with the phone edition; installer filenames are `tuxundl-tv-<version>-<abi>.apk`.
- **All platforms on every page**: every GitHub release page attaches the latest installers for all four platforms. If a release only updates the phone app, the current desktop installers are on the same page — and vice versa. The release notes state clearly which platform a release updates.

## Changelog

Full version history is in [CHANGELOG.md](CHANGELOG.md); details for each version are on its [Release page](https://github.com/liyuzhou79-star/TuxunDL/releases).

## Building from source

Android edition:

```bash
git clone https://github.com/liyuzhou79-star/TuxunDL.git
cd TuxunDL
./gradlew --no-daemon app:assembleAlphaRelease   # standard edition
./gradlew --no-daemon app:assembleAlphaRelease -PtuxundlLegacy  # legacy edition
```

Requires JDK 21, Android SDK 35 and Go (for the core build).

Desktop editions (a standalone Gradle build in the `desktop/` directory, independent of the Android build):

```bash
./gradlew -p desktop run            # run
./gradlew -p desktop packageMsi     # build the MSI installer (Windows)
./gradlew -p desktop packageExe     # build the EXE installer (Windows)
```

Requires JDK 17. Packaging automatically downloads the mihomo core and wintun and bundles them into the installer (not committed to the repo). See [desktop/README.md](desktop/README.md) for details.

Every version of this repository is also built automatically by GitHub Actions.

## Contributing

Issues and PRs are welcome — please read [CONTRIBUTING.md](CONTRIBUTING.md) first. For security issues, see [SECURITY.md](SECURITY.md).

## Contributors

- [liyuzhou79-star](https://github.com/liyuzhou79-star)
- museai

## Credits

- [mihomo](https://github.com/MetaCubeX/mihomo) — the proxy core used by all platforms
- [ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) — the base project of the Android edition
- [Wintun](https://www.wintun.net) — the virtual network adapter driver used by TUN mode on Windows (© WireGuard LLC)
- Everyone who tried the app and reported issues

The desktop code is entirely original to this project; the boundary between upstream and original code is documented in detail in [desktop/README.md](desktop/README.md).

## License

GPL-3.0. This project is for learning and personal use only; please comply with the laws and regulations of your location.
