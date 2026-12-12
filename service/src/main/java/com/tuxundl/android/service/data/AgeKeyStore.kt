package com.tuxundl.android.service.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.tuxundl.android.common.log.Log
import java.util.UUID

/**
 * #21: the encrypted home of Age subscription keys.
 *
 * One [EncryptedSharedPreferences] file ([FILE_NAME]), one entry per
 * subscription keyed by its UUID string — the same format as the
 * `imported/` / `pending/` directory names. `imported` and `pending`
 * share the file: a subscription has one UUID in both tables.
 *
 * API 21/22 boundary (design card): [EncryptedSharedPreferences]
 * needs API 23+, so on those devices [isSupported] is false, [open]
 * returns null and the key simply stays in the Room column — the old
 * behaviour. Nothing here ever throws on an unsupported device; the
 * only call that throws is [put] on a supported device whose Keystore
 * is broken, so a freshly typed key is never silently dropped.
 *
 * Keystore unavailable (device just rebooted and not yet unlocked, or
 * the lock screen was removed): [open] returns null and reads behave
 * as "no key stored" — callers must fall back to the Room column
 * (pre-migration value / API 21-22 value), never crash, and never
 * mistake "unreadable" for "user deleted the key".
 */
object AgeKeyStore {
    const val FILE_NAME = "age_keys"

    /**
     * #69 sentinel for [com.tuxundl.android.service.ProfileManager.patch]:
     * "the key could not be read when the edit page opened, leave
     * the stored entry exactly as it is". A real Age secret key is
     * an AGE-SECRET-KEY-1... string, so this can never collide with
     * one. Without it, a page opened while the Keystore was
     * unavailable showed an empty field and the next save (even a
     * rename, or the auto-save on leaving) deleted the real key.
     */
    const val KEEP_EXISTING = "\u0000keep-existing-age-key"

    /**
     * #69: the three states a read can be in. [Unreadable] (the
     * encrypted store could not be opened or the entry could not
     * be decrypted) must never be treated as [Empty] — that is how
     * a stored key got silently deleted by an ordinary save.
     * [Unsupported] is API 21/22, where the key lives in the Room
     * column instead.
     */
    sealed interface ReadResult {
        data class Value(val key: String) : ReadResult
        object Empty : ReadResult
        object Unreadable : ReadResult
        object Unsupported : ReadResult
    }

    /** Read [uuid]'s key, distinguishing unreadable from empty. */
    fun read(context: Context, uuid: UUID): ReadResult {
        if (!isSupported()) return ReadResult.Unsupported

        val prefs = open(context) ?: return ReadResult.Unreadable

        return try {
            val value = prefs.getString(uuid.toString(), null)
                ?.takeIf { it.isNotBlank() }
            if (value != null) {
                ReadResult.Value(value)
            } else {
                ReadResult.Empty
            }
        } catch (e: Exception) {
            Log.w("AgeKeyStore read failed for $uuid: ${e.message}")
            ReadResult.Unreadable
        }
    }

    /** Written by [AgeKeyMigration] once the move has completed. */
    const val MIGRATED_KEY = "__migrated_v3"

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

    /**
     * Opens the encrypted file, or null when the store cannot be used
     * right now (unsupported API level, or the Keystore is locked /
     * gone). Never throws.
     */
    fun open(context: Context): SharedPreferences? {
        if (!isSupported()) return null

        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            EncryptedSharedPreferences.create(
                context,
                FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            Log.w("AgeKeyStore unavailable: ${e.message}")
            null
        }
    }

    /**
     * Returns the stored key for [uuid], or null when there is none or
     * the store cannot be opened. Never throws.
     */
    fun get(context: Context, uuid: UUID): String? =
        (read(context, uuid) as? ReadResult.Value)?.key

    /**
     * Stores [key] for [uuid]; a null or blank [key] deletes the entry
     * (the user cleared the key). No-op on API 21/22, where the key
     * stays in the Room column. Throws on a supported device when the
     * write fails, so [ProfileManager.create] can refuse to create a
     * subscription whose key would otherwise be lost silently.
     */
    fun put(context: Context, uuid: UUID, key: String?) {
        if (!isSupported()) return

        val prefs = open(context)
            ?: throw IllegalStateException("AgeKeyStore unavailable")

        val editor = prefs.edit()
        if (key.isNullOrBlank()) {
            editor.remove(uuid.toString())
        } else {
            editor.putString(uuid.toString(), key)
        }
        if (!editor.commit()) {
            throw IllegalStateException("AgeKeyStore write failed for $uuid")
        }
    }

    /**
     * Best-effort delete of [uuid]'s entry (profile deleted). Never
     * throws: a profile delete must not fail because the Keystore is
     * having a bad day. A failed delete only leaves an orphan key that
     * no subscription references any more.
     */
    fun remove(context: Context, uuid: UUID) {
        try {
            val prefs = open(context) ?: return

            if (!prefs.edit().remove(uuid.toString()).commit()) {
                Log.w("AgeKeyStore remove failed for $uuid")
            }
        } catch (e: Exception) {
            Log.w("AgeKeyStore remove failed for $uuid: ${e.message}")
        }
    }
}
