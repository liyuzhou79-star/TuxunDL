package com.tuxundl.android.design.model

import java.util.*

data class LogFile(val fileName: String, val date: Date) {
    companion object {
        private val REGEX_FILE = Regex("clash-(\\d+).log")
        private const val FORMAT_FILE_NAME = "clash-%d.log"

        fun parseFromFileName(fileName: String): LogFile? {
            // toLongOrNull: an over-long digit run in a hand-placed
            // clash-<digits>.log name must parse as "not a log file"
            // (null), not throw NumberFormatException into the list.
            val timestamp = REGEX_FILE.matchEntire(fileName)
                ?.groupValues?.get(1)?.toLongOrNull() ?: return null

            return LogFile(fileName, Date(timestamp))
        }

        fun generate(): LogFile {
            val current = Date()
            val fileName = FORMAT_FILE_NAME.format(current.time)

            return LogFile(fileName, current)
        }
    }
}