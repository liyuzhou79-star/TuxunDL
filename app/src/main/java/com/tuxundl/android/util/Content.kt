package com.tuxundl.android.util

import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

private fun fileNotFound(file: Uri): FileNotFoundException {
    return FileNotFoundException("$file not found")
}

/**
 * The picked file is bigger than the import cap (1.7.50). Carries
 * the cap so the UI can say the limit in the user's language
 * instead of showing this English message.
 */
class FileTooLargeException(val maxBytes: Long) : IllegalStateException(
    "file too large: over ${maxBytes / (1024 * 1024)} MB"
)

/**
 * Copies [source] onto [target] without destroying the target on
 * failure: the source is first read in full into a temporary file
 * in the app's own temp directory, and only once that succeeded is
 * the target opened (which truncates it) and written. A source
 * that vanishes or errors mid-copy, or a full disk while staging,
 * therefore leaves the previous target untouched. The same
 * staging also protects the case where source and target turn out
 * to be the same underlying file behind different Uris; the exact
 * same Uri is rejected up front instead of silently rewriting it.
 *
 * Note the target write itself cannot be made atomic through a
 * generic content Uri (there is no rename-over), so a failure
 * during that final write can still leave a partial target.
 *
 * [maxBytes] caps the staged copy (1.7.50): imports pass the same
 * limit the core enforces (32 MiB for config.yaml, 64 MiB for
 * provider files), so an oversized pick is refused with
 * [FileTooLargeException] before the target is touched instead of
 * copying gigabytes and failing later at save. The default keeps
 * exports uncapped.
 */
@Suppress("BlockingMethodInNonBlockingContext")
suspend fun ContentResolver.copyContentTo(
    source: Uri,
    target: Uri,
    maxBytes: Long = Long.MAX_VALUE
) {
    require(source != target) { "source and target are the same Uri" }

    withContext(Dispatchers.IO) {
        val staged = File.createTempFile("copyContentTo-", ".tmp")

        try {
            (openInputStream(source) ?: throw fileNotFound(source)).use { input ->
                staged.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            throw FileTooLargeException(maxBytes)
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }

            (openOutputStream(target, "rwt") ?: throw fileNotFound(target)).use { output ->
                staged.inputStream().use { input ->
                    input.copyTo(output)
                }
            }
        } finally {
            staged.delete()
        }
    }
}
