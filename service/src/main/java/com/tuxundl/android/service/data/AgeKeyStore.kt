package com.tuxundl.android.service.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.tuxundl.android.common.log.Log
import java.io.File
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
 * The old [EncryptedSharedPreferences] file ([FILE_NAME]) is now
 * read-only legacy: [read] falls back to it when the new store has
 * no entry and migrates that entry over on the spot, and
 * [migrateLegacy] (run at database init via [AgeKeyMigration])
 * drains the whole file — every entry is copied, read back and
 * verified before its legacy copy is removed, so a failed
 * migration loses nothing and simply retries on the next launch
 * while dual-read keeps working. A fresh install never touches
 * the deprecated library at all: no legacy file, no open.
 *
 * The dependency cannot be dropped yet, for two reasons outside
 * this file: the legacy reader above, and TorLocalStore in the
 * app module, which still opens its own EncryptedSharedPreferences
 * (`tor_bridges_encrypted`) reflectively off this module's runtime
 * classpath. Next step: move TorLocalStore to the same Keystore
 * AES-GCM construction with its own dual-read, then delete the
 * security-crypto dependency, both `overrideLibrary` manifest
 * lines and the legacy reader here. Until then the library stays
 * declared in :service and is only ever touched behind an
 * SDK_INT >= 23 check, for reading pre-1.7.41 data.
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
    /** Pre-1.7.41 EncryptedSharedPreferences file; read-only now. */
    const val FILE_NAME = "age_keys"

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
     * entry could not be decrypted, or only a legacy copy exists
     * and the legacy store could not be opened) must never be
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
     * Written when the user cleared a key but the legacy copy
     * could not be removed right then (legacy store unavailable):
     * reads report [ReadResult.Empty] and ignore the legacy entry
     * instead of resurrecting the cleared key, and [migrateLegacy]
     * deletes the legacy copy when it next gets in. Contains a
     * NUL, so it can never be a real key or a ciphertext.
     */
    private const val TOMBSTONE = "\u0000deleted-age-key"

    private const val KEY_ALIAS = "tuxundl_age_keys"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12

    /**
     * Serialises store access within the process, so the legacy
     * drain can never overwrite a key written a moment earlier
     * (or resurrect one just cleared). Cross-process access keeps
     * the pre-1.7.41 behaviour: SharedPreferences files are cached
     * per process either way, EncryptedSharedPreferences included.
     */
    private val lock = Any()

    /**
     * True once this process knows the legacy file holds no Age
     * entries (never existed, or fully drained): reads then skip
     * the deprecated library entirely. Safe because nothing in
     * this version writes the legacy file any more.
     */
    @Volatile
    private var legacyDrained = false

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
            // The new store is authoritative once it has an entry:
            // a decrypt failure is Unreadable, never a fall-back to
            // a possibly stale legacy copy of an older key.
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

        return when (val legacy = openLegacy(context)) {
            LegacyOpen.Absent -> ReadResult.Empty
            LegacyOpen.Unavailable -> ReadResult.Unreadable
            is LegacyOpen.Opened -> try {
                val value = legacy.prefs.getString(name, null)
                    ?.takeIf { it.isNotBlank() }
                if (value == null) {
                    ReadResult.Empty
                } else {
                    // Dual-read: hand the key out now, move it to
                    // the new store best-effort. A failed move
                    // keeps the legacy copy for the next attempt.
                    migrateEntryLocked(context, legacy.prefs, name, value)
                    ReadResult.Value(value)
                }
            } catch (e: Exception) {
                Log.w("AgeKeyStore legacy read failed for $name: ${e.message}")
                ReadResult.Unreadable
            }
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
                // The new copy wins every read from here on; the
                // legacy copy is stale residue. Best-effort: if it
                // survives, migrateLegacy removes it later.
                removeLegacyEntryLocked(context, name)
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

    /**
     * Deletes [name] from both stores. The legacy copy goes first;
     * if it cannot be removed right now, a [TOMBSTONE] in the new
     * store makes the deletion effective anyway (reads ignore the
     * legacy residue) instead of letting the cleared key resurrect
     * on the next dual-read.
     */
    private fun deleteLocked(context: Context, name: String, throwOnFailure: Boolean) {
        val legacyGone = removeLegacyEntryLocked(context, name)
        val editor = newPrefs(context).edit()
        if (legacyGone) {
            editor.remove(name)
        } else {
            editor.putString(name, TOMBSTONE)
        }
        if (!editor.commit() && throwOnFailure) {
            throw IllegalStateException("AgeKeyStore write failed for $name")
        }
    }

    /**
     * Drains the legacy EncryptedSharedPreferences file into the
     * new store. Idempotent and best-effort: returns true when the
     * legacy file holds no Age entries any more (or never did),
     * false when something could not be moved and the next launch
     * should retry. Legacy entries are removed only after their
     * new copy has committed and read back identical; an entry
     * whose new copy already exists (written by this version, or
     * a tombstone) is simply dropped from the legacy file, unless
     * that new copy cannot be decrypted — then the legacy copy is
     * the last readable one and stays put.
     */
    fun migrateLegacy(context: Context): Boolean {
        if (!isSupported()) return true

        return synchronized(lock) {
            when (val legacy = openLegacy(context)) {
                LegacyOpen.Absent -> true
                LegacyOpen.Unavailable -> false
                is LegacyOpen.Opened -> migrateLegacyLocked(context, legacy.prefs)
            }
        }
    }

    private fun migrateLegacyLocked(
        context: Context,
        legacy: SharedPreferences,
    ): Boolean {
        return try {
            val all = legacy.all
            val marker = all[MIGRATED_KEY] == "1"
            // Never copy or remove the library's own keyset
            // entries, should getAll ever surface them: they are
            // what makes any not-yet-migrated legacy entry
            // readable at all.
            val entries = all.filterKeys {
                it != MIGRATED_KEY &&
                    !it.startsWith("__androidx_security_crypto_")
            }

            val prefs = newPrefs(context)
            val toCopy = ArrayList<Pair<String, String>>()
            val blocked = HashSet<String>()
            for ((name, value) in entries) {
                if (value !is String) {
                    // Never written by any version of this store;
                    // leave the file untouched rather than guess.
                    Log.w("AgeKeyStore legacy entry $name is not a string, keeping legacy store")
                    return false
                }
                val existing = prefs.getString(name, null)
                when {
                    existing == null ->
                        if (value.isNotBlank()) toCopy.add(name to value)
                    existing == TOMBSTONE -> Unit
                    else -> try {
                        decrypt(existing)
                    } catch (e: Exception) {
                        Log.w(
                            "AgeKeyStore new entry $name undecryptable, " +
                                "keeping its legacy copy: ${e.message}"
                        )
                        blocked.add(name)
                    }
                }
            }

            if (toCopy.isNotEmpty() || (marker && prefs.getString(MIGRATED_KEY, null) != "1")) {
                val editor = prefs.edit()
                for ((name, value) in toCopy) {
                    editor.putString(name, encrypt(value))
                }
                if (marker) editor.putString(MIGRATED_KEY, "1")
                if (!editor.commit()) {
                    Log.w("AgeKeyStore legacy migration write failed, legacy store kept")
                    return false
                }
                for ((name, value) in toCopy) {
                    val readBack = prefs.getString(name, null)
                    if (readBack == null || decrypt(readBack) != value) {
                        Log.w("AgeKeyStore legacy migration readback mismatch for $name")
                        return false
                    }
                }
            }

            // Every entry not blocked now has a verified new copy
            // (or a tombstone, or was blank): the legacy copies go.
            val removable = entries.keys - blocked
            val legacyEditor = legacy.edit()
            for (name in removable) {
                legacyEditor.remove(name)
            }
            if (marker && prefs.getString(MIGRATED_KEY, null) == "1") {
                legacyEditor.remove(MIGRATED_KEY)
            }
            if (!legacyEditor.commit()) {
                Log.w("AgeKeyStore legacy cleanup failed, will retry on next launch")
                return false
            }

            if (blocked.isEmpty()) {
                legacyDrained = true
                if (toCopy.isNotEmpty()) {
                    Log.d("AgeKeyStore migrated ${toCopy.size} Age key(s) off security-crypto")
                }
            }
            blocked.isEmpty()
        } catch (e: Exception) {
            Log.w("AgeKeyStore legacy migration failed, will retry: ${e.message}")
            false
        }
    }

    /** One legacy entry into the new store; see [readLocked]. */
    private fun migrateEntryLocked(
        context: Context,
        legacy: SharedPreferences,
        name: String,
        value: String,
    ) {
        try {
            val prefs = newPrefs(context)
            if (!prefs.edit().putString(name, encrypt(value)).commit()) {
                Log.w("AgeKeyStore entry migration write failed for $name")
                return
            }
            val readBack = prefs.getString(name, null)
            if (readBack == null || decrypt(readBack) != value) {
                // Roll the bad copy back so dual-read keeps serving
                // the legacy value instead of an undecryptable entry.
                prefs.edit().remove(name).commit()
                Log.w("AgeKeyStore entry migration readback mismatch for $name")
                return
            }
            if (!legacy.edit().remove(name).commit()) {
                Log.w("AgeKeyStore legacy cleanup failed for $name")
            }
        } catch (e: Exception) {
            Log.w("AgeKeyStore entry migration failed for $name: ${e.message}")
        }
    }

    /**
     * Whether [AgeKeyMigration]'s Room-to-store move already ran:
     * the marker in the new store, or still only in the legacy
     * file on an install that has not drained yet.
     */
    fun isMigrated(context: Context): Boolean {
        if (!isSupported()) return false

        return synchronized(lock) {
            if (newPrefs(context).getString(MIGRATED_KEY, null) == "1") {
                true
            } else {
                when (val legacy = openLegacy(context)) {
                    is LegacyOpen.Opened -> try {
                        legacy.prefs.getString(MIGRATED_KEY, null) == "1"
                    } catch (e: Exception) {
                        Log.w("AgeKeyStore legacy marker read failed: ${e.message}")
                        false
                    }
                    else -> false
                }
            }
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

    /** The three states the legacy file can be in for a caller. */
    private sealed interface LegacyOpen {
        /** No legacy entries can exist; do not open the library. */
        object Absent : LegacyOpen

        /** A legacy file exists but could not be opened right now. */
        object Unavailable : LegacyOpen

        data class Opened(val prefs: SharedPreferences) : LegacyOpen
    }

    /**
     * Opens the pre-1.7.41 EncryptedSharedPreferences file, or
     * reports it absent/unavailable. Never throws. This is the
     * only place the deprecated library is still touched, and
     * only to read data written before 1.7.41.
     */
    @Suppress("DEPRECATION")
    private fun openLegacy(context: Context): LegacyOpen {
        if (!isSupported()) return LegacyOpen.Absent
        if (legacyDrained) return LegacyOpen.Absent

        val appContext = context.applicationContext
        val file = File(
            appContext.applicationInfo.dataDir,
            "shared_prefs/$FILE_NAME.xml",
        )
        if (!file.exists()) {
            // Fresh install (or the file was already cleaned up):
            // no legacy entry can ever appear, because nothing in
            // this version writes that file.
            legacyDrained = true
            return LegacyOpen.Absent
        }

        return try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            LegacyOpen.Opened(
                EncryptedSharedPreferences.create(
                    appContext,
                    FILE_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            )
        } catch (e: Exception) {
            Log.w("AgeKeyStore legacy store unavailable: ${e.message}")
            LegacyOpen.Unavailable
        }
    }

    /**
     * Removes [name] from the legacy file. True when no legacy
     * copy remains (absent file, or removal committed); false when
     * a copy may still be there.
     */
    private fun removeLegacyEntryLocked(context: Context, name: String): Boolean {
        return when (val legacy = openLegacy(context)) {
            LegacyOpen.Absent -> true
            LegacyOpen.Unavailable -> false
            is LegacyOpen.Opened -> try {
                legacy.prefs.edit().remove(name).commit()
            } catch (e: Exception) {
                Log.w("AgeKeyStore legacy remove failed for $name: ${e.message}")
                false
            }
        }
    }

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
