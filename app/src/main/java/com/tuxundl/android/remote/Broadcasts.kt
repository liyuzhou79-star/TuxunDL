package com.tuxundl.android.remote

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.tuxundl.android.common.compat.registerReceiverCompat
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.constants.Permissions
import com.tuxundl.android.common.log.Log
import java.util.*

class Broadcasts(private val context: Application) {
    interface Observer {
        fun onServiceRecreated()
        fun onStarting()
        fun onStarted()
        fun onStopped(cause: String?)
        fun onProfileChanged()
        fun onProfileUpdateCompleted(uuid: UUID?, pruneMessage: String?)
        fun onProfileUpdateFailed(uuid: UUID?, reason: String?)
        fun onProfileLoaded()
        fun onProfileLoadFailed(reason: String?)
    }

    var clashRunning: Boolean = false

    private var registered = false
    private val receivers = mutableListOf<Observer>()
    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.`package` != context?.packageName)
                return

            when (intent?.action) {
                Intents.ACTION_SERVICE_RECREATED -> {
                    clashRunning = false

                    receivers.forEach {
                        it.onServiceRecreated()
                    }
                }
                Intents.ACTION_CLASH_STARTING -> {
                    // Starting, not started: the tunnel is not usable
                    // yet, so clashRunning stays false (#8).
                    receivers.forEach {
                        it.onStarting()
                    }
                }
                Intents.ACTION_CLASH_STARTED -> {
                    clashRunning = true

                    receivers.forEach {
                        it.onStarted()
                    }
                }
                Intents.ACTION_CLASH_STOPPED -> {
                    clashRunning = false

                    receivers.forEach {
                        it.onStopped(intent.getStringExtra(Intents.EXTRA_STOP_REASON))
                    }
                }
                Intents.ACTION_PROFILE_CHANGED ->
                    receivers.forEach {
                        it.onProfileChanged()
                    }
                // #62: a missing or malformed UUID extra must not
                // crash the UI process in onReceive; observers
                // already accept a null uuid.
                Intents.ACTION_PROFILE_UPDATE_COMPLETED -> {
                    val uuid = parseUuid(intent)
                    val pruneMessage =
                        intent.getStringExtra(Intents.EXTRA_PRUNE_MESSAGE)
                    receivers.forEach {
                        it.onProfileUpdateCompleted(uuid, pruneMessage)
                    }
                }
                Intents.ACTION_PROFILE_UPDATE_FAILED -> {
                    val uuid = parseUuid(intent)
                    receivers.forEach {
                        it.onProfileUpdateFailed(
                            uuid,
                            intent.getStringExtra(Intents.EXTRA_FAIL_REASON))
                    }
                }
                Intents.ACTION_PROFILE_LOADED -> {
                    receivers.forEach {
                        it.onProfileLoaded()
                    }
                }
                Intents.ACTION_PROFILE_LOAD_FAILED -> {
                    receivers.forEach {
                        it.onProfileLoadFailed(intent.getStringExtra(Intents.EXTRA_FAIL_REASON))
                    }
                }
            }
        }
    }

    fun addObserver(observer: Observer) {
        receivers.add(observer)
    }

    fun removeObserver(observer: Observer) {
        receivers.remove(observer)
    }

    private fun parseUuid(intent: Intent): UUID? =
        runCatching {
            UUID.fromString(intent.getStringExtra(Intents.EXTRA_UUID))
        }.getOrNull()

    fun register() {
        if (registered)
            return

        try {
            // #62: require the self-broadcast permission, like
            // TileService and the service modules already do.
            // Without it the receiver was exported on API 33+ and
            // any app could forge "stopped" / "update failed" by
            // setting the target package to ours (the package check
            // in onReceive is sender-filled and proves nothing).
            context.registerReceiverCompat(broadcastReceiver, IntentFilter().apply {
                addAction(Intents.ACTION_SERVICE_RECREATED)
                addAction(Intents.ACTION_CLASH_STARTING)
                addAction(Intents.ACTION_CLASH_STARTED)
                addAction(Intents.ACTION_CLASH_STOPPED)
                addAction(Intents.ACTION_PROFILE_CHANGED)
                addAction(Intents.ACTION_PROFILE_UPDATE_COMPLETED)
                addAction(Intents.ACTION_PROFILE_UPDATE_FAILED)
                addAction(Intents.ACTION_PROFILE_LOADED)
                addAction(Intents.ACTION_PROFILE_LOAD_FAILED)
            }, Permissions.RECEIVE_SELF_BROADCASTS, null)

            // #62: the flag was never set, so unregister() always
            // early-returned and a second register() stacked a
            // duplicate receiver.
            registered = true

            clashRunning = StatusClient(context).currentProfile() != null
        } catch (e: Exception) {
            Log.w("Register global receiver: $e", e)
        }
    }

    fun unregister() {
        if (!registered)
            return

        try {
            context.unregisterReceiver(broadcastReceiver)

            clashRunning = false
        } catch (e: Exception) {
            Log.w("Unregister global receiver: $e", e)
        } finally {
            registered = false
        }
    }
}