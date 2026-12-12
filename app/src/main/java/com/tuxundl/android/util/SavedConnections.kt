package com.tuxundl.android.util

import com.tuxundl.android.common.log.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * A user-saved snapshot of one connection session ("收藏本次連接"),
 * taken from the advanced traffic panel: when it was saved, which
 * profile/node served it, how long it ran, how much it carried and how
 * good the measured quality was at that moment.
 */
data class SavedConnection(
    val id: String,
    val savedAtMillis: Long,
    val profileName: String,
    val nodeName: String,
    val durationMillis: Long,
    val upBytes: Long,
    val downBytes: Long,
    val avgDelayMs: Int,
    val jitterMs: Int,
    /** 0..1 */
    val failRate: Float,
    /** [QualityRating] name, stored as text so old files stay readable. */
    val rating: String,
) {
    fun ratingValue(): QualityRating = try {
        QualityRating.valueOf(rating)
    } catch (e: Exception) {
        QualityRating.NoData
    }

    companion object {
        fun newId(): String = UUID.randomUUID().toString()
    }
}

/**
 * The saved-connections list, in `filesDir/saved-connections.json` as a
 * JSON array, newest first. Small and user-managed (entries are only
 * added by an explicit tap and removed one by one), so the whole file
 * is rewritten on every change.
 */
class SavedConnectionStore(private val file: File) {
    private val items = mutableListOf<SavedConnection>()

    /**
     * File mtime as last seen by this instance (1.7.24). One-tap
     * clear deletes the file from another screen while this store
     * may still hold the list in memory; without noticing, the next
     * add/remove would write the cleared entries straight back.
     */
    private var knownModified = -1L

    /**
     * #191: the on-disk file exists but could not be parsed (or is
     * oversized). While set, [save] refuses to write: the previous
     * behaviour loaded an empty list over a corrupt file and the
     * next add overwrote every saved connection with "empty + one".
     * The original file is kept untouched (plus a .corrupt copy)
     * until it is removed/fixed externally, which the mtime check
     * picks up.
     */
    private var loadFailed = false

    @Synchronized
    fun load(): List<SavedConnection> {
        items.clear()
        loadFailed = false
        knownModified = file.lastModified()
        if (!file.exists()) return emptyList()

        try {
            if (file.length() > MAX_FILE_BYTES) {
                throw IllegalStateException(
                    "saved connections file too large: ${file.length()} bytes",
                )
            }

            val array = JSONArray(file.readText())
            for (i in 0 until minOf(array.length(), MAX_ITEMS)) {
                val obj = array.optJSONObject(i) ?: continue
                items += SavedConnection(
                    id = obj.optString("id", SavedConnection.newId()),
                    savedAtMillis = obj.optLong("savedAt", 0L),
                    profileName = obj.optString("profile", ""),
                    nodeName = obj.optString("node", ""),
                    durationMillis = obj.optLong("duration", 0L),
                    upBytes = obj.optLong("up", 0L),
                    downBytes = obj.optLong("down", 0L),
                    avgDelayMs = obj.optInt("avgDelay", 0),
                    jitterMs = obj.optInt("jitter", 0),
                    failRate = obj.optDouble("failRate", 0.0).toFloat(),
                    rating = obj.optString("rating", QualityRating.NoData.name),
                )
            }
        } catch (e: Exception) {
            Log.w("Read saved connections failed: $e", e)
            items.clear()
            loadFailed = true
            quarantineCorruptFile()
        }

        return snapshot()
    }

    @Synchronized
    fun snapshot(): List<SavedConnection> = items.toList()

    @Synchronized
    fun add(connection: SavedConnection) {
        reloadIfExternallyChanged()
        if (loadFailed) {
            Log.w(
                "Refusing to add saved connection: existing file " +
                    "is unreadable and must not be overwritten (#191)",
            )
            return
        }
        items.add(0, connection)
        // #191: hard cap; oldest entries fall off.
        while (items.size > MAX_ITEMS) {
            items.removeAt(items.lastIndex)
        }
        save()
    }

    @Synchronized
    fun remove(id: String) {
        reloadIfExternallyChanged()
        if (loadFailed) {
            Log.w(
                "Refusing to remove saved connection: existing file " +
                    "is unreadable and must not be overwritten (#191)",
            )
            return
        }
        if (items.removeAll { it.id == id }) {
            save()
        }
    }

    /** Pick up an external clear/rewrite before mutating (1.7.24). */
    private fun reloadIfExternallyChanged() {
        if (file.lastModified() != knownModified) load()
    }

    /** Keep a copy of the unreadable file for manual recovery. */
    private fun quarantineCorruptFile() {
        runCatching {
            val parent = file.parentFile ?: return
            var copy = File(parent, file.name + ".corrupt")
            if (copy.exists()) {
                copy = File(
                    parent,
                    file.name + ".corrupt-" + System.currentTimeMillis(),
                )
            }
            file.copyTo(copy)
            Log.w("Unreadable saved connections kept at ${copy.name}")
        }
    }

    private fun save() {
        if (loadFailed) {
            Log.w(
                "Refusing to overwrite unreadable saved connections " +
                    "file (#191)",
            )
            return
        }

        try {
            val array = JSONArray()
            for (item in items) {
                array.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("savedAt", item.savedAtMillis)
                        .put("profile", item.profileName)
                        .put("node", item.nodeName)
                        .put("duration", item.durationMillis)
                        .put("up", item.upBytes)
                        .put("down", item.downBytes)
                        .put("avgDelay", item.avgDelayMs)
                        .put("jitter", item.jitterMs)
                        .put("failRate", item.failRate.toDouble())
                        .put("rating", item.rating),
                )
            }

            file.parentFile?.mkdirs()

            // #191: atomic write — tmp file in the same directory,
            // fsync, then rename over the target. A kill/power loss
            // mid-write leaves either the old or the new file,
            // never a truncated one. No in-place fallback: if the
            // rename fails the old file stays as it was.
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(array.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                Log.w("Write saved connections failed: rename rejected")
                return
            }
            knownModified = file.lastModified()
        } catch (e: Exception) {
            Log.w("Write saved connections failed: $e", e)
        }
    }

    companion object {
        /** #191: entry cap (newest kept). */
        private const val MAX_ITEMS = 500

        /** #191: refuse to read a file larger than this. */
        private const val MAX_FILE_BYTES = 1024L * 1024L
    }
}
