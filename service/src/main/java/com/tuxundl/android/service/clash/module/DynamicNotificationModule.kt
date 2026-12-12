package com.tuxundl.android.service.clash.module

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import com.tuxundl.android.common.compat.getColorCompat
import com.tuxundl.android.common.compat.pendingIntentFlags
import com.tuxundl.android.common.constants.Components
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.util.ticker
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.util.trafficDownload
import com.tuxundl.android.core.util.trafficUpload
import com.tuxundl.android.service.R
import com.tuxundl.android.service.StatusProvider
import com.tuxundl.android.service.store.ServiceStore
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import java.util.concurrent.TimeUnit

class DynamicNotificationModule(service: Service) : Module<Unit>(service) {
    private val store = ServiceStore(service)

    /** Hide-details switch (1.7.21): re-read on every render. */
    private val hideDetails: Boolean
        get() = store.privacyHideNotification

    private fun runningTitle(): String =
        if (hideDetails) {
            service.getString(R.string.privacy_notification_connected)
        } else {
            service.getString(
                R.string.notification_title_running,
                StatusProvider.currentProfile
                    ?: service.getString(R.string.notification_no_profile)
            )
        }

    private val builder = NotificationCompat.Builder(service, StaticNotificationModule.CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_logo_tuxundl)
        .setOngoing(true)
        .setColor(service.getColorCompat(R.color.color_tuxundl))
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setContentTitle(runningTitle())
        .setVisibility(
            if (hideDetails) {
                NotificationCompat.VISIBILITY_SECRET
            } else {
                NotificationCompat.VISIBILITY_PRIVATE
            }
        )
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(
            PendingIntent.getActivity(
                service,
                R.id.nf_clash_status,
                Intent().setComponent(Components.MAIN_ACTIVITY)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        )

    private val notificationManager = NotificationManagerCompat.from(service)

    /** Re-render after the hide-details switch is toggled (1.7.21). */
    private fun renderPrivacyState() {
        // Kill switch blackhole (1.7.23): the alert notification owns
        // the foreground id; never overwrite it with the running one.
        if (store.killSwitchBlackhole) return

        builder
            .setContentTitle(runningTitle())
            .setVisibility(
                if (hideDetails) {
                    NotificationCompat.VISIBILITY_SECRET
                } else {
                    NotificationCompat.VISIBILITY_PRIVATE
                }
            )
        if (hideDetails) {
            builder.setContentText(null).setSubText(null)
            notificationManager.notify(
                R.id.nf_clash_status,
                builder.build()
            )
        } else {
            update()
        }
    }

    private fun update() {
        // Kill switch blackhole (1.7.23): leave the alert notification
        // alone (see renderPrivacyState).
        if (store.killSwitchBlackhole) return

        // Hidden: no rates or totals to refresh, and the per-second
        // repost would only waste battery (1.7.21).
        if (hideDetails) return

        val now = Clash.queryTrafficNow()
        val total = Clash.queryTrafficTotal()

        val uploading = now.trafficUpload()
        val downloading = now.trafficDownload()
        val uploaded = total.trafficUpload()
        val downloaded = total.trafficDownload()

        val notification = builder
            .setContentText(
                service.getString(
                    R.string.notification_traffic_now,
                    "$uploading/s", "$downloading/s"
                )
            )
            .setSubText(
                service.getString(
                    R.string.notification_traffic_total,
                    uploaded, downloaded
                )
            )
            .build()

        notificationManager.notify(R.id.nf_clash_status, notification)
    }

    override suspend fun run() = coroutineScope {
        var shouldUpdate = service.getSystemService<PowerManager>()?.isInteractive ?: true

        val screenToggle = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }

        val profileLoaded = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_PROFILE_LOADED)
        }

        val privacyChanged = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_PRIVACY_NOTIFICATION_CHANGED)
        }

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (true) {
            select<Unit> {
                screenToggle.onReceive {
                    when (it.action) {
                        Intent.ACTION_SCREEN_ON ->
                            shouldUpdate = true
                        Intent.ACTION_SCREEN_OFF ->
                            shouldUpdate = false
                    }
                }
                profileLoaded.onReceive {
                    builder.setContentTitle(runningTitle())
                }
                privacyChanged.onReceive {
                    renderPrivacyState()
                }
                if (shouldUpdate) {
                    ticker.onReceive {
                        update()
                    }
                }
            }
        }
    }
}