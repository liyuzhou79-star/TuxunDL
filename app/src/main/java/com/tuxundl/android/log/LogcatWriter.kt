package com.tuxundl.android.log

import android.content.Context
import com.tuxundl.android.core.model.LogMessage
import com.tuxundl.android.design.model.LogFile
import com.tuxundl.android.util.logsDir
import java.io.BufferedWriter
import java.io.FileWriter

/**
 * Appends core log messages to one file under `cacheDir/logs`.
 *
 * Reopen-after-clear (1.7.24): one-tap clear and the retention sweep
 * delete log files while this writer may hold the current one open.
 * Deleting an open file only unlinks it — writes keep landing in
 * the unlinked inode and are lost. So every append first checks
 * the file still exists; when it is gone the old writer is closed
 * (its buffered tail goes with the cleared file, as intended) and
 * a fresh file is opened under the same name, so logging continues
 * seamlessly after a clear. The same check also covers the
 * pre-existing "delete all logs" path in LogsActivity.
 *
 * Flush cadence: at most once a second (plus immediately after a
 * reopen), so recent lines are actually on disk for the log pages
 * instead of sitting in the buffer until it fills or the service
 * stops.
 *
 * Daily rotation (#126): a writer that stays open for weeks used
 * to append to one file forever, so the retention sweep (which
 * deletes by file age) could never age its old lines out. Once
 * the current file is a day old the next message starts a fresh
 * one; the old file then stops changing and retention can delete
 * or truncate it on schedule.
 */
class LogcatWriter(context: Context) : AutoCloseable {
    private val dir = context.logsDir
    private var file = LogFile.generate()
    private var target = dir.resolve(file.fileName)
    private var writer = open(append = false)
    private var lastFlushAt = System.currentTimeMillis()

    private fun open(append: Boolean): BufferedWriter {
        dir.mkdirs()
        return BufferedWriter(FileWriter(target, append))
    }

    @Synchronized
    override fun close() {
        writer.close()
    }

    @Synchronized
    fun appendMessage(message: LogMessage) {
        // #126: rotate to a fresh file once this one is a day
        // old, so no single file accumulates lines far past the
        // retention period while its mtime stays fresh.
        if (message.time.time - file.date.time >= ROTATE_AFTER_MS) {
            runCatching { writer.close() }
            file = LogFile.generate()
            target = dir.resolve(file.fileName)
            writer = open(append = false)
            writer.appendLine(FORMAT.format(message.time.time, message.level.name, message.message))
            writer.flush()
            lastFlushAt = System.currentTimeMillis()
            return
        }

        if (!target.exists()) {
            runCatching { writer.close() }
            writer = open(append = true)
            writer.appendLine(FORMAT.format(message.time.time, message.level.name, message.message))
            writer.flush()
            lastFlushAt = System.currentTimeMillis()
            return
        }

        writer.appendLine(FORMAT.format(message.time.time, message.level.name, message.message))

        val now = System.currentTimeMillis()
        if (now - lastFlushAt >= FLUSH_INTERVAL_MS) {
            writer.flush()
            lastFlushAt = now
        }
    }

    companion object {
        private const val FORMAT = "%d:%s:%s"
        private const val FLUSH_INTERVAL_MS = 1_000L
        private const val ROTATE_AFTER_MS = 24L * 60L * 60L * 1000L
    }
}
