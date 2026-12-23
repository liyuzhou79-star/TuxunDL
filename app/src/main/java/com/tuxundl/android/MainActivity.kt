package com.tuxundl.android

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.tuxundl.android.common.compat.getColorCompat
import com.tuxundl.android.common.compat.pendingIntentFlags
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.common.util.ticker
import com.tuxundl.android.core.Clash
import com.tuxundl.android.design.MainDesign
import com.tuxundl.android.design.model.DarkMode
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.scrubUrl
import com.tuxundl.android.tor.TorEntryProvider
import com.tuxundl.android.ui.DisclaimerScreen
import com.tuxundl.android.ui.HOME_BRICK_ALL_IDS
import com.tuxundl.android.ui.HOME_BRICK_DEFAULT_ORDER
import com.tuxundl.android.ui.MainScreen
import com.tuxundl.android.ui.MainUiState
import com.tuxundl.android.ui.OnboardingScreen
import com.tuxundl.android.ui.SplashEntryBars
import com.tuxundl.android.ui.SplashEntryGate
import com.tuxundl.android.ui.SplashEntryOverlay
import com.tuxundl.android.ui.SplashTaskWatcherService
import com.tuxundl.android.ui.TrafficSample
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.DailyTrafficStore
import com.tuxundl.android.util.ExitInfoLookup
import com.tuxundl.android.util.ImportLink
import com.tuxundl.android.util.createProfileFromImportLink
import com.tuxundl.android.util.importLinkErrorMessage
import com.tuxundl.android.util.parseImportLink
import com.tuxundl.android.util.TestSource
import com.tuxundl.android.util.ProxyScheduler
import com.tuxundl.android.util.SavedConnection
import com.tuxundl.android.util.SavedConnectionStore
import com.tuxundl.android.util.TrafficSampler
import com.tuxundl.android.util.UpdateAllTracker
import com.tuxundl.android.util.UpdateCheckCenter
import com.tuxundl.android.util.UpdateCheckResult
import com.tuxundl.android.util.UpdateCheckSnapshot
import com.tuxundl.android.util.summarizeQuality
import com.tuxundl.android.util.startClashService
import com.tuxundl.android.util.stopClashService
import com.tuxundl.android.util.withClash
import com.tuxundl.android.util.withProfile
import com.tuxundl.android.core.bridge.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import com.tuxundl.android.design.R as DesignR
import com.tuxundl.android.log.CrashLog

class MainActivity : BaseActivity<MainDesign>() {
    private val uiState = MainUiState()
    private val uiRequests = Channel<MainDesign.Request>(Channel.UNLIMITED)

    // Traffic sampling itself (counters, rates, the tiered 2-hour
    // history, daily totals, widget rates) lives in TrafficSampler
    // since 1.5.3: it ticks at application scope for as long as the
    // tunnel runs, independent of this activity and of visibility.
    // This activity only mirrors its snapshot into the UI state.

    // Per-day forwarded traffic (filesDir/traffic-daily.json). The
    // store is owned by TrafficSampler, which feeds it; this activity
    // reads it for the week / lifetime views (refreshDailyState).
    private lateinit var dailyTraffic: DailyTrafficStore

    // User-saved connection snapshots (filesDir/saved-connections.json).
    private lateinit var savedConnections: SavedConnectionStore

    // Exit-IP lookup for the home exit info card: one lookup per
    // connection session, re-run when the current node changes. The
    // key is "runningSince|nodeName"; a result that lands after the
    // key moved on is dropped.
    private var exitInfoKey: String? = null
    private var exitInfoJob: Job? = null

    // 1.7.44 perf: fetch coalescing. A fetch already in flight
    // absorbs further requests into one dirty flag and runs once
    // more when it lands, instead of queueing a full serial
    // re-query per event (cold start used to fetch twice: the
    // initial call plus the queued ActivityStart). All touched
    // on the main thread only.
    private var fetchJob: Job? = null
    private var fetchDirty = false
    private var fetchStartedAt = 0L
    private var lastFetchFinishedAt = 0L

    // 1.7.9 #24: a mode switch is in flight (the exit-Tor +
    // patch sequence now runs in its own coroutine). While one is
    // running, repeat taps on the mode selector are ignored so two
    // switches can never overlap and patch from a stale snapshot.
    // Set on the main thread, cleared in the coroutine's finally.
    private var modeSwitchInFlight = false

    // "Update all subscriptions" batch tracking for the power
    // circle's long-press quick menu (1.4.1): the same tracker the
    // profiles screen uses, so a batch fired from home produces the
    // same one-line summary when the last profile reports back.
    private val updateAllTracker = UpdateAllTracker { succeeded, failedNames, pruneMessages ->
        launch {
            var message = if (failedNames.isEmpty()) {
                getString(DesignR.string.toast_update_all_done, succeeded)
            } else {
                getString(
                    DesignR.string.toast_update_all_summary,
                    succeeded,
                    failedNames.size,
                    failedNames.joinToString(", "),
                )
            }
            // 1.7.50: skipped-node summaries ride along in the
            // batch summary instead of popping per profile.
            if (pruneMessages.isNotEmpty()) {
                message += "\n" + pruneMessages.joinToString("\n")
            }
            uiState.snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Long,
            )
        }
    }

    // #73: one failure surface for the event loop and its child
    // launches; the snackbar runs in a child coroutine so it
    // never blocks select.
    private fun showOperationFailed(e: Throwable) {
        launch {
            uiState.snackbarHostState.showSnackbar(
                message = getString(
                    R.string.operation_failed,
                    e.message ?: e.javaClass.simpleName,
                ),
                duration = SnackbarDuration.Long,
            )
        }
    }

    override suspend fun main() {
        // 1.7.15: only bind the store when the sampler actually
        // initialised it. 1.7.44 perf A1: init now runs on IO,
        // so await its readiness instead of assuming the store
        // already exists; when init failed the await never
        // completes, dailyTraffic stays uninitialised and every
        // read goes through the guards — never touch it bare.
        launch {
            dailyTraffic = TrafficSampler.awaitDailyStore()
            refreshDailyState()
        }
        savedConnections = SavedConnectionStore(filesDir.resolve("saved-connections.json"))

        // First-launch day for the easter egg's "days used" counter.
        if (uiStore.firstLaunchDay == 0L) {
            uiStore.firstLaunchDay = System.currentTimeMillis() / 86_400_000L
        }

        runCatching {
            withContext(Dispatchers.IO) {
                uiState.savedConnections = savedConnections.load()
            }
            refreshDailyState()
        }.onFailure { e ->
            if (e is CancellationException) throw e
            showOperationFailed(e)
        }

        // 1.7.15: the geo copy failed in MainApplication (hardening,
        // not a fix — the 1.7.13 cause is still undiagnosed). Say so
        // once, in a long Snackbar on the same channel as the other
        // startup notices; the home power button stays OFF, the
        // service simply never came up. Consumed here so a recreate
        // does not show it again.
        if (CrashLog.geoCopyFailure != null) {
            CrashLog.geoCopyFailure = null
            launch {
                uiState.snackbarHostState.showSnackbar(
                    message = getString(R.string.crash_geo_failed),
                    duration = SnackbarDuration.Long,
                )
            }
        }

        // 1.7.44 perf: fetch runs in its own coroutine (coalesced
        // with the ActivityStart already queued behind it), the
        // update check hops to IO itself, and the weekly backup
        // no longer blocks the event loop from starting.
        requestFetch()
        checkUpdateOnStartup()
        launch { maybeAutoBackup() }
        startTrafficAlertJob()

        // Keep the 1.5.4 proxy schedule aligned whenever the app
        // opens: re-arm the next alarm, and reconcile the night
        // mode window in the background (it binds the remote
        // service on demand, so it must not block the event loop).
        runCatching { ProxyScheduler.reschedule(this) }.onFailure { e ->
            if (e is CancellationException) throw e
            showOperationFailed(e)
        }
        launch {
            // Background reconcile: fail silently, never crash home.
            runCatching {
                ProxyScheduler.reconcileNight(this@MainActivity)
            }.onFailure { e ->
                if (e is CancellationException) throw e
            }
        }

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    runCatching {
                    when (it) {
                        Event.ClashStarting -> {
                            // #8: the service is loading the config
                            // (and, for VPN mode, building the TUN) —
                            // show "connecting" until ClashStart lands.
                            uiState.clashStarting = true
                        }
                        Event.ClashStart -> {
                            uiState.clashStarting = false
                            uiStore.runningSince = System.currentTimeMillis()
                            com.tuxundl.android.util.Haptics.buzz(
                                this@MainActivity,
                                uiStore,
                                com.tuxundl.android.util.Haptics.Kind.Success,
                            )
                            resetSessionStats()
                            requestFetch()
                            TuxunWidgetProvider.requestUpdate(this@MainActivity)
                        }
                        Event.ClashStop -> {
                            uiState.clashStarting = false
                            uiStore.runningSince = 0L
                            com.tuxundl.android.util.Haptics.buzz(
                                this@MainActivity,
                                uiStore,
                                com.tuxundl.android.util.Haptics.Kind.Disconnect,
                            )
                            resetSessionStats()
                            uiState.trafficSamples = emptyList()
                            requestFetch()
                            TuxunWidgetProvider.requestUpdate(this@MainActivity)
                        }
                        // Returning to the home page refreshes it,
                        // debounced against a fetch that just ran
                        // (the cold-start ActivityStart queued
                        // behind the initial fetch is the same
                        // refresh, not a second one).
                        Event.ActivityStart -> requestFetch(debounce = true)
                        Event.ServiceRecreated,
                        Event.ProfileLoaded, Event.ProfileChanged ->
                            requestFetch()
                        else -> Unit
                    }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        uiState.clashStarting = false
                        showOperationFailed(e)
                    }
                }
                uiRequests.onReceive {
                    runCatching {
                    when (it) {
                        MainDesign.Request.ToggleStatus -> {
                            if (clashRunning)
                                stopClashService()
                            else
                                startClash()
                        }
                        is MainDesign.Request.SetMode -> {
                            // 1.7.9 #24: the whole switch runs in its
                            // own coroutine — exitTorMode() can block
                            // indefinitely on the service binding, and
                            // waiting for it here used to freeze the
                            // whole home event loop. The four steps
                            // keep their original order inside the
                            // coroutine; the main loop returns to
                            // select immediately.
                            if (modeSwitchInFlight) {
                                // A switch is already running; it
                                // lands the UI when it finishes.
                                // Swallow the repeat tap silently.
                            } else {
                                modeSwitchInFlight = true
                                val targetMode = it.mode
                                launch {
                                    try {
                                        // Leaving Tor mode: disarm the
                                        // Tor egress first and wait
                                        // for it, so the mode patch
                                        // below can never resurrect
                                        // the Tor marker from a stale
                                        // snapshot.
                                        if (uiState.torActive) {
                                            try {
                                                TorEntryProvider.create()
                                                    .exitTorMode(this@MainActivity)
                                                uiState.torActive = false
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                // Exit failed: stay on
                                                // the old mode, patch
                                                // nothing.
                                                launch {
                                                    uiState.snackbarHostState.showSnackbar(
                                                        message = getString(
                                                            DesignR.string.tor_exit_failed,
                                                            e.message
                                                                ?: e.javaClass.simpleName,
                                                        ),
                                                        duration = SnackbarDuration.Long,
                                                    )
                                                }
                                                return@launch
                                            }
                                        }

                                        try {
                                            withClash {
                                                val o = queryOverride(
                                                    Clash.OverrideSlot.Session,
                                                )

                                                o.mode = targetMode

                                                patchOverride(
                                                    Clash.OverrideSlot.Session,
                                                    o,
                                                )
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            // Patch failed: the mode
                                            // was not written, so the
                                            // UI keeps the old one.
                                            launch {
                                                uiState.snackbarHostState.showSnackbar(
                                                    message = getString(
                                                        DesignR.string.mode_switch_failed,
                                                        e.message
                                                            ?: e.javaClass.simpleName,
                                                    ),
                                                    duration = SnackbarDuration.Long,
                                                )
                                            }
                                            return@launch
                                        }

                                        uiState.mode = targetMode

                                        launch {
                                            uiState.snackbarHostState.showSnackbar(
                                                message = getString(DesignR.string.mode_switch_tips),
                                                duration = SnackbarDuration.Short,
                                            )
                                        }
                                    } finally {
                                        modeSwitchInFlight = false
                                    }
                                }
                            }
                        }
                        MainDesign.Request.OpenTor -> {
                            TorEntryProvider.create().launch(this@MainActivity)
                        }
                        MainDesign.Request.OpenProxy ->
                            startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenProfiles ->
                            startActivity(ProfilesActivity::class.intent)
                        MainDesign.Request.OpenProviders ->
                            startActivity(ProvidersActivity::class.intent)
                        MainDesign.Request.OpenLogs -> {
                            if (LogcatService.running) {
                                startActivity(LogcatActivity::class.intent)
                            } else {
                                startActivity(LogsActivity::class.intent)
                            }
                        }
                        MainDesign.Request.OpenSettings ->
                            startActivity(SettingsActivity::class.intent)
                        MainDesign.Request.OpenHelp ->
                            startActivity(HelpActivity::class.intent)
                        MainDesign.Request.OpenAbout ->
                            uiState.aboutVersion = queryAppVersionName()
                        MainDesign.Request.TestCurrentGroup -> {
                            val group = uiState.mainGroupName

                            if (group != null && !uiState.testingNode) {
                                uiState.testingNode = true

                                launch {
                                    try {
                                        withClash {
                                            healthCheck(
                                                group,
                                                TestSource.effectiveUrl(uiStore.testSourceUrl),
                                            )
                                        }
                                        fetchCurrentNode()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        // Core stopped mid-test: keep last delay.
                                        showOperationFailed(e)
                                    } finally {
                                        uiState.testingNode = false
                                    }
                                }
                            }
                        }
                        MainDesign.Request.TestAllGroups -> {
                            if (!uiState.testingAll) {
                                uiState.testingAll = true

                                launch {
                                    try {
                                        val names = withClash {
                                            queryProxyGroupNames(false)
                                        }

                                        // #49: each group gets its own
                                        // 15 s budget. A slow group used
                                        // to block every group after it
                                        // (serial await, no timeout);
                                        // now it counts as failed and
                                        // the next group still runs.
                                        var failedGroups = 0
                                        for (name in names) {
                                            val done = try {
                                                withTimeoutOrNull(15_000) {
                                                    withClash {
                                                        healthCheck(
                                                            name,
                                                            TestSource.effectiveUrl(uiStore.testSourceUrl),
                                                        )
                                                    }
                                                    true
                                                }
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                // Core stopped mid-test
                                                // for this group: keep its
                                                // last delays, move on.
                                                null
                                            }
                                            if (done == null) failedGroups++
                                        }

                                        fetchCurrentNode()

                                        if (failedGroups > 0) {
                                            uiState.snackbarHostState.showSnackbar(
                                                message = getString(
                                                    R.string.test_all_some_groups_failed,
                                                    failedGroups,
                                                ),
                                                duration = SnackbarDuration.Short,
                                            )
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        // Core stopped mid-test: keep last delays.
                                        showOperationFailed(e)
                                    } finally {
                                        uiState.testingAll = false
                                    }
                                }
                            }
                        }
                        MainDesign.Request.UpdateAllProfiles -> {
                            // Same target set and firing loop as the
                            // profiles screen's "update all"; the
                            // tracker turns the per-profile callbacks
                            // into one summary (see onFinished above).
                            // A batch already in flight swallows
                            // repeat taps.
                            if (!updateAllTracker.isActive) {
                                var targetCount = -1

                                try {
                                    withProfile {
                                        val targets = queryAll().filter { p ->
                                            p.imported && p.type != Profile.Type.File
                                        }

                                        targetCount = targets.size
                                        updateAllTracker.begin(
                                            targets.map { it.uuid },
                                        )
                                        targets.forEach { p -> update(p.uuid) }
                                    }
                                } catch (e: CancellationException) {
                                    updateAllTracker.abandon()
                                    throw e
                                } catch (e: Exception) {
                                    // Firing the updates failed midway:
                                    // abandon the batch so no summary
                                    // is ever shown for it.
                                    updateAllTracker.abandon()
                                    targetCount = -1
                                    showOperationFailed(e)
                                }

                                if (targetCount == 0) {
                                    launch {
                                        uiState.snackbarHostState.showSnackbar(
                                            message = getString(
                                                DesignR.string.toast_update_all_none,
                                            ),
                                            duration = SnackbarDuration.Short,
                                        )
                                    }
                                }
                            }
                        }
                        MainDesign.Request.DismissUpdate -> {
                            uiState.updateInfo?.let {
                                uiStore.dismissedUpdate = it.version
                            }
                            uiState.updateInfo = null
                        }
                        MainDesign.Request.OpenTrafficAdvanced -> {
                            refreshDailyState()
                            uiState.showTrafficAdvanced = true
                        }
                        MainDesign.Request.SaveCurrentConnection -> {
                            if (clashRunning) {
                                val summary = summarizeQuality(uiState.delaySamples)

                                savedConnections.add(
                                    SavedConnection(
                                        id = SavedConnection.newId(),
                                        savedAtMillis = System.currentTimeMillis(),
                                        profileName = uiState.profileName ?: "",
                                        nodeName = uiState.currentNodeName ?: "",
                                        durationMillis = uiState.connectedMillis,
                                        upBytes = uiState.sessionUpBytes,
                                        downBytes = uiState.sessionDownBytes,
                                        avgDelayMs = summary.avgDelayMs,
                                        jitterMs = summary.jitterMs,
                                        failRate = summary.failRate,
                                        rating = summary.rating.name,
                                    ),
                                )
                                uiState.savedConnections = savedConnections.snapshot()
                            }
                        }
                        is MainDesign.Request.DeleteSavedConnection -> {
                            savedConnections.remove(it.id)
                            uiState.savedConnections = savedConnections.snapshot()
                        }
                        is MainDesign.Request.SetBrickOrder -> {
                            uiStore.brickOrder = it.order
                            uiState.brickOrder = parseBrickOrder(it.order)
                        }
                        is MainDesign.Request.SetCardOrder -> {
                            uiStore.homeCardOrder = it.order
                            uiState.cardOrder = parseCardOrder(it.order)
                        }
                    }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        showOperationFailed(e)
                    }
                }
                // 1.7.44 perf (B6): the per-second UI sync only
                // runs while the home page is actually started;
                // under a sub-page it used to keep mirroring
                // sampler state into a screen nobody could see.
                // ActivityStart/ActivityStop events rebuild this
                // select, so the clause follows visibility, and
                // the traffic alert keeps its own low-frequency
                // job (startTrafficAlertJob) either way.
                if (clashRunning && activityStarted) {
                    ticker.onReceive {
                        // Per-second sync: keep the old numbers on
                        // failure instead of crashing or spamming
                        // a snackbar every tick.
                        runCatching { syncTraffic() }.onFailure { e ->
                            if (e is CancellationException) throw e
                        }
                    }
                }
            }
        }
    }

    /**
     * Ask for a home-state refresh (1.7.44 perf). Requests that
     * arrive while a fetch is running only mark it dirty — one
     * extra pass runs when it lands, however many events piled
     * up — and a debounced request (ActivityStart) that lands
     * within [FETCH_DEBOUNCE_MS] of a fetch starting or finishing
     * is the same refresh, not a new one. State-changing events
     * (start/stop/profile) never debounce.
     */
    private fun requestFetch(debounce: Boolean = false) {
        val now = System.currentTimeMillis()
        if (fetchJob?.isActive == true) {
            if (!debounce || now - fetchStartedAt >= FETCH_DEBOUNCE_MS) {
                fetchDirty = true
            }
            return
        }
        if (debounce && now - lastFetchFinishedAt < FETCH_DEBOUNCE_MS) {
            return
        }
        fetchJob = launch {
            do {
                fetchDirty = false
                fetchStartedAt = System.currentTimeMillis()
                fetchOnce()
                lastFetchFinishedAt = System.currentTimeMillis()
            } while (fetchDirty)
        }
    }

    private suspend fun fetchOnce() {
        // #73: a remote failure keeps the old home state and
        // toasts instead of crashing the event loop.
        runCatching {
        uiState.clashRunning = clashRunning
        uiState.runningSince = uiStore.runningSince
        // 1.7.44 perf: prefs writes only when the value moved —
        // every fetch used to rewrite the widget keys (and the
        // alert bookkeeping below) even when nothing changed.
        if (uiStore.widgetRunning != clashRunning) {
            uiStore.widgetRunning = clashRunning
        }

        if (!clashRunning) {
            uiState.connectedMillis = 0L
        }

        uiState.showTraffic = uiStore.showTrafficCard
        uiState.showProxy = uiStore.showProxyCard
        uiState.showProfile = uiStore.showProfileCard
        uiState.showProviders = uiStore.showProvidersCard
        uiState.showTrafficMonitor = uiStore.showTrafficMonitorCard
        uiState.cardOrder = parseCardOrder(uiStore.homeCardOrder)
        uiState.brickOrder = parseBrickOrder(uiStore.brickOrder)

        // 1.7.44 perf: the independent remote queries run in
        // parallel instead of five serial Binder round-trips
        // (tunnel state, providers, active profile, current
        // node), and the kill-switch flags are read on IO here
        // instead of synchronously in composition. UI state is
        // only written once every query has landed, so a
        // failure still keeps the old home state whole.
        coroutineScope {
            val stateDeferred = async { withClash { queryTunnelState() } }
            val providersDeferred = async { withClash { queryProviders() } }
            val profileDeferred = async { withProfile { queryActive() } }
            val killSwitchDeferred = async(Dispatchers.IO) {
                runCatching {
                    val store = ServiceStore(this@MainActivity)
                    store.killSwitchBlackhole to store.killSwitchReason
                }.getOrDefault(false to "")
            }
            val nodeDeferred = async { queryCurrentNode() }

            val state = stateDeferred.await()
            val providers = providersDeferred.await()
            val profile = profileDeferred.await()
            val (blackhole, blackholeReason) = killSwitchDeferred.await()
            applyCurrentNode(nodeDeferred.await())

            uiState.mode = state.mode
            uiState.hasProviders = providers.isNotEmpty()
            uiState.killSwitchBlackhole = blackhole
            uiState.killSwitchReason = blackholeReason

            val torEntry = TorEntryProvider.create()
            uiState.torAvailable = torEntry.available
            uiState.torActive = torEntry.available && torEntry.isActive(this@MainActivity)

            uiState.profileName = profile?.name
            uiState.subUpload = profile?.upload ?: 0L
            uiState.subDownload = profile?.download ?: 0L
            uiState.subTotal = profile?.total ?: 0L
            uiState.subExpire = profile?.expire ?: 0L
        }

        evaluateTrafficAlert()

        refreshExitInfo()
        }.onFailure { e ->
            if (e is CancellationException) throw e
            showOperationFailed(e)
        }
    }

    /**
     * Low-frequency cadence split out of the per-second ticker
     * (1.7.44 perf, B6): the traffic alert re-reads the
     * subscription every 30 s and the week/lifetime views every
     * 60 s, both only while the tunnel runs — exactly the old
     * tick counts — but now independent of whether the home
     * page is started, so gating the ticker never silences the
     * alert while a sub-page is open.
     */
    private fun startTrafficAlertJob() {
        launch {
            var cycle = 0
            while (isActive) {
                delay(30_000)
                if (!clashRunning) continue
                cycle++
                runCatching {
                    val profile = withProfile { queryActive() }

                    if (profile != null) {
                        uiState.profileName = profile.name
                        uiState.subUpload = profile.upload
                        uiState.subDownload = profile.download
                        uiState.subTotal = profile.total
                        uiState.subExpire = profile.expire
                    }

                    evaluateTrafficAlert()
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                }
                if (cycle % 2 == 0) {
                    runCatching { refreshDailyState() }.onFailure { e ->
                        if (e is CancellationException) throw e
                    }
                }
            }
        }
    }

    /** Stored order first; any known key missing from it keeps the default tail order. */
    private fun parseCardOrder(stored: String): List<String> {
        val parsed = stored.split(",")
            .map { it.trim() }
            .filter { it in HOME_CARD_KEYS }
            .distinct()

        return parsed + HOME_CARD_KEYS.filter { it !in parsed }
    }

    /**
     * Parse a stored brick order. The known-id set and the default
     * order both come from the single definition in HomeBricks.kt.
     * A stored order is honoured exactly as written (older versions
     * stored every brick); only an empty/unusable value falls back
     * to the current default set.
     */
    private fun parseBrickOrder(stored: String): List<String> {
        val parsed = stored.split(",")
            .map { it.trim() }
            .filter { it in HOME_BRICK_ALL_IDS }
            .distinct()

        return parsed.ifEmpty { HOME_BRICK_DEFAULT_ORDER }
    }

    /**
     * Per-session UI counters behind the advanced traffic panel;
     * reset on start/stop. (The sampler clears its own recorded
     * history on the same transitions; these are the UI mirrors.)
     */
    private fun resetSessionStats() {
        uiState.sessionUpBytes = 0L
        uiState.sessionDownBytes = 0L
        uiState.stallCount = 0
        uiState.delaySamples = emptyList()
        uiState.delayHistory = emptyList()
        uiState.historyPoints = emptyList()
        uiState.disconnectTimes = emptyList()
    }

    /**
     * Find the main Selector group (the first one, like the proxy screen
     * lists them) and mirror its current node + delay into the UI state
     * for the home screen's node tile.
     */
    private suspend fun fetchCurrentNode() {
        applyCurrentNode(queryCurrentNode())
    }

    private suspend fun queryCurrentNode(): Triple<String, String, Int>? {
        return runCatching {
            withClash {
                var found: Triple<String, String, Int>? = null

                for (name in queryProxyGroupNames(false)) {
                    val group = queryProxyGroup(name, uiStore.proxySort)

                    if (group.type == "Selector") {
                        val delay = group.proxies
                            .firstOrNull { it.name == group.now }?.delay ?: -1

                        found = Triple(name, group.now, delay)
                        break
                    }
                }

                found
            }
        }.onFailure { e ->
            if (e is CancellationException) throw e
        }.getOrNull()
    }

    private fun applyCurrentNode(result: Triple<String, String, Int>?) {
        uiState.mainGroupName = result?.first
        uiState.currentNodeName = result?.second
        uiState.currentNodeDelay = result?.third ?: -1
        val nodeName = result?.second ?: ""
        if (uiStore.widgetNodeName != nodeName) {
            uiStore.widgetNodeName = nodeName
        }
    }

    /**
     * Update state on the home screen (1.6.0): everything renders
     * from [UpdateCheckCenter]'s single shared snapshot — the same
     * state Settings reads — so the home card can never disagree
     * with a Settings check again. The last known verdict is applied
     * instantly (it survives process death), a throttled automatic
     * check refreshes it in the background, and the collector keeps
     * mirroring later results (e.g. a manual check run from
     * Settings) for the rest of this activity's life.
     */
    private fun checkUpdateOnStartup() {
        // TV Beta: no update checks. The checker only knows the
        // phone line's tags, so it could only ever misreport here;
        // TV updates are sideloaded installs of newer Beta APKs.
        if (BuildConfig.IS_TV) return

        launch {
            runCatching {
                // 1.7.44 perf: peek hydrates from prefs + the
                // notes file; that read belongs on IO, not the
                // main thread's first frames. The automatic
                // check then reuses this snapshot instead of
                // reading both a second time.
                val (current, snapshot) = withContext(Dispatchers.IO) {
                    val version = packageManager
                        .getPackageInfo(packageName, 0).versionName
                        ?: return@withContext null
                    version to UpdateCheckCenter.peek(
                        this@MainActivity, version,
                    )
                } ?: return@runCatching

                applyUpdateSnapshot(snapshot)
                UpdateCheckCenter.check(
                    this@MainActivity,
                    current,
                    manual = false,
                )
            }.onFailure { e ->
                if (e is CancellationException) throw e
            }
        }

        launch {
            runCatching {
                UpdateCheckCenter.state.collect { snapshot ->
                    applyUpdateSnapshot(snapshot)
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
            }
        }
    }

    /**
     * Mirror one shared snapshot onto the home card / full-screen
     * page. A newer release lights the card and — once per version
     * per launch, unless the user already dismissed that version —
     * the page. A definitive up-to-date retires a card an earlier
     * check lit; a failure changes nothing here (the last successful
     * verdict stands, and Settings shows the failure itself).
     */
    private fun applyUpdateSnapshot(snapshot: UpdateCheckSnapshot) {
        when (val result = snapshot.result) {
            is UpdateCheckResult.UpdateAvailable -> {
                val info = result.info

                // A dismissed version wins over everything: no card, no page.
                if (uiStore.dismissedUpdate != info.version) {
                    uiState.updateInfo = info

                    if (fullScreenUpdateShownFor != info.version) {
                        fullScreenUpdateShownFor = info.version
                        uiState.updatePageInfo = info
                    }
                } else {
                    uiState.updateInfo = null
                }
            }

            is UpdateCheckResult.UpToDate -> {
                uiState.updateInfo = null
            }

            is UpdateCheckResult.Failed, null -> Unit
        }
    }

    /**
     * Weekly automatic backup (1.3.5): if the user enabled it on the
     * backup screen and the last automatic backup is over 7 days old
     * (or never ran), write one into filesDir/backups at startup.
     * Best-effort — any failure is swallowed so startup never breaks,
     * and the profile service is only touched when a backup is due.
     */
    private suspend fun maybeAutoBackup() {
        runCatching {
            if (com.tuxundl.android.util.isAutoBackupDue(uiStore)) {
                val profiles = withProfile { queryAll() }
                val versionName = packageManager
                    .getPackageInfo(packageName, 0).versionName ?: ""

                withContext(Dispatchers.IO) {
                    com.tuxundl.android.util.runAutoBackupIfDue(
                        this@MainActivity,
                        uiStore,
                        profiles,
                        versionName,
                    )
                }
            }
        }.onFailure { e ->
            if (e is CancellationException) throw e
        }
    }

    /** Push the stored daily totals into the home-screen state. */
    private fun refreshDailyState() {
        // 1.7.15: when the sampler never initialised, there is no
        // store to read — leave the zero snapshot alone and let the
        // traffic views show their empty state. The isInitialized
        // check covers A1's async init: the store can be ready
        // before the await above has bound it here.
        if (!TrafficSampler.isDailyStoreReady() ||
            !::dailyTraffic.isInitialized
        ) return
        // The sampler may finish initialising after main() looked
        // (its init no longer blocks startup); bind on first use
        // instead of touching the lateinit unbound.
        if (!::dailyTraffic.isInitialized) {
            dailyTraffic = TrafficSampler.dailyStore
        }
        // The store is fed by TrafficSampler on its own thread;
        // reads take the same lock as its writes.
        synchronized(dailyTraffic) {
            val todayKey = dailyTraffic.todayKey()
            val today = dailyTraffic.today(todayKey)

            uiState.todayUp = today.up
            uiState.todayDown = today.down
            uiState.currentWeekDays = dailyTraffic.weekDays(todayKey, 0)
            uiState.lastWeekDays = dailyTraffic.weekDays(todayKey, 1)
            uiState.recentDays = dailyTraffic.recentDays(todayKey, 7)

            // Easter-egg lifetime stats and the advanced panel's 24h window.
            uiState.lifetimeUp = dailyTraffic.lifetimeUp()
            uiState.lifetimeDown = dailyTraffic.lifetimeDown()
            uiState.lifetimeConnectedSeconds = dailyTraffic.lifetimeConnectedSeconds()
            uiState.todayConnectedSeconds = dailyTraffic.dayConnectedSeconds(todayKey)

            val firstDay = uiStore.firstLaunchDay
            val todayDay = System.currentTimeMillis() / 86_400_000L
            uiState.daysUsed = if (firstDay > 0L) {
                (todayDay - firstDay + 1L).toInt().coerceAtLeast(1)
            } else {
                1
            }

            val currentHour = System.currentTimeMillis() / 3_600_000L
            uiState.hourlyBuckets = dailyTraffic.hourlyBuckets(currentHour - 23, currentHour)
        }
    }

    /**
     * Low-traffic subscription alert. Evaluated whenever fresh
     * subscription figures land (fetch + every 30 s while running) —
     * like the traffic stats, it only ever runs while the app is open.
     *
     * Fires once when the remaining traffic drops to the user's
     * threshold; re-arms when the remainder recovers to 1.2x the
     * threshold, or when the total grows (renewal / profile switch).
     * Profiles without a total cap never trigger it.
     */
    private fun evaluateTrafficAlert() {
        if (!uiStore.trafficAlertEnabled) return

        val total = uiState.subTotal
        if (total <= 0L) return

        if (total > uiStore.trafficAlertLastTotal &&
            uiStore.trafficAlertNotified
        ) {
            uiStore.trafficAlertNotified = false
        }
        if (uiStore.trafficAlertLastTotal != total) {
            uiStore.trafficAlertLastTotal = total
        }

        val remaining = total - (uiState.subUpload + uiState.subDownload)
        val thresholdBytes =
            uiStore.trafficAlertThresholdGb.toLong() * GIB_BYTES

        if (remaining <= thresholdBytes) {
            if (!uiStore.trafficAlertNotified) {
                uiStore.trafficAlertNotified = true
                postTrafficAlert(remaining)
            }
        } else if (remaining > thresholdBytes * 12 / 10 &&
            uiStore.trafficAlertNotified
        ) {
            uiStore.trafficAlertNotified = false
        }
    }

    /** Post the low-traffic notification (channel created on demand). */
    private fun postTrafficAlert(remainingBytes: Long) {
        val manager = NotificationManagerCompat.from(this)

        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(
                TRAFFIC_ALERT_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_DEFAULT,
            ).setName(getString(R.string.traffic_alert_channel)).build(),
        )

        val openApp = PendingIntent.getActivity(
            this,
            TRAFFIC_ALERT_NOTIFICATION_ID,
            MainActivity::class.intent
                .setFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                ),
            pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT),
        )

        val remainingGb = String.format(
            "%.1f",
            remainingBytes.coerceAtLeast(0L).toDouble() / GIB_BYTES,
        )

        val notification = NotificationCompat.Builder(this, TRAFFIC_ALERT_CHANNEL_ID)
            .setSmallIcon(com.tuxundl.android.service.R.drawable.ic_logo_tuxundl)
            .setColor(getColorCompat(com.tuxundl.android.service.R.color.color_tuxundl))
            .setContentTitle(getString(R.string.traffic_alert_title))
            .setContentText(
                getString(
                    R.string.traffic_alert_text,
                    uiState.profileName ?: "",
                    remainingGb,
                ),
            )
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()

        try {
            manager.notify(TRAFFIC_ALERT_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Notification permission not granted (Android 13+): the
            // alert simply stays silent; the in-app card still warns.
        }
    }

    /**
     * Keep the exit info card's lookup in step with the live
     * session: cleared while stopped, one lookup per (session
     * start, current node) pair. The request runs from this
     * process, whose traffic the tunnel always carries (see
     * [ExitInfoLookup]), so the answer is the node's exit.
     * Called from fetch() and from the per-second sync; the key
     * check makes repeat calls free.
     */
    private fun refreshExitInfo() {
        if (!clashRunning) {
            exitInfoKey = null
            exitInfoJob?.cancel()
            exitInfoJob = null
            uiState.exitIp = null
            uiState.exitCountry = ""
            uiState.exitCity = ""
            uiState.exitCountryCode = ""
            uiState.exitLookupFailed = false
            return
        }

        val key = "${uiStore.runningSince}|${uiState.currentNodeName.orEmpty()}"

        if (key == exitInfoKey) return

        exitInfoKey = key
        uiState.exitIp = null
        uiState.exitCountry = ""
        uiState.exitCity = ""
        uiState.exitCountryCode = ""
        uiState.exitLookupFailed = false

        exitInfoJob?.cancel()
        exitInfoJob = launch {
            runCatching {
                val info = withContext(Dispatchers.IO) { ExitInfoLookup.fetch() }

                if (exitInfoKey != key) return@runCatching

                if (info != null) {
                    uiState.exitIp = info.ip
                    uiState.exitCountry = info.country
                    uiState.exitCity = info.city
                    uiState.exitCountryCode = info.countryCode
                } else {
                    uiState.exitLookupFailed = true
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                uiState.exitLookupFailed = true
            }
        }
    }

    /**
     * Per-second UI sync while the tunnel runs (1.5.3): mirror the
     * TrafficSampler's latest snapshot into the UI state — the same
     * recorded points feed the rates, both charts and the totals, so
     * the numbers can never disagree. The sampling
     * itself no longer happens here: the sampler ticks at application
     * scope, so the recording continues while this activity is in the
     * background or destroyed. The delay probe moved there too
     * (1.7.8, item 1); the fullscreen chart reads its persisted
     * probes back from the sampler's file when it opens.
     */
    private suspend fun syncTraffic() {
        val snap = TrafficSampler.snapshot

        uiState.traffic = snap.packedTotal
        uiState.upRate = snap.upRate
        uiState.downRate = snap.downRate
        uiState.trafficSamples = snap.samples.map {
            TrafficSample(it.upRate, it.downRate)
        }
        uiState.historyPoints = snap.historyPoints
        uiState.disconnectTimes = snap.disconnectTimes
        uiState.todayUp = snap.todayUp
        uiState.todayDown = snap.todayDown
        uiState.todayConnectedSeconds = snap.todayConnectedSeconds
        uiState.sessionUpBytes = snap.sessionUpBytes
        uiState.sessionDownBytes = snap.sessionDownBytes
        uiState.stallCount = snap.stallCount

        val since = uiStore.runningSince
        uiState.runningSince = since
        uiState.connectedMillis =
            if (since > 0L) System.currentTimeMillis() - since else 0L

        // A node switch mid-session produces no dedicated event;
        // the per-second sync catches it through the lookup key.
        refreshExitInfo()

        // The 30 s traffic-alert and 60 s daily-view cadences
        // live in startTrafficAlertJob (1.7.44 perf, B6) so they
        // keep running while this per-second sync is gated off
        // under a sub-page.
    }

    private suspend fun startClash() {
        val active = withProfile { queryActive() }

        if (active == null || !active.imported) {
            val result = uiState.snackbarHostState.showSnackbar(
                message = getString(DesignR.string.no_profile_selected),
                actionLabel = getString(DesignR.string.profiles),
                duration = SnackbarDuration.Long,
            )

            if (result == SnackbarResult.ActionPerformed) {
                startActivity(ProfilesActivity::class.intent)
            }

            return
        }

        val vpnRequest = startClashService()

        try {
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode == RESULT_OK)
                    startClashService()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            uiState.snackbarHostState.showSnackbar(
                message = getString(DesignR.string.unable_to_start_vpn),
                duration = SnackbarDuration.Long,
            )
        }
    }

    override fun onResume() {
        super.onResume()

        // Every return to the home screen replays its entrance
        // animation (MainScreen watches this counter).
        uiState.entranceTick++

        // Tor mode may have changed while the Tor page was open.
        val torEntry = TorEntryProvider.create()
        uiState.torAvailable = torEntry.available
        uiState.torActive = torEntry.available && torEntry.isActive(this)
    }

    override fun onStop() {
        // Flush the daily totals before the process may be killed
        // (audit #205: off the main thread — in the UI process the
        // flush is a cross-process switch read plus a locked
        // whole-file reload of the daily/monthly JSON).
        launch(Dispatchers.IO) { TrafficSampler.flush() }

        super.onStop()
    }

    override fun onStopped(cause: String?) {
        super.onStopped(cause)

        // BaseActivity shows stop causes through the Design toast, which the
        // Compose home screen no longer has; surface it as a snackbar instead.
        if (cause != null && activityStarted) {
            launch {
                uiState.snackbarHostState.showSnackbar(message = cause)
            }
        }
    }

    /**
     * Feed the quick menu's "update all" batch (1.4.1). The super
     * calls keep the base class's event flow untouched; updates that
     * are not batch members change nothing here.
     */
    override fun onProfileUpdateCompleted(uuid: UUID?, pruneMessage: String?) {
        super.onProfileUpdateCompleted(uuid, pruneMessage)

        if (uuid != null) {
            updateAllTracker.onCompleted(uuid, pruneMessage)
        }
    }

    override fun onProfileUpdateFailed(uuid: UUID?, reason: String?) {
        super.onProfileUpdateFailed(uuid, reason)

        if (uuid == null) return

        if (updateAllTracker.onFailed(uuid)) {
            launch {
                var name: String? = null
                runCatching {
                    withProfile {
                        name = queryByUUID(uuid)?.name
                    }
                }.onFailure { e ->
                    if (e is CancellationException) {
                        updateAllTracker.onFailureNameResolved(uuid, null)
                        throw e
                    }
                }
                updateAllTracker.onFailureNameResolved(uuid, name)
            }
        }
    }

    private suspend fun queryAppVersionName(): String {
        return withContext(Dispatchers.IO) {
            val versionName = packageManager.getPackageInfo(packageName, 0).versionName
            // 1.x is the official line: mark it on the About screen.
            val official = if (versionName?.startsWith("1.") == true) {
                getString(R.string.version_official)
            } else {
                ""
            }

            "TuxunDL $versionName$official\n" +
                Bridge.nativeCoreVersion().replace("_", "-")
        }
    }

    /**
     * Onboarding step 3: import exactly like the profiles flow does
     * (create, fetch, activate when nothing is active yet). The
     * pasted text goes through the same import-link classification
     * as scan/paste elsewhere (1.7.50): clash:// deep links unpack
     * and node links become a File profile. Returns null on success,
     * otherwise the failure reason with any subscription address
     * scrubbed out — onboarding used to swallow it into a bare
     * "could not add it", leaving the user nothing to act on.
     */
    private suspend fun addSubscriptionFromOnboarding(
        url: String,
        name: String,
    ): String? {
        val link = parseImportLink(url)
        if (link is ImportLink.Invalid) {
            return importLinkErrorMessage(link)
        }

        return runCatching {
            val uuid = createProfileFromImportLink(link, name)
            try {
                // commit() is the step the properties screen runs on
                // save: it fetches the subscription and turns the
                // pending profile into an imported one. The old code
                // called update() here, which is a no-op for a profile
                // that was never imported, so onboarding profiles
                // stayed pending forever and the main screen demanded
                // a re-edit + save before they could be used (1.4.0).
                val pruneMessage = withProfile { commit(uuid) }
                // 1.7.50: bad nodes were skipped; the snackbar
                // host lives on the main screen onboarding is
                // about to land on, so queue it there.
                if (!pruneMessage.isNullOrBlank()) {
                    launch {
                        uiState.snackbarHostState.showSnackbar(
                            message = pruneMessage,
                            duration = SnackbarDuration.Long,
                        )
                    }
                }
            } catch (e: Exception) {
                // Fetch/validation failed: drop the pending profile so
                // a retry does not pile up half-created entries.
                runCatching { withProfile { release(uuid) } }
                throw e
            }
            withProfile {
                if (queryActive() == null) {
                    queryByUUID(uuid)?.let { setActive(it) }
                }
            }
            null
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            // #12: the reason may carry the full subscription URL;
            // show the scrubbed text, never the raw link.
            scrubUrl(this, e.message ?: e.toString())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Entry animation (docs/design/splash-entry.md): plays on
        // cold start and after the task was swiped away from
        // recents (persistent marker, consumed once); plain
        // background returns and recreations never replay it. The
        // overlay covers the main content while it composes and
        // loads underneath in the same frame. The watcher service
        // is re-armed on every entry so the next swipe-away is
        // recorded even when this entry did not play the animation.
        val playSplashEntry = SplashEntryGate.claim(this)
        SplashTaskWatcherService.arm(this)
        val splashBars =
            if (playSplashEntry) SplashEntryBars(this) else null
        val splashStyle = uiStore.animationStyle

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        // Upgraders who accepted the disclaimer on an older version
        // count as onboarding-complete: only fresh installs see the
        // 1.3.0 onboarding flow.
        if (uiStore.disclaimerAccepted && !uiStore.onboardingCompleted) {
            uiStore.onboardingCompleted = true
        }
        uiState.disclaimerAccepted = uiStore.disclaimerAccepted
        uiState.onboardingCompleted = uiStore.onboardingCompleted
        val startingLanguage = uiStore.appLanguage

        // The onboarding theme step restyles the app live, so the
        // palette is held as state here (elsewhere it is read once).
        var paletteState by mutableStateOf(uiStore.themePalette)

        setContent {
            // Splash overlay sits OUTSIDE TuxunDLTheme so the TV
            // content wrapper (840dp column) cannot shrink it:
            // the entry animation is full-screen on every form
            // factor, main UI loads underneath in parallel.
            Box(modifier = Modifier.fillMaxSize()) {
            TuxunDLTheme(darkTheme = darkTheme, palette = paletteState, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Box(modifier = Modifier.fillMaxSize()) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    when {
                        uiState.disclaimerAccepted -> MainScreen(
                            state = uiState,
                            onRequest = { request -> uiRequests.trySend(request) },
                        )
                        !uiState.onboardingCompleted -> OnboardingScreen(
                            store = uiStore,
                            onAddSubscription = { url, name ->
                                addSubscriptionFromOnboarding(url, name)
                            },
                            onFinish = {
                                // Flags were already committed
                                // synchronously by
                                // UiStore.finishOnboarding() inside
                                // the flow; this only flips the UI
                                // state into the main screen.
                                uiState.onboardingCompleted = true
                                if (uiStore.appLanguage != startingLanguage) {
                                    // Land on the main screen in the
                                    // language picked in step 1.
                                    recreate()
                                } else {
                                    uiState.disclaimerAccepted = true
                                }
                            },
                        )
                        else -> DisclaimerScreen(
                            onAgree = {
                                uiStore.disclaimerAccepted = true
                                uiState.disclaimerAccepted = true
                            },
                            onDisagree = { finish() },
                        )
                    }
                }

                }
            }
            var splashVisible by remember {
                mutableStateOf(playSplashEntry)
            }
            if (splashVisible) {
                SplashEntryOverlay(
                    style = splashStyle,
                    onReveal = { splashBars?.restore() },
                    onFinished = { splashVisible = false },
                )
            }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Ask for the notification permission once, ever. The
            // request (and any denial) is recorded, so recreating
            // this activity — rotation, theme/language recreate,
            // coming back to the home page — never relaunches the
            // system request for a user who already said no.
            val permissionPrefs = getPreferences(MODE_PRIVATE)
            val requestPermissionLauncher =
                registerForActivityResult(RequestPermission()
                ) { _: Boolean ->
                    permissionPrefs.edit()
                        .putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true)
                        .apply()
                }
            val granted = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            val alreadyRequested = permissionPrefs.getBoolean(
                KEY_NOTIFICATION_PERMISSION_REQUESTED,
                false,
            )
            // A visible rationale means the user denied an earlier
            // (pre-recording) request: treat that as the one ask.
            val deniedBefore = !granted &&
                shouldShowRequestPermissionRationale(
                    android.Manifest.permission.POST_NOTIFICATIONS
                )
            if (!granted && !alreadyRequested && !deniedBefore) {
                permissionPrefs.edit()
                    .putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true)
                    .apply()
                requestPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            } else if (deniedBefore && !alreadyRequested) {
                permissionPrefs.edit()
                    .putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true)
                    .apply()
            }
        }
        setupShortcuts()
    }

    private fun setupShortcuts() {
        // 1.7.44 perf: dynamic shortcuts only change with the
        // app version (labels/icons), the language, or the
        // hidden-icon flag; when none of those moved since the
        // last setup, skip rebuilding and re-registering them
        // on every onCreate.
        val hidden = uiStore.hideAppIcon
        val marker = listOf(
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE.toString(),
            uiStore.appLanguage,
            Locale.getDefault().toLanguageTag(),
            hidden.toString(),
        ).joinToString("|")
        val prefs = getPreferences(MODE_PRIVATE)
        if (prefs.getString(KEY_SHORTCUTS_MARKER, null) == marker) return
        prefs.edit().putString(KEY_SHORTCUTS_MARKER, marker).apply()

        // Skip dynamic shortcut setup when the app icon is hidden.
        if (hidden) return

        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

        val toggle = ShortcutInfoCompat.Builder(this, "toggle_clash")
            .setShortLabel(getString(DesignR.string.shortcut_toggle_short))
            .setLongLabel(getString(DesignR.string.shortcut_toggle_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_shortcut_toggle))
            .setIntent(
                Intent(Intents.ACTION_TOGGLE_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(0)
            .build()

        val start = ShortcutInfoCompat.Builder(this, "start_clash")
            .setShortLabel(getString(DesignR.string.shortcut_start_short))
            .setLongLabel(getString(DesignR.string.shortcut_start_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_shortcut_start))
            .setIntent(
                Intent(Intents.ACTION_START_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(1)
            .build()

        val stop = ShortcutInfoCompat.Builder(this, "stop_clash")
            .setShortLabel(getString(DesignR.string.shortcut_stop_short))
            .setLongLabel(getString(DesignR.string.shortcut_stop_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_shortcut_stop))
            .setIntent(
                Intent(Intents.ACTION_STOP_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(2)
            .build()

        ShortcutManagerCompat.setDynamicShortcuts(this, listOf(toggle, start, stop))
    }

    companion object {
        /** Notification channel + id for the low-traffic alert. */
        private const val TRAFFIC_ALERT_CHANNEL_ID = "subscription_alerts"
        private const val TRAFFIC_ALERT_NOTIFICATION_ID = 0x7A01
        private const val GIB_BYTES = 1024L * 1024L * 1024L

        /** Activity-private flag: notification permission already asked. */
        private const val KEY_NOTIFICATION_PERMISSION_REQUESTED =
            "notification_permission_requested"

        /** Marker of the last dynamic-shortcut setup (1.7.44 perf). */
        private const val KEY_SHORTCUTS_MARKER = "shortcuts_marker"

        /** ActivityStart refreshes this close to a fetch merge into it. */
        private const val FETCH_DEBOUNCE_MS = 500L

        /** All orderable home cards, in their default display order. */
        private val HOME_CARD_KEYS =
            listOf("monitor", "traffic", "proxy", "profile", "providers")

        /**
         * Version the full-screen update page was already shown for in
         * this process (i.e. this app launch). Static on purpose: it
         * survives activity recreation but resets when the app restarts,
         * which is exactly "once per version per launch".
         */
        private var fullScreenUpdateShownFor: String? = null
    }
}
