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
 */
class LogcatWriter(context: Context) : AutoCloseable {
    private val dir = context.logsDir
    private val file = LogFile.generate()
    private val target = dir.resolve(file.fileName)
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
    }
}
