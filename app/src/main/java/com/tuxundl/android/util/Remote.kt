package com.tuxundl.android.util

import android.os.DeadObjectException
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.remote.Remote
import com.tuxundl.android.service.remote.IClashManager
import com.tuxundl.android.service.remote.IProfileManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * #50: a dying :background process used to make these retry
 * forever with no backoff, so the caller spun indefinitely when
 * the service kept crashing. Three attempts total, 300/600 ms
 * backoff between them, then the [DeadObjectException] propagates
 * to the caller's existing error path.
 */
private const val REMOTE_MAX_ATTEMPTS = 3

suspend fun <T> withClash(
    context: CoroutineContext = Dispatchers.IO,
    block: suspend IClashManager.() -> T
): T {
    var attempt = 0
    while (true) {
        attempt++
        val remote = Remote.service.remote.get()
        val client = remote.clash()

        try {
            return withContext(context) { client.block() }
        } catch (e: DeadObjectException) {
            Log.w("Remote services panic (attempt $attempt/$REMOTE_MAX_ATTEMPTS)")

            Remote.service.remote.reset(remote)

            if (attempt >= REMOTE_MAX_ATTEMPTS) throw e

            delay(if (attempt == 1) 300 else 600)
        }
    }
}

suspend fun <T> withProfile(
    context: CoroutineContext = Dispatchers.IO,
    block: suspend IProfileManager.() -> T
): T {
    var attempt = 0
    while (true) {
        attempt++
        val remote = Remote.service.remote.get()
        val client = remote.profile()

        try {
            return withContext(context) { client.block() }
        } catch (e: DeadObjectException) {
            Log.w("Remote services panic (attempt $attempt/$REMOTE_MAX_ATTEMPTS)")

            Remote.service.remote.reset(remote)

            if (attempt >= REMOTE_MAX_ATTEMPTS) throw e

            delay(if (attempt == 1) 300 else 600)
        }
    }
}
