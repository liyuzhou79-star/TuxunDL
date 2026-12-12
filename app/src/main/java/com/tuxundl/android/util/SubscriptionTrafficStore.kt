package com.tuxundl.android.util

import android.content.Context
import com.tuxundl.android.service.model.Profile
import com.tuxundl.android.service.store.ServiceStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.TimeZone
import java.util.UUID

/**
 * Per-subscription traffic snapshots for the traffic chart
 * (1.7.30). One JSON file per profile under
 * `filesDir/subscription-traffic/<uuid>.json`, holding an array of
 * `{d, u, dn, t}` points sorted by day: [Point.epochDay] in the
 * local time zone, the provider-reported cumulative upload /
 * download, and the subscription total at that moment.
 *
 * Snapshots are recorded from the profiles list fetch (no
 * background task): each fetch overwrites today's point with the
 * latest values, so a day's point is the last value seen that day.
 * Points older than [RETENTION_DAYS] days are pruned on write.
 *
 * Privacy: when "do not record traffic history"
 * ([ServiceStore.privacyNoTrafficHistory]) is on, [record] deletes
 * the whole directory and records nothing, and [mergePoints]
 * refuses to write — mirroring TrafficSampler's on-transition
 * clearing. Every entry point swallows failures: snapshot keeping
 * must never break the profiles screen or a backup restore.
 */
object SubscriptionTrafficStore {

    data class Point(
        val epochDay: Long,
        val upload: Long,
        val download: Long,
        val total: Long,
    )

    private const val DIR_NAME = "subscription-traffic"
    private const val RETENTION_DAYS = 400L
    private const val DAY_MS = 86_400_000L

    /**
     * Record today's point for every profile that reports traffic
     * data, prune old points, and delete snapshot files whose
     * profile is no longer in [profiles] (deleted elsewhere).
     * With no-traffic-history on, deletes all snapshots instead.
     */
    @Synchronized
    fun record(context: Context, profiles: List<Profile>) {
        runCatching {
            // If the privacy switch cannot be read, record nothing
            // (fail closed) but do not delete on a guess.
            val noHistory = runCatching {
                ServiceStore(context).privacyNoTrafficHistory
            }.getOrNull() ?: return
            if (noHistory) {
                clearAll(context)
                return
            }

            val dir = dir(context)
            val today = todayEpochDay()
            val known = profiles.map { it.uuid }.toSet()

            for (profile in profiles) {
                if (profile.total <= 0 &&
                    profile.upload + profile.download <= 0
                ) {
                    continue
                }
                val point = Point(
                    epochDay = today,
                    upload = profile.upload.coerceAtLeast(0),
                    download = profile.download.coerceAtLeast(0),
                    total = profile.total.coerceAtLeast(0),
                )
                val points = readPoints(fileFor(dir, profile.uuid))
                    .filter { it.epochDay != today }
                    .plus(point)
                writePoints(dir, profile.uuid, prune(points, today))
            }

            // Orphan cleanup: snapshot files for profiles that are
            // gone. Only uuid-named .json files are ours to delete.
            dir.listFiles()?.forEach { file ->
                if (!file.isFile || !file.name.endsWith(".json")) {
                    return@forEach
                }
                val uuid = runCatching {
                    UUID.fromString(file.nameWithoutExtension)
                }.getOrNull() ?: return@forEach
                if (uuid !in known) file.delete()
            }
        }
    }

    /** All points for [uuid], oldest first; empty when none/bad. */
    @Synchronized
    fun load(context: Context, uuid: UUID): List<Point> =
        runCatching {
            readPoints(fileFor(dir(context), uuid))
                .sortedBy { it.epochDay }
        }.getOrDefault(emptyList())

    /** Delete one profile's snapshots (profile deleted). */
    @Synchronized
    fun delete(context: Context, uuid: UUID) {
        runCatching { fileFor(dir(context), uuid).delete() }
    }

    /** Delete every snapshot (one-tap clear, privacy switch). */
    @Synchronized
    fun clearAll(context: Context) {
        runCatching { dir(context).deleteRecursively() }
    }

    /**
     * Merge restored [incoming] points into [uuid]'s snapshots by
     * day; on a same-day clash the point with the larger
     * upload+download wins. Refuses to write while
     * no-traffic-history is on.
     */
    @Synchronized
    fun mergePoints(
        context: Context,
        uuid: UUID,
        incoming: List<Point>,
    ) {
        runCatching {
            if (incoming.isEmpty()) return
            val noHistory = runCatching {
                ServiceStore(context).privacyNoTrafficHistory
            }.getOrNull() ?: return
            if (noHistory) return

            val dir = dir(context)
            val byDay = mutableMapOf<Long, Point>()
            for (point in readPoints(fileFor(dir, uuid)) + incoming) {
                if (point.epochDay <= 0) continue
                val clean = point.copy(
                    upload = point.upload.coerceAtLeast(0),
                    download = point.download.coerceAtLeast(0),
                    total = point.total.coerceAtLeast(0),
                )
                val existing = byDay[clean.epochDay]
                if (existing == null ||
                    clean.upload + clean.download >
                    existing.upload + existing.download
                ) {
                    byDay[clean.epochDay] = clean
                }
            }
            writePoints(
                dir,
                uuid,
                prune(byDay.values.toList(), todayEpochDay()),
            )
        }
    }

    private fun dir(context: Context): File =
        File(context.filesDir, DIR_NAME)

    private fun fileFor(dir: File, uuid: UUID): File =
        File(dir, "$uuid.json")

    /** Keep at most the last [RETENTION_DAYS] days incl. today. */
    private fun prune(points: List<Point>, today: Long): List<Point> =
        points
            .filter { it.epochDay > today - RETENTION_DAYS }
            .sortedBy { it.epochDay }

    /**
     * Days since 1970-01-01 for the local calendar date. Computed
     * by shifting the instant by the zone offset (java.time needs
     * API 26, minSdk is lower).
     */
    private fun todayEpochDay(): Long {
        val now = System.currentTimeMillis()
        val shifted = now + TimeZone.getDefault().getOffset(now)
        return if (shifted >= 0) {
            shifted / DAY_MS
        } else {
            -((-shifted + DAY_MS - 1) / DAY_MS)
        }
    }

    private fun readPoints(file: File): List<Point> {
        if (!file.isFile) return emptyList()
        val array = runCatching { JSONArray(file.readText()) }
            .getOrNull() ?: return emptyList()
        val points = mutableListOf<Point>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val point = runCatching {
                Point(
                    epochDay = item.getLong("d"),
                    upload = item.getLong("u"),
                    download = item.getLong("dn"),
                    total = item.getLong("t"),
                )
            }.getOrNull() ?: continue
            if (point.epochDay <= 0) continue
            points += point.copy(
                upload = point.upload.coerceAtLeast(0),
                download = point.download.coerceAtLeast(0),
                total = point.total.coerceAtLeast(0),
            )
        }
        return points
    }

    /** Atomic write: tmp file in the same dir, then rename. */
    private fun writePoints(dir: File, uuid: UUID, points: List<Point>) {
        dir.mkdirs()
        val array = JSONArray()
        for (point in points.sortedBy { it.epochDay }) {
            array.put(
                JSONObject()
                    .put("d", point.epochDay)
                    .put("u", point.upload)
                    .put("dn", point.download)
                    .put("t", point.total),
            )
        }
        val target = fileFor(dir, uuid)
        val tmp = File(dir, "$uuid.json.tmp")
        tmp.writeText(array.toString())
        if (!tmp.renameTo(target)) {
            // Some filesystems refuse to rename over an existing
            // file; drop the target and retry once.
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
            }
        }
    }
}
