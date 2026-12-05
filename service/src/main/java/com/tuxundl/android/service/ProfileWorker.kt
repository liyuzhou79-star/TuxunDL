package com.tuxundl.android.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.tuxundl.android.common.compat.getColorCompat
import com.tuxundl.android.common.compat.pendingIntentFlags
import com.tuxundl.android.common.compat.startForegroundCompat
import com.tuxundl.android.common.constants.Components
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.id.UndefinedIds
import com.tuxundl.android.common.util.setUUID
import com.tuxundl.android.common.util.uuid
import com.tuxundl.android.service.data.ImportedDao
import com.tuxundl.android.service.util.scrubUrl
import com.tuxundl.android.service.util.sendProfileUpdateCompleted
import com.tuxundl.android.service.util.sendProfileUpdateFailed
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit

class ProfileWorker : BaseService() {
    private val service: ProfileWorker
        get() = this

    private val jobs = mutableListOf<Job>()

    override fun onCreate() {
        super.onCreate()

        createChannels()

        foreground()

        launch {
            delay(TimeUnit.SECONDS.toMillis(10))

            while (true) {
                jobs.removeFirstOrNull()?.join() ?: break
            }

            stopSelf()
        }
    }

    override fun onDestroy() {
        stopForeground(true)

        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        when (intent?.action) {
            Intents.ACTION_PROFILE_REQUEST_UPDATE -> {
                intent.uuid?.also {
                    // #9: the alarm intent carries whether this is a
                    // scheduled update and which retry it is; the
                    // extras survive ProfileReceiver forwarding the
                    // intent to this service with setComponent.
                    val scheduled = intent.getBooleanExtra(ProfileReceiver.EXTRA_SCHEDULED, false)
                    val retryAttempt = intent.getIntExtra(ProfileReceiver.EXTRA_RETRY_ATTEMPT, 0)

                    val job = launch {
                        run(it, scheduled, retryAttempt)
                    }

                    jobs.add(job)
                }
            }
            Intents.ACTION_PROFILE_SCHEDULE_UPDATES -> {
                val job = launch {
                    ProfileReceiver.rescheduleAll(service)

                    delay(TimeUnit.SECONDS.toMillis(30))
                }

                jobs.add(job)
            }
        }

        return START_NOT_STICKY
    }

    private suspend fun run(uuid: UUID, scheduled: Boolean, retryAttempt: Int) {
        val imported = ImportedDao().queryByUUID(uuid) ?: return

        try {
            processing(imported.name) {
                ProfileProcessor.update(this, imported.uuid, null)
            }

            completed(imported.uuid, imported.name)

            ProfileReceiver.scheduleNext(this, imported)
        } catch (e: Exception) {
            // #12: the Go HTTP error text can carry the full
            // subscription URL (with token). Scrub once here: this
            // covers both the failure notification and the broadcast
            // reason that ProfilesActivity shows in a snackbar.
            val reason = scrubUrl(this, e.message ?: "Unknown")

            // #9: only scheduled updates are retried; a manual update
            // fails once and stays failed, as before.
            if (scheduled && retryAttempt < ProfileReceiver.MAX_RETRY_ATTEMPTS) {
                val nextAttempt = retryAttempt + 1
                val nextTime = ProfileReceiver.scheduleRetry(this, imported, nextAttempt)

                failedRetry(imported.uuid, imported.name, reason, nextTime, nextAttempt)
            } else if (scheduled) {
                // #9: final failure — re-arm the next regular round
                // from now, otherwise this subscription would silently
                // stop updating until the next reboot/reschedule.
                val nextTime = ProfileReceiver.scheduleNextFromNow(this, imported)

                if (nextTime != null) {
                    failedFinal(imported.uuid, imported.name, reason, nextTime)
                } else {
                    failed(imported.uuid, imported.name, reason)
                }
            } else {
                failed(imported.uuid, imported.name, reason)
            }
        }
    }

    private fun createChannels() {
        NotificationManagerCompat.from(this).createNotificationChannelsCompat(
            listOf(
                NotificationChannelCompat.Builder(
                    SERVICE_CHANNEL,
                    NotificationManagerCompat.IMPORTANCE_LOW
                ).setName(getString(R.string.profile_service_status)).build(),
                NotificationChannelCompat.Builder(
                    STATUS_CHANNEL,
                    NotificationManagerCompat.IMPORTANCE_LOW
                ).setName(getString(R.string.profile_process_status)).build(),
                NotificationChannelCompat.Builder(
                    RESULT_CHANNEL,
                    NotificationManagerCompat.IMPORTANCE_DEFAULT
                ).setName(getString(R.string.profile_process_result)).build()
            )
        )
    }

    private fun foreground() {
        val notification = NotificationCompat.Builder(this, SERVICE_CHANNEL)
            .setContentTitle(getString(R.string.profile_updater))
            .setContentText(getString(R.string.running))
            .setColor(getColorCompat(R.color.color_tuxundl))
            .setSmallIcon(R.drawable.ic_logo_tuxundl)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        startForegroundCompat(R.id.nf_profile_worker, notification)
    }

    private suspend inline fun processing(name: String, block: () -> Unit) {
        val id = UndefinedIds.next()

        val notification = NotificationCompat.Builder(this, STATUS_CHANNEL)
            .setContentTitle(getString(R.string.profile_updating))
            .setContentText(name)
            .setColor(getColorCompat(R.color.color_tuxundl))
            .setSmallIcon(R.drawable.ic_logo_tuxundl)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setGroup(STATUS_CHANNEL)
            .build()

        NotificationManagerCompat.from(applicationContext)
            .notify(id, notification)
        try {
            block()
        } finally {
            withContext(NonCancellable) {
                NotificationManagerCompat.from(applicationContext)
                    .cancel(id)
            }
        }
    }

    private fun resultBuilder(id: Int, uuid: UUID): NotificationCompat.Builder {
        val intent = PendingIntent.getActivity(
            this,
            id,
            Intent().setComponent(Components.PROPERTIES_ACTIVITY).setUUID(uuid),
            pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
        )

        return NotificationCompat.Builder(this, RESULT_CHANNEL)
            .setColor(getColorCompat(R.color.color_tuxundl))
            .setSmallIcon(R.drawable.ic_logo_tuxundl)
            .setOnlyAlertOnce(true)
            .setContentIntent(intent)
            .setAutoCancel(true)
            .setGroup(RESULT_CHANNEL)
    }

    private fun completed(uuid: UUID, name: String) {
        val id = UndefinedIds.next()

        val notification = resultBuilder(id, uuid)
            .setContentTitle(getString(R.string.update_successfully))
            .setContentText(getString(R.string.format_update_complete, name))
            .build()

        NotificationManagerCompat.from(this)
            .notify(id, notification)

        sendProfileUpdateCompleted(uuid)
    }

    private fun failed(uuid: UUID, name: String, reason: String) {
        notifyFailure(uuid, getString(R.string.format_update_failure, name, reason))

        sendProfileUpdateFailed(uuid, reason)
    }

    // #9: the retry notification names the next retry time; the final
    // one names the next scheduled update. The broadcast reason stays
    // the bare error, as before — retry info lives only in the
    // notification.
    private fun failedRetry(uuid: UUID, name: String, reason: String, nextTime: Long, attempt: Int) {
        notifyFailure(
            uuid,
            getString(R.string.format_update_failure_retry, name, reason, formatNextTime(nextTime), attempt)
        )

        sendProfileUpdateFailed(uuid, reason)
    }

    private fun failedFinal(uuid: UUID, name: String, reason: String, nextTime: Long) {
        notifyFailure(
            uuid,
            getString(R.string.format_update_failure_final, name, reason, formatNextTime(nextTime))
        )

        sendProfileUpdateFailed(uuid, reason)
    }

    private fun notifyFailure(uuid: UUID, content: String) {
        val id = UndefinedIds.next()

        val notification = resultBuilder(id, uuid)
            .setContentTitle(getString(R.string.update_failure))
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .build()

        NotificationManagerCompat.from(this)
            .notify(id, notification)
    }

    // #9: "HH:mm" when the time is today, otherwise the date first —
    // "M月d日 HH:mm" in Chinese locales, "MMM d HH:mm" elsewhere.
    private fun formatNextTime(millis: Long): String {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply { timeInMillis = millis }

        if (now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
        ) {
            return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(millis))
        }

        val pattern = if (Locale.getDefault().language == Locale.CHINESE.language) {
            "M月d日 HH:mm"
        } else {
            "MMM d HH:mm"
        }

        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
    }

    companion object {
        private const val SERVICE_CHANNEL = "profile_service_channel"
        private const val STATUS_CHANNEL = "profile_status_channel"
        private const val RESULT_CHANNEL = "profile_result_channel"
    }

    override fun onBind(intent: Intent?): IBinder {
        return Binder()
    }
}