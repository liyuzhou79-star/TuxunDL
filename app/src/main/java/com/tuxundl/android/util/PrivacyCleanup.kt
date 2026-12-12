package com.tuxundl.android.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.tuxundl.android.TuxunWidgetProvider
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.log.CrashLog
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One-tap record clearing + log retention (1.7.24, More Privacy
 * "clear traces" group). The UI picks categories; everything that
 * touches files lives here so the screen stays dumb.
 *
 * What clearing never does: it does not stop the proxy. The traffic
 * category also scrubs `traffic-live.json` (audit #198): its today
 * totals, rate samples and stall instants are records too, and
 * leaving them behind let the cleared today count bounce back into
 * the UI whenever the writer process was stopped or dead.
 *
 * Per-category notes:
 *  - [ClearCategory.Logs]: every file under `cacheDir/logs` is
 *    deleted. The log writer may hold the current file open;
 *    LogcatWriter notices the missing file on its next message and
 *    reopens, so new logs keep landing after a clear.
 *  - [ClearCategory.CrashRecords]: [CrashLog.clear].
 *  - [ClearCategory.Traffic]: the four recorded-history files
 *    (history/daily/monthly/delay) and the live-state file via
 *    [TrafficSampler.clearTrafficHistory], which also leaves the
 *    writer process a clear request so its in-memory history is
 *    zeroed on its next tick instead of being written back; plus
 *    the per-subscription traffic-chart snapshots (1.7.30) via
 *    [SubscriptionTrafficStore.clearAll].
 *  - [ClearCategory.SavedConnections]: the saved-connections file.
 *    SavedConnectionStore reloads when the file changed under it, so
 *    a later save cannot resurrect the cleared list.
 *  - [ClearCategory.AutoBackups] (#68): the automatic backups in
 *    `filesDir/backups` — plain JSON holding every subscription
 *    link, which is why the dialog leaves this unchecked by
 *    default and labels it as containing subscription links.
 *  - [ClearCategory.WebViewData] (#68): the built-in (Duck)
 *    browser's cookies, DOM storage and caches.
 *  - [ClearCategory.WidgetCache] (#68): the node name and rates
 *    MainActivity caches in UiStore for the home-screen widget.
 *  - [ClearCategory.TorCache] (#68): `filesDir/tor` runtime state
 *    (torrc, heartbeat, data and pt-state contents). The bridge
 *    configuration itself lives in the tor_local_store preferences
 *    and is user configuration, so it is never cleared here; while
 *    Tor is running only torrc goes, the live data directory is
 *    left alone.
 */
object PrivacyCleanup {

    enum class ClearCategory {
        Logs,
        CrashRecords,
        Traffic,
        SavedConnections,
        AutoBackups,
        WebViewData,
        WidgetCache,
        TorCache,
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
                    ClearCategory.AutoBackups -> clearAutoBackups(context)
                    ClearCategory.WebViewData -> clearWebViewData(context)
                    ClearCategory.WidgetCache -> clearWidgetCache(context)
                    ClearCategory.TorCache -> clearTorCache(context)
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
     * Delete the traffic-history files and the live-state file and
     * ask the sampler's writer process to zero its in-memory
     * history (see [TrafficSampler.clearTrafficHistory]), and
     * delete the per-subscription traffic-chart snapshots
     * (1.7.30). The chart's first-run intro flag is not cleared
     * here.
     */
    fun clearTraffic(context: Context) {
        TrafficSampler.clearTrafficHistory(context)
        SubscriptionTrafficStore.clearAll(context)
    }

    /** Delete the saved-connections file; true when a file went away. */
    fun clearSavedConnections(context: Context): Boolean =
        File(context.filesDir, SAVED_CONNECTIONS_FILE).delete()

    /**
     * Delete every automatic backup (#68); returns how many files
     * went away. Only the .json files the weekly auto-backup writes
     * are removed.
     */
    fun clearAutoBackups(context: Context): Int {
        var deleted = 0
        context.autoBackupDir().listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".json") &&
                file.delete()
            ) {
                deleted++
            }
        }
        return deleted
    }

    /**
     * Clear the built-in browser's cookies, DOM storage and caches
     * (#68). CookieManager/WebStorage want the main thread, and
     * clearing is called from IO, so hop over and wait briefly.
     * The Chromium cache directories under app_webview are deleted
     * as files; the profile itself is left for the APIs above.
     */
    fun clearWebViewData(context: Context) {
        val clearApis = {
            runCatching {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
            }
            runCatching { WebStorage.getInstance().deleteAllData() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearApis()
        } else {
            val done = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                clearApis()
                done.countDown()
            }
            done.await(2, TimeUnit.SECONDS)
        }

        // filesDir.parentFile is the app data dir (dataDir is API 24+).
        val webViewDir = File(context.filesDir.parentFile, "app_webview")
        listOf(
            File(webViewDir, "Default/Cache"),
            File(webViewDir, "Default/Code Cache"),
            File(webViewDir, "Default/GPUCache"),
            File(context.cacheDir, "WebView"),
        ).forEach { dir ->
            runCatching { dir.deleteRecursively() }
        }
    }

    /**
     * Blank the widget's cached node name and rates (#68) and ask
     * placed widgets to redraw with the blanked values.
     */
    fun clearWidgetCache(context: Context) {
        val uiStore = UiStore(context)
        uiStore.widgetNodeName = ""
        // Rates live in ServiceStore since 1.7.31 (sampler writes
        // them from the :background process).
        val serviceStore = ServiceStore(context)
        serviceStore.widgetUpRate = 0L
        serviceStore.widgetDownRate = 0L
        serviceStore.widgetUpdatedAt = 0L
        runCatching { TuxunWidgetProvider.requestUpdate(context) }
    }

    /**
     * Clear Tor's runtime cache (#68): torrc (it carries the bridge
     * lines in plain text), the heartbeat file, and — only while
     * Tor is not running — the data and pt-state contents. The
     * bridge configuration in the tor_local_store preferences is
     * user configuration and is deliberately not touched. A fresh
     * heartbeat (written every few seconds while Tor runs) means
     * the data directory is live and must not be deleted under it.
     */
    fun clearTorCache(context: Context) {
        val torDir = File(context.filesDir, "tor")
        if (!torDir.exists()) return

        runCatching { File(torDir, "torrc").delete() }

        val heartbeat = File(torDir, "heartbeat")
        val torRunning = heartbeat.exists() &&
            System.currentTimeMillis() - heartbeat.lastModified() <
            TOR_HEARTBEAT_FRESH_MS
        if (torRunning) {
            Log.w("PrivacyCleanup: Tor running, kept its data directory")
            return
        }

        runCatching { heartbeat.delete() }
        listOf("data", "pt-state").forEach { name ->
            val dir = File(torDir, name)
            dir.listFiles()?.forEach { file ->
                runCatching { file.deleteRecursively() }
            }
        }
    }

    /**
     * Log retention sweep (1.7.24): delete log files older than
     * `privacy_log_retention_days` (0 = off, default 30), and crash
     * records of the same age except the newest one, which is always
     * kept (the settings wording says so, #126). Called once per app
     * start from MainApplication (UI process), throttled to at most
     * one real check per day; the last-check stamp lives in its own
     * private preferences file ([RETENTION_PREFS]) because it is
     * bookkeeping, not a setting.
     *
     * #126: file mtime alone never aged out the current log file —
     * the writer keeps appending to it, so its mtime is always
     * fresh while lines far past the retention sit inside. Files
     * that survive the mtime delete therefore get their expired
     * lines truncated by the timestamp each line carries
     * ([truncateExpiredLogLines]); the writer also rotates daily
     * now, so this mainly drains files written before that. The
     * last-check stamp is written only after a fully successful
     * sweep — it used to go first, so one failed delete bought a
     * whole extra day.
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

        val cutoff = now - days.toLong() * DAY_MS
        var failed = false

        runCatching {
            context.logsDir.listFiles()?.forEach { file ->
                if (!file.isFile) {
                    if (file.lastModified() < cutoff &&
                        !file.deleteRecursively()
                    ) {
                        failed = true
                    }
                } else if (file.lastModified() < cutoff) {
                    if (!file.delete()) failed = true
                } else if (!truncateExpiredLogLines(file, cutoff)) {
                    failed = true
                }
            }
        }.onFailure { error ->
            failed = true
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
                if (file.lastModified() < cutoff && !file.delete()) {
                    failed = true
                }
            }
        }.onFailure { error ->
            failed = true
            Log.w("PrivacyCleanup crash retention failed: $error", error)
        }

        // #126: stamp only after the sweep actually succeeded, so
        // a failed delete/truncate retries on the next start
        // instead of waiting out the daily throttle.
        if (!failed) {
            prefs.edit().putLong(KEY_LAST_RETENTION_CHECK, now).apply()
        }
    }

    /**
     * Drop the lines of [file] whose own timestamp is older than
     * [cutoff] (#126). Log lines are "millis:LEVEL:message"; a
     * line without a parseable leading timestamp is a continuation
     * of the previous one (multi-line messages) and shares its
     * fate. Returns false when the file could not be rewritten.
     *
     * The rewrite truncates the same file in place rather than
     * renaming a replacement over it: the log writer in the
     * background process holds this file open in append mode, and
     * appends land at the current end of the same inode, so new
     * lines keep flowing into the truncated file. A rename would
     * strand the writer on the unlinked old file.
     */
    private fun truncateExpiredLogLines(
        file: File,
        cutoff: Long,
    ): Boolean {
        // Stream raw lines (bytes, newline included) so a huge
        // log file never lands in memory whole. Declared before
        // use: Kotlin local functions cannot be forward-referenced
        // from the lambdas below.
        fun forEachRawLine(action: (ByteArray) -> Unit) {
            file.inputStream().buffered().use { input ->
                val line = java.io.ByteArrayOutputStream()
                while (true) {
                    val byte = input.read()
                    if (byte < 0) break
                    line.write(byte)
                    if (byte == '\n'.code) {
                        action(line.toByteArray())
                        line.reset()
                    }
                }
                if (line.size() > 0) action(line.toByteArray())
            }
        }

        fun stampOf(line: ByteArray): Long? {
            val colon = line.indexOf(':'.code.toByte())
            if (colon <= 0) return null
            return String(line, 0, colon, Charsets.US_ASCII)
                .toLongOrNull()
        }

        // First pass: is anything expired at all? Most days the
        // answer is no and the file is left completely alone.
        var keepCurrent = true
        var droppedAny = false
        val scanned = runCatching {
            forEachRawLine { line ->
                stampOf(line)?.let { keepCurrent = it >= cutoff }
                if (!keepCurrent) droppedAny = true
            }
        }.isSuccess
        if (!scanned) return false
        if (!droppedAny) return true

        // Second pass: rewrite in place. Kept lines are written
        // back over the same file at an offset that never passes
        // the read offset, then the tail is truncated away.
        return runCatching {
            java.io.RandomAccessFile(file, "rw").use { raf ->
                var writePos = 0L
                var keep = true
                forEachRawLine { line ->
                    stampOf(line)?.let { keep = it >= cutoff }
                    if (keep) {
                        raf.seek(writePos)
                        raf.write(line)
                        writePos += line.size
                    }
                }
                raf.setLength(writePos)
            }
            true
        }.getOrDefault(false)
    }

    private const val SAVED_CONNECTIONS_FILE = "saved-connections.json"
    private const val CRASH_DIR_NAME = "crash-logs"
    private const val RETENTION_PREFS = "privacy_cleanup"
    private const val KEY_LAST_RETENTION_CHECK = "last_retention_check_at"
    private const val RETENTION_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    /** Heartbeat younger than this means Tor is running (#68). */
    private const val TOR_HEARTBEAT_FRESH_MS = 12_000L
}
