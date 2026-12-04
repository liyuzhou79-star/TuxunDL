package com.tuxundl.android.service.util

import com.tuxundl.android.common.log.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Cancel a service scope without blocking the calling (main) thread (#4).
 *
 * The old helper did runBlocking + job.join() in onDestroy,
 * which can ANR when cleanup (Clash.reset(), stopTun) stalls — and it was
 * called twice for ClashService (once directly, once via BaseService).
 *
 * This only issues the cancel and returns. A watchdog on an unrelated scope
 * (it must NOT be a child of the cancelled job, or joining that job would
 * wait for the watchdog itself) observes the shutdown for [timeoutMs] and
 * logs whether it finished; on timeout it only logs and lets destroy
 * proceed — a stuck coroutine cannot be force-killed anyway.
 */
fun CoroutineScope.cancelServiceJobs(timeoutMs: Long = 3000L) {
    val scopeJob = coroutineContext.job

    CoroutineScope(Dispatchers.Default).launch {
        try {
            withTimeout(timeoutMs) { scopeJob.join() }

            Log.d("Service jobs stopped within ${timeoutMs}ms")
        } catch (e: TimeoutCancellationException) {
            Log.w("Service jobs did not stop within ${timeoutMs}ms, proceeding with destroy")
        }
    }

    scopeJob.cancel()
}
