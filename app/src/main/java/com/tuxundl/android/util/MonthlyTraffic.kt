package com.tuxundl.android.util

import com.tuxundl.android.common.log.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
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
 * This is what the home free-user bar's "how much traffic is left
 * this month" is computed from (1.7.6, design card
 * docs/design/free-user-bar-1.7.6.md §4): 800 GiB minus this
 * month's up+down. The daily file only keeps 14 days, so it cannot
 * answer "this month" for a month older than two weeks — hence a
 * separate monthly accumulator, in the same shape as
 * [DailyTrafficStore] (JSONObject + atomic tmp+rename write).
 *
 * Ownership mirrors the daily store exactly: only TrafficSampler's
 * writer process (the tunnel's :background process) feeds it, in
 * onDeltas() next to the daily add; the UI process only reads it.
 * Months roll over on the 1st (device-local timezone): the first
 * add() of a new month moves the finished month into [prevMonth].
 * Only the current month and the previous one are kept.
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

    /** True once the file exists on disk (seeded or written). */
    fun exists(): Boolean = file.exists()

    fun load() {
        month = currentMonthKey()
        up = 0L
        down = 0L
        prevMonth = null
        if (!file.exists()) return

        try {
            val root = JSONObject(file.readText())
            month = root.optString("month", currentMonthKey())
            up = root.optLong("up", 0L)
            down = root.optLong("down", 0L)
            val prev = root.optJSONObject("prevMonth")
            if (prev != null) {
                prevMonth = MonthlyTraffic(
                    prev.optString("month", ""),
                    prev.optLong("up", 0L),
                    prev.optLong("down", 0L),
                )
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
        val now = currentMonthKey()
        if (now != month) {
            prevMonth = MonthlyTraffic(month, up, down)
            month = now
            up = 0L
            down = 0L
        }
        up += upBytes
        down += downBytes
    }

    /** This month's totals so far. */
    fun current(): MonthlyTraffic = MonthlyTraffic(month, up, down)

    /** Last month's totals, if the file has seen a rollover. */
    fun previous(): MonthlyTraffic? = prevMonth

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

            file.parentFile?.mkdirs()
            // Atomic replace (same as DailyTrafficStore.save): the UI
            // process reads this file while the sampler's process
            // writes it — a tmp file + rename means a reader never
            // sees a half-written page.
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w("Write monthly traffic failed: $e", e)
        }
    }
}
