package com.tuxundl.android.service

import android.app.Service
import android.content.Intent
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.common.util.SplashTaskMarker
import com.tuxundl.android.service.util.cancelServiceJobs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

// #18: supervisor + handler so an uncaught runtime error is logged
// instead of crashing the process.
abstract class BaseService : Service(), CoroutineScope by CoroutineScope(
    Dispatchers.Default + SupervisorJob() +
        CoroutineExceptionHandler { _, e ->
            Log.e("BaseService uncaught error: ${e.message}", e)
        }
) {
    // Entry-animation replay signal (docs/design/splash-entry.md
    // section six): the user swiped the task away. Only records a
    // marker; the VPN/core keep running exactly as before.
    override fun onTaskRemoved(rootIntent: Intent?) {
        SplashTaskMarker.markTaskRemoved(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        super.onDestroy()

        cancelServiceJobs()
    }
}
