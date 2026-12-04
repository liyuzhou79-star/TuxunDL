package com.tuxundl.android.service.data

import android.content.Context
import com.tuxundl.android.common.log.Log
import java.util.UUID

/**
 * #21: one-shot mover of Age keys from the Room columns into
 * [AgeKeyStore]. Runs once after Room opens (see `Database`'s init
 * block), on an IO thread, and is idempotent: a run that fails part
 * way leaves no marker, so the next launch simply tries again.
 *
 * Order is the whole point — every key is written to the encrypted
 * store first, and only once that whole batch has committed do the
 * Room columns get NULLed. Any failure before the NULL step leaves
 * the Room values exactly as they were, so the old behaviour just
 * keeps working until a later launch succeeds.
 *
 * API 21/22: returns immediately without leaving a marker — those
 * devices keep the keys in Room (the design card's stated boundary).
 */
object AgeKeyMigration {
    suspend fun run(context: Context) {
        if (!AgeKeyStore.isSupported()) {
            Log.d("AgeKeyMigration skipped: EncryptedSharedPreferences needs API 23+")
            return
        }

        val prefs = AgeKeyStore.open(context) ?: run {
            // Keystore locked / unavailable (e.g. device just rebooted):
            // skip silently, no marker, retry on the next launch.
            Log.w("AgeKeyMigration skipped: encrypted store unavailable, will retry on next launch")
            return
        }

        try {
            if (prefs.getString(AgeKeyStore.MIGRATED_KEY, null) == "1") return

            // 1. Collect every non-blank key from both tables. A UUID
            // that is in both tables keeps the pending value: pending
            // wins over imported, matching resolveProfile's order.
            val keys = ArrayList<Pair<UUID, String>>()
            for (uuid in ImportedDao().queryAllUUIDs()) {
                ImportedDao().queryByUUID(uuid)?.ageSecretKey
                    ?.takeIf { it.isNotBlank() }
                    ?.let { keys.add(uuid to it) }
            }
            for (uuid in PendingDao().queryAllUUIDs()) {
                PendingDao().queryByUUID(uuid)?.ageSecretKey
                    ?.takeIf { it.isNotBlank() }
                    ?.let { keys.add(uuid to it) }
            }

            // 2. All of them into the encrypted store first. If this
            // commit fails, Room is untouched and there is no marker.
            val editor = prefs.edit()
            for ((uuid, key) in keys) {
                editor.putString(uuid.toString(), key)
            }
            if (!editor.commit()) {
                Log.w("AgeKeyMigration aborted: encrypted store write failed, Room values kept")
                return
            }

            // 3. Only now NULL the Room columns (direct SQL, not entity
            // copy(), so no read path can interleave halfway).
            val db = Database.database.openHelper.writableDatabase
            db.execSQL("UPDATE imported SET ageSecretKey = NULL")
            db.execSQL("UPDATE pending SET ageSecretKey = NULL")

            // 4. Best-effort VACUUM: clears the just-freed plaintext
            // pages from the database file. Failure only logs — the
            // residue stays on-device only, and the database no longer
            // leaves the device via cloud backup (#20).
            try {
                db.execSQL("VACUUM")
            } catch (e: Exception) {
                Log.w("AgeKeyMigration VACUUM failed (keys already moved): ${e.message}")
            }

            // 5. Mark done. If this write fails, the next launch reruns
            // a no-op (Room is already NULL) and marks it then.
            if (!prefs.edit().putString(AgeKeyStore.MIGRATED_KEY, "1").commit()) {
                Log.w("AgeKeyMigration marker write failed, will rerun on next launch")
            } else {
                Log.d("AgeKeyMigration done: moved ${keys.size} Age key(s) to encrypted storage")
            }
        } catch (e: Exception) {
            // Anything before step 3 leaves Room untouched by
            // construction; a failure at/after step 3 is retried next
            // launch and converges (writes are idempotent).
            Log.w("AgeKeyMigration failed, will retry on next launch: ${e.message}")
        }
    }
}
