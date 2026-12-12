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

    init {
        launch { torEgressWatchdog() }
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
        while (true) {
            delay(5_000)
            try {
                val override = Clash.queryOverride(Clash.OverrideSlot.Session)
                val tor = override.tor
                if (tor != null && tor.enabled) {
                    val stale = !heartbeat.exists() ||
                        System.currentTimeMillis() - heartbeat.lastModified() > 20_000
                    if (stale) {
                        val restored = override.copy()
                        restored.tor = null
                        patchOverride(Clash.OverrideSlot.Session, restored)
                        Log.w("Tor heartbeat lost; Tor egress disarmed, profile egress restored")
                    }
                }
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