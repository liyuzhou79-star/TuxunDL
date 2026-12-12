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

    /**
     * #63: guards every read-merge-write cycle. write() reads the
     * whole file, merges and writes it back, so two writers racing
     * (a settings toggle vs. the startup auto-backup timestamp)
     * could lose each other's update. Single getters stay lock-free:
     * the atomic move in [writeTextAtomic] means a reader always
     * sees one complete file or the other.
     */
    private val lock = Any()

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

    /** #61: go through CoreBridge.log so the line carries a timestamp. */
    private fun log(message: String) {
        CoreBridge.log(message)
    }

    private fun write(values: Map<String, kotlinx.serialization.json.JsonElement>) {
        synchronized(lock) {
            val merged = read() + values
            writeTextAtomic(buildJsonObject {
                merged.forEach { (key, value) -> put(key, value) }
            }.toString())
        }
    }

    /** TUN mode on/off; system proxy is the default mode. */
    fun tunMode(): Boolean =
        read()["tunMode"]?.jsonPrimitive?.booleanOrNull ?: false

    fun setTunMode(value: Boolean) {
        write(mapOf("tunMode" to kotlinx.serialization.json.JsonPrimitive(value)))
    }

    /**
     * Local mixed port the core listens on. #67: clamped on read —
     * a hand-edited or damaged value outside 1024..65535 falls back
     * to the default instead of reaching the core config.
     */
    fun mixedPort(): Int {
        val port = read()["mixedPort"]?.jsonPrimitive?.intOrNull ?: 7890
        return if (port in 1024..65535) port else 7890
    }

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

    /**
     * #66: apply to the system first and only persist on verified
     * success, so the stored value never claims autostart is on
     * when the system entry was not actually written (or off when
     * it could not be removed). Returns whether it took effect;
     * the settings page flips its switch back on false.
     */
    fun setAutoStart(value: Boolean): Boolean {
        if (!applyAutoStart(value)) return false
        write(mapOf("autoStart" to kotlinx.serialization.json.JsonPrimitive(value)))
        return true
    }

    /**
     * #24: rewrite the system autostart entry when it is on, so
     * entries written by older versions (bare exe path, no
     * --minimized) pick up the current command at next launch
     * instead of waiting for the user to toggle the switch.
     */
    fun refreshAutoStartEntry() {
        if (autoStart() && !applyAutoStart(true)) {
            log("开机自启条目刷新失败：系统条目没写成或回读校验没过")
        }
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

    /**
     * Hours between automatic subscription refreshes (default 24).
     * #67: clamped on read — non-positive falls back to 24 (a
     * negative interval would make every subscription permanently
     * overdue), anything over 720 (30 days) is capped at 720.
     */
    fun autoUpdateIntervalHours(): Int {
        val hours = read()["autoUpdateIntervalHours"]
            ?.jsonPrimitive?.intOrNull ?: 24
        return when {
            hours <= 0 -> 24
            hours > 720 -> 720
            else -> hours
        }
    }

    fun setAutoUpdateIntervalHours(value: Int) {
        write(
            mapOf(
                "autoUpdateIntervalHours" to
                    kotlinx.serialization.json.JsonPrimitive(value),
            ),
        )
    }

    /**
     * Core log verbosity, written into the generated config.
     * #67: whitelisted on read; anything else falls back to "info".
     */
    fun logLevel(): String {
        val level = read()["logLevel"]?.jsonPrimitive?.contentOrNull
        return if (level in setOf("info", "warning", "error", "silent")) {
            level!!
        } else {
            "info"
        }
    }

    fun setLogLevel(value: String) {
        write(mapOf("logLevel" to kotlinx.serialization.json.JsonPrimitive(value)))
    }

    /**
     * Core routing mode: "rule" (profile rules decide), "global"
     * (everything via the selected node) or "direct" (nothing via a
     * node). Written into the generated config like the log level,
     * so a change takes effect on the next connect.
     */
    fun coreMode(): String {
        // #67: whitelisted on read; anything else falls back to "rule".
        val mode = read()["coreMode"]?.jsonPrimitive?.contentOrNull
        return if (mode in setOf("rule", "global", "direct")) mode!! else "rule"
    }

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

    /**
     * #101: hard cap on stored favorite node names. Favorites are
     * stored by name only, with no subscription identity, so a name
     * missing from the current node list is ambiguous: the node may
     * be gone for good, or it may belong to another subscription the
     * user will switch back to. Pruning every absent name would
     * therefore wipe other subscriptions' favorites on a switch.
     * Instead the list is only bounded: at or under the cap nothing
     * is ever removed automatically; over the cap, absent names go
     * first (see [pruneFavoriteNodes]). The stored format is
     * unchanged (a JSON array of names, oldest first), so data
     * written by older versions reads back as-is.
     */
    const val MAX_FAVORITE_NODES = 500

    /** Favorite node names, starred on the nodes page. Stored by name. */
    fun favoriteNodes(): Set<String> =
        read()["favoriteNodes"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.filter { it.isNotBlank() }
            ?.distinct()
            ?.toSet() ?: emptySet()

    fun setFavoriteNodes(value: Set<String>) {
        // #101 backstop: whatever the caller hands in, storage stays
        // bounded. The newest names (end of the set) are kept.
        val bounded = value
            .filter { it.isNotBlank() }
            .distinct()
            .takeLast(MAX_FAVORITE_NODES)
        write(
            mapOf(
                "favoriteNodes" to kotlinx.serialization.json.JsonArray(
                    bounded.map { kotlinx.serialization.json.JsonPrimitive(it) },
                ),
            ),
        )
    }

    /**
     * #101: bound [value] to [MAX_FAVORITE_NODES], persist the
     * result and return it. Under the cap this is a no-op (no write,
     * nothing removed — in particular names absent from
     * [currentNodeNames] survive, because they may be another
     * subscription's favorites). Over the cap, names absent from
     * the current node list are dropped first, oldest first: those
     * are the likeliest stale entries (renamed / removed nodes),
     * while favorites visible right now are kept. Only if every
     * favorite is in the current list and it still exceeds the cap
     * are the oldest current names dropped. Callers must pass a
     * genuinely loaded node list — an empty list from a dead core
     * would make every name look absent.
     */
    fun pruneFavoriteNodes(
        value: Set<String>,
        currentNodeNames: Set<String>,
    ): Set<String> {
        val cleaned = value.filter { it.isNotBlank() }.distinct()
        if (cleaned.size <= MAX_FAVORITE_NODES) return cleaned.toSet()
        var excess = cleaned.size - MAX_FAVORITE_NODES
        val keptAbsentFirst = cleaned.filter { name ->
            if (excess > 0 && name !in currentNodeNames) {
                excess--
                false
            } else {
                true
            }
        }
        val bounded = keptAbsentFirst.takeLast(MAX_FAVORITE_NODES)
        log(
            "收藏节点超过上限 $MAX_FAVORITE_NODES 个，" +
                "已清理 ${cleaned.size - bounded.size} 条最早／失效的收藏",
        )
        val result = bounded.toSet()
        setFavoriteNodes(result)
        return result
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
        synchronized(lock) {
            writeTextAtomic(snapshot.toString())
            // The system autostart entry is a side effect of its
            // setting; re-apply it so a restored value actually
            // takes hold. #66: a failure is logged, not fatal —
            // the restore itself still counts as done.
            if (!applyAutoStart(autoStart())) {
                log("恢复备份后开机自启条目应用失败：系统条目与恢复的设置可能不一致")
            }
        }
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
        "themeColor",
        "autoBackupWeekly",
    )

    /**
     * Reset every preference to its default. User data kept in the
     * same file — favorite nodes, pinned subscriptions and the
     * auto-backup timestamp — is left untouched, and subscriptions
     * themselves live in a different store entirely.
     */
    fun resetToDefaults() {
        synchronized(lock) {
            val kept = read().filterKeys { it !in preferenceKeys }
            writeTextAtomic(buildJsonObject {
                kept.forEach { (key, value) -> put(key, value) }
            }.toString())
            // Autostart has a system side effect; re-apply it so
            // the default (off) removes any entry a previous value
            // created. #66: a failure is logged, not fatal.
            if (!applyAutoStart(autoStart())) {
                log("恢复默认设置后开机自启条目移除失败：系统条目可能还在")
            }
        }
    }

    /**
     * #66: write (or remove) the system autostart entry and verify
     * by reading it back. Returns true only when the system state
     * provably matches [value] — the old fire-and-forget version
     * swallowed every failure, so the UI showed "on" while nothing
     * was registered.
     */
    private fun applyAutoStart(value: Boolean): Boolean {
        if (Platform.isLinux) return applyAutoStartLinux(value)
        if (Platform.isMac) return applyAutoStartMac(value)
        if (!Elevation.isWindows()) return false
        val key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
        return runCatching {
            if (value) {
                val exe = ProcessHandle.current().info().command().orElse("")
                if (exe.isBlank()) return@runCatching false
                // #24: autostart goes straight to the tray —
                // --minimized keeps the main window hidden at
                // sign-in; a manual launch still shows it.
                ProcessBuilder(
                    "reg", "add", key, "/v", "TuxunDL", "/t", "REG_SZ",
                    "/d", "\"$exe\" --minimized", "/f",
                ).start().waitFor()
                val (code, out) = queryAutoStartValue(key)
                // reg.exe prints in the console code page, so a
                // non-ASCII exe path can come back garbled; only
                // demand the literal path when it is plain ASCII,
                // and lean on the flag + exit code otherwise.
                val exeOk = exe.any { it.code >= 128 } ||
                    out.contains(exe, ignoreCase = true)
                code == 0 && exeOk && out.contains("--minimized")
            } else {
                // Deleting a value that never existed exits
                // non-zero; that is still success. The read-back
                // decides: the value must be gone.
                ProcessBuilder("reg", "delete", key, "/v", "TuxunDL", "/f")
                    .start().waitFor()
                val (code, _) = queryAutoStartValue(key)
                code != 0 && code != -1
            }
        }.getOrElse { false }
    }

    /**
     * Read the TuxunDL value under the Run [key] back with
     * `reg query`. Returns the exit code to the captured output;
     * exit code -1 means reg.exe could not even be launched, which
     * must not be mistaken for "value absent".
     */
    private fun queryAutoStartValue(key: String): Pair<Int, String> =
        runCatching {
            val process = ProcessBuilder("reg", "query", key, "/v", "TuxunDL")
                .redirectErrorStream(true)
                .start()
            val out = process.inputStream.readBytes()
                .toString(Charsets.UTF_8)
            process.waitFor() to out
        }.getOrElse { -1 to "" }

    /**
     * Linux autostart is an XDG desktop entry in ~/.config/autostart,
     * honoured by GNOME, KDE and the other major desktops. For the
     * AppImage build the entry must point at the AppImage file
     * itself — the launcher path inside a mounted AppImage is
     * temporary — which the AppImage runtime exposes as $APPIMAGE.
     */
    private fun applyAutoStartLinux(value: Boolean): Boolean {
        val dir = File(System.getProperty("user.home"), ".config/autostart")
        val entry = File(dir, "tuxundl.desktop")
        return runCatching {
            if (value) {
                val exe = System.getenv("APPIMAGE")?.takeIf { it.isNotBlank() }
                    ?: ProcessHandle.current().info().command().orElse("")
                if (exe.isBlank()) return@runCatching false
                dir.mkdirs()
                // #24: --minimized = start in the tray only.
                entry.writeText(
                    "[Desktop Entry]\n" +
                        "Type=Application\n" +
                        "Name=TuxunDL\n" +
                        "Exec=\"$exe\" --minimized\n" +
                        "X-GNOME-Autostart-enabled=true\n",
                )
                // #66: read back — the entry must exist and carry
                // the tray flag.
                entry.exists() && entry.readText().contains("--minimized")
            } else {
                entry.delete()
                !entry.exists()
            }
        }.getOrElse { false }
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
    private fun applyAutoStartMac(value: Boolean): Boolean {
        val dir = File(System.getProperty("user.home"), "Library/LaunchAgents")
        val entry = File(dir, "com.tuxundl.mac.plist")
        return runCatching {
            if (value) {
                val exe = ProcessHandle.current().info().command().orElse("")
                if (exe.isBlank()) return@runCatching false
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
                // #66: read back — the plist must exist and carry
                // the tray flag.
                entry.exists() && entry.readText().contains("--minimized")
            } else {
                entry.delete()
                !entry.exists()
            }
        }.getOrElse { false }
    }
}
