package com.tuxundl.android.service

import android.app.Service
import com.tuxundl.android.common.log.Log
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
    override fun onDestroy() {
        super.onDestroy()

        cancelServiceJobs()
    }
}
