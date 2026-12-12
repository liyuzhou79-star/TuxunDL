package com.tuxundl.android.log

import android.content.Context
import android.os.Build
import android.os.Process
import android.os.StatFs
import com.tuxundl.android.common.compat.versionCodeCompat
import java.io.File
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Last-crash recorder (1.7.15 diagnostics).
 *
 * Writes one record per uncaught exception (or per caught startup
 * exception, see [writeGuard]) into the private filesDir/crash-logs/
 * directory: a timestamped file plus a stable last-crash.txt the
 * settings page reads back. The record is never uploaded anywhere;
 * it only ever leaves the device when the user copies or shares it
 * from the crash-record page.
 *
 * The handler never swallows a crash: after writing it hands the
 * exception to the previous default handler, so the system behaviour
 * (crash dialog, process death) is unchanged. Only JVM uncaught
 * exceptions are caught — native crashes, ANRs killed by the system
 * and broken installs are out of reach, and an empty record after a
 * silent crash is itself a clue pointing at those.
 */
object CrashLog {

    private const val DIR_NAME = "crash-logs"
    private const val LAST_FILE_NAME = "last-crash.txt"

    /** Timestamped files kept; last-crash.txt is not counted. */
    private const val MAX_TIMESTAMPED = 3

    /** Stack frames kept per record; the cause frame is usually near the top. */
    private const val MAX_STACK_FRAMES = 100

    // Fresh instances per call: SimpleDateFormat is not thread-safe,
    // and the handler (crashing thread) and writeGuard (main thread)
    // can run concurrently.
    // 'XXX' needs API 24; below that 'Z' gives the same instant with
    // a colon-less offset (+0800 instead of +08:00).
    private fun newIsoFormat() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
        } else {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
        }

    private fun newFileNameFormat() =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    /**
     * The geo-copy failure caught by MainApplication's startup guard
     * (1.7.15): extractGeoFiles() runs in the Application, before any
     * activity exists, so the exception is parked here for MainActivity
     * to pick up and show once. Consumed (set back to null) by the
     * activity, so it is only ever shown once per process.
     */
    @Volatile
    var geoCopyFailure: Throwable? = null

    /**
     * Install the default uncaught-exception handler. Call from
     * MainApplication.attachBaseContext first, before Global.init —
     * anything init throws must already be caught. The previous
     * handler is kept and always invoked after the record is written.
     */
    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val handling = AtomicBoolean(false)
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (!handling.compareAndSet(false, true)) {
                // Re-entrant crash while writing a record: skip the
                // write, never recurse, hand it straight over.
                previous?.uncaughtException(thread, error)
                return@setDefaultUncaughtExceptionHandler
            }
            try {
                runCatching {
                    writeRecord(appContext, error, thread, kind = "uncaught")
                }
            } finally {
                handling.set(false)
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                // No previous handler (should not happen — the system
                // installs one): make sure the process still dies
                // instead of lingering half-dead.
                Process.killProcess(Process.myPid())
                System.exit(10)
            }
        }
    }

    /**
     * Write a startup-guard record: an exception a startup guard
     * caught (kind startup-guard), so the app could keep running.
     * Same file format as a real crash, plus the step that caught it
     * and, for the geo copy, the file being copied when it failed.
     * Never throws.
     */
    fun writeGuard(context: Context, step: String, error: Throwable, file: String? = null) {
        runCatching {
            writeRecord(
                context.applicationContext,
                error,
                Thread.currentThread(),
                kind = "startup-guard",
                step = step,
                file = file,
            )
        }
    }

    /** The full text of last-crash.txt, or null when there is none. */
    fun peek(context: Context): String? {
        return runCatching {
            lastFile(context).takeIf { it.exists() }
                ?.readText()?.trim()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /** True when a last-crash.txt file exists at all (even unreadable). */
    fun hasRecord(context: Context): Boolean = lastFile(context).exists()

    /**
     * One-line summary for the settings entry: the record's time,
     * formatted like the update-check card (DateFormat.SHORT). Null
     * when there is no record. Only the time: line is read.
     */
    fun peekSummary(context: Context): String? {
        val time = runCatching {
            lastFile(context).takeIf { it.exists() }
                ?.bufferedReader()?.useLines { lines ->
                    lines.firstOrNull { it.startsWith("time: ") }
                        ?.removePrefix("time: ")?.trim()
                }
        }.getOrNull() ?: return null
        if (time.isNullOrBlank()) return null
        val millis = runCatching { newIsoFormat().parse(time)?.time }.getOrNull()
        return if (millis != null) {
            DateFormat.getDateTimeInstance(
                DateFormat.SHORT,
                DateFormat.SHORT,
            ).format(Date(millis))
        } else {
            time
        }
    }

    /** Delete every file under crash-logs/. Never throws. */
    fun clear(context: Context) {
        runCatching {
            crashDir(context).listFiles()?.forEach { it.delete() }
        }
    }

    private fun writeRecord(
        context: Context,
        error: Throwable,
        thread: Thread,
        kind: String,
        step: String? = null,
        file: String? = null,
    ) {
        val text = formatRecord(context, error, thread, kind, step, file)
        val dir = crashDir(context).apply { mkdirs() }
        val stamp = newFileNameFormat().format(Date(System.currentTimeMillis()))
        File(dir, "crash-$stamp-${Process.myPid()}.txt").writeText(text)
        File(dir, LAST_FILE_NAME).writeText(text)
        // Rotation: keep only the newest 3 timestamped files.
        val stamped = dir.listFiles { f ->
            f.name.startsWith("crash-") && f.name.endsWith(".txt")
        }?.sortedBy { it.name } ?: emptyList()
        if (stamped.size > MAX_TIMESTAMPED) {
            stamped.dropLast(MAX_TIMESTAMPED).forEach { it.delete() }
        }
    }

    private fun formatRecord(
        context: Context,
        error: Throwable,
        thread: Thread,
        kind: String,
        step: String?,
        file: String?,
    ): String {
        val sb = StringBuilder()
        sb.append("time: ").append(newIsoFormat().format(Date(System.currentTimeMillis()))).append('\n')
        val (versionName, versionCode) = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            (info.versionName ?: "?") to info.versionCodeCompat.toString()
        }.getOrDefault("?" to "?")
        sb.append("app: ").append(versionName).append(" (").append(versionCode).append(")\n")
        val processName = if (Build.VERSION.SDK_INT >= 28) {
            runCatching { android.app.Application.getProcessName() }.getOrNull()
        } else {
            null
        } ?: context.packageName
        sb.append("process: ").append(processName).append('\n')
        sb.append("thread: ").append(thread.name).append('\n')
        sb.append("kind: ").append(kind).append('\n')
        if (step != null) {
            sb.append("step: ").append(step).append('\n')
        }
        if (file != null) {
            sb.append("file: ").append(file).append('\n')
        }
        val freeMb = runCatching {
            StatFs(context.filesDir.path).availableBytes / (1024 * 1024)
        }.getOrNull()
        sb.append("storage-free-mb: ").append(freeMb?.toString() ?: "unknown").append('\n')
        var current: Throwable? = error
        var first = true
        while (current != null) {
            if (!first) sb.append("Caused by: ")
            first = false
            sb.append(current.javaClass.name)
            current.message?.takeIf { it.isNotBlank() }?.let {
                sb.append(": ").append(it)
            }
            sb.append('\n')
            current = current.cause
        }
        val frames = error.stackTrace
        for (frame in frames.take(MAX_STACK_FRAMES)) {
            sb.append("  at ").append(frame.toString()).append('\n')
        }
        if (frames.size > MAX_STACK_FRAMES) {
            sb.append("  ... ").append(frames.size - MAX_STACK_FRAMES)
                .append(" more frames\n")
        }
        return sb.toString()
    }

    private fun crashDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME)

    private fun lastFile(context: Context): File =
        File(crashDir(context), LAST_FILE_NAME)
}
