package com.tuxundl.android.service

import android.content.Context
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.*
import com.tuxundl.android.service.data.Selection
import com.tuxundl.android.service.data.SelectionDao
import com.tuxundl.android.service.remote.IClashManager
import com.tuxundl.android.service.remote.ILogObserver
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.sendOverrideChanged
import kotlinx.coroutines.*
import java.io.File

class ClashManager(private val context: Context) : IClashManager,
    CoroutineScope by CoroutineScope(Dispatchers.IO) {
    private val store = ServiceStore(context)
    // #6: the live log subscription (handle + channel). Only one is
    // ever held: replacing it first unsubscribes the old one in Go.
    private var logSubscription: Clash.LogSubscription? = null

    // #38: the watchdog only exists while Tor egress is armed.
    // Arming/disarming goes through patchOverride/clearOverride
    // below (the UI process has no other way to set the session
    // marker), so those hooks start/stop it; unarmed, there is no
    // periodic wakeup at all. watchdogGeneration guards the
    // one-shot init check against racing a patch that lands first.
    private val watchdogLock = Any()
    private var watchdogJob: Job? = null
    private var watchdogGeneration = 0

    init {
        // One-shot: if Tor was already armed before this manager
        // was created (service rebind mid-session), start watching.
        val generation = synchronized(watchdogLock) { watchdogGeneration }
        launch {
            try {
                val tor = Clash.queryOverride(Clash.OverrideSlot.Session).tor
                synchronized(watchdogLock) {
                    if (watchdogGeneration == generation) {
                        updateWatchdogLocked(tor != null && tor.enabled)
                    }
                }
            } catch (e: Exception) {
                Log.w("Tor egress watchdog init check: $e")
            }
        }
    }

    /** Caller must hold [watchdogLock]. */
    private fun updateWatchdogLocked(armed: Boolean) {
        if (armed) {
            if (watchdogJob?.isActive != true) {
                watchdogJob = launch { torEgressWatchdog() }
            }
        } else {
            watchdogJob?.cancel()
            watchdogJob = null
        }
    }

    private fun onSessionTorArmedChanged(armed: Boolean) {
        synchronized(watchdogLock) {
            watchdogGeneration++
            updateWatchdogLocked(armed)
        }
    }

    /**
     * Tor egress fail-safe (1.7.3): while the session override arms
     * Tor egress, the tunnel's only way out is the Tor SOCKS port,
     * whose owner (the Tor engine) lives in the UI process and keeps
     * a heartbeat file fresh. If the heartbeat goes stale — UI
     * process killed, Tor gone — disarm the marker here in the
     * service process so the tunnel falls back to the profile's own
     * egress instead of aiming at a dead port forever. Failing back
     * is announced in the core log; it can never silently turn into
     * a direct connection the user did not choose, because the
     * restored state is exactly the pre-Tor configuration.
     */
    private suspend fun torEgressWatchdog() {
        val heartbeat = File(context.filesDir, "tor/heartbeat")
        while (isActive) {
            // 10 s poll against the 20 s staleness threshold and
            // 8 s heartbeat: a live Tor's heartbeat is at most
            // ~8 s old at any check, so this cannot false-trip,
            // and a dead one is still caught within ~30 s.
            delay(10_000)
            try {
                val override = Clash.queryOverride(Clash.OverrideSlot.Session)
                val tor = override.tor
                if (tor == null || !tor.enabled) {
                    // Disarmed by someone else: stop polling (#38).
                    // patchOverride's hook normally cancels this job
                    // first; this covers any other disarm path.
                    return
                }
                // #38: re-confirm the heartbeat is really stale at
                // disarm time (it may have been refreshed between
                // the marker read and now, e.g. UI process revived).
                val stale = !heartbeat.exists() ||
                    System.currentTimeMillis() - heartbeat.lastModified() > 20_000
                if (stale) {
                    val stillStale = !heartbeat.exists() ||
                        System.currentTimeMillis() - heartbeat.lastModified() > 20_000
                    if (stillStale) {
                        val restored = override.copy()
                        restored.tor = null
                        // Goes through the hook, which cancels this
                        // job; return right after regardless.
                        patchOverride(Clash.OverrideSlot.Session, restored)
                        Log.w("Tor heartbeat lost; Tor egress disarmed, profile egress restored")
                        return
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Tor egress watchdog: $e")
            }
        }
    }

    override fun queryTunnelState(): TunnelState {
        return Clash.queryTunnelState()
    }

    override fun queryTrafficTotal(): Long {
        return Clash.queryTrafficTotal()
    }

    override fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> {
        return Clash.queryGroupNames(excludeNotSelectable)
    }

    override fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup {
        return Clash.queryGroup(name, proxySort)
    }

    override fun queryConfiguration(): UiConfiguration {
        return Clash.queryConfiguration()
    }

    override fun queryProviders(): ProviderList {
        return ProviderList(Clash.queryProviders())
    }

    override fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride {
        return Clash.queryOverride(slot)
    }

    override fun patchSelector(group: String, name: String): Boolean {
        return Clash.patchSelector(group, name).also {
            val current = store.activeProfile ?: return@also

            if (it) {
                SelectionDao().setSelected(Selection(current, group, name))
            } else {
                SelectionDao().removeSelected(current, group)
            }
        }
    }

    override fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride) {
        Clash.patchOverride(slot, configuration)

        context.sendOverrideChanged()

        // #38: start/stop the Tor watchdog with the marker itself.
        if (slot == Clash.OverrideSlot.Session) {
            onSessionTorArmedChanged(configuration.tor?.enabled == true)
        }
    }

    override fun clearOverride(slot: Clash.OverrideSlot) {
        Clash.clearOverride(slot)

        // #21: resetting the persist override used to notify
        // nobody, so the running core kept the old override until
        // the next connect and the reset looked like a no-op.
        // Session clears stay silent: they are runtime teardown
        // (Tor/mode), not a user settings change.
        if (slot == Clash.OverrideSlot.Persist) {
            context.sendOverrideChanged()
        }

        // #38: clearing the session marker disarms Tor egress.
        if (slot == Clash.OverrideSlot.Session) {
            onSessionTorArmedChanged(false)
        }
    }

    override suspend fun healthCheck(group: String, url: String) {
        return Clash.healthCheck(group, url).await()
    }

    override suspend fun healthCheckProxy(name: String, url: String) {
        return Clash.healthCheckProxy(name, url).await()
    }

    override suspend fun updateProvider(type: Provider.Type, name: String) {
        return Clash.updateProvider(type, name).await()
    }

    override fun setLogObserver(observer: ILogObserver?) {
        synchronized(this) {
            // #6: unsubscribe in Go FIRST, then cancel the channel —
            // the other way round, the goroutine could still call
            // received() into a cancelled channel. Unsubscribing an
            // already-gone subscription is a no-op in Go.
            logSubscription?.let {
                Clash.unsubscribeLogcat(it.handle)

                it.channel.cancel()

                logSubscription = null

                Clash.forceGc()
            }

            if (observer != null) {
                logSubscription = Clash.subscribeLogcat().also { sub ->
                    launch {
                        try {
                            while (isActive) {
                                observer.newItem(sub.channel.receive())
                            }
                        } catch (e: CancellationException) {
                            // intended behavior
                            // ignore
                        } catch (e: Exception) {
                            Log.w("UI crashed", e)
                        } finally {
                            withContext(NonCancellable) {
                                // #113: if this subscription is still
                                // the live one (observer died rather
                                // than being replaced), unsubscribe in
                                // Go too — otherwise the goroutine
                                // keeps feeding a cancelled channel
                                // until the next setLogObserver. The
                                // identity check keeps a replaced
                                // subscription's cleanup from touching
                                // its successor.
                                synchronized(this@ClashManager) {
                                    if (logSubscription === sub) {
                                        Clash.unsubscribeLogcat(sub.handle)

                                        logSubscription = null
                                    }
                                }

                                sub.channel.cancel()

                                Clash.forceGc()
                            }
                        }
                    }
                }
            }
        }
    }
}