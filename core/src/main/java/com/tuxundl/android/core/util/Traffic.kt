package com.tuxundl.android.core.util

import com.tuxundl.android.core.model.Traffic

fun Traffic.trafficUpload(): String {
    return trafficString(decodeTrafficHalf(this ushr 32))
}

fun Traffic.trafficDownload(): String {
    return trafficString(decodeTrafficHalf(this and 0xFFFFFFFF))
}

fun Traffic.trafficTotal(): String {
    val upload = decodeTrafficHalf(this ushr 32)
    val download = decodeTrafficHalf(this and 0xFFFFFFFF)

    return trafficString(upload + download)
}

private fun trafficString(bytes: Long): String {
    return when {
        bytes > 1024L * 1024 * 1024 ->
            String.format("%.2f GiB", bytes / (1024.0 * 1024 * 1024))
        bytes > 1024L * 1024 ->
            String.format("%.2f MiB", bytes / (1024.0 * 1024))
        bytes > 1024L ->
            String.format("%.2f KiB", bytes / 1024.0)
        else -> "$bytes Bytes"
    }
}

/**
 * Decode one half of the packed traffic value into bytes.
 *
 * 1.7.26 (audit #174): each half is the IEEE-754 float32 bits of
 * the byte count (see down_scale_traffic in bridge_helper.c).
 * Monotonic in the counter, unlike the old type-tagged scaling,
 * which decoded backwards past 1042 MiB. Display only — traffic
 * accounting differences the raw int64 counters instead.
 */
private fun decodeTrafficHalf(half: Long): Long =
    Float.fromBits(half.toInt()).toLong()
