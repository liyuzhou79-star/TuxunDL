package com.tuxundl.android.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.getSystemService
import com.tuxundl.android.common.Global
import com.tuxundl.android.common.compat.pendingIntentFlags
import com.tuxundl.android.common.compat.startForegroundServiceCompat
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.common.util.componentName
import com.tuxundl.android.common.util.setUUID
import com.tuxundl.android.service.data.Imported
import com.tuxundl.android.service.data.ImportedDao
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.service.util.importedDir
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

class ProfileReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED -> {
                Global.launch {
                    reset()

                    val service = Intent(Intents.ACTION_PROFILE_SCHEDULE_UPDATES)
                        .setComponent(ProfileWorker::class.componentName)

                    context.startForegroundServiceCompat(service)
                }
            }
            Intents.ACTION_PROFILE_REQUEST_UPDATE -> {
                val redirect = intent.setComponent(ProfileWorker::class.componentName)

                context.startForegroundServiceCompat(redirect)
            }
        }
    }

    companion object {
        private val lock = Mutex()
        private var initialized: Boolean = false

        // #9: intent extras telling ProfileWorker how this update was
        // triggered. Only alarm-triggered (scheduled) updates are
        // retried; manual ones are not.
        const val EXTRA_SCHEDULED = "scheduled"
        const val EXTRA_RETRY_ATTEMPT = "retryAttempt"

        // #9: at most 2 retries — 5 minutes after the first failure,
        // 30 minutes after the second. A third failure gives up and
        // re-arms the next regular round instead.
        const val MAX_RETRY_ATTEMPTS = 2

        private val RETRY_DELAY_MS = mapOf(
            1 to TimeUnit.MINUTES.toMillis(5),
            2 to TimeUnit.MINUTES.toMillis(30),
        )

        suspend fun rescheduleAll(context: Context) = lock.withLock {
            if (initialized)
                return

            initialized = true

            Log.i("Reschedule all profiles update")

            ImportedDao().queryAllUUIDs()
                .mapNotNull { ImportedDao().queryByUUID(it) }
                .filter { it.type != Profile.Type.File }
                .forEach { scheduleNext(context, it) }
        }

        fun cancelNext(context: Context, imported: Imported) {
            val intent = pendingIntentOf(context, imported)

            context.getSystemService<AlarmManager>()?.cancel(intent)
        }

        fun schedule(context: Context, imported: Imported) {
            val intent = pendingIntentOf(context, imported)

            context.getSystemService<AlarmManager>()?.cancel(intent)

            intent.send(context, 0, null)
        }

        // #9: schedule one retry of a failed scheduled update. A
        // one-shot RTC alarm carrying retryAttempt (1 or 2) — not
        // scheduleNext, whose 15-minute floor and config.yaml-mtime
        // anchor fit neither a 5/30-minute retry nor a failure that
        // never touched config.yaml. Returns the trigger time so the
        // worker can tell the user when the retry happens.
        fun scheduleRetry(context: Context, imported: Imported, attempt: Int): Long {
            val intent = pendingIntentOf(context, imported, scheduled = true, retryAttempt = attempt)

            context.getSystemService<AlarmManager>()?.cancel(intent)

            val delay = RETRY_DELAY_MS[attempt] ?: RETRY_DELAY_MS.getValue(MAX_RETRY_ATTEMPTS)
            val triggerAt = System.currentTimeMillis() + delay

            context.getSystemService<AlarmManager>()
                ?.set(AlarmManager.RTC, triggerAt, intent)

            return triggerAt
        }

        // #9: re-arm the next regular round anchored at now, for a
        // scheduled update that finally failed. scheduleNext cannot do
        // this: it anchors at config.yaml's mtime, which a failed
        // update never changed, so it would fire immediately. The
        // success path keeps using scheduleNext as before. Returns the
        // next trigger time, or null when this profile has no
        // scheduled updates (interval under 15 minutes).
        fun scheduleNextFromNow(context: Context, imported: Imported): Long? {
            val intent = pendingIntentOf(context, imported, scheduled = true)

            context.getSystemService<AlarmManager>()?.cancel(intent)

            if (imported.interval < TimeUnit.MINUTES.toMillis(15))
                return null

            val next = System.currentTimeMillis() + imported.interval

            context.getSystemService<AlarmManager>()
                ?.set(AlarmManager.RTC, next, intent)

            return next
        }

        fun scheduleNext(context: Context, imported: Imported) {
            val intent = pendingIntentOf(context, imported, scheduled = true)

            context.getSystemService<AlarmManager>()?.cancel(intent)

            if (imported.interval < TimeUnit.MINUTES.toMillis(15))
                return

            val current = System.currentTimeMillis()
            val last = context.importedDir
                .resolve(imported.uuid.toString())
                .resolve("config.yaml")
                .lastModified()

            // file not existed
            if (last < 0)
                return

            val interval = (imported.interval - (current - last)).coerceAtLeast(0)

            context.getSystemService<AlarmManager>()
                ?.set(AlarmManager.RTC, current + interval, intent)
        }

        private suspend fun reset() = lock.withLock {
            initialized = false
        }

        private fun pendingIntentOf(
            context: Context,
            imported: Imported,
            scheduled: Boolean = false,
            retryAttempt: Int = 0,
        ): PendingIntent {
            // #9: extras ride on the same PendingIntent identity
            // (requestCode 0, same action/component/uuid — extras do
            // not affect identity), so scheduling a retry, a next
            // round, or a manual update all cancel/replace each other:
            // at most one pending alarm per profile. schedule() leaves
            // scheduled=false (manual, no retry); scheduleNext /
            // scheduleRetry / scheduleNextFromNow set scheduled=true.
            val intent = Intent(Intents.ACTION_PROFILE_REQUEST_UPDATE)
                .setComponent(ProfileReceiver::class.componentName)
                .setUUID(imported.uuid)
                .putExtra(EXTRA_SCHEDULED, scheduled)
                .putExtra(EXTRA_RETRY_ATTEMPT, retryAttempt)

            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        }
    }
}