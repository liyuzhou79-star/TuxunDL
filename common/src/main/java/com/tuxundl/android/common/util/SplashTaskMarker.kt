package com.tuxundl.android.common.util

import android.content.Context
import java.io.File

/**
 * Persistent "the user swiped the app away from recents" marker for
 * the entry animation (docs/design/splash-entry.md section six).
 *
 * Written synchronously from Service.onTaskRemoved — the only
 * signal used, no heuristics — and consumed (read + deleted) by the
 * next MainActivity creation. A plain file, not SharedPreferences:
 * writers live in both the main process and :background, and a file
 * has no cross-process cache to go stale. Every failure degrades to
 * "no marker", i.e. the animation simply does not replay; nothing
 * here ever kills a process or clears state.
 */
object SplashTaskMarker {
    private const val FILE_NAME = "splash_task_removed.marker"

    private fun file(context: Context): File =
        File(context.filesDir, FILE_NAME)

    /** Record a task removal. Safe to call from any process. */
    fun markTaskRemoved(context: Context) {
        runCatching {
            file(context).writeText(
                System.currentTimeMillis().toString(),
            )
        }
    }

    /**
     * True when a task removal was recorded since the last call;
     * the marker is deleted either way so it can only ever cause
     * one replay.
     */
    fun consumeTaskRemoved(context: Context): Boolean {
        return runCatching {
            val marker = file(context)
            val present = marker.exists()
            if (present) marker.delete()
            present
        }.getOrDefault(false)
    }
}
