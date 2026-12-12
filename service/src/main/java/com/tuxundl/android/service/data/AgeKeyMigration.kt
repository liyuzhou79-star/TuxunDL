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
 *
 * 1.7.41: before the Room check, [AgeKeyStore.migrateLegacy]
 * drains the pre-1.7.41 EncryptedSharedPreferences file into the
 * Keystore AES-GCM store. That drain is best-effort and separate:
 * if it cannot run yet (Keystore locked), dual-read in
 * [AgeKeyStore.read] keeps serving the legacy entries and the
 * drain retries on the next launch. The Room move below writes
 * through [AgeKeyStore.put], so it lands in the new store; if the
 * Keystore is broken the put throws, Room is untouched, and the
 * next launch retries — the same guarantee as before.
 */
object AgeKeyMigration {
    suspend fun run(context: Context) {
        if (!AgeKeyStore.isSupported()) {
            Log.d("AgeKeyMigration skipped: encrypted Age store needs API 23+")
            return
        }

        // Drain the legacy security-crypto file first, so the
        // marker check below sees the marker in the new store and
        // no entry is left depending on the deprecated library.
        // Failure only defers the drain; it must not block the
        // Room move or lose anything.
        AgeKeyStore.migrateLegacy(context)

        try {
            if (AgeKeyStore.isMigrated(context)) return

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

            // 2. All of them into the encrypted store first. Each
            // put commits on its own; a failure throws before the
            // NULL step, Room is untouched, and the entries already
            // written are rewritten identically next launch.
            for ((uuid, key) in keys) {
                AgeKeyStore.put(context, uuid, key)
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
            if (!AgeKeyStore.markMigrated(context)) {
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
