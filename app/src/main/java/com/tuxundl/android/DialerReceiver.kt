package com.tuxundl.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.design.store.UiStore.Companion.mainActivityAlias
import com.tuxundl.android.service.R as ServiceR

/**
 * Dialer recovery code (*#*#<code>#*#*): the way back in after the
 * launcher icon was hidden from Settings. The code is user-chosen
 * (4-10 digits, Settings -> Privacy -> Recovery code); until one is
 * set, the default 8898635 (TuxunDL in T9) applies, and setting a
 * custom code retires the default. The manifest filter therefore
 * takes every secret code and the comparison happens here.
 *
 * The old version only called startActivity from here. Since
 * Android 10 the system silently drops activity starts from the
 * background, so on current Android the code did nothing at all and
 * the user stayed locked out (reported on a real device,
 * 2026-12-12). Now three things happen, each covering the others:
 *
 * 1. The launcher alias is re-enabled and the settings switch state
 *    is synced, so the icon is back even if notifications are off.
 * 2. A high-priority notification is posted; tapping it is a real
 *    user action and is exempt from the background-start block
 *    (same route ProxyScheduler uses for scheduled starts).
 * 3. A direct start is still attempted for the cases where the app
 *    is exempt (already in the foreground); when blocked it is
 *    dropped silently and the notification/icon carry the user in.
 */
class DialerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // #61: only the real dialer secret-code broadcast counts.
        // The receiver is exported (the dialer is another app), so
        // without this check any app could fire an explicit intent
        // with a guessed code in the data URI and brute-force the
        // recovery code in the background. The genuine broadcast is
        // a protected broadcast third-party apps cannot send.
        if (intent.action != SECRET_CODE_ACTION) return

        // Every secret code lands here now; only ours counts. The
        // code rides in the data URI host: android_secret_code://<code>.
        val code = intent.data?.host ?: return

        // #61: persisted failure rate limit. The count and the
        // cooldown live in their own preferences file so killing
        // the app (or rebooting) does not reset them; while cooling
        // down every attempt is dropped, right or wrong.
        val guard = context.getSharedPreferences(
            GUARD_PREFS,
            Context.MODE_PRIVATE,
        )
        val now = System.currentTimeMillis()
        if (now < guard.getLong(KEY_COOLDOWN_UNTIL, 0L)) return

        if (code != UiStore(context).effectiveRecoveryCode) {
            val fails = guard.getInt(KEY_FAIL_COUNT, 0) + 1
            val editor = guard.edit().putInt(KEY_FAIL_COUNT, fails)
            if (fails >= FAILS_BEFORE_COOLDOWN) {
                // 1 minute, doubling per further failure, capped
                // at 1 hour: a 4-digit code cannot be walked in any
                // reasonable time, and a user who mistyped a few
                // times is only briefly locked out.
                val shift = (fails - FAILS_BEFORE_COOLDOWN)
                    .coerceAtMost(6)
                val cooldownMs = (BASE_COOLDOWN_MS shl shift)
                    .coerceAtMost(MAX_COOLDOWN_MS)
                editor.putLong(KEY_COOLDOWN_UNTIL, now + cooldownMs)
            }
            // commit, not apply: the count/cooldown must survive
            // the process being killed right after a failed try.
            editor.commit()
            return
        }

        guard.edit()
            .putInt(KEY_FAIL_COUNT, 0)
            .putLong(KEY_COOLDOWN_UNTIL, 0L)
            .commit()

        restoreLauncherIcon(context)
        notifyRecovery(context)

        context.startActivity(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun restoreLauncherIcon(context: Context) {
        context.packageManager.setComponentEnabledSetting(
            context.mainActivityAlias,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        UiStore(context).hideAppIcon = false
    }

    private fun notifyRecovery(context: Context) {
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.dialer_recovery_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
        }

        val tap = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(ServiceR.drawable.ic_logo_tuxundl)
            .setContentTitle(context.getString(R.string.dialer_recovery_title))
            .setContentText(context.getString(R.string.dialer_recovery_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .addAction(
                0,
                context.getString(R.string.dialer_recovery_open),
                tap,
            )
            .build()

        try {
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS not granted: the restored icon is
            // still there for the user, nothing more we can do.
        }
    }

    private companion object {
        const val CHANNEL_ID = "dialer_recovery"
        const val NOTIFICATION_ID = 8898635

        /** The dialer's protected secret-code broadcast action. */
        const val SECRET_CODE_ACTION =
            "android.provider.Telephony.SECRET_CODE"

        // #61 failure rate-limit bookkeeping (see onReceive).
        const val GUARD_PREFS = "dialer_recovery_guard"
        const val KEY_FAIL_COUNT = "fail_count"
        const val KEY_COOLDOWN_UNTIL = "cooldown_until"
        const val FAILS_BEFORE_COOLDOWN = 5
        const val BASE_COOLDOWN_MS = 60_000L
        const val MAX_COOLDOWN_MS = 60L * 60L * 1000L
    }
}
