package com.tuxundl.android.util

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.tuxundl.android.TuxunWidgetProvider
import com.tuxundl.android.common.compat.currentProcessName
import com.tuxundl.android.common.compat.registerReceiverCompat
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.constants.Permissions
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.common.util.intent
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.ProxySort
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.log.CrashLog
import com.tuxundl.android.remote.StatusClient
import com.tuxundl.android.service.RemoteService
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.remote.IClashManager
import com.tuxundl.android.service.remote.IRemoteService
import com.tuxundl.android.service.remote.unwrap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

/** One second of traffic: upload/download rates in bytes per second. */
data class TrafficRatePoint(
    val upRate: Long,
    val downRate: Long,
)

/**
 * Immutable view of everything the sampler has recorded, replaced
 * wholesale once per tick. MainActivity mirrors it into the home UI
 * state; nothing else reads the core's counters.
 */
data class TrafficSnapshot(
    val running: Boolean = false,
    /**
     * Packed cumulative counters for display (float32 halves, see
     * bridge_helper.c). Accounting never reads this back; it
     * differences the raw int64 counters (1.7.26, audit #174).
     */
    val packedTotal: Long = 0L,
    /** Latest per-second rates (bytes/s) — the power circle's numbers. */
    val upRate: Long = 0L,
    val downRate: Long = 0L,
    /** Per-second rates for the home monitor chart, last 120. */
    val samples: List<TrafficRatePoint> = emptyList(),
    /** Tiered 2-hour history for the fullscreen chart. */
    val historyPoints: List<TrafficPoint> = emptyList(),
    /** Instants where the core's counters reset (a drop / reconnect). */
    val disconnectTimes: List<Long> = emptyList(),
    val todayUp: Long = 0L,
    val todayDown: Long = 0L,
    val todayConnectedSeconds: Long = 0L,
    val sessionUpBytes: Long = 0L,
    val sessionDownBytes: Long = 0L,
    val stallCount: Int = 0,
)

/**
 * Process-level traffic sampler (1.5.3).
 *
 * Until 1.5.2 the sampling lived in MainActivity: its 1-second ticker
 * fed the charts, the daily totals and the live rates. That tied the
 * recording to the home activity twice over — the activity's
 * MainScope is cancelled on destroy, and Remote unbinds the clash
 * service (and unregisters the state broadcasts) whenever the app
 * becomes invisible, which silently stopped the ticker branch. On
 * top of that, any tick delayed by more than 3 s had its whole span
 * discarded as a "gap", so time spent in other apps showed up as
 * blank chart even when a tick eventually arrived.
 *
 * This sampler lives at application scope instead: started once from
 * MainApplication, it watches the tunnel state through StatusClient
 * (a provider call that works regardless of visibility; the clash
 * broadcasts, when registered, only provide a faster hint), holds
 * its OWN binding to RemoteService while the tunnel runs, and ticks
 * once per second for as long as the connection lives — activity
 * or not.
 * It is the single place that reads the core's cumulative counters;
 * the rates on the home screen and both charts are all derived from
 * the points recorded here.
 *
 * A tick that arrives late (the process was frozen while the tunnel
 * kept forwarding) no longer drops its span: the accumulated bytes
 * are spread evenly over the elapsed seconds as ordinary 1-second
 * points, so the chart shows a flat plateau at the true average rate
 * — never a hole, never a single fake spike. A counter reset hidden
 * inside such a span is not stamped as a disconnect, because its
 * moment is unknowable (the 1.4.0 rule, kept).
 *
 * The move into the tunnel's process (1.6.1): until 1.6.0 the one
 * span that could not be recorded was the app (UI) process being
 * killed while the tunnel — a separate process — lived on. The
 * sampler therefore changed homes: the recording loop now runs in
 * the :background process, alongside the tunnel it measures, and
 * the UI process only reads. Single-writer discipline: exactly one
 * process ever records — the :background one — and it publishes
 * everything it records to shared files in filesDir (a light
 * live-state file every tick, the tiered history every 10 ticks),
 * written atomically so a reader never sees a torn page. The UI
 * process mirrors those files into the same [TrafficSnapshot] the
 * home screen has always read, and reloads the daily store from
 * its file as it changes.
 *
 * If the :background process itself restarts mid-connection, the
 * new instance restores the session (counters baseline, session
 * totals, samples, tiered history) from those same files and the
 * first tick spreads the dead span with the usual late-tick rule,
 * so even that gap reads as a plateau instead of a hole. A stale
 * restore (tunnel gone, or the state is old) is discarded and the
 * session starts clean, exactly like a fresh tunnel start.
 */
object TrafficSampler {
    private const val TICK_MS = 1_000L

    /**
     * Writer cadence while the tunnel is down (audit #204): the
     * 1-second loop used to run forever, each tick paying a
     * cross-process switch read, a sentinel stat and a provider
     * IPC just to learn the tunnel is still down. Idle ticks slow
     * to this; a tunnel start, a clear request or the no-history
     * switch is then picked up within one idle period (the reader
     * guards the clear in the meantime), and sampling itself is
     * always back at [TICK_MS].
     */
    private const val IDLE_TICK_MS = 3_000L

    /**
     * Idle backoff cap (1.7.44 perf B3): consecutive idle ticks
     * double the writer/reader idle delay up to this. The tunnel
     * starting/started/stopped broadcasts poke the loops awake
     * (see [pokeReceiver]), so recording still begins on the
     * start event, not up to a backoff period late. The clear
     * sentinel and the no-history switch have no broadcast, so
     * while the tunnel is down they are picked up within one
     * backoff period (the reader guards the clear in the
     * meantime, as it already did for the 3 s idle tick).
     */
    private const val IDLE_TICK_MAX_MS = 30_000L

    /**
     * Idle cap when the poke receiver could not be registered:
     * without a start-event poke a 30 s backoff could delay the
     * start of recording by a whole period, so stay at 10 s.
     */
    private const val IDLE_TICK_MAX_NO_POKE_MS = 10_000L

    /**
     * Reader cadence while the live file is missing or stale
     * (audit #204): mirroring a dead writer's file every second
     * (whole-file read + parse, plus the switch IPC) bought
     * nothing. Daily/monthly reloads still happen on these ticks
     * (#199), just at this cadence; a fresh live file returns the
     * reader to [TICK_MS] on the next tick.
     */
    private const val READER_IDLE_TICK_MS = 5_000L

    /** Ticks at most this late still record as one real-duration point. */
    private const val GAP_LIMIT_MS = 3_000L

    /**
     * Late-tick fill-in is capped at this many per-second points
     * (1.7.4, audit #140): 2 hours, exactly the longest window the
     * chart can show — per-second points older than that are never
     * visible. Any excess is a single aggregated point instead.
     */
    private const val MAX_FILL_SECONDS = 7_200L

    /**
     * Plausibility cap for one counter span (1.7.26, audit #174):
     * 2 GiB/s is far above any link this app forwards over, so a
     * delta past it is a bogus reading, not traffic.
     */
    private const val MAX_COUNTER_RATE_BYTES_PER_SECOND = 2L * 1024 * 1024 * 1024

    /** Counter drops up to this are noise, not a reset (#174). */
    private const val SMALL_DROP_BYTES = 16L * 1024 * 1024

    /** Process-name suffix of the tunnel's (:background) process. */
    private const val BACKGROUND_PROCESS_SUFFIX = ":background"

    /** A restorable session state older than this is not resumed. */
    private const val RESTORE_MAX_AGE_MS = 600_000L

    /** A live-state file not refreshed within this span is stale. */
    private const val LIVE_STALE_MS = 5_000L

    private const val LIVE_FILE = "traffic-live.json"
    private const val HISTORY_FILE = "traffic-history.json"
    private const val DAILY_FILE = "traffic-daily.json"
    private const val MONTHLY_FILE = "traffic-monthly.json"

    /** Persisted delay probes (1.7.8, item 1): last 480 = 2 hours. */
    private const val DELAY_FILE = "traffic-delay.json"
    private const val MAX_DELAY_SAMPLES = 480

    /**
     * One-time clear request (1.7.24): the UI process deletes the
     * recorded-history files and the live file and drops this
     * sentinel; the writer process notices it on its next tick and
     * zeroes its in-memory history too, instead of writing the
     * cleared data straight back. Single-writer discipline is kept
     * — the UI only ever deletes files and leaves a note, the
     * writer owns memory. While the sentinel exists the reader
     * also refuses to mirror today/samples/stalls out of any live
     * file still on disk (audit #198): such a file predates the
     * writer's purge, and mirroring it is what made the cleared
     * today count bounce back.
     */
    private const val CLEAR_REQUEST_FILE = "traffic-clear-request"

    /**
     * The recorded-history files. The live file is handled
     * separately (audit #198): clearing deletes it too, and the
     * writer's purge rewrites it scrubbed.
     */
    private val RECORDED_HISTORY_FILES = listOf(
        HISTORY_FILE,
        DAILY_FILE,
        MONTHLY_FILE,
        DELAY_FILE,
    )

    /** Stall instants (1.7.8, item 5): last 512, like disconnectTimes. */
    private const val MAX_STALL_TIMES = 512

    /** Ticks between delay probes — 15 s, same as the old activity probe. */
    private const val PROBE_EVERY_TICKS = 15

    @Volatile
    var snapshot: TrafficSnapshot = TrafficSnapshot()
        private set

    /** The daily-totals store; owned here, read by MainActivity for the week views. */
    lateinit var dailyStore: DailyTrafficStore
        private set

    /**
     * The monthly-totals store (1.7.6): what the home free-user bar's
     * "how much traffic is left this month" is computed from. Same
     * ownership as the daily store — the writer feeds it, the UI
     * process only reads it.
     */
    lateinit var monthlyStore: MonthlyTrafficStore
        private set

    /**
     * True once init() has created the daily store (1.7.15). UI code
     * must ask here instead of `TrafficSampler::dailyStore
     * .isInitialized` — the private setter makes the backing field
     * inaccessible from outside this object. Same precedent as
     * [isMonthlyStoreReady].
     */
    fun isDailyStoreReady(): Boolean = ::dailyStore.isInitialized

    /**
     * True once init() has created the monthly store (1.7.6). UI code
     * must ask here instead of `TrafficSampler::monthlyStore
     * .isInitialized` — the private setter makes the backing field
     * inaccessible from outside this object.
     */
    fun isMonthlyStoreReady(): Boolean = ::monthlyStore.isInitialized

    /**
     * Atomic init guard (1.7.44 perf A1): init() is now called on
     * the main thread but only schedules the real work on IO, so
     * re-entry must be decided synchronously and exactly once.
     * Reset if the async body fails, so a later init() can retry
     * (the old started=false-on-throw behaviour).
     */
    private val initStarted = AtomicBoolean(false)

    /**
     * Completed once [dailyStore] exists and has loaded (A1):
     * MainActivity awaits this instead of assuming init() had
     * already created the store synchronously. Never completed
     * when init fails — the UI keeps its empty traffic state,
     * exactly like the old isDailyStoreReady() guard.
     */
    private val dailyStoreReady = CompletableDeferred<DailyTrafficStore>()

    /** Suspend until the daily store is ready; see [dailyStoreReady]. */
    suspend fun awaitDailyStore(): DailyTrafficStore = dailyStoreReady.await()

    /**
     * Wake signal for both loops (B2/B3): a visibility flip or a
     * tunnel start/stop broadcast pokes the loop out of its idle
     * delay (or, for the reader, out of its invisible suspension)
     * so it runs a round immediately. Conflated: a stale token
     * only ever causes one extra idempotent round.
     */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /**
     * UI-process visibility for the reader gate (B2), fed by
     * [ApplicationObserver]. Starts false: init() registers the
     * listener synchronously from Application.onCreate, before
     * any activity can have started, so the first flip to true
     * is never missed.
     */
    @Volatile
    private var appVisible = false

    private var visibilityListenerRegistered = false

    /** True once the tunnel-event poke receiver is registered (B3). */
    @Volatile
    private var pokeReceiverRegistered = false

    private val pokeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Tunnel starting/started/stopped (B3): cut the idle
            // backoff short so sampling (or the reader mirror)
            // reacts on the event, not up to 30 s later. The
            // loops re-check the authoritative state themselves;
            // this is only a wake-up.
            wake.trySend(Unit)
        }
    }

    private lateinit var app: Application
    private lateinit var uiStore: UiStore

    /**
     * Multi-process store holding `privacy_no_traffic_history`
     * (1.7.24): the switch is flipped in the UI process but obeyed
     * here in the writer process, so it must live in the store both
     * processes read from the same source.
     */
    private lateinit var serviceStore: ServiceStore

    /**
     * Latest reading of the no-traffic-history switch, refreshed
     * every tick in both processes. While true the writer records
     * nothing beyond the live session: no history/daily/monthly/
     * delay writes, no in-memory accumulation of them either, so
     * turning the switch back off starts from zero and the period
     * spent on never reappears.
     */
    @Volatile
    private var noHistoryNow = false

    /** Writer: the on-transition purge has run for this on-period. */
    private var writerNoHistoryApplied = false

    /** Reader: the on-transition mirror purge has run for this on-period. */
    private var readerNoHistoryApplied = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * True in the :background (tunnel) process — the one writer.
     * False in the UI process, which only mirrors the shared files
     * into [snapshot] / [dailyStore] (1.6.1).
     */
    private var writer = false

    /** Wall-clock time the history file was last written (writer). */
    private var lastHistoryWriteWall = 0L

    /** Ticks since the last history-file write (writer). */
    private var historyTickCount = 0

    /**
     * A previous writer instance's session is loaded and waiting to
     * be continued (writer, set at init): the first step that finds
     * the tunnel up adopts it instead of resetting; if the tunnel
     * is down it is discarded.
     */
    private var restoredSession = false

    // Reader-mode mirror state (UI process only).
    private var readerLiveStamp = -1L
    private var readerHistoryStamp = -1L
    private var readerHistoryPoints: List<TrafficPoint> = emptyList()
    private var readerDisconnects: List<Long> = emptyList()
    private var readerDailyModified = -1L
    private var readerDailyReloadAt = 0L
    private var readerMonthlyModified = -1L
    private var readerMonthlyReloadAt = 0L

    // Own binding to the remote service, held only while sampling.
    // (Remote.service's binding is visibility-driven and unbinds in
    // the background — exactly what used to stop the old ticker.)
    @Volatile
    private var clashManager: IClashManager? = null
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder) {
            clashManager = try {
                service.unwrap(IRemoteService::class).clash()
            } catch (e: Exception) {
                Log.w("TrafficSampler: unwrap remote failed: $e")
                // Audit #182: a failed unwrap must not leave bound
                // set with no manager — that wedged bind() forever
                // and sampling silently stopped. Drop the binding
                // so the next tick rebinds from scratch.
                bound = false
                runCatching { app.unbindServiceSilent(this) }
                null
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            clashManager = null
            // Audit #182: clear bound too, or every later bind()
            // returns early and the sampler never rebinds after
            // the remote service is recreated. The system keeps
            // this connection registered and would redeliver
            // onServiceConnected on its own, but unbinding and
            // rebinding on the next tick reaches the same state
            // through the one path step() already drives.
            if (bound) {
                bound = false
                runCatching { app.unbindServiceSilent(this) }
            }
        }
    }

    // Sampling state; only touched from the sampler loop.
    private val history = TrafficHistoryRecorder()
    private var samples: List<TrafficRatePoint> = emptyList()
    private var prevUp = 0L
    private var prevDown = 0L
    private var prevAt = 0L
    private var lastPackedTotal = 0L
    private var sessionUp = 0L
    private var sessionDown = 0L
    private var stallCount = 0
    private var zeroStreak = 0
    /**
     * Instants a stall was recorded (1.7.8, item 5): the wall-clock
     * moment zeroStreak hit 5. Writer only; the UI process reads
     * them back from the shared files, never from memory.
     */
    private var stallTimes: List<Long> = emptyList()
    private var saveTickCount = 0
    private var widgetTickCount = 0
    private var sampling = false

    /**
     * Delay probes (1.7.8, item 1; writer only): the health-check
     * probe MainActivity used to run every 15 s now runs here, in
     * the tunnel's own process, so it keeps going while the
     * activity is gone. Appended to [DELAY_FILE] on every probe;
     * the UI process only reads that file back.
     */
    private var delaySamples: List<DelaySample> = emptyList()
    private var probeTickCount = 0

    /**
     * Delay-probe generation (audit #180): bumped whenever the
     * recorded delay history is cleared or the session resets. A
     * probe captures the generation at launch; if it changed by
     * the time the (seconds-long) health check returns, the sample
     * is dropped instead of resurrecting the just-cleared history
     * file. [delayLock] serialises append vs clear/reset so the
     * read-append-write cannot interleave with a purge either.
     */
    @Volatile
    private var delayGeneration = 0L
    private val delayLock = Any()

    @Volatile
    private var probeRunning = false

    /**
     * Probe-parameter parse cache (1.7.44 perf B4): the ui.xml
     * mtime+length the cached pair was parsed from. Probes never
     * overlap (probeRunning), so plain vars are enough. The
     * 15-second probe cadence itself is unchanged.
     */
    private var probeParamsStamp = -1L
    private var probeParamsLength = -1L
    private var probeParamsCache: Pair<String, ProxySort>? = null

    /**
     * Start the sampler (1.7.44 perf A1). Called from
     * MainApplication.onCreate on the main thread; everything
     * that can block — the cross-process ServiceStore (whose
     * first read pulls the :background process up), the store
     * file loads, the clear purge, the session restore — now
     * runs on the IO scope instead of before the first frame.
     * Only the cheap, race-sensitive wiring stays synchronous:
     * the atomic once-guard, the process role, the reader's
     * visibility listener (registered before any activity can
     * start, so no visibility flip is missed) and the tunnel
     * poke receiver. Consumers that need the daily store await
     * [awaitDailyStore]; everyone else already guards on
     * [isDailyStoreReady] / the lateinit checks.
     */
    fun init(application: Application) {
        if (!initStarted.compareAndSet(false, true)) return
        app = application

        // Role by process (1.6.1): the :background process records,
        // every other process (in practice: the UI) only reads.
        // The StatusClient poll in the loops is the authoritative
        // tunnel state; the clash broadcasts only poke the idle
        // backoff awake (B3), they never decide anything.
        writer = application.currentProcessName
            .endsWith(BACKGROUND_PROCESS_SUFFIX)

        if (!writer && !visibilityListenerRegistered) {
            visibilityListenerRegistered = true
            // Remote.launch() already attaches the observer in the
            // UI process; attach is idempotent per Application, so
            // doing it here too keeps the gate correct regardless
            // of call order.
            ApplicationObserver.attach(application)
            ApplicationObserver.onVisibleChanged { visible ->
                appVisible = visible
                wake.trySend(Unit)
            }
        }
        registerPokeReceiver(application)

        scope.launch {
            try {
                initAsync(application)
            } catch (t: Throwable) {
                // 1.7.15 startup guard, moved with the work: a
                // sampler that fails to start must not kill the
                // process. Record it, release the once-guard so a
                // later init() can retry, and leave dailyStoreReady
                // uncompleted (empty traffic state in the UI).
                initStarted.set(false)
                CrashLog.writeGuard(
                    application,
                    step = "TrafficSampler.init",
                    error = t,
                )
                Log.w("TrafficSampler init failed: $t", t)
            }
        }
    }

    /** Tunnel start/stop poke (B3); failure only lowers the idle cap. */
    private fun registerPokeReceiver(application: Application) {
        if (pokeReceiverRegistered) return
        runCatching {
            application.registerReceiverCompat(
                pokeReceiver,
                IntentFilter().apply {
                    addAction(Intents.ACTION_CLASH_STARTING)
                    addAction(Intents.ACTION_CLASH_STARTED)
                    addAction(Intents.ACTION_CLASH_STOPPED)
                },
                Permissions.RECEIVE_SELF_BROADCASTS,
                null,
            )
            pokeReceiverRegistered = true
        }.onFailure {
            Log.w("TrafficSampler poke receiver failed: $it")
        }
    }

    /** The blocking half of [init], on the IO scope (A1). */
    private fun initAsync(application: Application) {
        uiStore = UiStore(application)
        serviceStore = ServiceStore(application)
        dailyStore = DailyTrafficStore(File(application.filesDir, DAILY_FILE))
        runCatching { dailyStore.load() }
        dailyStoreReady.complete(dailyStore)
        monthlyStore = MonthlyTrafficStore(File(application.filesDir, MONTHLY_FILE))
        runCatching { monthlyStore.load() }

        noHistoryNow = noHistoryFlag()
        if (writer) {
            writerNoHistoryApplied = noHistoryNow
            // A clear requested while this process was dead, or the
            // no-history switch already on at startup: purge the
            // recorded files before anything restores from them, and
            // zero the just-loaded daily/monthly stores with them.
            if (noHistoryNow || clearRequestFile().exists()) {
                clearRequestFile().delete()
                deleteRecordedHistoryFiles()
                // Audit #198: the live file goes too, before
                // restoreSessionIfAny() below can resurrect the
                // cleared session's samples/stalls from it.
                TrafficFileIo.deleteWithSidecars(liveFile())
                synchronized(dailyStore) { runCatching { dailyStore.load() } }
                synchronized(monthlyStore) { runCatching { monthlyStore.load() } }
            }
        }

        // First run of 1.7.6 (writer only — the reader never writes):
        // seed the monthly file from the daily file's days of this
        // month, then save it so the file exists from here on. From
        // then on the monthly file accumulates itself.
        if (writer && !noHistoryNow && !monthlyStore.exists()) {
            if (monthlyStore.seedFromDaily(dailyStore)) {
                runCatching { monthlyStore.save() }
            }
        }

        if (writer) {
            restoreSessionIfAny()
            scope.launch { loop() }
        } else {
            scope.launch { readerLoop() }
        }
    }

    /**
     * Flush the daily and monthly totals (MainActivity still calls
     * this on stop). Writer mode saves; reader mode must never
     * overwrite the writer's file with its own staler in-memory
     * copy, so it reloads from disk instead.
     */
    fun flush() {
        if (!::dailyStore.isInitialized) return
        // No-history (1.7.24): the writer must not recreate the
        // daily/monthly files it is supposed to stop writing. The
        // reader still reloads (an absent file loads as zeroes).
        val noHistory = noHistoryFlag()
        synchronized(dailyStore) {
            runCatching {
                when {
                    writer && noHistory -> Unit
                    writer -> dailyStore.save()
                    else -> dailyStore.load()
                }
            }
        }
        if (!::monthlyStore.isInitialized) return
        synchronized(monthlyStore) {
            runCatching {
                when {
                    writer && noHistory -> Unit
                    writer -> monthlyStore.save()
                    else -> monthlyStore.load()
                }
            }
        }
    }

    /** Fresh reading of the no-traffic-history switch; false pre-init. */
    private fun noHistoryFlag(): Boolean =
        ::serviceStore.isInitialized &&
            runCatching { serviceStore.privacyNoTrafficHistory }
                .getOrDefault(false)

    private fun clearRequestFile() = File(app.filesDir, CLEAR_REQUEST_FILE)

    /**
     * Delete the four recorded-history files with their .bak /
     * .corrupt / stray tmp sidecars (audit #181: a surviving
     * backup would resurrect cleared history on the next load).
     */
    private fun deleteRecordedHistoryFiles() {
        for (name in RECORDED_HISTORY_FILES) {
            TrafficFileIo.deleteWithSidecars(File(app.filesDir, name))
        }
    }

    /**
     * UI entry point for clearing recorded traffic (1.7.24: the
     * no-history switch's confirm, and one-tap clear's traffic
     * category). Deletes the history files and the live file now
     * and leaves a clear-request sentinel: the writer process
     * zeroes its in-memory history/daily/monthly/delay data on its
     * next tick (within a second while sampling, one idle period
     * while stopped, at its next start otherwise) instead of
     * writing the cleared data back. The proxy keeps running.
     *
     * Audit #198: the live file must go with the rest. It carries
     * today's totals, the last 120 rate samples and the stall
     * instants; leaving it meant a stopped/dead writer's today
     * count stayed on disk indefinitely and the reader mirrored
     * it straight back after the clear. The sentinel is written
     * first so the reader can refuse any live file a mid-tick
     * writer publishes before its purge (see [readerStep]).
     *
     * Called from the UI process, the reader mirror is emptied
     * immediately so the chart clears without waiting for the
     * writer; the writer-side memory purge still happens through
     * the sentinel, per single-writer discipline.
     */
    fun clearTrafficHistory(context: Context) {
        val dir = context.filesDir
        runCatching {
            File(dir, CLEAR_REQUEST_FILE)
                .writeText(System.currentTimeMillis().toString())
        }
        for (name in RECORDED_HISTORY_FILES) {
            TrafficFileIo.deleteWithSidecars(File(dir, name))
        }
        TrafficFileIo.deleteWithSidecars(File(dir, LIVE_FILE))
        if (::app.isInitialized && !writer) {
            readerHistoryPoints = emptyList()
            readerDisconnects = emptyList()
            snapshot = snapshot.copy(
                samples = emptyList(),
                historyPoints = emptyList(),
                disconnectTimes = emptyList(),
                todayUp = 0L,
                todayDown = 0L,
                todayConnectedSeconds = 0L,
                stallCount = 0,
            )
            if (::dailyStore.isInitialized) {
                synchronized(dailyStore) { runCatching { dailyStore.load() } }
            }
            if (::monthlyStore.isInitialized) {
                synchronized(monthlyStore) { runCatching { monthlyStore.load() } }
            }
            readerDailyModified = dailyFile().lastModified()
            readerMonthlyModified = monthlyFile().lastModified()
        }
    }

    /**
     * Writer-side purge (loop thread only): zero every in-memory
     * recorded-history structure and delete the recorded files.
     * Session totals are current-session state, not history, and
     * stay; the rate samples and stall marks are records and go
     * (audit #198). The live file is rewritten scrubbed — today
     * zeroed, samples/stalls empty — instead of being left with
     * the pre-clear values when the tunnel is stopped and no
     * publish would overwrite it, or deleted under a running
     * session the reader would flash as stopped.
     */
    private fun applyWriterClear() {
        history.clear()
        // Audit #180: invalidate any probe still in flight, under
        // the same lock appendDelaySample takes.
        synchronized(delayLock) {
            delayGeneration++
            delaySamples = emptyList()
        }
        stallTimes = emptyList()
        stallCount = 0
        samples = emptyList()
        deleteRecordedHistoryFiles()
        synchronized(dailyStore) { runCatching { dailyStore.load() } }
        synchronized(monthlyStore) { runCatching { monthlyStore.load() } }
        // Move the history stamp so the reader notices the change
        // on its next mirror pass even before a new history file
        // is written.
        lastHistoryWriteWall = System.currentTimeMillis()
        snapshot = snapshot.copy(
            samples = emptyList(),
            historyPoints = emptyList(),
            disconnectTimes = emptyList(),
            todayUp = 0L,
            todayDown = 0L,
            todayConnectedSeconds = 0L,
            stallCount = 0,
        )
        writeLiveFile()
    }

    private suspend fun loop() {
        var idleDelayMs = IDLE_TICK_MS
        while (true) {
            val startedAt = SystemClock.elapsedRealtime()
            val active = try {
                step()
            } catch (e: Exception) {
                Log.w("TrafficSampler step failed: $e", e)
                sampling || restoredSession
            }
            // Audit #204: sampling keeps the 1-second cadence
            // (step duration counted, so the period does not drift
            // past a second by the step's own IPC time).
            // 1.7.44 perf B3: a down tunnel backs off from
            // IDLE_TICK_MS, doubling per idle round up to the cap
            // instead of waking every 3 s forever; the tunnel
            // starting/started broadcast pokes the delay awake,
            // so recording still begins on the start event.
            val delayMs = if (active) {
                idleDelayMs = IDLE_TICK_MS
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                (TICK_MS - elapsed).coerceIn(100L, TICK_MS)
            } else {
                val current = idleDelayMs
                val cap = if (pokeReceiverRegistered) {
                    IDLE_TICK_MAX_MS
                } else {
                    IDLE_TICK_MAX_NO_POKE_MS
                }
                idleDelayMs = (idleDelayMs * 2).coerceAtMost(cap)
                current
            }
            withTimeoutOrNull(delayMs) { wake.receive() }
        }
    }

    /** True while the tunnel service runs; works in any visibility state. */
    private fun tunnelUp(): Boolean =
        runCatching { StatusClient(app).currentProfile() != null }
            .getOrDefault(false)

    /** One writer tick; true while sampling (or about to resume). */
    private suspend fun step(): Boolean {
        // No-history switch + clear requests (1.7.24), checked every
        // tick whether or not the tunnel is up, so flipping the
        // switch or clearing records takes effect within a second
        // and never needs a restart.
        val noHistory = noHistoryFlag()
        noHistoryNow = noHistory
        if (noHistory && !writerNoHistoryApplied) {
            writerNoHistoryApplied = true
            applyWriterClear()
        }
        if (!noHistory) writerNoHistoryApplied = false
        if (clearRequestFile().exists()) {
            clearRequestFile().delete()
            applyWriterClear()
        }

        if (!sampling) {
            if (tunnelUp()) {
                if (restoredSession) {
                    // Continue the session a previous instance of
                    // this process was recording: the baseline was
                    // restored at init, so the first total spreads
                    // the dead span like any other late tick.
                    restoredSession = false
                    sampling = true
                    bind()
                } else {
                    startSampling()
                }
            } else if (restoredSession) {
                // The tunnel went away while this process was dead;
                // the restored session is simply over.
                restoredSession = false
                resetSession()
                writeHistoryFile()
                publish(upRate = 0L, downRate = 0L)
            }
            return sampling
        }

        val manager = clashManager
        if (manager == null) {
            // Binding lost (the service process restarted?) or still
            // connecting: if the tunnel is gone, wind down; otherwise
            // (re)bind and try again next second.
            if (!tunnelUp()) {
                stopSampling()
            } else {
                bind()
            }
            return sampling
        }

        // Raw cumulative counters straight from the core
        // (1.7.26, audit #174). The writer runs in the tunnel's own
        // :background process, so this reads the same core the
        // Binder manager fronts; IClashManager only exposes the
        // packed display Long, whose old scaling decoded backwards
        // past 1042 MiB and made the sampler re-book ~1.08 GB as a
        // counter reset. The manager binding above is still what
        // proves the service is up (and feeds the delay probe).
        val rawTotal = try {
            Clash.queryTrafficTotalRaw()
        } catch (e: Exception) {
            // Core mid-restart: drop the manager; the state is
            // re-checked on the next tick before anything is recorded.
            // Clear bound as well (audit #182): manager == null with
            // bound still set made bind() a no-op and sampling
            // never recovered.
            clashManager = null
            if (bound) {
                bound = false
                app.unbindServiceSilent(connection)
            }
            return sampling
        }
        if (rawTotal.size < 2) return sampling

        // Delay probe (1.7.8, item 1): every 15 seconds while the
        // tunnel runs, in its own coroutine — a slow healthCheck
        // must never stall the 1-second traffic tick. The guard is
        // set here, on the single loop coroutine, so two probes
        // can never overlap.
        probeTickCount++
        if (probeTickCount % PROBE_EVERY_TICKS == 0 && !probeRunning) {
            probeRunning = true
            // Audit #180: capture the generation now; a clear or
            // reset during the probe invalidates its sample.
            val generation = delayGeneration
            scope.launch {
                try {
                    runDelayProbe(manager, generation)
                } finally {
                    probeRunning = false
                }
            }
        }

        onTotal(rawTotal[0], rawTotal[1])

        // The totals call can keep succeeding against a stale manager
        // for a while after a stop; verify the tunnel itself too.
        if (!tunnelUp()) {
            stopSampling()
        }
        return sampling
    }

    private fun startSampling() {
        sampling = true
        resetSession()
        bind()
        writeHistoryFile()
        publish(upRate = 0L, downRate = 0L)
    }

    private fun stopSampling() {
        sampling = false
        unbind()
        flush()
        resetSession()
        writeHistoryFile()
        publish(upRate = 0L, downRate = 0L)
    }

    private fun resetSession() {
        prevUp = 0L
        prevDown = 0L
        prevAt = 0L
        sessionUp = 0L
        sessionDown = 0L
        stallCount = 0
        zeroStreak = 0
        // Stall instants reset with the session, like the disconnect
        // marks above (1.7.8, item 5).
        stallTimes = emptyList()
        saveTickCount = 0
        widgetTickCount = 0
        historyTickCount = 0
        probeTickCount = 0
        samples = emptyList()
        history.clear()
        // Delay probes reset with the session, like the traffic
        // history above: a new connection starts with no probes.
        // Audit #180: bump the generation so a probe from the old
        // session cannot append into the new one.
        synchronized(delayLock) {
            delayGeneration++
            delaySamples = emptyList()
        }
        writeDelayFile()
    }

    /**
     * One quality probe (1.7.8, item 1; #48): test only the
     * current node (healthCheckProxy) instead of re-testing the
     * whole group every 15 s just to read one delay back, and
     * retry once on failure so a single jitter does not record a
     * failed probe. Moved here from MainActivity so it survives
     * the activity being swiped away or reclaimed. The Binder is
     * the sampler's own, held for as long as the tunnel runs.
     */
    private suspend fun runDelayProbe(manager: IClashManager, generation: Long) {
        // Audit #178: re-read the probe parameters from disk for
        // every probe. UiStore is a MODE_PRIVATE file owned by the
        // UI process; this process's SharedPreferences cache is
        // from process start and never sees later UI edits, so
        // uiStore.testSourceUrl / proxySort here could be hours
        // stale. (The widget rates that used to be written back
        // through that same stale cache moved to the
        // multi-process ServiceStore in 1.7.31; the sampler now
        // writes nothing to UiStore at all.)
        val (testSourceUrl, proxySort) = freshProbeParams()
        val (group, node) = runCatching {
            findMainGroupAndNode(manager, proxySort)
        }.getOrNull() ?: return
        if (node.isEmpty()) return

        var delay = -1
        for (attempt in 1..2) {
            try {
                manager.healthCheckProxy(
                    node,
                    TestSource.effectiveUrl(testSourceUrl),
                )
                delay = runCatching {
                    val current = manager.queryProxyGroup(group, proxySort)
                    current.proxies.firstOrNull { it.name == current.now }?.delay ?: -1
                }.getOrDefault(-1)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Core stopped mid-probe: one retry, then it counts
                // as a failed probe.
                delay = -1
            }
            if (delay in 1..65534) break
        }

        appendDelaySample(
            DelaySample(
                atMillis = System.currentTimeMillis(),
                delayMs = if (delay in 1..65534) delay else -1,
            ),
            generation,
        )
    }

    /**
     * Current delay-probe parameters (test-source URL, proxy sort)
     * read fresh from the UI process's preferences file on disk
     * (audit #178). Both keys are written with commit=true in
     * UiStore, so the file is current; this process's
     * SharedPreferences cache is not, and constructing a new
     * UiStore would return the same cached instance. Reading the
     * XML directly is read-only — the file stays single-writer.
     * Any failure falls back to the cached UiStore values.
     */
    private fun freshProbeParams(): Pair<String, ProxySort> {
        val fallback = uiStore.testSourceUrl to uiStore.proxySort
        return try {
            val prefsFile = File(
                app.filesDir.parentFile,
                "shared_prefs/ui.xml",
            )
            if (!prefsFile.exists()) return fallback
            // B4: re-parsing ui.xml every 15 s bought nothing when
            // the UI process had not touched it; the file is
            // commit-written, so mtime+length identifies a change.
            val stamp = prefsFile.lastModified()
            val length = prefsFile.length()
            probeParamsCache?.let { cached ->
                if (stamp == probeParamsStamp &&
                    length == probeParamsLength
                ) {
                    return cached
                }
            }
            var url: String? = null
            var sort: ProxySort? = null
            FileInputStream(prefsFile).use { input ->
                val parser = android.util.Xml.newPullParser()
                parser.setInput(input, Charsets.UTF_8.name())
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT &&
                    (url == null || sort == null)
                ) {
                    if (event == XmlPullParser.START_TAG &&
                        parser.name == "string"
                    ) {
                        when (parser.getAttributeValue(null, "name")) {
                            "test_source_url" -> url = parser.nextText()
                            "proxy_sort" -> sort = runCatching {
                                ProxySort.valueOf(parser.nextText())
                            }.getOrNull()
                            else -> Unit
                        }
                    }
                    event = parser.next()
                }
            }
            val parsed = (url ?: fallback.first) to (sort ?: fallback.second)
            probeParamsStamp = stamp
            probeParamsLength = length
            probeParamsCache = parsed
            parsed
        } catch (e: Exception) {
            Log.w("TrafficSampler fresh probe params failed: $e")
            fallback
        }
    }

    /** First Selector group + its current node, like MainActivity.fetchCurrentNode. */
    private fun findMainGroupAndNode(
        manager: IClashManager,
        proxySort: ProxySort,
    ): Pair<String, String>? {
        for (name in manager.queryProxyGroupNames(false)) {
            val group = manager.queryProxyGroup(name, proxySort)
            if (group.type == "Selector") {
                return name to group.now
            }
        }
        return null
    }

    private fun appendDelaySample(sample: DelaySample, generation: Long) {
        // No-history (1.7.24): the probe still runs (it refreshes
        // the node's live delay), but no probe is recorded.
        if (noHistoryNow) return
        synchronized(delayLock) {
            // Audit #180: the history was cleared or the session
            // reset while this probe was in flight — dropping the
            // sample is the whole point of the clear.
            if (generation != delayGeneration) return
            if (noHistoryNow) return
            delaySamples = (delaySamples + sample).takeLast(MAX_DELAY_SAMPLES)
            writeDelayFileLocked()
        }
    }

    private fun bind() {
        if (bound) return
        try {
            // Audit #182: only mark bound when the system accepted
            // the binding. bindService returning false (service
            // not found / not allowed) used to set bound anyway,
            // and no tick ever retried.
            bound = app.bindService(
                RemoteService::class.intent,
                connection,
                Context.BIND_AUTO_CREATE,
            )
            if (!bound) {
                Log.w("TrafficSampler bindService returned false; retry next tick")
            }
        } catch (e: Exception) {
            bound = false
            Log.w("TrafficSampler bind failed: $e", e)
        }
    }

    private fun unbind() {
        if (!bound) return
        bound = false
        clashManager = null
        app.unbindServiceSilent(connection)
    }

    /**
     * Bytes between two reads of a cumulative core counter. A drop
     * means the counter restarted (core restart / reconnect): count
     * everything the new counter has seen so far.
     *
     * Second line of defence (1.7.26, audit #174), behind the raw
     * int64 counters: a small drop is treated as quantisation /
     * decode noise and books nothing, instead of re-booking the
     * whole counter the way the old packed format's backwards step
     * at 1042 MiB did; and no single span books more than a
     * physically plausible rate over its elapsed time, so a bogus
     * jump or reset reading cannot inflate the totals either.
     */
    private fun counterDelta(previous: Long, current: Long, elapsedMs: Long): Long {
        val cap = (elapsedMs / 1000L + 1L) * MAX_COUNTER_RATE_BYTES_PER_SECOND

        return when {
            current >= previous -> minOf(current - previous, cap)
            isCounterReset(previous, current) -> minOf(current, cap)
            else -> 0L
        }
    }

    /** A drop too large to be quantisation noise: a real reset. */
    private fun isCounterReset(previous: Long, current: Long): Boolean =
        current < previous &&
            previous - current > maxOf(SMALL_DROP_BYTES, previous / 64L)

    /** Pack raw counters into the display Long (float32 halves). */
    private fun packTotal(up: Long, down: Long): Long =
        (up.toFloat().toBits().toLong() shl 32) or
            (down.toFloat().toBits().toLong() and 0xFFFFFFFFL)

    /** [index]-th of [parts] near-equal shares of [total]; shares sum to [total]. */
    private fun share(total: Long, parts: Long, index: Long): Long {
        val base = total / parts
        return if (index < total % parts) base + 1L else base
    }

    /** Sum of the first [count] of [parts] near-equal shares of [total]. */
    private fun shareSum(total: Long, parts: Long, count: Long): Long {
        val base = total / parts
        return base * count + minOf(count, total % parts)
    }

    private fun onTotal(up: Long, down: Long) {
        val now = SystemClock.elapsedRealtime()
        lastPackedTotal = packTotal(up, down)

        if (prevAt == 0L || now <= prevAt) {
            // First read of the session: baseline only, no rates yet.
            prevUp = up
            prevDown = down
            prevAt = now
            publish(upRate = 0L, downRate = 0L)
            return
        }

        val elapsedMs = now - prevAt
        val deltaUp = counterDelta(prevUp, up, elapsedMs)
        val deltaDown = counterDelta(prevDown, down, elapsedMs)
        val counterReset = isCounterReset(prevUp, up) || isCounterReset(prevDown, down)
        val wallNow = System.currentTimeMillis()

        val upRate: Long
        val downRate: Long

        if (elapsedMs <= GAP_LIMIT_MS) {
            // Normal tick: one point with its real duration, rates
            // over the actually elapsed time (the loop is nominally
            // 1 s, but Binder + scheduling jitter make it drift).
            val seconds = elapsedMs / 1000.0
            upRate = (deltaUp / seconds).roundToLong()
            downRate = (deltaDown / seconds).roundToLong()

            if (!noHistoryNow) {
                if (counterReset) {
                    // Cumulative counters dropped: the core restarted or
                    // the tunnel reconnected — a real drop moment.
                    history.recordDisconnect(wallNow)
                }
                history.record(
                    startMillis = wallNow - elapsedMs,
                    durationMillis = elapsedMs,
                    upBytes = deltaUp,
                    downBytes = deltaDown,
                )
            }
            samples = (samples + TrafficRatePoint(upRate, downRate)).takeLast(120)
        } else {
            // Late tick: the process was frozen (background / doze)
            // while the tunnel kept forwarding, and the counters
            // accumulated the whole span. Spread the bytes evenly
            // over the elapsed seconds as ordinary 1-second points:
            // the chart reads a flat plateau at the true average
            // rate instead of a hole or one smeared spike. A counter
            // reset hidden inside the span is not stamped as a
            // disconnect — its moment is unknowable.
            //
            // 1.7.4 (audit #140): the fill-in is capped at
            // MAX_FILL_SECONDS per-second points. A longer freeze
            // (e.g. overnight) used to run tens of thousands of
            // history.record calls on the sampler thread; the excess
            // is now a single aggregated point over the oldest part
            // of the span — same bytes, same average rate, totals
            // unchanged. The capped part still covers the chart's
            // whole 2-hour window, so the visible curve is identical.
            val seconds = (elapsedMs / 1000L).coerceAtLeast(1L)
            val spanStart = wallNow - seconds * 1000L
            val fillSeconds = seconds.coerceAtMost(MAX_FILL_SECONDS)
            val overflowSeconds = seconds - fillSeconds
            if (overflowSeconds > 0L && !noHistoryNow) {
                history.record(
                    startMillis = spanStart,
                    durationMillis = overflowSeconds * 1000L,
                    upBytes = shareSum(deltaUp, seconds, overflowSeconds),
                    downBytes = shareSum(deltaDown, seconds, overflowSeconds),
                )
            }
            val fillStart = spanStart + overflowSeconds * 1000L
            val newSamples = ArrayList<TrafficRatePoint>(fillSeconds.toInt())

            for (i in 0L until fillSeconds) {
                val index = overflowSeconds + i
                val upShare = share(deltaUp, seconds, index)
                val downShare = share(deltaDown, seconds, index)
                if (!noHistoryNow) {
                    history.record(
                        startMillis = fillStart + i * 1000L,
                        durationMillis = 1000L,
                        upBytes = upShare,
                        downBytes = downShare,
                    )
                }
                newSamples += TrafficRatePoint(upShare, downShare)
            }
            samples = (samples + newSamples).takeLast(120)

            upRate = (deltaUp / (elapsedMs / 1000.0)).roundToLong()
            downRate = (deltaDown / (elapsedMs / 1000.0)).roundToLong()
        }

        prevUp = up
        prevDown = down
        prevAt = now

        onDeltas(deltaUp, deltaDown, elapsedMs, wallNow, upRate, downRate)
    }

    /** Next epoch-hour boundary strictly after [millis]. */
    private fun nextHourBoundary(millis: Long): Long =
        (millis / 3_600_000L + 1L) * 3_600_000L

    /** Next local midnight strictly after [millis]. */
    private fun nextMidnight(millis: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = millis
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    /**
     * Bookkeeping shared by normal and spread ticks.
     *
     * Audit #177: the span [wallEndMillis - elapsedMs, wallEndMillis]
     * is split at every hour / local-midnight boundary (a month
     * boundary is a midnight) and each segment's proportional share
     * is booked to that segment's own day / month / hour bucket —
     * the same even-spread assumption the chart fill-in already
     * makes. Before, a tick that woke after Doze across midnight
     * booked the whole night to the new day (and, at month end,
     * to the new month). Connected time splits the same way.
     * Cumulative rounding keeps the segment shares summing exactly
     * to the tick totals.
     */
    private fun onDeltas(
        deltaUp: Long,
        deltaDown: Long,
        elapsedMs: Long,
        wallEndMillis: Long,
        upRate: Long,
        downRate: Long,
    ) {
        if (!noHistoryNow) {
            val spanMs = elapsedMs.coerceAtLeast(1L)
            val spanStart = wallEndMillis - spanMs
            val connectedSeconds = (elapsedMs / 1000L).coerceAtLeast(1L)
            var cursor = spanStart
            var bookedUp = 0L
            var bookedDown = 0L
            var bookedSeconds = 0L
            while (cursor < wallEndMillis) {
                // Boundaries at/before the cursor (a skipped local
                // midnight on a DST jump) are ignored rather than
                // stepping 1 ms at a time.
                val segmentEnd = listOf(
                    wallEndMillis,
                    nextHourBoundary(cursor),
                    nextMidnight(cursor),
                ).filter { it > cursor }.min()
                val doneMs = segmentEnd - spanStart
                val upShare =
                    (deltaUp.toDouble() * doneMs / spanMs).roundToLong() -
                        bookedUp
                val downShare =
                    (deltaDown.toDouble() * doneMs / spanMs).roundToLong() -
                        bookedDown
                val secondsShare =
                    (connectedSeconds.toDouble() * doneMs / spanMs)
                        .roundToLong() - bookedSeconds
                bookedUp += upShare
                bookedDown += downShare
                bookedSeconds += secondsShare

                val dateKey = dailyStore.dateKeyAt(cursor)
                synchronized(dailyStore) {
                    dailyStore.add(dateKey, upShare, downShare)
                    dailyStore.addHourly(
                        cursor / 3_600_000L,
                        upShare,
                        downShare,
                    )
                    if (secondsShare != 0L) {
                        dailyStore.addConnected(dateKey, secondsShare)
                    }
                }
                // Monthly totals (1.7.6): the same segment share,
                // booked to the segment's own month.
                synchronized(monthlyStore) {
                    monthlyStore.addAt(
                        monthlyStore.monthKeyAt(cursor),
                        upShare,
                        downShare,
                    )
                }
                cursor = segmentEnd
            }
        }

        // This session's totals, for the advanced panel and for
        // snapshotting a saved connection.
        sessionUp += deltaUp
        sessionDown += deltaDown

        // Stall detection: 5+ consecutive ticks of zero rate (after
        // the session has carried something) count once.
        if (upRate == 0L && downRate == 0L) {
            zeroStreak++
            if (zeroStreak == 5 && sessionUp + sessionDown > 0L) {
                stallCount++
                // Stamp the instant (1.7.8, item 5): the moment the
                // streak hit 5, so the chart can draw a dot on it.
                // Same takeLast cap as disconnectTimes.
                stallTimes = (stallTimes + System.currentTimeMillis())
                    .takeLast(MAX_STALL_TIMES)
            }
        } else {
            zeroStreak = 0
        }

        // Persist the daily/monthly totals every 10 seconds
        // (audit #179; was 60). The stores are a few KB and the
        // history file already writes on this cadence, so the
        // extra writes are negligible — and a :background kill
        // now loses at most ~10 s of day/month totals instead of
        // ~60 s that nothing ever re-booked. (The alternative,
        // carrying unflushed deltas in the live file and merging
        // them on restart, risks double-booking against the
        // restored counter baseline for the same saving.)
        saveTickCount++
        if (saveTickCount % 10 == 0) {
            flush()
        }

        // Persist the tiered history for the UI process (and for a
        // possible restart of this one) every 10 seconds.
        historyTickCount++
        if (historyTickCount % 10 == 0) {
            writeHistoryFile()
        }

        // Persist the latest rates for the home-screen widget,
        // throttled to one write every 5 seconds.
        // 1.7.44 perf B5: skip the writes entirely when nobody
        // can see them — no widget placed, hide-details on (the
        // provider blanks the rates anyway), or the screen off.
        // The stale widgetUpdatedAt makes the provider blank the
        // rates after 30 s, and the first tick after the screen
        // comes back writes and refreshes as before. When it
        // does write, the three keys go in one edit.
        widgetTickCount++
        if (widgetTickCount % 5 == 0 && widgetVisible()) {
            TuxunWidgetProvider.persistRates(
                app,
                upRate,
                downRate,
                System.currentTimeMillis(),
            )
            TuxunWidgetProvider.requestUpdate(app)
        }

        publish(upRate, downRate)
    }

    /** B5 gate: is there a widget anyone could currently see? */
    private fun widgetVisible(): Boolean {
        val power = app.getSystemService(Context.POWER_SERVICE)
            as? PowerManager
        if (power != null && !power.isInteractive) return false
        if (!TuxunWidgetProvider.hasWidgets(app)) return false
        return !runCatching { serviceStore.privacyHideNotification }
            .getOrDefault(false)
    }

    private fun publish(upRate: Long, downRate: Long) {
        val todayKey = dailyStore.todayKey()
        val today = synchronized(dailyStore) { dailyStore.today(todayKey) }
        snapshot = TrafficSnapshot(
            running = sampling,
            packedTotal = lastPackedTotal,
            upRate = upRate,
            downRate = downRate,
            samples = samples,
            historyPoints = history.points(),
            disconnectTimes = history.disconnects(),
            todayUp = today.up,
            todayDown = today.down,
            todayConnectedSeconds = synchronized(dailyStore) {
                dailyStore.dayConnectedSeconds(todayKey)
            },
            sessionUpBytes = sessionUp,
            sessionDownBytes = sessionDown,
            stallCount = stallCount,
        )

        if (writer) writeLiveFile()
    }

    // ------------------------------------------------------------------
    // Shared files (1.6.1). The writer publishes; the reader mirrors.
    // Every write is tmp-file + rename, so a cross-process reader can
    // never observe a half-written page.
    // ------------------------------------------------------------------

    private fun liveFile() = File(app.filesDir, LIVE_FILE)

    private fun historyFile() = File(app.filesDir, HISTORY_FILE)

    private fun delayFile() = File(app.filesDir, DELAY_FILE)

    private fun dailyFile() = File(app.filesDir, DAILY_FILE)

    private fun monthlyFile() = File(app.filesDir, MONTHLY_FILE)

    /**
     * Atomic write (audit #180/#181): unique tmp name, rename
     * over the target, .bak of the previous good file for
     * everything except the per-tick live file, and no in-place
     * truncating fallback on rename failure.
     *
     * 1.7.44 perf B1: the live mirror file is rewritten every
     * second and the reader already treats a missing/stale/
     * torn one as "writer gone" (with .bak fallback on read),
     * so it skips the fd + directory fsync — tmp+rename still
     * guarantees readers never see a half-written page. The
     * history/daily/monthly ledgers keep the full durable
     * write on their unchanged 10-second cadence; only their
     * .bak copy is throttled (in TrafficFileIo).
     */
    private fun writeAtomic(file: File, text: String) {
        val isLive = file.name == LIVE_FILE
        TrafficFileIo.writeAtomic(
            file,
            text,
            keepBackup = !isLive,
            durable = !isLive,
        )
    }

    private fun readJson(file: File): JSONObject? =
        TrafficFileIo.readJsonOrBackup(file)

    /** The light live-state file: everything the home screen needs. */
    private fun writeLiveFile() {
        val snap = snapshot
        val samplesJson = JSONArray()
        for (sample in snap.samples) {
            samplesJson.put(
                JSONArray().put(sample.upRate).put(sample.downRate),
            )
        }

        val json = JSONObject()
            // v2 (1.7.26): packedTotal halves are float32 bits now;
            // a v1 file's packedTotal must not be decoded as such.
            .put("v", 2)
            .put("updatedAtWall", System.currentTimeMillis())
            .put("historyStamp", lastHistoryWriteWall)
            .put("running", snap.running)
            .put("packedTotal", snap.packedTotal)
            .put("upRate", snap.upRate)
            .put("downRate", snap.downRate)
            .put("samples", samplesJson)
            .put("todayUp", snap.todayUp)
            .put("todayDown", snap.todayDown)
            .put("todayConn", snap.todayConnectedSeconds)
            .put("sessionUp", snap.sessionUpBytes)
            .put("sessionDown", snap.sessionDownBytes)
            .put("stallCount", snap.stallCount)
            // Stall instants (1.7.8, item 5): fresh every tick, so
            // the UI process reads them from this live file.
            .put("stalls", stallTimesJson())
            // Writer recovery state: the next instance of this
            // process resumes the session from exactly here.
            .put("prevUp", prevUp)
            .put("prevDown", prevDown)
            .put("prevAtElapsed", prevAt)
            .put("zeroStreak", zeroStreak)

        writeAtomic(liveFile(), json.toString())
    }

    /** The persisted delay probes (1.7.8, item 1): last 480 = 2 hours. */
    private fun writeDelayFile() {
        synchronized(delayLock) { writeDelayFileLocked() }
    }

    /** [writeDelayFile] with [delayLock] already held (audit #180). */
    private fun writeDelayFileLocked() {
        if (noHistoryNow) return
        val samplesJson = JSONArray()
        for (sample in delaySamples) {
            samplesJson.put(JSONArray().put(sample.atMillis).put(sample.delayMs))
        }

        val json = JSONObject()
            .put("v", 1)
            .put("samples", samplesJson)

        writeAtomic(delayFile(), json.toString())
    }

    private fun readDelayFile(): List<DelaySample> {
        val stored = readJson(delayFile()) ?: return emptyList()
        val samplesJson = stored.optJSONArray("samples") ?: return emptyList()
        val out = ArrayList<DelaySample>(samplesJson.length())
        for (i in 0 until samplesJson.length()) {
            val entry = samplesJson.optJSONArray(i) ?: continue
            out += DelaySample(
                atMillis = entry.optLong(0),
                delayMs = entry.optInt(1),
            )
        }
        return out
    }

    /**
     * UI process, read-only (1.7.8, item 1): the persisted delay
     * probes. The fullscreen chart and the advanced panel load
     * these when they open; the writer is the only process that
     * ever appends. Returns empty when the file is absent (no
     * probe has ever run) or this sampler was never initialised.
     */
    fun readDelayHistory(): List<DelaySample> {
        if (!::app.isInitialized) return emptyList()
        return readDelayFile()
    }

    /**
     * UI process, read-only (1.7.8, item 5): the persisted stall
     * instants. Same pattern as [readDelayHistory] — the writer is
     * the only process that ever appends. Returns empty when the
     * file is absent or this sampler was never initialised.
     */
    fun readStallTimes(): List<Long> {
        if (!::app.isInitialized) return emptyList()
        // Audit #198: a clear still waiting for the writer (or the
        // no-history switch) means any stall instants still in the
        // live file are already cleared records, not current ones.
        if (noHistoryNow || clearRequestFile().exists()) {
            return emptyList()
        }
        return readJson(liveFile())?.let { readStallsArray(it) } ?: emptyList()
    }

    /** Stall instants as a JSON array, shared by both file writers. */
    private fun stallTimesJson(): JSONArray {
        val json = JSONArray()
        for (at in stallTimes) {
            json.put(at)
        }
        return json
    }

    /** Stall instants out of a stored live/history file, oldest first. */
    private fun readStallsArray(stored: JSONObject): List<Long> {
        val stallsJson = stored.optJSONArray("stalls") ?: return emptyList()
        val out = ArrayList<Long>(stallsJson.length())
        for (i in 0 until stallsJson.length()) {
            out += stallsJson.optLong(i)
        }
        return out
    }

    /** The tiered 2-hour history + disconnect marks. */
    private fun writeHistoryFile() {
        if (noHistoryNow) return
        val pointsJson = JSONArray()
        for (point in history.points()) {
            pointsJson.put(
                JSONArray()
                    .put(point.startMillis)
                    .put(point.windowMillis)
                    .put(point.coveredMillis)
                    .put(point.upBytes)
                    .put(point.downBytes),
            )
        }
        val disconnectsJson = JSONArray()
        for (at in history.disconnects()) {
            disconnectsJson.put(at)
        }

        val json = JSONObject()
            .put("v", 1)
            .put("points", pointsJson)
            .put("disconnects", disconnectsJson)
            // Stall instants (1.7.8, item 5): the durable copy the
            // next writer instance restores from after a restart.
            .put("stalls", stallTimesJson())

        writeAtomic(historyFile(), json.toString())
        lastHistoryWriteWall = System.currentTimeMillis()
    }

    /**
     * Writer init: adopt the session a previous instance of this
     * process left behind, when the live file says it was running
     * and is fresh enough to still be the same connection. The
     * first step() decides whether it is really continued (tunnel
     * up) or discarded (tunnel gone).
     */
    private fun restoreSessionIfAny() {
        val live = readJson(liveFile()) ?: return
        if (!live.optBoolean("running")) return

        val updatedAtWall = live.optLong("updatedAtWall", 0L)
        if (System.currentTimeMillis() - updatedAtWall >
            RESTORE_MAX_AGE_MS
        ) {
            return
        }

        readJson(historyFile())?.let { stored ->
            val points = mutableListOf<TrafficPoint>()
            val pointsJson = stored.optJSONArray("points")
            if (pointsJson != null) {
                for (i in 0 until pointsJson.length()) {
                    val entry = pointsJson.optJSONArray(i) ?: continue
                    points += TrafficPoint(
                        startMillis = entry.optLong(0),
                        windowMillis = entry.optLong(1),
                        coveredMillis = entry.optLong(2),
                        upBytes = entry.optLong(3),
                        downBytes = entry.optLong(4),
                    )
                }
            }
            val disconnects = mutableListOf<Long>()
            val disconnectsJson = stored.optJSONArray("disconnects")
            if (disconnectsJson != null) {
                for (i in 0 until disconnectsJson.length()) {
                    disconnects += disconnectsJson.optLong(i)
                }
            }
            history.restore(points, disconnects)
            // Stall instants (1.7.8, item 5): same restore — a new
            // instance of this process continues the list a previous
            // one left in the history file.
            stallTimes = readStallsArray(stored).takeLast(MAX_STALL_TIMES)
        }
        lastHistoryWriteWall = historyFile().lastModified()

        val restoredSamples = mutableListOf<TrafficRatePoint>()
        val samplesJson = live.optJSONArray("samples")
        if (samplesJson != null) {
            for (i in 0 until samplesJson.length()) {
                val entry = samplesJson.optJSONArray(i) ?: continue
                restoredSamples += TrafficRatePoint(
                    upRate = entry.optLong(0),
                    downRate = entry.optLong(1),
                )
            }
        }
        samples = restoredSamples.takeLast(120)

        // Delay probes (1.7.8, item 1): same restore — a new
        // instance of this process continues the probe list a
        // previous one left in the file.
        delaySamples = readDelayFile().takeLast(MAX_DELAY_SAMPLES)

        prevUp = live.optLong("prevUp")
        prevDown = live.optLong("prevDown")
        prevAt = live.optLong("prevAtElapsed")
        zeroStreak = live.optInt("zeroStreak")
        sessionUp = live.optLong("sessionUp")
        sessionDown = live.optLong("sessionDown")
        stallCount = live.optInt("stallCount")
        lastPackedTotal = if (live.optInt("v") >= 2) live.optLong("packedTotal") else 0L

        restoredSession = true
    }

    // ------------------------------------------------------------------
    // Reader mode (UI process): mirror the shared files into the
    // same snapshot / daily store the UI has always consumed.
    // ------------------------------------------------------------------

    private suspend fun readerLoop() {
        var idleDelayMs = READER_IDLE_TICK_MS
        while (true) {
            // 1.7.44 perf B2: nobody can see the mirror while the
            // app is invisible, so suspend instead of parsing the
            // live file every second with the screen off. The
            // visibility flip pokes [wake], so becoming visible
            // runs a round immediately; a tunnel poke while
            // invisible just re-checks and keeps waiting.
            if (!appVisible) {
                wake.receive()
                continue
            }
            val startedAt = SystemClock.elapsedRealtime()
            val fresh = try {
                readerStep()
            } catch (e: Exception) {
                Log.w("TrafficSampler reader step failed: $e", e)
                false
            }
            // Audit #204: a fresh live file mirrors at the
            // 1-second cadence (step duration counted); a missing
            // or stale one idles — the writer is gone, and
            // re-reading its last file every second only burns
            // wakeups. B3: that idle delay backs off like the
            // writer's (5 s doubling to the same cap); becoming
            // visible or a tunnel start pokes it awake at once.
            val delayMs = if (fresh) {
                idleDelayMs = READER_IDLE_TICK_MS
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                (TICK_MS - elapsed).coerceIn(100L, TICK_MS)
            } else {
                val current = idleDelayMs
                val cap = if (pokeReceiverRegistered) {
                    IDLE_TICK_MAX_MS
                } else {
                    IDLE_TICK_MAX_NO_POKE_MS
                }
                idleDelayMs = (idleDelayMs * 2).coerceAtMost(cap)
                current
            }
            withTimeoutOrNull(delayMs) { wake.receive() }
        }
    }

    /** One reader tick; true while the live file is fresh. */
    private fun readerStep(): Boolean {
        val now = System.currentTimeMillis()

        // No-history switch (1.7.24), mirrored on the reader side:
        // on the on-transition, purge any recorded files the writer
        // has not got to yet (it may be dead) and empty the mirror,
        // so the chart and week views clear this session instead of
        // showing stale history until a restart. The live file is
        // purged too (audit #198, the same rule as one-tap clear): a
        // live writer republishes it scrubbed on its next tick, a
        // dead one leaves nothing behind.
        val noHistory = noHistoryFlag()
        noHistoryNow = noHistory
        if (noHistory && !readerNoHistoryApplied) {
            readerNoHistoryApplied = true
            deleteRecordedHistoryFiles()
            TrafficFileIo.deleteWithSidecars(liveFile())
            readerHistoryPoints = emptyList()
            readerDisconnects = emptyList()
            synchronized(dailyStore) { runCatching { dailyStore.load() } }
            synchronized(monthlyStore) { runCatching { monthlyStore.load() } }
            readerDailyModified = dailyFile().lastModified()
            readerMonthlyModified = monthlyFile().lastModified()
            snapshot = snapshot.copy(
                samples = emptyList(),
                historyPoints = emptyList(),
                disconnectTimes = emptyList(),
                todayUp = 0L,
                todayDown = 0L,
                todayConnectedSeconds = 0L,
                stallCount = 0,
            )
        }
        if (!noHistory) readerNoHistoryApplied = false

        // One-tap clear visibility: the history file is gone (the UI
        // deleted it) but the mirror still holds its points. The
        // writer recreates an empty file on its next history write;
        // until then, show the cleared state, not the old curve.
        if (!historyFile().exists() && readerHistoryPoints.isNotEmpty()) {
            readerHistoryPoints = emptyList()
            readerDisconnects = emptyList()
            snapshot = snapshot.copy(
                historyPoints = emptyList(),
                disconnectTimes = emptyList(),
            )
        }

        // Audit #199: the daily/monthly mirrors reload on their own
        // mtimes, BEFORE any live-file freshness gate. These used
        // to sit behind the stale return below, so once the writer
        // died the week views and the month bar froze at whatever
        // the reader last mirrored, even though newer totals were
        // already on disk. A deleted file (mtime 0) reloads as
        // zeroes the same way.
        val dailyModified = dailyFile().lastModified()
        if (dailyModified != readerDailyModified &&
            now - readerDailyReloadAt > 4_000L
        ) {
            readerDailyModified = dailyModified
            readerDailyReloadAt = now
            synchronized(dailyStore) {
                runCatching { dailyStore.load() }
            }
        }
        val monthlyModified = monthlyFile().lastModified()
        if (monthlyModified != readerMonthlyModified &&
            now - readerMonthlyReloadAt > 4_000L
        ) {
            readerMonthlyModified = monthlyModified
            readerMonthlyReloadAt = now
            synchronized(monthlyStore) {
                runCatching { monthlyStore.load() }
            }
        }

        // Audit #198: a clear the writer has not purged yet. Any
        // live file present now predates that purge (or was
        // published by a writer mid-tick), so its today totals,
        // samples and stalls must not mirror back over the clear.
        val clearPending = clearRequestFile().exists()
        val scrubbed = noHistory || clearPending

        val live = readJson(liveFile())

        if (live == null) {
            when {
                scrubbed -> snapshot = snapshot.copy(
                    running = false,
                    upRate = 0L,
                    downRate = 0L,
                    samples = emptyList(),
                    todayUp = 0L,
                    todayDown = 0L,
                    todayConnectedSeconds = 0L,
                    stallCount = 0,
                )
                snapshot.running -> snapshot = TrafficSnapshot()
            }
            return false
        }

        val updatedAtWall = live.optLong("updatedAtWall", 0L)
        val stale = now - updatedAtWall > LIVE_STALE_MS

        if (stale) {
            // The writer is gone (its process hosts the tunnel, so
            // the tunnel is gone too): show the session as stopped,
            // keeping the last recorded chart on screen — unless
            // the records were cleared / no-history is on, in which
            // case there is no recorded chart or today count to
            // keep (audit #198: the stale branch used to preserve
            // the cleared today count indefinitely).
            if (snapshot.running || scrubbed) {
                snapshot = snapshot.copy(
                    running = false,
                    upRate = 0L,
                    downRate = 0L,
                    samples = if (scrubbed) {
                        emptyList()
                    } else {
                        snapshot.samples
                    },
                    historyPoints = if (scrubbed) {
                        emptyList()
                    } else {
                        snapshot.historyPoints
                    },
                    disconnectTimes = if (scrubbed) {
                        emptyList()
                    } else {
                        snapshot.disconnectTimes
                    },
                    todayUp = if (scrubbed) 0L else snapshot.todayUp,
                    todayDown = if (scrubbed) 0L else snapshot.todayDown,
                    todayConnectedSeconds = if (scrubbed) {
                        0L
                    } else {
                        snapshot.todayConnectedSeconds
                    },
                    stallCount = if (scrubbed) 0 else snapshot.stallCount,
                )
            }
            return false
        }

        if (clearPending) {
            // Fresh live file, but the writer has not purged the
            // clear yet: mirror only the live session state, never
            // the recorded today/samples/stalls it still carries.
            // The writer's scrubbed rewrite carries a newer stamp
            // and mirrors normally once the sentinel is gone.
            readerLiveStamp = updatedAtWall
            snapshot = snapshot.copy(
                running = live.optBoolean("running"),
                packedTotal = if (live.optInt("v") >= 2) {
                    live.optLong("packedTotal")
                } else {
                    0L
                },
                upRate = live.optLong("upRate"),
                downRate = live.optLong("downRate"),
                samples = emptyList(),
                historyPoints = emptyList(),
                disconnectTimes = emptyList(),
                todayUp = 0L,
                todayDown = 0L,
                todayConnectedSeconds = 0L,
                sessionUpBytes = live.optLong("sessionUp"),
                sessionDownBytes = live.optLong("sessionDown"),
                stallCount = 0,
            )
            readerHistoryPoints = emptyList()
            readerDisconnects = emptyList()
            return true
        }

        if (updatedAtWall == readerLiveStamp) return true
        readerLiveStamp = updatedAtWall

        val historyStamp = live.optLong("historyStamp", 0L)
        if (historyStamp != readerHistoryStamp) {
            readerHistoryStamp = historyStamp
            readJson(historyFile())?.let { stored ->
                val points = mutableListOf<TrafficPoint>()
                val pointsJson = stored.optJSONArray("points")
                if (pointsJson != null) {
                    for (i in 0 until pointsJson.length()) {
                        val entry = pointsJson.optJSONArray(i) ?: continue
                        points += TrafficPoint(
                            startMillis = entry.optLong(0),
                            windowMillis = entry.optLong(1),
                            coveredMillis = entry.optLong(2),
                            upBytes = entry.optLong(3),
                            downBytes = entry.optLong(4),
                        )
                    }
                }
                val disconnects = mutableListOf<Long>()
                val disconnectsJson = stored.optJSONArray("disconnects")
                if (disconnectsJson != null) {
                    for (i in 0 until disconnectsJson.length()) {
                        disconnects += disconnectsJson.optLong(i)
                    }
                }
                readerHistoryPoints = points
                readerDisconnects = disconnects
            }
        }

        val mirroredSamples = mutableListOf<TrafficRatePoint>()
        val samplesJson = live.optJSONArray("samples")
        if (samplesJson != null) {
            for (i in 0 until samplesJson.length()) {
                val entry = samplesJson.optJSONArray(i) ?: continue
                mirroredSamples += TrafficRatePoint(
                    upRate = entry.optLong(0),
                    downRate = entry.optLong(1),
                )
            }
        }

        snapshot = TrafficSnapshot(
            running = live.optBoolean("running"),
            packedTotal = if (live.optInt("v") >= 2) live.optLong("packedTotal") else 0L,
            upRate = live.optLong("upRate"),
            downRate = live.optLong("downRate"),
            samples = mirroredSamples,
            historyPoints = if (noHistory) emptyList() else readerHistoryPoints,
            disconnectTimes = if (noHistory) emptyList() else readerDisconnects,
            todayUp = if (noHistory) 0L else live.optLong("todayUp"),
            todayDown = if (noHistory) 0L else live.optLong("todayDown"),
            todayConnectedSeconds = if (noHistory) {
                0L
            } else {
                live.optLong("todayConn")
            },
            sessionUpBytes = live.optLong("sessionUp"),
            sessionDownBytes = live.optLong("sessionDown"),
            stallCount = live.optInt("stallCount"),
        )
        return true
    }
}
