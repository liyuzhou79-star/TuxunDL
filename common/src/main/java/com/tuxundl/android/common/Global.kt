package com.tuxundl.android.common

import android.app.Application
import com.tuxundl.android.common.log.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Process-wide background scope (#18). SupervisorJob keeps one
 * failing child from cancelling its siblings, and the handler
 * logs anything uncaught instead of letting it crash the process
 * (which could silently close the kill-switch blackhole).
 */
object Global : CoroutineScope by CoroutineScope(
    Dispatchers.IO + SupervisorJob() +
        CoroutineExceptionHandler { _, e ->
            Log.e("Global scope uncaught error: ${e.message}", e)
        }
) {
    val application: Application
        get() = application_

    private lateinit var application_: Application

    fun init(application: Application) {
        this.application_ = application
    }

    fun destroy() {
        cancel()
    }
}
