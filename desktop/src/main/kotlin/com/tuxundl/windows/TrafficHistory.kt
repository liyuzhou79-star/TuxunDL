package com.tuxundl.windows

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** One hour of traffic: the hour it starts (epoch seconds) and its totals. */
@Serializable
data class HourTraffic(
    val hour: Long,
    val down: Long = 0,
    val up: Long = 0,
)

/**
 * Rolling traffic history, persisted as JSON in the app data dir so
 * it survives restarts. The home page's poll loop adds each
 * interval's byte deltas here; hour buckets are kept for the last
 * 7 days so the home page can draw both a 24-hour view (hourly) and
 * a 7-day view (the same buckets summed per day). Hours when the app
 * was not running simply have no data.
 */
object TrafficHistory {

    private val json = Json { ignoreUnknownKeys = true }

    private val file: File
        get() = File(CoreBridge.workDir, "traffic-history.json")

    private var buckets: MutableMap<Long, HourTraffic>? = null

    /**
     * #91: throttled persistence bookkeeping. [lastWriteAtMillis] is
     * when the file was last written successfully (0 = never, so
     * the first add() after startup always writes);
     * [lastPersistedHour] is the hour bucket that write belonged
     * to, so crossing into a new hour bucket forces a write even
     * inside the throttle window. Both only advance on a
     * successful write, so a failed write is retried by the next
     * add() instead of being throttled away.
     */
    private var lastWriteAtMillis: Long = 0
    private var lastPersistedHour: Long? = null

    /**
     * #114: the current hour bucket starts at the local wall-clock
     * hour in the system time zone (truncate LocalDateTime to the
     * hour, then convert to epoch seconds), not at the UTC hour.
     * In whole-hour zones (e.g. UTC+8) this is identical to the old
     * UTC-aligned bucketing; in half/quarter-hour zones (UTC+5:30,
     * UTC+5:45, …) bucket boundaries and chart labels now line up
     * with local time instead of sitting at :30/:45 past.
     *
     * Old UTC-aligned buckets are NOT migrated. In a half-hour
     * zone last24Hours() looks buckets up by the new local
     * boundaries, so pre-upgrade buckets miss and read as 0 — at
     * most the 24-hour view is understated for the first day after
     * upgrading. todayTotals()/last7Days() group by each bucket's
     * local date, so old buckets still count there in full.
     *
     * DST edges: on the fall-back day the repeated local hour is
     * ambiguous and atZone resolves it to the earlier offset, so
     * both passes of that hour accumulate into one bucket (the
     * 24-hour view then shows that bucket doubled next to a 0 for
     * the second pass). On the spring-forward day the skipped
     * hour simply never gets a bucket.
     */
    private fun currentHour(): Long =
        LocalDateTime.now()
            .truncatedTo(ChronoUnit.HOURS)
            .atZone(ZoneId.systemDefault())
            .toEpochSecond()

    /** #61: go through CoreBridge.log so the line carries a timestamp. */
    private fun log(message: String) {
        CoreBridge.log(message)
    }

    /**
     * #55: write traffic-history.json atomically — write a temp file
     * in the same directory, then move it over the real file, so a
     * crash mid-write never leaves a half-written JSON behind (the
     * old writeText truncated first; one bad write used to wipe all
     * 7 days on the next load). Same approach as SettingsStore's
     * writeTextAtomic: falls back to a plain (non-atomic) move when
     * the filesystem does not support ATOMIC_MOVE. Returns whether
     * the file was actually replaced, so #91's throttle
     * bookkeeping only advances on a real write.
     */
    private fun writeTextAtomic(text: String): Boolean {
        CoreBridge.workDir.mkdirs()
        val tmp = File(CoreBridge.workDir, "traffic-history.json.tmp")
        tmp.writeText(text)
        val moved = runCatching {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }.recoverCatching {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        if (moved.isFailure) {
            log("traffic-history.json 原子写入失败：${moved.exceptionOrNull()?.message}")
        }
        return moved.isSuccess
    }

    /**
     * #91: write the in-memory buckets to disk now. Callers must
     * hold this object's monitor (every public entry point is
     * @Synchronized). Only a successful write advances the
     * throttle bookkeeping; a failure is logged and left for the
     * next add()/flush() to retry.
     */
    private fun persistLocked(map: Map<Long, HourTraffic>, hour: Long) {
        val written = runCatching {
            writeTextAtomic(json.encodeToString(map.values.sortedBy { it.hour }))
        }.onFailure {
            log("traffic-history.json 写入失败：${it.message}")
        }.getOrDefault(false)
        if (written) {
            lastWriteAtMillis = System.currentTimeMillis()
            lastPersistedHour = hour
        }
    }

    @Synchronized
    private fun load(): MutableMap<Long, HourTraffic> {
        buckets?.let { return it }
        val loaded = if (file.exists()) {
            runCatching {
                // #92: validate every entry instead of trusting the
                // file blindly — a hand-edited or half-corrupt (but
                // still parseable) history used to feed negative /
                // absurd / future buckets straight into the charts.
                // Dropped: non-positive hour, negative down/up, a
                // single bucket over 10 TB (down, up, or their sum;
                // ~22 Gbit/s sustained for an hour — beyond any real
                // link, so it can only be corruption), an hour more
                // than one hour in the future (one hour of tolerance
                // for clock skew / a bucket written just before a
                // clock correction), and an hour not aligned to a
                // bucket boundary. Duplicate hours keep the entry
                // with the larger down+up.
                //
                // Alignment is checked as hour % 900 == 0, not
                // "equals its local-hour truncation": bucket
                // boundaries depend on the time zone in effect when
                // the bucket was written, which load() cannot know.
                // Pre-#114 buckets are UTC-aligned (hour % 3600 == 0)
                // and new buckets are local-aligned (hour % 3600 is
                // 1800 in UTC+5:30, 900 in UTC+5:45); every modern
                // zone offset is a multiple of 15 minutes, so % 900
                // is the tightest check that accepts both old and
                // new buckets — and buckets written before a time
                // zone change — while still rejecting timestamps
                // that land mid-bucket. Checking local alignment
                // strictly would silently wipe all 7 days of old
                // buckets in half-hour zones on upgrade.
                val maxBucketBytes = 10L * 1024 * 1024 * 1024 * 1024
                val futureLimit = currentHour() + 3600
                val cleaned = mutableMapOf<Long, HourTraffic>()
                var dropped = 0
                for (entry in json.decodeFromString<List<HourTraffic>>(file.readText())) {
                    val invalid = entry.hour <= 0 ||
                        entry.down < 0 || entry.up < 0 ||
                        entry.down > maxBucketBytes || entry.up > maxBucketBytes ||
                        entry.down + entry.up > maxBucketBytes ||
                        entry.hour > futureLimit ||
                        entry.hour % 900 != 0L
                    if (invalid) {
                        dropped++
                        continue
                    }
                    val existing = cleaned[entry.hour]
                    if (existing == null) {
                        cleaned[entry.hour] = entry
                    } else {
                        dropped++
                        if (entry.down + entry.up > existing.down + existing.up) {
                            cleaned[entry.hour] = entry
                        }
                    }
                }
                if (dropped > 0) {
                    log("traffic-history.json 已丢弃 $dropped 条无效或重复的流量记录")
                }
                cleaned
            }.getOrElse { error ->
                // #55: a corrupt history file used to be silently
                // replaced by an empty map, and the next add() wrote
                // that empty map back over it — 7 days gone with no
                // trace. Keep the damaged file as a single .corrupt
                // copy (overwritten, never piling up) and log it, so
                // the reset is at least visible and recoverable.
                runCatching {
                    Files.move(
                        file.toPath(),
                        File(CoreBridge.workDir, "traffic-history.json.corrupt").toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                log(
                    "traffic-history.json 解析失败，流量历史已重置，" +
                        "损坏文件已保留为 traffic-history.json.corrupt：${error.message}",
                )
                mutableMapOf()
            }
        } else {
            mutableMapOf()
        }
        buckets = loaded
        return loaded
    }

    /**
     * Add one interval's bytes to the current hour bucket.
     *
     * #91: persistence is throttled — add() only updates the
     * in-memory bucket and writes the file at most once per
     * 15 seconds, plus once when crossing into a new hour bucket
     * (the poll loop used to rewrite the whole JSON every tick).
     * The honest cost: if the process is killed or crashes, up to
     * the last 15 seconds of traffic statistics are lost; normal
     * exits call flush() first and lose nothing. The read paths
     * (todayTotals/last24Hours/last7Days) serve from memory and
     * are unaffected by the throttle.
     */
    @Synchronized
    fun add(downDelta: Long, upDelta: Long) {
        if (downDelta <= 0 && upDelta <= 0) return
        val map = load()
        val hour = currentHour()
        val existing = map[hour] ?: HourTraffic(hour)
        map[hour] = existing.copy(
            down = existing.down + downDelta.coerceAtLeast(0),
            up = existing.up + upDelta.coerceAtLeast(0),
        )
        // Keep the last 7 days of hour buckets, the current hour
        // included — the 7-day chart sums these per day, so dropping
        // everything past 24 hours (the old behaviour) would leave
        // it nothing to draw. The cutoff steps in fixed 3600-second
        // increments of elapsed time, so across a DST transition the
        // retained window is 167 elapsed hours rather than exactly
        // 6 days 23 wall-clock hours; that one-hour wobble at the
        // far edge of the 7-day view is acceptable.
        val cutoff = hour - (7 * 24 - 1) * 3600
        map.keys.removeIf { it < cutoff }
        val now = System.currentTimeMillis()
        if (hour != lastPersistedHour || now - lastWriteAtMillis >= 15_000) {
            persistLocked(map, hour)
        }
    }

    /**
     * #91: force any throttled in-memory updates to disk. Exit
     * paths call this before terminating so a normal shutdown
     * loses no statistics. A no-op if nothing was ever loaded —
     * the file on disk is already the current state then.
     */
    @Synchronized
    fun flush() {
        val map = buckets ?: return
        persistLocked(map, currentHour())
    }

    /** Today's (download, upload) totals, summed from the buckets. */
    @Synchronized
    fun todayTotals(): Pair<Long, Long> {
        val today = LocalDate.now()
        var down = 0L
        var up = 0L
        for (bucket in load().values) {
            val day = Instant.ofEpochSecond(bucket.hour)
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
            if (day == today) {
                down += bucket.down
                up += bucket.up
            }
        }
        return down to up
    }

    /**
     * The last 24 hour buckets, oldest first, gaps zero-filled.
     * Steps back in fixed 3600-second increments from the current
     * local hour bucket; across a DST transition that yields one
     * repeated/skipped wall-clock label (see currentHour), which
     * is acceptable for a 24-hour overview.
     */
    @Synchronized
    fun last24Hours(): List<HourTraffic> {
        val map = load()
        val now = currentHour()
        return (0 until 24).map { index ->
            val hour = now - (23 - index) * 3600L
            map[hour] ?: HourTraffic(hour)
        }
    }

    /**
     * The last 7 days (today included), oldest first, as one bucket
     * per day: the day's hour buckets summed. Each entry's `hour`
     * holds the epoch second of that day's local midnight, which is
     * all the chart needs for its date labels.
     */
    @Synchronized
    fun last7Days(): List<HourTraffic> {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now()
        val byDay = load().values.groupBy { bucket ->
            Instant.ofEpochSecond(bucket.hour)
                .atZone(zone)
                .toLocalDate()
        }
        // 6 days ago first, today last: oldest first, like the
        // hourly view.
        return (6 downTo 0).map { daysAgo ->
            val day = today.minusDays(daysAgo.toLong())
            val buckets = byDay[day].orEmpty()
            HourTraffic(
                hour = day.atStartOfDay(zone).toEpochSecond(),
                down = buckets.sumOf { it.down },
                up = buckets.sumOf { it.up },
            )
        }
    }
}
