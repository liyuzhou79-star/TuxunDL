package com.tuxundl.android.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.tuxundl.android.common.compat.getColorCompat
import com.tuxundl.android.common.compat.registerReceiverCompat
import com.tuxundl.android.common.compat.pendingIntentFlags
import com.tuxundl.android.common.compat.startForegroundCompat
import com.tuxundl.android.common.compat.startForegroundServiceCompat
import com.tuxundl.android.common.constants.Components
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.constants.Permissions
import com.tuxundl.android.common.id.UndefinedIds
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.common.util.componentName
import com.tuxundl.android.common.util.setUUID
import com.tuxundl.android.common.util.uuid
import com.tuxundl.android.service.data.ImportedDao
import com.tuxundl.android.service.data.SourceCrypto
import com.tuxundl.android.service.store.ServiceStore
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

    // #28: jobs and lastStartId are touched from the main thread
    // (onStartCommand) and the watchdog coroutine; every access
    // goes through jobsLock. lastStartId lets the watchdog stop
    // only the incarnation it actually drained — a bare stopSelf()
    // raced a just-arrived update and onDestroy cancelled it.
    private val jobsLock = Any()
    private val jobs = mutableListOf<Job>()
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()

        createChannels()

        foreground()

        launch {
            // Drain watchdog. It used to sleep 10 s before its
            // first check, holding the foreground service (and its
            // notification) long after the work was done. Now it
            // checks immediately and then once a second while the
            // queue is empty. The 1 s poll is load-bearing, not
            // just a cadence: this coroutine runs on
            // Dispatchers.Default and can start before
            // onStartCommand has recorded the first job/startId
            // (lastStartId == 0, queue empty) — stopping then
            // would strand the service, which is what the old
            // 10 s sleep papered over. Polling also covers a
            // newer command racing stopSelf: stopSelf(startId)
            // is a no-op when a newer startId exists, and the
            // next poll drains that command's job instead of
            // stranding the service in the foreground. When
            // stopSelf does take, onDestroy cancels this scope.
            while (true) {
                val job = synchronized(jobsLock) { jobs.removeFirstOrNull() }

                if (job != null) {
                    job.join()
                    continue
                }

                val drainedStartId = synchronized(jobsLock) { lastStartId }
                if (drainedStartId != 0) {
                    stopSelf(drainedStartId)
                }

                delay(TimeUnit.SECONDS.toMillis(1))
            }
        }
    }

    override fun onDestroy() {
        stopForeground(true)

        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        val job = when (intent?.action) {
            Intents.ACTION_PROFILE_REQUEST_UPDATE -> {
                intent.uuid?.let {
                    // #9: the alarm intent carries whether this is a
                    // scheduled update and which retry it is; the
                    // extras survive ProfileReceiver forwarding the
                    // intent to this service with setComponent.
                    val scheduled = intent.getBooleanExtra(ProfileReceiver.EXTRA_SCHEDULED, false)
                    val retryAttempt = intent.getIntExtra(ProfileReceiver.EXTRA_RETRY_ATTEMPT, 0)

                    launch {
                        run(it, scheduled, retryAttempt)
                    }
                }
            }
            Intents.ACTION_PROFILE_SCHEDULE_UPDATES -> launch {
                // No trailing delay: rescheduleAll arms every
                // alarm synchronously before returning, so the
                // old 30 s sleep only held the foreground
                // service open doing nothing.
                ProfileReceiver.rescheduleAll(service)
            }
            else -> null
        }

        // #28: record the startId and enqueue atomically, even when
        // this command carried no job, so the watchdog's
        // stopSelf(startId) accounting always sees the newest
        // command.
        synchronized(jobsLock) {
            lastStartId = startId
            if (job != null) {
                jobs.add(job)
            }
        }

        return START_NOT_STICKY
    }

    private suspend fun run(uuid: UUID, scheduled: Boolean, retryAttempt: Int) {
        val imported = ImportedDao().queryByUUID(uuid) ?: return

        // 1.7.22: a scheduled update while fetch-via-proxy is on
        // and the proxy is offline is deferred, never direct and
        // never an error notification. Mark it waiting (the
        // profiles page shows it), arm the connect listener for
        // an immediate catch-up, and re-check in 5 minutes via
        // the retry alarm in case this process dies first. The
        // next regular round is re-armed by the catch-up run.
        // #71: imported is a raw row — decrypt before the
        // http/private-host checks, or ciphertext would read as
        // "not HTTP" and the deferral would never fire. An
        // undecryptable source falls through to update(), which
        // fails loudly and retries on the normal schedule.
        if (scheduled &&
            shouldDeferForProxy(SourceCrypto.decrypt(imported.source))
        ) {
            val store = ServiceStore(this)
            store.privacyFetchWaitingUuids =
                store.privacyFetchWaitingUuids + imported.uuid.toString()

            ensureConnectListener(applicationContext)
            ProfileReceiver.scheduleRetry(this, imported, 1)

            Log.i("Profile update deferred until proxy connects: ${imported.name}")
            return
        }

        val outcome = try {
            var result: ProfileProcessor.Outcome? = null
            processing(imported.name) {
                result = ProfileProcessor.update(this, imported.uuid, null)
            }
            result
        } catch (e: CancellationException) {
            // #28: cancellation (service stopping) is not a failed
            // update — no failure notification, no retry alarm.
            throw e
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

            return
        }

        // #28: the update itself succeeded; notification/scheduling
        // trouble after this point must not re-report it as failed.
        try {
            completed(imported.uuid, imported.name, outcome?.privateDirect ?: false, outcome?.pruneMessage)

            ProfileReceiver.scheduleNext(this, imported)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Profile update post-processing failed for ${imported.name}: ${e.message}", e)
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

    /**
     * #67: the hide-notification-details switch covers the update
     * notifications too, not just the connection one: no profile
     * name anywhere and nothing on the lock screen
     * (VISIBILITY_SECRET, same as the connection notification).
     */
    private val hideDetails: Boolean
        get() = runCatching {
            ServiceStore(this).privacyHideNotification
        }.getOrDefault(false)

    /** Profile name for a notification, or the app name when hidden. */
    private fun displayName(name: String): String =
        if (hideDetails) getString(R.string.launch_name) else name

    private fun foreground() {
        val notification = NotificationCompat.Builder(this, SERVICE_CHANNEL)
            .setContentTitle(getString(R.string.profile_updater))
            .setContentText(getString(R.string.running))
            .apply {
                if (hideDetails) {
                    setVisibility(NotificationCompat.VISIBILITY_SECRET)
                }
            }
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
            .setContentText(displayName(name))
            .apply {
                if (hideDetails) {
                    setVisibility(NotificationCompat.VISIBILITY_SECRET)
                }
            }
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
            .apply {
                // #67: success/failure results name the profile;
                // with details hidden they stay off the lock screen.
                if (hideDetails) {
                    setVisibility(NotificationCompat.VISIBILITY_SECRET)
                }
            }
    }

    private fun completed(
        uuid: UUID,
        name: String,
        privateDirect: Boolean = false,
        pruneMessage: String? = null,
    ) {
        val id = UndefinedIds.next()

        // 1.7.22: a private-IP subscription fetched direct on
        // purpose; say so in the result instead of implying it
        // went through the proxy.
        var text = getString(
            if (privateDirect) {
                R.string.format_update_complete_private_direct
            } else {
                R.string.format_update_complete
            },
            displayName(name),
        )

        // 1.7.50: bad nodes skipped by this update are said out
        // loud here (background auto-update has no snackbar) and
        // in the broadcast the profiles screen turns into one.
        if (!pruneMessage.isNullOrBlank()) {
            text += "\n" + pruneMessage
        }

        val notification = resultBuilder(id, uuid)
            .setContentTitle(getString(R.string.update_successfully))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .build()

        NotificationManagerCompat.from(this)
            .notify(id, notification)

        sendProfileUpdateCompleted(uuid, pruneMessage)
    }

    private fun failed(uuid: UUID, name: String, reason: String) {
        notifyFailure(
            uuid,
            getString(
                R.string.format_update_failure,
                displayName(name),
                reason,
            ),
        )

        sendProfileUpdateFailed(uuid, reason)
    }

    // #9: the retry notification names the next retry time; the final
    // one names the next scheduled update. The broadcast reason stays
    // the bare error, as before — retry info lives only in the
    // notification.
    private fun failedRetry(uuid: UUID, name: String, reason: String, nextTime: Long, attempt: Int) {
        notifyFailure(
            uuid,
            getString(
                R.string.format_update_failure_retry,
                displayName(name),
                reason,
                formatNextTime(nextTime),
                attempt,
            )
        )

        sendProfileUpdateFailed(uuid, reason)
    }

    private fun failedFinal(uuid: UUID, name: String, reason: String, nextTime: Long) {
        notifyFailure(
            uuid,
            getString(
                R.string.format_update_failure_final,
                displayName(name),
                reason,
                formatNextTime(nextTime),
            )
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

    /**
     * Scheduled fetch must wait for the proxy (1.7.22): switch on,
     * HTTP source, not a private-IP host, and the core is not up.
     * "Up" matches ProfileProcessor's fetch-route criterion (#16):
     * serviceRunning flips before the first config load and stays
     * up through the kill-switch blackhole, so also require a
     * loaded profile and no blackhole before calling it connected.
     */
    private fun shouldDeferForProxy(source: String): Boolean {
        val store = ServiceStore(this)
        if (!store.privacyFetchViaProxy) return false
        if (!ProfileProcessor.isHttpSource(source)) return false
        if (ProfileProcessor.isPrivateIpHost(source)) return false

        return !(StatusProvider.serviceRunning &&
            StatusProvider.currentProfile != null &&
            !store.killSwitchBlackhole)
    }

    companion object {
        private const val SERVICE_CHANNEL = "profile_service_channel"
        private const val STATUS_CHANNEL = "profile_status_channel"
        private const val RESULT_CHANNEL = "profile_result_channel"

        @Volatile
        private var connectListenerRegistered = false

        /**
         * Catch up deferred updates the moment the proxy connects
         * (1.7.22). Registered once per background process on the
         * application context; if the process dies first, the
         * 5-minute retry alarm armed at defer time still lands
         * the update. Starting the worker from here can be
         * refused by foreground-service rules when the app is
         * fully backgrounded — that failure is logged and the
         * retry alarm remains the fallback, never a direct fetch.
         */
        fun ensureConnectListener(context: Context) {
            if (connectListenerRegistered) return

            synchronized(this) {
                if (connectListenerRegistered) return

                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (context == null ||
                            intent?.action != Intents.ACTION_CLASH_STARTED
                        ) {
                            return
                        }

                        val waiting = ServiceStore(context).privacyFetchWaitingUuids
                        for (value in waiting) {
                            val uuid = runCatching { UUID.fromString(value) }
                                .getOrNull() ?: continue

                            val update = Intent(Intents.ACTION_PROFILE_REQUEST_UPDATE)
                                .setComponent(ProfileWorker::class.componentName)
                                .setUUID(uuid)
                                .putExtra(ProfileReceiver.EXTRA_SCHEDULED, true)

                            runCatching {
                                context.startForegroundServiceCompat(update)
                            }.onFailure {
                                Log.w("Deferred profile update start refused: $it")
                            }
                        }
                    }
                }

                runCatching {
                    context.registerReceiverCompat(
                        receiver,
                        IntentFilter(Intents.ACTION_CLASH_STARTED),
                        Permissions.RECEIVE_SELF_BROADCASTS,
                        null
                    )
                    connectListenerRegistered = true
                }.onFailure {
                    Log.w("Register deferred-update listener failed: $it")
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        return Binder()
    }
}