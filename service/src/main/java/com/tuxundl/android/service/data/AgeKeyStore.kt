package com.tuxundl.android.service.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import com.tuxundl.android.common.log.Log
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * #21: the encrypted home of Age subscription keys.
 *
 * One entry per subscription keyed by its UUID string — the same
 * format as the `imported/` / `pending/` directory names. `imported`
 * and `pending` share the store: a subscription has one UUID in
 * both tables.
 *
 * 1.7.41 security-crypto migration, step 1 (the library is fully
 * deprecated upstream at 1.1.0): new writes go to a plain
 * SharedPreferences file ([NEW_FILE_NAME]) whose values are
 * [PREFIX] + Base64(iv || AES-256-GCM output) under a Keystore key
 * ([KEY_ALIAS]) — exactly the [SourceCrypto] construction from #71,
 * only the ciphertext lives in a preferences value instead of a
 * Room column. The preference key (the UUID) stays in the clear:
 * it is already in the Room row and the directory names, so it is
 * not a secret; only the Age key itself is encrypted.
 *
 * 1.7.43, step 3: the deprecated library, its dependency, both
 * `overrideLibrary` manifest lines and the legacy reader are gone.
 * The pre-1.7.41 EncryptedSharedPreferences file (`age_keys`) was
 * drained by 1.7.41/1.7.42 dual-read; an install that jumps
 * straight from 1.7.40 or earlier to this version can no longer
 * read entries that only ever lived in that file — the release
 * notes tell those users to pass through 1.7.41/1.7.42 first.
 * Nothing in this version reads or writes that file.
 *
 * API 21/22 boundary (design card): Keystore AES needs API 23+,
 * so on those devices [isSupported] is false, reads report
 * [ReadResult.Unsupported] and the key simply stays in the Room
 * column — the old behaviour. Nothing here ever throws on an
 * unsupported device; the only call that throws is [put] on a
 * supported device whose Keystore is broken, so a freshly typed
 * key is never silently dropped (and never degraded to plaintext:
 * unlike a subscription link, an Age secret key must not be
 * stored in the clear as a fallback).
 *
 * Keystore unavailable (device just rebooted and not yet unlocked,
 * or the lock screen was removed): reads report
 * [ReadResult.Unreadable] — callers must fall back to the Room
 * column (pre-migration value / API 21-22 value), never crash,
 * and never mistake "unreadable" for "user deleted the key". The
 * stored ciphertext is left untouched either way, so a later
 * launch with a healthy Keystore reads the real key again.
 */
object AgeKeyStore {
    /** Current store: plain preferences, AES-GCM values. */
    const val NEW_FILE_NAME = "age_keys_v2"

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
     * entry could not be decrypted) must never be
     * treated as [Empty] — that is how a stored key got silently
     * deleted by an ordinary save. [Unsupported] is API 21/22,
     * where the key lives in the Room column instead.
     */
    sealed interface ReadResult {
        data class Value(val key: String) : ReadResult
        object Empty : ReadResult
        object Unreadable : ReadResult
        object Unsupported : ReadResult
    }

    /** Written by [AgeKeyMigration] once the move has completed. */
    const val MIGRATED_KEY = "__migrated_v3"

    /** Marks a stored value as ciphertext; same form as [SourceCrypto]. */
    private const val PREFIX = "enc:v1:"

    /**
     * Written by 1.7.41/1.7.42 when the user cleared a key but the
     * legacy copy could not be removed right then. The legacy
     * reader is gone (1.7.43), so nothing writes this any more;
     * reads still honour a stored tombstone as [ReadResult.Empty]
     * so an upgraded install never resurrects a cleared key.
     * Contains a NUL, so it can never be a real key or a
     * ciphertext.
     */
    private const val TOMBSTONE = "\u0000deleted-age-key"

    private const val KEY_ALIAS = "tuxundl_age_keys"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12

    /**
     * Serialises store access within the process. Cross-process
     * access keeps the pre-1.7.41 behaviour: SharedPreferences
     * files are cached per process either way.
     */
    private val lock = Any()

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

    /** Read [uuid]'s key, distinguishing unreadable from empty. */
    fun read(context: Context, uuid: UUID): ReadResult {
        if (!isSupported()) return ReadResult.Unsupported

        return synchronized(lock) { readLocked(context, uuid.toString()) }
    }

    private fun readLocked(context: Context, name: String): ReadResult {
        val stored = newPrefs(context).getString(name, null)
        if (stored == TOMBSTONE) return ReadResult.Empty
        if (stored != null) {
            // A decrypt failure is Unreadable, never Empty: the
            // entry exists, it just cannot be read right now.
            return try {
                val value = decrypt(stored)
                if (value.isNotBlank()) {
                    ReadResult.Value(value)
                } else {
                    ReadResult.Empty
                }
            } catch (e: Exception) {
                Log.w("AgeKeyStore decrypt failed for $name: ${e.message}")
                ReadResult.Unreadable
            }
        }

        return ReadResult.Empty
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

        synchronized(lock) {
            val name = uuid.toString()
            if (key.isNullOrBlank()) {
                deleteLocked(context, name, throwOnFailure = true)
            } else {
                val ciphertext = try {
                    encrypt(key)
                } catch (e: Exception) {
                    throw IllegalStateException("AgeKeyStore unavailable", e)
                }
                if (!newPrefs(context).edit().putString(name, ciphertext).commit()) {
                    throw IllegalStateException("AgeKeyStore write failed for $uuid")
                }
            }
        }
    }

    /**
     * Best-effort delete of [uuid]'s entry (profile deleted). Never
     * throws: a profile delete must not fail because the Keystore is
     * having a bad day. A failed delete only leaves an orphan key that
     * no subscription references any more.
     */
    fun remove(context: Context, uuid: UUID) {
        if (!isSupported()) return

        try {
            synchronized(lock) {
                deleteLocked(context, uuid.toString(), throwOnFailure = false)
            }
        } catch (e: Exception) {
            Log.w("AgeKeyStore remove failed for $uuid: ${e.message}")
        }
    }

    /** Deletes [name] from the store. */
    private fun deleteLocked(context: Context, name: String, throwOnFailure: Boolean) {
        if (!newPrefs(context).edit().remove(name).commit() && throwOnFailure) {
            throw IllegalStateException("AgeKeyStore write failed for $name")
        }
    }

    /**
     * Whether [AgeKeyMigration]'s Room-to-store move already ran:
     * the marker in the store. (Pre-1.7.41 installs carried the
     * marker in the legacy file; 1.7.41/1.7.42 drained it into
     * the new store, so by 1.7.43 the new store is the only
     * place it can be.)
     */
    fun isMigrated(context: Context): Boolean {
        if (!isSupported()) return false

        return synchronized(lock) {
            newPrefs(context).getString(MIGRATED_KEY, null) == "1"
        }
    }

    /** Records [AgeKeyMigration]'s move in the new store. */
    fun markMigrated(context: Context): Boolean {
        if (!isSupported()) return false

        return synchronized(lock) {
            try {
                newPrefs(context).edit().putString(MIGRATED_KEY, "1").commit()
            } catch (e: Exception) {
                Log.w("AgeKeyStore marker write failed: ${e.message}")
                false
            }
        }
    }

    private fun newPrefs(context: Context): SharedPreferences =
        context.applicationContext
            .getSharedPreferences(NEW_FILE_NAME, Context.MODE_PRIVATE)

    /** Plaintext key -> stored form. Throws on Keystore failure. */
    private fun encrypt(plain: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            throw IllegalStateException("AgeKeyStore needs API 23+")
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))

        return PREFIX + Base64.encodeToString(iv + body, Base64.NO_WRAP)
    }

    /** Stored form -> plaintext key. Throws on any failure. */
    private fun decrypt(stored: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            throw IllegalStateException("AgeKeyStore needs API 23+")
        }
        require(stored.startsWith(PREFIX)) { "not an AgeKeyStore ciphertext" }

        val raw = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
        require(raw.size > IV_BYTES) { "ciphertext too short" }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(GCM_TAG_BITS, raw, 0, IV_BYTES),
        )

        return String(
            cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES),
            StandardCharsets.UTF_8,
        )
    }

    @Volatile
    private var cachedKey: SecretKey? = null

    /**
     * The Keystore key, generated on first use — the same
     * construction as [SourceCrypto]. An existing alias is never
     * regenerated over: replacing the key would orphan every
     * ciphertext already stored under it.
     */
    @RequiresApi(Build.VERSION_CODES.M)
    private fun key(): SecretKey {
        cachedKey?.let { return it }

        return synchronized(this) {
            cachedKey?.let { return@synchronized it }

            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
            }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            val key = existing ?: run {
                val generator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    "AndroidKeyStore",
                )
                generator.init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or
                            KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(
                            KeyProperties.ENCRYPTION_PADDING_NONE
                        )
                        .setKeySize(256)
                        .build()
                )
                generator.generateKey()

                // Re-read the alias instead of trusting the
                // generated handle: if another process generated
                // first, the stored entry is the one future
                // launches will find, so encrypt under that.
                keyStore.getKey(KEY_ALIAS, null) as? SecretKey
                    ?: throw IllegalStateException("age key missing after generate")
            }

            cachedKey = key
            key
        }
    }
}
