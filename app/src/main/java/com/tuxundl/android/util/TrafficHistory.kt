package com.tuxundl.android.util

/**
 * Long-window traffic history (1.4.0): the home chart used to keep
 * only the last 120 one-second samples. The fullscreen chart needs
 * up to 2 hours, which at 1-second resolution would be 7,200 points;
 * instead the recorder tiers the data:
 *
 * - the most recent [FINE_SPAN_MS] (10 minutes) stays at the native
 *   per-tick resolution (~1 s per point);
 * - older data is folded into wall-clock [BUCKET_MS] (10 s) buckets
 *   whose byte counts are exact sums of the points they absorbed —
 *   only the time resolution drops, never the totals;
 * - everything older than [TOTAL_SPAN_MS] (2 hours) is dropped.
 *
 * Worst case that is ~600 fine points + ~660 buckets ≈ 1,300 small
 * objects (a few tens of KB of heap), bounded no matter how long the
 * session runs. Points are recorded by TrafficSampler while the
 * tunnel runs. When the sampler's process is frozen for a while
 * (app backgrounded, doze) the tunnel keeps forwarding and the
 * counters keep accumulating; on the next tick the sampler spreads
 * the accumulated bytes evenly over the missed seconds as ordinary
 * 1-second points, so a frozen span reads as a flat plateau at the
 * true average rate — not a hole, and not one fabricated spike.
 */
data class TrafficPoint(
    /** Wall-clock start of this point's window. */
    val startMillis: Long,
    /** Nominal window length: ~1 s for fine points, 10 s for buckets. */
    val windowMillis: Long,
    /** Time actually sampled inside the window (<= [windowMillis]). */
    val coveredMillis: Long,
    val upBytes: Long,
    val downBytes: Long,
) {
    val endMillis: Long get() = startMillis + windowMillis

    /** Mean upload rate over the sampled time, bytes/s. */
    val upRate: Long
        get() = if (coveredMillis > 0L) upBytes * 1000L / coveredMillis else 0L

    /** Mean download rate over the sampled time, bytes/s. */
    val downRate: Long
        get() = if (coveredMillis > 0L) downBytes * 1000L / coveredMillis else 0L
}

class TrafficHistoryRecorder {
    private val fine = ArrayDeque<TrafficPoint>()
    private val coarse = ArrayDeque<TrafficPoint>()
    private val disconnects = mutableListOf<Long>()

    /** Append one tick of traffic; [startMillis] is the tick's wall-clock start. */
    fun record(startMillis: Long, durationMillis: Long, upBytes: Long, downBytes: Long) {
        if (durationMillis <= 0L) return

        fine.addLast(
            TrafficPoint(
                startMillis = startMillis,
                windowMillis = durationMillis,
                coveredMillis = durationMillis,
                upBytes = upBytes,
                downBytes = downBytes,
            ),
        )

        // Age points out of the fine tier into 10 s buckets.
        val fineCutoff = startMillis - FINE_SPAN_MS
        while (true) {
            val first = fine.firstOrNull() ?: break
            if (first.startMillis >= fineCutoff) break
            fine.removeFirst()
            foldIntoCoarse(first)
        }

        // Drop buckets that fell out of the 2-hour window.
        val totalCutoff = startMillis - TOTAL_SPAN_MS
        while (coarse.firstOrNull()?.let { it.startMillis < totalCutoff } == true) {
            coarse.removeFirst()
        }
    }

    private fun foldIntoCoarse(point: TrafficPoint) {
        val bucketStart = point.startMillis / BUCKET_MS * BUCKET_MS
        val last = coarse.lastOrNull()

        if (last != null && last.startMillis == bucketStart) {
            coarse.removeLast()
            coarse.addLast(
                last.copy(
                    coveredMillis = last.coveredMillis + point.coveredMillis,
                    upBytes = last.upBytes + point.upBytes,
                    downBytes = last.downBytes + point.downBytes,
                ),
            )
        } else {
            coarse.addLast(
                TrafficPoint(
                    startMillis = bucketStart,
                    windowMillis = BUCKET_MS,
                    coveredMillis = point.coveredMillis,
                    upBytes = point.upBytes,
                    downBytes = point.downBytes,
                ),
            )
        }
    }

    /**
     * Note a moment where the tunnel effectively dropped (the core's
     * cumulative counters reset — a restart / reconnect). Two marks
     * closer than 2 s collapse into one.
     */
    fun recordDisconnect(atMillis: Long) {
        if (disconnects.lastOrNull()?.let { atMillis - it < 2_000L } == true) return
        disconnects += atMillis
        while (disconnects.size > MAX_DISCONNECTS) disconnects.removeAt(0)
    }

    /**
     * Rebuild the tiers from previously persisted points (1.6.1:
     * the sampler's writer process restores its session after a
     * restart from the shared history file). Points arrive oldest
     * first, already tiered — wide windows go back to the coarse
     * tier, narrow ones to the fine tier; anything that fell out of
     * the total span in the meantime is dropped.
     */
    fun restore(points: List<TrafficPoint>, disconnectTimes: List<Long>) {
        clear()

        val cutoff = (points.lastOrNull()?.startMillis ?: return) - TOTAL_SPAN_MS
        for (point in points) {
            if (point.startMillis < cutoff) continue
            if (point.windowMillis >= BUCKET_MS) {
                coarse.addLast(point)
            } else {
                fine.addLast(point)
            }
        }

        disconnects += disconnectTimes.takeLast(MAX_DISCONNECTS)
    }

    /** All retained points, oldest first (coarse buckets, then fine points). */
    fun points(): List<TrafficPoint> = coarse + fine

    /** Recorded disconnect instants, oldest first. */
    fun disconnects(): List<Long> = disconnects.toList()

    fun clear() {
        fine.clear()
        coarse.clear()
        disconnects.clear()
    }

    companion object {
        const val FINE_SPAN_MS = 600_000L
        const val BUCKET_MS = 10_000L
        const val TOTAL_SPAN_MS = 7_200_000L
        const val MAX_DISCONNECTS = 128
    }
}

/** A stretch of connection trouble derived from the delay probes. */
enum class HealthKind {
    /** Probes failed outright: the node was unreachable. */
    Outage,

    /** Probes answered but slowly (or single scattered failures). */
    Poor,

    /**
     * A 60-second slice whose probes are jittery / partly failing
     * (1.7.8, item 6): the same verdict [summarizeQuality] gives
     * the whole window on the advanced panel, only over 4 probes
     * instead of the full list.
     */
    Unstable,
}

data class HealthSegment(
    val startMillis: Long,
    val endMillis: Long,
    val kind: HealthKind,
)

/**
 * Derive outage / poor / unstable segments from the 15-second delay probes.
 *
 * Thresholds (kept in line with the rest of the app):
 * - a probe with delayMs < 0 failed (timeout / error);
 * - a probe slower than [POOR_DELAY_MS] (300 ms — the same boundary
 *   the node list paints red) counts as "bad";
 * - an **outage** is a run of at least [MIN_RUN] consecutive failed
 *   probes (~30 s of unreachability);
 * - a **poor** stretch is a run of at least [MIN_RUN] consecutive bad
 *   probes that is not an outage (slow answers, or an isolated failed
 *   probe among slow ones);
 * - an **unstable** stretch is a run of sliding 60-second windows
 *   (4 consecutive probes) whose [summarizeQuality] verdict is
 *   Unstable — the same failRate / jitter thresholds the advanced
 *   panel uses for the whole window, only over a slice. Probes
 *   already inside an outage or poor segment do not take part.
 *
 * Single-probe blips never form a segment — the analysis would
 * rather under-report than cry wolf. Segment ends extend to the
 * first healthy probe after the run (or to [nowMillis] when the run
 * is still going); unstable segment ends extend 15 s past the
 * window's last probe, up to the next probe.
 *
 * Audit #203: adjacency alone is not continuity. Probes more than
 * [MAX_PROBE_GAP_MS] apart (process frozen, tunnel down, probes
 * skipped) break runs and windows instead of being stitched into a
 * segment spanning the silent gap, and a run's end never extends
 * across such a gap.
 */
fun analyzeHealth(probes: List<DelaySample>, nowMillis: Long): List<HealthSegment> {
    if (probes.size < MIN_RUN) return emptyList()

    val sorted = probes.sortedBy { it.atMillis }
    val segments = mutableListOf<HealthSegment>()
    val inOutage = BooleanArray(sorted.size)
    val inPoor = BooleanArray(sorted.size)

    // Two probes belong to the same stretch only when they are at
    // most about two probe periods apart (audit #203).
    fun contiguous(index: Int): Boolean =
        sorted[index + 1].atMillis - sorted[index].atMillis in
            0..MAX_PROBE_GAP_MS

    fun runEnd(runLast: Int): Long =
        if (runLast + 1 < sorted.size && contiguous(runLast)) {
            sorted[runLast + 1].atMillis
        } else if (runLast + 1 < sorted.size) {
            // The next probe is across a silent gap: this run only
            // speaks for one probe period past its last probe.
            sorted[runLast].atMillis + PROBE_INTERVAL_MS
        } else if (nowMillis - sorted[runLast].atMillis >
            MAX_PROBE_GAP_MS
        ) {
            // No probe for a long while: the run is not known to
            // still be going, so it ends one period after its last
            // probe instead of stretching to now.
            sorted[runLast].atMillis + PROBE_INTERVAL_MS
        } else {
            maxOf(nowMillis, sorted[runLast].atMillis)
        }

    // Pass 1: outage runs (all probes failed).
    var i = 0
    while (i < sorted.size) {
        if (sorted[i].delayMs >= 0) {
            i++
            continue
        }
        var j = i
        while (j + 1 < sorted.size && sorted[j + 1].delayMs < 0 &&
            contiguous(j)
        ) {
            j++
        }
        if (j - i + 1 >= MIN_RUN) {
            segments += HealthSegment(sorted[i].atMillis, runEnd(j), HealthKind.Outage)
            for (k in i..j) inOutage[k] = true
        }
        i = j + 1
    }

    // Pass 2: poor runs (bad probes outside outage runs).
    fun isBad(index: Int): Boolean =
        !inOutage[index] && (sorted[index].delayMs < 0 || sorted[index].delayMs > POOR_DELAY_MS)

    i = 0
    while (i < sorted.size) {
        if (!isBad(i)) {
            i++
            continue
        }
        var j = i
        while (j + 1 < sorted.size && isBad(j + 1) && contiguous(j)) j++
        if (j - i + 1 >= MIN_RUN) {
            segments += HealthSegment(sorted[i].atMillis, runEnd(j), HealthKind.Poor)
            for (k in i..j) inPoor[k] = true
        }
        i = j + 1
    }

    // Pass 3: unstable windows (1.7.8, item 6) — every run of 4
    // consecutive probes (60 s) judged by the same summarizeQuality
    // the advanced panel uses for the whole window. A probe already
    // inside an outage or poor segment does not take part, exactly
    // like the poor pass skips outage probes above.
    val unstableRaw = mutableListOf<HealthSegment>()
    var w = 0
    while (w + UNSTABLE_WINDOW_PROBES <= sorted.size) {
        val window = sorted.subList(w, w + UNSTABLE_WINDOW_PROBES)
        val clean = (w until w + UNSTABLE_WINDOW_PROBES).none { k ->
            inOutage[k] || inPoor[k]
        } && (w until w + UNSTABLE_WINDOW_PROBES - 1).all { k ->
            contiguous(k)
        }
        if (clean &&
            summarizeQuality(window).rating == QualityRating.Unstable
        ) {
            unstableRaw += HealthSegment(
                startMillis = window.first().atMillis,
                // The window's last probe speaks for the 15 s until
                // the next probe would arrive.
                endMillis = window.last().atMillis + PROBE_INTERVAL_MS,
                kind = HealthKind.Unstable,
            )
        }
        w++
    }
    // Sliding windows overlap by construction — merge every run of
    // them into one stretch.
    unstableRaw.sortBy { it.startMillis }
    var merged: HealthSegment? = null
    for (segment in unstableRaw) {
        val current = merged
        if (current == null) {
            merged = segment
        } else if (segment.startMillis <= current.endMillis) {
            merged = current.copy(
                endMillis = maxOf(current.endMillis, segment.endMillis),
            )
        } else {
            segments += current
            merged = segment
        }
    }
    if (merged != null) segments += merged

    return segments.sortedBy { it.startMillis }
}

/** Connection state at one moment, from the probes and segments. */
enum class ConnectionState {
    Ok,
    Poor,
    Outage,

    /** Inside an unstable (jittery) stretch. */
    Unstable,

    /** No probe near the moment (gap in sampling, or too long ago). */
    NoData,
}

/**
 * What the connection looked like at [atMillis]: inside an outage
 * segment it was down; inside a poor segment it was struggling;
 * inside an unstable segment it was jittery; otherwise the nearest
 * probe within [PROBE_WINDOW_MS] speaks for it (a lone failed probe
 * reads as poor, a successful one as OK with its delay). Priority
 * is Outage > Poor > Unstable, so overlapping segment ends resolve
 * to the worse state. Returns the state and the probe delay when known.
 */
fun connectionStateAt(
    atMillis: Long,
    probes: List<DelaySample>,
    segments: List<HealthSegment>,
): Pair<ConnectionState, Int?> {
    // Priority order, not segment order: an unstable window can
    // start on the very probe a poor segment ends on, so the first
    // containing segment is not necessarily the worst one.
    for (kind in listOf(HealthKind.Outage, HealthKind.Poor, HealthKind.Unstable)) {
        for (segment in segments) {
            if (segment.kind != kind) continue
            if (atMillis in segment.startMillis..segment.endMillis) {
                return when (segment.kind) {
                    HealthKind.Outage -> ConnectionState.Outage to null
                    HealthKind.Poor -> ConnectionState.Poor to
                        nearestProbe(atMillis, probes)?.delayMs?.takeIf { it >= 0 }
                    HealthKind.Unstable -> ConnectionState.Unstable to
                        nearestProbe(atMillis, probes)?.delayMs?.takeIf { it >= 0 }
                }
            }
        }
    }

    val probe = nearestProbe(atMillis, probes) ?: return ConnectionState.NoData to null
    if (kotlin.math.abs(probe.atMillis - atMillis) > PROBE_WINDOW_MS) {
        return ConnectionState.NoData to null
    }
    return if (probe.delayMs >= 0) {
        ConnectionState.Ok to probe.delayMs
    } else {
        ConnectionState.Poor to null
    }
}

private fun nearestProbe(atMillis: Long, probes: List<DelaySample>): DelaySample? =
    probes.minByOrNull { kotlin.math.abs(it.atMillis - atMillis) }

/** Mean delay of successful probes inside [fromMillis, toMillis]; null when none. */
fun averageDelayIn(probes: List<DelaySample>, fromMillis: Long, toMillis: Long): Int? {
    val hits = probes.filter { it.atMillis in fromMillis..toMillis && it.delayMs >= 0 }
    if (hits.isEmpty()) return null
    return hits.sumOf { it.delayMs } / hits.size
}

const val POOR_DELAY_MS = 300
const val MIN_RUN = 2
const val PROBE_WINDOW_MS = 20_000L

/** Probes per unstable sliding window (1.7.8, item 6): 4 × 15 s = 60 s. */
const val UNSTABLE_WINDOW_PROBES = 4

/** Gap between two delay probes, ms (1.7.8, item 6). */
const val PROBE_INTERVAL_MS = 15_000L

/**
 * Widest gap between neighbouring probes that still counts as one
 * continuous stretch (audit #203): about two probe periods, which
 * absorbs a slow probe or one skipped launch but breaks across a
 * freeze / tunnel-down silence.
 */
const val MAX_PROBE_GAP_MS = 2 * PROBE_INTERVAL_MS
