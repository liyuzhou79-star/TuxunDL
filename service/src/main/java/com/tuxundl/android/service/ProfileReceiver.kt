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
import com.tuxundl.android.common.util.uuid
import com.tuxundl.android.service.data.Imported
import com.tuxundl.android.service.data.ImportedDao
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.service.util.importedDir
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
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

                    // #168: Android 12+ restricts starting a
                    // foreground service from the background.
                    // TIME_SET/TIMEZONE_CHANGED (and boot) can
                    // arrive with no exemption, and the resulting
                    // ForegroundServiceStartNotAllowedException
                    // must not take the :background process (and
                    // the VPN with it) down. The worker's job on
                    // this path is only rescheduleAll(), so run
                    // that directly here as the degradation.
                    runCatching {
                        context.startForegroundServiceCompat(service)
                    }.onFailure {
                        Log.w("Profile schedule service start refused, rescheduling inline: $it")
                        runCatching { rescheduleAll(context) }
                            .onFailure { e -> Log.w("Inline profile reschedule failed: $e") }
                    }
                }
            }
            Intents.ACTION_PROFILE_REQUEST_UPDATE -> {
                val redirect = intent.setComponent(ProfileWorker::class.componentName)

                // #168: same background-FGS restriction as above
                // on the alarm path. A refused start must not
                // crash the receiver; a scheduled update is
                // re-armed through the retry alarm so it is not
                // silently lost, a manual one is only logged
                // (the user is in the app and can retry).
                runCatching {
                    context.startForegroundServiceCompat(redirect)
                }.onFailure {
                    Log.w("Profile update service start refused: $it")

                    val scheduled = intent.getBooleanExtra(EXTRA_SCHEDULED, false)
                    val uuid = intent.uuid
                    if (scheduled && uuid != null) {
                        val attempt = intent.getIntExtra(EXTRA_RETRY_ATTEMPT, 0)
                        Global.launch {
                            runCatching {
                                val imported = ImportedDao().queryByUUID(uuid)
                                if (imported != null) {
                                    scheduleRetry(
                                        context,
                                        imported,
                                        (attempt + 1).coerceAtMost(MAX_RETRY_ATTEMPTS)
                                    )
                                }
                            }.onFailure { e ->
                                Log.w("Re-arming refused profile update failed: $e")
                            }
                        }
                    }
                }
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
        // one-shot RTC_WAKEUP alarm (#105: plain RTC is deferred by
        // Doze, so a retry could land hours late) carrying
        // retryAttempt (1 or 2) — not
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
                ?.set(AlarmManager.RTC_WAKEUP, triggerAt, intent)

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
                ?.set(AlarmManager.RTC_WAKEUP, next, intent)

            return next
        }

        fun scheduleNext(context: Context, imported: Imported) {
            val intent = pendingIntentOf(context, imported, scheduled = true)

            context.getSystemService<AlarmManager>()?.cancel(intent)

            if (imported.interval < TimeUnit.MINUTES.toMillis(15))
                return

            val current = System.currentTimeMillis()

            // #105: anchor at the last successful update, not at
            // config.yaml's mtime — every load may rewrite that
            // file (custom DNS/rules/CN-direct injection), which
            // kept pushing the next round out. The timestamp is
            // recorded by ProfileProcessor on each successful
            // apply/update (the imported table has no such column).
            // Profiles imported before this existed have no record
            // yet: fall back to the config mtime once, guarded by
            // exists() — lastModified() of a missing file is 0, not
            // negative, so the old `last < 0` guard never fired and
            // a missing config scheduled an immediate empty round.
            val last = lastSuccessfulUpdate(context, imported.uuid)
                ?: run {
                    val config = context.importedDir
                        .resolve(imported.uuid.toString())
                        .resolve("config.yaml")

                    if (!config.exists()) return

                    config.lastModified().takeIf { it > 0 } ?: return
                }

            val interval = (imported.interval - (current - last)).coerceAtLeast(0)

            context.getSystemService<AlarmManager>()
                ?.set(AlarmManager.RTC_WAKEUP, current + interval, intent)
        }

        /**
         * #105: remember when [uuid] last updated successfully, so
         * [scheduleNext] anchors there instead of config.yaml's
         * mtime. Written by ProfileProcessor after a successful
         * apply/update; a sidecar file because the imported table
         * carries no last-update column. Best-effort: a failed
         * write only means the next round falls back to the
         * config-mtime anchor once.
         */
        fun recordSuccessfulUpdate(context: Context, uuid: UUID) {
            try {
                val file = lastUpdateFile(context, uuid)
                file.parentFile?.mkdirs()

                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(System.currentTimeMillis().toString())
                if (!tmp.renameTo(file)) {
                    file.writeText(System.currentTimeMillis().toString())
                    tmp.delete()
                }
            } catch (e: Exception) {
                Log.w("Record last update time for $uuid failed: $e")
            }
        }

        /** #105/#112: drop the anchor record (profile deleted). */
        fun clearSuccessfulUpdate(context: Context, uuid: UUID) {
            try {
                lastUpdateFile(context, uuid).delete()
            } catch (e: Exception) {
                Log.w("Clear last update time for $uuid failed: $e")
            }
        }

        private fun lastSuccessfulUpdate(context: Context, uuid: UUID): Long? {
            val file = lastUpdateFile(context, uuid)

            if (!file.exists()) return null

            return try {
                file.readText().trim().toLongOrNull()?.takeIf { it > 0 }
            } catch (e: Exception) {
                null
            }
        }

        private fun lastUpdateFile(context: Context, uuid: UUID): File =
            context.filesDir.resolve("profile-last-update").resolve(uuid.toString())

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