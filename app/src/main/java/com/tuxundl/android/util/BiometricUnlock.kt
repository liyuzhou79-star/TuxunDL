package com.tuxundl.android.util

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import com.tuxundl.android.design.store.UiStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Biometric availability + key binding for the app lock (1.6.1,
 * binding #129).
 *
 * Availability is one question, asked the same way by the settings
 * toggle (which only appears when the answer is yes) and by the
 * lock screen (which only offers the prompt then): can this device
 * authenticate a strong biometric right now — hardware present AND
 * at least one fingerprint / face enrolled? Anything less (no
 * hardware, nothing enrolled, hardware temporarily unavailable)
 * hides the feature completely instead of showing a door that
 * cannot open.
 *
 * Binding (#129): the prompt used to accept any strong biometric
 * the device currently trusts, so someone with the device lock
 * password could enrol a fresh fingerprint and walk through the
 * app lock. Now biometric unlock runs through a Keystore key
 * created with setInvalidatedByBiometricEnrollment(true) and
 * handed to the prompt as a CryptoObject: enrolling or removing a
 * fingerprint/face permanently invalidates the key, the cipher
 * can no longer be initialised, and the lock screen falls back to
 * the secret. The secret path itself is unchanged, and a correct
 * secret (re)creates the binding — which is also how existing
 * users migrate: no bound key yet means "enter your secret once",
 * never a lockout and never a silently auto-created binding that
 * a just-enrolled fingerprint could use.
 */
object BiometricUnlock {

    /** True when a strong biometric can be used immediately. */
    fun isAvailable(context: Context): Boolean {
        return try {
            BiometricManager.from(context).canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG,
            ) == BiometricManager.BIOMETRIC_SUCCESS
        } catch (e: Exception) {
            false
        }
    }

    /** True when the lock screen should offer biometric unlock. */
    fun shouldOffer(context: Context, store: UiStore): Boolean =
        store.appLockBiometric && isAvailable(context)

    /** Where the binding stands, for the lock screen's wording. */
    enum class BindState {
        /** Key present and usable: prompt with its CryptoObject. */
        Ready,

        /** No key yet (first run after the upgrade, or the toggle
         * was just switched on): secret once, then bind. */
        NeedsFirstBind,

        /** Key present but invalidated — the enrolled biometric
         * set changed. Secret once, then rebind. */
        NeedsRebind,

        /** Keystore trouble that is neither of the above; the
         * secret still works, biometric just stays out of it. */
        Unavailable,
    }

    fun bindState(): BindState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            // Auth-bound Keystore keys need API 23+; strong
            // biometrics effectively do too, so this only keeps
            // the promise honest on paper.
            return BindState.Unavailable
        }
        val key = boundKey() ?: return BindState.NeedsFirstBind
        return try {
            newCipher(key)
            BindState.Ready
        } catch (e: KeyPermanentlyInvalidatedException) {
            BindState.NeedsRebind
        } catch (e: Exception) {
            BindState.Unavailable
        }
    }

    /**
     * A cipher initialised with the bound key, ready to wrap in a
     * BiometricPrompt.CryptoObject, or null when [bindState] is
     * not [BindState.Ready]. Initialising does not need the
     * biometric; using the cipher does, which is the point.
     */
    fun prepareCipher(): Cipher? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        val key = boundKey() ?: return null
        return try {
            newCipher(key)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Create the binding after a correct secret. A still-valid
     * existing key is kept as-is (rebinding on every secret unlock
     * would churn the key for nothing); a missing or invalidated
     * one is replaced. Returns false when the key could not be
     * created — the unlock itself already succeeded either way,
     * biometric simply asks for the secret again next time.
     */
    fun bindAfterSecret(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        if (bindState() == BindState.Ready) return true
        return try {
            val keyStore = KeyStore.getInstance(KEYSTORE)
                .apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
            val builder = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE,
                )
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Every use, strong biometric only — not the
                // device credential.
                builder.setUserAuthenticationParameters(
                    0,
                    KeyProperties.AUTH_BIOMETRIC_STRONG,
                )
            } else {
                @Suppress("DEPRECATION")
                builder.setUserAuthenticationValidityDurationSeconds(-1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // The heart of #129: a changed fingerprint/face
                // set kills this key for good.
                builder.setInvalidatedByBiometricEnrollment(true)
            }
            KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                KEYSTORE,
            ).apply { init(builder.build()) }.generateKey()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun boundKey(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance(KEYSTORE)
                .apply { load(null) }
            keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (e: Exception) {
            null
        }
    }

    private fun newCipher(key: SecretKey): Cipher {
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
        }
    }

    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "tuxundl_app_lock_biometric"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
}
