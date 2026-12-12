package com.tuxundl.android.util

import android.content.Context
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.log.CrashLog
import java.io.File

/**
 * One-tap record clearing + log retention (1.7.24, More Privacy
 * "clear traces" group). The UI picks categories; everything that
 * touches files lives here so the screen stays dumb.
 *
 * What clearing never does: it does not stop the proxy, and it does
 * not touch `traffic-live.json` (the current session's live state,
 * not history).
 *
 * Per-category notes:
 *  - [ClearCategory.Logs]: every file under `cacheDir/logs` is
 *    deleted. The log writer may hold the current file open;
 *    LogcatWriter notices the missing file on its next message and
 *    reopens, so new logs keep landing after a clear.
 *  - [ClearCategory.CrashRecords]: [CrashLog.clear].
 *  - [ClearCategory.Traffic]: the four recorded-history files
 *    (history/daily/monthly/delay) via
 *    [TrafficSampler.clearTrafficHistory], which also leaves the
 *    writer process a clear request so its in-memory history is
 *    zeroed on its next tick instead of being written back.
 *  - [ClearCategory.SavedConnections]: the saved-connections file.
 *    SavedConnectionStore reloads when the file changed under it, so
 *    a later save cannot resurrect the cleared list.
 */
object PrivacyCleanup {

    enum class ClearCategory {
        Logs,
        CrashRecords,
        Traffic,
        SavedConnections,
    }

    /**
     * Clear every category in [categories]. Safe to call from the UI
     * process while the tunnel runs. Returns how many categories
     * were cleared (for the result snackbar).
     */
    fun clear(context: Context, categories: Set<ClearCategory>): Int {
        var cleared = 0
        for (category in categories) {
            runCatching {
                when (category) {
                    ClearCategory.Logs -> clearLogs(context)
                    ClearCategory.CrashRecords -> clearCrashRecords(context)
                    ClearCategory.Traffic -> clearTraffic(context)
                    ClearCategory.SavedConnections -> clearSavedConnections(context)
                }
            }.onSuccess {
                cleared++
            }.onFailure { error ->
                Log.w("PrivacyCleanup clear $category failed: $error", error)
            }
        }
        return cleared
    }

    /** Delete every log file under `cacheDir/logs`; returns the count. */
    fun clearLogs(context: Context): Int {
        val dir = context.logsDir
        var deleted = 0
        dir.listFiles()?.forEach { file ->
            if (file.deleteRecursively()) deleted++
        }
        return deleted
    }

    /** Delete every crash record (existing [CrashLog.clear]). */
    fun clearCrashRecords(context: Context) {
        CrashLog.clear(context)
    }

    /**
     * Delete the four traffic-history files and ask the sampler's
     * writer process to zero its in-memory history (see
     * [TrafficSampler.clearTrafficHistory]).
     */
    fun clearTraffic(context: Context) {
        TrafficSampler.clearTrafficHistory(context)
    }

    /** Delete the saved-connections file; true when a file went away. */
    fun clearSavedConnections(context: Context): Boolean =
        File(context.filesDir, SAVED_CONNECTIONS_FILE).delete()

    /**
     * Log retention sweep (1.7.24): delete log files older than
     * `privacy_log_retention_days` (0 = off, default 30), and crash
     * records of the same age except the newest one, which is always
     * kept. Called once per app start from MainApplication (UI
     * process), throttled to at most one real check per day; the
     * last-check stamp lives in its own private preferences file
     * ([RETENTION_PREFS]) because it is bookkeeping, not a setting.
     *
     * Synchronous file IO — call it off the main thread.
     */
    fun runRetentionCleanupIfDue(context: Context) {
        val days = runCatching { UiStore(context).privacyLogRetentionDays }
            .getOrDefault(0)
        if (days <= 0) return

        val prefs = context.getSharedPreferences(RETENTION_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastCheck = prefs.getLong(KEY_LAST_RETENTION_CHECK, 0L)
        if (now - lastCheck in 0 until RETENTION_CHECK_INTERVAL_MS) return
        prefs.edit().putLong(KEY_LAST_RETENTION_CHECK, now).apply()

        val cutoff = now - days.toLong() * DAY_MS

        runCatching {
            context.logsDir.listFiles()?.forEach { file ->
                if (file.lastModified() < cutoff) file.deleteRecursively()
            }
        }.onFailure { error ->
            Log.w("PrivacyCleanup log retention failed: $error", error)
        }

        runCatching {
            val crashDir = File(context.filesDir, CRASH_DIR_NAME)
            val records = crashDir.listFiles()
                ?.filter { it.isFile }
                ?.sortedByDescending { it.lastModified() }
                ?: emptyList()
            // Always keep the newest record, however old it is.
            records.drop(1).forEach { file ->
                if (file.lastModified() < cutoff) file.delete()
            }
        }.onFailure { error ->
            Log.w("PrivacyCleanup crash retention failed: $error", error)
        }
    }

    private const val SAVED_CONNECTIONS_FILE = "saved-connections.json"
    private const val CRASH_DIR_NAME = "crash-logs"
    private const val RETENTION_PREFS = "privacy_cleanup"
    private const val KEY_LAST_RETENTION_CHECK = "last_retention_check_at"
    private const val RETENTION_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val DAY_MS = 24L * 60L * 60L * 1000L
}
