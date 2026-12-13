package com.tuxundl.android.tor

import IPtProxy.Controller
import IPtProxy.IPtProxy
import IPtProxy.OnTransportEvents
import android.content.Context
import android.os.Build
import com.tuxundl.android.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import kotlin.concurrent.thread

/**
 * The app's Tor engine (1.7.3).
 *
 * Runs the bundled tor daemon (Guardian Project tor-android) as a
 * child process and the pluggable transports in-process via IPtProxy
 * (lyrebird obfs4/webtunnel/meek-lite, snowflake), the same way
 * Orbot wires the same two libraries together:
 *
 *   Controller.start(transport, null) opens a local SOCKS listener,
 *   torrc points ClientTransportPlugin at it, Bridge lines do the rest.
 *
 * On top of the raw engine sit the pieces the rest of the app
 * relies on: an awaitable exit verification (IsTor through Tor's
 * own check service), a heartbeat file the service process watches
 * while the tunnel exits through Tor, and a circuit reader that
 * publishes the live three-hop path for the globe — decoupled from
 * the exit test, tolerant of single-relay failures. Only the exit
 * hop is geolocated (1.7.26 #13); guard/middle show nicknames.
 */
object TorManager {

    // 1.7.26 #12: the three local listeners used to sit on fixed
    // ports (19050-19052) with no authentication, so any installed
    // app could find them by number — read the circuit off the
    // control port, shut Tor down, or borrow the SOCKS/HTTP exits.
    // Each attempt now binds random free loopback ports (picked in
    // launchAttempt, before torrc is written) and the control port
    // additionally requires cookie authentication. The SOCKS port
    // reaches the core through the egress marker TorEgress.arm()
    // writes after bootstrap, so it always carries the live
    // attempt's port. The initial values are only placeholders for
    // the not-running state (UI display); nothing dials them
    // before an attempt assigns real ones.
    @Volatile
    var socksPort: Int = 19050
        private set

    @Volatile
    var httpTunnelPort: Int = 19052
        private set

    @Volatile
    private var controlPort: Int = 19051

    /** Cookie file the control port authenticates against. */
    @Volatile
    private var cookieFile: File? = null

    /** A free loopback port, released for tor to bind right away. */
    private fun pickFreePort(): Int =
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use {
            it.localPort
        }

    enum class Mode(val labelRes: Int, val viaRes: Int) {
        AUTO(R.string.tor_mode_auto_label, R.string.tor_mode_auto_via),
        DIRECT(R.string.tor_mode_direct_label, R.string.tor_mode_direct_via),
        SNOWFLAKE(R.string.tor_mode_snowflake_label, R.string.tor_mode_snowflake_via),
        OBFS4(R.string.tor_mode_obfs4_label, R.string.tor_mode_obfs4_via),
        MEEK(R.string.tor_mode_meek_label, R.string.tor_mode_meek_via),
        CUSTOM(R.string.tor_mode_custom_label, R.string.tor_mode_custom_via)
    }

    /** Attempts of the smart chain, in order, and the stall budget. */
    private val autoChain = listOf(Mode.SNOWFLAKE, Mode.OBFS4, Mode.MEEK)
    private const val STALL_TIMEOUT_MS = 45_000L

    /**
     * Total budget for one manual-mode attempt, counted from the
     * attempt's start (1.7.9 #16): a manual attempt that has not
     * connected after this long is stopped instead of hanging
     * forever. Smart mode is untouched — it already swaps attempts
     * on every stall, so its total time is bounded on its own.
     */
    private const val TOTAL_TIMEOUT_MS = 120_000L

    /** One relay of the current circuit; lat/lon null when unlocated. */
    data class Hop(val place: String, val lat: Double?, val lon: Double?)

    private data class GeoInfo(
        val country: String,
        val display: String,
        val lat: Double?,
        val lon: Double?
    )

    /** A relay of the live circuit, before geolocation. */
    private data class RelayRef(val fingerprint: String, val nickname: String?)

    data class UiState(
        val running: Boolean = false,
        val bootstrap: Int = -1,
        val status: String = "",
        val exitResult: String? = null,
        val exitIp: String? = null,
        val exitLocation: String? = null,
        val exitLat: Double? = null,
        val exitLon: Double? = null,
        /** Which transport actually connected (matters for smart mode). */
        val connectedVia: String? = null,
        /** True while a stop is tearing the process down (#54). */
        val stopping: Boolean = false,
        /** Last exit check verdict; null = never checked (#52). */
        val exitIsTor: Boolean? = null,
        val hops: List<Hop> = emptyList(),
        val testing: Boolean = false,
        val logs: List<String> = emptyList()
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * Invoked when the tor process dies after a successful connect
     * (nobody is supervising anymore at that point). The egress
     * layer uses it to cut the tunnel back to the profile's own
     * exit immediately.
     */
    @Volatile
    var onUnexpectedExit: (() -> Unit)? = null

    /**
     * Application context captured by [start], so logic-layer
     * status lines can use string resources (1.7.28: new Tor copy
     * goes through resources, not hardcoded Chinese). Null only
     * before the first start, when nothing is running anyway.
     */
    @Volatile
    private var appContextRef: Context? = null

    private fun str(resId: Int, vararg args: Any): String =
        appContextRef?.getString(resId, *args) ?: ""

    /** Parameters the running Tor was started with (#56). */
    @Volatile
    private var currentMode: Mode? = null

    @Volatile
    private var currentCustomText: String = ""

    /** The live attempt's torrc; deleted when Tor stops (#59). */
    @Volatile
    private var torrcFile: File? = null

    private fun deleteTorrc() {
        try {
            torrcFile?.delete()
        } catch (_: Exception) {
        }
        torrcFile = null
    }

    /**
     * Whether the running Tor already matches what a new connect
     * asked for (#56). Custom bridge text only matters in CUSTOM
     * mode; other modes ignore it, exactly as launchAttempt does.
     */
    fun matchesParams(mode: Mode, customText: String): Boolean {
        if (!_state.value.running || _state.value.stopping) return false
        if (currentMode != mode) return false
        return mode != Mode.CUSTOM ||
            currentCustomText.trim() == customText.trim()
    }

    // Built-in bridge lines, as published by the Tor Project and
    // shipped by Orbot (app/src/main/assets/builtin-bridges.json in
    // guardianproject/orbot-android; fetched 2026-11-19 and
    // re-verified against Orbot master the same day — the published
    // set was unchanged: 2 snowflake, 5 unique obfs4 (the JSON lists
    // 7 with duplicates), 1 meek_lite). These are the Tor Project's
    // public built-ins; users' own bridge lines are never in code —
    // they live in TorLocalStore on the device only.
    // There is no published built-in WebTunnel line, so WebTunnel is
    // reachable through the custom-bridge input only.
    //
    // #119: the fetch date above is also a constant the page can
    // check, so a build whose built-in bridges have aged past the
    // reminder window can say so quietly (one small line, no
    // dialog) instead of smart mode failing with no explanation.
    // Updating the bridge lists means updating both the comment
    // date and these constants together.
    const val BUILTIN_BRIDGES_DATE = "2026-11-19"

    /** [BUILTIN_BRIDGES_DATE] at 00:00 UTC, epoch millis. */
    private const val BUILTIN_BRIDGES_EPOCH_MS = 1_795_046_400_000L

    private const val BUILTIN_BRIDGES_STALE_DAYS = 90L

    /** True when the built-in bridge set is past its reminder age. */
    val builtinBridgesStale: Boolean
        get() = System.currentTimeMillis() - BUILTIN_BRIDGES_EPOCH_MS >
            BUILTIN_BRIDGES_STALE_DAYS * 24 * 60 * 60 * 1000

    private val snowflakeBridges = listOf(
        "snowflake 192.0.2.4:80 8838024498816A039FCBBAB14E6F40A0843051FA fingerprint=8838024498816A039FCBBAB14E6F40A0843051FA url=https://1098762253.rsc.cdn77.org/ fronts=app.datapacket.com,www.datapacket.com ice=stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478,stun:stun.mixvoip.com:3478,stun:stun.telnyx.com:3478,stun:stun.hot-chilli.net:3478,stun:stun.fitauto.ru:3478,stun:stun.m-online.net:3478 utls-imitate=hellorandomizedalpn",
        "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 fingerprint=2B280B23E1107BB62ABFC40DDCC8824814F80A72 url=https://1098762253.rsc.cdn77.org/ fronts=app.datapacket.com,www.datapacket.com ice=stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478,stun:stun.mixvoip.com:3478,stun:stun.telnyx.com:3478,stun:stun.hot-chilli.net:3478,stun:stun.fitauto.ru:3478,stun:stun.m-online.net:3478 utls-imitate=hellorandomizedalpn"
    )

    private val obfs4Bridges = listOf(
        "obfs4 45.145.95.6:27015 C5B7CD6946FF10C5B3E89691A7D3F2C122D2117C cert=TD7PbUO0/0k6xYHMPW3vJxICfkMZNdkRrb63Zhl5j9dW3iRGiCx0A7mPhe5T2EDzQ35+Zw iat-mode=0",
        "obfs4 51.222.13.177:80 5EDAC3B810E12B01F6FD8050D2FD3E277B289A08 cert=2uplIpLQ0q9+0qMFrK5pkaYRDOe460LL9WHBvatgkuRr/SL31wBOEupaMMJ6koRE6Ld0ew iat-mode=0",
        "obfs4 212.83.43.95:443 BFE712113A72899AD685764B211FACD30FF52C31 cert=ayq0XzCwhpdysn5o0EyDUbmSOx3X/oTEbzDMvczHOdBJKlvIdHHLJGkZARtT4dcBFArPPg iat-mode=1",
        "obfs4 37.218.245.14:38224 D9A82D2F9C2F65A18407B1D2B764F130847F8B5D cert=bjRaMrr1BRiAW8IE9U5z27fQaYgOhX1UCmOpg2pFpoMvo6ZgQMzLsaTzzQNTlm7hNcb+Sg iat-mode=0",
        "obfs4 212.83.43.74:443 39562501228A4D5E27FCA4C0C81A01EE23AE3EE4 cert=PBwr+S8JTVZo6MPdHnkTwXJPILWADLqfMGoVvhZClMq/Urndyd42BwX9FJHZnBB3H0XCw iat-mode=1"
    )

    private val meekBridges = listOf(
        "meek_lite 192.0.2.20:80 url=https://1603026938.rsc.cdn77.org front=www.phpmyadmin.net utls=HelloRandomizedALPN"
    )

    private var controller: Controller? = null
    private var process: Process? = null
    private val startedTransports = mutableListOf<String>()

    private val transportEvents = object : OnTransportEvents {
        override fun connected(name: String?) {
            appendLog(str(R.string.tor_log_pt_connected, name ?: ""))
        }

        override fun error(name: String?, error: Exception?) {
            appendLog(str(R.string.tor_log_pt_error, name ?: "", error?.message ?: ""))
        }

        override fun stopped(name: String?, error: Exception?) {
            appendLog(str(R.string.tor_log_pt_stopped, name ?: "", error?.message ?: "").trim())
        }
    }

    private fun appendLog(line: String) {
        // #117: mask at ingestion, so the stored log is already
        // safe to show and to copy in either view — bridge
        // endpoints, fingerprints, cert= values and the exit IP
        // never sit in state waiting for a share sheet.
        val safeLine = TorLogTranslate.redact(line)
        _state.update { current ->
            val logs = (current.logs + safeLine).takeLast(400)
            current.copy(logs = logs)
        }
    }

    private fun bridgePiece(line: String, key: String): String? =
        line.split(" ").firstOrNull { it.startsWith("$key=") }?.substringAfter("=")

    /** Mirror Orbot: snowflake needs its broker/front/ice config on the controller. */
    private fun configureSnowflake(controller: Controller, bridgeLine: String) {
        val fronts = mutableSetOf<String>()
        bridgePiece(bridgeLine, "front")?.let { fronts.add(it) }
        bridgePiece(bridgeLine, "fronts")?.split(",")?.let { fronts.addAll(it) }

        controller.snowflakeIceServers = bridgePiece(bridgeLine, "ice") ?: ""
        controller.snowflakeBrokerUrl = bridgePiece(bridgeLine, "url") ?: ""
        controller.snowflakeFrontDomains = fronts.joinToString(",")
        controller.snowflakeAmpCacheUrl = ""
        controller.snowflakeSqsUrl = ""
        controller.snowflakeSqsCreds = ""
    }

    private fun transportConstant(token: String): String? = when (token) {
        "obfs4" -> IPtProxy.Obfs4
        "snowflake" -> IPtProxy.Snowflake
        "meek_lite", "meek" -> IPtProxy.MeekLite
        "webtunnel" -> IPtProxy.Webtunnel
        "dnstt" -> IPtProxy.Dnstt
        else -> null
    }

    @Volatile
    private var autoExitChecked = false

    /**
     * Identifies the current connection session. start() and stop()
     * both bump it; supervisors and watchers from an older session
     * see the mismatch and quietly leave.
     */
    @Volatile
    private var sessionId = 0

    /** Set by the log reader when the current tor process dies. */
    @Volatile
    private var processExited = false

    /**
     * True while a user-initiated stop() is tearing tor down, so
     * the log reader does not report that expected death through
     * onUnexpectedExit (1.7.26 #10: the egress layer now reacts
     * in every phase, and a deliberate disconnect must not be
     * re-labelled INTERRUPTED). Cleared on the next start().
     */
    @Volatile
    private var expectedExit = false

    // ---- heartbeat -------------------------------------------------
    // While tor runs, the mtime of filesDir/tor/heartbeat is
    // refreshed every 8 seconds. The service process watches it
    // whenever the tunnel exits through Tor: if this process dies,
    // the heartbeat goes stale and the service disarms Tor egress
    // on its own (see ClashManager's watchdog).

    /**
     * Session that currently owns the heartbeat file (#58). Each
     * start() claims ownership for its session and spawns its own
     * thread; a previous session's thread sees the ownership move,
     * leaves within half a second, and — crucially — does not
     * delete the file, which by then belongs to the new session.
     * The old CAS guard did the opposite: a quick reconnect found
     * the old thread still marked active, spawned nothing, and
     * the old thread then deleted the new session's heartbeat,
     * so the watchdog disarmed egress ~20 s later.
     */
    @Volatile
    private var heartbeatOwner = 0

    /** Poll-based liveness that works below API 26 too (#122). */
    private fun isProcessAlive(proc: Process): Boolean = try {
        proc.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    private fun startHeartbeat(context: Context, sid: Int) {
        heartbeatOwner = sid
        val file = File(context.filesDir, "tor/heartbeat")
        thread(name = "tor-heartbeat") {
            try {
                // #122: the beat follows the process, not just the
                // session flags. The loop lives while this session
                // is running (so a smart-mode retry that replaces
                // the process keeps its heartbeat thread), but a
                // beat is only written while there is no process
                // yet (starting / between attempts) or the process
                // is actually alive. A dead process left in place
                // therefore lets the file go stale and the service
                // watchdog disarms egress — fail-closed — instead
                // of the old condition (process != null || running)
                // renewing a corpse forever.
                while (heartbeatOwner == sid && _state.value.running) {
                    val proc = process
                    if (proc == null || isProcessAlive(proc)) {
                        try {
                            file.parentFile?.mkdirs()
                            // Mtime only: the service-process
                            // watchdog (ClashManager) checks
                            // exists() + lastModified() against a
                            // 20 s threshold and never reads the
                            // content, so a beat is just a touch.
                            // 8 s beats stay well inside that
                            // threshold even if one beat is missed.
                            // Fall back to writing the timestamp
                            // if the touch does not take.
                            if (!file.exists()) {
                                file.createNewFile()
                            }
                            if (!file.setLastModified(
                                    System.currentTimeMillis()
                                )
                            ) {
                                file.writeText(
                                    System.currentTimeMillis().toString()
                                )
                            }
                        } catch (_: Exception) {
                            // Best effort: a missed beat only matters if
                            // every beat is missed.
                        }
                    }
                    // Sleep in short slices so a superseded thread
                    // notices the ownership move promptly instead
                    // of writing over the new session's beats.
                    var slept = 0L
                    while (slept < 8_000 && heartbeatOwner == sid) {
                        Thread.sleep(500)
                        slept += 500
                    }
                }
            } finally {
                // Only the owning session deletes the file; a
                // superseded thread must not remove the new
                // session's heartbeat.
                if (heartbeatOwner == sid) {
                    heartbeatOwner = 0
                    try {
                        file.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    fun start(context: Context, mode: Mode, customText: String) {
        if (_state.value.running) return
        val appContext = context.applicationContext
        appContextRef = appContext
        currentMode = mode
        currentCustomText = customText
        expectedExit = false
        val sid = ++sessionId
        autoExitChecked = false
        _state.update {
            it.copy(
                running = true,
                bootstrap = 0,
                status = str(R.string.tor_status_starting),
                exitResult = null,
                exitIp = null,
                exitLocation = null,
                exitLat = null,
                exitLon = null,
                connectedVia = null,
                stopping = false,
                exitIsTor = null,
                hops = emptyList()
            )
        }
        startHeartbeat(appContext, sid)
        thread(name = "tor-supervisor") {
            if (mode == Mode.AUTO) {
                supervise(sid, appContext, autoChain, customText, auto = true)
            } else {
                supervise(sid, appContext, listOf(mode), customText, auto = false)
            }
        }
    }

    /**
     * Runs one attempt (or the whole smart chain) and watches it:
     * bootstrap reaching 100% is success; the tor process dying or
     * [STALL_TIMEOUT_MS] without any bootstrap progress is a failed
     * attempt. In smart mode a failed attempt is torn down and the
     * next transport is tried; in manual mode a stall only produces
     * a plain-language diagnosis and the attempt keeps running.
     */
    private fun supervise(
        sid: Int,
        context: Context,
        attempts: List<Mode>,
        customText: String,
        auto: Boolean
    ) {
        for ((index, attemptMode) in attempts.withIndex()) {
            if (sid != sessionId || !_state.value.running) return
            autoExitChecked = false
            processExited = false
            _state.update {
                it.copy(
                    bootstrap = 0,
                    status = if (auto) {
                        str(
                            R.string.tor_auto_attempt,
                            index + 1,
                            attempts.size,
                            str(attemptMode.viaRes)
                        )
                    } else {
                        it.status
                    }
                )
            }
            try {
                launchAttempt(context, attemptMode, customText)
            } catch (e: Exception) {
                appendLog(
                    str(
                        R.string.tor_log_attempt_start_failed,
                        str(attemptMode.viaRes),
                        e.message ?: ""
                    )
                )
                if (!auto) {
                    // 1.7.11 #14/#15: the first per-line bridge
                    // reason goes on the status line (the full list
                    // stays on the log page). The validation summary
                    // is a count line followed by one line per bad
                    // bridge line, so the first reason is its second
                    // line — matched by position, not by a localised
                    // prefix. A one-line message (e.g. the
                    // empty-bridges refusal) is shown whole.
                    // bootstrap = -1 so TorEgress.awaitTorConnected
                    // notices the failure at once instead of waiting
                    // out its 240 s budget.
                    val messageLines = e.message
                        ?.lines()
                        ?.filter { it.isNotBlank() }
                        .orEmpty()
                    val firstReason = when {
                        messageLines.size > 1 -> messageLines[1]
                        messageLines.isNotEmpty() -> messageLines[0]
                        else -> str(R.string.tor_unknown_reason)
                    }
                    _state.update {
                        it.copy(
                            running = false,
                            bootstrap = -1,
                            status = str(R.string.tor_status_start_failed, firstReason)
                        )
                    }
                    stopTransports()
                    return
                }
                continue
            }
            var lastBootstrap = 0
            var lastProgressAt = System.currentTimeMillis()
            var stallDiagnosed = false
            var attemptDead = false
            // 1.7.9 #16: total budget for this manual attempt,
            // counted from the attempt's start — not from the last
            // progress, which a slowly crawling bootstrap would
            // keep refreshing forever.
            val attemptStartedAt = System.currentTimeMillis()
            var timedOut = false
            while (sid == sessionId && _state.value.running) {
                Thread.sleep(500)
                val snapshot = _state.value
                if (snapshot.bootstrap >= 100) {
                    _state.update {
                        it.copy(
                            connectedVia = str(attemptMode.viaRes),
                            status = if (auto) {
                                // #52: bootstrap 100% is not
                                // "connected" until egress is
                                // ACTIVE; say what is happening.
                                str(
                                    R.string.tor_connected_via_verifying,
                                    str(attemptMode.viaRes)
                                )
                            } else {
                                it.status
                            }
                        )
                    }
                    appendLog(str(R.string.tor_log_connected_via, str(attemptMode.viaRes)))
                    // The circuit exists from this moment; read it
                    // for the globe right away, independently of
                    // the exit test.
                    refreshCircuit()
                    return
                }
                // 1.7.9 #16: manual mode only, checked after the
                // success branch so an attempt that connects right
                // on the boundary does not count as timed out.
                if (!auto && System.currentTimeMillis() - attemptStartedAt > TOTAL_TIMEOUT_MS) {
                    timedOut = true
                    break
                }
                if (snapshot.bootstrap > lastBootstrap) {
                    lastBootstrap = snapshot.bootstrap
                    lastProgressAt = System.currentTimeMillis()
                    stallDiagnosed = false
                }
                if (processExited) {
                    attemptDead = true
                    break
                }
                val stalledFor = System.currentTimeMillis() - lastProgressAt
                if (stalledFor > STALL_TIMEOUT_MS && snapshot.bootstrap < 100) {
                    if (auto) {
                        appendLog(
                            str(
                                R.string.tor_log_stall_auto,
                                str(attemptMode.viaRes),
                                snapshot.bootstrap,
                                (STALL_TIMEOUT_MS / 1000).toInt()
                            )
                        )
                        attemptDead = true
                        break
                    }
                    if (!stallDiagnosed) {
                        stallDiagnosed = true
                        appendLog(
                            str(
                                R.string.tor_log_stall,
                                str(attemptMode.viaRes),
                                snapshot.bootstrap,
                                (STALL_TIMEOUT_MS / 1000).toInt()
                            )
                        )
                        _state.update { it.copy(status = stallHint(attemptMode, snapshot.bootstrap)) }
                    }
                }
            }
            // The attempt ended without connecting.
            if (sid != sessionId || !_state.value.running) return
            teardownAttempt()
            if (auto && index < attempts.lastIndex) {
                _state.update {
                    it.copy(
                        bootstrap = 0,
                        status = str(
                            R.string.tor_status_auto_next,
                            str(attemptMode.viaRes),
                            str(attempts[index + 1].viaRes)
                        )
                    )
                }
                Thread.sleep(800)
            } else if (auto) {
                _state.update {
                    it.copy(
                        running = false,
                        bootstrap = -1,
                        status = str(R.string.tor_status_auto_all_failed)
                    )
                }
                stopTransports()
                return
            } else {
                // Manual mode: the attempt ended without
                // connecting. teardownAttempt() above already shut
                // the tor process down; here only the final state
                // is written — no second shutdown.
                if (timedOut) {
                    // 1.7.9 #16: no connection in 120 s; stop this attempt.
                    appendLog(str(R.string.tor_log_manual_timeout))
                    _state.update {
                        it.copy(
                            running = false,
                            bootstrap = -1,
                            status = str(R.string.tor_status_manual_timeout)
                        )
                    }
                    stopTransports()
                } else if (attemptDead) {
                    // The tor process died on its own.
                    _state.update {
                        it.copy(
                            running = false,
                            status = str(R.string.tor_status_process_exited)
                        )
                    }
                    stopTransports()
                }
                return
            }
        }
    }

    /** Plain-language explanation when a manual attempt stalls. */
    private fun stallHint(mode: Mode, bootstrap: Int): String = when (mode) {
        Mode.SNOWFLAKE -> str(R.string.tor_stall_snowflake, bootstrap)
        Mode.OBFS4 -> str(R.string.tor_stall_obfs4, bootstrap)
        Mode.MEEK -> str(R.string.tor_stall_meek, bootstrap)
        Mode.DIRECT -> str(R.string.tor_stall_direct, bootstrap)
        Mode.CUSTOM -> str(R.string.tor_stall_custom, bootstrap)
        Mode.AUTO -> str(R.string.tor_stall_auto, bootstrap)
    }

    // ---- custom bridge validation (1.7.11 #14/#15) ----------------
    //
    // launchAttempt's CUSTOM branch is the choke point before any
    // transport starts or torrc is written; the page also runs the
    // same check through [checkCustomBridges] before saving (#120),
    // so a line that fails here is never stored either. A bad line
    // is never echoed back — errors name
    // only the line number and the missing field, never the line
    // itself, a cert= value, a fingerprint or a pubkey.

    private fun bridgeTokens(line: String): List<String> =
        line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun isValidPort(port: String): Boolean {
        if (port.isEmpty() || port.any { !it.isDigit() }) return false
        val value = port.toIntOrNull() ?: return false
        return value in 1..65535
    }

    /**
     * A bare host: an IPv4 address (four octets, each 0–255) or a
     * hostname of DNS labels. #121: the charset used to be
     * unchecked, so `!!!:443` passed and only failed minutes later
     * inside the transport, blaming the connection.
     */
    private fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.all { it.isDigit() || it == '.' }) {
            val octets = host.split(".")
            return octets.size == 4 && octets.all {
                it.isNotEmpty() && it.length <= 3 &&
                    (it.toIntOrNull() ?: -1) in 0..255
            }
        }
        return host.split(".").all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                label.all { it.isLetterOrDigit() || it == '-' } &&
                !label.startsWith("-") && !label.endsWith("-")
        }
    }

    /** Inside of a `[IPv6]` literal: hex groups and colons only. */
    private fun isValidIpv6Literal(host: String): Boolean =
        host.contains(":") && host.all {
            it.isDigit() || it in 'a'..'f' || it in 'A'..'F' ||
                it == ':' || it == '.'
        }

    /** `host:port` — IPv4, `[IPv6]` or hostname, port 1–65535. */
    private fun isValidHostPort(token: String): Boolean {
        if (token.startsWith("[")) {
            val close = token.indexOf(']')
            if (close <= 1) return false
            if (!isValidIpv6Literal(token.substring(1, close))) return false
            val rest = token.substring(close + 1)
            if (!rest.startsWith(":")) return false
            return isValidPort(rest.substring(1))
        }
        val parts = token.split(":")
        if (parts.size != 2) return false
        return isValidHost(parts[0]) && isValidPort(parts[1])
    }

    /** Null when the token is a valid host:port; otherwise the short problem name. */
    private fun plainAddressProblem(token: String): String? {
        // Keep the port-range diagnosis distinct, but let
        // isValidHostPort judge everything else (host charset
        // included, #121) so the two checks cannot drift apart.
        val portText = if (token.startsWith("[")) {
            val close = token.indexOf(']')
            if (close < 0) null else token.substring(close + 1)
                .takeIf { it.startsWith(":") }?.substring(1)
        } else {
            token.substringAfterLast(':', "")
        }
        val portValue = portText?.takeIf {
            it.isNotEmpty() && it.all { c -> c.isDigit() }
        }?.toIntOrNull()
        if (portValue != null && portValue !in 1..65535) {
            // Only call it a range problem when the rest parses.
            val hostPart = token.substringBeforeLast(':')
            val hostOk = if (hostPart.startsWith("[")) {
                hostPart.endsWith("]") &&
                    isValidIpv6Literal(hostPart.substring(1, hostPart.length - 1))
            } else {
                isValidHost(hostPart)
            }
            if (hostOk) return str(R.string.tor_bridge_port_range)
        }
        return if (isValidHostPort(token)) {
            null
        } else {
            str(R.string.tor_bridge_not_host_port)
        }
    }

    private fun isHex(value: String, length: Int): Boolean =
        value.length == length && value.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }

    private fun kvValue(tokens: List<String>, key: String): String? =
        tokens.firstOrNull { it.startsWith("$key=") }?.substringAfter("=")

    /**
     * #121: an obfs4 cert is a base64 blob (the built-ins run
     * 69–70 characters). A truncated or garbled paste used to pass
     * on non-emptiness alone and then burn the full manual
     * timeout. The window stays a little wider than the built-ins
     * so a legitimately issued cert is never rejected on length.
     */
    private fun isValidCert(value: String): Boolean =
        value.length in 64..76 && value.all {
            it.isLetterOrDigit() || it == '+' || it == '/' ||
                it == '=' || it == '-' || it == '_'
        }

    /**
     * #121: https with a real host, not just the prefix. The
     * authority must be a valid host (or `[IPv6]`) with an
     * optional valid port and no userinfo — `https://` followed
     * by junk used to pass and fail inside the transport.
     */
    private fun isHttps(value: String?): Boolean {
        if (value == null || !value.startsWith("https://")) return false
        val authority = value.substring("https://".length)
            .substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || authority.contains("@")) return false
        return if (authority.contains(":")) {
            isValidHostPort(authority)
        } else {
            isValidHost(authority)
        }
    }

    /** Address check shared by the known transports: null when fine, else the problem name. */
    private fun addressProblem(tokens: List<String>): String? {
        val address = tokens.getOrNull(1) ?: return str(R.string.tor_bridge_missing_address)
        return if (isValidHostPort(address)) null else str(R.string.tor_bridge_address_not_host_port)
    }

    /** url= check shared by the known transports: null when fine, else the problem name. */
    private fun urlProblem(tokens: List<String>): String? {
        val url = kvValue(tokens, "url") ?: return str(R.string.tor_bridge_missing_url)
        return when {
            isHttps(url) -> null
            // Right scheme, unusable host (#121) — say which.
            url.startsWith("https://") ->
                str(R.string.tor_bridge_url_host_invalid)

            else -> str(R.string.tor_bridge_url_not_https)
        }
    }

    /** front=/fronts= hosts: null when fine, else the problem name (#121). */
    private fun frontProblem(tokens: List<String>): String? {
        val hosts = listOfNotNull(
            kvValue(tokens, "front"),
            kvValue(tokens, "fronts")
        ).flatMap { it.split(",") }.map { it.trim() }
            .filter { it.isNotEmpty() }
        if (hosts.isEmpty()) return null
        return if (hosts.all { isValidHost(it) }) {
            null
        } else {
            str(R.string.tor_bridge_front_invalid)
        }
    }

    /**
     * Problems with one pasted bridge line, as short localised
     * field names; empty when the line is fine.
     * Never includes any part of the line itself.
     */
    private fun validateBridgeLine(tokens: List<String>): List<String> {
        val problems = mutableListOf<String>()
        val head = tokens[0]
        // #121: a repeated key=value parameter is ambiguous — this
        // check would read the first value while tor / the PT may
        // honour the last — so the line is rejected outright. The
        // key name is a field name, not part of the secret value.
        val kvKeys = tokens.mapNotNull { token ->
            token.substringBefore('=', "").takeIf {
                it.isNotEmpty() && token.contains('=')
            }
        }
        kvKeys.groupingBy { it }.eachCount()
            .filterValues { it > 1 }.keys.sorted().forEach { key ->
                problems += str(R.string.tor_bridge_duplicate_param, key)
            }
        when (head) {
            "obfs4" -> {
                addressProblem(tokens)?.let { problems += it }
                val fingerprint = tokens.getOrNull(2)?.takeIf { !it.contains("=") }
                when {
                    fingerprint == null -> problems += str(R.string.tor_bridge_missing_fingerprint)
                    !isHex(fingerprint, 40) -> problems += str(R.string.tor_bridge_fingerprint_not_hex40)
                }
                val cert = kvValue(tokens, "cert")
                when {
                    cert.isNullOrEmpty() ->
                        problems += str(R.string.tor_bridge_missing_cert)

                    !isValidCert(cert) ->
                        problems += str(R.string.tor_bridge_cert_invalid)
                }
                val iatMode = kvValue(tokens, "iat-mode")
                if (iatMode != null && iatMode !in setOf("0", "1", "2")) problems += str(R.string.tor_bridge_iat_invalid)
            }

            "webtunnel" -> {
                addressProblem(tokens)?.let { problems += it }
                val fingerprint = tokens.getOrNull(2)?.takeIf { !it.contains("=") }
                if (fingerprint != null && !isHex(fingerprint, 40)) {
                    problems += str(R.string.tor_bridge_fingerprint_not_hex40)
                }
                urlProblem(tokens)?.let { problems += it }
            }

            "snowflake" -> {
                addressProblem(tokens)?.let { problems += it }
                val fingerprint = tokens.getOrNull(2)?.takeIf { !it.contains("=") }
                if (fingerprint != null && !isHex(fingerprint, 40)) {
                    problems += str(R.string.tor_bridge_fingerprint_not_hex40)
                }
                val fingerprintKv = kvValue(tokens, "fingerprint")
                if (fingerprintKv != null && !isHex(fingerprintKv, 40)) {
                    problems += str(R.string.tor_bridge_fingerprint_not_hex40)
                }
                urlProblem(tokens)?.let { problems += it }
                val front = kvValue(tokens, "front")
                val fronts = kvValue(tokens, "fronts")
                if (front.isNullOrEmpty() && fronts.isNullOrEmpty()) problems += str(R.string.tor_bridge_missing_fronts)
                frontProblem(tokens)?.let { problems += it }
                if (kvValue(tokens, "ice").isNullOrEmpty()) problems += str(R.string.tor_bridge_missing_ice)
            }

            "meek_lite", "meek" -> {
                addressProblem(tokens)?.let { problems += it }
                urlProblem(tokens)?.let { problems += it }
                val front = kvValue(tokens, "front")
                if (front != null && front.isEmpty()) problems += str(R.string.tor_bridge_front_empty)
                frontProblem(tokens)?.let { problems += it }
                val utls = kvValue(tokens, "utls")
                if (utls != null && utls.isEmpty()) problems += str(R.string.tor_bridge_utls_empty)
            }

            "dnstt" -> {
                addressProblem(tokens)?.let { problems += it }
                val fingerprint = tokens.getOrNull(2)?.takeIf { !it.contains("=") }
                when {
                    fingerprint == null -> problems += str(R.string.tor_bridge_missing_fingerprint)
                    !isHex(fingerprint, 40) -> problems += str(R.string.tor_bridge_fingerprint_not_hex40)
                }
                val doh = kvValue(tokens, "doh")
                val dot = kvValue(tokens, "dot")
                val dohOk = isHttps(doh)
                val dotOk = dot != null && isValidHostPort(dot)
                if (!dohOk && !dotOk) problems += str(R.string.tor_bridge_missing_doh_dot)
                val pubkey = kvValue(tokens, "pubkey")
                when {
                    pubkey == null -> problems += str(R.string.tor_bridge_missing_pubkey)
                    !isHex(pubkey, 64) -> problems += str(R.string.tor_bridge_pubkey_not_hex64)
                }
                if (kvValue(tokens, "domain").isNullOrEmpty()) problems += str(R.string.tor_bridge_missing_domain)
            }

            else -> {
                // Plain relay bridge: the first token must be host:port.
                // A token with neither "." nor ":" is not an address at
                // all — and not a transport we know, so it is rejected
                // instead of being silently skipped as before.
                if (!head.contains(".") && !head.contains(":")) {
                    problems += str(R.string.tor_bridge_unknown_transport)
                } else {
                    plainAddressProblem(head)?.let { problems += it }
                    val fingerprint = tokens.getOrNull(1)?.takeIf { !it.contains("=") }
                    if (fingerprint != null && !isHex(fingerprint, 40)) {
                        problems += str(R.string.tor_bridge_fingerprint_not_hex40)
                    }
                }
            }
        }
        return problems
    }

    /**
     * Validate pasted custom bridge lines (#14/#15) and return the
     * usable ones. Throws [IllegalArgumentException] when any line is
     * bad (all errors at once: first 5 lines, then a count of
     * the rest)
     * or when nothing usable is left. The message names only line
     * numbers and missing fields — never any part of a bridge line.
     */
    /**
     * The same validation launchAttempt runs, exposed for the page
     * so bridges are only saved after they pass (#120) — one
     * implementation, no copy to drift. Throws exactly like the
     * launch path; the caller decides whether to surface it (the
     * launch path will, with the same message). Warnings are not
     * logged here, so checking first and launching second does
     * not double-log them.
     */
    fun checkCustomBridges(context: Context, customText: String): List<String> {
        appContextRef = context.applicationContext
        return validateCustomBridges(customText, logWarnings = false)
    }

    private fun validateCustomBridges(
        customText: String,
        logWarnings: Boolean = true
    ): List<String> {
        val usable = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val known = setOf("obfs4", "webtunnel", "snowflake", "meek_lite", "meek", "dnstt")
        for ((index, rawLine) in customText.lines().withIndex()) {
            val lineNo = index + 1
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val tokens = bridgeTokens(line)
            val head = tokens[0]
            val problems = validateBridgeLine(tokens)
            if (problems.isEmpty()) {
                usable += line
                // meek's front is optional for the transport itself:
                // warn only, never block the start.
                if ((head == "meek_lite" || head == "meek") &&
                    kvValue(tokens, "front") == null
                ) {
                    warnings += str(R.string.tor_bridge_line_missing_front, lineNo, head)
                }
            } else {
                val joined = problems.joinToString(str(R.string.tor_list_separator))
                errors += if (head in known) {
                    str(R.string.tor_bridge_line_problems_known, lineNo, head, joined)
                } else {
                    str(R.string.tor_bridge_line_problems, lineNo, joined)
                }
            }
        }
        if (logWarnings) {
            for (warning in warnings) {
                appendLog(str(R.string.tor_log_bridge_warning, warning))
            }
        }
        if (errors.isNotEmpty()) {
            val shown = errors.take(5)
            val rest = errors.size - shown.size
            val summary = buildString {
                append(str(R.string.tor_bridge_all_invalid, errors.size))
                for (error in shown) append("\n").append(error)
                if (rest > 0) append("\n").append(str(R.string.tor_bridge_more_invalid, rest))
                // Warnings ride along when there is already a
                // rejection; they never block a start on their own.
                for (warning in warnings) {
                    append("\n")
                        .append(str(R.string.tor_bridge_warning_suffix, warning))
                }
            }
            throw IllegalArgumentException(summary)
        }
        if (usable.isEmpty()) {
            throw IllegalArgumentException(str(R.string.tor_bridge_none_usable))
        }
        return usable
    }

    private fun launchAttempt(context: Context, mode: Mode, customText: String) {
        val baseDir = File(context.filesDir, "tor").apply { mkdirs() }
        val dataDir = File(baseDir, "data").apply { mkdirs() }
        val ptDir = File(baseDir, "pt-state").apply { mkdirs() }

        val controller = controller ?: Controller(
            ptDir.absolutePath, true, false, "INFO", transportEvents
        ).also { controller = it }

        // Work out which transports to start and which bridge lines to use.
        val transports = mutableListOf<String>()
        var bridgeLines: List<String> = emptyList()
        when (mode) {
            // The supervisor resolves smart mode into concrete attempts;
            // launchAttempt never receives it.
            Mode.AUTO -> Unit
            Mode.DIRECT -> Unit
            Mode.SNOWFLAKE -> {
                configureSnowflake(controller, snowflakeBridges.first())
                transports += IPtProxy.Snowflake
                bridgeLines = snowflakeBridges
            }

            Mode.OBFS4 -> {
                transports += IPtProxy.Obfs4
                bridgeLines = obfs4Bridges
            }

            Mode.MEEK -> {
                transports += IPtProxy.MeekLite
                bridgeLines = meekBridges
            }

            Mode.CUSTOM -> {
                // 1.7.11 #14/#15: validate before any transport starts
                // or torrc is written; throws when a line is bad or
                // nothing usable is left (the supervisor's catch
                // reports it and nothing starts).
                val usable = validateCustomBridges(customText)
                // #116: the snowflake controller holds exactly one
                // broker/front/ice configuration. Configuring it
                // per line meant the last snowflake line silently
                // won while every line still landed in torrc, so
                // earlier bridges ran with the wrong parameters
                // and no hint why they failed. Configure from the
                // first snowflake line only, and say so in the log
                // when there are more.
                var snowflakeConfigured = false
                var snowflakeLines = 0
                for (line in usable) {
                    val token = bridgeTokens(line)[0]
                    val constant = transportConstant(token)
                    if (constant == null) continue // Plain relay bridge.
                    if (constant == IPtProxy.Snowflake) {
                        snowflakeLines++
                        if (!snowflakeConfigured) {
                            configureSnowflake(controller, line)
                            snowflakeConfigured = true
                        }
                    }
                    if (constant !in transports) transports += constant
                }
                if (snowflakeLines > 1) {
                    appendLog(
                        str(
                            R.string.tor_log_snowflake_first_only,
                            snowflakeLines
                        )
                    )
                }
                bridgeLines = usable
            }
        }

        for (transport in transports) {
            // #55: a transport that failed to start (or reports an
            // invalid port) used to be written around — torrc got
            // Bridge lines with no ClientTransportPlugin, tor
            // started anyway, and the failure surfaced 45-120 s
            // later blaming the bridge. Abort the attempt now and
            // name the real culprit; no torrc, no tor process.
            try {
                controller.start(transport, null)
            } catch (e: Exception) {
                appendLog(str(R.string.tor_log_pt_start_failed, transport, e.message ?: ""))
                stopTransports()
                throw IllegalStateException(
                    str(R.string.tor_transport_failed, transport)
                )
            }
            startedTransports += transport
            val port = controller.port(transport)
            if (port !in 1..65535) {
                appendLog(str(R.string.tor_log_pt_port_invalid, transport, port))
                stopTransports()
                throw IllegalStateException(
                    str(R.string.tor_transport_failed, transport)
                )
            }
            appendLog(str(R.string.tor_log_pt_started, transport, port))
        }

        // Fresh random ports + cookie for this attempt (#12).
        // The stale cookie from a previous attempt is deleted so
        // an early control connection can never authenticate with
        // yesterday's secret — or fail against it confusingly.
        socksPort = pickFreePort()
        httpTunnelPort = pickFreePort()
        controlPort = pickFreePort()
        val cookie = File(dataDir, "control_auth_cookie")
        try {
            cookie.delete()
        } catch (_: Exception) {
        }
        cookieFile = cookie

        val torrc = buildString {
            appendLine("DataDirectory ${dataDir.absolutePath}")
            appendLine("SocksPort 127.0.0.1:$socksPort")
            appendLine("HTTPTunnelPort 127.0.0.1:$httpTunnelPort")
            appendLine("ControlPort 127.0.0.1:$controlPort")
            appendLine("CookieAuthentication 1")
            appendLine("CookieAuthFile ${cookie.absolutePath}")
            // #170: if this (UI) process is killed while tor runs,
            // tor must not linger as an orphan holding the
            // DataDirectory lock (the random ports already make a
            // port clash a non-issue; the lock is what would block
            // the next start). __OwningControllerProcess makes tor
            // poll for this pid and exit on its own once it is gone
            // (option verified present in the shipped libtor.so).
            appendLine("__OwningControllerProcess ${android.os.Process.myPid()}")
            appendLine("Log notice stdout")
            appendLine("AvoidDiskWrites 1")
            appendLine("DormantCanceledByStartup 1")
            if (bridgeLines.isNotEmpty()) {
                appendLine("UseBridges 1")
                for (transport in transports) {
                    val port = controller.port(transport)
                    if (port !in 1..65535) {
                        // #55 belt-and-braces: validated above, but
                        // never write Bridge lines without their
                        // plugin line.
                        stopTransports()
                        throw IllegalStateException(
                            str(R.string.tor_transport_failed, transport)
                        )
                    }
                    appendLine("ClientTransportPlugin $transport socks5 127.0.0.1:$port")
                }
                for (line in bridgeLines) appendLine("Bridge $line")
            } else {
                appendLine("UseBridges 0")
            }
        }
        val torrcFile = File(baseDir, "torrc")
        torrcFile.writeText(torrc)
        this.torrcFile = torrcFile
        appendLog(str(R.string.tor_log_torrc_generated, mode.name))

        val torBinary = File(context.applicationInfo.nativeLibraryDir, "libtor.so")
        if (!torBinary.exists()) {
            deleteTorrc()
            throw IllegalStateException(str(R.string.tor_libtor_missing, torBinary.path))
        }

        appendLog(str(R.string.tor_log_starting_daemon))
        val proc = ProcessBuilder(torBinary.absolutePath, "-f", torrcFile.absolutePath)
            .directory(baseDir)
            .redirectErrorStream(true)
            .start()
        process = proc
        _state.update { it.copy(status = str(R.string.tor_status_connecting_bootstrap_wait)) }

        thread(name = "tor-log") {
            val bootstrapRegex = Regex("Bootstrapped (\\d+)%")
            // #122: the reader used to be able to die silently —
            // an IOException out of forEachLine killed the thread,
            // processExited was never set, the supervisor (if it
            // had already returned after connect) never noticed,
            // and the heartbeat kept renewing a dead Tor. Now the
            // death bookkeeping runs in finally, however the
            // reader ends.
            var exitCode: Int? = null
            try {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    appendLog(line)
                    bootstrapRegex.find(line)?.let { match ->
                        val percent = match.groupValues[1].toInt()
                        _state.update {
                            it.copy(
                                bootstrap = percent,
                                status = if (percent >= 100) {
                                    // #52: not "connected" yet — egress
                                    // verification/switching is still
                                    // ahead; ACTIVE owns that word.
                                    str(R.string.tor_bootstrapped_verifying)
                                } else {
                                    str(
                                        R.string.tor_status_connecting_via,
                                        str(mode.viaRes),
                                        percent
                                    )
                                }
                            )
                        }
                        if (percent >= 100 && !autoExitChecked) {
                            autoExitChecked = true
                            testExit()
                        }
                    }
                }
                exitCode = proc.waitFor()
            } catch (e: Exception) {
                appendLog(
                    str(
                        R.string.tor_log_reader_died,
                        e.message ?: e.javaClass.simpleName
                    )
                )
                exitCode = try {
                    proc.exitValue()
                } catch (_: IllegalThreadStateException) {
                    null
                }
            } finally {
                exitCode?.let {
                    appendLog(str(R.string.tor_log_process_exit_code, it))
                }
                // State transitions on process death belong to the
                // supervisor (it decides between retry, diagnosis and
                // giving up); the reader only raises the flag. Exception:
                // death AFTER a successful connect has no supervisor
                // watching anymore, so it is finalized right here — and
                // the egress layer is told at once, so a tunnel that
                // exits through Tor is cut back without waiting for
                // anyone to notice. The same finalization covers a
                // reader that died while the process lived on: the
                // process is destroyed rather than left holding the
                // ports under a page that says Tor is gone.
                if (process === proc) {
                    processExited = true
                    val snapshot = _state.value
                    if (snapshot.running && snapshot.bootstrap >= 100) {
                        _state.update {
                            it.copy(
                                running = false,
                                status = str(R.string.tor_status_process_exited),
                                connectedVia = null
                            )
                        }
                        if (isProcessAlive(proc)) {
                            try {
                                proc.destroy()
                            } catch (_: Exception) {
                            }
                        }
                        stopTransports()
                        deleteTorrc()
                        if (!expectedExit) {
                            try {
                                onUnexpectedExit?.invoke()
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        }
    }

    private fun stopTransports() {
        val controller = controller ?: return
        for (transport in startedTransports) {
            try {
                controller.stop(transport)
            } catch (e: Exception) {
                appendLog(str(R.string.tor_log_pt_stop_failed, transport, e.message ?: ""))
            }
        }
        startedTransports.clear()
    }

    /**
     * AUTHENTICATE against the control port with this attempt's
     * cookie (1.7.26 #12). The cookie file appears shortly after
     * tor starts, so poll briefly for it; returns false when it
     * never shows or tor rejects it.
     */
    private fun authenticateControl(
        writer: java.io.BufferedWriter,
        reader: BufferedReader
    ): Boolean {
        val file = cookieFile ?: return false
        var cookie: ByteArray? = null
        for (attempt in 0 until 20) {
            cookie = try {
                file.readBytes().takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
            if (cookie != null) break
            Thread.sleep(100)
        }
        val bytes = cookie ?: return false
        val hex = bytes.joinToString("") { "%02x".format(it) }
        writer.write("AUTHENTICATE $hex\r\n")
        writer.flush()
        val reply = reader.readLine() ?: return false
        return reply.startsWith("250")
    }

    private val teardownLock = Any()

    /**
     * Shut down the current attempt's tor process and transports.
     * Serialized: a user stop racing the supervisor's own
     * teardown must not run two shutdowns over the same process.
     */
    private fun teardownAttempt() {
        synchronized(teardownLock) { teardownAttemptLocked() }
    }

    private fun teardownAttemptLocked() {
        // Ask tor to shut down over the control port first.
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", controlPort), 2000)
                socket.soTimeout = 2000
                val writer = socket.getOutputStream().bufferedWriter()
                val reader = socket.getInputStream().bufferedReader()
                if (!authenticateControl(writer, reader)) {
                    throw IOException(str(R.string.tor_control_cookie_auth_failed))
                }
                writer.write("SIGNAL SHUTDOWN\r\n")
                writer.flush()
                reader.readLine()
            }
            appendLog(str(R.string.tor_log_shutdown_sent))
        } catch (e: Exception) {
            appendLog(str(R.string.tor_log_control_shutdown_failed, e.message ?: ""))
        }
        // #53: destroy() alone used to be fire-and-forget — a tor
        // that ignored SHUTDOWN and SIGTERM kept the ports and the
        // next attempt could never bootstrap, with nothing in the
        // log saying so. Escalate and confirm, logging the result.
        val proc = process
        if (proc != null) {
            if (waitProcessExit(proc, 3_000)) {
                appendLog(str(R.string.tor_log_process_exited))
            } else {
                appendLog(str(R.string.tor_log_shutdown_timeout_destroy))
                try {
                    proc.destroy()
                } catch (_: Exception) {
                }
                if (waitProcessExit(proc, 2_000)) {
                    appendLog(str(R.string.tor_log_destroy_exited))
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appendLog(str(R.string.tor_log_destroy_timeout_force))
                    try {
                        proc.destroyForcibly()
                    } catch (_: Exception) {
                    }
                    if (waitProcessExit(proc, 2_000)) {
                        appendLog(str(R.string.tor_log_force_kill_exited))
                    } else {
                        appendLog(str(R.string.tor_log_force_kill_residual))
                    }
                } else {
                    // destroyForcibly needs API 26; on older devices
                    // there is no stronger signal to send.
                    appendLog(str(R.string.tor_log_destroy_residual))
                }
            }
        }
        process = null
        stopTransports()
        // #59: torrc carries the user's bridge lines in plain
        // text; it must not sit on disk between sessions.
        deleteTorrc()
    }

    /** Poll-based wait that works below API 26 too. */
    private fun waitProcessExit(proc: Process, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                proc.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(100)
            }
        }
        return try {
            proc.exitValue()
            true
        } catch (_: IllegalThreadStateException) {
            false
        }
    }

    private val stopLock = Any()

    @Volatile
    private var stopThread: Thread? = null

    /**
     * Begin stopping (or join the stop already in flight) and
     * return the thread doing it. Concurrent callers share one
     * teardown instead of racing two.
     */
    private fun beginStop(): Thread? {
        synchronized(stopLock) {
            // Join only a stop that is still tearing down. A
            // thread in its final bookkeeping (stopping already
            // false) must not be joined by a stop aimed at a Tor
            // that was restarted in the meantime.
            stopThread?.let {
                if (it.isAlive && _state.value.stopping) return it
            }
            if (!_state.value.running && process == null) {
                deleteTorrc()
                return null
            }
            // Invalidate any running supervisor before tearing
            // down, so it cannot mistake the shutdown for a
            // failed attempt.
            sessionId++
            expectedExit = true
            _state.update {
                it.copy(status = str(R.string.tor_stopping), stopping = true)
            }
            val t = thread(name = "tor-stop") {
                teardownAttempt()
                _state.update {
                    it.copy(
                        running = false,
                        bootstrap = -1,
                        status = str(R.string.tor_status_stopped),
                        testing = false,
                        stopping = false,
                        exitResult = null,
                        exitIsTor = null,
                        exitIp = null,
                        exitLocation = null,
                        exitLat = null,
                        exitLon = null,
                        connectedVia = null,
                        hops = emptyList()
                    )
                }
                synchronized(stopLock) {
                    if (stopThread === Thread.currentThread()) {
                        stopThread = null
                    }
                }
            }
            stopThread = t
            return t
        }
    }

    /** Fire-and-forget stop, kept for callers that cannot wait. */
    fun stop() {
        beginStop()
    }

    /**
     * Stop and wait until the tor process has actually exited
     * (#54). exitTorMode/disconnect use this so the phase only
     * turns OFF once Tor is really gone — no window where the UI
     * says OFF while the old process still holds the ports, and
     * a reconnect right after cannot collide with a dying Tor.
     */
    suspend fun stopAndWait() {
        val t = beginStop() ?: return
        withContext(Dispatchers.IO) {
            t.join()
        }
    }

    /**
     * Read a small JSON body with a hard size cap (#118): the
     * declared length is checked up front and the stream is cut
     * off past the cap, so a hijacked or broken response cannot
     * grow without bound in memory. The caller disconnects.
     */
    private fun readCappedBody(connection: HttpURLConnection): String {
        val cap = 64 * 1024
        val declared = connection.contentLength
        if (declared > cap) {
            throw IOException("response too large: $declared")
        }
        val bytes = connection.inputStream.use { input ->
            val buffer = ByteArray(cap + 1)
            var total = 0
            while (total <= cap) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read < 0) break
                total += read
            }
            if (total > cap) {
                throw IOException("response too large")
            }
            buffer.copyOf(total)
        }
        return String(bytes, Charsets.UTF_8)
    }

    /** GET https://check.torproject.org/api/ip through the Tor SOCKS port. */
    private fun queryExitIp(): Pair<Boolean, String?>? {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
        val connection =
            URL("https://check.torproject.org/api/ip").openConnection(proxy) as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 20_000
        // #118: explicit disconnect, capped body.
        val body = try {
            readCappedBody(connection)
        } finally {
            connection.disconnect()
        }
        val json = JSONObject(body)
        val isTor = json.optBoolean("IsTor")
        val ip = json.optString("IP").ifBlank { null }
        return isTor to ip
    }

    fun testExit() {
        if (_state.value.testing) return
        _state.update { it.copy(testing = true, exitResult = null) }
        thread(name = "tor-exit-test") {
            var exitIp: String? = null
            var isTor = false
            var failed = false
            val result = try {
                val answer = queryExitIp()
                isTor = answer?.first == true
                // #52: an exit that is not confirmed Tor must not
                // be written as "the exit" — no exitIp, no
                // geolocation, and the result line says so plainly.
                exitIp = if (isTor) answer?.second else null
                if (isTor) {
                    str(R.string.tor_exit_confirmed, exitIp ?: str(R.string.tor_unknown))
                } else {
                    str(R.string.tor_exit_not_confirmed)
                }
            } catch (e: Exception) {
                failed = true
                str(
                    R.string.tor_exit_test_failed,
                    "${e.javaClass.simpleName}: ${e.message}"
                )
            }
            appendLog(str(R.string.tor_log_exit_test, result))
            _state.update {
                it.copy(
                    testing = false,
                    exitResult = result,
                    exitIsTor = if (failed) it.exitIsTor else isTor,
                    exitIp = if (isTor) exitIp else null,
                    exitLocation = if (isTor) it.exitLocation else null,
                    exitLat = if (isTor) it.exitLat else null,
                    exitLon = if (isTor) it.exitLon else null
                )
            }
            // Geolocate the exit (through Tor as well) for the map
            // visual; failure just leaves the location empty and the
            // page shows the bare IP — never a guessed place.
            val ip = exitIp
            if (isTor && ip != null) {
                val geo = lookupLocation(ip)
                if (geo != null) {
                    appendLog(str(R.string.tor_log_exit_location, geo.display))
                    _state.update {
                        it.copy(
                            exitLocation = geo.display,
                            exitLat = geo.lat,
                            exitLon = geo.lon
                        )
                    }
                }
                if (isTor) refreshCircuit()
            }
        }
    }

    /**
     * Awaitable exit verification for the egress switch: the tunnel
     * is only ever pointed at Tor after this returns true, i.e.
     * after Tor's own check service confirms the SOCKS port really
     * exits through the Tor network. A few retries ride out the
     * first seconds after bootstrap, when circuits are still warm.
     */
    suspend fun verifyExit(): Boolean = withContext(Dispatchers.IO) {
        repeat(3) { attempt ->
            val ok = try {
                val answer = queryExitIp()
                val isTor = answer?.first == true
                // #52: only a confirmed-Tor exit may be recorded;
                // IsTor=false clears any earlier exit instead of
                // leaving it on the page as if verified.
                _state.update {
                    it.copy(
                        exitIp = if (isTor) answer?.second else null,
                        exitIsTor = isTor,
                        exitResult = if (isTor) {
                            str(
                                R.string.tor_exit_confirmed,
                                answer?.second ?: str(R.string.tor_unknown)
                            )
                        } else {
                            str(R.string.tor_exit_not_confirmed)
                        }
                    )
                }
                isTor
            } catch (e: Exception) {
                appendLog(
                    str(
                        R.string.tor_log_exit_verify_attempt_failed,
                        attempt + 1,
                        e.message ?: ""
                    )
                )
                false
            }
            if (ok) {
                appendLog(str(R.string.tor_log_exit_verify_confirmed))
                return@withContext true
            }
            if (attempt < 2) delay(1_500)
        }
        appendLog(str(R.string.tor_log_exit_verify_failed))
        false
    }

    /**
     * Country/city + coordinates for the EXIT ip, asked through
     * Tor SOCKS (1.7.26 #13). This used to query three providers
     * for every hop — guard and middle included, the first over
     * plaintext http — handing third parties the exact relay IPs
     * Tor exists to keep unlinked, all from the same exit at the
     * same moment. Now: guard/middle are never geolocated (their
     * IPs are not even resolved), and the exit — already public
     * to every site it visits — is asked of one https provider.
     */
    private fun lookupLocation(ip: String): GeoInfo? {
        val geo = lookupViaIpApiCo(ip)
        if (geo == null) {
            appendLog(str(R.string.tor_log_location_not_found))
        }
        return geo
    }

    private fun httpGetThroughTor(url: String): String {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
        val connection = URL(url).openConnection(proxy) as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        // #118: explicit disconnect, capped body (readCappedBody).
        return try {
            readCappedBody(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun lookupViaIpApiCo(ip: String): GeoInfo? = try {
        val json = JSONObject(httpGetThroughTor("https://ipapi.co/$ip/json/"))
        val country = json.optString("country_name")
        val city = json.optString("city")
        val lat = json.optDouble("latitude", Double.NaN)
        val lon = json.optDouble("longitude", Double.NaN)
        if (country.isBlank() || json.optBoolean("error", false)) {
            null
        } else {
            GeoInfo(
                country = country,
                display = if (city.isNotBlank() && city != country) {
                    "$country · $city"
                } else {
                    country
                },
                lat = if (lat.isNaN()) null else lat,
                lon = if (lon.isNaN()) null else lon
            )
        }
    } catch (e: Exception) {
        appendLog(str(R.string.tor_log_location_lookup_failed, e.message ?: ""))
        null
    }

    // ---- circuit → globe -------------------------------------------
    //
    // The 0.4.0 test build taught us how this chain breaks in the
    // field, so it is built defensively now:
    //   * it runs on its own trigger (bootstrap 100%), not as a
    //     side effect of the exit test;
    //   * the control-port reader understands the reply grammar
    //     (data blocks, continuations, error replies) instead of
    //     waiting for one exact success line — an error reply for
    //     one relay used to hang the whole read until the socket
    //     timed out and everything was dropped;
    //   * every relay is resolved independently (descriptor first,
    //     network-status entry as fallback; a relay that cannot be
    //     resolved keeps its nickname and the chain moves on);
    //   * hops are published as soon as their names are known;
    //     only the exit hop is geolocated (#13), so one slow
    //     lookup can no longer blank the route.

    private class ControlReply(val ok: Boolean, val data: List<String>)

    /**
     * Read one control-port reply. Terminal lines are "NNN " (a
     * space ends the reply, a dash continues it); "250+" opens a
     * data block closed by a lone "." line.
     */
    private fun readControlReply(reader: BufferedReader): ControlReply {
        val data = mutableListOf<String>()
        var inBlock = false
        while (true) {
            val line = reader.readLine()
                ?: throw IOException(str(R.string.tor_control_closed))
            when {
                line.startsWith("250+") -> inBlock = true
                inBlock && line == "." -> inBlock = false
                inBlock -> data += line
                line.length >= 4 && line[3] == ' ' &&
                    line.substring(0, 3).all { it.isDigit() } -> {
                    val code = line.substring(0, 3).toInt()
                    return ControlReply(code in 200..299, data)
                }

                line.length >= 4 && line[3] == '-' -> Unit // continuation line
                else -> data += line
            }
        }
    }

    /**
     * Read the live circuit and publish it for the globe: relay
     * names first (the path line under the globe), then the exit
     * hop's coordinates when geolocation answers. Safe to call
     * repeatedly — circuits rotate, and a refresh simply replaces
     * the hops.
     */
    fun refreshCircuit() {
        thread(name = "tor-circuit") {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", controlPort), 3_000)
                    socket.soTimeout = 6_000
                    val writer = socket.getOutputStream().bufferedWriter()
                    val reader = socket.getInputStream().bufferedReader()

                    fun send(command: String): ControlReply {
                        writer.write("$command\r\n")
                        writer.flush()
                        return readControlReply(reader)
                    }

                    if (!authenticateControl(writer, reader)) {
                        appendLog(str(R.string.tor_log_circuit_auth_failed))
                        return@thread
                    }
                    val circuits = send("GETINFO circuit-status")
                    if (!circuits.ok) {
                        appendLog(str(R.string.tor_log_circuit_unreadable))
                        return@thread
                    }
                    val relays = parseCircuitPath(circuits.data)
                    if (relays == null) {
                        appendLog(str(R.string.tor_log_circuit_none))
                        return@thread
                    }

                    // Names first: the path is visible even before
                    // any coordinate is known.
                    _state.update {
                        it.copy(
                            hops = relays.map { relay ->
                                Hop(relay.nickname ?: str(R.string.tor_relay_node), null, null)
                            }
                        )
                    }

                    // 1.7.26 #13: only the exit relay's IP is
                    // resolved, and only it is geolocated. Guard
                    // and middle keep their nicknames with no
                    // coordinates — their IPs never leave the
                    // device (they are not even looked up).
                    val exitIndex = relays.lastIndex
                    val exitIp = try {
                        relayIp(::send, relays[exitIndex])
                    } catch (e: Exception) {
                        appendLog(str(R.string.tor_log_circuit_exit_ip_failed, e.message ?: ""))
                        null
                    }
                    try {
                        send("QUIT")
                    } catch (_: Exception) {
                    }

                    if (exitIp != null) {
                        thread(name = "tor-circuit-geo") {
                            val geo = lookupLocation(exitIp)
                            if (geo != null) {
                                _state.update { current ->
                                    val hops = current.hops.toMutableList()
                                    if (exitIndex < hops.size) {
                                        hops[exitIndex] = hops[exitIndex].copy(
                                            place = geo.country,
                                            lat = geo.lat,
                                            lon = geo.lon
                                        )
                                    }
                                    current.copy(hops = hops)
                                }
                            }
                        }
                    }
                    appendLog(
                        str(
                            R.string.tor_log_circuit_path,
                            relays.joinToString(" → ") {
                                it.nickname ?: str(R.string.tor_relay_short)
                            }
                        )
                    )
                }
            } catch (e: Exception) {
                appendLog(str(R.string.tor_log_circuit_failed, e.message ?: ""))
            }
        }
    }

    /**
     * Pick the user circuit out of circuit-status: a BUILT line
     * whose path token starts with $, preferring circuits that are
     * not flagged internal (directory / hidden-service housekeeping).
     */
    private fun parseCircuitPath(lines: List<String>): List<RelayRef>? {
        val built = lines.filter { it.contains(" BUILT ") }
        val chosen = built.firstOrNull { !it.contains("IS_INTERNAL") }
            ?: built.firstOrNull()
            ?: return null
        val path = chosen.split(" ").firstOrNull { it.startsWith("$") }
            ?: return null
        val relays = path.split(",").map { entry ->
            RelayRef(
                fingerprint = entry.substringBefore("~").removePrefix("$"),
                nickname = entry.substringAfter("~", "").ifBlank { null }
            )
        }.filter { it.fingerprint.isNotBlank() }
        return relays.ifEmpty { null }
    }

    /**
     * One relay's IP: its descriptor ("router <nick> <ip> …") with
     * the network-status entry ("r <nick> … <ip> …") as fallback.
     * Bridge relays in particular may only answer one of the two.
     */
    private fun relayIp(
        send: (String) -> ControlReply,
        relay: RelayRef
    ): String? {
        val desc = try {
            send("GETINFO desc/id/${relay.fingerprint}")
        } catch (e: Exception) {
            null
        }
        if (desc != null && desc.ok) {
            val router = desc.data.firstOrNull { it.startsWith("router ") }
            val ip = router?.split(" ")?.getOrNull(2)
            if (ip != null) return ip
        }
        val ns = try {
            send("GETINFO ns/id/${relay.fingerprint}")
        } catch (e: Exception) {
            null
        }
        if (ns != null && ns.ok) {
            val entry = ns.data.firstOrNull { it.startsWith("r ") }
            val ip = entry?.split(" ")?.getOrNull(6)
            if (ip != null) return ip
        }
        return null
    }
}
