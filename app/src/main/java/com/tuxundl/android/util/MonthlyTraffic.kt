package com.tuxundl.android.util

import com.tuxundl.android.common.log.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** One month of forwarded traffic, in raw bytes. */
data class MonthlyTraffic(
    val month: String,
    val up: Long,
    val down: Long,
)

/**
 * Per-month forwarded traffic, kept in one small JSON file
 * (`filesDir/traffic-monthly.json`):
 * `{"month": "2026-12", "up": 123, "down": 456,
 *   "prevMonth": {"month": "2026-11", "up": 1, "down": 2}}`.
 *
 * This is what "how much traffic was used this month" is computed
 * from: this month's up+down. The daily file only keeps 14 days, so
 * it cannot answer "this month" for a month older than two weeks —
 * hence a separate monthly accumulator, in the same shape as
 * [DailyTrafficStore] (JSONObject + atomic tmp+rename write).
 *
 * Ownership mirrors the daily store exactly: only TrafficSampler's
 * writer process (the tunnel's :background process) feeds it, in
 * onDeltas() next to the daily add; the UI process only reads it.
 * Months roll over on the 1st (device-local timezone): the first
 * add() of a new month moves the finished month into [prevMonth].
 * Only the current month and the previous one are kept.
 *
 * Audit #200: [current] / [previous] roll over read-only against
 * today's month key, so a new month reads as zero (and the finished
 * month as previous) even before the next add() — load() alone used
 * to keep reporting the old month as current until traffic flowed.
 * [previous] only ever returns the month exactly before the current
 * calendar month, never an older month left in [prevMonth] after a
 * gap. A clock set forward and back does not zero anything: the
 * future month stays stored, its predecessor keeps collecting while
 * the clock is back, and [current] reports that predecessor.
 */
class MonthlyTrafficStore(private val file: File) {
    private var month: String = currentMonthKey()
    private var up: Long = 0L
    private var down: Long = 0L
    private var prevMonth: MonthlyTraffic? = null

    /**
     * Fresh instances per call (1.7.16): these used to be fields
     * declared AFTER the `month` initializer above, so
     * `currentMonthKey()` ran while they were still null and every
     * construction threw NPE — the 1.7.13 silent crash. Creating
     * them per call also respects SimpleDateFormat not being
     * thread-safe; same precedent as CrashLog.kt.
     */
    /** Key for the current month in the device's local timezone. */
    fun currentMonthKey(): String =
        SimpleDateFormat("yyyy-MM", Locale.US).format(Calendar.getInstance().time)

    /**
     * True once the file (or its .bak, audit #181) exists on disk
     * (seeded or written). A surviving backup means load() already
     * recovered real totals, so first-run seeding must not run.
     */
    fun exists(): Boolean =
        file.exists() || TrafficFileIo.backupFile(file).exists()

    /** Key for the local month containing [millis] (audit #177). */
    fun monthKeyAt(millis: Long): String =
        SimpleDateFormat("yyyy-MM", Locale.US).format(Date(millis))

    fun load() {
        month = currentMonthKey()
        up = 0L
        down = 0L
        prevMonth = null

        try {
            // Audit #181: quarantine a corrupt file and try the
            // .bak instead of zeroing then overwriting it.
            val root = TrafficFileIo.readWithRecovery(file) { candidate ->
                candidate.optString("month").isNotEmpty()
            } ?: return
            month = root.optString("month", currentMonthKey())
            up = root.optLong("up", 0L)
            down = root.optLong("down", 0L)
            val prev = root.optJSONObject("prevMonth")
            if (prev != null) {
                val candidate = MonthlyTraffic(
                    prev.optString("month", ""),
                    prev.optLong("up", 0L),
                    prev.optLong("down", 0L),
                )
                // A prevMonth that is not strictly before the stored
                // month is corrupt state, not a previous month.
                if (candidate.month.isNotEmpty() &&
                    candidate.month < month
                ) {
                    prevMonth = candidate
                }
            }
        } catch (e: Exception) {
            Log.w("Read monthly traffic failed: $e", e)
            month = currentMonthKey()
            up = 0L
            down = 0L
            prevMonth = null
        }
    }

    /**
     * Add bytes to the current month, rolling over first when the
     * calendar month has changed since the last write.
     */
    fun add(upBytes: Long, downBytes: Long) {
        addAt(currentMonthKey(), upBytes, downBytes)
    }

    /**
     * Add bytes to an explicit month (audit #177: a late tick is
     * split at the month boundary, so the pre-midnight share must
     * land in the old month even though "now" is already the new
     * one). Segments arrive oldest first: a newer key rolls the
     * current month into [prevMonth]; the previous month's key
     * adds into [prevMonth]; anything older than both is beyond
     * the two months kept and is dropped. The rolled month is kept
     * in [prevMonth] even across a gap (audit #200): [previous]
     * filters it out unless it is exactly last month, and keeping
     * it means a clock set forward past a month end and back again
     * resumes booking into the real month instead of zeroing it.
     */
    fun addAt(monthKey: String, upBytes: Long, downBytes: Long) {
        when {
            monthKey == month -> {
                up += upBytes
                down += downBytes
            }
            monthKey > month -> {
                prevMonth = MonthlyTraffic(month, up, down)
                month = monthKey
                up = upBytes
                down = downBytes
            }
            prevMonth?.month == monthKey -> {
                val prev = prevMonth!!
                prevMonth = MonthlyTraffic(
                    prev.month,
                    prev.up + upBytes,
                    prev.down + downBytes,
                )
            }
            prevMonth == null || monthKey > prevMonth!!.month -> {
                prevMonth = MonthlyTraffic(monthKey, upBytes, downBytes)
            }
            else -> Unit
        }
    }

    /**
     * This calendar month's totals so far, rolled over read-only
     * (audit #200): when the stored month is behind the calendar,
     * the new month reads as zero until the next add() rolls the
     * store for real; when the clock was set forward, booked, and
     * set back, the stored future month is kept aside and the month
     * the clock is actually in (held in [prevMonth]) is reported.
     * Nothing here mutates the store, so a reader can never roll
     * the writer's file state by looking at it.
     */
    fun current(): MonthlyTraffic {
        val now = currentMonthKey()
        return when {
            month == now -> MonthlyTraffic(month, up, down)
            prevMonth?.month == now -> prevMonth!!
            // Stored month is behind (new month, nothing booked
            // yet) or ahead with no record of the calendar month
            // (clock set back past both): either way this month
            // has no totals yet, and the stored ones stay put.
            else -> MonthlyTraffic(now, 0L, 0L)
        }
    }

    /**
     * Last calendar month's totals, or null when none were kept.
     * Only the month exactly before the current calendar month
     * qualifies (audit #200): after a gap of a month or more, the
     * older month still sitting in [prevMonth] must not pose as
     * "last month". Before the first add() of a new month, the
     * just-finished stored month is the previous one.
     */
    fun previous(): MonthlyTraffic? {
        val wanted = previousMonthKey(currentMonthKey()) ?: return null
        return when {
            month == wanted -> MonthlyTraffic(month, up, down)
            prevMonth?.month == wanted -> prevMonth
            else -> null
        }
    }

    /** Key of the month before [monthKey] ("yyyy-MM"), or null if malformed. */
    private fun previousMonthKey(monthKey: String): String? {
        val year = monthKey.substringBefore('-').toIntOrNull() ?: return null
        val monthOfYear = monthKey.substringAfter('-', "")
            .toIntOrNull() ?: return null
        if (monthOfYear !in 1..12) return null
        val index = year * 12 + (monthOfYear - 1) - 1
        return "%04d-%02d".format(index / 12, index % 12 + 1)
    }

    /**
     * First-run seed (1.7.6): when the monthly file does not exist
     * yet, add up the daily file's days that belong to the current
     * month and start from there. Honest limit, written into the
     * design card: the daily file only keeps 14 days, so days from
     * the 1st up to 14 days ago cannot be recovered — the seed is a
     * lower bound, not the full month. From next month on, the
     * monthly file itself is the full record.
     */
    fun seedFromDaily(daily: DailyTrafficStore): Boolean {
        if (file.exists()) return false
        val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        val today = dateFormat.format(cal.time)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        val firstDay = dateFormat.format(cal.time)
        var seededUp = 0L
        var seededDown = 0L
        for (day in daily.daysBetween(firstDay, today)) {
            seededUp += day.up
            seededDown += day.down
        }
        month = currentMonthKey()
        up = seededUp
        down = seededDown
        prevMonth = null
        return true
    }

    fun save() {
        try {
            val root = JSONObject()
                .put("month", month)
                .put("up", up)
                .put("down", down)
            val prev = prevMonth
            if (prev != null) {
                root.put(
                    "prevMonth",
                    JSONObject()
                        .put("month", prev.month)
                        .put("up", prev.up)
                        .put("down", prev.down),
                )
            }

            // Durable atomic replace (same as DailyTrafficStore
            // .save; audit #181): unique tmp + fd.sync() + .bak +
            // rename + directory sync, no truncating fallback.
            TrafficFileIo.writeAtomic(file, root.toString(), keepBackup = true)
        } catch (e: Exception) {
            Log.w("Write monthly traffic failed: $e", e)
        }
    }
}
