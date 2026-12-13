package com.tuxundl.android.service

import android.annotation.TargetApi
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.tuxundl.android.common.compat.pendingIntentFlags
import com.tuxundl.android.common.compat.registerReceiverCompat
import com.tuxundl.android.common.constants.Components
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.constants.Permissions
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.common.util.SplashTaskMarker
import com.tuxundl.android.core.Clash
import com.tuxundl.android.service.clash.ClashRuntime
import com.tuxundl.android.service.clash.clashRuntime
import com.tuxundl.android.service.clash.module.*
import com.tuxundl.android.service.model.AccessControlMode
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.cancelServiceJobs
import com.tuxundl.android.service.util.parseCIDR
import com.tuxundl.android.service.util.scrubUrl
import com.tuxundl.android.service.util.sendBroadcastSelf
import com.tuxundl.android.service.util.sendWidgetRefresh
import com.tuxundl.android.service.util.sendClashStarted
import com.tuxundl.android.service.util.sendClashStarting
import com.tuxundl.android.service.util.sendClashStopped
import com.tuxundl.android.service.util.sendOverrideChanged
import com.tuxundl.android.service.util.sendPrivacyNotificationChanged
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.net.InetSocketAddress

class TunService : VpnService() {
    private val self: TunService
        get() = this

    private var reason: String? = null

    // #1/#2: only the instance that won the run owns the shared state.
    // A rejected second instance must not stop the TUN, clear the flag,
    // or send "stopped" in onDestroy.
    private var ownsService = false

    // #8: "started" is sent once, on the first successful config load.
    private var startedBroadcastSent = false

    // Kill switch (1.7.23): set by onRevoke so the state machine never
    // re-establishes a TUN after the user/system took the VPN away.
    @Volatile
    private var revoked = false

    // Kill switch blackhole interface (1.7.23): established with the
    // same Builder as the normal TUN but never attached to the core,
    // so packets entering it go nowhere. Held here (not in a local)
    // so onRevoke/onDestroy can close it from the main thread.
    @Volatile
    private var blackholeFd: ParcelFileDescriptor? = null

    private val serviceJob = SupervisorJob()

    // #18: an uncaught error in the state machine must be logged and
    // handled in a controlled way (see runStateMachine), never crash
    // the process and silently close the blackhole interface.
    private val serviceScope = CoroutineScope(
        Dispatchers.Default + serviceJob +
            CoroutineExceptionHandler { _, e ->
                Log.e("TunService uncaught error: ${e.message}", e)
            }
    )

    // #34: latest startId, so a finishing round only stops itself
    // when no newer start command has superseded it.
    @Volatile
    private var lastStartId = 0

    @Volatile
    private var stateMachineFinished = false

    // #17: resident blackhole-intent receiver. Registered for the
    // whole service lifetime (not only inside the wait), so a
    // disconnect/recover tap that lands while the blackhole is being
    // established is recorded instead of broadcast to nobody. Intents
    // are only recorded while armed (death decided / persisted
    // blackhole being rebuilt, until the wait consumes one), so a
    // stale tap during a normal round cannot fire later.
    private val blackholeIntents = Channel<BlackholeWait>(Channel.UNLIMITED)

    @Volatile
    private var blackholeIntentsArmed = false

    private val blackholeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!blackholeIntentsArmed)
                return

            when (intent?.action) {
                Intents.ACTION_KILL_SWITCH_RECOVER ->
                    blackholeIntents.trySend(BlackholeWait.Recover)
                Intents.ACTION_CLASH_REQUEST_STOP ->
                    blackholeIntents.trySend(BlackholeWait.Disconnect)
            }
        }
    }

    private fun armBlackholeIntents() {
        if (blackholeIntentsArmed)
            return

        while (blackholeIntents.tryReceive().isSuccess) {
            // Drain intents from before this arming.
        }

        blackholeIntentsArmed = true
    }

    private fun disarmBlackholeIntents() {
        blackholeIntentsArmed = false

        while (blackholeIntents.tryReceive().isSuccess) {
            // Drain unconsumed intents.
        }
    }

    private fun stopSelfLatest() {
        val startId = lastStartId

        if (startId > 0)
            stopSelf(startId)
        else
            stopSelf()
    }

    @Volatile
    private var currentRuntime: ClashRuntime? = null

    /** How one connection round ended (1.7.23 state machine). */
    private sealed interface RoundOutcome {
        /** CloseModule fired: the user asked to stop. Never blackhole. */
        data object UserStop : RoundOutcome

        /**
         * The round died without the user asking. [tunEstablished] is
         * true only if tun.open() fully succeeded this round;
         * [tunOpenFailed] is true if death happened inside tun.open()
         * itself (establish rejected / startTun failed).
         */
        data class Death(
            val message: String?,
            val tunEstablished: Boolean,
            val tunOpenFailed: Boolean
        ) : RoundOutcome
    }

    private enum class BlackholeWait { Recover, Disconnect }

    private fun broadcastKillSwitchChanged() {
        sendBroadcastSelf(Intent(Intents.ACTION_KILL_SWITCH_CHANGED))
        // #187: entering/leaving the blackhole changes what the
        // home-screen widget must show, even with no UI alive.
        sendWidgetRefresh()
    }

    /** Clear persisted blackhole state and tell the UI, if it changed. */
    private fun clearBlackholeState() {
        val store = ServiceStore(self)
        val changed = store.killSwitchBlackhole ||
            store.killSwitchReason.isNotEmpty()

        store.killSwitchBlackhole = false
        store.killSwitchReason = ""

        if (changed)
            broadcastKillSwitchChanged()
    }

    private fun closeBlackholeFd() {
        blackholeFd?.let { runCatching { it.close() } }
        blackholeFd = null
    }

    /**
     * One connection round on a fresh clash runtime. A fresh runtime
     * per round is required: ConfigurationModule ends after a first
     * LoadFailed, and a critical module failure cancels the whole
     * runtime job, so neither can be reused for a recovery attempt.
     *
     * Normal round: tun.open() first, then wait for config (existing
     * behaviour). Recovery round ([recovery] = a blackhole fd is being
     * held): the blackhole keeps guarding while the config loads, and
     * only a Loaded event triggers tun.open(), whose establish()
     * atomically replaces the blackhole interface.
     */
    private suspend fun runRound(recovery: Boolean): RoundOutcome {
        val outcome = CompletableDeferred<RoundOutcome>()

        val runtime = serviceScope.clashRuntime {
            val store = ServiceStore(self)

            val close = install(CloseModule(self))
            val tun = install(TunModule(self))
            val config = install(ConfigurationModule(self))
            val network = install(NetworkObserveModule(self))

            if (store.dynamicNotification)
                install(DynamicNotificationModule(self))
            else
                install(StaticNotificationModule(self))

            install(AppListCacheModule(self))
            install(TimeZoneModule(self))

            var tunEstablished = false
            var openingTun = false

            fun complete(result: RoundOutcome) {
                outcome.complete(result)
            }

            try {
                if (!recovery) {
                    openingTun = true
                    tun.open()
                    openingTun = false
                    tunEstablished = true
                }

                while (currentCoroutineContext().isActive) {
                    val quit = select<Boolean> {
                        close.onEvent {
                            complete(RoundOutcome.UserStop)

                            true
                        }
                        config.onEvent { event ->
                            when (event) {
                                is ConfigurationModule.ConfigEvent.LoadFailed -> {
                                    complete(
                                        RoundOutcome.Death(
                                            message = event.message,
                                            tunEstablished = tunEstablished,
                                            tunOpenFailed = false
                                        )
                                    )

                                    true
                                }
                                ConfigurationModule.ConfigEvent.Loaded -> {
                                    var quit = false

                                    if (recovery && !tunEstablished) {
                                        if (revoked) {
                                            complete(RoundOutcome.UserStop)
                                            quit = true
                                        } else {
                                            try {
                                                openingTun = true
                                                tun.open()
                                                openingTun = false
                                                tunEstablished = true
                                            } catch (e: Exception) {
                                                // The blackhole fd is
                                                // still held, so the
                                                // state machine stays in
                                                // the blackhole instead
                                                // of leaking direct.
                                                complete(
                                                    RoundOutcome.Death(
                                                        message = e.message,
                                                        tunEstablished = false,
                                                        tunOpenFailed = true
                                                    )
                                                )
                                                quit = true
                                            }

                                            if (!quit && revoked) {
                                                TunModule.requestStop()
                                                complete(RoundOutcome.UserStop)
                                                quit = true
                                            }

                                            if (!quit) {
                                                // Interface replaced
                                                // atomically by the
                                                // establish() inside
                                                // tun.open(); now drop
                                                // the blackhole.
                                                clearBlackholeState()
                                                closeBlackholeFd()

                                                // The Loaded broadcast
                                                // reached the
                                                // notification module
                                                // while the blackhole
                                                // flag was still set, so
                                                // its render was
                                                // suppressed; trigger a
                                                // fresh render now.
                                                sendPrivacyNotificationChanged()
                                            }
                                        }
                                    }

                                    // #8: the service is only "started"
                                    // once the config has loaded (and, on
                                    // a recovery round, the TUN is back).
                                    if (!quit && !startedBroadcastSent) {
                                        startedBroadcastSent = true

                                        self.sendClashStarted()
                                    }

                                    quit
                                }
                            }
                        }
                        network.onEvent { n ->
                            if (Build.VERSION.SDK_INT in 22..28) @TargetApi(22) {
                                setUnderlyingNetworks(n?.let { arrayOf(it) })
                            }

                            false
                        }
                    }

                    if (quit) break
                }

                // Loop left because the runtime was cancelled without
                // an outcome (no-op if one was already completed).
                complete(
                    RoundOutcome.Death(
                        message = null,
                        tunEstablished = tunEstablished,
                        tunOpenFailed = openingTun
                    )
                )
            } catch (e: CancellationException) {
                // A critical module failure cancels this runtime job
                // and carries its message as the cause; a genuine
                // cancel (revoke/destroy) also lands here, but then
                // the outer state machine is cancelled too and its
                // await throws instead of acting on this outcome.
                complete(
                    RoundOutcome.Death(
                        message = e.cause?.message ?: e.message,
                        tunEstablished = tunEstablished,
                        tunOpenFailed = openingTun
                    )
                )
            } catch (e: Exception) {
                Log.e("Create clash runtime: ${e.message}", e)

                complete(
                    RoundOutcome.Death(
                        message = e.cause?.message ?: e.message,
                        tunEstablished = tunEstablished,
                        tunOpenFailed = openingTun
                    )
                )
            } finally {
                withContext(NonCancellable) {
                    tun.close()
                }

                complete(
                    RoundOutcome.Death(
                        message = null,
                        tunEstablished = tunEstablished,
                        tunOpenFailed = openingTun
                    )
                )
            }
        }

        currentRuntime = runtime
        runtime.launch()

        return outcome.await()
    }

    /**
     * Enter (or stay in) the blackhole: persist flag + reason, hold
     * a TUN that is never attached, then stop the core. Returns
     * false only when no blackhole interface could be established
     * and none was already held; the flag is retained and a regular
     * (non-foreground) alert is posted so it survives the service
     * stop.
     *
     * Order matters (#4): the blackhole is established BEFORE the
     * core TUN is stopped. establish() on the same VpnService
     * atomically replaces the old interface, so routes pass from
     * the core TUN straight to the blackhole with no direct-traffic
     * window in between. The old order (stop core, then establish)
     * left exactly that window — the kill switch leaking at the
     * moment it exists for. The outcome that led here completes
     * while the old runtime is still cleaning up; that is safe now
     * because the blackhole fd is held separately and neither
     * TunModule.requestStop nor the runtime's reset can close it,
     * and ClashRuntime joins its modules before releasing the
     * global lock, so cleanup cannot land on the recovery round.
     */
    private fun enterBlackhole(reasonText: String): Boolean {
        if (revoked)
            return false

        // #25: scrub once here, before the reason is persisted
        // or put on any notification, so a subscription URL in
        // the failure text never reaches storage or the shade.
        val reason = scrubUrl(self, reasonText)

        val store = ServiceStore(self)

        store.killSwitchBlackhole = true
        store.killSwitchReason = reason
        broadcastKillSwitchChanged()

        // A load still parsing in Go must not apply its config (and
        // revive listeners) after the blackhole is up (#3).
        Clash.invalidateLoad()

        if (blackholeFd != null) {
            // Already guarding (failed recovery): the interface is
            // already the blackhole, so stopping the core now opens
            // no window. Keep it, just refresh the alert.
            TunModule.requestStop()
            KillSwitchNotification.showForeground(self, reason)

            return true
        }

        val fd = try {
            buildTunBuilder(store, httpProxy = null, blackhole = true).establish()
        } catch (e: Exception) {
            Log.e("Kill switch blackhole establish failed: ${e.message}", e)

            null
        }

        if (fd == null) {
            // No blackhole could be established: stop the core
            // anyway (the alert below is the disclosure), rather
            // than leaving a half-dead core forwarding.
            TunModule.requestStop()
            // Detach the foreground notification first, or stopping
            // the service would remove the alert with it.
            runCatching {
                if (Build.VERSION.SDK_INT >= 24)
                    stopForeground(STOP_FOREGROUND_DETACH)
                else
                    @Suppress("DEPRECATION") stopForeground(false)
            }
            KillSwitchNotification.show(self, reason)

            return false
        }

        if (revoked) {
            runCatching { fd.close() }

            return false
        }

        blackholeFd = fd

        // The blackhole now owns the routes; only now stop the
        // core TUN/http listeners (#4).
        TunModule.requestStop()
        KillSwitchNotification.showForeground(self, reason)

        return true
    }

    /**
     * Wait in the blackhole for the user to recover or disconnect.
     * The receiver is resident (#17); this first consumes an intent
     * that already arrived while the blackhole was being established,
     * then waits for the next one.
     */
    private suspend fun waitInBlackhole(): BlackholeWait {
        try {
            blackholeIntents.tryReceive().getOrNull()?.let { return it }

            return blackholeIntents.receive()
        } finally {
            disarmBlackholeIntents()
        }
    }

    /**
     * Kill switch state machine (1.7.23). User stop and revoke always
     * stop normally and clear the blackhole; only an unexpected death
     * after the TUN was up (and with the switch on) enters it.
     */
    private suspend fun runStateMachine() {
        var firstRound = true

        var userStopRequested = false

        try {
            while (serviceScope.isActive && !revoked) {
              try {
                val store = ServiceStore(self)

                if (firstRound && store.killSwitchBlackhole) {
                    // Service (re)started with the blackhole persisted
                    // (process kill / reboot): rebuild it and wait,
                    // never auto-connect past the user.
                    firstRound = false

                    armBlackholeIntents()

                    if (!enterBlackhole(store.killSwitchReason)) {
                        disarmBlackholeIntents()
                        reason = scrubUrl(self, store.killSwitchReason)
                            .ifBlank { null }
                        break
                    }

                    when (waitInBlackhole()) {
                        BlackholeWait.Recover -> {
                            sendOverrideChanged()
                            continue
                        }
                        BlackholeWait.Disconnect -> {
                            userStopRequested = true
                            clearBlackholeState()
                            closeBlackholeFd()
                            break
                        }
                    }
                }

                firstRound = false

                when (val outcome = runRound(recovery = blackholeFd != null)) {
                    is RoundOutcome.UserStop -> {
                        userStopRequested = true
                        clearBlackholeState()
                        closeBlackholeFd()
                        break
                    }
                    is RoundOutcome.Death -> {
                        val message = outcome.message ?: "Unknown"
                        val switchOn = ServiceStore(self).privacyKillSwitch

                        // Blackhole only for a death the user did not
                        // ask for, with the switch on, after this
                        // round's TUN was up — or while already
                        // holding a blackhole from a failed recovery.
                        // tun.open() itself failing on a fresh round
                        // never blackholes: there is no interface to
                        // guard and another VPN may own it.
                        val canBlackhole = switchOn && !revoked &&
                            (blackholeFd != null ||
                                (outcome.tunEstablished && !outcome.tunOpenFailed))

                        if (canBlackhole) {
                            armBlackholeIntents()

                            if (!enterBlackhole(message)) {
                                disarmBlackholeIntents()
                                reason = scrubUrl(self, message)
                                break
                            }

                            when (waitInBlackhole()) {
                                BlackholeWait.Recover -> {
                                    // Trigger a config reload; the
                                    // fresh round's ConfigurationModule
                                    // also loads on start, and the
                                    // blackhole keeps guarding until
                                    // Loaded (see runRound).
                                    sendOverrideChanged()
                                    continue
                                }
                                BlackholeWait.Disconnect -> {
                                    userStopRequested = true
                                    clearBlackholeState()
                                    closeBlackholeFd()
                                    break
                                }
                            }
                        } else {
                            if (blackholeFd != null ||
                                ServiceStore(self).killSwitchBlackhole
                            ) {
                                clearBlackholeState()
                                closeBlackholeFd()
                            }

                            reason = outcome.message
                            break
                        }
                    }
                }
              } catch (e: CancellationException) {
                throw e
              } catch (e: Exception) {
                // #18: never let a state-machine error crash the
                // process (which would close the blackhole and leak
                // direct). Log it; if the kill switch is guarding,
                // stay in / re-enter the blackhole and wait for the
                // user, otherwise stop in a controlled way.
                Log.e("TunService state machine error: ${e.message}", e)

                val guarding = !userStopRequested && !revoked &&
                    runCatching {
                        ServiceStore(self).privacyKillSwitch &&
                            (blackholeFd != null ||
                                ServiceStore(self).killSwitchBlackhole)
                    }.getOrDefault(false)

                if (!guarding) {
                    if (!userStopRequested)
                        reason = e.message

                    break
                }

                try {
                    armBlackholeIntents()

                    if (!enterBlackhole(e.message ?: "Unknown")) {
                        disarmBlackholeIntents()
                        reason = e.message?.let { scrubUrl(self, it) }
                        break
                    }

                    when (waitInBlackhole()) {
                        BlackholeWait.Recover -> {
                            sendOverrideChanged()
                            continue
                        }
                        BlackholeWait.Disconnect -> {
                            userStopRequested = true
                            clearBlackholeState()
                            closeBlackholeFd()
                            break
                        }
                    }
                } catch (e2: CancellationException) {
                    throw e2
                } catch (e2: Exception) {
                    // Even the blackhole path failed: stop controlled.
                    // The persisted flag is left as-is so a sticky
                    // restart rebuilds the blackhole instead of
                    // connecting past the user.
                    Log.e("TunService blackhole recovery failed: ${e2.message}", e2)
                    disarmBlackholeIntents()
                    reason = e2.message ?: e.message
                    break
                }
              }
            }
        } catch (e: CancellationException) {
            // Revoke or destroy cancelled the scope; cleanup below and
            // in onDestroy. The persisted flag is deliberately left
            // as-is here: onRevoke/user-stop already cleared it, and
            // a plain process death must keep it for the restart.
            Log.d("TunService state machine cancelled")
        } finally {
            closeBlackholeFd()
        }

        stateMachineFinished = true
        stopSelfLatest()
    }

    override fun onCreate() {
        super.onCreate()

        if (StatusProvider.serviceRunning)
            return stopSelf()

        ownsService = true
        StatusProvider.serviceRunning = true

        // #17: resident receiver for the whole lifetime; armed only
        // around blackhole entry/wait (see blackholeReceiver).
        runCatching {
            registerReceiverCompat(
                blackholeReceiver,
                IntentFilter().apply {
                    addAction(Intents.ACTION_KILL_SWITCH_RECOVER)
                    addAction(Intents.ACTION_CLASH_REQUEST_STOP)
                },
                Permissions.RECEIVE_SELF_BROADCASTS,
                null
            )
        }.onFailure {
            Log.e("Register blackhole receiver failed: ${it.message}", it)
        }

        val store = ServiceStore(this)

        if (store.killSwitchBlackhole)
            armBlackholeIntents()

        // Record system lockdown for the settings UI (1.7.23).
        if (Build.VERSION.SDK_INT >= 29) {
            store.killSwitchSystemLockdown = isLockdownEnabled
        }

        StaticNotificationModule.createNotificationChannel(this)
        KillSwitchNotification.createNotificationChannel(this)

        if (store.killSwitchBlackhole)
            // #25: a reason persisted by an older build may not
            // have been scrubbed yet.
            KillSwitchNotification.showForeground(
                this,
                scrubUrl(this, store.killSwitchReason),
            )
        else
            StaticNotificationModule.notifyLoadingNotification(this)

        serviceScope.launch { runStateMachine() }
    }

    // Entry-animation replay signal (docs/design/splash-entry.md
    // section six): record the swipe-away marker only; the TUN and
    // core are untouched.
    override fun onTaskRemoved(rootIntent: Intent?) {
        SplashTaskMarker.markTaskRemoved(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId

        // #34: the state machine already finished before this start
        // command arrived; stop with this startId so the next start
        // creates a fresh instance instead of reviving a dead one.
        if (ownsService && stateMachineFinished) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // #8: only "starting" here — "started" waits for the first
        // config load (see runRound). A second startService call after
        // startup must not drag the UI back to "starting", and a
        // restart straight into the blackhole is not "starting".
        if (ownsService && !startedBroadcastSent &&
            !ServiceStore(this).killSwitchBlackhole
        )
            sendClashStarting()

        // Sticky (1.7.23, same as ClashService): if the system kills
        // the process, restart and either reconnect or re-enter the
        // blackhole instead of leaving a direct-traffic window. A
        // user stop goes through stopSelf and does not resurrect.
        return START_STICKY
    }

    override fun onRevoke() {
        if (ownsService) {
            // User/system took the VPN away: clear the blackhole and
            // stop normally, never re-establish to fight for it.
            // Cancelling the scope interrupts both a connection round
            // and a blackhole wait.
            revoked = true
            clearBlackholeState()
            closeBlackholeFd()
            TunModule.requestStop()
            serviceJob.cancel()
            stopSelfLatest()
        }

        super.onRevoke()
    }

    override fun onDestroy() {
        if (ownsService) {
            disarmBlackholeIntents()
            runCatching { unregisterReceiver(blackholeReceiver) }

            TunModule.requestStop()
            closeBlackholeFd()

            StatusProvider.serviceRunning = false

            sendClashStopped(reason)

            // #4: cancel only, never join on the main thread.
            serviceScope.cancelServiceJobs()

            Log.i("TunService destroyed: ${reason ?: "successfully"}")
        } else {
            Log.d("TunService destroyed without ownership, skipping cleanup")
        }

        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        currentRuntime?.requestGc()
    }

    /**
     * Shared TUN Builder construction for the normal interface and
     * the kill switch blackhole (1.7.23): same addresses, routes,
     * access control, DNS, MTU and session name. Differences: the
     * blackhole passes a null [httpProxy] (the core's HTTP listener
     * is stopped while blackholed) and forces full routes (#29):
     * bypassPrivateNetwork must not leave LAN/router traffic (and
     * router DNS) going direct while the blackhole claims to cut
     * everything. Access-control selection remains the documented
     * boundary in both cases.
     */
    private fun buildTunBuilder(
        store: ServiceStore,
        httpProxy: InetSocketAddress?,
        blackhole: Boolean = false
    ): Builder = Builder().apply {
        val bypassPrivate = store.bypassPrivateNetwork && !blackhole
        // Interface address
        addAddress(TUN_GATEWAY, TUN_SUBNET_PREFIX)
        if (store.allowIpv6) {
            addAddress(TUN_GATEWAY6, TUN_SUBNET_PREFIX6)
        }

        // Route
        if (bypassPrivate) {
            resources.getStringArray(R.array.bypass_private_route).map(::parseCIDR).forEach {
                addRoute(it.ip, it.prefix)
            }
            if (store.allowIpv6) {
                resources.getStringArray(R.array.bypass_private_route6).map(::parseCIDR).forEach {
                    addRoute(it.ip, it.prefix)
                }
            }

            // Route of virtual DNS
            addRoute(TUN_DNS, 32)
            if (store.allowIpv6) {
                addRoute(TUN_DNS6, 128)
            }
        } else {
            addRoute(NET_ANY, 0)
            if (store.allowIpv6) {
                addRoute(NET_ANY6, 0)
            }
        }

        // Access Control
        when (store.accessControlMode) {
            AccessControlMode.AcceptAll -> Unit
            AccessControlMode.AcceptSelected -> {
                (store.accessControlPackages + packageName).forEach {
                    runCatching { addAllowedApplication(it) }
                }
            }
            AccessControlMode.DenySelected -> {
                (store.accessControlPackages - packageName).forEach {
                    runCatching { addDisallowedApplication(it) }
                }
            }
        }

        // Blocking
        setBlocking(false)

        // Mtu
        setMtu(TUN_MTU)

        // Session Name
        setSession("Clash")

        // Virtual Dns Server
        addDnsServer(TUN_DNS)
        if (store.allowIpv6) {
            addDnsServer(TUN_DNS6)
        }

        // Open MainActivity
        setConfigureIntent(
            PendingIntent.getActivity(
                self,
                R.id.nf_vpn_status,
                Intent().setComponent(Components.MAIN_ACTIVITY),
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        )

        // Metered
        if (Build.VERSION.SDK_INT >= 29) {
            setMetered(false)
        }

        // System Proxy
        if (Build.VERSION.SDK_INT >= 29 && httpProxy != null) {
            setHttpProxy(
                ProxyInfo.buildDirectProxy(
                    httpProxy.address.hostAddress,
                    httpProxy.port,
                    HTTP_PROXY_BLACK_LIST + if (bypassPrivate) HTTP_PROXY_LOCAL_LIST else emptyList()
                )
            )
        }

        // Kill switch (1.7.23): never let other apps bypass the VPN
        // while it is on, even if the bypass switch was left on.
        if (store.allowBypass && !store.privacyKillSwitch && !blackhole) {
            allowBypass()
        }
    }

    private fun TunModule.open() {
        val store = ServiceStore(self)

        val httpProxy = if (Build.VERSION.SDK_INT >= 29 && store.systemProxy)
            listenHttp()
        else
            null

        if (Build.VERSION.SDK_INT >= 29 && store.systemProxy && httpProxy == null) {
            // #103: surface it instead of silently running without
            // the system proxy. reason is what onDestroy reports to
            // the UI as the stop/status cause; a later real failure
            // overwrites it. The error is also in the core log
            // (TunModule.listenHttp).
            reason = getString(R.string.system_proxy_start_failed)
        }

        val device = with(buildTunBuilder(store, httpProxy)) {
            TunModule.TunDevice(
                fd = establish()?.detachFd()
                    ?: throw NullPointerException("Establish VPN rejected by system"),
                stack = store.tunStackMode,
                gateway = "$TUN_GATEWAY/$TUN_SUBNET_PREFIX" + if (store.allowIpv6) ",$TUN_GATEWAY6/$TUN_SUBNET_PREFIX6" else "",
                portal = TUN_PORTAL + if (store.allowIpv6) ",$TUN_PORTAL6" else "",
                dns = if (store.dnsHijacking) NET_ANY else (TUN_DNS + if (store.allowIpv6) ",$TUN_DNS6" else ""),
            )
        }

        attach(device)
    }

    companion object {
        private const val TUN_MTU = 9000
        private const val TUN_SUBNET_PREFIX = 30
        private const val TUN_GATEWAY = "172.19.0.1"
        private const val TUN_SUBNET_PREFIX6 = 126
        private const val TUN_GATEWAY6 = "fdfe:dcba:9876::1"
        private const val TUN_PORTAL = "172.19.0.2"
        private const val TUN_PORTAL6 = "fdfe:dcba:9876::2"
        private const val TUN_DNS = TUN_PORTAL
        private const val TUN_DNS6 = TUN_PORTAL6
        private const val NET_ANY = "0.0.0.0"
        private const val NET_ANY6 = "::"

        private val HTTP_PROXY_LOCAL_LIST: List<String> = listOf(
            "localhost",
            "*.local",
            "127.*",
            "10.*",
            "172.16.*",
            "172.17.*",
            "172.18.*",
            "172.19.*",
            "172.2*",
            "172.30.*",
            "172.31.*",
            "192.168.*"
        )
        private val HTTP_PROXY_BLACK_LIST: List<String> = listOf(
            "*zhihu.com",
            "*zhimg.com",
            "*jd.com",
            "100ime-iat-api.xfyun.cn",
            "*360buyimg.com",
        )
    }
}
