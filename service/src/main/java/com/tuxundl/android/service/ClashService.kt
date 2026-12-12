package com.tuxundl.android.service

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.service.clash.clashRuntime
import com.tuxundl.android.service.clash.module.*
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.sendClashStarted
import com.tuxundl.android.service.util.sendClashStarting
import com.tuxundl.android.service.util.sendClashStopped
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

class ClashService : BaseService() {
    private val self: ClashService
        get() = this

    private var reason: String? = null

    // #34: latest startId / runtime-finished flag (see TunService).
    @Volatile
    private var lastStartId = 0

    @Volatile
    private var runtimeFinished = false

    private fun stopSelfLatest() {
        val startId = lastStartId

        if (startId > 0)
            stopSelf(startId)
        else
            stopSelf()
    }

    // #1/#2: only the instance that won the run owns the shared state.
    // A rejected second instance must not clear the flag, send "stopped",
    // or delete the boot marker in onDestroy.
    private var ownsService = false

    // #8: "started" is sent once, on the first successful config load.
    private var startedBroadcastSent = false

    private val runtime = clashRuntime {
        val store = ServiceStore(self)

        val close = install(CloseModule(self))
        val config = install(ConfigurationModule(self))
        val network = install(NetworkObserveModule(self))

        if (store.dynamicNotification)
            install(DynamicNotificationModule(self))
        else
            install(StaticNotificationModule(self))

        install(AppListCacheModule(self))
        install(TimeZoneModule(self))
        install(SuspendModule(self))

        try {
            while (isActive) {
                val quit = select<Boolean> {
                    close.onEvent {
                        true
                    }
                    config.onEvent { event ->
                        when (event) {
                            is ConfigurationModule.ConfigEvent.LoadFailed -> {
                                reason = event.message

                                true
                            }
                            ConfigurationModule.ConfigEvent.Loaded -> {
                                // #8: the service is only "started" once
                                // the config has actually loaded — not
                                // when onStartCommand merely arrived.
                                if (!startedBroadcastSent) {
                                    startedBroadcastSent = true

                                    self.sendClashStarted()
                                }

                                false
                            }
                        }
                    }
                    network.onEvent {
                        false
                    }
                }

                if (quit) break
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // #33: a plain cancellation (user stop / destroy) is not a
            // failure and must not become the stop reason. Only a
            // cancellation carrying a real cause — a critical module
            // failure, which ClashRuntime reports as a
            // CancellationException with that message — is reported.
            val causeMessage = e.cause?.message
                ?: e.message?.takeIf { it.startsWith("Critical module") }

            if (causeMessage != null) {
                Log.e("Create clash runtime: $causeMessage", e)
                reason = causeMessage
            }
        } catch (e: Exception) {
            Log.e("Create clash runtime: ${e.message}", e)

            reason = e.cause?.message ?: e.message
        } finally {
            runtimeFinished = true

            withContext(NonCancellable) {
                stopSelfLatest()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        if (StatusProvider.serviceRunning)
            return stopSelf()

        ownsService = true
        StatusProvider.serviceRunning = true

        StaticNotificationModule.createNotificationChannel(this)
        StaticNotificationModule.notifyLoadingNotification(this)

        runtime.launch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId

        if (ownsService && runtimeFinished) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // #8: only "starting" here — "started" waits for the first
        // config load (see the runtime loop). This also covers the
        // START_STICKY restart, which arrives with a null intent.
        // A second startService call after startup must not drag the
        // UI back to "starting".
        if (ownsService && !startedBroadcastSent)
            sendClashStarting()

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        return Binder()
    }

    override fun onDestroy() {
        if (ownsService) {
            StatusProvider.serviceRunning = false

            sendClashStopped(reason)

            Log.i("ClashService destroyed: ${reason ?: "successfully"}")
        } else {
            Log.d("ClashService destroyed without ownership, skipping cleanup")
        }

        // Job cancellation lives in BaseService.onDestroy (#4: exactly
        // once, cancel only, never join on the main thread).
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        runtime.requestGc()
    }
}
