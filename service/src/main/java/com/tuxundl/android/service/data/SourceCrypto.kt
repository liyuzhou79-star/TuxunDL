package com.tuxundl.android.service.data

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import com.tuxundl.android.common.log.Log
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * #71: encryption for the subscription `source` column (the link
 * usually carries a token) in the Room `imported` / `pending`
 * tables. This is the single place that knows the stored form:
 *
 * - stored ciphertext: [PREFIX] + Base64(iv || AES-256-GCM output),
 *   key in the Android Keystore under [KEY_ALIAS] — the same
 *   Keystore AES-GCM family [AgeKeyStore] uses for Age keys, but
 *   the ciphertext stays in the Room column, so a temporarily
 *   unavailable Keystore can never separate a subscription from
 *   its source.
 * - stored plaintext: anything without [PREFIX] — a pre-#71 row
 *   not yet swept by [SourceMigration], an API 21/22 row, or a
 *   row written while the Keystore was unavailable. A valid
 *   source never starts with [PREFIX]: the only accepted schemes
 *   are http / https / content (see ProfileProcessor's field
 *   validation), so the prefix cannot collide with a real link.
 *
 * API 21/22 boundary (same as Age keys): Keystore AES needs
 * API 23+, so [encrypt] returns the plaintext unchanged there and
 * the column keeps the old behaviour. On API 23+ an encryption
 * failure also degrades to plaintext instead of failing the save
 * — the subscription is never lost because the Keystore had a
 * bad day, and [SourceMigration]'s next sweep retries the row.
 *
 * Decryption failure is the dangerous direction: it must never
 * be mistaken for "the user cleared the link". [decrypt] returns
 * the [KEEP_EXISTING] sentinel, mirroring [AgeKeyStore.KEEP_EXISTING]:
 * ProfileManager.patch recognises it and keeps the stored
 * ciphertext verbatim, and the fetch paths refuse it loudly
 * instead of fetching a sentinel. The ciphertext itself is left
 * untouched, so a later launch with a healthy Keystore reads the
 * real link again.
 */
object SourceCrypto {
    /** Marks a stored value as ciphertext; see the class doc. */
    const val PREFIX = "enc:v1:"

    /**
     * Sentinel for "the stored source could not be decrypted,
     * leave it exactly as it is" (see the class doc). Contains a
     * NUL, so it can never be a typed or pasted link.
     */
    const val KEEP_EXISTING = "\u0000keep-existing-source"

    private const val KEY_ALIAS = "tuxundl_profile_source"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12

    /** Same API boundary as [AgeKeyStore]. */
    fun isSupported(): Boolean = AgeKeyStore.isSupported()

    fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    /**
     * Plaintext link -> stored form. Idempotent: an already
     * encrypted value (verbatim copies between the imported and
     * pending rows) and the empty source of a File profile pass
     * through unchanged. Never throws on a Keystore failure —
     * the plaintext is stored and [SourceMigration] retries.
     */
    fun encrypt(plain: String): String {
        if (plain.isEmpty() || isEncrypted(plain)) return plain

        // The sentinel is an instruction to patch(), never a
        // value to store; reaching here with it is a caller bug
        // (e.g. restoring a backup exported while the source was
        // undecryptable) and must fail that one profile loudly
        // instead of persisting a useless row.
        require(plain != KEEP_EXISTING) { "source is not decryptable" }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return plain

        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = cipher.iv
            val body = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))

            PREFIX + Base64.encodeToString(iv + body, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w("SourceCrypto encrypt failed, storing plaintext for now: ${e.message}")
            plain
        }
    }

    /**
     * Stored form -> plaintext link, or [KEEP_EXISTING] when the
     * value is ciphertext that cannot be decrypted right now
     * (Keystore locked / key gone / corrupt value / API 21/22
     * meeting a ciphertext written by a newer device). Plaintext
     * rows pass through unchanged. Never throws.
     */
    fun decrypt(stored: String): String {
        if (!isEncrypted(stored)) return stored

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return KEEP_EXISTING

        return try {
            val raw = Base64.decode(
                stored.removePrefix(PREFIX),
                Base64.NO_WRAP,
            )
            require(raw.size > IV_BYTES) { "ciphertext too short" }

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key(),
                GCMParameterSpec(GCM_TAG_BITS, raw, 0, IV_BYTES),
            )

            String(
                cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES),
                StandardCharsets.UTF_8,
            )
        } catch (e: Exception) {
            Log.w("SourceCrypto decrypt failed, keeping stored value: ${e.message}")
            KEEP_EXISTING
        }
    }

    @Volatile
    private var cachedKey: SecretKey? = null

    /**
     * The Keystore key, generated on first use. An existing alias
     * is never regenerated over: replacing the key would orphan
     * every ciphertext already stored under it. If the existing
     * key is unusable, callers degrade (encrypt) or sentinel
     * (decrypt) and the stored data survives for a later retry.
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
                    ?: throw IllegalStateException("source key missing after generate")
            }

            cachedKey = key
            key
        }
    }
}
