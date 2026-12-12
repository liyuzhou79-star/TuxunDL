package com.tuxundl.android

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.remote.StatusClient
import com.tuxundl.android.util.AppLock
import com.tuxundl.android.util.AppLockManager
import com.tuxundl.android.util.startClashService
import com.tuxundl.android.util.stopClashService
import com.tuxundl.android.design.R

/**
 * Start/stop/toggle entry for the home-screen widget and the
 * launcher shortcuts (1.7.26, audit #14). The manifest guards this
 * activity with the signature-level CONTROL_CLASH permission, so
 * only this app itself (the widget's PendingIntent, the dynamic
 * shortcuts it registered) can reach it — other apps can no longer
 * switch the VPN. The clash://install-config link used to live
 * here too; it moved to [InstallConfigActivity], which a browser
 * can open but which asks before creating anything.
 *
 * While the app lock is engaged this entry refuses to act: a
 * locked app must not have its VPN switched from outside the gate.
 */
class ExternalControlActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)

        // #73: a remote/service failure here must toast, not crash
        // the widget/shortcut entry point.
        runCatching {
        if (AppLock.isConfigured(UiStore(this)) && AppLockManager.locked) {
            Toast.makeText(
                this,
                com.tuxundl.android.R.string.external_control_locked,
                Toast.LENGTH_LONG,
            ).show()
            return finish()
        }

        when (intent.action) {
            Intents.ACTION_TOGGLE_CLASH -> {
                if (isClashRunning()) {
                    stopClash()
                } else {
                    startClash()
                }
            }

            Intents.ACTION_START_CLASH -> {
                if (isClashRunning()) {
                    Toast.makeText(this, R.string.external_control_started, Toast.LENGTH_LONG).show()
                } else {
                    startClash()
                }
            }

            Intents.ACTION_STOP_CLASH -> {
                stopClash()
            }
        }
        }.onFailure { e ->
            Toast.makeText(
                this,
                getString(
                    com.tuxundl.android.R.string.operation_failed,
                    e.message ?: e.javaClass.simpleName,
                ),
                Toast.LENGTH_LONG,
            ).show()
        }
        return finish()
    }

    private fun isClashRunning(): Boolean {
        return StatusClient(this).currentProfile() != null
    }

    private fun startClash() {
        val vpnRequest = startClashService()
        if (vpnRequest != null) {
            Toast.makeText(this, R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
            return
        }
        UiStore(this).widgetRunning = true
        refreshWidget()
        Toast.makeText(this, R.string.external_control_started, Toast.LENGTH_LONG).show()
    }

    private fun stopClash() {
        stopClashService()
        UiStore(this).widgetRunning = false
        refreshWidget()
        Toast.makeText(this, R.string.external_control_stopped, Toast.LENGTH_LONG).show()
    }

    /**
     * Refresh the home-screen widget now, and once more after a short delay:
     * starting/stopping the service is asynchronous, so the immediate refresh
     * may still show the old state.
     */
    private fun refreshWidget() {
        TuxunWidgetProvider.requestUpdate(this)
        Handler(Looper.getMainLooper()).postDelayed(
            { runCatching { TuxunWidgetProvider.requestUpdate(this) } },
            2500,
        )
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
