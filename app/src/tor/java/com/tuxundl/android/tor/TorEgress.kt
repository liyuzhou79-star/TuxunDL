package com.tuxundl.android.tor

import android.content.Context
import com.tuxundl.android.R
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.ConfigurationOverride
import com.tuxundl.android.core.model.ProxySort
import com.tuxundl.android.core.model.TunnelState
import com.tuxundl.android.util.withClash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Whole-device Tor mode (1.7.3): the state machine that points
 * the main tunnel at the Tor engine — and back.
 *
 * The ordering is the safety property, and it is enforced here,
 * in one place:
 *
 *   connect:  Tor starts → bootstrap 100% → the exit is verified
 *             to be Tor (IsTor via Tor's own check service) → only
 *             then is the egress marker written into the session
 *             override, which makes the core reload with GLOBAL
 *             reduced to the Tor SOCKS proxy alone. Until that
 *             moment the tunnel keeps whatever egress it had;
 *             there is no window where traffic is told "Tor" but
 *             sent anywhere else.
 *   disconnect / death: the marker is removed first (the core
 *             reloads back to the profile's own egress), Tor is
 *             stopped second. If the tor process dies on its own,
 *             [TorManager.onUnexpectedExit] lands here and does
 *             the same cut-back immediately; if this whole UI
 *             process dies, the tunnel is left pointing at a dead
 *             SOCKS port — connections fail, nothing goes direct —
 *             and the service-process watchdog disarms the marker
 *             from the heartbeat within seconds.
 */
object TorEgress {

    enum class Phase {
        OFF,
        STARTING,
        VERIFYING,
        ARMING,
        ACTIVE,
        FAILED,
        INTERRUPTED
    }

    data class State(
        val phase: Phase = Phase.OFF,
        val message: String? = null
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var connectSession = 0

    /**
     * Captured in [connect] so new status copy can come from
     * string resources even in paths (disconnect, recheck) that
     * receive no Context of their own.
     */
    @Volatile
    private var appContextRef: Context? = null

    private fun str(resId: Int, vararg args: Any): String =
        appContextRef?.getString(resId, *args) ?: ""

    val active: Boolean
        get() = _state.value.phase == Phase.ACTIVE

    init {
        TorManager.onUnexpectedExit = {
            // 1.7.26 #10: death mid-switch (STARTING with an
            // already-bootstrapped Tor, VERIFYING, ARMING) used to
            // be dropped because only ACTIVE was handled — the
            // connect flow then confirmed against a dead Tor and
            // reported ACTIVE while the watchdog quietly reverted
            // egress. Handle every in-flight phase: invalidate the
            // connect session so its remaining steps cannot arm or
            // claim success, cut egress back, and say so.
            when (_state.value.phase) {
                Phase.STARTING, Phase.VERIFYING, Phase.ARMING, Phase.ACTIVE -> {
                    connectSession++
                    scope.launch {
                        disarm()
                        _state.value = State(
                            Phase.INTERRUPTED,
                            str(R.string.tor_egress_unexpected_exit)
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    /**
     * Drive the full connect sequence. [ensureTunnel] is supplied
     * by the page: it makes sure the main tunnel is running
     * (profile present, VPN permission granted, service started)
     * and reports whether that worked.
     */
    fun connect(
        context: Context,
        mode: TorManager.Mode,
        customText: String,
        ensureTunnel: suspend () -> Boolean
    ) {
        if (_state.value.phase == Phase.ACTIVE ||
            _state.value.phase == Phase.STARTING ||
            _state.value.phase == Phase.VERIFYING ||
            _state.value.phase == Phase.ARMING
        ) {
            return
        }
        val appContext = context.applicationContext
        appContextRef = appContext
        val sid = ++connectSession
        scope.launch {
            try {
                // 1) Tor itself first. Reuse a running Tor only
                // when it was started with the same mode/bridges
                // and is not on its way down (#56): the old code
                // silently ignored the newly picked mode/bridge,
                // and a reconnect during shutdown verified the
                // exit against a dying process. Otherwise wait
                // for the old Tor to stop completely, then start
                // with the new parameters.
                when {
                    !TorManager.state.value.running -> {
                        _state.value = State(Phase.STARTING, str(R.string.tor_egress_starting))
                        TorManager.start(appContext, mode, customText)
                    }
                    TorManager.matchesParams(mode, customText) -> {
                        _state.value = State(Phase.STARTING, str(R.string.tor_egress_connecting))
                    }
                    else -> {
                        _state.value = State(
                            Phase.STARTING,
                            str(R.string.tor_restarting_new_settings)
                        )
                        try {
                            disarm()
                        } catch (_: Exception) {
                            // Marker unreadable right now; the
                            // arm step below rewrites it anyway.
                        }
                        TorManager.stopAndWait()
                        if (sid != connectSession) return@launch
                        _state.value = State(Phase.STARTING, str(R.string.tor_egress_starting))
                        TorManager.start(appContext, mode, customText)
                    }
                }
                if (!awaitTorConnected(sid)) {
                    // #57: an expired session's cleanup must not
                    // stop a newer session's Tor — disarm/stop and
                    // the FAILED write all live inside the guard
                    // (the confirm branch already did; this and the
                    // two branches below did not).
                    if (sid == connectSession) {
                        // 1.7.9 #18: take the reason BEFORE stopping
                        // — stopping rewrites the status and the
                        // real cause would be lost.
                        val reason = TorManager.state.value.status
                        TorManager.stopAndWait()
                        if (sid == connectSession) {
                            _state.value = State(Phase.FAILED, reason)
                        }
                    }
                    return@launch
                }
                if (sid != connectSession) return@launch

                // 2) Prove the exit is Tor before touching egress.
                _state.value = State(Phase.VERIFYING, str(R.string.tor_bootstrapped_verifying))
                if (!TorManager.verifyExit()) {
                    if (sid == connectSession) {
                        TorManager.stopAndWait()
                        if (sid == connectSession) {
                            _state.value = State(
                                Phase.FAILED,
                                str(R.string.tor_egress_verify_failed)
                            )
                        }
                    }
                    return@launch
                }
                if (sid != connectSession) return@launch

                // 3) Arm: the marker makes the next config load
                // exit via Tor only. Arming before the tunnel
                // (re)starts means even its first load is Tor-only.
                _state.value = State(Phase.ARMING, str(R.string.tor_egress_arming))
                arm()

                // 4) The tunnel itself must be up to carry it.
                if (!ensureTunnel()) {
                    if (sid == connectSession) {
                        disarm()
                        TorManager.stopAndWait()
                        if (sid == connectSession) {
                            _state.value = State(
                                Phase.FAILED,
                                str(R.string.tor_egress_tunnel_failed)
                            )
                        }
                    }
                    return@launch
                }

                // 5) Confirm the running core really flipped to
                // global (Tor-only) before claiming success.
                if (!confirmTorMode()) {
                    // 1.7.9 #17: disarm and stop live inside the
                    // session guard — an expired session must not
                    // clear a new session's marker or stop its Tor.
                    if (sid == connectSession) {
                        disarm()
                        TorManager.stopAndWait()
                        if (sid == connectSession) {
                            _state.value = State(
                                Phase.FAILED,
                                str(R.string.tor_egress_switch_failed_reverted)
                            )
                        }
                    }
                    return@launch
                }
                // 1.7.26 #10: last-moment liveness recheck — Tor
                // may have died between confirmation and here.
                val torAlive = TorManager.state.value.let {
                    it.running && it.bootstrap >= 100
                }
                if (sid == connectSession) {
                    if (torAlive) {
                        _state.value = State(Phase.ACTIVE)
                        // #58: ACTIVE is not fire-and-forget —
                        // watch that the marker and the process
                        // stay as claimed.
                        scope.launch { monitorActive(sid) }
                    } else {
                        disarm()
                        TorManager.stopAndWait()
                        if (sid == connectSession) {
                            _state.value = State(
                                Phase.FAILED,
                                str(R.string.tor_egress_died_before_switch)
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e // Real cancellation is not a switch failure
                // (same guard as 1.7.7 #7; TorEgress.scope is
                // normally never cancelled — this is a backstop).
            } catch (e: Exception) {
                // 1.7.9 #19: clear the marker, then initiate the
                // Tor stop, and only then report the failure. Each
                // cleanup step has its own try/catch so one failing
                // step cannot skip the rest; the FAILED state is
                // always the last line.
                if (sid == connectSession) {
                    try { disarm() } catch (_: Exception) { /* marker cleanup failure must not skip stopping Tor */ }
                    try { TorManager.stopAndWait() } catch (_: Exception) { /* stop failure must not skip reporting the failure */ }
                    if (sid == connectSession) {
                        _state.value = State(
                            Phase.FAILED,
                            str(
                                R.string.tor_egress_switch_failed,
                                e.message ?: str(R.string.tor_unknown)
                            )
                        )
                    }
                }
            }
        }
    }

    /** Poll TorManager until bootstrap completes or the attempt dies. */
    private suspend fun awaitTorConnected(sid: Int): Boolean {
        val deadline = System.currentTimeMillis() + 240_000
        while (System.currentTimeMillis() < deadline) {
            if (sid != connectSession) return false
            val snapshot = TorManager.state.value
            if (snapshot.bootstrap >= 100) return true
            if (!snapshot.running && snapshot.bootstrap < 0) return false
            delay(300)
        }
        return TorManager.state.value.bootstrap >= 100
    }

    /**
     * Poll until the switch is proven, not assumed (1.7.26 #9).
     * The old check only looked at mode == Global, so a tunnel
     * that was already in Global mode before arming "confirmed"
     * on the first poll — possibly before the reload landed, or
     * after a failed reload — while traffic still left through
     * the profile's own GLOBAL node. Confirmation now needs all
     * three: the armed marker is present in the session
     * override, the running core is in Global mode with GLOBAL
     * reduced to TUXUN-TOR alone (and selected), and Tor itself
     * is still alive. Anything unreadable counts as unconfirmed;
     * the timeout takes the existing failure path.
     */
    private suspend fun confirmTorMode(): Boolean {
        repeat(30) {
            val torAlive = TorManager.state.value.let {
                it.running && it.bootstrap >= 100
            }
            if (torAlive) {
                val confirmed = try {
                    withClash {
                        val armed = queryOverride(Clash.OverrideSlot.Session)
                            .tor?.enabled == true
                        if (!armed) {
                            false
                        } else if (queryTunnelState().mode != TunnelState.Mode.Global) {
                            false
                        } else {
                            val global = queryProxyGroup("GLOBAL", ProxySort.Default)
                            global.proxies.map { it.name } == listOf("TUXUN-TOR") &&
                                global.now == "TUXUN-TOR"
                        }
                    }
                } catch (e: Exception) {
                    false
                }
                if (confirmed) return true
            }
            delay(300)
        }
        return false
    }

    /**
     * User-initiated disconnect: egress back first, Tor second,
     * and OFF only once the process has actually exited (#54).
     * Until then the phase keeps its value with a stopping
     * message, so the page never claims OFF over a live Tor.
     */
    fun disconnect() {
        val sid = ++connectSession
        val phase = _state.value.phase
        if (phase != Phase.OFF) {
            _state.value = State(phase, str(R.string.tor_stopping))
        }
        scope.launch {
            try {
                disarm()
            } catch (_: Exception) {
                // Marker cleanup must not block stopping Tor.
            }
            TorManager.stopAndWait()
            // A reconnect during the wait owns the state now;
            // this disconnect must not clobber it back to OFF.
            if (sid == connectSession) {
                _state.value = State(Phase.OFF)
            }
        }
    }

    /**
     * Leave Tor mode from elsewhere (home mode selector): the
     * disarm is written before this returns, so a mode patch that
     * follows can never resurrect the marker from a stale snapshot.
     */
    suspend fun exitTorMode() {
        val sid = ++connectSession
        disarm()
        // #54: return only after Tor has really exited, so a mode
        // patch that follows cannot race a still-dying process.
        TorManager.stopAndWait()
        if (sid == connectSession) {
            _state.value = State(Phase.OFF)
        }
    }

    /**
     * ACTIVE recheck (#58): every 10 s, confirm the egress marker
     * is still armed and Tor is still alive. The watchdog can
     * disarm behind our back (stale heartbeat after sleep, a
     * heartbeat race), and the old code kept showing ACTIVE over
     * traffic that had already reverted to the profile exit.
     * A successful query that finds the marker gone, or a dead
     * Tor, ends the session as INTERRUPTED with a plain message.
     * Unreadable state (remote briefly down) needs two strikes in
     * a row, so a transient hiccup does not kill a healthy Tor.
     */
    private suspend fun monitorActive(sid: Int) {
        var unreadableStrikes = 0
        while (sid == connectSession && _state.value.phase == Phase.ACTIVE) {
            delay(10_000)
            if (sid != connectSession || _state.value.phase != Phase.ACTIVE) {
                return
            }
            val torAlive = TorManager.state.value.let {
                it.running && it.bootstrap >= 100 && !it.stopping
            }
            val armed = try {
                withClash {
                    queryOverride(Clash.OverrideSlot.Session).tor?.enabled == true
                }
            } catch (e: Exception) {
                null
            }
            if (sid != connectSession || _state.value.phase != Phase.ACTIVE) {
                return
            }
            when {
                torAlive && armed == true -> unreadableStrikes = 0
                armed == null && torAlive && ++unreadableStrikes < 2 -> Unit
                else -> {
                    val mySid = ++connectSession
                    try {
                        disarm()
                    } catch (_: Exception) {
                    }
                    TorManager.stopAndWait()
                    if (mySid == connectSession) {
                        _state.value = State(
                            Phase.INTERRUPTED,
                            str(R.string.tor_interrupted_recheck)
                        )
                    }
                    return
                }
            }
        }
    }

    /**
     * Housekeeping for page entry: if a previous UI process armed
     * egress and died before anyone cleaned up, and Tor is not
     * running now, clear the stale marker (the service watchdog
     * would catch it too; this just makes the page honest sooner).
     */
    fun sweepStaleArm() {
        if (active || TorManager.state.value.running) return
        scope.launch {
            try {
                val armed = withClash {
                    queryOverride(Clash.OverrideSlot.Session).tor?.enabled == true
                }
                if (armed) disarm()
            } catch (_: Exception) {
                // No remote service yet: nothing is routing either.
            }
        }
    }

    private suspend fun arm() {
        withClash {
            val override = queryOverride(Clash.OverrideSlot.Session)
            override.tor = ConfigurationOverride.TorEgress(
                enabled = true,
                socksPort = TorManager.socksPort
            )
            patchOverride(Clash.OverrideSlot.Session, override)
        }
    }

    private suspend fun disarm() {
        withClash {
            val override = queryOverride(Clash.OverrideSlot.Session)
            if (override.tor != null) {
                override.tor = null
                patchOverride(Clash.OverrideSlot.Session, override)
            }
        }
    }
}
