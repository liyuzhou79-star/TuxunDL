package com.tuxundl.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import com.tuxundl.android.common.compat.registerReceiverCompat
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.constants.Permissions
import android.widget.Toast
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.remote.StatusClient
import com.tuxundl.android.util.AppLock
import com.tuxundl.android.util.AppLockManager
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.util.startClashService
import com.tuxundl.android.util.stopClashService
import com.tuxundl.android.service.R

@RequiresApi(Build.VERSION_CODES.N)
class TileService : TileService() {
    private var currentProfile = ""
    private var clashRunning = false

    // #219: intermediate state between a tap and the matching
    // started/stopped broadcast. Internal only — the tile keeps
    // its current look — but further taps are ignored while a
    // toggle is in flight, so a slow start cannot be re-started
    // (or a slow stop re-stopped) by tapping again. A timeout
    // re-syncs from StatusClient if the broadcast never arrives,
    // so the tile can never wedge in the pending state.
    private var togglePending = false
    private val handler = Handler(Looper.getMainLooper())
    private val pendingTimeout = Runnable {
        togglePending = false
        syncFromStatusClient()
        updateTile()
    }

    override fun onClick() {
        // #186: the QS tile is reachable from the lock screen, so a
        // tap there must not switch the VPN. Device locked: hand
        // the tap to unlockAndRun and only act after unlock.
        if (isLocked) {
            unlockAndRun { toggle() }
            return
        }

        toggle()
    }

    private fun toggle() {
        // #219: a toggle is already in flight; ignore re-taps
        // until its broadcast (or the pending timeout) lands.
        if (togglePending) return

        // #186: app lock engaged — refuse, mirroring
        // ExternalControlActivity (#14). The tile is an outside
        // entry point; a locked app must not have its VPN switched
        // from the shade.
        if (AppLock.isConfigured(UiStore(this)) && AppLockManager.locked) {
            Toast.makeText(
                this,
                com.tuxundl.android.R.string.external_control_locked,
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        qsTile ?: return

        // Decide from the tracked running state, not tile.state:
        // the tile's displayed state can lag the service (#219).
        if (clashRunning) {
            beginPending()
            stopClashService()
        } else {
            beginPending()
            val vpnRequest = runCatching { startClashService() }
                .getOrElse {
                    endPending()
                    Toast.makeText(
                        this,
                        com.tuxundl.android.design.R.string.unable_to_start_vpn,
                        Toast.LENGTH_LONG,
                    ).show()
                    return
                }
            if (vpnRequest != null) {
                // #218: non-null means VPN consent is missing.
                // MainActivity launches this same intent for a
                // result and starts again on RESULT_OK; from the
                // tile there is no result callback, so launch the
                // consent page (collapsing the shade) and let the
                // next tap start once consent is granted. Never
                // drop the intent silently.
                endPending()
                if (isLocked) {
                    unlockAndRun { launchVpnConsent(vpnRequest) }
                } else {
                    launchVpnConsent(vpnRequest)
                }
            }
        }
    }

    private fun launchVpnConsent(vpnRequest: Intent) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // API 34+: the Intent overload of
                // startActivityAndCollapse is deprecated; the
                // PendingIntent overload is the supported path.
                val pending = PendingIntent.getActivity(
                    this,
                    VPN_CONSENT_REQUEST_CODE,
                    vpnRequest,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(vpnRequest)
            }
        }.onFailure {
            Toast.makeText(
                this,
                com.tuxundl.android.design.R.string.unable_to_start_vpn,
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun beginPending() {
        togglePending = true
        handler.removeCallbacks(pendingTimeout)
        handler.postDelayed(pendingTimeout, PENDING_TIMEOUT_MS)
    }

    private fun endPending() {
        togglePending = false
        handler.removeCallbacks(pendingTimeout)
    }

    private fun syncFromStatusClient() {
        val name = StatusClient(this).currentProfile()

        clashRunning = name != null
        currentProfile = name ?: ""
    }

    override fun onStartListening() {
        super.onStartListening()

        registerReceiverCompat(
            receiver,
            IntentFilter().apply {
                addAction(Intents.ACTION_CLASH_STARTED)
                addAction(Intents.ACTION_CLASH_STOPPED)
                addAction(Intents.ACTION_PROFILE_LOADED)
                addAction(Intents.ACTION_SERVICE_RECREATED)
            },
            Permissions.RECEIVE_SELF_BROADCASTS,
            null
        )

        // Fresh listening session: the status client is the
        // authority, and any pending toggle from a previous
        // session is over one way or the other (#219).
        endPending()
        syncFromStatusClient()

        updateTile()
    }

    override fun onStopListening() {
        super.onStopListening()

        handler.removeCallbacks(pendingTimeout)
        togglePending = false
        unregisterReceiver(receiver)
    }

    private fun updateTile() {
        val tile = qsTile ?: return

        tile.state = if (clashRunning)
            Tile.STATE_ACTIVE
        else
            Tile.STATE_INACTIVE

        // #67: with hide-notification-details on, the tile shows
        // the app name instead of the subscription name.
        val hideDetails = runCatching {
            ServiceStore(this).privacyHideNotification
        }.getOrDefault(false)
        tile.label = if (hideDetails || currentProfile.isEmpty())
            getText(R.string.launch_name)
        else
            currentProfile

        tile.icon = Icon.createWithResource(this, R.drawable.ic_logo_tuxundl)

        tile.updateTile()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intents.ACTION_CLASH_STARTED -> {
                    clashRunning = true
                    endPending()
                }
                Intents.ACTION_CLASH_STOPPED -> {
                    clashRunning = false
                    currentProfile = ""
                    endPending()
                }
                Intents.ACTION_SERVICE_RECREATED -> {
                    // #219: recreation does not mean stopped — the
                    // service may still be running. Re-check the
                    // authoritative state instead of forcing
                    // inactive (which made the next tap re-start
                    // instead of stop).
                    syncFromStatusClient()
                }
                Intents.ACTION_PROFILE_LOADED -> {
                    // #219: a profile only loads into a running
                    // service; if the STARTED broadcast was missed,
                    // this must still mark the tile running (it
                    // previously showed the profile name on an
                    // inactive tile). Keep the known label if the
                    // status client has not caught up yet.
                    clashRunning = true
                    currentProfile = StatusClient(this@TileService)
                        .currentProfile() ?: currentProfile
                    endPending()
                }
            }

            updateTile()
        }
    }

    private companion object {
        const val VPN_CONSENT_REQUEST_CODE = 0x7A11
        const val PENDING_TIMEOUT_MS = 10_000L
    }
}
