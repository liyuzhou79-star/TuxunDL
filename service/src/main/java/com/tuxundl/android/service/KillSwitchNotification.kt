package com.tuxundl.android.service

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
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
import com.tuxundl.android.common.util.withAppLanguage
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.sendBroadcastSelf

/**
 * Kill switch blackhole alert (1.7.23).
 *
 * Posted on the same foreground notification id as the running
 * notification (nf_clash_status) so it replaces it, but on its own
 * high-importance channel: the user must notice that the network is
 * being held down. The text carries no profile name or traffic.
 * With hide-notification-details on (#67) the visibility drops to
 * PRIVATE and the reason detail is omitted, so the lock screen
 * shows that something needs attention without saying why; the
 * channel stays high-importance either way.
 */
object KillSwitchNotification {
    const val CHANNEL_ID = "kill_switch_alert_channel"

    // Distinct request codes for the two action PendingIntents; the
    // content intent reuses nf_vpn_status like the running one.
    private const val REQUEST_RECOVER = 7101
    private const val REQUEST_DISCONNECT = 7102

    // #100: last alert shown, so a language switch can repost the
    // same alert in the new language (the modules own the
    // broadcast; this object only remembers what it posted).
    private var lastReason: String? = null
    private var lastLanguageTag: String? = null

    fun createNotificationChannel(
        service: Service,
        context: Context = service,
    ) {
        NotificationManagerCompat.from(service).createNotificationChannel(
            NotificationChannelCompat.Builder(
                CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            ).setName(context.getText(R.string.privacy_kill_switch_channel)).build()
        )
    }

    private fun actionIntent(service: Service, action: String): Intent =
        Intent(action).setClass(service, KillSwitchReceiver::class.java)

    private fun build(
        service: Service,
        reason: String,
        languageTag: String? = lastLanguageTag,
        alertAgain: Boolean = true,
    ): android.app.Notification {
        // #100: resolve strings in the latest known app language;
        // the service context alone is frozen at process start.
        val ctx = runCatching {
            languageTag?.let { service.withAppLanguage(it) }
        }.getOrNull() ?: service

        // #67: honour hide-notification-details (see class doc).
        val hideDetails = runCatching {
            ServiceStore(service).privacyHideNotification
        }.getOrDefault(false)

        return NotificationCompat.Builder(service, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_logo_tuxundl)
            .setOngoing(true)
            .setColor(service.getColorCompat(R.color.color_tuxundl))
            // Re-posting with an updated reason (a failed recovery)
            // must alert again; a language-only repost (#100) must
            // not, hence alertAgain.
            .setOnlyAlertOnce(!alertAgain)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(
                if (hideDetails) {
                    NotificationCompat.VISIBILITY_PRIVATE
                } else {
                    NotificationCompat.VISIBILITY_PUBLIC
                }
            )
            .setForegroundServiceBehavior(
                NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
            )
            .setContentTitle(ctx.getText(R.string.privacy_kill_switch_active))
            .setContentText(ctx.getText(R.string.privacy_kill_switch_active_body))
            .apply {
                if (reason.isNotBlank() && !hideDetails) {
                    setStyle(
                        NotificationCompat.BigTextStyle().bigText(
                            ctx.getString(
                                R.string.privacy_kill_switch_active_body
                            ) + "\n" + reason
                        )
                    )
                }
            }
            .setContentIntent(
                PendingIntent.getActivity(
                    service,
                    R.id.nf_vpn_status,
                    Intent().setComponent(Components.MAIN_ACTIVITY)
                        .setFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP
                        ),
                    pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
                )
            )
            .addAction(
                0,
                ctx.getText(R.string.privacy_kill_switch_recover),
                PendingIntent.getBroadcast(
                    service,
                    REQUEST_RECOVER,
                    actionIntent(service, Intents.ACTION_KILL_SWITCH_RECOVER),
                    pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
                )
            )
            .addAction(
                0,
                ctx.getText(R.string.privacy_kill_switch_disconnect),
                PendingIntent.getBroadcast(
                    service,
                    REQUEST_DISCONNECT,
                    actionIntent(service, Intents.ACTION_CLASH_REQUEST_STOP),
                    pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
                )
            )
            .build()
    }

    /**
     * Show the alert as the foreground notification, replacing the
     * running/loading one on the same id.
     */
    fun showForeground(service: Service, reason: String) {
        lastReason = reason
        createNotificationChannel(service)

        service.startForegroundCompat(R.id.nf_clash_status, build(service, reason))
    }

    /**
     * Show the alert as a regular notification. Used when the
     * blackhole TUN could not be established and the service is
     * stopping: a foreground notification would be removed with the
     * service, this one stays until the user deals with it.
     */
    fun show(service: Service, reason: String) {
        lastReason = reason
        createNotificationChannel(service)

        NotificationManagerCompat.from(service)
            .notify(R.id.nf_clash_status, build(service, reason))
    }

    /**
     * #100: repost the current alert in the newly picked language
     * without alerting again. No-op when no alert was ever shown in
     * this process; failures are swallowed by the caller.
     */
    fun repost(service: Service, languageTag: String) {
        lastLanguageTag = languageTag
        val reason = lastReason ?: return
        createNotificationChannel(
            service,
            service.withAppLanguage(languageTag),
        )
        NotificationManagerCompat.from(service).notify(
            R.id.nf_clash_status,
            build(service, reason, languageTag, alertAgain = false),
        )
    }
}

/**
 * Receives the alert notification's action PendingIntents (explicit
 * component, not exported) and forwards them as self broadcasts:
 * recover goes to TunService's blackhole wait, disconnect is the
 * ordinary user-request-stop signal.
 */
class KillSwitchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intents.ACTION_KILL_SWITCH_RECOVER ->
                context.sendBroadcastSelf(Intent(Intents.ACTION_KILL_SWITCH_RECOVER))
            Intents.ACTION_CLASH_REQUEST_STOP ->
                context.sendBroadcastSelf(Intent(Intents.ACTION_CLASH_REQUEST_STOP))
        }
    }
}
