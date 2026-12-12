package com.tuxundl.android.service.clash.module

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.tuxundl.android.common.compat.getColorCompat
import com.tuxundl.android.common.compat.pendingIntentFlags
import com.tuxundl.android.common.compat.startForegroundCompat
import com.tuxundl.android.common.constants.Components
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.common.util.withAppLanguage
import com.tuxundl.android.service.KillSwitchNotification
import com.tuxundl.android.service.R
import com.tuxundl.android.service.StatusProvider
import com.tuxundl.android.service.store.ServiceStore
import kotlinx.coroutines.channels.Channel

class StaticNotificationModule(service: Service) : Module<Unit>(service) {
    private val store = ServiceStore(service)

    // #100: see DynamicNotificationModule.langContext — strings go
    // through this re-wrappable context, not the service context
    // frozen in the process-start language.
    private var langContext: Context = service

    private val builder = NotificationCompat.Builder(service, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_logo_tuxundl)
        .setOngoing(true)
        .setColor(service.getColorCompat(R.color.color_tuxundl))
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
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

    private fun render() {
        // Kill switch blackhole (1.7.23): the alert notification owns
        // the foreground id; never overwrite it with the running one.
        // TunService re-triggers this render after a successful
        // recovery clears the flag.
        if (store.killSwitchBlackhole) return

        // Hide-details switch (1.7.21): same rule as the dynamic
        // module — connected only, nothing on the lock screen.
        val hideDetails = store.privacyHideNotification

        val notification = if (hideDetails) {
            builder
                .setContentTitle(
                    langContext.getString(
                        R.string.privacy_notification_connected
                    )
                )
                .setContentText(null)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .build()
        } else {
            val profileName = StatusProvider.currentProfile
                ?: langContext.getString(R.string.notification_no_profile)

            builder
                .setContentTitle(
                    langContext.getString(
                        R.string.notification_title_running, profileName
                    )
                )
                .setContentText(langContext.getText(R.string.running))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
        }

        service.startForegroundCompat(R.id.nf_clash_status, notification)
    }

    override suspend fun run() {
        val loaded = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_PROFILE_LOADED)
        }

        val privacyChanged = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_PRIVACY_NOTIFICATION_CHANGED)
        }

        val languageChanged = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_LANGUAGE_CHANGED)
        }

        while (true) {
            kotlinx.coroutines.selects.select<Unit> {
                loaded.onReceive { render() }
                privacyChanged.onReceive { render() }
                languageChanged.onReceive {
                    // #100: re-wrap in the new language, rename the
                    // channel to match and repost; never let a
                    // failure here kill the module.
                    runCatching {
                        val tag =
                            it.getStringExtra(Intents.EXTRA_LANGUAGE) ?: ""
                        langContext = service.withAppLanguage(tag)
                        createNotificationChannel(service, langContext)
                        if (store.killSwitchBlackhole) {
                            KillSwitchNotification.repost(service, tag)
                        } else {
                            render()
                        }
                    }.onFailure { e ->
                        Log.w("Language refresh failed: $e", e)
                    }
                }
            }
        }
    }

    companion object {
        const val CHANNEL_ID = "clash_status_channel"

        fun createNotificationChannel(
            service: Service,
            context: Context = service,
        ) {
            NotificationManagerCompat.from(service).createNotificationChannel(
                NotificationChannelCompat.Builder(
                    CHANNEL_ID,
                    NotificationManagerCompat.IMPORTANCE_LOW
                ).setName(context.getText(R.string.clash_service_status_channel)).build()
            )
        }

        fun notifyLoadingNotification(service: Service) {
            val notification =
                NotificationCompat.Builder(service, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_logo_tuxundl)
                    .setOngoing(true)
                    .setColor(service.getColorCompat(R.color.color_tuxundl))
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setContentTitle(service.getText(R.string.loading))
                    .build()

            service.startForegroundCompat(R.id.nf_clash_status, notification)
        }
    }
}