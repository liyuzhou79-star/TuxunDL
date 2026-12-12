package com.tuxundl.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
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

        val tile = qsTile ?: return

        when (tile.state) {
            Tile.STATE_INACTIVE -> {
                startClashService()
            }
            Tile.STATE_ACTIVE -> {
                stopClashService()
            }
        }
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

        val name = StatusClient(this).currentProfile()

        clashRunning = name != null
        currentProfile = name ?: ""

        updateTile()
    }

    override fun onStopListening() {
        super.onStopListening()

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
                }
                Intents.ACTION_CLASH_STOPPED, Intents.ACTION_SERVICE_RECREATED -> {
                    clashRunning = false

                    currentProfile = ""
                }
                Intents.ACTION_PROFILE_LOADED -> {
                    currentProfile = StatusClient(this@TileService).currentProfile() ?: ""
                }
            }

            updateTile()
        }
    }
}