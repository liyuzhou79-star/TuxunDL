package com.tuxundl.android.service.data

import com.tuxundl.android.common.log.Log
import java.util.UUID

/**
 * #71: sweep that encrypts plaintext `source` values already in
 * the Room `imported` / `pending` tables (pre-#71 rows, plus any
 * row written while the Keystore was unavailable and
 * [SourceCrypto.encrypt] degraded to plaintext).
 *
 * Runs on every launch after Room opens (see `Database`'s init
 * block, next to [AgeKeyMigration]) instead of once behind a
 * marker: the sweep is a handful of rows, it is idempotent
 * (ciphertext rows are skipped by prefix), and re-running is
 * what retries rows whose encryption failed last time. There is
 * deliberately no "done" flag to get out of sync with the data.
 *
 * Each row is rewritten with a compare-and-swap UPDATE keyed on
 * the exact old plaintext, so:
 * - being killed mid-sweep loses nothing — finished rows are
 *   ciphertext, the rest are still readable plaintext, and the
 *   next launch continues;
 * - a concurrent edit (patch writing a new source between our
 *   read and our update) is never overwritten — the CAS simply
 *   matches zero rows and the new value is swept next launch;
 * - two processes sweeping at once cannot double-encrypt.
 *
 * API 21/22: returns immediately; those devices keep plaintext
 * sources (the design card's stated boundary, same as Age keys).
 */
object SourceMigration {
    suspend fun run() {
        if (!SourceCrypto.isSupported()) {
            Log.d("SourceMigration skipped: Keystore AES needs API 23+")
            return
        }

        try {
            var migrated = 0
            migrated += sweep("imported", ImportedDao().queryAllUUIDs()) { uuid ->
                ImportedDao().queryByUUID(uuid)?.source
            }
            migrated += sweep("pending", PendingDao().queryAllUUIDs()) { uuid ->
                PendingDao().queryByUUID(uuid)?.source
            }

            if (migrated > 0) {
                Log.d("SourceMigration done: encrypted $migrated source(s)")

                // Best-effort VACUUM: clears the just-freed
                // plaintext pages from the database file, same as
                // AgeKeyMigration. Failure only logs — the rows
                // themselves are already ciphertext.
                try {
                    Database.database.openHelper.writableDatabase
                        .execSQL("VACUUM")
                } catch (e: Exception) {
                    Log.w("SourceMigration VACUUM failed (sources already encrypted): ${e.message}")
                }
            }
        } catch (e: Exception) {
            // Rows not yet swept stay readable plaintext and are
            // retried on the next launch; nothing here may take
            // the database init down with it.
            Log.w("SourceMigration failed, will retry on next launch: ${e.message}")
        }
    }

    private suspend fun sweep(
        table: String,
        uuids: List<UUID>,
        storedSource: suspend (UUID) -> String?,
    ): Int {
        var migrated = 0
        val db = Database.database.openHelper.writableDatabase

        for (uuid in uuids) {
            val stored = storedSource(uuid) ?: continue
            if (stored.isEmpty() || SourceCrypto.isEncrypted(stored)) continue

            val encrypted = SourceCrypto.encrypt(stored)
            if (encrypted == stored) {
                // Encryption degraded (Keystore unavailable):
                // keep the plaintext, retry next launch.
                Log.w("SourceMigration deferred for $uuid: encryption unavailable")
                continue
            }

            val statement = db.compileStatement(
                "UPDATE $table SET source = ? WHERE uuid = ? AND source = ?"
            )
            try {
                statement.bindString(1, encrypted)
                statement.bindString(2, uuid.toString())
                statement.bindString(3, stored)
                migrated += statement.executeUpdateDelete()
            } finally {
                statement.close()
            }
        }

        return migrated
    }
}
