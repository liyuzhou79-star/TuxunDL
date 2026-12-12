package com.tuxundl.android.util

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.tuxundl.android.ExternalControlActivity
import com.tuxundl.android.MainActivity
import com.tuxundl.android.R
import com.tuxundl.android.ScheduleReceiver
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.TunnelState
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.remote.Remote
import com.tuxundl.android.remote.StatusClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Calendar
import com.tuxundl.android.service.R as ServiceR

/**
 * Scheduling engine for the home panel's two timed rules (1.5.4):
 *
 *  - timed on/off: start the proxy at one time of day, stop it at
 *    another;
 *  - night auto-switch: inside a night window either switch the
 *    tunnel to Global mode or turn the proxy off. When the window
 *    ends after a Global switch, the mode recorded at window start
 *    is restored — unless the user changed the mode by hand during
 *    the night, which is always respected.
 *
 * One engine drives every rule: [reschedule] computes the single
 * next event across all enabled rules and arms one alarm for it;
 * when it fires, [execute] runs it and re-arms. Everything reuses
 * the paths the UI already uses — [startClashService] /
 * [stopClashService] for the tunnel (the same calls the power
 * button, the QS tile and the boot receiver make) and the Session /
 * Persist override slots through [withClash] for the mode (the
 * same calls the home mode selector makes). The Persist write makes
 * the night mode survive core restarts inside the window.
 *
 * Android background limits, honestly: starts are attempted from an
 * exact alarm, which the platform lists as an exemption from the
 * Android 12+ background foreground-service start restriction. If
 * the exact-alarm permission is missing we fall back to an inexact
 * alarm (timing may drift), and if a start is still blocked — or
 * the VPN consent was never granted — a notification offers a
 * one-tap start instead of failing silently.
 */
object ProxyScheduler {
    const val ACTION_EVENT = "com.tuxundl.android.action.SCHEDULE_EVENT"
    const val EXTRA_KIND = "kind"

    const val KIND_SCHEDULE_ON = "schedule_on"
    const val KIND_SCHEDULE_OFF = "schedule_off"
    const val KIND_NIGHT_START = "night_start"
    const val KIND_NIGHT_END = "night_end"

    /** Night action values stored in [UiStore.nightAction]. */
    const val NIGHT_ACTION_GLOBAL = 0
    const val NIGHT_ACTION_STOP = 1

    private const val REQUEST_CODE = 1540
    private const val NOTIFICATION_ID = 1541
    private const val CHANNEL_ID = "proxy_schedule"
    private const val CLASH_TIMEOUT_MS = 20_000L

    /**
     * #190: how long a broadcast's goAsync pending result may be
     * held. The system budget is ~10 s; the clash bind alone may
     * wait [CLASH_TIMEOUT_MS]. The work itself continues on [scope]
     * past this budget — only the receiver's hold is released.
     */
    private const val GO_ASYNC_BUDGET_MS = 8_000L

    /**
     * #188: catch-up window for due-but-unexecuted events. An
     * inexact alarm deferred by Doze (or a same-minute sibling the
     * single armed alarm could not also fire) is replayed if its
     * occurrence is at most this old; older occurrences belong to a
     * previous day-cycle and are left to their next alarm.
     */
    private const val CATCH_UP_MS = 12L * 60 * 60 * 1000

    /** #188: an alarm may land a breath before its minute; treat
     * occurrences up to this far ahead as due. */
    private const val DUE_GRACE_MS = 90_000L

    /** Last-executed occurrence per kind (#188), own prefs file so
     * no UiStore schema change is needed. */
    private const val STATE_PREFS = "proxy_schedule_state"
    private const val KEY_BASELINE = "baseline_seeded"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Whether exact alarms may be scheduled right now. */
    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE)
            as? AlarmManager ?: return false

        return alarmManager.canScheduleExactAlarms()
    }

    /**
     * Whether the system battery optimization leaves this app alone
     * (1.6.1). Even an exact alarm can be deferred when the app is
     * battery-optimized and the device dozes; the schedule panel
     * guides the user to whitelist the app while it is not.
     */
    fun isBatteryWhitelisted(context: Context): Boolean {
        // No Doze / battery-optimization whitelist before API 23:
        // nothing defers the alarm, so report whitelisted and the
        // panel does not guide the user to a setting that is absent.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true

        val powerManager = context.getSystemService(Context.POWER_SERVICE)
            as? PowerManager ?: return false

        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * The direct "stop optimizing this app" request dialog intent.
     * Some devices refuse it; the panel falls back to the battery
     * optimization settings list when launching it fails.
     */
    fun batteryWhitelistIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:" + context.packageName),
        )
    }

    /** The battery optimization settings list (fallback target). */
    fun batterySettingsIntent(): Intent {
        return Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    }

    /**
     * (Re)arm the single alarm for the next event across all enabled
     * rules, or disarm when no rule is on. Called whenever a setting
     * changes, when the app opens, after every fired event, and on
     * boot / clock changes (from [ScheduleReceiver]).
     */
    fun reschedule(context: Context) {
        val appContext = context.applicationContext
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE)
            as? AlarmManager ?: return
        val store = UiStore(appContext)

        val next = nextEvent(store, System.currentTimeMillis())

        if (next == null) {
            alarmManager.cancel(operation(appContext, null))
            return
        }

        val op = operation(appContext, next.kind)

        try {
            if (canScheduleExact(appContext)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        next.atMillis,
                        op,
                    )
                } else {
                    // No Doze before API 23, so plain exact is the
                    // same guarantee.
                    alarmManager.setExact(
                        AlarmManager.RTC_WAKEUP,
                        next.atMillis,
                        op,
                    )
                }
            } else {
                // No exact-alarm permission: an inexact alarm still
                // fires, just possibly a few minutes late.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        next.atMillis,
                        op,
                    )
                } else {
                    alarmManager.set(
                        AlarmManager.RTC_WAKEUP,
                        next.atMillis,
                        op,
                    )
                }
            }
        } catch (e: SecurityException) {
            // Permission revoked between the check and the call:
            // degrade to inexact rather than dropping the schedule.
            Log.w("Exact alarm rejected, falling back to inexact: $e")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.atMillis, op)
            } else {
                alarmManager.set(AlarmManager.RTC_WAKEUP, next.atMillis, op)
            }
        }
    }

    /**
     * Panel hook: settings were just written to the store, so re-arm,
     * and if the night rule was switched off mid-window, undo the
     * night state it had applied.
     */
    fun settingsChanged(context: Context) {
        val appContext = context.applicationContext

        reschedule(appContext)

        val store = UiStore(appContext)
        if (!store.nightEnabled &&
            (store.scheduleNightActive || store.scheduleNightPersistApplied)
        ) {
            scope.launch {
                // #189: restoreNight can throw (RemoteException from
                // the clash bind); an uncaught throw here crashed
                // the UI process on a settings toggle.
                try {
                    restoreNight(appContext, store)
                } catch (e: Exception) {
                    Log.w("Night restore after settings change failed: $e", e)
                }
            }
        }
    }

    /**
     * Run one fired event, then re-arm for the following one.
     *
     * #188: only one alarm is armed across all four events, so a
     * same-minute sibling — or any event an inexact alarm slept
     * through in Doze — used to be pushed to tomorrow by the
     * re-arm. Instead, every enabled event whose latest occurrence
     * is due and not yet executed runs here, in occurrence order,
     * before the rules are reconciled and the alarm re-armed.
     */
    suspend fun execute(context: Context, kind: String) {
        val appContext = context.applicationContext
        val store = UiStore(appContext)

        try {
            val attempted = runDueEvents(appContext, store, forceKind = kind)

            // Reconcile every rule's should-be state before
            // re-arming (#188), skipping a night transition that
            // was just attempted above so a failed bind is not
            // retried back-to-back inside the same event.
            reconcileRules(appContext, store, skipKinds = attempted)
        } catch (e: Exception) {
            Log.w("Scheduled event $kind failed: $e", e)
        } finally {
            reschedule(appContext)
        }
    }

    /**
     * Re-align after boot / clock change / app open: re-arm, replay
     * due-but-unexecuted events (#188), and reconcile the night
     * Global state with the actual window (an alarm may have been
     * missed while the device was off). The night Stop action is
     * deliberately not reconciled into a stop — stopping a tunnel
     * the user may have just started by hand would fight them; its
     * alarms still fire on schedule.
     */
    suspend fun reconcileNight(context: Context) {
        val appContext = context.applicationContext
        val store = UiStore(appContext)

        reschedule(appContext)

        val attempted = runDueEvents(appContext, store, forceKind = null)
        reconcileRules(appContext, store, skipKinds = attempted)

        reschedule(appContext)
    }

    /**
     * The night-window half of reconciliation: inside the window
     * with Global action the night state must be applied, outside
     * it any scheduler-applied state (including a Persist Global
     * left behind by a failed restore, #189) must be undone.
     */
    private suspend fun reconcileRules(
        context: Context,
        store: UiStore,
        skipKinds: Set<String>,
    ) {
        if (!store.nightEnabled || store.nightAction != NIGHT_ACTION_GLOBAL) {
            // Rule off or Stop action: still undo a leftover
            // scheduler-applied Persist Global (#189) — it must not
            // outlive the rule that wrote it.
            if (store.scheduleNightPersistApplied &&
                KIND_NIGHT_END !in skipKinds
            ) {
                restoreNight(context, store)
            }
            return
        }

        val now = Calendar.getInstance()
        val minutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val inside = inWindow(minutes, store.nightStartMinutes, store.nightEndMinutes)

        if (inside && !store.scheduleNightActive &&
            KIND_NIGHT_START !in skipKinds
        ) {
            nightStart(context, store)
        } else if (!inside &&
            (store.scheduleNightActive || store.scheduleNightPersistApplied) &&
            KIND_NIGHT_END !in skipKinds
        ) {
            restoreNight(context, store)
        }
    }

    /**
     * Run every due, not-yet-executed event in occurrence order
     * (#188) and return the kinds attempted. [forceKind] (the kind
     * whose alarm actually fired) always runs, even if its
     * occurrence is older than the catch-up window.
     */
    private suspend fun runDueEvents(
        context: Context,
        store: UiStore,
        forceKind: String?,
    ): Set<String> {
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

        // First run after install/upgrade: seed the baseline to
        // each kind's latest occurrence so events from before this
        // bookkeeping existed are not replayed en masse.
        if (!prefs.getBoolean(KEY_BASELINE, false)) {
            val editor = prefs.edit().putBoolean(KEY_BASELINE, true)
            for ((kind, minutes) in eventMinutes(store)) {
                editor.putLong(lastRunKey(kind), latestOccurrence(now, minutes))
            }
            editor.apply()
            if (forceKind == null) return emptySet()
        }

        val due = mutableListOf<Event>()
        for ((kind, minutes) in eventMinutes(store)) {
            val occurrence = latestOccurrence(now + DUE_GRACE_MS, minutes)
            val lastRun = prefs.getLong(lastRunKey(kind), 0L)

            if (kind == forceKind ||
                (occurrence > lastRun && now - occurrence <= CATCH_UP_MS)
            ) {
                due += Event(kind, occurrence)
            }
        }

        // Occurrence order; ties resolve ends/restores first, then
        // starts, night last (the night window overrides the day
        // rule when both land on the same minute).
        val tieOrder = listOf(
            KIND_NIGHT_END, KIND_SCHEDULE_OFF,
            KIND_SCHEDULE_ON, KIND_NIGHT_START,
        )
        due.sortWith(
            compareBy<Event> { it.atMillis }
                .thenBy { tieOrder.indexOf(it.kind) },
        )

        val attempted = mutableSetOf<String>()
        for (event in due) {
            attempted += event.kind
            try {
                runEvent(context, store, event.kind)
            } catch (e: Exception) {
                Log.w("Scheduled event ${event.kind} failed: $e", e)
            }
            // Mark attempted even on failure: a failed night
            // transition keeps its flags for reconcile to retry
            // (#189), and re-running a failed start/stop on every
            // later event would fight the user.
            prefs.edit()
                .putLong(lastRunKey(event.kind), event.atMillis)
                .apply()
        }

        return attempted
    }

    private fun lastRunKey(kind: String) = "last_run_$kind"

    /** Enabled events and their minute-of-day, for due scanning. */
    private fun eventMinutes(store: UiStore): List<Pair<String, Int>> {
        val events = mutableListOf<Pair<String, Int>>()

        if (store.scheduleEnabled) {
            events += KIND_SCHEDULE_ON to store.scheduleOnMinutes
            events += KIND_SCHEDULE_OFF to store.scheduleOffMinutes
        }
        if (store.nightEnabled) {
            events += KIND_NIGHT_START to store.nightStartMinutes
            events += KIND_NIGHT_END to store.nightEndMinutes
        }

        return events
    }

    /** Latest wall-clock occurrence of [minutesOfDay] at or before [now]. */
    private fun latestOccurrence(now: Long, minutesOfDay: Int): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = now
        cal.set(Calendar.HOUR_OF_DAY, minutesOfDay / 60)
        cal.set(Calendar.MINUTE, minutesOfDay % 60)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)

        if (cal.timeInMillis > now) cal.add(Calendar.DAY_OF_YEAR, -1)

        return cal.timeInMillis
    }

    private suspend fun runEvent(context: Context, store: UiStore, kind: String) {
        when (kind) {
            KIND_SCHEDULE_ON ->
                if (store.scheduleEnabled) startProxy(context)

            KIND_SCHEDULE_OFF ->
                if (store.scheduleEnabled && isRunning(context)) {
                    context.stopClashService()
                }

            KIND_NIGHT_START ->
                if (store.nightEnabled) nightStart(context, store)

            KIND_NIGHT_END ->
                if (store.nightEnabled) nightEnd(context, store)
        }
    }

    /**
     * Fire-and-forget entry for [ScheduleReceiver]'s alarm events.
     * #190: [onDone] (the receiver's goAsync finish) fires when the
     * work completes or after [GO_ASYNC_BUDGET_MS], whichever is
     * first — the clash bind may wait 20 s, past the ~10 s
     * broadcast budget, and holding goAsync that long risks an ANR
     * kill mid-event. The receiver re-arms the alarm synchronously
     * before calling this, so the chain survives either way; the
     * work itself continues on [scope] past the budget.
     */
    fun handleEventAsync(context: Context, kind: String, onDone: () -> Unit) {
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) onDone()
        }

        scope.launch {
            try {
                execute(context, kind)
            } catch (e: Exception) {
                Log.w("Scheduled event $kind failed: $e", e)
            } finally {
                finishOnce()
            }
        }
        scope.launch {
            delay(GO_ASYNC_BUDGET_MS)
            finishOnce()
        }
    }

    /** Fire-and-forget entry for boot / clock-change realignment. */
    fun handleRealignAsync(context: Context, onDone: () -> Unit) {
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) onDone()
        }

        scope.launch {
            try {
                reconcileNight(context)
            } catch (e: Exception) {
                Log.w("Schedule realign failed: $e", e)
            } finally {
                finishOnce()
            }
        }
        scope.launch {
            delay(GO_ASYNC_BUDGET_MS)
            finishOnce()
        }
    }

    private fun operation(context: Context, kind: String?): PendingIntent {
        val intent = Intent(context, ScheduleReceiver::class.java)
            .setAction(ACTION_EVENT)
            .putExtra(EXTRA_KIND, kind)

        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private data class Event(val kind: String, val atMillis: Long)

    private fun nextEvent(store: UiStore, now: Long): Event? {
        val candidates = mutableListOf<Event>()

        fun daily(kind: String, minutesOfDay: Int) {
            candidates += Event(kind, nextOccurrence(now, minutesOfDay))
        }

        if (store.scheduleEnabled) {
            daily(KIND_SCHEDULE_ON, store.scheduleOnMinutes)
            daily(KIND_SCHEDULE_OFF, store.scheduleOffMinutes)
        }
        if (store.nightEnabled) {
            daily(KIND_NIGHT_START, store.nightStartMinutes)
            daily(KIND_NIGHT_END, store.nightEndMinutes)
        }

        return candidates.minByOrNull { it.atMillis }
    }

    /** Next wall-clock occurrence of [minutesOfDay] strictly after [now]. */
    private fun nextOccurrence(now: Long, minutesOfDay: Int): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = now
        cal.set(Calendar.HOUR_OF_DAY, minutesOfDay / 60)
        cal.set(Calendar.MINUTE, minutesOfDay % 60)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)

        if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)

        return cal.timeInMillis
    }

    /** Window check that stays correct for windows crossing midnight. */
    private fun inWindow(minutes: Int, start: Int, end: Int): Boolean {
        return if (start <= end) {
            minutes in start until end
        } else {
            minutes >= start || minutes < end
        }
    }

    private fun isRunning(context: Context): Boolean {
        return StatusClient(context).currentProfile() != null
    }

    /**
     * Start through the exact call the power button uses. A non-null
     * return is the system's VPN-consent intent (never granted), and
     * a thrown exception means the platform blocked the background
     * start — both degrade to a notification instead of silence.
     */
    private fun startProxy(context: Context) {
        if (isRunning(context)) return

        val consentMissing = try {
            context.startClashService() != null
        } catch (e: Exception) {
            Log.w("Scheduled start blocked by the system: $e", e)
            notifyStartFailed(context, consentMissing = false)
            return
        }

        if (consentMissing) {
            notifyStartFailed(context, consentMissing = true)
        }
    }

    private suspend fun nightStart(context: Context, store: UiStore) {
        if (store.nightAction == NIGHT_ACTION_STOP) {
            if (isRunning(context)) context.stopClashService()

            store.scheduleNightActive = true
            return
        }

        // Record the current session mode before touching anything,
        // so the night end can put it back. A bind/patch failure
        // leaves scheduleNightActive unset so reconcile retries
        // instead of believing the night state was applied (#189).
        val applied = try {
            withClashBound(context) {
                val session = queryOverride(Clash.OverrideSlot.Session)

                if (!store.scheduleNightActive) {
                    store.schedulePrevSessionMode = session.mode?.name ?: ""
                }
                if (session.mode != TunnelState.Mode.Global) {
                    session.mode = TunnelState.Mode.Global
                    patchOverride(Clash.OverrideSlot.Session, session)
                }

                val persist = queryOverride(Clash.OverrideSlot.Persist)

                if (persist.mode != TunnelState.Mode.Global) {
                    persist.mode = TunnelState.Mode.Global
                    patchOverride(Clash.OverrideSlot.Persist, persist)
                    store.scheduleNightPersistApplied = true
                }

                true
            }
        } catch (e: Exception) {
            Log.w("Night start failed: $e", e)
            null
        }

        if (applied == true) store.scheduleNightActive = true
    }

    private suspend fun nightEnd(context: Context, store: UiStore) {
        if (store.nightAction == NIGHT_ACTION_STOP &&
            !store.scheduleNightPersistApplied
        ) {
            // The night end intentionally does not restart the
            // proxy; morning starts belong to the timed on/off rule.
            store.scheduleNightActive = false
            return
        }

        // Also reached when the action was switched Global -> Stop
        // mid-window: a scheduler-applied Persist Global must still
        // be undone (#189).
        restoreNight(context, store)
    }

    /**
     * Undo a scheduler-applied night Global state: drop the Persist
     * mode the scheduler wrote, and — only if the session mode is
     * still Global, i.e. nobody changed it by hand during the
     * night — restore the session mode recorded at window start.
     */
    private suspend fun restoreNight(context: Context, store: UiStore) {
        if (store.nightAction == NIGHT_ACTION_STOP &&
            !store.scheduleNightPersistApplied
        ) {
            store.scheduleNightActive = false
            store.scheduleNightPersistApplied = false
            store.schedulePrevSessionMode = ""
            return
        }

        val prevMode = store.schedulePrevSessionMode

        // #189: the flags are cleared only after the undo is
        // confirmed. A bind timeout (null) or a patch failure used
        // to clear them anyway, stranding the Persist Global
        // forever because reconcile keys off scheduleNightActive.
        // Keeping them lets the next reconcile/settings change
        // retry the restore.
        val restored = try {
            withClashBound(context) {
                if (store.scheduleNightPersistApplied) {
                    val persist = queryOverride(Clash.OverrideSlot.Persist)

                    if (persist.mode == TunnelState.Mode.Global) {
                        persist.mode = null
                        patchOverride(Clash.OverrideSlot.Persist, persist)
                    }
                }

                val session = queryOverride(Clash.OverrideSlot.Session)

                if (session.mode == TunnelState.Mode.Global) {
                    session.mode = when (prevMode) {
                        TunnelState.Mode.Global.name -> TunnelState.Mode.Global
                        TunnelState.Mode.Direct.name -> TunnelState.Mode.Direct
                        TunnelState.Mode.Rule.name -> TunnelState.Mode.Rule
                        // No recorded session mode: clearing the field
                        // returns the tunnel to the profile's own mode.
                        else -> null
                    }
                    patchOverride(Clash.OverrideSlot.Session, session)
                }

                true
            }
        } catch (e: Exception) {
            Log.w("Night restore failed: $e", e)
            null
        }

        if (restored == true) {
            store.scheduleNightActive = false
            store.scheduleNightPersistApplied = false
            store.schedulePrevSessionMode = ""
        } else {
            Log.w(
                "Night restore not confirmed; keeping flags for retry",
            )
        }
    }

    /**
     * [withClash] waits for the remote service binding, which the
     * app normally only holds while visible. Bind it on demand for
     * background work, bound the wait, and hand the binding back
     * when no activity exists (when one does, the app's visibility
     * observer owns it).
     */
    private suspend fun <T> withClashBound(
        context: Context,
        block: suspend com.tuxundl.android.service.remote.IClashManager.() -> T,
    ): T? {
        Remote.service.bind()

        return try {
            withTimeoutOrNull(CLASH_TIMEOUT_MS) {
                withClash(block = block)
            }
        } finally {
            if (ApplicationObserver.createdActivities.isEmpty()) {
                Remote.service.unbind()
            }
        }
    }

    /**
     * Fallback for a scheduled start the system would not let
     * through: a high-priority notification. Its button opens the
     * external-control entry with the start action — a real user
     * tap, which is itself an exemption from the background start
     * restriction. When the VPN consent is what is missing, the tap
     * opens the main screen instead, where the normal start flow
     * asks for it.
     */
    private fun notifyStartFailed(context: Context, consentMissing: Boolean) {
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.schedule_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
        }

        val tapIntent = if (consentMissing) {
            MainActivity::class.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            ExternalControlActivity::class.intent
                .setAction(Intents.ACTION_START_CLASH)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val tap = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(ServiceR.drawable.ic_logo_tuxundl)
            .setContentTitle(context.getString(R.string.schedule_start_failed_title))
            .setContentText(
                context.getString(
                    if (consentMissing) {
                        R.string.schedule_start_consent_text
                    } else {
                        R.string.schedule_start_failed_text
                    },
                ),
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .addAction(
                0,
                context.getString(R.string.schedule_start_now),
                tap,
            )
            .build()

        try {
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS not granted: nothing more we can do.
            Log.w("Scheduled start notification blocked: $e")
        }
    }
}
