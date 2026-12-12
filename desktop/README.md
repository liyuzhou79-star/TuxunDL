# TuxunDL for Desktop (Windows / Linux / Mac)

The desktop editions of TuxunDL, developed in the open in this same
repository under the same GPLv3 license as the Android edition. All
three editions share this one `desktop/` source tree;
`build.gradle.kts` follows the build machine's OS, so Windows CI
builds the Windows edition, Linux CI the Linux edition and Mac CI
the Mac edition from the same code.

- Package identities: `com.tuxundl.windows`, `com.tuxundl.linux`,
  `com.tuxundl.mac`
- Versioning is independent per edition (and of the Android app):
  each edition's update checker only follows its own release tags —
  `win-v<version>`, `linux-v<version>`, `mac-v<version>` (Android
  uses plain `v<version>`)
- The user interface is currently in Simplified Chinese only
  (Chinese-only UI for now); there is no language switch yet

## Stack

- Kotlin + Compose Multiplatform Desktop, the same language and UI
  toolkit family as the Android app, so design, mascot and interaction
  patterns carry over instead of being re-invented in another stack.
- The proxy core is mihomo, the same core the Android edition is built
  on. It ships as a bundled sidecar binary that the app drives over
  the core's loopback REST API.
- Both a system-proxy mode (no elevation) and a TUN mode (elevated
  core) are in scope on every edition. On Windows the elevation is a
  UAC restart with `wintun.dll` bundled; on Linux only the core is
  started as root through `pkexec` and the kernel provides
  `/dev/net/tun` natively.

## Layout

- `settings.gradle.kts` / `build.gradle.kts` — a standalone Gradle
  build. It is intentionally not a subproject of the Android root build,
  whose `subprojects` block applies an Android plugin to every module.
  Neither build can break the other.
- `src/main/kotlin/com/tuxundl/windows/Main.kt` — the window, sidebar,
  home page with the power button and the window-pane mascot. (The
  package name is historical; all three editions live in it.)
- `src/main/kotlin/com/tuxundl/windows/CoreBridge.kt` — the seam
  between the UI and the mihomo sidecar process.
- `src/main/kotlin/com/tuxundl/windows/Platform.kt` — the per-OS
  branches (system proxy, autostart, opening links and folders).

## Build

From the repository root, on the OS of the edition you want:

```text
gradlew -p desktop run          # dev run, any desktop OS
gradlew -p desktop packageMsi   # Windows installer
gradlew -p desktop packageExe   # Windows installer
gradlew -p desktop packageDeb   # Linux .deb (the AppImage is packed
                                # from createDistributable output by
                                # the Build Linux workflow)
gradlew -p desktop packageDmg   # Mac disk image
```

Packaging runs on per-OS runners in GitHub Actions, like every other
build in this project. Installers are published on the matching
`win-v*` / `linux-v*` / `mac-v*` GitHub release with full release
notes, next to the Android releases.

## Linux: installing and removing

The Linux edition is **x86_64 only** (the bundled mihomo core is an
amd64 build) and is built on Ubuntu 22.04, so it needs a system at
least that new — glibc 2.35 or later (Ubuntu 22.04+, Debian 12+ and
equivalents).

Two packages are published:

- **`.deb`** — for Debian/Ubuntu and derivatives:
  `sudo apt install ./com.tuxundl.linux_*.deb`. Remove it with
  `sudo apt remove com.tuxundl.linux`.
- **`.AppImage`** — a single file that runs without installing:
  `chmod +x TuxunDL-*.AppImage && ./TuxunDL-*.AppImage`. It needs
  FUSE 2 to mount itself (`libfuse2` on Ubuntu 22.04 / Debian 12,
  `libfuse2t64` on Ubuntu 24.04); without FUSE it can still run with
  `./TuxunDL-*.AppImage --appimage-extract-and-run`. Removing it is
  deleting the file.

Runtime helpers the app shells out to, all present on a stock
GNOME/KDE desktop but worth knowing on minimal installs: `pkexec`
(policykit) for TUN mode, `gsettings` (GLib) for the GNOME system
proxy, `xdg-open` (xdg-utils) for links and folders, and optionally
`notify-send` (libnotify) for desktop notifications.

Uninstalling either package leaves your data behind on purpose —
subscriptions, settings and logs live in
`~/.local/share/tuxundl` (or `$XDG_DATA_HOME/tuxundl` when that is
set), and an enabled autostart entry lives at
`~/.config/autostart/tuxundl.desktop`. Delete those two to remove
every trace; if a system proxy was left pointing at the app, clear
it in your desktop's network settings.

## What is ours, and what is upstream

Everything in this `desktop/` folder — the interface, the core bridge,
subscriptions, system proxy handling, the tray — is original code
written for TuxunDL in this repository. The desktop editions do not
copy or port any other desktop client.

The traffic engine is not ours: the app drives the open-source
[mihomo](https://github.com/MetaCubeX/mihomo) core (GPLv3), the same
core the Android edition builds on, bundled at build time by the
`fetchCore` task in `build.gradle.kts` and never committed to this
repository. Windows TUN mode uses `wintun.dll`, © WireGuard LLC,
distributed under the Wintun prebuilt binaries license (see
wintun.net). Because the core is GPLv3, this project stays GPLv3 and
fully open source.
