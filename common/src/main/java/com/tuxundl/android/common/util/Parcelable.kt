package com.tuxundl.android.common.util

import android.os.Binder
import android.os.Parcel
import android.os.Parcelable

/**
 * #237: the slice protocol is only ever used between this app's
 * own processes (ProxyGroup/ProviderList), but neither side
 * validated the numbers it read: a negative or oversized
 * offset/chunk/total could index out of bounds, spin forever
 * (offset never advancing), OOM on ArrayList(total), or —
 * worst — silently return a truncated list the caller then
 * treats as complete. The server now clamps offset/chunk into
 * the legal range, and the client validates total and every
 * chunk size, throwing on anything malformed instead of
 * returning a partial result.
 */
private class SliceParcelableListBpBinder(val list: List<Parcelable>, val flags: Int) : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, tFlags: Int): Boolean {
        when (code) {
            TRANSACTION_GET_ITEMS -> {
                reply ?: return false

                val offset = data.readInt().coerceIn(0, list.size)
                val chunk = data.readInt().coerceIn(0, list.size - offset)

                val end = offset + chunk

                reply.writeInt(end - offset)

                for (i in offset until end) {
                    list[i].writeToParcel(reply, flags)
                }

                return true
            }
        }

        return super.onTransact(code, data, reply, tFlags)
    }

    companion object {
        const val TRANSACTION_GET_ITEMS = 10
    }
}

fun <T : Parcelable> List<T>.writeToParcelSlice(parcel: Parcel, flags: Int) {
    val bp = SliceParcelableListBpBinder(this, flags)

    parcel.writeInt(size)
    parcel.writeStrongBinder(bp)
}

/** Sanity ceiling for a sliced list; real proxy/provider lists are far below it. */
private const val MAX_SLICE_TOTAL = 1_000_000

fun <T : Parcelable> Parcelable.Creator<T>.createListFromParcelSlice(
    parcel: Parcel,
    flags: Int,
    chunk: Int,
): List<T> {
    require(chunk > 0) { "slice chunk must be positive, was $chunk" }

    val total = parcel.readInt()
    require(total in 0..MAX_SLICE_TOTAL) { "slice total out of range: $total" }

    val remote = parcel.readStrongBinder()
    if (remote == null) {
        if (total == 0) return emptyList()

        throw IllegalStateException("slice of $total items has no binder")
    }

    val result = ArrayList<T>(total)

    var offset = 0

    while (offset < total) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()

        try {
            data.writeInt(offset)
            data.writeInt(chunk)

            if (!remote.transact(
                    SliceParcelableListBpBinder.TRANSACTION_GET_ITEMS,
                    data,
                    reply,
                    flags
                )
            ) {
                throw IllegalStateException(
                    "slice transact refused at offset $offset of $total"
                )
            }

            val size = reply.readInt()

            // A legal chunk advances offset by 1..chunk and never
            // past total. Zero/negative/oversized means the other
            // side is malformed: fail loudly rather than loop
            // forever or hand back a silently truncated list.
            if (size !in 1..minOf(chunk, total - offset)) {
                throw IllegalStateException(
                    "malformed slice chunk size $size at offset $offset of $total"
                )
            }

            repeat(size) {
                result.add(createFromParcel(reply))
            }

            offset += size
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    return result
}
