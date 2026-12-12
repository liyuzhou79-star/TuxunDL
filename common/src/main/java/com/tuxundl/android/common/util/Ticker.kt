package com.tuxundl.android.common.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Emits the current time immediately, then on every wall-clock
 * multiple of [period] (a 1-second ticker fires on whole seconds,
 * a 1-minute ticker on whole minutes), so a slow consumer shifts
 * at most one beat instead of accumulating drift. Beats missed
 * while the rendezvous send was blocked are skipped, not replayed.
 *
 * The channel is closed when the ticker ends for any reason, so a
 * consumer selecting on it in another scope wakes up instead of
 * hanging forever; cancellation of the owning scope is rethrown,
 * never swallowed.
 */
fun CoroutineScope.ticker(period: Long): Channel<Long> {
    require(period > 0) { "ticker period must be positive" }

    val channel = Channel<Long>(Channel.RENDEZVOUS)

    launch {
        try {
            while (isActive) {
                channel.send(System.currentTimeMillis())

                val now = System.currentTimeMillis()
                val nextBeat = (now / period + 1) * period

                delay(nextBeat - now)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (ignored: Exception) {
            // e.g. the consumer closed the channel: stop ticking.
        } finally {
            channel.close()
        }
    }

    return channel
}
