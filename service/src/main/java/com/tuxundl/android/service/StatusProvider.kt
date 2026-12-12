package com.tuxundl.android.service

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.tuxundl.android.common.Global
import com.tuxundl.android.common.log.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

class StatusProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return when (method) {
            METHOD_CURRENT_PROFILE -> {
                return if (serviceRunning)
                    Bundle().apply {
                        putString("name", currentProfile)
                    }
                else
                    null
            }
            else -> super.call(method, arg, extras)
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw IllegalArgumentException("Stub!")
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        throw IllegalArgumentException("Stub!")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        throw IllegalArgumentException("Stub!")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw IllegalArgumentException("Stub!")
    }

    override fun getType(uri: Uri): String? {
        throw IllegalArgumentException("Stub!")
    }

    override fun onCreate(): Boolean {
        return true
    }

    companion object {
        const val METHOD_CURRENT_PROFILE = "currentProfile"

        private const val CLASH_SERVICE_RUNNING_FILE = "service_running.lock"

        // #35: written on the main thread, read from Binder/IO
        // threads — volatile for visibility.
        @Volatile
        var serviceRunning: Boolean = false
            set(value) {
                if (field == value)
                    return

                field = value

                if (!value)
                    currentProfile = null

                shouldStartClashOnBoot = value
            }

        // #35: marker-file IO runs on a dedicated single thread
        // (FIFO, so a quick stop/start cannot reorder create/delete),
        // never on the caller's (main) thread. The getter stays a
        // synchronous existence check for the boot receiver; a write
        // still in flight may not be visible to it yet.
        private val markerScope = CoroutineScope(
            Executors.newSingleThreadExecutor { r -> Thread(r, "status-marker").apply { isDaemon = true } }.asCoroutineDispatcher() +
                SupervisorJob() +
                CoroutineExceptionHandler { _, e ->
                    Log.e("StatusProvider marker IO failed: ${e.message}", e)
                }
        )

        var shouldStartClashOnBoot: Boolean
            get() = Global.application.filesDir.resolve(CLASH_SERVICE_RUNNING_FILE).exists()
            set(value) {
                markerScope.launch {
                    runCatching {
                        Global.application.filesDir.resolve(CLASH_SERVICE_RUNNING_FILE).apply {
                            if (value)
                                createNewFile()
                            else
                                delete()
                        }
                    }.onFailure {
                        Log.e("StatusProvider marker write failed: ${it.message}", it)
                    }
                }
            }

        @Volatile
        var currentProfile: String? = null
    }
}