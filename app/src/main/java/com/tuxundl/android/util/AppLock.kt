package com.tuxundl.android.util

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import com.tuxundl.android.AppLockActivity
import com.tuxundl.android.design.store.UiStore
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * App lock secrets (1.5.0). Only a salted hash of the secret is
 * ever stored (salt + hash live in [UiStore]); the secret itself is
 * never written anywhere. Pattern secrets are the visited dot
 * indices joined by commas, PINs their digit string, passwords the
 * typed text.
 *
 * Since 1.7.26 (audit #15) the hash is PBKDF2-HMAC-SHA256 at the
 * backup envelope's iteration count ([BACKUP_KDF_ITERATIONS]),
 * reusing its [deriveBackupKey]; the stored value is
 * "pbkdf2$<iterations>$<hex>". A bare hex value is a legacy
 * single-round SHA-256 from before 1.7.26: it still verifies, and
 * a successful unlock migrates it to PBKDF2 in place. Failed
 * attempts are counted persistently and, from the fifth failure,
 * secret entry cools down for 30 seconds, doubling per further
 * failure up to a 30-minute cap. Biometric unlock is deliberately
 * not cooled down — it is not guessable online and the system
 * rate-limits it itself; a biometric success clears the count
 * like a correct secret does.
 */
object AppLock {
    const val TYPE_PATTERN = 0
    const val TYPE_PIN = 1
    const val TYPE_PASSWORD = 2

    /** True when a secret is stored and the lock is switched on. */
    fun isConfigured(store: UiStore): Boolean =
        store.appLockEnabled && store.appLockHash.isNotEmpty()

    /**
     * The one FLAG_SECURE decision (1.7.21): the app lock and the
     * anti-screenshot switch share the flag, so either one on sets
     * it and only both off clears it. Every place that adds or
     * clears the flag goes through here — two independent toggles
     * must never fight over the same window flag.
     */
    fun secureFlagEnabled(store: UiStore): Boolean =
        isConfigured(store) || store.privacyAntiScreenshot

    /** Store a new secret (setup and change both go through here). */
    fun setSecret(store: UiStore, type: Int, secret: String) {
        val salt = newSalt()
        store.appLockSalt = salt.toHex()
        store.appLockHash = pbkdf2Hash(salt, secret)
        store.appLockType = type
        store.appLockEnabled = true
        recordSuccess(store)
    }

    /**
     * Constant-time check of a candidate against the stored hash.
     * A legacy SHA-256 hash that matches is migrated to PBKDF2
     * (fresh salt) before returning; if that write fails the legacy
     * hash stays and the unlock still succeeds — migration must
     * never lock the owner out.
     */
    fun verify(store: UiStore, secret: String): Boolean {
        val stored = store.appLockHash
        if (stored.isEmpty()) return false

        val salt = store.appLockSalt.hexToBytes() ?: return false

        return if (stored.startsWith(PBKDF2_PREFIX)) {
            val iterations = stored
                .removePrefix(PBKDF2_PREFIX)
                .substringBefore('$')
                .toIntOrNull()
                ?.takeIf { it in 1..MAX_KDF_ITERATIONS }
                ?: return false
            val expected = stored.substringAfterLast('$')
            val candidate = deriveBackupKey(secret, salt, iterations).toHex()
            MessageDigest.isEqual(
                candidate.toByteArray(Charsets.UTF_8),
                expected.toByteArray(Charsets.UTF_8),
            )
        } else {
            val candidate = legacyHash(store.appLockSalt, secret)
            val matches = MessageDigest.isEqual(
                candidate.toByteArray(Charsets.UTF_8),
                stored.toByteArray(Charsets.UTF_8),
            )
            if (matches) {
                runCatching {
                    val freshSalt = newSalt()
                    store.appLockSalt = freshSalt.toHex()
                    store.appLockHash = pbkdf2Hash(freshSalt, secret)
                }
            }
            matches
        }
    }

    /**
     * Length of the stored PIN, 0 when unknown (#143). Only the
     * length (4–6) is kept, never any digit: the lock screen needs
     * it to give wrong-PIN feedback the moment a guess reaches the
     * set length, instead of staying silent until a sixth digit.
     * Locks set before this existed report 0 until the next
     * successful unlock or setup records the length.
     */
    fun pinLength(context: Context): Int =
        metaPrefs(context).getInt(KEY_PIN_LENGTH, 0)

    /** Record the PIN length after setup or a successful unlock. */
    fun recordPinLength(context: Context, length: Int) {
        metaPrefs(context).edit().putInt(KEY_PIN_LENGTH, length).apply()
    }

    /** Forget the PIN length (non-PIN secret set, or lock removed). */
    fun clearPinLength(context: Context) {
        metaPrefs(context).edit().remove(KEY_PIN_LENGTH).apply()
    }

    private fun metaPrefs(context: Context) =
        context.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)

    /** Remove the lock entirely (only after verifying the old secret). */
    fun clear(store: UiStore) {
        store.appLockEnabled = false
        store.appLockHash = ""
        store.appLockSalt = ""
        recordSuccess(store)
    }

    /**
     * Count one failed attempt (persisted) and arm the cooldown
     * once failures reach [FAILURES_BEFORE_COOLDOWN]: 30 seconds,
     * doubling per further failure, capped at [MAX_COOLDOWN_MS].
     * Returns the cooldown now in force, in seconds (0 = none).
     * Callers count finished attempts only — the PIN pad's
     * intermediate length checks are counted by the lock screen
     * itself, since a wrong 4-digit prefix is a finished guess of
     * a 4-digit PIN even though entry continues.
     */
    fun recordFailure(store: UiStore): Int {
        val count = store.appLockFailCount + 1
        store.appLockFailCount = count

        if (count < FAILURES_BEFORE_COOLDOWN) return 0

        val doublings = (count - FAILURES_BEFORE_COOLDOWN)
            .coerceAtMost(MAX_COOLDOWN_DOUBLINGS)
        val cooldownMs = (FIRST_COOLDOWN_MS shl doublings)
            .coerceAtMost(MAX_COOLDOWN_MS)
        store.appLockCooldownUntil = System.currentTimeMillis() + cooldownMs
        return cooldownRemainingSeconds(store)
    }

    /** Any successful unlock (secret or biometric) resets the count. */
    fun recordSuccess(store: UiStore) {
        store.appLockFailCount = 0
        store.appLockCooldownUntil = 0L
    }

    /** Seconds of secret-entry cooldown left; 0 when entry is open. */
    fun cooldownRemainingSeconds(store: UiStore): Int {
        val remainingMs = store.appLockCooldownUntil -
            System.currentTimeMillis()
        if (remainingMs <= 0L) return 0
        return ((remainingMs + 999L) / 1000L).toInt()
    }

    private const val PBKDF2_PREFIX = "pbkdf2\$"

    private const val META_PREFS = "app_lock_meta"
    private const val KEY_PIN_LENGTH = "pin_length"

    // Same sanity cap the backup envelope applies to a file-supplied
    // iteration count, so a tampered store cannot stall unlock.
    private const val MAX_KDF_ITERATIONS = 2_000_000

    private const val FAILURES_BEFORE_COOLDOWN = 5
    private const val FIRST_COOLDOWN_MS = 30_000L
    private const val MAX_COOLDOWN_MS = 30L * 60_000L

    // 30s doubled 6 times is 32 minutes, already past the cap.
    private const val MAX_COOLDOWN_DOUBLINGS = 6

    private fun newSalt(): ByteArray =
        ByteArray(16).also { SecureRandom().nextBytes(it) }

    private fun pbkdf2Hash(salt: ByteArray, secret: String): String =
        PBKDF2_PREFIX + BACKUP_KDF_ITERATIONS + "\$" +
            deriveBackupKey(secret, salt, BACKUP_KDF_ITERATIONS).toHex()

    /** Pre-1.7.26 hash, kept only to verify (and migrate) old stores. */
    private fun legacyHash(salt: String, secret: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$salt:$secret".toByteArray(Charsets.UTF_8))
            .toHex()

    private fun String.hexToBytes(): ByteArray? {
        if (length % 2 != 0) return null
        return runCatching {
            ByteArray(length / 2) { i ->
                substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }
}

/**
 * The app-lock gate (1.5.0). Watches activity starts/stops for the
 * whole process: a cold start begins locked; when the app has spent
 * longer than the user's chosen timeout in the background, the next
 * foreground activity is covered by [AppLockActivity] before the
 * user can interact. Unlocking (or setting/changing the secret in
 * settings) clears [locked] for this session; backgrounding re-arms
 * it according to the timeout (0 minutes = at once).
 *
 * While the lock is configured, every activity also gets
 * FLAG_SECURE: the recents list shows a blank card and screenshots
 * are blocked, so the lock cannot be peeked around.
 */
object AppLockManager {
    @Volatile
    var locked: Boolean = false
        private set

    @Volatile
    private var backgroundedAtMs = 0L

    @Volatile
    private var lockScreenAlive = false

    private var startedCount = 0

    fun attach(application: Application) {
        locked = AppLock.isConfigured(UiStore(application))

        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(
                    activity: Activity,
                    savedInstanceState: Bundle?,
                ) {
                    if (activity is AppLockActivity) {
                        lockScreenAlive = true
                    } else if (AppLock.secureFlagEnabled(UiStore(activity))) {
                        activity.window.addFlags(
                            WindowManager.LayoutParams.FLAG_SECURE,
                        )
                    }
                }

                override fun onActivityStarted(activity: Activity) {
                    if (activity is AppLockActivity) return

                    startedCount++
                    if (startedCount == 1) onForeground(activity)
                }

                override fun onActivityStopped(activity: Activity) {
                    if (activity is AppLockActivity) return

                    startedCount--
                    if (startedCount == 0) onBackground(activity)
                }

                override fun onActivityDestroyed(activity: Activity) {
                    if (activity is AppLockActivity) {
                        lockScreenAlive = false
                    }
                }

                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(
                    activity: Activity,
                    outState: Bundle,
                ) = Unit
            },
        )
    }

    /** Successful unlock from the lock screen. */
    fun onUnlocked() {
        locked = false
        backgroundedAtMs = 0L
    }

    /** The secret was just set or changed in settings by its owner. */
    fun onSecretChanged() {
        locked = false
        backgroundedAtMs = 0L
    }

    /** The lock was turned off in settings. */
    fun onLockDisabled() {
        locked = false
        backgroundedAtMs = 0L
    }

    /**
     * Add or clear FLAG_SECURE on every live activity after the lock
     * or the anti-screenshot switch is toggled in settings, so the
     * change applies without waiting for activities to be recreated.
     */
    fun refreshSecureFlags() {
        ApplicationObserver.createdActivities.forEach { activity ->
            if (activity is AppLockActivity) return@forEach

            if (AppLock.secureFlagEnabled(UiStore(activity))) {
                activity.window.addFlags(
                    WindowManager.LayoutParams.FLAG_SECURE,
                )
            } else {
                activity.window.clearFlags(
                    WindowManager.LayoutParams.FLAG_SECURE,
                )
            }
        }
    }

    private fun onForeground(activity: Activity) {
        val store = UiStore(activity)
        if (!AppLock.isConfigured(store)) {
            locked = false
            return
        }

        val backgroundedAt = backgroundedAtMs
        if (!locked && backgroundedAt > 0L) {
            val relockMs = store.appLockRelockMinutes.toLong() * 60_000L
            if (SystemClock.elapsedRealtime() - backgroundedAt >= relockMs) {
                locked = true
            }
        }
        backgroundedAtMs = 0L

        if (locked && !lockScreenAlive) {
            activity.startActivity(
                Intent(activity, AppLockActivity::class.java),
            )
        }
    }

    private fun onBackground(activity: Activity) {
        val store = UiStore(activity)
        backgroundedAtMs = SystemClock.elapsedRealtime()

        // "Immediately" arms the lock the moment the app leaves the
        // foreground; the timed options are judged on return.
        if (AppLock.isConfigured(store) &&
            store.appLockRelockMinutes == 0
        ) {
            locked = true
        }
    }
}
