package com.tuxundl.windows

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * User settings for the Windows edition, stored as plain JSON in the
 * app data folder. Deliberately tiny: connection mode and ports. The
 * home page reads these when connecting.
 */
object SettingsStore {

    private val file: File
        get() = File(CoreBridge.workDir, "settings.json")

    private val json = Json { ignoreUnknownKeys = true }

    private fun read(): Map<String, kotlinx.serialization.json.JsonElement> {
        if (!file.exists()) return emptyMap()
        return runCatching {
            json.parseToJsonElement(file.readText()).jsonObject
        }.getOrElse {
            // #15: a corrupt settings.json used to fail silently and
            // be overwritten with defaults on the next write. Keep
            // the damaged file as one copy and log it instead.
            runCatching {
                file.copyTo(
                    File(CoreBridge.workDir, "settings.json.corrupt"),
                    overwrite = true,
                )
                log("settings.json 解析失败，已保留损坏副本 settings.json.corrupt：${it.message}")
            }
            emptyMap()
        }
    }

    /**
     * #15: write settings.json atomically — write a temp file in the
     * same directory, then move it over the real file, so a crash
     * mid-write never leaves a half-written settings.json behind.
     * Falls back to a plain (non-atomic) move when the filesystem
     * does not support ATOMIC_MOVE.
     */
    private fun writeTextAtomic(text: String) {
        CoreBridge.workDir.mkdirs()
        val tmp = File(CoreBridge.workDir, "settings.json.tmp")
        tmp.writeText(text)
        val moved = runCatching {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }.recoverCatching {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        if (moved.isFailure) {
            log("settings.json 原子写入失败：${moved.exceptionOrNull()?.message}")
        }
    }

    /** Same app.log line format as CoreBridge.log (private there). */
    private fun log(message: String) {
        runCatching {
            CoreBridge.workDir.mkdirs()
            File(CoreBridge.workDir, "app.log").appendText("$message\n")
        }
    }

    private fun write(values: Map<String, kotlinx.serialization.json.JsonElement>) {
        val merged = read() + values
        writeTextAtomic(buildJsonObject {
            merged.forEach { (key, value) -> put(key, value) }
        }.toString())
    }

    /** TUN mode on/off; system proxy is the default mode. */
    fun tunMode(): Boolean =
        read()["tunMode"]?.jsonPrimitive?.booleanOrNull ?: false

    fun setTunMode(value: Boolean) {
        write(mapOf("tunMode" to kotlinx.serialization.json.JsonPrimitive(value)))
    }

    /** Local mixed port the core listens on. */
    fun mixedPort(): Int =
        read()["mixedPort"]?.jsonPrimitive?.intOrNull ?: 7890

    fun setMixedPort(value: Int) {
        write(mapOf("mixedPort" to kotlinx.serialization.json.JsonPrimitive(value)))
    }

    /**
     * Launch at sign-in, per-user, no admin: the HKCU Run key on
     * Windows, an XDG autostart entry on Linux, a LaunchAgent plist
     * in ~/Library/LaunchAgents on macOS.
     */
    fun autoStart(): Boolean =
        read()["autoStart"]?.jsonPrimitive?.booleanOrNull ?: false

    fun setAutoStart(value: Boolean) {
        write(mapOf("autoStart" to kotlinx.serialization.json.JsonPrimitive(value)))
        applyAutoStart(value)
    }

    /**
     * #24: rewrite the system autostart entry when it is on, so
     * entries written by older versions (bare exe path, no
     * --minimized) pick up the current command at next launch
     * instead of waiting for the user to toggle the switch.
     */
    fun refreshAutoStartEntry() {
        if (autoStart()) applyAutoStart(true)
    }

    /** Connect on launch when a subscription profile is ready. */
    fun autoConnect(): Boolean =
        read()["autoConnect"]?.jsonPrimitive?.booleanOrNull ?: false

    fun setAutoConnect(value: Boolean) {
        write(mapOf("autoConnect" to kotlinx.serialization.json.JsonPrimitive(value)))
    }

    /**
     * Closing the window hides it to the tray instead of quitting;
     * on by default. Read fresh at close time so toggling the setting
     * takes effect without a restart.
     */
    fun closeToTray(): Boolean =
        read()["closeToTray"]?.jsonPrimitive?.booleanOrNull ?: true

    fun setCloseToTray(value: Boolean) {
        write(mapOf("closeToTray" to kotlinx.serialization.json.JsonPrimitive(value)))
    }

    /**
     * Sort the nodes page by delay automatically whenever a speed
     * test finishes. Off by default; the manual "按延迟排序" chip
     * on the nodes page works either way.
     */
    fun autoSortAfterTest(): Boolean =
        read()["autoSortAfterTest"]?.jsonPrimitive?.booleanOrNull ?: false

    fun setAutoSortAfterTest(value: Boolean) {
        write(
            mapOf(
                "autoSortAfterTest" to
                    kotlinx.serialization.json.JsonPrimitive(value),
            ),
        )
    }

    /** Hours between automatic subscription refreshes (default 24). */
    fun autoUpdateIntervalHours(): Int =
        read()["autoUpdateIntervalHours"]?.jsonPrimitive?.intOrNull ?: 24

    fun setAutoUpdateIntervalHours(value: Int) {
        write(
            mapOf(
                "autoUpdateIntervalHours" to
                    kotlinx.serialization.json.JsonPrimitive(value),
            ),
        )
    }

    /** Core log verbosity, written into the generated config. */
    fun logLevel(): String =
        read()["logLevel"]?.jsonPrimitive?.contentOrNull ?: "info"

    fun setLogLevel(value: String) {
        write(mapOf("logLevel" to kotlinx.serialization.json.JsonPrimitive(value)))
    }

    /**
     * Core routing mode: "rule" (profile rules decide), "global"
     * (everything via the selected node) or "direct" (nothing via a
     * node). Written into the generated config like the log level,
     * so a change takes effect on the next connect.
     */
    fun coreMode(): String =
        read()["coreMode"]?.jsonPrimitive?.contentOrNull ?: "rule"

    fun setCoreMode(value: String) {
        write(mapOf("coreMode" to kotlinx.serialization.json.JsonPrimitive(value)))
    }

    /** Theme accent color as an ARGB hex string (see ThemeState). */
    fun themeColorHex(): String? =
        read()["themeColor"]?.jsonPrimitive?.contentOrNull

    fun setThemeColorHex(value: String) {
        write(mapOf("themeColor" to kotlinx.serialization.json.JsonPrimitive(value)))
    }

    /**
     * Weekly automatic backup: when on, startup exports a fresh
     * backup into the data dir's backups/ folder whenever the last
     * automatic one is over a week old. Off by default.
     */
    fun autoBackupWeekly(): Boolean =
        read()["autoBackupWeekly"]?.jsonPrimitive?.booleanOrNull ?: false

    fun setAutoBackupWeekly(value: Boolean) {
        write(
            mapOf(
                "autoBackupWeekly" to
                    kotlinx.serialization.json.JsonPrimitive(value),
            ),
        )
    }

    /** When the last automatic backup was written (epoch millis, 0 = never). */
    fun lastAutoBackupAt(): Long =
        read()["lastAutoBackupAt"]?.jsonPrimitive?.longOrNull ?: 0L

    fun setLastAutoBackupAt(value: Long) {
        write(
            mapOf(
                "lastAutoBackupAt" to
                    kotlinx.serialization.json.JsonPrimitive(value),
            ),
        )
    }

    /** Favorite node names, starred on the nodes page. Stored by name. */
    fun favoriteNodes(): Set<String> =
        read()["favoriteNodes"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.toSet() ?: emptySet()

    fun setFavoriteNodes(value: Set<String>) {
        write(
            mapOf(
                "favoriteNodes" to kotlinx.serialization.json.JsonArray(
                    value.map { kotlinx.serialization.json.JsonPrimitive(it) },
                ),
            ),
        )
    }

    /**
     * Pinned subscription ids, pinned on the subscriptions page.
     * Pinned subscriptions sort to the front of the list and stay
     * there across restarts. Stored by id, like favorite nodes are
     * stored by name.
     */
    fun pinnedSubscriptions(): Set<String> =
        read()["pinnedSubscriptions"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.toSet() ?: emptySet()

    fun setPinnedSubscriptions(value: Set<String>) {
        write(
            mapOf(
                "pinnedSubscriptions" to kotlinx.serialization.json.JsonArray(
                    value.map { kotlinx.serialization.json.JsonPrimitive(it) },
                ),
            ),
        )
    }

    /**
     * First-run onboarding completed. Deliberately not one of the
     * [preferenceKeys]: resetting preferences to defaults must not
     * bring the onboarding back.
     */
    fun onboardingDone(): Boolean =
        read()["onboardingDone"]?.jsonPrimitive?.booleanOrNull ?: false

    fun setOnboardingDone(value: Boolean) {
        write(
            mapOf(
                "onboardingDone" to
                    kotlinx.serialization.json.JsonPrimitive(value),
            ),
        )
    }

    /**
     * #25: saved main-window geometry (dp). [x]/[y] are null when
     * no position was ever saved — the window then opens at the
     * platform default spot. [maximized] is kept apart from the
     * floating size/position so un-maximizing returns to the
     * floating geometry instead of the full-screen bounds.
     */
    data class WindowGeometry(
        val width: Int,
        val height: Int,
        val x: Int?,
        val y: Int?,
        val maximized: Boolean,
    )

    fun windowGeometry(): WindowGeometry? {
        val values = read()
        val width = values["windowWidth"]?.jsonPrimitive?.intOrNull
            ?: return null
        val height = values["windowHeight"]?.jsonPrimitive?.intOrNull
            ?: return null
        return WindowGeometry(
            width = width,
            height = height,
            x = values["windowX"]?.jsonPrimitive?.intOrNull,
            y = values["windowY"]?.jsonPrimitive?.intOrNull,
            maximized = values["windowMaximized"]
                ?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    fun setWindowGeometry(geometry: WindowGeometry) {
        val values = mutableMapOf<String, kotlinx.serialization.json.JsonElement>(
            "windowWidth" to
                kotlinx.serialization.json.JsonPrimitive(geometry.width),
            "windowHeight" to
                kotlinx.serialization.json.JsonPrimitive(geometry.height),
            "windowMaximized" to
                kotlinx.serialization.json.JsonPrimitive(geometry.maximized),
        )
        // A null position keeps whatever was saved before instead
        // of erasing it (the merge in write() only adds keys).
        geometry.x?.let {
            values["windowX"] = kotlinx.serialization.json.JsonPrimitive(it)
        }
        geometry.y?.let {
            values["windowY"] = kotlinx.serialization.json.JsonPrimitive(it)
        }
        write(values)
    }

    /** All settings as one JSON object, for backup export. */
    fun snapshot(): kotlinx.serialization.json.JsonObject =
        kotlinx.serialization.json.JsonObject(read())

    /** Replace all settings at once, for backup restore. */
    fun restore(snapshot: kotlinx.serialization.json.JsonObject) {
        writeTextAtomic(snapshot.toString())
        // The system autostart entry is a side effect of its
        // setting; re-apply it so a restored value actually takes hold.
        applyAutoStart(autoStart())
    }

    /**
     * Keys that hold preferences, as opposed to user data. Removing
     * them is a reset to defaults: every getter falls back to its
     * built-in default when its key is absent.
     */
    private val preferenceKeys = setOf(
        "tunMode",
        "mixedPort",
        "autoStart",
        "autoConnect",
        "closeToTray",
        "autoSortAfterTest",
        "autoUpdateIntervalHours",
        "logLevel",
        "coreMode",
        "themeColorHex",
        "autoBackupWeekly",
    )

    /**
     * Reset every preference to its default. User data kept in the
     * same file — favorite nodes, pinned subscriptions and the
     * auto-backup timestamp — is left untouched, and subscriptions
     * themselves live in a different store entirely.
     */
    fun resetToDefaults() {
        val kept = read().filterKeys { it !in preferenceKeys }
        writeTextAtomic(buildJsonObject {
            kept.forEach { (key, value) -> put(key, value) }
        }.toString())
        // Autostart has a system side effect; re-apply it so the
        // default (off) removes any entry a previous value created.
        applyAutoStart(autoStart())
    }

    private fun applyAutoStart(value: Boolean) {
        if (Platform.isLinux) {
            applyAutoStartLinux(value)
            return
        }
        if (Platform.isMac) {
            applyAutoStartMac(value)
            return
        }
        if (!Elevation.isWindows()) return
        val key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
        runCatching {
            if (value) {
                val exe = ProcessHandle.current().info().command().orElse("")
                if (exe.isNotBlank()) {
                    // #24: autostart goes straight to the tray —
                    // --minimized keeps the main window hidden at
                    // sign-in; a manual launch still shows it.
                    ProcessBuilder(
                        "reg", "add", key, "/v", "TuxunDL", "/t", "REG_SZ",
                        "/d", "\"$exe\" --minimized", "/f",
                    ).start().waitFor()
                }
            } else {
                ProcessBuilder("reg", "delete", key, "/v", "TuxunDL", "/f")
                    .start().waitFor()
            }
        }
    }

    /**
     * Linux autostart is an XDG desktop entry in ~/.config/autostart,
     * honoured by GNOME, KDE and the other major desktops. For the
     * AppImage build the entry must point at the AppImage file
     * itself — the launcher path inside a mounted AppImage is
     * temporary — which the AppImage runtime exposes as $APPIMAGE.
     */
    private fun applyAutoStartLinux(value: Boolean) {
        val dir = File(System.getProperty("user.home"), ".config/autostart")
        val entry = File(dir, "tuxundl.desktop")
        runCatching {
            if (value) {
                val exe = System.getenv("APPIMAGE")?.takeIf { it.isNotBlank() }
                    ?: ProcessHandle.current().info().command().orElse("")
                if (exe.isBlank()) return
                dir.mkdirs()
                // #24: --minimized = start in the tray only.
                entry.writeText(
                    "[Desktop Entry]\n" +
                        "Type=Application\n" +
                        "Name=TuxunDL\n" +
                        "Exec=\"$exe\" --minimized\n" +
                        "X-GNOME-Autostart-enabled=true\n",
                )
            } else {
                entry.delete()
            }
        }
    }

    /**
     * macOS autostart is a LaunchAgent plist in
     * ~/Library/LaunchAgents, loaded automatically at the next
     * login. The entry points at the running executable itself, so
     * a packaged install (…/TuxunDL.app/Contents/MacOS/TuxunDL)
     * and a development run both relaunch the same binary. The
     * label doubles as the file name; deleting the file turns it
     * off. No launchctl call is needed — the folder is scanned at
     * login, and the app is already running when the user flips
     * the switch.
     */
    private fun applyAutoStartMac(value: Boolean) {
        val dir = File(System.getProperty("user.home"), "Library/LaunchAgents")
        val entry = File(dir, "com.tuxundl.mac.plist")
        runCatching {
            if (value) {
                val exe = ProcessHandle.current().info().command().orElse("")
                if (exe.isBlank()) return
                dir.mkdirs()
                entry.writeText(
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                        "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" " +
                        "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n" +
                        "<plist version=\"1.0\">\n" +
                        "<dict>\n" +
                        "\t<key>Label</key>\n" +
                        "\t<string>com.tuxundl.mac</string>\n" +
                        "\t<key>ProgramArguments</key>\n" +
                        "\t<array>\n" +
                        "\t\t<string>$exe</string>\n" +
                        // #24: --minimized = start in the tray only.
                        "\t\t<string>--minimized</string>\n" +
                        "\t</array>\n" +
                        "\t<key>RunAtLoad</key>\n" +
                        "\t<true/>\n" +
                        "</dict>\n" +
                        "</plist>\n",
                )
            } else {
                entry.delete()
            }
        }
    }
}
