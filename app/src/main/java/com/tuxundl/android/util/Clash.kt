package com.tuxundl.android.util

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.tuxundl.android.common.compat.startForegroundServiceCompat
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.service.ClashService
import com.tuxundl.android.service.ProfileProcessor
import com.tuxundl.android.service.TunService
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.sendBroadcastSelf
import java.util.UUID

fun Context.startClashService(): Intent? {
    val startTun = UiStore(this).enableVpn

    if (startTun) {
        val vpnRequest = VpnService.prepare(this)
        if (vpnRequest != null)
            return vpnRequest

        startForegroundServiceCompat(TunService::class.intent)
    } else {
        startForegroundServiceCompat(ClashService::class.intent)
    }

    return null
}

fun Context.stopClashService() {
    sendBroadcastSelf(Intent(Intents.ACTION_CLASH_REQUEST_STOP))
}

/**
 * Subscription fetch-via-proxy UI helpers (1.7.22). The actual
 * route decision lives in ProfileProcessor (background process);
 * these only decide whether the offline dialog must be shown and
 * record the user's one-shot direct grant.
 */

/** True when starting this fetch now requires the offline dialog. */
fun Context.fetchNeedsOfflineDialog(source: String, clashRunning: Boolean): Boolean {
    if (clashRunning) return false
    if (!ServiceStore(this).privacyFetchViaProxy) {
        return false
    }
    if (!ProfileProcessor.isHttpSource(source)) {
        return false
    }

    return !ProfileProcessor.isPrivateIpHost(source)
}

/** Record "direct this once" grants; each fetch consumes its own. */
fun Context.grantFetchDirectOnce(uuids: Collection<UUID>) {
    if (uuids.isEmpty()) return

    val store = ServiceStore(this)
    store.privacyFetchDirectOnceUuids =
        store.privacyFetchDirectOnceUuids + uuids.map { it.toString() }
}

/** Profiles whose auto-update is waiting for the proxy (1.7.22). */
fun Context.fetchWaitingUuids(): Set<UUID> {
    val store = ServiceStore(this)
    if (!store.privacyFetchViaProxy) return emptySet()

    return store.privacyFetchWaitingUuids
        .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
        .toSet()
}
