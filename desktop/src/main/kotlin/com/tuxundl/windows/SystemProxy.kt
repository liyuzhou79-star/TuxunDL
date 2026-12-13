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
 * Linux: the desktop's own system proxy — on GNOME-family
 * desktops (see [isGnomeFamilyDesktop]) the GNOME settings
 * (`org.gnome.system.proxy`) driven through `gsettings`, on KDE
 * Plasma the `[Proxy Settings]` group of `kioslaverc` driven
 * through `kreadconfig`/`kwriteconfig`. Each backend only runs
 * on its own desktop: the GNOME schema may still answer through
 * gsettings on KDE or Xfce, but nothing there follows it, so
 * writing it would pretend the proxy was set when it was not.
 * Xfce has no native proxy settings at all (no dialog, no xfconf
 * keys anything reads), so it stays honestly unsupported and
 * [isSupported] says so. Like Windows, [enable] snapshots the
 * user's mode and every per-protocol field it overwrites first
 * (#37) and [disable] puts them back, refusing to restore over
 * a proxy somebody else changed while connected. The snapshot
 * is also persisted in the data dir, so a crashed run's snapshot
 * can still be restored after restart.
 *
 * macOS: the per-service proxy of the network service that
 * actually carries traffic (the first enabled service in service
 * order holding an IP address), driven through `networksetup`.
 * No sudo is needed for an admin account — networksetup writes
 * the user's own SystemConfiguration preferences — but a
 * non-admin account cannot change it, and then [enable] fails
 * honestly instead of pretending. [isSupported] is false when no
 * usable network service is found. [enable] snapshots each
 * proxy's enabled state and server/port plus the autoconfig
 * URL/state, the FTP proxy and auto proxy discovery (#37),
 * persists the snapshot in the data dir like GNOME, and verifies
 * the write by reading it back; [disable] restores entry by
 * entry, leaving entries somebody else changed exactly as they
 * are instead of restoring over them.
 */
object SystemProxy {

    private const val KEY =
        "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"

    private val isWindows: Boolean = Platform.isWindows
    private val isLinux: Boolean = Platform.isLinux
    private val isMac: Boolean = Platform.isMac

    /** Set by a successful GNOME [enable] in this process. */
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

    /**
     * KDE snapshot: every `kioslaverc` key [enableKde] overwrites,
     * as the raw string `kreadconfig` reported. An empty string
     * means the key was absent (or set empty — kreadconfig cannot
     * tell the two apart), and restoring deletes the key, which
     * is the state a never-configured KDE proxy is in. The PAC
     * script address and other keys this app never writes are
     * deliberately not snapshotted, like GNOME's autoconfig-url.
     * [writtenNoProxyFor] is the exception list [enableKde]
     * actually wrote (the user's own entries merged with the
     * loopback ones), kept so the changed-by-somebody-else check
     * compares against what was written, not a recomputation.
     */
    private data class KdeSnapshot(
        val proxyType: String,
        val httpProxy: String,
        val httpsProxy: String,
        val ftpProxy: String,
        val socksProxy: String,
        val noProxyFor: String,
        val writtenNoProxyFor: String,
    )

    @Volatile
    private var kdeSnapshot: KdeSnapshot? = null

    /** The port KDE [enable] wrote, for the #18-style check. */
    @Volatile
    private var kdeEnabledPort: Int? = null

    /** KDE twin of [windowsRestorePending]. */
    @Volatile
    private var kdeRestorePending = false

    /** Set by a successful KDE [enable] in this process. */
    @Volatile
    private var kdeEnabledByUs = false

    /** macOS autoconfig proxy as `-getautoproxyurl` reports it. */
    private data class MacAutoconfig(val enabled: Boolean, val url: String)

    /**
     * macOS snapshot (#37): the service, the three main proxies,
     * the autoconfig URL/state, the FTP proxy and auto proxy
     * discovery. The autoconfig is non-null — [enableMac] refuses
     * to enable over one it cannot read — while the FTP proxy and
     * discovery are null when they were unreadable and are then
     * left alone (see [enableMac] for why they differ). Also
     * persisted in the data dir, like the GNOME snapshot, so a
     * crashed run's snapshot can still be restored after restart.
     */
    private data class MacSnapshot(
        val service: String,
        val web: MacProxy,
        val secure: MacProxy,
        val socks: MacProxy,
        val autoconfig: MacAutoconfig,
        val ftp: MacProxy?,
        val autodiscovery: Boolean?,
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

    /**
     * Cached KDE probe result, same caching rule as GNOME's.
     * [kdeToolSuffix] is the config-tool generation that answered
     * ("6" for Plasma 6, "5" for Plasma 5); reads, writes and
     * deletes all use that one generation, never a mix.
     */
    @Volatile
    private var kdeAvailable: Boolean? = null

    /** When the cached KDE failure was recorded (epoch millis). */
    @Volatile
    private var kdeAvailableCheckedAt: Long = 0L

    @Volatile
    private var kdeToolSuffix: String? = null

    /** Cached macOS network service name; null until first checked. */
    @Volatile
    private var macService: String? = null

    /**
     * When the macOS service probe last ran (epoch millis). A
     * cached success stands until [enableMac] re-probes; a cached
     * failure only stands for the probe TTL, like GNOME's.
     */
    @Volatile
    private var macServiceCheckedAt: Long = 0L

    /**
     * Whether this machine's system proxy can be switched from here
     * at all: always true on Windows; on Linux only on a
     * GNOME-family desktop whose proxy schema answers through
     * gsettings, or a KDE Plasma desktop whose kreadconfig
     * answers; on macOS only when networksetup finds a usable
     * network service.
     */
    fun isSupported(): Boolean = when {
        isWindows -> true
        isLinux -> gnomeProxyAvailable() || kdeProxyAvailable()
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
        if (isLinux) {
            // Each backend only writes on its own desktop; on
            // Xfce and friends neither runs and the caller shows
            // the manual-proxy banner instead of a fake success.
            if (gnomeProxyAvailable()) return enableGnome(port)
            if (kdeProxyAvailable()) return enableKde(port)
            return false
        }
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
        if (isLinux) return disableLinux()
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
            // Both backends are checked: the leftover lives in
            // whichever desktop's settings the crashed run wrote,
            // and each check is gated by that desktop actually
            // being this session's (a stale kioslaverc on GNOME
            // is not a live leftover, and vice versa).
            return gnomePointsAtAppPort(port) ||
                kdePointsAtAppPort(port)
        }
        if (isMac) {
            // A snapshot persisted by a crashed run carries the
            // service and port that run enabled; load it so the
            // widened check below can recognise that leftover
            // after a restart, even if the network (and with it
            // the current service) has changed since.
            if (macSnapshot == null) loadPersistedMacSnapshot()
            // Candidate ports: the one passed in, the one this
            // process enabled, and the one the app last started
            // with — the user may have changed the mixed port
            // since the leftover was written, and it still points
            // at the old one. Any of web/secure/SOCKS enabled on
            // loopback at a candidate port is a leftover.
            val candidatePorts = mutableSetOf(port)
            macEnabledPort?.let { candidatePorts += it }
            lastStartedMixedPort()?.let { candidatePorts += it }
            val services = mutableListOf<String>()
            macSnapshot?.service?.let { services += it }
            macNetworkService()?.let { current ->
                if (current !in services) services += current
            }
            for (service in services) {
                for (command in listOf(
                    "-getwebproxy",
                    "-getsecurewebproxy",
                    "-getsocksfirewallproxy",
                )) {
                    val proxy = networksetupGetProxy(service, command)
                        ?: continue
                    if (proxy.enabled && isLoopbackHost(proxy.server) &&
                        proxy.port in candidatePorts
                    ) {
                        return true
                    }
                }
            }
            return false
        }
        return false
    }

    /** GNOME half of the Linux [pointsAtAppPort] check. */
    private fun gnomePointsAtAppPort(port: Int): Boolean {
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

    /**
     * Linux [disable]: clean up whichever backend holds state —
     * enabled by this process, a restore still pending, a
     * persisted snapshot, or a leftover pointing at this app's
     * port. Both are cleaned when both hold state (a snapshot
     * from a crashed run on the other desktop plus a live
     * connection here). A snapshot persisted on the other
     * desktop is left for that desktop to resume (see below).
     * When neither holds state, the current desktop's
     * backend runs its no-op success path.
     */
    private fun disableLinux(): Boolean {
        if (gnomeSnapshot == null) loadPersistedGnomeSnapshot()
        if (kdeSnapshot == null) loadPersistedKdeSnapshot()
        // A persisted snapshot from the other desktop does not
        // count as state here: its backend cannot run in this
        // session, and failing every disconnect over it would
        // punish a desktop switch. The snapshot file stays put
        // and is resumed when that desktop runs again.
        val gnomeHasState = linuxEnabledByUs || gnomeRestorePending ||
            (gnomeProxyAvailable() && (gnomeSnapshot != null ||
                gnomePointsAtAppPort(SettingsStore.mixedPort())))
        val kdeHasState = kdeEnabledByUs || kdeRestorePending ||
            (kdeProxyAvailable() && (kdeSnapshot != null ||
                kdePointsAtAppPort(SettingsStore.mixedPort())))
        if (!gnomeHasState && !kdeHasState) {
            return when {
                gnomeProxyAvailable() -> disableGnome()
                kdeProxyAvailable() -> disableKde()
                // Unsupported desktop (Xfce and friends): nothing
                // of ours was ever set, so the off state already
                // holds. False here would make every disconnect
                // on such a desktop look like a restore failure;
                // the manual-proxy path is the caller's banner,
                // not a disable() error. (disableGnome() used to
                // return false in this spot and CoreBridge
                // papered over it with an isSupported() check.)
                else -> true
            }
        }
        var ok = true
        if (gnomeHasState) ok = disableGnome() && ok
        if (kdeHasState) ok = disableKde() && ok
        return ok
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

    // ---- Linux (KDE Plasma kioslaverc) ----

    /** How long a failed KDE probe stays cached before retrying. */
    private const val KDE_PROBE_FAILURE_TTL_MS = 30_000L

    /**
     * True on a KDE Plasma session: `$XDG_CURRENT_DESKTOP` carries
     * a `kde` token (Plasma sets exactly "KDE"; some distros add
     * more), with `$XDG_SESSION_DESKTOP` ("KDE" / "plasma") as a
     * fallback for sessions that leave the first unset. GNOME
     * tokens win when both appear — [enable] checks GNOME first,
     * preserving the pre-KDE behaviour on such a session.
     */
    private fun isKdeDesktop(): Boolean {
        fun tokens(name: String): List<String> =
            System.getenv(name)?.split(':')
                ?.map { it.trim().lowercase() } ?: emptyList()
        val current = tokens("XDG_CURRENT_DESKTOP") +
            tokens("XDG_SESSION_DESKTOP")
        return current.any { it == "kde" || it == "plasma" }
    }

    /**
     * Probe: is this a KDE session whose kreadconfig answers?
     * Plasma 6 tools are tried first, then Plasma 5; the
     * generation that answers is remembered and used for every
     * read, write and delete. Same caching rule as GNOME: success
     * for the process, failure only for [KDE_PROBE_FAILURE_TTL_MS].
     */
    private fun kdeProxyAvailable(): Boolean {
        val cached = kdeAvailable
        if (cached == true) return true
        if (cached == false &&
            System.currentTimeMillis() - kdeAvailableCheckedAt <
            KDE_PROBE_FAILURE_TTL_MS
        ) {
            return false
        }
        var suffix: String? = null
        if (isKdeDesktop()) {
            for (candidate in listOf("6", "5")) {
                val (success, _) = runHelperCapture(
                    listOf(
                        "kreadconfig$candidate", "--file", "kioslaverc",
                        "--group", "Proxy Settings", "--key", "ProxyType",
                    ),
                ) ?: continue
                if (success) {
                    suffix = candidate
                    break
                }
            }
        }
        kdeToolSuffix = suffix
        kdeAvailable = suffix != null
        kdeAvailableCheckedAt = System.currentTimeMillis()
        return suffix != null
    }

    /**
     * One `kioslaverc` value; null when the read itself failed.
     * A key that was never set reads back as "" with a successful
     * exit — that is a real answer ("absent"), kept distinct from
     * a failed read so a snapshot never mistakes one for the
     * other.
     */
    private fun kdeGet(key: String): String? {
        val suffix = kdeToolSuffix ?: return null
        val (ok, output) = runHelperCapture(
            listOf(
                "kreadconfig$suffix", "--file", "kioslaverc",
                "--group", "Proxy Settings", "--key", key,
            ),
        ) ?: return null
        return if (ok) output.trim() else null
    }

    private fun kdeSet(key: String, value: String): Boolean {
        val suffix = kdeToolSuffix ?: return false
        return runHelperDiscard(
            listOf(
                "kwriteconfig$suffix", "--file", "kioslaverc",
                "--group", "Proxy Settings", "--key", key, value,
            ),
        )
    }

    /** Delete one key, back to the never-set state. */
    private fun kdeDelete(key: String): Boolean {
        val suffix = kdeToolSuffix ?: return false
        return runHelperDiscard(
            listOf(
                "kwriteconfig$suffix", "--file", "kioslaverc",
                "--group", "Proxy Settings", "--key", key, "--delete",
            ),
        )
    }

    /**
     * Tell running KDE programs the proxy config changed, so KIO
     * slaves re-read kioslaverc instead of serving the old proxy
     * until restart. Best effort: a missing dbus-send or a bus
     * that does not answer never fails the switch itself — the
     * config on disk is already correct for anything that reads
     * it fresh.
     */
    private fun kdeNotifyProxyChanged() {
        runHelperDiscard(
            listOf(
                "dbus-send", "--type=signal", "/KIO/Scheduler",
                "org.kde.KIO.Scheduler.reparseSlaveConfiguration",
                "string:",
            ),
        )
        val suffix = kdeToolSuffix ?: return
        runHelperDiscard(
            listOf(
                "dbus-send", "--type=signal",
                "--dest=org.kde.kded$suffix", "/kded",
                "org.kde.kded$suffix.reloadConfiguration",
            ),
        )
    }

    /**
     * The loopback port a KDE proxy URL points at, or null when
     * the value is not a loopback proxy URL at all. Values look
     * like `http://127.0.0.1:7890` / `socks://localhost:7890`;
     * scheme, userinfo and any trailing path are stripped before
     * the host/port split, mirroring [serverPointsAtPort].
     */
    private fun kdeLoopbackPort(value: String): Int? {
        var rest = value.trim()
        val scheme = rest.indexOf("://")
        if (scheme >= 0) rest = rest.substring(scheme + 3)
        rest = rest.substringBefore('/')
        val at = rest.lastIndexOf('@')
        if (at >= 0) rest = rest.substring(at + 1)
        val colon = rest.lastIndexOf(':')
        if (colon <= 0) return null
        val host = rest.substring(0, colon).trim()
        if (!isLoopbackHost(host)) return null
        return rest.substring(colon + 1).trim().toIntOrNull()
    }

    /** KDE half of the Linux [pointsAtAppPort] check. */
    private fun kdePointsAtAppPort(port: Int): Boolean {
        if (!kdeProxyAvailable()) return false
        // A snapshot persisted by a crashed run carries the port
        // that run enabled; load it so the widened check below
        // can recognise that leftover after a restart.
        if (kdeSnapshot == null) loadPersistedKdeSnapshot()
        // Only manual mode (ProxyType 1) is a live proxy; a PAC
        // or environment-variable setup pointing at our port in
        // its stored fields is not ours to clean up.
        if (kdeGet("ProxyType") != "1") return false
        val currentPort = kdeGet("httpProxy")
            ?.let { kdeLoopbackPort(it) } ?: return false
        if (currentPort == port) return true
        // Same widening as GNOME (#17): the port this process
        // enabled, and with no snapshot the port the app last
        // started with.
        if (currentPort == kdeEnabledPort) return true
        if (kdeSnapshot == null &&
            currentPort == lastStartedMixedPort()
        ) {
            return true
        }
        return false
    }

    /**
     * Read every key [enableKde] is about to overwrite. Null —
     * aborting the enable, the macOS rule — when any read fails:
     * a snapshot with holes cannot be restored honestly. When the
     * current config is already a leftover of ours pointing at
     * [port], the snapshot records "proxy was off" (every key
     * absent) instead of mistaking the leftover for the user's
     * setup, exactly like [readGnomeSnapshot]. The written
     * NoProxyFor merges the user's own exceptions with the
     * loopback ones, so intranet exceptions keep working while
     * connected — the KDE twin of GNOME's untouched ignore-hosts.
     */
    private fun readKdeSnapshot(port: Int): KdeSnapshot? {
        val proxyType = kdeGet("ProxyType") ?: return null
        val httpProxy = kdeGet("httpProxy") ?: return null
        val httpsProxy = kdeGet("httpsProxy") ?: return null
        val ftpProxy = kdeGet("ftpProxy") ?: return null
        val socksProxy = kdeGet("socksProxy") ?: return null
        val noProxyFor = kdeGet("NoProxyFor") ?: return null
        // Strict single-port test, not the widened
        // pointsAtAppPort(): only the port about to be enabled
        // counts as our leftover.
        val leftover = proxyType == "1" &&
            kdeLoopbackPort(httpProxy) == port
        if (leftover) {
            return KdeSnapshot(
                proxyType = "", httpProxy = "", httpsProxy = "",
                ftpProxy = "", socksProxy = "", noProxyFor = "",
                writtenNoProxyFor = "localhost,127.0.0.1,::1",
            )
        }
        val exceptions = noProxyFor.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        for (loopback in listOf("localhost", "127.0.0.1", "::1")) {
            if (exceptions.none { it.equals(loopback, ignoreCase = true) }) {
                exceptions += loopback
            }
        }
        return KdeSnapshot(
            proxyType = proxyType,
            httpProxy = httpProxy,
            httpsProxy = httpsProxy,
            ftpProxy = ftpProxy,
            socksProxy = socksProxy,
            noProxyFor = noProxyFor,
            writtenNoProxyFor = exceptions.joinToString(","),
        )
    }

    private fun enableKde(port: Int): Boolean {
        if (!kdeProxyAvailable()) return false
        // Snapshot once per connection, resuming a crashed run's
        // persisted snapshot as-is — the same contract as
        // enableGnome.
        if (kdeSnapshot == null) loadPersistedKdeSnapshot()
        if (kdeSnapshot == null) {
            val snapshot = readKdeSnapshot(port)
            if (snapshot == null) {
                log(
                    "SystemProxy: could not read the current " +
                        "KDE proxy settings, so the system " +
                        "proxy was not changed.",
                )
                return false
            }
            kdeSnapshot = snapshot
        }
        kdeEnabledPort = port
        // Persist before overwriting anything, so even a crash
        // midway through the writes below leaves a snapshot the
        // next run can restore from.
        persistKdeSnapshot()
        val httpUrl = "http://127.0.0.1:$port"
        var ok = true
        // Addresses first; ProxyType flips to manual (1) last, so
        // nothing ever sees a half-written manual configuration.
        ok = kdeSet("httpProxy", httpUrl) && ok
        ok = kdeSet("httpsProxy", httpUrl) && ok
        ok = kdeSet("ftpProxy", httpUrl) && ok
        ok = kdeSet("socksProxy", "socks://127.0.0.1:$port") && ok
        ok = kdeSet(
            "NoProxyFor", kdeSnapshot!!.writtenNoProxyFor,
        ) && ok
        ok = kdeSet("ProxyType", "1") && ok
        if (ok) {
            kdeEnabledByUs = true
            kdeRestorePending = false
            kdeNotifyProxyChanged()
            return true
        }
        // Half-written state: put the snapshot back before
        // reporting failure, with the same snapshot fate as
        // GNOME (#35).
        if (restoreKdeSnapshot()) {
            clearKdeSnapshot()
            kdeNotifyProxyChanged()
        } else {
            log(
                "SystemProxy: enabling the KDE proxy failed " +
                    "and restoring the saved proxy failed too; " +
                    "the snapshot is kept so disable() can retry.",
            )
            kdeRestorePending = true
            kdeEnabledByUs = true
        }
        return false
    }

    /**
     * #18-style check for KDE: true when the settings still hold
     * exactly what [enableKde] wrote — ProxyType manual, every
     * protocol URL on loopback at the enabled port, NoProxyFor
     * equal to the merged list that was written. URLs are
     * compared parsed, not as strings, so a harmless rewrite of
     * the same address by the settings module does not read as
     * somebody else's change. Anything unreadable means the
     * config is no longer provably ours.
     */
    private fun kdeStillOurs(): Boolean {
        val port = kdeEnabledPort ?: return false
        val snapshot = kdeSnapshot ?: return false
        if (kdeGet("ProxyType") != "1") return false
        for (key in listOf("httpProxy", "httpsProxy", "ftpProxy", "socksProxy")) {
            val value = kdeGet(key) ?: return false
            if (kdeLoopbackPort(value) != port) return false
        }
        if (kdeGet("NoProxyFor") != snapshot.writtenNoProxyFor) {
            return false
        }
        return true
    }

    /** Write one snapshotted key back; empty means delete it. */
    private fun kdeRestoreKey(key: String, saved: String): Boolean =
        if (saved.isEmpty()) kdeDelete(key) else kdeSet(key, saved)

    /**
     * Write the KDE snapshot back: addresses and exceptions
     * first, ProxyType last, so nothing sees a half-restored
     * manual configuration. True when every write succeeded.
     */
    private fun restoreKdeSnapshot(): Boolean {
        val snapshot = kdeSnapshot ?: return false
        var ok = true
        ok = kdeRestoreKey("httpProxy", snapshot.httpProxy) && ok
        ok = kdeRestoreKey("httpsProxy", snapshot.httpsProxy) && ok
        ok = kdeRestoreKey("ftpProxy", snapshot.ftpProxy) && ok
        ok = kdeRestoreKey("socksProxy", snapshot.socksProxy) && ok
        ok = kdeRestoreKey("NoProxyFor", snapshot.noProxyFor) && ok
        ok = kdeRestoreKey("ProxyType", snapshot.proxyType) && ok
        return ok
    }

    private fun disableKde(): Boolean {
        if (!kdeProxyAvailable()) return false
        // A snapshot persisted by a crashed run is resumed here,
        // so cleanup after a restart restores the user's own
        // values instead of just switching the mode off.
        if (kdeSnapshot == null) loadPersistedKdeSnapshot()
        // Only switch off what is ours: enabled by this process,
        // or a manual config still pointing at this app's port
        // (the leftover of a crashed run). A proxy the user
        // configured for something else is never touched; when
        // nothing is ours the off state already holds, which
        // counts as success.
        val ours = kdeEnabledByUs || kdeRestorePending ||
            kdePointsAtAppPort(SettingsStore.mixedPort())
        if (!ours) {
            if (kdeSnapshot != null && !kdeEnabledByUs) {
                // A resumed snapshot whose proxy no longer points
                // at this app: the user already dealt with the
                // leftover by hand, so the snapshot is stale.
                log(
                    "SystemProxy: the saved KDE proxy snapshot " +
                        "no longer matches the current proxy, so " +
                        "it was dropped without changing anything.",
                )
                clearKdeSnapshot()
            }
            return true
        }
        if (kdeSnapshot != null) {
            // Restore the snapshot, but never over a proxy
            // somebody else changed while connected (#18). A
            // pending restore skips the check: that state is our
            // own half-write, not theirs.
            if (!kdeRestorePending && !kdeStillOurs()) {
                log(
                    "SystemProxy: the KDE proxy was changed " +
                        "while connected (the settings no longer " +
                        "match what this app wrote), so the saved " +
                        "proxy was left untouched instead of " +
                        "restoring the snapshot.",
                )
                kdeEnabledByUs = false
                clearKdeSnapshot()
                return false
            }
            val ok = restoreKdeSnapshot()
            if (ok) {
                kdeEnabledByUs = false
                kdeRestorePending = false
                clearKdeSnapshot()
                kdeNotifyProxyChanged()
            } else {
                log(
                    "SystemProxy: restoring the saved KDE " +
                        "proxy failed; the snapshot is kept so a " +
                        "later disable() can retry.",
                )
                kdeRestorePending = true
            }
            return ok
        }
        // No snapshot (a leftover with no persisted values to
        // restore): switch the mode off and leave the address
        // values standing, exactly as the GNOME path does.
        val ok = kdeSet("ProxyType", "0")
        if (ok) {
            kdeEnabledByUs = false
            kdeNotifyProxyChanged()
        }
        return ok
    }

    // ---- KDE snapshot persistence ----

    /** Where the KDE snapshot survives a crash, in the data dir. */
    private val kdeSnapshotFile: File
        get() = File(CoreBridge.workDir, "kde-proxy-snapshot.json")

    /**
     * Persist the in-memory snapshot (with the enabled port) so
     * the next run can restore the user's values after a crash.
     * Owner-only file, atomic move, best effort — the same
     * contract as [persistGnomeSnapshot].
     */
    private fun persistKdeSnapshot() {
        val snapshot = kdeSnapshot ?: return
        val text = buildJsonObject {
            put("proxyType", snapshot.proxyType)
            put("httpProxy", snapshot.httpProxy)
            put("httpsProxy", snapshot.httpsProxy)
            put("ftpProxy", snapshot.ftpProxy)
            put("socksProxy", snapshot.socksProxy)
            put("noProxyFor", snapshot.noProxyFor)
            put("writtenNoProxyFor", snapshot.writtenNoProxyFor)
            kdeEnabledPort?.let { put("enabledPort", it) }
        }.toString()
        val ok = runCatching {
            CoreBridge.workDir.mkdirs()
            val tmp = File(CoreBridge.workDir, "kde-proxy-snapshot.json.tmp")
            if (!tmp.exists()) tmp.createNewFile()
            restrictToOwner(tmp)
            tmp.writeText(text)
            runCatching {
                Files.move(
                    tmp.toPath(), kdeSnapshotFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.recoverCatching {
                Files.move(
                    tmp.toPath(), kdeSnapshotFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.getOrThrow()
            restrictToOwner(kdeSnapshotFile)
            true
        }.getOrDefault(false)
        if (!ok) {
            log(
                "SystemProxy: could not persist the KDE proxy " +
                    "snapshot; it is kept in memory only, so a " +
                    "crash would lose the saved proxy values.",
            )
        }
    }

    /**
     * Resume a snapshot persisted by an earlier run into memory.
     * A file that does not parse, or whose ProxyType is not a
     * value KDE itself writes, is unusable: logged and deleted
     * so it cannot block or mislead later runs.
     */
    private fun loadPersistedKdeSnapshot() {
        if (!isLinux || kdeSnapshot != null) return
        val file = kdeSnapshotFile
        if (!file.exists()) return
        val loaded = runCatching {
            val values = Json.parseToJsonElement(file.readText()).jsonObject
            fun field(name: String): String? =
                values[name]?.jsonPrimitive?.contentOrNull
            val snapshot = KdeSnapshot(
                proxyType = field("proxyType")
                    ?.takeIf { it in setOf("", "0", "1", "2", "3", "4") }
                    ?: return@runCatching null,
                httpProxy = field("httpProxy") ?: return@runCatching null,
                httpsProxy = field("httpsProxy") ?: return@runCatching null,
                ftpProxy = field("ftpProxy") ?: return@runCatching null,
                socksProxy = field("socksProxy") ?: return@runCatching null,
                noProxyFor = field("noProxyFor") ?: return@runCatching null,
                writtenNoProxyFor = field("writtenNoProxyFor")
                    ?: return@runCatching null,
            )
            val enabledPort = values["enabledPort"]
                ?.jsonPrimitive?.intOrNull
                ?.takeIf { it in 1..65535 }
            snapshot to enabledPort
        }.getOrNull()
        if (loaded == null) {
            log(
                "SystemProxy: the persisted KDE proxy snapshot " +
                    "was unreadable, so it was deleted; the saved " +
                    "proxy values in it could not be recovered.",
            )
            runCatching { file.delete() }
            return
        }
        kdeSnapshot = loaded.first
        if (kdeEnabledPort == null) kdeEnabledPort = loaded.second
        log(
            "SystemProxy: resumed the KDE proxy snapshot saved " +
                "by an earlier run; disconnecting will restore " +
                "the proxy values from before that run connected.",
        )
    }

    /** Drop the snapshot from memory and disk (restored or stale). */
    private fun clearKdeSnapshot() {
        kdeSnapshot = null
        kdeEnabledPort = null
        val file = kdeSnapshotFile
        if (file.exists() && !runCatching { file.delete() }.getOrDefault(false)) {
            log(
                "SystemProxy: could not delete the persisted " +
                    "KDE proxy snapshot; it will be checked " +
                    "against the current proxy on the next run " +
                    "and dropped if it no longer matches.",
            )
        }
    }

    // ---- macOS (networksetup) ----

    /** Absolute path: never resolve networksetup through PATH. */
    private const val NETWORKSETUP = "/usr/sbin/networksetup"

    /** How long a failed macOS service probe stays cached. */
    private const val MAC_PROBE_FAILURE_TTL_MS = 30_000L

    /**
     * One proxy entry as `networksetup -get<kind>proxy` reports
     * it. [authenticated] is only the on/off switch of the
     * "Authenticated Proxy Enabled" line; the credentials
     * themselves are never read or stored, exactly like the GNOME
     * authentication switch.
     */
    private data class MacProxy(
        val enabled: Boolean,
        val server: String,
        val port: Int,
        val authenticated: Boolean = false,
    )

    /**
     * Outcome of [restoreMacSnapshot]: [ok] is true only when
     * every entry ended up restored (or already held the saved
     * values); [retainSnapshot] says the snapshot must be kept
     * for a retry because an entry could not be read or written.
     * An entry somebody else changed makes [ok] false but does
     * not retain the snapshot — their values win for good, while
     * the entries that were still ours were restored around it.
     */
    private data class MacRestoreResult(
        val ok: Boolean,
        val retainSnapshot: Boolean,
    )

    /** One proxy entry's restore decision, made before any write. */
    private data class MacProxyRestoreItem(
        val name: String,
        val setCommand: String,
        val stateCommand: String,
        val saved: MacProxy,
        val restore: Boolean,
    )

    /**
     * Enabled network services in
     * `networksetup -listnetworkserviceorder` order — the order
     * macOS itself prefers them in. The first output line is the
     * asterisk legend and is skipped by position, never matched
     * by its (localisable) text. Service lines look like
     * "(1) Wi-Fi" followed by a "(Hardware Port: ..., Device:
     * ...)" line; a disabled service carries an asterisk marker
     * and is skipped. Null when the query fails or names no
     * enabled service.
     */
    private fun macNetworkServiceList(): List<String>? = runCatching {
        val (ok, output) = runHelperCapture(
            listOf(NETWORKSETUP, "-listnetworkserviceorder"),
        ) ?: return@runCatching null
        if (!ok) return@runCatching null
        val serviceLine = Regex("""^\s*(\*)?\s*\((\d+|\*)\)\s+(.+?)\s*$""")
        val services = output.lineSequence()
            .drop(1)
            .mapNotNull { line ->
                val match = serviceLine.matchEntire(line)
                    ?: return@mapNotNull null
                val disabled = match.groupValues[1] == "*" ||
                    match.groupValues[2] == "*" ||
                    match.groupValues[3].startsWith("*")
                if (disabled) {
                    null
                } else {
                    match.groupValues[3].trim().takeIf { it.isNotEmpty() }
                }
            }
            .toList()
        services.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * True when `networksetup -getinfo` shows the service holding
     * an IPv4 address — the sign it is the interface traffic
     * actually leaves through. "IP address: none" (or no such
     * line) means the service is enabled but not connected.
     */
    private fun macServiceHasIp(service: String): Boolean = runCatching {
        val (ok, output) = runHelperCapture(
            listOf(NETWORKSETUP, "-getinfo", service),
        ) ?: return@runCatching false
        if (!ok) return@runCatching false
        output.lineSequence().any { line ->
            val parts = line.split(":", limit = 2)
            parts.size == 2 && parts[0].trim() == "IP address" &&
                parts[1].trim().let { address ->
                    address.isNotEmpty() &&
                        !address.equals("none", ignoreCase = true) &&
                        address != "(null)"
                }
        }
    }.getOrDefault(false)

    /**
     * The network service whose proxy this app manages: the first
     * enabled service in service order that actually holds an IP
     * address, so a wired/dock/USB connection is proxied instead
     * of an idle Wi-Fi service; when none holds an address, the
     * first enabled service. A success is cached; a failure only
     * for [MAC_PROBE_FAILURE_TTL_MS] (the GNOME probe pattern),
     * so a transient networksetup failure does not disable the
     * proxy until restart. [enableMac] passes [forceRefresh] so
     * the choice is re-probed against the live service list and
     * addresses before every fresh connection — a cached service
     * that was removed, or that no longer carries the traffic,
     * is never written to blind.
     */
    private fun macNetworkService(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) {
            macService?.let { return it }
            if (macServiceCheckedAt != 0L &&
                System.currentTimeMillis() - macServiceCheckedAt <
                MAC_PROBE_FAILURE_TTL_MS
            ) {
                return null
            }
        }
        val services = macNetworkServiceList()
        val chosen = services?.let { list ->
            list.firstOrNull { service -> macServiceHasIp(service) }
                ?: list.firstOrNull()
        }
        macService = chosen
        macServiceCheckedAt = System.currentTimeMillis()
        return chosen
    }

    private fun enableMac(port: Int): Boolean {
        // A snapshot persisted by a crashed run is resumed as-is:
        // it still holds the user's true values, which a fresh
        // snapshot of the leftover could never recover.
        if (macSnapshot == null) loadPersistedMacSnapshot()
        var service: String? = null
        val resumed = macSnapshot
        if (resumed != null) {
            // The snapshot's service is the one to write to, but
            // only while it still exists; writing to a removed
            // service would fail halfway and strand the snapshot.
            val services = macNetworkServiceList()
            if (services == null) {
                log(
                    "SystemProxy: could not list the macOS " +
                        "network services, so the system proxy " +
                        "was not changed.",
                )
                return false
            }
            if (resumed.service !in services) {
                // The service the snapshot belongs to is gone
                // (removed, or its adapter unplugged): its proxy
                // settings went with it, so there is nothing to
                // restore into and keeping the snapshot would
                // block every later enable. Drop it and fall
                // through to a fresh probe and snapshot.
                log(
                    "SystemProxy: the saved macOS network " +
                        "service '${resumed.service}' no longer " +
                        "exists, so its proxy snapshot was " +
                        "dropped and the current service will " +
                        "be snapshotted afresh.",
                )
                clearMacSnapshot()
            } else {
                service = resumed.service
            }
        }
        if (service == null) {
            val chosen = macNetworkService(forceRefresh = true)
                ?: return false
            // #37: snapshot each proxy's enabled state and
            // server/port, the autoconfig URL/state, the FTP
            // proxy and auto proxy discovery before overwriting
            // anything, once per connection. The three main
            // proxies and the autoconfig must all be readable: an
            // explicit autoconfig (PAC) can keep deciding where
            // traffic goes even with manual proxies set, so
            // enabling blind over an unreadable one could report
            // "connected" while traffic follows the PAC. The FTP
            // proxy (FTP-scheme traffic only) and auto proxy
            // discovery (a fallback that only supplies a PAC
            // when none is configured) cannot silently reroute
            // the general traffic this switch manages, so an
            // unreadable one is logged, snapshotted as null and
            // left alone instead of blocking the whole enable;
            // restoring skips null entries.
            val web = networksetupGetProxy(chosen, "-getwebproxy")
            val secure = networksetupGetProxy(chosen, "-getsecurewebproxy")
            val socks = networksetupGetProxy(
                chosen,
                "-getsocksfirewallproxy",
            )
            val autoconfig = networksetupGetAutoconfig(chosen)
            if (web == null || secure == null || socks == null ||
                autoconfig == null
            ) {
                log(
                    "SystemProxy: could not read the current " +
                        "macOS proxy settings, so the system proxy " +
                        "was not changed.",
                )
                return false
            }
            val ftp = networksetupGetProxy(chosen, "-getftpproxy")
            if (ftp == null) {
                log(
                    "SystemProxy: the macOS FTP proxy could not " +
                        "be read, so it will be left exactly as " +
                        "it is while connected.",
                )
            }
            val autodiscovery = networksetupGetAutodiscovery(chosen)
            if (autodiscovery == null) {
                log(
                    "SystemProxy: macOS auto proxy discovery " +
                        "could not be read, so it will be left " +
                        "exactly as it is while connected.",
                )
            }
            // A leftover from a crashed run may already point any
            // of the three proxies at this app — the port about
            // to be enabled, the port this process enabled
            // before, or the port the app last started with. Its
            // true original state died with that crash, so each
            // such entry is snapshotted as off (server/port kept
            // as read — restoring them switched off is harmless)
            // instead of mistaking the leftover for the user's
            // own setup and "restoring" a dead proxy on
            // disconnect. The autoconfig cannot be faked the
            // same way: this app only ever switches it off and
            // never writes its URL, so "off with a loopback URL"
            // is indistinguishable from a PAC the user turned
            // off themselves, and faking it on would resurrect
            // their PAC. A crashed run's autoconfig state is
            // recovered from the persisted snapshot instead.
            val candidatePorts = mutableSetOf(port)
            macEnabledPort?.let { candidatePorts += it }
            lastStartedMixedPort()?.let { candidatePorts += it }
            fun fakeResidual(proxy: MacProxy): MacProxy =
                if (proxy.enabled && isLoopbackHost(proxy.server) &&
                    proxy.port in candidatePorts
                ) {
                    proxy.copy(enabled = false, authenticated = false)
                } else {
                    proxy
                }
            macSnapshot = MacSnapshot(
                service = chosen,
                web = fakeResidual(web),
                secure = fakeResidual(secure),
                socks = fakeResidual(socks),
                autoconfig = autoconfig,
                ftp = ftp,
                autodiscovery = autodiscovery,
            )
            service = chosen
        }
        val activeService = service
        val activeSnapshot = macSnapshot ?: return false
        macEnabledPort = port
        // Persist before overwriting anything, so even a crash
        // midway through the writes below leaves a snapshot the
        // next run can restore from.
        persistMacSnapshot()
        var ok = true
        // Switches off first, then servers/ports, then the
        // switches back on: nothing ever sees a half-written
        // proxy configuration pointing at a stale server. An
        // enabled autoconfig, FTP proxy and auto proxy discovery
        // are switched off while connected — otherwise they, not
        // this app, decide where (some) traffic goes — and
        // restored by disableMac().
        ok = networksetup(
            "-setwebproxystate", activeService, "off",
        ) && ok
        ok = networksetup(
            "-setsecurewebproxystate", activeService, "off",
        ) && ok
        ok = networksetup(
            "-setsocksfirewallproxystate", activeService, "off",
        ) && ok
        if (activeSnapshot.autoconfig.enabled) {
            ok = networksetup(
                "-setautoproxystate", activeService, "off",
            ) && ok
        }
        if (activeSnapshot.ftp?.enabled == true) {
            ok = networksetup(
                "-setftpproxystate", activeService, "off",
            ) && ok
        }
        if (activeSnapshot.autodiscovery == true) {
            ok = networksetup(
                "-setproxyautodiscovery", activeService, "off",
            ) && ok
        }
        ok = networksetup(
            "-setwebproxy", activeService, "127.0.0.1", port.toString(),
        ) && ok
        ok = networksetup(
            "-setsecurewebproxy", activeService, "127.0.0.1",
            port.toString(),
        ) && ok
        ok = networksetup(
            "-setsocksfirewallproxy", activeService, "127.0.0.1",
            port.toString(),
        ) && ok
        ok = networksetup(
            "-setwebproxystate", activeService, "on",
        ) && ok
        ok = networksetup(
            "-setsecurewebproxystate", activeService, "on",
        ) && ok
        ok = networksetup(
            "-setsocksfirewallproxystate", activeService, "on",
        ) && ok
        if (ok && !macVerifyEnabled(activeService, port)) {
            // networksetup reported success but the read-back
            // does not hold what was written (a non-admin account
            // can fail this way): treat it as a failed enable
            // and roll back rather than reporting "connected"
            // over a proxy that is not actually set.
            log(
                "SystemProxy: enabling the macOS proxy did not " +
                    "take effect (the read-back does not show " +
                    "all three proxies enabled on loopback at " +
                    "the enabled port), so it is being rolled " +
                    "back.",
            )
            ok = false
        }
        if (ok) {
            macEnabledByUs = true
            macRestorePending = false
            return true
        }
        // Half-written state: put the snapshot back before
        // reporting failure, with the same snapshot fate as
        // Windows (#35) — a restore that finished (even if it
        // had to leave an entry somebody else changed) drops
        // the snapshot so a retry re-snapshots; a restore that
        // could not read or write an entry keeps it for
        // disable() to retry and says so in the log.
        val rollback = restoreMacSnapshot(force = true)
        if (!rollback.retainSnapshot) {
            clearMacSnapshot()
            macEnabledByUs = false
            macRestorePending = false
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
     * Read-back check after [enableMac]: true when all three
     * proxies hold what was written — enabled, on loopback, at
     * [port].
     */
    private fun macVerifyEnabled(service: String, port: Int): Boolean =
        listOf("-getwebproxy", "-getsecurewebproxy", "-getsocksfirewallproxy")
            .all { command ->
                val proxy = networksetupGetProxy(service, command)
                proxy != null && proxy.enabled &&
                    isLoopbackHost(proxy.server) && proxy.port == port
            }

    /**
     * True when some part of the current configuration still
     * holds the state [enableMac] left behind — one of the three
     * proxies pointing at this app, or an autoconfig / FTP /
     * discovery switch still off that the snapshot remembers as
     * on. Used to tell a resumed snapshot that still has
     * something to restore from a stale one the user already
     * dealt with by hand. An unreadable entry counts as still
     * ours: dropping the snapshot on a transient read failure
     * would lose the saved values for good.
     */
    private fun macSnapshotStillOurs(snapshot: MacSnapshot): Boolean {
        val service = snapshot.service
        val candidatePorts = mutableSetOf<Int>()
        macEnabledPort?.let { candidatePorts += it }
        candidatePorts += SettingsStore.mixedPort()
        lastStartedMixedPort()?.let { candidatePorts += it }
        for (command in listOf(
            "-getwebproxy",
            "-getsecurewebproxy",
            "-getsocksfirewallproxy",
        )) {
            val proxy = networksetupGetProxy(service, command)
                ?: return true
            if (proxy.enabled && isLoopbackHost(proxy.server) &&
                proxy.port in candidatePorts
            ) {
                return true
            }
        }
        if (snapshot.autoconfig.enabled) {
            val current = networksetupGetAutoconfig(service)
                ?: return true
            if (!current.enabled &&
                current.url == snapshot.autoconfig.url
            ) {
                return true
            }
        }
        val ftp = snapshot.ftp
        if (ftp != null && ftp.enabled) {
            val current = networksetupGetProxy(service, "-getftpproxy")
                ?: return true
            if (!current.enabled && current.server == ftp.server &&
                current.port == ftp.port
            ) {
                return true
            }
        }
        if (snapshot.autodiscovery == true) {
            val current = networksetupGetAutodiscovery(service)
                ?: return true
            if (!current) return true
        }
        return false
    }

    /**
     * Write the macOS snapshot back, entry by entry (#37 + #18):
     * an entry still holding what [enableMac] left is restored,
     * an entry already holding the saved values needs nothing,
     * and an entry somebody else changed while connected is left
     * exactly as it is and logged — never restored over, and
     * never a reason to abandon the other entries. The
     * autoconfig is compared by URL as well as state: a changed
     * URL is theirs and is not overwritten. An entry that cannot
     * be read keeps the snapshot for a retry (unless [force] —
     * the enable rollback / pending-restore path, where the
     * half-written state is ours and restoring blind beats
     * leaving it). Writes go switches-off first, then
     * servers/ports, then each entry's target state, so nothing
     * sees a half-restored configuration switched on.
     *
     * An entry whose saved server is empty (or port not
     * positive) is cleared with `-set<kind>proxy service "" 0`;
     * whether networksetup accepts that spelling is unverified
     * on real hardware, so a refusal is logged and reported as
     * failure, never as success — but it does not pin the
     * snapshot forever, since retrying the same refused command
     * cannot succeed and the entry's switch is already restored.
     * An entry saved with authenticated proxy on gets its
     * server/port written back without credentials (they were
     * never read, so they cannot be written); the authentication
     * switch itself therefore stays off and that is logged for
     * the user to re-enable — writing the server back still
     * beats leaving the entry switched on at this app's dead
     * loopback port. The exact authenticated semantics of
     * networksetup remain to be verified on a real Mac.
     */
    private fun restoreMacSnapshot(force: Boolean): MacRestoreResult {
        val snapshot = macSnapshot
            ?: return MacRestoreResult(ok = false, retainSnapshot = false)
        val service = snapshot.service
        var ok = true
        var retain = false

        fun write(vararg args: String): Boolean {
            val success = networksetup(*args)
            if (!success) retain = true
            return success
        }

        fun decideProxy(
            name: String,
            getCommand: String,
            setCommand: String,
            stateCommand: String,
            saved: MacProxy,
            isOurs: (MacProxy) -> Boolean,
        ): MacProxyRestoreItem {
            val current = networksetupGetProxy(service, getCommand)
            var restore = false
            if (current == null) {
                if (force) {
                    log(
                        "SystemProxy: the macOS $name proxy " +
                            "could not be read during restore; " +
                            "the saved values are being written " +
                            "back anyway.",
                    )
                    restore = true
                } else {
                    log(
                        "SystemProxy: the macOS $name proxy " +
                            "could not be read, so it was not " +
                            "restored and the snapshot is kept " +
                            "for a later retry.",
                    )
                    ok = false
                    retain = true
                }
            } else if (current == saved) {
                restore = false
            } else if (force || isOurs(current)) {
                restore = true
            } else {
                log(
                    "SystemProxy: the macOS $name proxy was " +
                        "changed while connected, so it was left " +
                        "as it is instead of restoring the " +
                        "snapshot over it.",
                )
                ok = false
            }
            return MacProxyRestoreItem(
                name = name,
                setCommand = setCommand,
                stateCommand = stateCommand,
                saved = saved,
                restore = restore,
            )
        }

        fun mainProxyIsOurs(saved: MacProxy): (MacProxy) -> Boolean =
            { current ->
                val enabledPort = macEnabledPort
                // Still what enableMac wrote (on or already
                // switched off by a partial restore), or already
                // carrying the saved server/port with only the
                // switch left to finish.
                (enabledPort != null && isLoopbackHost(current.server) &&
                    current.port == enabledPort) ||
                    (current.server == saved.server &&
                        current.port == saved.port)
            }

        val items = mutableListOf<MacProxyRestoreItem>()
        items += decideProxy(
            name = "web",
            getCommand = "-getwebproxy",
            setCommand = "-setwebproxy",
            stateCommand = "-setwebproxystate",
            saved = snapshot.web,
            isOurs = mainProxyIsOurs(snapshot.web),
        )
        items += decideProxy(
            name = "secure web",
            getCommand = "-getsecurewebproxy",
            setCommand = "-setsecurewebproxy",
            stateCommand = "-setsecurewebproxystate",
            saved = snapshot.secure,
            isOurs = mainProxyIsOurs(snapshot.secure),
        )
        items += decideProxy(
            name = "SOCKS",
            getCommand = "-getsocksfirewallproxy",
            setCommand = "-setsocksfirewallproxy",
            stateCommand = "-setsocksfirewallproxystate",
            saved = snapshot.socks,
            isOurs = mainProxyIsOurs(snapshot.socks),
        )
        val savedFtp = snapshot.ftp
        if (savedFtp != null) {
            // enableMac only switched the FTP proxy off (when it
            // was on) and never rewrote its server, so "ours" is
            // exactly that: saved on, now off, saved server/port
            // still standing. A saved-off FTP proxy the user
            // switched on while connected is theirs, not ours.
            items += decideProxy(
                name = "FTP",
                getCommand = "-getftpproxy",
                setCommand = "-setftpproxy",
                stateCommand = "-setftpproxystate",
                saved = savedFtp,
                isOurs = { current ->
                    savedFtp.enabled && !current.enabled &&
                        current.server == savedFtp.server &&
                        current.port == savedFtp.port
                },
            )
        }

        var restoreAutoconfig = false
        val savedAutoconfig = snapshot.autoconfig
        val currentAutoconfig = networksetupGetAutoconfig(service)
        if (currentAutoconfig == null) {
            if (force) {
                log(
                    "SystemProxy: the macOS autoconfig proxy " +
                        "could not be read during restore; the " +
                        "saved values are being written back " +
                        "anyway.",
                )
                restoreAutoconfig = true
            } else {
                log(
                    "SystemProxy: the macOS autoconfig proxy " +
                        "could not be read, so it was not " +
                        "restored and the snapshot is kept for " +
                        "a later retry.",
                )
                ok = false
                retain = true
            }
        } else if (currentAutoconfig.url != savedAutoconfig.url) {
            log(
                "SystemProxy: the macOS autoconfig URL was " +
                    "changed while connected, so it was left as " +
                    "it is instead of restoring the snapshot " +
                    "over it.",
            )
            ok = false
        } else if (currentAutoconfig == savedAutoconfig) {
            restoreAutoconfig = false
        } else if (savedAutoconfig.enabled && !currentAutoconfig.enabled) {
            restoreAutoconfig = true
        } else {
            log(
                "SystemProxy: the macOS autoconfig proxy was " +
                    "changed while connected, so it was left as " +
                    "it is instead of restoring the snapshot " +
                    "over it.",
            )
            ok = false
        }

        var restoreDiscovery = false
        val savedDiscovery = snapshot.autodiscovery
        if (savedDiscovery != null) {
            val currentDiscovery = networksetupGetAutodiscovery(service)
            if (currentDiscovery == null) {
                if (force) {
                    log(
                        "SystemProxy: macOS auto proxy discovery " +
                            "could not be read during restore; " +
                            "the saved state is being written " +
                            "back anyway.",
                    )
                    restoreDiscovery = true
                } else {
                    log(
                        "SystemProxy: macOS auto proxy discovery " +
                            "could not be read, so it was not " +
                            "restored and the snapshot is kept " +
                            "for a later retry.",
                    )
                    ok = false
                    retain = true
                }
            } else if (currentDiscovery == savedDiscovery) {
                restoreDiscovery = false
            } else if (savedDiscovery && !currentDiscovery) {
                restoreDiscovery = true
            } else {
                log(
                    "SystemProxy: macOS auto proxy discovery was " +
                        "changed while connected, so it was left " +
                        "as it is instead of restoring the " +
                        "snapshot over it.",
                )
                ok = false
            }
        }

        // Phase 1: every switch that is about to be restored
        // goes off first.
        for (item in items) {
            if (item.restore) {
                ok = write(item.stateCommand, service, "off") && ok
            }
        }
        if (restoreAutoconfig) {
            ok = write("-setautoproxystate", service, "off") && ok
        }
        if (restoreDiscovery) {
            ok = write("-setproxyautodiscovery", service, "off") && ok
        }
        // Phase 2: servers/ports (and the autoconfig URL, which
        // only differs from the current one when it could not be
        // read — a changed URL was already left alone above).
        for (item in items) {
            if (!item.restore) continue
            val saved = item.saved
            if (saved.server.isNotEmpty() && saved.port > 0) {
                if (saved.authenticated) {
                    log(
                        "SystemProxy: the saved macOS ${item.name} " +
                            "proxy used authentication; its " +
                            "server and port were restored, but " +
                            "the authentication switch could not " +
                            "be (the credentials were never read) " +
                            "and may need re-enabling by hand.",
                    )
                }
                ok = write(
                    item.setCommand, service, saved.server,
                    saved.port.toString(),
                ) && ok
            } else {
                val cleared = networksetup(
                    item.setCommand, service, "", "0",
                )
                if (!cleared) {
                    log(
                        "SystemProxy: clearing the saved empty " +
                            "macOS ${item.name} proxy server was " +
                            "refused; only its on/off state was " +
                            "restored.",
                    )
                    ok = false
                }
            }
        }
        if (restoreAutoconfig && savedAutoconfig.url.isNotEmpty()) {
            ok = write(
                "-setautoproxyurl", service, savedAutoconfig.url,
            ) && ok
        }
        // Phase 3: each entry's saved on/off state.
        for (item in items) {
            if (item.restore) {
                ok = write(
                    item.stateCommand, service,
                    if (item.saved.enabled) "on" else "off",
                ) && ok
            }
        }
        if (restoreAutoconfig) {
            ok = write(
                "-setautoproxystate", service,
                if (savedAutoconfig.enabled) "on" else "off",
            ) && ok
        }
        if (restoreDiscovery && savedDiscovery != null) {
            ok = write(
                "-setproxyautodiscovery", service,
                if (savedDiscovery) "on" else "off",
            ) && ok
        }
        return MacRestoreResult(ok = ok, retainSnapshot = retain)
    }

    private fun disableMac(): Boolean {
        // A snapshot persisted by a crashed run is resumed here,
        // so cleanup after a restart restores the user's own
        // values instead of just switching the proxies off.
        if (macSnapshot == null) loadPersistedMacSnapshot()
        val snapshot = macSnapshot
        if (snapshot == null) {
            // No snapshot anywhere: only switch off what is ours
            // — enabled by this process, or a proxy still
            // pointing at this app's port (the leftover of a
            // crashed run from before snapshots were persisted).
            // A proxy the user configured for something else is
            // never touched; when nothing is ours the off state
            // already holds, which counts as success. There are
            // no user values to restore, so the three proxies go
            // off and their server/port stand.
            val service = macNetworkService() ?: return false
            val ours = macEnabledByUs || macRestorePending ||
                pointsAtAppPort(SettingsStore.mixedPort())
            if (!ours) return true
            var ok = true
            ok = networksetup("-setwebproxystate", service, "off") && ok
            ok = networksetup(
                "-setsecurewebproxystate", service, "off",
            ) && ok
            ok = networksetup(
                "-setsocksfirewallproxystate", service, "off",
            ) && ok
            if (ok) macEnabledByUs = false
            return ok
        }
        val services = macNetworkServiceList()
        if (services != null && snapshot.service !in services) {
            // The service is gone and its proxy settings went
            // with it; there is nothing left to restore into.
            log(
                "SystemProxy: the saved macOS network service " +
                    "'${snapshot.service}' no longer exists, so " +
                    "its proxy snapshot was dropped without " +
                    "changing anything.",
            )
            clearMacSnapshot()
            macEnabledByUs = false
            macRestorePending = false
            return true
        }
        if (!macEnabledByUs && !macRestorePending &&
            !macSnapshotStillOurs(snapshot)
        ) {
            // A resumed snapshot whose configuration no longer
            // holds anything this app left: the user already
            // dealt with the leftover by hand, so the snapshot
            // is stale. Dropping it keeps a later enable() from
            // resurrecting values the user moved on from.
            log(
                "SystemProxy: the saved macOS proxy snapshot " +
                    "no longer matches the current proxy, so it " +
                    "was dropped without changing anything.",
            )
            clearMacSnapshot()
            return true
        }
        // Restore entry by entry; a pending restore forces it —
        // that state is our own half-write, not theirs.
        val result = restoreMacSnapshot(force = macRestorePending)
        if (result.retainSnapshot) {
            log(
                "SystemProxy: restoring the saved macOS proxy " +
                    "did not finish; the snapshot is kept so a " +
                    "later disable() can retry.",
            )
            macRestorePending = true
            return false
        }
        clearMacSnapshot()
        macEnabledByUs = false
        macRestorePending = false
        if (!result.ok) {
            log(
                "SystemProxy: part of the macOS proxy was left " +
                    "as it was found (changed while connected, " +
                    "or an empty saved server could not be " +
                    "cleared); everything still belonging to " +
                    "this app was restored.",
            )
        }
        return result.ok
    }

    // ---- macOS snapshot persistence ----

    /** Where the macOS snapshot survives a crash, in the data dir. */
    private val macSnapshotFile: File
        get() = File(CoreBridge.workDir, "mac-proxy-snapshot.json")

    /**
     * Persist the in-memory snapshot (with the enabled port) so
     * the next run can restore the user's values after a crash,
     * following the GNOME pattern: owner-only (0600) even though
     * it holds no credentials — it is still the user's proxy
     * setup. Best effort: a failed write is logged and the
     * in-memory snapshot keeps working for this process.
     */
    private fun persistMacSnapshot() {
        val snapshot = macSnapshot ?: return
        fun proxyJson(proxy: MacProxy) = buildJsonObject {
            put("enabled", proxy.enabled)
            put("server", proxy.server)
            put("port", proxy.port)
            put("authenticated", proxy.authenticated)
        }
        val text = buildJsonObject {
            put("service", snapshot.service)
            put("web", proxyJson(snapshot.web))
            put("secure", proxyJson(snapshot.secure))
            put("socks", proxyJson(snapshot.socks))
            put(
                "autoconfig",
                buildJsonObject {
                    put("enabled", snapshot.autoconfig.enabled)
                    put("url", snapshot.autoconfig.url)
                },
            )
            snapshot.ftp?.let { ftp -> put("ftp", proxyJson(ftp)) }
            snapshot.autodiscovery?.let { discovery ->
                put("autodiscovery", discovery)
            }
            macEnabledPort?.let { enabledPort ->
                put("enabledPort", enabledPort)
            }
        }.toString()
        val ok = runCatching {
            CoreBridge.workDir.mkdirs()
            val tmp = File(CoreBridge.workDir, "mac-proxy-snapshot.json.tmp")
            if (!tmp.exists()) tmp.createNewFile()
            restrictToOwner(tmp)
            tmp.writeText(text)
            runCatching {
                Files.move(
                    tmp.toPath(), macSnapshotFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.recoverCatching {
                Files.move(
                    tmp.toPath(), macSnapshotFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.getOrThrow()
            restrictToOwner(macSnapshotFile)
            true
        }.getOrDefault(false)
        if (!ok) {
            log(
                "SystemProxy: could not persist the macOS proxy " +
                    "snapshot; it is kept in memory only, so a " +
                    "crash would lose the saved proxy values.",
            )
        }
    }

    /**
     * Resume a snapshot persisted by an earlier run into memory.
     * A file that does not parse, or whose fields fail validation,
     * is unusable: it is logged and deleted so it cannot block
     * or mislead later runs. The FTP proxy and auto proxy
     * discovery may be absent (they were unreadable when the
     * snapshot was taken); everything else must be present.
     */
    private fun loadPersistedMacSnapshot() {
        if (!isMac || macSnapshot != null) return
        val file = macSnapshotFile
        if (!file.exists()) return
        val loaded = runCatching {
            val values = Json.parseToJsonElement(file.readText()).jsonObject
            fun boolField(
                obj: kotlinx.serialization.json.JsonObject,
                name: String,
            ): Boolean? =
                obj[name]?.jsonPrimitive?.contentOrNull
                    ?.toBooleanStrictOrNull()
            fun proxyField(name: String): MacProxy? {
                val obj = values[name]?.jsonObject ?: return null
                val enabled = boolField(obj, "enabled") ?: return null
                val server = obj["server"]?.jsonPrimitive?.contentOrNull
                    ?: return null
                val port = obj["port"]?.jsonPrimitive?.intOrNull
                    ?.takeIf { it in 0..65535 } ?: return null
                val authenticated = boolField(obj, "authenticated")
                    ?: return null
                return MacProxy(
                    enabled = enabled,
                    server = server,
                    port = port,
                    authenticated = authenticated,
                )
            }
            val service = values["service"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotEmpty() }
                ?: return@runCatching null
            val autoconfigObj = values["autoconfig"]?.jsonObject
                ?: return@runCatching null
            val autoconfig = MacAutoconfig(
                enabled = boolField(autoconfigObj, "enabled")
                    ?: return@runCatching null,
                url = autoconfigObj["url"]?.jsonPrimitive?.contentOrNull
                    ?: return@runCatching null,
            )
            // Present-but-invalid optional entries fail the whole
            // file; absent ones stay null.
            val ftp = if (values.containsKey("ftp")) {
                proxyField("ftp") ?: return@runCatching null
            } else {
                null
            }
            val autodiscovery = if (values.containsKey("autodiscovery")) {
                boolField(values, "autodiscovery")
                    ?: return@runCatching null
            } else {
                null
            }
            val snapshot = MacSnapshot(
                service = service,
                web = proxyField("web") ?: return@runCatching null,
                secure = proxyField("secure") ?: return@runCatching null,
                socks = proxyField("socks") ?: return@runCatching null,
                autoconfig = autoconfig,
                ftp = ftp,
                autodiscovery = autodiscovery,
            )
            val enabledPort = values["enabledPort"]
                ?.jsonPrimitive?.intOrNull
                ?.takeIf { it in 1..65535 }
            snapshot to enabledPort
        }.getOrNull()
        if (loaded == null) {
            log(
                "SystemProxy: the persisted macOS proxy snapshot " +
                    "was unreadable, so it was deleted; the saved " +
                    "proxy values in it could not be recovered.",
            )
            runCatching { file.delete() }
            return
        }
        macSnapshot = loaded.first
        if (macEnabledPort == null) macEnabledPort = loaded.second
        log(
            "SystemProxy: resumed the macOS proxy snapshot saved " +
                "by an earlier run; disconnecting will restore " +
                "the proxy values from before that run connected.",
        )
    }

    /** Drop the snapshot from memory and disk (restored or stale). */
    private fun clearMacSnapshot() {
        macSnapshot = null
        macEnabledPort = null
        val file = macSnapshotFile
        if (file.exists() &&
            !runCatching { file.delete() }.getOrDefault(false)
        ) {
            log(
                "SystemProxy: could not delete the persisted " +
                    "macOS proxy snapshot; it will be checked " +
                    "against the current proxy on the next run " +
                    "and dropped if it no longer matches.",
            )
        }
    }

    /**
     * Parse `networksetup -getautoproxyurl`, whose lines look
     * like "URL: http://example.com/proxy.pac" and "Enabled:
     * Yes". Null when the query fails or either key line is
     * missing or malformed — a partial answer must not be
     * mistaken for "autoconfig off with no URL".
     */
    private fun networksetupGetAutoconfig(service: String): MacAutoconfig? =
        runCatching {
            val (ok, output) = runHelperCapture(
                listOf(NETWORKSETUP, "-getautoproxyurl", service),
            ) ?: return@runCatching null
            if (!ok) return@runCatching null
            var enabled: Boolean? = null
            var url: String? = null
            for (line in output.lineSequence()) {
                val parts = line.split(":", limit = 2)
                if (parts.size != 2) continue
                when (parts[0].trim()) {
                    "Enabled" -> enabled = when (parts[1].trim()) {
                        "Yes" -> true
                        "No" -> false
                        else -> return@runCatching null
                    }
                    "URL" -> url = parts[1].trim()
                        .takeIf { it != "(null)" } ?: ""
                }
            }
            val enabledValue = enabled ?: return@runCatching null
            val urlValue = url ?: return@runCatching null
            MacAutoconfig(enabledValue, urlValue)
        }.getOrNull()

    /**
     * Parse `networksetup -getproxyautodiscovery`, which answers
     * "Auto Proxy Discovery: On" (or Off). Null when the query
     * fails or the answer carries no recognisable state line.
     */
    private fun networksetupGetAutodiscovery(service: String): Boolean? =
        runCatching {
            val (ok, output) = runHelperCapture(
                listOf(NETWORKSETUP, "-getproxyautodiscovery", service),
            ) ?: return@runCatching null
            if (!ok) return@runCatching null
            var discovery: Boolean? = null
            for (line in output.lineSequence()) {
                val parts = line.split(":", limit = 2)
                if (parts.size != 2) continue
                when (parts[0].trim()) {
                    "Auto Proxy Discovery" -> discovery =
                        when (parts[1].trim()) {
                            "On", "Yes" -> true
                            "Off", "No" -> false
                            else -> return@runCatching null
                        }
                    "Enabled" -> discovery = when (parts[1].trim()) {
                        "Yes", "On" -> true
                        "No", "Off" -> false
                        else -> return@runCatching null
                    }
                }
            }
            discovery
        }.getOrNull()

    /**
     * Parse one `networksetup -get<kind>proxy` answer, whose
     * lines look like "Enabled: Yes", "Server: 127.0.0.1",
     * "Port: 7890", "Authenticated Proxy Enabled: 0". Null when
     * the query fails or any of the Enabled/Server/Port lines is
     * missing or malformed — inventing defaults for a partial
     * answer would snapshot a configuration the user never had.
     * The authenticated line is optional (older macOS may not
     * print it) and accepts both the numeric and Yes/No
     * spellings.
     */
    private fun networksetupGetProxy(service: String, command: String): MacProxy? =
        runCatching {
            val (ok, output) = runHelperCapture(
                listOf(NETWORKSETUP, command, service),
            ) ?: return@runCatching null
            if (!ok) return@runCatching null
            var enabled: Boolean? = null
            var server: String? = null
            var port: Int? = null
            var authenticated = false
            for (line in output.lineSequence()) {
                val parts = line.split(":", limit = 2)
                if (parts.size != 2) continue
                when (parts[0].trim()) {
                    "Enabled" -> enabled = when (parts[1].trim()) {
                        "Yes" -> true
                        "No" -> false
                        else -> return@runCatching null
                    }
                    "Server" -> server = parts[1].trim()
                        .takeIf { it != "(null)" } ?: ""
                    "Port" -> port = parts[1].trim().toIntOrNull()
                        ?: return@runCatching null
                    "Authenticated Proxy Enabled" -> authenticated =
                        when (parts[1].trim()) {
                            "1", "Yes", "true" -> true
                            else -> false
                        }
                }
            }
            val enabledValue = enabled ?: return@runCatching null
            val serverValue = server ?: return@runCatching null
            val portValue = port ?: return@runCatching null
            MacProxy(
                enabled = enabledValue,
                server = serverValue,
                port = portValue,
                authenticated = authenticated,
            )
        }.getOrNull()

    private fun networksetup(vararg args: String): Boolean =
        runHelperDiscard(listOf(NETWORKSETUP) + args)
}
