package com.tuxundl.android.ui

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.tuxundl.android.common.util.SplashTaskMarker

/**
 * Exists for exactly one callback: onTaskRemoved, which Android
 * only delivers to started services. When the user swipes the app
 * away from recents, this records the marker the entry animation
 * checks on the next entry, then stops itself so the process goes
 * back to being freely reclaimable. No foreground notification, no
 * wake lock, no periodic work, nothing else.
 * Design card: docs/design/splash-entry.md section six.
 */
class SplashTaskWatcherService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int = START_NOT_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        SplashTaskMarker.markTaskRemoved(this)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        /**
         * Start (or re-arm) the watcher. Called from MainActivity
         * while it is in the foreground, so background-start
         * restrictions do not apply; failures are ignored — the
         * :background services and the cold-start path still cover
         * the replay, just less certainly on some ROMs.
         */
        fun arm(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, SplashTaskWatcherService::class.java),
                )
            }
        }
    }
}
