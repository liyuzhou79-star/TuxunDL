package com.tuxundl.windows

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit

/**
 * Minimal WinINet surface for the proxy-change broadcast (#34),
 * declared by hand like the Win32 interfaces in Main.kt so the
 * build only needs the JNA core jar. Top-level internal interface:
 * JNA builds a proxy for it, so it must stay public at bytecode
 * level (internal is). Windows-only; the call site tolerates a
 * null library — JNA missing must never fail a proxy switch that
 * already succeeded in the registry.
 */
internal interface Win32WinInet : Library {
    fun InternetSetOptionW(
        hInternet: Pointer?,
        dwOption: Int,
        lpBuffer: Pointer?,
        dwBufferLength: Int,
    ): Boolean
}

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
 * GNOME follow. Only GNOME-family desktops (see
 * [isGnomeFamilyDesktop]) are supported: on KDE, Xfce and friends
 * the schema may still answer through gsettings, but nothing on
 * those desktops follows it, so writing it would pretend the proxy
 * was set when it was not. [isSupported] says so honestly instead.
 * Like Windows, [enable] snapshots the user's mode and every
 * per-protocol field it overwrites first (#37) and [disable] puts
 * them back, refusing to restore over a proxy somebody else changed
 * while connected. The snapshot is also persisted in the data dir,
 * so a crashed run's snapshot can still be restored after restart.
 *
 * macOS: the per-service proxy of the current network service
 * (usually Wi-Fi), driven through `networksetup`. No sudo is
 * needed for an admin account — networksetup writes the user's own
 * SystemConfiguration preferences — but a non-admin account cannot
 * change it, and then [enable] fails honestly instead of pretending.
 * [isSupported] is false when no usable network service is found.
 * [enable] snapshots each proxy's enabled state and server/port
 * plus the autoconfig URL/state (#37); [disable] restores them,
 * with the same changed-by-somebody-else refusal as Windows.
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

    /**
     * #35: an [enable] failed midway and restoring the snapshot
     * failed too, so the registry may hold a half-written proxy.
     * The snapshot is kept and [disable] retries the restore
     * directly, without the changed-by-somebody-else check — the
     * half-written state is ours, not theirs.
     */
    @Volatile
    private var windowsRestorePending = false

    /**
     * GNOME snapshot (#37): every field [enableGnome] overwrites —
     * the mode, each protocol's host/port (ftp included),
     * use-same-proxy, and http's enabled / use-authentication
     * switches. The authentication credentials themselves are
     * deliberately never read or stored; only the on/off switch is
     * snapshotted, so restoring re-enables the user's own stored
     * credentials without this app ever touching them. All fields
     * are non-null: a field that cannot be read aborts the enable
     * (the macOS rule), because a snapshot with holes cannot be
     * restored honestly.
     */
    private data class GnomeSnapshot(
        val mode: String,
        val httpHost: String,
        val httpPort: String,
        val httpsHost: String,
        val httpsPort: String,
        val socksHost: String,
        val socksPort: String,
        val ftpHost: String,
        val ftpPort: String,
        val useSameProxy: String,
        val httpEnabled: String,
        val httpUseAuthentication: String,
    )

    @Volatile
    private var gnomeSnapshot: GnomeSnapshot? = null

    /** The port GNOME [enable] wrote, for the #18-style check. */
    @Volatile
    private var gnomeEnabledPort: Int? = null

    /** GNOME twin of [windowsRestorePending]. */
    @Volatile
    private var gnomeRestorePending = false

    /** macOS autoconfig proxy as `-getautoproxyurl` reports it. */
    private data class MacAutoconfig(val enabled: Boolean, val url: String)

    /** macOS snapshot (#37); autoconfig null when unreadable. */
    private data class MacSnapshot(
        val service: String,
        val web: MacProxy,
        val secure: MacProxy,
        val socks: MacProxy,
        val autoconfig: MacAutoconfig?,
    )

    @Volatile
    private var macSnapshot: MacSnapshot? = null

    /** The port macOS [enable] wrote, for the #18-style check. */
    @Volatile
    private var macEnabledPort: Int? = null

    /** macOS twin of [windowsRestorePending]. */
    @Volatile
    private var macRestorePending = false

    /**
     * Cached GNOME probe result; null until first checked. A
     * success is cached for the process (the desktop does not
     * change under a running app); a failure is only cached for
     * [GNOME_PROBE_FAILURE_TTL_MS], so a transient gsettings
     * failure — or a session bus that was not up yet at first
     * check — does not disable the system proxy until restart.
     */
    @Volatile
    private var gnomeAvailable: Boolean? = null

    /** When the cached failure above was recorded (epoch millis). */
    @Volatile
    private var gnomeAvailableCheckedAt: Long = 0L

    /** Cached macOS network service name; null until first checked. */
    @Volatile
    private var macService: String? = null

    /** True once the macOS service lookup has run (hit or miss). */
    @Volatile
    private var macServiceLookedUp = false

    /**
     * Whether this machine's system proxy can be switched from here
     * at all: always true on Windows; on Linux only on a
     * GNOME-family desktop whose proxy schema answers through
     * gsettings; on macOS only when networksetup finds a usable
     * network service.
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
                // #35: the restore result decides the snapshot's
                // fate. Restored cleanly: drop the snapshot, so a
                // retry re-snapshots whatever the user has set by
                // then instead of restoring these stale values over
                // their manual change. Restore failed: say so in
                // the log, keep the snapshot, and let disable()
                // retry the restore — never pretend it is clean.
                if (restoreSavedProxy()) {
                    proxySnapshotTaken = false
                    clearSnapshot()
                    notifyProxyChanged()
                } else {
                    log(
                        "SystemProxy: enabling the system proxy " +
                            "failed and restoring the saved proxy " +
                            "failed too; the registry may hold a " +
                            "half-written proxy. The snapshot is " +
                            "kept so disable() can retry the restore.",
                    )
                    windowsRestorePending = true
                    windowsEnabledByUs = true
                }
                return false
            }
            windowsEnabledByUs = true
            windowsRestorePending = false
            // The registry now holds this port; keep the snapshot
            // port in step so the changed-by-somebody-else check
            // compares against what was actually written last.
            savedEnabledPort = port
            notifyProxyChanged()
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
            val ours = windowsEnabledByUs || windowsRestorePending ||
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
            if (proxySnapshotTaken && !windowsRestorePending &&
                !registryStillOurs()
            ) {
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
                windowsRestorePending = false
                proxySnapshotTaken = false
                clearSnapshot()
                notifyProxyChanged()
            } else {
                log(
                    "SystemProxy: restoring the saved proxy " +
                        "failed; the snapshot is kept so a later " +
                        "disable() can retry.",
                )
                windowsRestorePending = true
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
            // A snapshot persisted by a crashed run carries the
            // port that run enabled; load it so the widened check
            // below can recognise that leftover after a restart.
            if (gnomeSnapshot == null) loadPersistedGnomeSnapshot()
            val currentPort = gnomeManualLoopbackPort() ?: return false
            if (currentPort == port) return true
            // The port this process enabled, not just the current
            // setting — same widening as Windows (#17): the user
            // may have changed the mixed port after connecting,
            // and the leftover still points at the enabled port.
            if (currentPort == gnomeEnabledPort) return true
            if (gnomeSnapshot == null) {
                // No snapshot anywhere (a crashed run from before
                // snapshots were persisted): also accept the port
                // the app last started with, from config.yaml.
                if (currentPort == lastStartedMixedPort()) return true
            }
            return false
        }
        if (isMac) {
            val service = macNetworkService() ?: return false
            val web = networksetupGetProxy(service, "-getwebproxy") ?: return false
            return web.enabled && isLoopbackHost(web.server) && web.port == port
        }
        return false
    }

    /**
     * Wait up to [seconds] for a helper process (reg.exe,
     * gsettings, networksetup) to exit 0. True only then; on
     * timeout the process is killed and false returned, so a
     * hung helper can never hang the calling thread forever
     * (#82). Callers keep their old failure semantics: false
     * stands for the non-zero exit they used to check for.
     */
    private fun Process.waitOrKill(seconds: Long = 5): Boolean {
        if (!waitFor(seconds, TimeUnit.SECONDS)) {
            destroyForcibly()
            return false
        }
        return exitValue() == 0
    }

    /**
     * Run a helper and capture its combined output, with the
     * timeout actually in force: the output is drained on a side
     * thread while [waitOrKill] bounds the wait, so a hung helper
     * is killed after the timeout instead of blocking the caller
     * forever in a read that only returns when the helper exits
     * (the old read-then-wait order). Draining concurrently also
     * keeps a chatty helper from deadlocking on a full pipe.
     * Returns exit-success to output; null when the helper could
     * not even be launched.
     */
    private fun runHelperCapture(args: List<String>): Pair<Boolean, String>? =
        runCatching {
            val process = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            val captured = StringBuilder()
            val drain = Thread {
                runCatching {
                    process.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(captured) { captured.appendLine(line) }
                    }
                }
            }
            drain.isDaemon = true
            drain.start()
            val ok = process.waitOrKill()
            // The process has exited or been killed; give the
            // drain a moment to deliver the tail, never block on it.
            drain.join(1000)
            ok to synchronized(captured) { captured.toString() }
        }.getOrNull()

    /**
     * Run a helper whose output nobody reads, discarding it so a
     * full pipe can never stall the helper until the timeout.
     * True only on exit 0 within the timeout.
     */
    private fun runHelperDiscard(args: List<String>): Boolean = runCatching {
        ProcessBuilder(args)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .waitOrKill()
    }.getOrDefault(false)

    // ---- Windows (reg.exe) ----

    /**
     * The raw value of one Internet Settings entry, read with
     * `reg query`; null when the entry or the read is unavailable,
     * "" when the entry exists but holds an empty string (#79) —
     * the two must stay distinct, or restoring a snapshot would
     * delete a value the user had set to empty. Output lines
     * look like "    ProxyServer    REG_SZ    127.0.0.1:7890";
     * an empty value leaves only name and type on the line.
     */
    private fun queryValue(name: String): String? {
        if (!isWindows) return null
        return runCatching {
            val (ok, output) = runHelperCapture(
                listOf("reg", "query", KEY, "/v", name),
            ) ?: return@runCatching null
            if (!ok) return@runCatching null
            // First token must equal the name exactly (#82): a
            // prefix match could pick up a longer sibling entry.
            val line = output.lineSequence()
                .firstOrNull {
                    it.trim().split(Regex("\\s+")).firstOrNull() == name
                }
                ?: return@runCatching null
            val parts = line.trim().split(Regex("\\s+"))
            // Entry name, type token, then the value itself.
            // Name and type alone means a present-but-empty
            // value, reported as "" rather than null (#79).
            if (parts.size >= 3) parts.drop(2).joinToString(" ") else ""
        }.getOrNull()
    }

    private fun reg(vararg args: String): Boolean =
        runHelperDiscard(listOf("reg") + args)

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

    /** Loopback spellings that all mean this machine (#36). */
    private fun isLoopbackHost(host: String): Boolean =
        host.equals("127.0.0.1", ignoreCase = true) ||
            host.equals("localhost", ignoreCase = true) ||
            host == "::1" || host == "[::1]"

    /**
     * True when a ProxyServer string points at loopback:[port]
     * (#36). The registry value has several spellings in the wild
     * and every one of them must be recognised, or a leftover
     * proxy stays invisible: a bare `127.0.0.1:7890`, the
     * `localhost:7890` spelling, a scheme-prefixed
     * `http://127.0.0.1:7890`, and the per-protocol list
     * `http=127.0.0.1:7890;https=localhost:7890`. Normalise each
     * semicolon-separated segment — trim, strip a `protocol=`
     * prefix, strip a scheme head and any trailing path — then
     * compare host and port; any one segment pointing at [port]
     * is a hit. An unrelated proxy (other host, other port) never
     * matches.
     */
    private fun serverPointsAtPort(server: String, port: Int): Boolean =
        server.split(';').any { rawSegment ->
            var segment = rawSegment.trim()
            // Per-protocol segment: "http=127.0.0.1:7890". Only a
            // plain protocol word before the '=' counts, so a
            // value that merely contains '=' is left alone.
            val eq = segment.indexOf('=')
            if (eq > 0 && segment.substring(0, eq).trim()
                    .let { prefix ->
                        prefix.isNotEmpty() && prefix.all {
                            it.isLetterOrDigit() || it == '-' || it == '_'
                        }
                    }
            ) {
                segment = segment.substring(eq + 1).trim()
            }
            // Scheme head: "http://127.0.0.1:7890".
            val schemeEnd = segment.indexOf("://")
            if (schemeEnd >= 0) {
                segment = segment.substring(schemeEnd + 3).trim()
            }
            // Trailing path, if any: "127.0.0.1:7890/".
            segment = segment.substringBefore('/').trim()
            val colon = segment.lastIndexOf(':')
            if (colon <= 0) {
                false
            } else {
                val host = segment.substring(0, colon).trim()
                val segmentPort =
                    segment.substring(colon + 1).trim().toIntOrNull()
                isLoopbackHost(host) && segmentPort == port
            }
        }

    /** Lazily loaded WinINet; null off Windows or without JNA. */
    private val winInet: Win32WinInet? by lazy {
        if (!isWindows) {
            null
        } else {
            runCatching {
                Native.load("wininet", Win32WinInet::class.java)
            }.getOrNull()
        }
    }

    /**
     * #34: tell WinINet (and through it the browsers) that the
     * registry proxy changed, so already-open browsers re-read it
     * instead of keeping the old proxy until restart. Broadcasts
     * INTERNET_OPTION_SETTINGS_CHANGED (39) then
     * INTERNET_OPTION_REFRESH (37) with a null handle, the
     * documented system-wide form. Best-effort only: a failed
     * notification is logged and never turns a proxy switch that
     * already succeeded in the registry into a reported failure.
     */
    private fun notifyProxyChanged() {
        if (!isWindows) return
        val lib = winInet
        if (lib == null) {
            log(
                "SystemProxy: WinINet is unavailable, so the " +
                    "proxy change could not be broadcast; open " +
                    "browsers may need a restart to notice it.",
            )
            return
        }
        val changed = runCatching {
            lib.InternetSetOptionW(null, 39, null, 0)
        }.getOrDefault(false)
        val refreshed = runCatching {
            lib.InternetSetOptionW(null, 37, null, 0)
        }.getOrDefault(false)
        if (!changed || !refreshed) {
            log(
                "SystemProxy: broadcasting the proxy change to " +
                    "WinINet failed (settings-changed=$changed, " +
                    "refresh=$refreshed); the registry was still " +
                    "updated, but open browsers may need a " +
                    "restart to notice it.",
            )
        }
    }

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

    /** #61: append via CoreBridge.log (timestamped, best-effort). */
    private fun log(message: String) {
        CoreBridge.log(message)
    }

    // ---- Linux (GNOME gsettings) ----

    /** How long a failed GNOME probe stays cached before retrying. */
    private const val GNOME_PROBE_FAILURE_TTL_MS = 30_000L

    /**
     * Desktops that actually follow `org.gnome.system.proxy`,
     * matched against the colon-separated $XDG_CURRENT_DESKTOP
     * tokens (e.g. "ubuntu:GNOME", "Budgie:GNOME"). Deliberately
     * conservative: GNOME itself, Unity, Budgie, and the two
     * GNOME-settings followers Pantheon (elementary) and Cinnamon.
     * MATE is excluded on purpose — it has its own
     * org.mate.system.proxy — as are KDE, Xfce, LXQt and Deepin,
     * which ignore the GNOME schema even when gsettings answers
     * for it. An unset variable (no graphical session identity)
     * is not a GNOME desktop either.
     */
    private fun isGnomeFamilyDesktop(): Boolean {
        val current = System.getenv("XDG_CURRENT_DESKTOP") ?: return false
        val gnomeFamily = setOf(
            "gnome", "gnome-classic", "gnome-flashback",
            "unity", "budgie", "pantheon", "cinnamon",
        )
        return current.split(':')
            .map { it.trim().lowercase() }
            .any { it in gnomeFamily }
    }

    /**
     * Probe: is this a GNOME-family desktop whose proxy schema
     * answers through gsettings? Both halves must hold — the
     * schema answering on KDE would only mean the write lands
     * where nothing reads it. Success is cached for the process;
     * failure only for [GNOME_PROBE_FAILURE_TTL_MS], so a
     * transient failure does not disable the proxy until restart.
     */
    private fun gnomeProxyAvailable(): Boolean {
        val cached = gnomeAvailable
        if (cached == true) return true
        if (cached == false &&
            System.currentTimeMillis() - gnomeAvailableCheckedAt <
            GNOME_PROBE_FAILURE_TTL_MS
        ) {
            return false
        }
        val ok = isGnomeFamilyDesktop() && runCatching {
            val (success, _) = runHelperCapture(
                listOf("gsettings", "get", "org.gnome.system.proxy", "mode"),
            ) ?: return@runCatching false
            success
        }.getOrDefault(false)
        gnomeAvailable = ok
        gnomeAvailableCheckedAt = System.currentTimeMillis()
        return ok
    }

    /** One GNOME string value, unquoted; null when unreadable. */
    private fun gsettingsGetString(schema: String, key: String): String? =
        gsettingsGet(schema, key)?.trim()?.trim('\'')

    /**
     * The http port of the current GNOME config when it is a
     * manual loopback proxy, else null. One read of mode/host/port
     * serves every candidate-port comparison in [pointsAtAppPort].
     */
    private fun gnomeManualLoopbackPort(): Int? {
        val mode = gsettingsGetString("org.gnome.system.proxy", "mode")
        if (mode != "manual") return null
        val host = gsettingsGetString("org.gnome.system.proxy.http", "host")
            ?: return null
        if (!isLoopbackHost(host)) return null
        return gsettingsGet("org.gnome.system.proxy.http", "port")
            ?.trim()?.toIntOrNull()
    }

    /**
     * Read every field [enableGnome] is about to overwrite. Null —
     * aborting the enable, the macOS rule — when any field is
     * unreadable or malformed: a snapshot with holes cannot be
     * restored honestly, so nothing is written at all. When the
     * current config is already a leftover of ours pointing at
     * [port], the user's true values died with that crashed run,
     * so the snapshot records "proxy was off" (mode none, empty
     * hosts, GNOME's own defaults for the switches) instead of
     * mistaking the leftover for the user's setup.
     */
    private fun readGnomeSnapshot(port: Int): GnomeSnapshot? {
        fun boolField(schema: String, key: String): String? =
            gsettingsGet(schema, key)?.trim()
                ?.takeIf { it == "true" || it == "false" }
        fun portField(schema: String): String? =
            gsettingsGet(schema, "port")?.trim()
                ?.takeIf { v -> v.toIntOrNull()?.let { it in 0..65535 } == true }
        val mode = gsettingsGetString("org.gnome.system.proxy", "mode")
            ?.takeIf { it in setOf("none", "manual", "auto") }
        val snapshot = GnomeSnapshot(
            mode = mode ?: return null,
            httpHost = gsettingsGetString(
                "org.gnome.system.proxy.http", "host",
            ) ?: return null,
            httpPort = portField("org.gnome.system.proxy.http")
                ?: return null,
            httpsHost = gsettingsGetString(
                "org.gnome.system.proxy.https", "host",
            ) ?: return null,
            httpsPort = portField("org.gnome.system.proxy.https")
                ?: return null,
            socksHost = gsettingsGetString(
                "org.gnome.system.proxy.socks", "host",
            ) ?: return null,
            socksPort = portField("org.gnome.system.proxy.socks")
                ?: return null,
            ftpHost = gsettingsGetString(
                "org.gnome.system.proxy.ftp", "host",
            ) ?: return null,
            ftpPort = portField("org.gnome.system.proxy.ftp")
                ?: return null,
            useSameProxy = boolField(
                "org.gnome.system.proxy", "use-same-proxy",
            ) ?: return null,
            httpEnabled = boolField(
                "org.gnome.system.proxy.http", "enabled",
            ) ?: return null,
            httpUseAuthentication = boolField(
                "org.gnome.system.proxy.http", "use-authentication",
            ) ?: return null,
        )
        // Strict single-port test, not the widened
        // pointsAtAppPort(): the last-started port in config.yaml
        // may now belong to another tool, and mistaking it for a
        // leftover would snapshot "proxy was off" and destroy that
        // tool's proxy on disconnect. Only the port about to be
        // enabled counts. The http entry just read is the test —
        // no second round of gsettings calls.
        val leftover = snapshot.mode == "manual" &&
            isLoopbackHost(snapshot.httpHost) &&
            snapshot.httpPort.toIntOrNull() == port
        return if (leftover) {
            GnomeSnapshot(
                mode = "none",
                httpHost = "", httpPort = "0",
                httpsHost = "", httpsPort = "0",
                socksHost = "", socksPort = "0",
                ftpHost = "", ftpPort = "0",
                useSameProxy = "true",
                httpEnabled = "true",
                httpUseAuthentication = "false",
            )
        } else {
            snapshot
        }
    }

    private fun enableGnome(port: Int): Boolean {
        if (!gnomeProxyAvailable()) return false
        // #37: snapshot the user's own values before overwriting
        // them, once per connection — a repeated enable() must not
        // snapshot our own values. A snapshot persisted by a
        // crashed run is resumed as-is: it still holds the user's
        // true values, which a fresh snapshot of the leftover
        // could never recover. Fields this app never writes
        // (autoconfig-url, ignore-hosts, the authentication
        // credentials) are deliberately not snapshotted or
        // restored: they survive untouched, and restoring them
        // could only overwrite a change the user made meanwhile.
        if (gnomeSnapshot == null) loadPersistedGnomeSnapshot()
        if (gnomeSnapshot == null) {
            val snapshot = readGnomeSnapshot(port)
            if (snapshot == null) {
                log(
                    "SystemProxy: could not read the current " +
                        "GNOME proxy settings, so the system " +
                        "proxy was not changed.",
                )
                return false
            }
            gnomeSnapshot = snapshot
        }
        gnomeEnabledPort = port
        // Persist before overwriting anything, so even a crash
        // midway through the writes below leaves a snapshot the
        // next run can restore from.
        persistGnomeSnapshot()
        var ok = true
        // Hosts and ports first; the mode flips to manual last, so
        // nothing ever sees a half-written manual configuration.
        // use-same-proxy goes off because each protocol is written
        // explicitly; http authentication goes off because this
        // app's core takes no credentials — left on, browsers would
        // try to authenticate against it and fail. Both switches
        // are in the snapshot and restored by disableGnome().
        ok = gsettingsSet("org.gnome.system.proxy.http", "host", "127.0.0.1") && ok
        ok = gsettingsSet("org.gnome.system.proxy.http", "port", port.toString()) && ok
        ok = gsettingsSet("org.gnome.system.proxy.http", "enabled", "true") && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.http", "use-authentication", "false",
        ) && ok
        ok = gsettingsSet("org.gnome.system.proxy.https", "host", "127.0.0.1") && ok
        ok = gsettingsSet("org.gnome.system.proxy.https", "port", port.toString()) && ok
        ok = gsettingsSet("org.gnome.system.proxy.socks", "host", "127.0.0.1") && ok
        ok = gsettingsSet("org.gnome.system.proxy.socks", "port", port.toString()) && ok
        ok = gsettingsSet("org.gnome.system.proxy.ftp", "host", "127.0.0.1") && ok
        ok = gsettingsSet("org.gnome.system.proxy.ftp", "port", port.toString()) && ok
        ok = gsettingsSet("org.gnome.system.proxy", "use-same-proxy", "false") && ok
        ok = gsettingsSet("org.gnome.system.proxy", "mode", "manual") && ok
        if (ok) {
            linuxEnabledByUs = true
            gnomeRestorePending = false
            return true
        }
        // Half-written state: put the snapshot back before
        // reporting failure, with the same snapshot fate as
        // Windows (#35) — restored cleanly drops the snapshot so
        // a retry re-snapshots; a failed restore keeps it for
        // disable() to retry and says so in the log.
        if (restoreGnomeSnapshot()) {
            clearGnomeSnapshot()
        } else {
            log(
                "SystemProxy: enabling the GNOME proxy failed " +
                    "and restoring the saved proxy failed too; " +
                    "the snapshot is kept so disable() can retry.",
            )
            gnomeRestorePending = true
            linuxEnabledByUs = true
        }
        return false
    }

    /**
     * #18-style check for GNOME: true when the settings still hold
     * exactly what [enableGnome] wrote — mode manual, every
     * protocol (ftp included) on loopback at the enabled port,
     * use-same-proxy off, http enabled with authentication off.
     * Any field changed by somebody else, or unreadable, means
     * the config is no longer provably ours.
     */
    private fun gnomeStillOurs(): Boolean {
        val port = gnomeEnabledPort ?: return false
        if (gsettingsGetString("org.gnome.system.proxy", "mode") != "manual") {
            return false
        }
        for (schema in listOf(
            "org.gnome.system.proxy.http",
            "org.gnome.system.proxy.https",
            "org.gnome.system.proxy.socks",
            "org.gnome.system.proxy.ftp",
        )) {
            val host = gsettingsGetString(schema, "host") ?: return false
            val proxyPort = gsettingsGet(schema, "port")
                ?.trim()?.toIntOrNull() ?: return false
            if (!isLoopbackHost(host) || proxyPort != port) return false
        }
        if (gsettingsGet("org.gnome.system.proxy", "use-same-proxy")
                ?.trim() != "false"
        ) {
            return false
        }
        if (gsettingsGet("org.gnome.system.proxy.http", "enabled")
                ?.trim() != "true"
        ) {
            return false
        }
        if (gsettingsGet("org.gnome.system.proxy.http", "use-authentication")
                ?.trim() != "false"
        ) {
            return false
        }
        return true
    }

    /**
     * Write the GNOME snapshot back: hosts/ports and switches
     * first, mode last, so nothing sees a half-restored manual
     * configuration. True when every write succeeded.
     */
    private fun restoreGnomeSnapshot(): Boolean {
        val snapshot = gnomeSnapshot ?: return false
        var ok = true
        ok = gsettingsSet(
            "org.gnome.system.proxy.http", "host", snapshot.httpHost,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.http", "port", snapshot.httpPort,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.http", "enabled", snapshot.httpEnabled,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.http", "use-authentication",
            snapshot.httpUseAuthentication,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.https", "host", snapshot.httpsHost,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.https", "port", snapshot.httpsPort,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.socks", "host", snapshot.socksHost,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.socks", "port", snapshot.socksPort,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.ftp", "host", snapshot.ftpHost,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy.ftp", "port", snapshot.ftpPort,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy", "use-same-proxy",
            snapshot.useSameProxy,
        ) && ok
        ok = gsettingsSet(
            "org.gnome.system.proxy", "mode", snapshot.mode,
        ) && ok
        return ok
    }

    private fun disableGnome(): Boolean {
        if (!gnomeProxyAvailable()) return false
        // A snapshot persisted by a crashed run is resumed here,
        // so cleanup after a restart restores the user's own
        // values instead of just switching the mode off.
        if (gnomeSnapshot == null) loadPersistedGnomeSnapshot()
        // Only switch off what is ours: enabled by this process, or
        // a manual config still pointing at this app's port (the
        // leftover of a crashed run). A proxy the user configured
        // for something else is never touched; when nothing is ours
        // the off state already holds, which counts as success.
        val ours = linuxEnabledByUs || gnomeRestorePending ||
            pointsAtAppPort(SettingsStore.mixedPort())
        if (!ours) {
            if (gnomeSnapshot != null && !linuxEnabledByUs) {
                // A resumed snapshot whose proxy no longer points
                // at this app: the user already dealt with the
                // leftover by hand, so the snapshot is stale.
                // Dropping it keeps a later enable() from
                // resurrecting values the user moved on from.
                log(
                    "SystemProxy: the saved GNOME proxy snapshot " +
                        "no longer matches the current proxy, so " +
                        "it was dropped without changing anything.",
                )
                clearGnomeSnapshot()
            }
            return true
        }
        if (gnomeSnapshot != null) {
            // #37 + #18: restore the snapshot, but never over a
            // proxy somebody else changed while connected — leave
            // theirs exactly as it is, drop the stale snapshot so
            // a later enable() re-snapshots, and report failure.
            // A pending restore skips the check: that state is our
            // own half-write, not theirs.
            if (!gnomeRestorePending && !gnomeStillOurs()) {
                log(
                    "SystemProxy: the GNOME proxy was changed " +
                        "while connected (the settings no longer " +
                        "match what this app wrote), so the saved " +
                        "proxy was left untouched instead of " +
                        "restoring the snapshot.",
                )
                linuxEnabledByUs = false
                clearGnomeSnapshot()
                return false
            }
            val ok = restoreGnomeSnapshot()
            if (ok) {
                linuxEnabledByUs = false
                gnomeRestorePending = false
                clearGnomeSnapshot()
            } else {
                log(
                    "SystemProxy: restoring the saved GNOME " +
                        "proxy failed; the snapshot is kept so a " +
                        "later disable() can retry.",
                )
                gnomeRestorePending = true
            }
            return ok
        }
        // No snapshot (a leftover cleaned up after a restart, from
        // before snapshots were persisted): there are no user
        // values to restore, so switch the mode off and leave the
        // host/port values standing, exactly as before snapshots
        // existed.
        val ok = gsettingsSet("org.gnome.system.proxy", "mode", "none")
        if (ok) linuxEnabledByUs = false
        return ok
    }

    // ---- GNOME snapshot persistence ----

    /** Where the GNOME snapshot survives a crash, in the data dir. */
    private val gnomeSnapshotFile: File
        get() = File(CoreBridge.workDir, "gnome-proxy-snapshot.json")

    /**
     * Persist the in-memory snapshot (with the enabled port) so
     * the next run can restore the user's values after a crash.
     * The file is owner-only (0600) even though it holds no
     * credentials — it is still the user's proxy setup. Best
     * effort: a failed write is logged and the in-memory snapshot
     * keeps working for this process.
     */
    private fun persistGnomeSnapshot() {
        val snapshot = gnomeSnapshot ?: return
        val text = buildJsonObject {
            put("mode", snapshot.mode)
            put("httpHost", snapshot.httpHost)
            put("httpPort", snapshot.httpPort)
            put("httpsHost", snapshot.httpsHost)
            put("httpsPort", snapshot.httpsPort)
            put("socksHost", snapshot.socksHost)
            put("socksPort", snapshot.socksPort)
            put("ftpHost", snapshot.ftpHost)
            put("ftpPort", snapshot.ftpPort)
            put("useSameProxy", snapshot.useSameProxy)
            put("httpEnabled", snapshot.httpEnabled)
            put("httpUseAuthentication", snapshot.httpUseAuthentication)
            gnomeEnabledPort?.let { put("enabledPort", it) }
        }.toString()
        val ok = runCatching {
            CoreBridge.workDir.mkdirs()
            val tmp = File(CoreBridge.workDir, "gnome-proxy-snapshot.json.tmp")
            if (!tmp.exists()) tmp.createNewFile()
            restrictToOwner(tmp)
            tmp.writeText(text)
            runCatching {
                Files.move(
                    tmp.toPath(), gnomeSnapshotFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.recoverCatching {
                Files.move(
                    tmp.toPath(), gnomeSnapshotFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.getOrThrow()
            restrictToOwner(gnomeSnapshotFile)
            true
        }.getOrDefault(false)
        if (!ok) {
            log(
                "SystemProxy: could not persist the GNOME proxy " +
                    "snapshot; it is kept in memory only, so a " +
                    "crash would lose the saved proxy values.",
            )
        }
    }

    /** Owner read/write only (0600); a no-op off POSIX filesystems. */
    private fun restrictToOwner(file: File) {
        runCatching {
            Files.setPosixFilePermissions(
                file.toPath(),
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                ),
            )
        }
    }

    /**
     * Resume a snapshot persisted by an earlier run into memory.
     * A file that does not parse, or whose fields fail the same
     * validation as a fresh snapshot, is unusable: it is logged
     * and deleted so it cannot block or mislead later runs.
     */
    private fun loadPersistedGnomeSnapshot() {
        if (!isLinux || gnomeSnapshot != null) return
        val file = gnomeSnapshotFile
        if (!file.exists()) return
        val loaded = runCatching {
            val values = Json.parseToJsonElement(file.readText()).jsonObject
            fun field(name: String): String? =
                values[name]?.jsonPrimitive?.contentOrNull
            fun boolField(name: String): String? =
                field(name)?.takeIf { it == "true" || it == "false" }
            fun portField(name: String): String? =
                field(name)?.takeIf { v -> v.toIntOrNull()?.let { it in 0..65535 } == true }
            val snapshot = GnomeSnapshot(
                mode = field("mode")
                    ?.takeIf { it in setOf("none", "manual", "auto") }
                    ?: return@runCatching null,
                httpHost = field("httpHost") ?: return@runCatching null,
                httpPort = portField("httpPort") ?: return@runCatching null,
                httpsHost = field("httpsHost") ?: return@runCatching null,
                httpsPort = portField("httpsPort") ?: return@runCatching null,
                socksHost = field("socksHost") ?: return@runCatching null,
                socksPort = portField("socksPort") ?: return@runCatching null,
                ftpHost = field("ftpHost") ?: return@runCatching null,
                ftpPort = portField("ftpPort") ?: return@runCatching null,
                useSameProxy = boolField("useSameProxy")
                    ?: return@runCatching null,
                httpEnabled = boolField("httpEnabled")
                    ?: return@runCatching null,
                httpUseAuthentication = boolField("httpUseAuthentication")
                    ?: return@runCatching null,
            )
            val enabledPort = values["enabledPort"]
                ?.jsonPrimitive?.intOrNull
                ?.takeIf { it in 1..65535 }
            snapshot to enabledPort
        }.getOrNull()
        if (loaded == null) {
            log(
                "SystemProxy: the persisted GNOME proxy snapshot " +
                    "was unreadable, so it was deleted; the saved " +
                    "proxy values in it could not be recovered.",
            )
            runCatching { file.delete() }
            return
        }
        gnomeSnapshot = loaded.first
        if (gnomeEnabledPort == null) gnomeEnabledPort = loaded.second
        log(
            "SystemProxy: resumed the GNOME proxy snapshot saved " +
                "by an earlier run; disconnecting will restore " +
                "the proxy values from before that run connected.",
        )
    }

    /** Drop the snapshot from memory and disk (restored or stale). */
    private fun clearGnomeSnapshot() {
        gnomeSnapshot = null
        gnomeEnabledPort = null
        val file = gnomeSnapshotFile
        if (file.exists() && !runCatching { file.delete() }.getOrDefault(false)) {
            log(
                "SystemProxy: could not delete the persisted " +
                    "GNOME proxy snapshot; it will be checked " +
                    "against the current proxy on the next run " +
                    "and dropped if it no longer matches.",
            )
        }
    }

    private fun gsettingsSet(schema: String, key: String, value: String): Boolean =
        runHelperDiscard(listOf("gsettings", "set", schema, key, value))

    /** Raw `gsettings get` output (strings come back single-quoted). */
    private fun gsettingsGet(schema: String, key: String): String? {
        val (ok, output) = runHelperCapture(
            listOf("gsettings", "get", schema, key),
        ) ?: return null
        return if (ok) output.trim() else null
    }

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
            val (ok, output) = runHelperCapture(
                listOf("networksetup", "-listallnetworkservices"),
            ) ?: return@runCatching null
            if (!ok) return@runCatching null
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
        // #37: snapshot each proxy's enabled state and server/port
        // plus the autoconfig URL/state before overwriting them,
        // once per connection. If a proxy entry cannot even be
        // read there is nothing honest to restore later, so fail
        // before writing anything; an unreadable autoconfig only
        // means it is left alone, and that is logged.
        if (macSnapshot == null) {
            val web = networksetupGetProxy(service, "-getwebproxy")
            val secure = networksetupGetProxy(service, "-getsecurewebproxy")
            val socks = networksetupGetProxy(service, "-getsocksfirewallproxy")
            if (web == null || secure == null || socks == null) {
                log(
                    "SystemProxy: could not read the current " +
                        "macOS proxy settings, so the system proxy " +
                        "was not changed.",
                )
                return false
            }
            val autoconfig = networksetupGetAutoconfig(service)
            if (autoconfig == null) {
                log(
                    "SystemProxy: the macOS autoconfig proxy " +
                        "could not be read, so it will be left " +
                        "exactly as it is.",
                )
            }
            // A leftover from a crashed run already points the web
            // proxy at our port: its true original state died with
            // that crash, so snapshot it as off (server/port kept
            // as read — restoring them switched off is harmless)
            // instead of mistaking the leftover for the user's own
            // setup. The other entries are snapshotted as read.
            val webSnapshot = if (web.enabled && isLoopbackHost(web.server) &&
                web.port == port
            ) {
                web.copy(enabled = false)
            } else {
                web
            }
            macSnapshot = MacSnapshot(service, webSnapshot, secure, socks, autoconfig)
        }
        macEnabledPort = port
        var ok = true
        // Hosts and ports first; the on-switches flip last, so
        // nothing ever sees a half-written proxy configuration.
        // An enabled autoconfig is switched off while connected —
        // otherwise it, not this app, decides where traffic goes —
        // and restored by disableMac().
        ok = networksetup("-setwebproxy", service, "127.0.0.1", port.toString()) && ok
        ok = networksetup("-setsecurewebproxy", service, "127.0.0.1", port.toString()) && ok
        ok = networksetup("-setsocksfirewallproxy", service, "127.0.0.1", port.toString()) && ok
        if (macSnapshot?.autoconfig?.enabled == true) {
            ok = networksetup("-setautoproxystate", service, "off") && ok
        }
        ok = networksetup("-setwebproxystate", service, "on") && ok
        ok = networksetup("-setsecurewebproxystate", service, "on") && ok
        ok = networksetup("-setsocksfirewallproxystate", service, "on") && ok
        if (ok) {
            macEnabledByUs = true
            macRestorePending = false
            return true
        }
        // Half-written state: put the snapshot back before
        // reporting failure, with the same snapshot fate as
        // Windows (#35).
        if (restoreMacSnapshot()) {
            macSnapshot = null
            macEnabledPort = null
        } else {
            log(
                "SystemProxy: enabling the macOS proxy failed " +
                    "and restoring the saved proxy failed too; " +
                    "the snapshot is kept so disable() can retry.",
            )
            macRestorePending = true
            macEnabledByUs = true
        }
        return false
    }

    /**
     * #18-style check for macOS: true when all three proxies still
     * hold what [enableMac] wrote — enabled, on loopback, at the
     * enabled port.
     */
    private fun macStillOurs(service: String): Boolean {
        val port = macEnabledPort ?: return false
        return listOf("-getwebproxy", "-getsecurewebproxy", "-getsocksfirewallproxy")
            .all { command ->
                val proxy = networksetupGetProxy(service, command)
                proxy != null && proxy.enabled &&
                    isLoopbackHost(proxy.server) && proxy.port == port
            }
    }

    /**
     * Write the macOS snapshot back: server/port first, then each
     * entry's on/off state, then the autoconfig URL/state. An
     * entry whose saved server is empty cannot be written back
     * through networksetup; its state is still restored and the
     * gap is logged, never invented. The autoconfig is restored
     * only when its current state is still the one this app left
     * (off, if it was switched off; the saved state otherwise) —
     * if the user changed it while connected, theirs wins and
     * that is logged. True when every attempted write succeeded.
     */
    private fun restoreMacSnapshot(): Boolean {
        val snapshot = macSnapshot ?: return false
        val service = snapshot.service
        var ok = true
        fun restore(command: String, stateCommand: String, saved: MacProxy) {
            if (saved.server.isNotEmpty() && saved.port > 0) {
                ok = networksetup(
                    command, service, saved.server, saved.port.toString(),
                ) && ok
            } else {
                log(
                    "SystemProxy: the saved macOS $command server " +
                        "was empty, so only its on/off state was " +
                        "restored.",
                )
            }
            ok = networksetup(
                stateCommand, service, if (saved.enabled) "on" else "off",
            ) && ok
        }
        restore("-setwebproxy", "-setwebproxystate", snapshot.web)
        restore("-setsecurewebproxy", "-setsecurewebproxystate", snapshot.secure)
        restore(
            "-setsocksfirewallproxy", "-setsocksfirewallproxystate", snapshot.socks,
        )
        val autoconfig = snapshot.autoconfig
        if (autoconfig != null) {
            val current = networksetupGetAutoconfig(service)
            // What enableMac left behind: off when the saved state
            // was on (it switched it off), the saved state when it
            // was already off.
            val leftByUs = if (autoconfig.enabled) false else autoconfig.enabled
            if (current != null && current.enabled != leftByUs) {
                log(
                    "SystemProxy: the macOS autoconfig proxy was " +
                        "changed while connected, so it was left " +
                        "as it is instead of restoring the snapshot.",
                )
            } else {
                if (autoconfig.url.isNotEmpty()) {
                    ok = networksetup(
                        "-setautoproxyurl", service, autoconfig.url,
                    ) && ok
                }
                ok = networksetup(
                    "-setautoproxystate", service,
                    if (autoconfig.enabled) "on" else "off",
                ) && ok
            }
        }
        return ok
    }

    private fun disableMac(): Boolean {
        val service = macNetworkService() ?: return false
        // Only switch off what is ours: enabled by this process, or
        // a web proxy still pointing at this app's port (the
        // leftover of a crashed run). A proxy the user configured
        // for something else is never touched; when nothing is ours
        // the off state already holds, which counts as success.
        val ours = macEnabledByUs || macRestorePending ||
            pointsAtAppPort(SettingsStore.mixedPort())
        if (!ours) return true
        if (macSnapshot != null) {
            // #37 + #18: restore the snapshot, but never over a
            // proxy somebody else changed while connected. A
            // pending restore skips the check: that state is our
            // own half-write, not theirs.
            if (!macRestorePending && !macStillOurs(service)) {
                log(
                    "SystemProxy: the macOS proxy was changed " +
                        "while connected (web/secure/socks no " +
                        "longer match what this app wrote), so the " +
                        "saved proxy was left untouched instead of " +
                        "restoring the snapshot.",
                )
                macEnabledByUs = false
                macSnapshot = null
                macEnabledPort = null
                return false
            }
            val ok = restoreMacSnapshot()
            if (ok) {
                macEnabledByUs = false
                macRestorePending = false
                macSnapshot = null
                macEnabledPort = null
            } else {
                log(
                    "SystemProxy: restoring the saved macOS " +
                        "proxy failed; the snapshot is kept so a " +
                        "later disable() can retry.",
                )
                macRestorePending = true
            }
            return ok
        }
        // No snapshot (a leftover cleaned up after a restart):
        // there are no user values to restore, so switch the three
        // proxies off and leave their server/port standing, exactly
        // as before snapshots existed.
        var ok = true
        ok = networksetup("-setwebproxystate", service, "off") && ok
        ok = networksetup("-setsecurewebproxystate", service, "off") && ok
        ok = networksetup("-setsocksfirewallproxystate", service, "off") && ok
        if (ok) macEnabledByUs = false
        return ok
    }

    /**
     * Parse `networksetup -getautoproxyurl`, whose lines look like
     * "URL: http://example.com/proxy.pac" and "Enabled: Yes".
     * Null when the query itself fails.
     */
    private fun networksetupGetAutoconfig(service: String): MacAutoconfig? =
        runCatching {
            val (ok, output) = runHelperCapture(
                listOf("networksetup", "-getautoproxyurl", service),
            ) ?: return@runCatching null
            if (!ok) return@runCatching null
            var enabled = false
            var url = ""
            for (line in output.lineSequence()) {
                val parts = line.split(":", limit = 2)
                if (parts.size != 2) continue
                when (parts[0].trim()) {
                    "Enabled" -> enabled = parts[1].trim() == "Yes"
                    "URL" -> url = parts[1].trim()
                }
            }
            MacAutoconfig(enabled, url)
        }.getOrNull()

    /**
     * Parse one `networksetup -get<kind>proxy` answer, whose lines
     * look like "Enabled: Yes", "Server: 127.0.0.1", "Port: 7890".
     * Null when the query itself fails.
     */
    private fun networksetupGetProxy(service: String, command: String): MacProxy? =
        runCatching {
            val (ok, output) = runHelperCapture(
                listOf("networksetup", command, service),
            ) ?: return@runCatching null
            if (!ok) return@runCatching null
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

    private fun networksetup(vararg args: String): Boolean =
        runHelperDiscard(listOf("networksetup") + args)
}
