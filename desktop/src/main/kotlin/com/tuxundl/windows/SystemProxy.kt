package com.tuxundl.windows

import java.io.File

/**
 * The per-user system proxy switch.
 *
 * Windows: the HKCU Internet Settings keys, driven through `reg.exe`
 * so the app needs no native libraries. Only ever touches the
 * current user's hive. [enable] snapshots the user's own proxy
 * values before overwriting them, and [disable] only ever switches
 * off a proxy this app opened — putting the user's values back
 * exactly — so a proxy the user configured for something else is
 * never touched. The snapshot also records the port that was
 * enabled, so a leftover is still recognised after the mixed-port
 * setting changes; and [disable] refuses to restore over a proxy
 * somebody else changed while connected, leaving it alone instead.
 *
 * Linux: the GNOME system proxy (`org.gnome.system.proxy`), driven
 * through `gsettings` — the settings GNOME apps and browsers on
 * GNOME follow. Desktops where that schema does not answer are
 * reported as unsupported by [isSupported], so callers can say so
 * honestly instead of pretending the proxy was set.
 *
 * macOS: the per-service proxy of the current network service
 * (usually Wi-Fi), driven through `networksetup`. No sudo is
 * needed for an admin account — networksetup writes the user's own
 * SystemConfiguration preferences — but a non-admin account cannot
 * change it, and then [enable] fails honestly instead of pretending.
 * [isSupported] is false when no usable network service is found.
 */
object SystemProxy {

    private const val KEY =
        "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"

    private val isWindows: Boolean = Platform.isWindows
    private val isLinux: Boolean = Platform.isLinux
    private val isMac: Boolean = Platform.isMac

    /** Set by a successful Linux [enable] in this process. */
    @Volatile
    private var linuxEnabledByUs = false

    /** Set by a successful macOS [enable] in this process. */
    @Volatile
    private var macEnabledByUs = false

    /** Set by a successful Windows [enable] in this process. */
    @Volatile
    private var windowsEnabledByUs = false

    /**
     * Snapshot of the user's own proxy values, taken by Windows
     * [enable] before it overwrites them. Each entry is null when
     * the value did not exist at all, which means "delete it on
     * restore" rather than "write an empty string".
     */
    @Volatile
    private var savedProxyEnable: String? = null

    @Volatile
    private var savedProxyServer: String? = null

    @Volatile
    private var savedProxyOverride: String? = null

    /**
     * The mixed port [enable] wrote the proxy to, saved with the
     * snapshot (#17). The leftover check must use this port, not the
     * current setting: the user may have changed the mixed port
     * after connecting, and the proxy in the registry still points
     * at the port from when it was enabled. Null when no snapshot
     * has been taken.
     */
    @Volatile
    private var savedEnabledPort: Int? = null

    /** True once a snapshot has been taken for this connection. */
    @Volatile
    private var proxySnapshotTaken = false

    /** Cached GNOME probe result; null until first checked. */
    @Volatile
    private var gnomeAvailable: Boolean? = null

    /** Cached macOS network service name; null until first checked. */
    @Volatile
    private var macService: String? = null

    /** True once the macOS service lookup has run (hit or miss). */
    @Volatile
    private var macServiceLookedUp = false

    /**
     * Whether this machine's system proxy can be switched from here
     * at all: always true on Windows; on Linux only when the GNOME
     * proxy schema answers through gsettings; on macOS only when
     * networksetup finds a usable network service.
     */
    fun isSupported(): Boolean = when {
        isWindows -> true
        isLinux -> gnomeProxyAvailable()
        isMac -> macNetworkService() != null
        else -> false
    }

    fun enable(port: Int): Boolean {
        if (isWindows) {
            // Snapshot the user's own values before overwriting
            // them, so disable() can put them back exactly. Only
            // snapshot once per connection: a repeated enable()
            // must not overwrite the snapshot with our own values.
            if (!proxySnapshotTaken) {
                // Strict single-port test here, not the widened
                // pointsAtAppPort(): after a crash the port in
                // config.yaml may now belong to another tool, and
                // mistaking it for a leftover would snapshot "proxy
                // was off" and destroy that tool's proxy on
                // disconnect. Only the port about to be enabled
                // counts as a leftover at this point.
                if (proxyAlreadyPointsAt(port)) {
                    // A leftover proxy already points at our port
                    // (a crashed run). The user's true values were
                    // lost with that crash, so snapshot "proxy was
                    // off" instead of mistaking the leftover for
                    // the user's own setup.
                    savedProxyEnable = "0"
                    savedProxyServer = null
                    savedProxyOverride = null
                } else {
                    savedProxyEnable = queryValue("ProxyEnable")
                    savedProxyServer = queryValue("ProxyServer")
                    savedProxyOverride = queryValue("ProxyOverride")
                }
                // #17: remember which port was enabled, so the
                // leftover check keeps recognising it even after
                // the mixed-port setting is changed.
                savedEnabledPort = port
                proxySnapshotTaken = true
            }
            val server = reg(
                "add", KEY, "/v", "ProxyServer", "/t", "REG_SZ",
                "/d", "127.0.0.1:$port", "/f",
            )
            val on = reg(
                "add", KEY, "/v", "ProxyEnable", "/t", "REG_DWORD",
                "/d", "1", "/f",
            )
            if (!server || !on) {
                // Half-written state: put the user's values back
                // before reporting failure, never walk away leaving
                // the server written but the switch off (or the
                // reverse).
                restoreSavedProxy()
                return false
            }
            windowsEnabledByUs = true
            return true
        }
        if (isLinux) return enableGnome(port)
        if (isMac) return enableMac(port)
        return false
    }

    fun disable(): Boolean {
        if (isWindows) {
            // Only switch off what is ours: enabled by this
            // process, or a proxy still pointing at this app's
            // port (the leftover of a crashed run). A proxy the
            // user configured for something else is never touched;
            // when nothing is ours the off state already holds,
            // which counts as success.
            val ours = windowsEnabledByUs ||
                pointsAtAppPort(SettingsStore.mixedPort())
            if (!ours) return true
            // #18: before restoring the snapshot, check the
            // registry still holds what this process wrote. If
            // the user (or another tool) changed the proxy while
            // connected, restoring would silently wipe their new
            // setup — so leave everything exactly as it is, log
            // it, and report failure: the proxy is still on, and
            // it is no longer ours to switch off. The stale
            // snapshot is dropped so a later enable() takes a
            // fresh one of the user's current values.
            if (proxySnapshotTaken && !registryStillOurs()) {
                log(
                    "SystemProxy: the system proxy was changed " +
                        "while connected (ProxyServer/ProxyEnable " +
                        "no longer match what this app wrote), so " +
                        "the saved proxy was left untouched " +
                        "instead of restoring the snapshot.",
                )
                windowsEnabledByUs = false
                proxySnapshotTaken = false
                clearSnapshot()
                return false
            }
            val ok = restoreSavedProxy()
            if (ok) {
                windowsEnabledByUs = false
                proxySnapshotTaken = false
                clearSnapshot()
            }
            return ok
        }
        if (isLinux) return disableGnome()
        if (isMac) return disableMac()
        return false
    }

    /**
     * True when the system proxy is switched on and points at this
     * app's own port on loopback — the leftover state a crashed
     * or killed app leaves behind: the core is gone, but the desktop
     * still sends browsers to the dead port. Read-only; only the
     * exact loopback address of this app counts, so another program's
     * proxy setup is never mistaken for ours. Besides the port
     * passed in, the port this process enabled (snapshot) counts,
     * and with no snapshot the port the app last started with
     * (config.yaml) counts — the user may have changed the mixed
     * port since, and the leftover still points at the old one.
     */
    fun pointsAtAppPort(port: Int): Boolean {
        if (isWindows) {
            val enabled = queryValue("ProxyEnable")
                ?.let { it == "0x1" || it == "1" } ?: false
            if (!enabled) return false
            val server = queryValue("ProxyServer")?.trim() ?: return false
            if (serverPointsAtPort(server, port)) return true
            // #17: the port this process enabled, not just the
            // current setting — the user may have changed the
            // mixed port after connecting, and the leftover still
            // points at the enabled port. Only consulted while a
            // snapshot is held, so a stale port can never match
            // after the snapshot was cleared.
            if (proxySnapshotTaken) {
                val snapshotPort = savedEnabledPort
                if (snapshotPort != null &&
                    serverPointsAtPort(server, snapshotPort)
                ) {
                    return true
                }
            } else {
                // No snapshot in this process (a crashed run): also
                // accept the port the app last started with, from
                // config.yaml — the leftover of a crashed run
                // whose port was changed afterwards. This is the
                // only record of that port; the snapshot itself
                // died with the crashed process.
                val lastPort = lastStartedMixedPort()
                if (lastPort != null && serverPointsAtPort(server, lastPort)) {
                    return true
                }
            }
            return false
        }
        if (isLinux) {
            if (!gnomeProxyAvailable()) return false
            val mode = gsettingsGet("org.gnome.system.proxy", "mode")
                ?.trim('\'') ?: return false
            if (mode != "manual") return false
            val host = gsettingsGet("org.gnome.system.proxy.http", "host")
                ?.trim('\'') ?: return false
            val proxyPort = gsettingsGet("org.gnome.system.proxy.http", "port")
                ?.toIntOrNull() ?: return false
            return host == "127.0.0.1" && proxyPort == port
        }
        if (isMac) {
            val service = macNetworkService() ?: return false
            val web = networksetupGetProxy(service, "-getwebproxy") ?: return false
            return web.enabled && web.server == "127.0.0.1" && web.port == port
        }
        return false
    }

    // ---- Windows (reg.exe) ----

    /**
     * The raw value of one Internet Settings entry, read with
     * `reg query`; null when the entry or the read is unavailable.
     * Output lines look like "    ProxyServer    REG_SZ    127.0.0.1:7890".
     */
    private fun queryValue(name: String): String? {
        if (!isWindows) return null
        return runCatching {
            val process = ProcessBuilder("reg", "query", KEY, "/v", name)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            if (process.waitFor() != 0) return@runCatching null
            val line = output.lineSequence()
                .firstOrNull { it.trimStart().startsWith(name) }
                ?: return@runCatching null
            val parts = line.trim().split(Regex("\\s+"))
            // Entry name, type token, then the value itself.
            if (parts.size >= 3) parts.drop(2).joinToString(" ") else null
        }.getOrNull()
    }

    private fun reg(vararg args: String): Boolean = runCatching {
        val process = ProcessBuilder(listOf("reg") + args)
            .redirectErrorStream(true)
            .start()
        process.waitFor() == 0
    }.getOrDefault(false)

    /**
     * Put the user's proxy values back from the snapshot taken by
     * [enable]. True only when every value ends up as it was: a
     * snapshot value is written back, a null snapshot value is
     * deleted (it did not exist before). When there is no snapshot
     * — a leftover cleaned up after a restart, or the "清理" button
     * — there are no user values to restore: switch the proxy off
     * and delete the server value, so a later manual switch-on
     * does not send browsers to a dead port. ProxyOverride is
     * deliberately left alone in that case (#20): without a
     * snapshot there is no way to tell the user's own bypass list
     * from a leftover, and deleting it would silently drop e.g.
     * "<local>;*.corp.com".
     */
    private fun restoreSavedProxy(): Boolean {
        if (proxySnapshotTaken) {
            var ok = true
            ok = restoreValue("ProxyEnable", savedProxyEnable, isDword = true) && ok
            ok = restoreValue("ProxyServer", savedProxyServer, isDword = false) && ok
            ok = restoreValue("ProxyOverride", savedProxyOverride, isDword = false) && ok
            return ok
        }
        val off = reg(
            "add", KEY, "/v", "ProxyEnable", "/t", "REG_DWORD",
            "/d", "0", "/f",
        )
        // #20: only the server value is deleted — it was confirmed
        // to point at this app's dead port by pointsAtAppPort().
        // ProxyOverride stays: it may be the user's own bypass
        // list, and there is no snapshot to restore it from.
        regDelete("ProxyServer")
        return off
    }

    /** Write one snapshotted value back, or delete it when it was absent. */
    private fun restoreValue(name: String, saved: String?, isDword: Boolean): Boolean {
        if (saved == null) return regDelete(name)
        // ProxyEnable is a DWORD read back as "0x1" / "0x0"; write
        // it back normalized to "1" / "0".
        val value = if (isDword) {
            if (saved == "0x1" || saved == "1") "1" else "0"
        } else {
            saved
        }
        return if (isDword) {
            reg("add", KEY, "/v", name, "/t", "REG_DWORD", "/d", value, "/f")
        } else {
            reg("add", KEY, "/v", name, "/t", "REG_SZ", "/d", value, "/f")
        }
    }

    /**
     * Delete one Internet Settings value. True when the value is
     * gone afterwards — including when it was already absent, which
     * is the desired end state, not a failure (`reg delete` on a
     * missing value exits non-zero).
     */
    private fun regDelete(name: String): Boolean {
        if (queryValue(name) == null) return true
        return reg("delete", KEY, "/v", name, "/f")
    }

    /** True when a ProxyServer string points at 127.0.0.1:[port]. */
    private fun serverPointsAtPort(server: String, port: Int): Boolean =
        server == "127.0.0.1:$port" ||
            server == "http://127.0.0.1:$port" ||
            server == "https://127.0.0.1:$port"

    /**
     * Strict single-port leftover test, used only by [enable]
     * before it takes a snapshot: only the port about to be enabled
     * counts. The widened [pointsAtAppPort] must not be used there
     * — after a crash the last-started port in config.yaml may now
     * belong to another tool, and mistaking it for a leftover would
     * snapshot "proxy was off" and destroy that tool's proxy on
     * disconnect.
     */
    private fun proxyAlreadyPointsAt(port: Int): Boolean {
        val enabled = queryValue("ProxyEnable")
            ?.let { it == "0x1" || it == "1" } ?: false
        if (!enabled) return false
        val server = queryValue("ProxyServer")?.trim() ?: return false
        return serverPointsAtPort(server, port)
    }

    /**
     * The mixed port the app last started with, read from the
     * generated config.yaml — ConfigFactory always writes a
     * column-0 `mixed-port:` line. Only consulted when this process
     * never took a snapshot (see [pointsAtAppPort]); null when the
     * file is missing or unreadable. Best-effort: a stale or
     * missing value only means the no-snapshot leftover check falls
     * back to the current port.
     */
    private fun lastStartedMixedPort(): Int? = runCatching {
        val config = File(CoreBridge.workDir, "config.yaml")
        if (!config.exists()) return@runCatching null
        config.bufferedReader().useLines { lines ->
            lines.firstOrNull { it.startsWith("mixed-port:") }
                ?.substringAfter(":")?.trim()?.toIntOrNull()
        }
    }.getOrNull()

    /**
     * #18: true when the registry still holds exactly what this
     * process wrote in [enable] — ProxyEnable on, and ProxyServer
     * exactly `127.0.0.1:` plus the snapshot port (the string this
     * app wrote, without any http(s):// prefix). Only the two
     * values this app writes are compared: ProxyOverride is never
     * written by enable(), so a change to it alone does not mean
     * someone took the proxy over.
     */
    private fun registryStillOurs(): Boolean {
        val port = savedEnabledPort ?: return false
        val enabled = queryValue("ProxyEnable")
            ?.let { it == "0x1" || it == "1" } ?: false
        if (!enabled) return false
        val server = queryValue("ProxyServer")?.trim() ?: return false
        return server == "127.0.0.1:$port"
    }

    /** Drop the whole snapshot (all four saved values). */
    private fun clearSnapshot() {
        savedProxyEnable = null
        savedProxyServer = null
        savedProxyOverride = null
        savedEnabledPort = null
    }

    /** Append one line to app.log, best-effort (same file CoreBridge uses). */
    private fun log(message: String) {
        runCatching {
            CoreBridge.workDir.mkdirs()
            File(CoreBridge.workDir, "app.log").appendText("$message\n")
        }
    }

    // ---- Linux (GNOME gsettings) ----

    /** Probe once: does the GNOME proxy schema answer at all? */
    private fun gnomeProxyAvailable(): Boolean {
        gnomeAvailable?.let { return it }
        val ok = runCatching {
            val process = ProcessBuilder(
                "gsettings", "get", "org.gnome.system.proxy", "mode",
            ).redirectErrorStream(true).start()
            process.inputStream.bufferedReader().readText()
            process.waitFor() == 0
        }.getOrDefault(false)
        gnomeAvailable = ok
        return ok
    }

    private fun enableGnome(port: Int): Boolean {
        if (!gnomeProxyAvailable()) return false
        var ok = true
        // Hosts and ports first; the mode flips to manual last, so
        // nothing ever sees a half-written manual configuration.
        ok = gsettingsSet("org.gnome.system.proxy.http", "host", "127.0.0.1") && ok
        ok = gsettingsSet("org.gnome.system.proxy.http", "port", port.toString()) && ok
        ok = gsettingsSet("org.gnome.system.proxy.https", "host", "127.0.0.1") && ok
        ok = gsettingsSet("org.gnome.system.proxy.https", "port", port.toString()) && ok
        ok = gsettingsSet("org.gnome.system.proxy.socks", "host", "127.0.0.1") && ok
        ok = gsettingsSet("org.gnome.system.proxy.socks", "port", port.toString()) && ok
        ok = gsettingsSet("org.gnome.system.proxy", "mode", "manual") && ok
        if (ok) linuxEnabledByUs = true
        return ok
    }

    private fun disableGnome(): Boolean {
        if (!gnomeProxyAvailable()) return false
        // Only switch off what is ours: enabled by this process, or
        // a manual config still pointing at this app's port (the
        // leftover of a crashed run). A proxy the user configured
        // for something else is never touched; when nothing is ours
        // the off state already holds, which counts as success.
        val ours = linuxEnabledByUs || pointsAtAppPort(SettingsStore.mixedPort())
        if (!ours) return true
        val ok = gsettingsSet("org.gnome.system.proxy", "mode", "none")
        if (ok) linuxEnabledByUs = false
        return ok
    }

    private fun gsettingsSet(schema: String, key: String, value: String): Boolean =
        runCatching {
            ProcessBuilder("gsettings", "set", schema, key, value)
                .redirectErrorStream(true)
                .start()
                .waitFor() == 0
        }.getOrDefault(false)

    /** Raw `gsettings get` output (strings come back single-quoted). */
    private fun gsettingsGet(schema: String, key: String): String? = runCatching {
        val process = ProcessBuilder("gsettings", "get", schema, key)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor() == 0) output else null
    }.getOrNull()

    // ---- macOS (networksetup) ----

    /** One proxy entry as `networksetup -get<kind>proxy` reports it. */
    private data class MacProxy(val enabled: Boolean, val server: String, val port: Int)

    /**
     * The network service whose proxy this app manages: "Wi-Fi"
     * when present, otherwise the first enabled service from
     * `networksetup -listallnetworkservices` (disabled services are
     * marked with a leading asterisk and skipped). Cached after the
     * first lookup; null when networksetup answers nothing usable.
     */
    private fun macNetworkService(): String? {
        if (macServiceLookedUp) return macService
        macServiceLookedUp = true
        macService = runCatching {
            val process = ProcessBuilder("networksetup", "-listallnetworkservices")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            if (process.waitFor() != 0) return@runCatching null
            val services = output.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("An asterisk") }
                .filter { !it.startsWith("*") }
                .toList()
            services.firstOrNull { it == "Wi-Fi" } ?: services.firstOrNull()
        }.getOrNull()
        return macService
    }

    private fun enableMac(port: Int): Boolean {
        val service = macNetworkService() ?: return false
        var ok = true
        // Hosts and ports first; the on-switches flip last, so
        // nothing ever sees a half-written proxy configuration.
        ok = networksetup("-setwebproxy", service, "127.0.0.1", port.toString()) && ok
        ok = networksetup("-setsecurewebproxy", service, "127.0.0.1", port.toString()) && ok
        ok = networksetup("-setsocksfirewallproxy", service, "127.0.0.1", port.toString()) && ok
        ok = networksetup("-setwebproxystate", service, "on") && ok
        ok = networksetup("-setsecurewebproxystate", service, "on") && ok
        ok = networksetup("-setsocksfirewallproxystate", service, "on") && ok
        if (ok) macEnabledByUs = true
        return ok
    }

    private fun disableMac(): Boolean {
        val service = macNetworkService() ?: return false
        // Only switch off what is ours: enabled by this process, or
        // a web proxy still pointing at this app's port (the
        // leftover of a crashed run). A proxy the user configured
        // for something else is never touched; when nothing is ours
        // the off state already holds, which counts as success.
        val ours = macEnabledByUs || pointsAtAppPort(SettingsStore.mixedPort())
        if (!ours) return true
        var ok = true
        ok = networksetup("-setwebproxystate", service, "off") && ok
        ok = networksetup("-setsecurewebproxystate", service, "off") && ok
        ok = networksetup("-setsocksfirewallproxystate", service, "off") && ok
        if (ok) macEnabledByUs = false
        return ok
    }

    /**
     * Parse one `networksetup -get<kind>proxy` answer, whose lines
     * look like "Enabled: Yes", "Server: 127.0.0.1", "Port: 7890".
     * Null when the query itself fails.
     */
    private fun networksetupGetProxy(service: String, command: String): MacProxy? =
        runCatching {
            val process = ProcessBuilder("networksetup", command, service)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            if (process.waitFor() != 0) return@runCatching null
            var enabled = false
            var server = ""
            var port = -1
            for (line in output.lineSequence()) {
                val parts = line.split(":", limit = 2)
                if (parts.size != 2) continue
                when (parts[0].trim()) {
                    "Enabled" -> enabled = parts[1].trim() == "Yes"
                    "Server" -> server = parts[1].trim()
                    "Port" -> port = parts[1].trim().toIntOrNull() ?: -1
                }
            }
            MacProxy(enabled, server, port)
        }.getOrNull()

    private fun networksetup(vararg args: String): Boolean = runCatching {
        ProcessBuilder(listOf("networksetup") + args)
            .redirectErrorStream(true)
            .start()
            .waitFor() == 0
    }.getOrDefault(false)
}
