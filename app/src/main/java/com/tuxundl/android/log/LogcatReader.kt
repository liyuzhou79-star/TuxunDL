package com.tuxundl.android.log

import android.content.Context
import com.tuxundl.android.core.model.LogMessage
import com.tuxundl.android.design.model.LogFile
import com.tuxundl.android.util.logsDir
import java.io.BufferedReader
import java.io.FileReader
import java.util.*

class LogcatReader(context: Context, file: LogFile) : AutoCloseable {
    private val reader = BufferedReader(FileReader(context.logsDir.resolve(file.fileName)))

    override fun close() {
        reader.close()
    }

    fun readAll(): List<LogMessage> {
        var lastTime = Date(0)
        return reader.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                // #89: a truncated or hand-edited line must not sink
                // the whole file. Only a numeric timestamp with all
                // three segments parses as a structured entry; an
                // unknown level falls back to Warning, and anything
                // else is shown verbatim at the last known time.
                val parts = line.split(":", limit = 3)
                val timestamp = parts.firstOrNull()?.toLongOrNull()

                val logMessage = if (timestamp != null && parts.size >= 3) {
                    val time = Date(timestamp)
                    lastTime = time
                    LogMessage(
                        time = time,
                        level = runCatching {
                            LogMessage.Level.valueOf(parts[1].trim())
                        }.getOrDefault(LogMessage.Level.Warning),
                        message = parts[2]
                    )
                } else {
                    LogMessage(
                        time = lastTime,
                        level = LogMessage.Level.Warning,
                        message = line
                    )
                }
                logMessage
            }
            .toList()
    }
}