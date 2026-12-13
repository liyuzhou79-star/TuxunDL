package com.tuxundl.android.util

import android.system.Os
import android.system.OsConstants
import com.tuxundl.android.common.log.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One day of forwarded traffic, in raw bytes. */
data class DailyTrafficDay(
    val date: String,
    val up: Long,
    val down: Long,
    /** Seconds spent connected that day (app open and tunnel running). */
    val connSeconds: Long = 0L,
)

/** One hour of forwarded traffic, in raw bytes. */
data class HourTrafficBucket(
    /** Epoch millis at the start of the hour. */
    val hourStartMillis: Long,
    val up: Long,
    val down: Long,
)

/**
 * Durable atomic JSON file writes shared by the traffic stores and
 * the sampler (audit #180/#181).
 *
 * Write path: unique tmp name (concurrent writers can no longer
 * truncate each other's tmp), write + fd.sync(), optional .bak copy
 * of the previous good file, rename over the target, then fsync the
 * directory so the rename itself survives power loss. A failed
 * rename deletes the tmp and keeps the old file — there is no
 * in-place truncating fallback, which used to be able to leave a
 * zero-length file if the process died mid-write.
 *
 * Read path for the daily/monthly stores: a file that does not
 * parse (or lacks every expected key) is quarantined to
 * `<name>.corrupt-<millis>` instead of being silently zeroed and
 * then overwritten by the next save, and the .bak copy is tried
 * before giving up. Only when neither copy parses does the store
 * start from zero — with the corrupt bytes preserved aside.
 */
internal object TrafficFileIo {
    fun backupFile(file: File): File =
        File(file.parentFile, file.name + ".bak")

    /**
     * .bak copy throttle (1.7.44 perf B1): the history/daily/
     * monthly ledgers still rewrite their main file durably
     * every 10 seconds, but copying the previous file to .bak
     * (a second full write + fsync) on every one of those
     * writes bought little — the backup only matters when the
     * main file is corrupt, and a backup up to a minute old
     * serves that exactly as well. At most one .bak copy per
     * file per minute; the first write in a process always
     * backs up. Keyed by absolute path, writer-process only in
     * practice.
     */
    private const val BACKUP_MIN_INTERVAL_MS = 60_000L
    private val lastBackupAt = ConcurrentHashMap<String, Long>()

    private fun backupDue(file: File): Boolean {
        val last = lastBackupAt[file.absolutePath] ?: return true
        return System.currentTimeMillis() - last >= BACKUP_MIN_INTERVAL_MS
    }

    /** True when [file] exists and parses as a JSON object [accept] likes. */
    private fun parses(file: File, accept: (JSONObject) -> Boolean): JSONObject? =
        try {
            if (!file.exists()) {
                null
            } else {
                JSONObject(file.readText()).takeIf(accept)
            }
        } catch (e: Exception) {
            null
        }

    /**
     * Load [file], quarantining a corrupt main file and falling
     * back to its .bak. Returns null only when no usable copy
     * exists (fresh install, or both copies corrupt — the corrupt
     * main file is still preserved under its .corrupt name).
     */
    fun readWithRecovery(
        file: File,
        accept: (JSONObject) -> Boolean,
    ): JSONObject? {
        parses(file, accept)?.let { return it }
        if (file.exists()) {
            // Present but unusable: isolate it before any save can
            // overwrite it with zeroes.
            val quarantine = File(
                file.parentFile,
                file.name + ".corrupt-" + System.currentTimeMillis() +
                    "-" + UUID.randomUUID().toString().take(8),
            )
            if (file.renameTo(quarantine)) {
                Log.w("Quarantined corrupt ${file.name} as ${quarantine.name}")
            } else {
                Log.w("Could not quarantine corrupt ${file.name}")
            }
        }
        val backup = backupFile(file)
        parses(backup, accept)?.let {
            Log.w("Recovered ${file.name} from backup")
            return it
        }
        return null
    }

    /** Parse [file] or, failing that, its .bak; never mutates disk. */
    fun readJsonOrBackup(file: File): JSONObject? =
        parses(file) { true } ?: parses(backupFile(file)) { true }

    /**
     * Atomically replace [file] with [text]. When [keepBackup] and
     * the current file is valid JSON, it is first copied to .bak
     * (a corrupt current file never overwrites a good backup),
     * throttled to once a minute per file (B1). When [durable]
     * is false the tmp file and directory are not fsynced —
     * tmp+rename still hides partial writes from readers; only
     * power-loss durability of that one replace is given up,
     * which is the right trade for the per-second live mirror
     * and wrong for the ledgers, so they keep the default.
     * Returns false — leaving the old file untouched — on failure.
     */
    fun writeAtomic(
        file: File,
        text: String,
        keepBackup: Boolean,
        durable: Boolean = true,
    ): Boolean {
        val dir = file.parentFile ?: return false
        dir.mkdirs()
        val tmp = File(
            dir,
            file.name + "." + UUID.randomUUID().toString() + ".tmp",
        )
        try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                if (durable) out.fd.sync()
            }
            if (keepBackup && backupDue(file) &&
                parses(file) { true } != null
            ) {
                val backupTmp = File(
                    dir,
                    file.name + ".bak." + UUID.randomUUID().toString() + ".tmp",
                )
                try {
                    FileOutputStream(backupTmp).use { out ->
                        out.write(file.readBytes())
                        out.flush()
                        out.fd.sync()
                    }
                    if (!backupTmp.renameTo(backupFile(file))) {
                        backupTmp.delete()
                    } else {
                        lastBackupAt[file.absolutePath] =
                            System.currentTimeMillis()
                    }
                } catch (e: Exception) {
                    backupTmp.delete()
                    Log.w("Backup of ${file.name} failed: $e")
                }
            }
            if (!tmp.renameTo(file)) {
                Log.w("Rename over ${file.name} failed; keeping old file")
                tmp.delete()
                return false
            }
            if (durable) syncDirectory(dir)
            return true
        } catch (e: Exception) {
            Log.w("Write ${file.name} failed: $e")
            tmp.delete()
            return false
        }
    }

    /** fsync a directory so a rename inside it survives power loss. */
    private fun syncDirectory(dir: File) {
        try {
            val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        } catch (e: Exception) {
            // Best effort: some filesystems refuse directory fsync.
            Log.w("Directory sync for ${dir.name} failed: $e")
        }
    }

    /** Delete [file] plus its backup, quarantines and stray tmps. */
    fun deleteWithSidecars(file: File) {
        file.delete()
        backupFile(file).delete()
        val dir = file.parentFile ?: return
        val prefix = file.name + "."
        dir.listFiles()?.forEach { candidate ->
            if (candidate.name.startsWith(prefix) &&
                (candidate.name.endsWith(".tmp") ||
                    candidate.name.contains(".corrupt-"))
            ) {
                candidate.delete()
            }
        }
    }
}

/**
 * Per-day forwarded traffic, kept in one small JSON file
 * (`filesDir/traffic-daily.json`):
 * `{"days": {"2026-11-17": {"up": 123, "down": 456, "conn": 60}},
 *   "lifetime": {"up": 1, "down": 2, "conn": 3},
 *   "hourly": {"492345": {"up": 1, "down": 2}}}`.
 *
 * TrafficSampler feeds the deltas for as long as the tunnel runs
 * (since 1.5.3; before that a ticker in MainActivity did, and only
 * while the home screen was alive). Since 1.6.1 the sampler lives
 * in the tunnel's own (:background) process, so traffic forwarded
 * while the UI process is dead reaches this file too; the UI
 * process only reads it. Writes are throttled by the sampler
 * (every 10 seconds and once when the tunnel stops, audit #179);
 * only the last 14 days and the last 48 hourly buckets are kept.
 * Lifetime totals never reset. Files written by older versions
 * (days only, no "conn"/"lifetime"/"hourly") load unchanged.
 */
class DailyTrafficStore(private val file: File) {
    /** date -> [up, down, connectedSeconds] */
    private val days = LinkedHashMap<String, LongArray>()

    /** epochHour -> [up, down] */
    private val hourly = LinkedHashMap<Long, LongArray>()

    /** [up, down, connectedSeconds], accumulated forever. */
    private val lifetime = longArrayOf(0L, 0L, 0L)

    /**
     * Fresh formatter per call (audit #201), like MonthlyTrafficStore:
     * a field formatter pins the timezone from construction time, so a
     * long-lived :background process kept booking days in the old zone
     * after a system timezone change while month keys already used the
     * new one. Per-call also respects SimpleDateFormat not being
     * thread-safe (todayKey is read from both the sampler loop and UI).
     */
    private fun dateFormat(): SimpleDateFormat =
        SimpleDateFormat("yyyy-MM-dd", Locale.US)

    /** Key for "today" in the device's local timezone. */
    fun todayKey(): String = dateFormat().format(Calendar.getInstance().time)

    /** Key for the local day containing [millis] (audit #177 splits). */
    fun dateKeyAt(millis: Long): String = dateFormat().format(Date(millis))

    fun load() {
        days.clear()
        hourly.clear()
        lifetime.fill(0L)

        try {
            // Audit #181: a corrupt file is quarantined and the
            // .bak tried, never zeroed-then-overwritten.
            val root = TrafficFileIo.readWithRecovery(file) { candidate ->
                candidate.has("days") || candidate.has("lifetime") ||
                    candidate.has("hourly")
            } ?: return

            val stored = root.optJSONObject("days")
            if (stored != null) {
                for (key in stored.keys()) {
                    val day = stored.optJSONObject(key) ?: continue
                    days[key] = longArrayOf(
                        day.optLong("up", 0L),
                        day.optLong("down", 0L),
                        day.optLong("conn", 0L),
                    )
                }
            }

            val life = root.optJSONObject("lifetime")
            if (life != null) {
                lifetime[0] = life.optLong("up", 0L)
                lifetime[1] = life.optLong("down", 0L)
                lifetime[2] = life.optLong("conn", 0L)
            }

            val hours = root.optJSONObject("hourly")
            if (hours != null) {
                for (key in hours.keys()) {
                    val hour = key.toLongOrNull() ?: continue
                    val bucket = hours.optJSONObject(key) ?: continue
                    hourly[hour] = longArrayOf(
                        bucket.optLong("up", 0L),
                        bucket.optLong("down", 0L),
                    )
                }
            }
        } catch (e: Exception) {
            Log.w("Read daily traffic failed: $e", e)
            days.clear()
            hourly.clear()
            lifetime.fill(0L)
        }
    }

    fun add(date: String, up: Long, down: Long) {
        val current = days.getOrPut(date) { longArrayOf(0L, 0L, 0L) }
        current[0] += up
        current[1] += down
        lifetime[0] += up
        lifetime[1] += down
    }

    /** Add [seconds] of connected time to [date] and to the lifetime total. */
    fun addConnected(date: String, seconds: Long) {
        val current = days.getOrPut(date) { longArrayOf(0L, 0L, 0L) }
        current[2] += seconds
        lifetime[2] += seconds
    }

    /** Add bytes to the bucket of [epochHour] (millis / 3_600_000). */
    fun addHourly(epochHour: Long, up: Long, down: Long) {
        val current = hourly.getOrPut(epochHour) { longArrayOf(0L, 0L) }
        current[0] += up
        current[1] += down
    }

    fun lifetimeUp(): Long = lifetime[0]
    fun lifetimeDown(): Long = lifetime[1]
    fun lifetimeConnectedSeconds(): Long = lifetime[2]

    fun today(date: String): DailyTrafficDay {
        val current = days[date]
        return DailyTrafficDay(
            date,
            current?.get(0) ?: 0L,
            current?.get(1) ?: 0L,
            current?.get(2) ?: 0L,
        )
    }

    /** Connected seconds recorded for [date]; 0 when the day has no data. */
    fun dayConnectedSeconds(date: String): Long = days[date]?.get(2) ?: 0L

    /**
     * Hourly buckets in [fromHour]..[toHour] (epoch hours, inclusive),
     * oldest first, one entry per hour — hours without data come back
     * as zero buckets so charts can render a continuous 24h window.
     */
    fun hourlyBuckets(fromHour: Long, toHour: Long): List<HourTrafficBucket> {
        if (toHour < fromHour) return emptyList()

        return (fromHour..toHour).map { hour ->
            val values = hourly[hour]
            HourTrafficBucket(
                hourStartMillis = hour * 3_600_000L,
                up = values?.get(0) ?: 0L,
                down = values?.get(1) ?: 0L,
            )
        }
    }

    /** Most recent [count] days before [today], newest first. */
    fun previousDays(count: Int, today: String): List<DailyTrafficDay> {
        return days.keys
            .filter { it < today }
            .sortedDescending()
            .take(count)
            .map { key ->
                val values = days[key]
                DailyTrafficDay(
                    key,
                    values?.get(0) ?: 0L,
                    values?.get(1) ?: 0L,
                    values?.get(2) ?: 0L,
                )
            }
    }

    /** Days with stored data in [start]..[end] (inclusive), oldest first. */
    fun daysBetween(start: String, end: String): List<DailyTrafficDay> {
        return days.keys
            .filter { it in start..end }
            .sorted()
            .map { key ->
                val values = days[key]
                DailyTrafficDay(
                    key,
                    values?.get(0) ?: 0L,
                    values?.get(1) ?: 0L,
                    values?.get(2) ?: 0L,
                )
            }
    }

    /**
     * Days of the week [weeksBack] weeks ago that have stored data,
     * oldest first. Weeks start on Monday; the current week ends today,
     * past weeks end on Sunday. Only days present in the file are
     * returned (the file keeps 14 days, so last week may be partial).
     */
    fun weekDays(todayKey: String, weeksBack: Int): List<DailyTrafficDay> {
        val format = dateFormat()
        val parsed = try {
            format.parse(todayKey)
        } catch (e: Exception) {
            null
        } ?: return emptyList()

        val cal = Calendar.getInstance()
        cal.time = parsed
        // Calendar.SUNDAY == 1 .. SATURDAY == 7; Monday is offset 0.
        val offsetToMonday = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7
        cal.add(Calendar.DAY_OF_YEAR, -offsetToMonday - weeksBack * 7)
        val start = format.format(cal.time)
        cal.add(Calendar.DAY_OF_YEAR, 6)
        var end = format.format(cal.time)
        if (end > todayKey) end = todayKey
        return daysBetween(start, end)
    }

    /**
     * The rolling window of the last [count] days ending today
     * (inclusive), oldest first. Only days present in the file are
     * returned, same as [weekDays] — the file keeps 14 days, so any
     * window up to that fits.
     */
    fun recentDays(todayKey: String, count: Int): List<DailyTrafficDay> {
        val format = dateFormat()
        val parsed = try {
            format.parse(todayKey)
        } catch (e: Exception) {
            null
        } ?: return emptyList()

        val cal = Calendar.getInstance()
        cal.time = parsed
        val end = format.format(cal.time)
        cal.add(Calendar.DAY_OF_YEAR, -(count - 1))
        val start = format.format(cal.time)
        return daysBetween(start, end)
    }

    fun save() {
        try {
            val stored = JSONObject()
            // Keep the file small: last 14 days only.
            for ((date, values) in days.entries.sortedBy { it.key }.takeLast(14)) {
                stored.put(
                    date,
                    JSONObject()
                        .put("up", values[0])
                        .put("down", values[1])
                        .put("conn", values[2]),
                )
            }

            // Hourly buckets: last 48 hours only.
            val currentHour = System.currentTimeMillis() / 3_600_000L
            val storedHours = JSONObject()
            for ((hour, values) in hourly.entries.sortedBy { it.key }) {
                if (hour < currentHour - 48) continue
                storedHours.put(
                    hour.toString(),
                    JSONObject().put("up", values[0]).put("down", values[1]),
                )
            }

            // Durable atomic replace (1.6.1; audit #181): unique
            // tmp + fd.sync() + .bak of the previous good file +
            // rename + directory sync, no truncating fallback.
            TrafficFileIo.writeAtomic(
                file,
                JSONObject()
                    .put("days", stored)
                    .put(
                        "lifetime",
                        JSONObject()
                            .put("up", lifetime[0])
                            .put("down", lifetime[1])
                            .put("conn", lifetime[2]),
                    )
                    .put("hourly", storedHours)
                    .toString(),
                keepBackup = true,
            )
        } catch (e: Exception) {
            Log.w("Write daily traffic failed: $e", e)
        }
    }
}
