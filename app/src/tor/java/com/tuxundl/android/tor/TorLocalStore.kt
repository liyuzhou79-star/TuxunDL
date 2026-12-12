package com.tuxundl.android.tor

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import com.tuxundl.android.R
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray

/**
 * Region choices for the Tor page. [severeNetwork] marks the
 * built-in list of places where the network is heavily filtered;
 * there the smart chain is not offered (it would burn its attempts
 * in a fixed order the filter can fingerprint) and the page
 * defaults to a manual transport instead. Data-driven: add or
 * remove entries here and the picker follows.
 */
enum class TorRegion(val labelRes: Int, val severeNetwork: Boolean) {
    MAINLAND(R.string.tor_region_mainland, true),
    HONG_KONG(R.string.tor_region_hong_kong, false),
    TAIWAN(R.string.tor_region_taiwan, false),
    JAPAN(R.string.tor_region_japan, false),
    USA(R.string.tor_region_usa, false),
    EUROPE(R.string.tor_region_europe, false),
    IRAN(R.string.tor_region_iran, true),
    RUSSIA(R.string.tor_region_russia, true),
    BELARUS(R.string.tor_region_belarus, true),
    TURKMENISTAN(R.string.tor_region_turkmenistan, true),
    NORTH_KOREA(R.string.tor_region_north_korea, true),
    OTHER(R.string.tor_region_other, false);

    companion object {
        /** Picker order: common choices first. */
        val ordered: List<TorRegion> = listOf(
            MAINLAND, HONG_KONG, TAIWAN, JAPAN, USA, EUROPE,
            IRAN, RUSSIA, BELARUS, TURKMENISTAN, NORTH_KOREA, OTHER
        )
    }
}

/**
 * Small on-device store for the Tor page: the chosen region and
 * the user's custom bridge lines.
 *
 * Bridge lines are sensitive (a published bridge gets blocked
 * fast, and the line itself proves which bridge was used), so
 * they are stored encrypted. Since 1.7.42 (security-crypto
 * migration step 2, same construction as AgeKeyStore step 1)
 * new writes go to a plain SharedPreferences file
 * ([NEW_PREFS]) whose single value is [PREFIX] +
 * Base64(iv || AES-256-GCM output) under a Keystore key
 * ([KEY_ALIAS]). The pre-1.7.42 EncryptedSharedPreferences file
 * ([ENCRYPTED_PREFS]) and any pre-1.7.28 plaintext copy are
 * read-only legacy: [loadBridges] falls back to them when the
 * new store has no entry and drains them over — copied, read
 * back and verified before the legacy copy is removed, so a
 * failed migration loses nothing and retries next open. A
 * fresh install never touches the deprecated library: no
 * legacy file, no open. The region choice is not sensitive
 * and stays in the plain preferences.
 *
 * Boundaries, stated plainly:
 * - API 21/22: Keystore AES needs API 23+, so bridges fall
 *   back to the plain preferences there (the old behaviour),
 *   exactly like AgeKeyStore's boundary.
 * - If the Keystore is unavailable on a supported device,
 *   reads fall back to any legacy/plaintext copy still
 *   present and writes go to the plain preferences rather
 *   than crashing the page or silently dropping the user's
 *   bridges; the next successful encrypted open migrates and
 *   deletes that copy again. (Pre-existing TorLocalStore
 *   boundary, unchanged by the migration.)
 */
object TorLocalStore {

    private const val PREFS = "tor_local_store"
    private const val ENCRYPTED_PREFS = "tor_bridges_encrypted"
    private const val NEW_PREFS = "tor_bridges_v2"
    private const val KEY_REGION = "region"
    private const val KEY_BRIDGES = "bridges"
    private const val MAX_BRIDGES = 50

    /** Marks a stored value as ciphertext; same form as AgeKeyStore. */
    private const val PREFIX = "enc:v1:"
    private const val KEY_ALIAS = "tuxundl_tor_bridges"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12

    /** Serialises bridge access within the process. */
    private val lock = Any()

    @Volatile
    private var legacyPrefs: SharedPreferences? = null

    @Volatile
    private var legacyUnavailable = false

    /**
     * True once this process knows the legacy file holds no
     * bridges (never existed, or fully drained): reads then
     * skip the deprecated library entirely. Safe because
     * nothing in this version writes the legacy file any more.
     */
    @Volatile
    private var legacyDrained = false

    fun loadRegion(context: Context): TorRegion? {
        val name = prefs(context).getString(KEY_REGION, null) ?: return null
        return TorRegion.entries.firstOrNull { it.name == name }
    }

    fun saveRegion(context: Context, region: TorRegion) {
        prefs(context).edit().putString(KEY_REGION, region.name).apply()
    }

    fun loadBridges(context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return parseBridges(prefs(context).getString(KEY_BRIDGES, null))
        }
        return synchronized(lock) { loadBridgesLocked(context) }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun loadBridgesLocked(context: Context): List<String> {
        val stored = newPrefs(context).getString(KEY_BRIDGES, null)
        if (stored != null) {
            try {
                return parseBridges(decrypt(stored))
            } catch (e: Exception) {
                // New copy unreadable right now: serve any legacy
                // or plaintext copy still present rather than
                // reporting the bridges gone. The ciphertext is
                // left untouched for a later healthy launch.
                Log.w("TorLocalStore", "bridge decrypt failed: ${e.message}")
            }
        }

        val legacy = legacyPrefs(context)
        if (legacy != null) {
            val raw = try {
                legacy.getString(KEY_BRIDGES, null)
            } catch (e: Exception) {
                Log.w("TorLocalStore", "legacy bridge read failed: ${e.message}")
                null
            }
            if (raw != null) {
                if (stored == null) {
                    // Dual-read drain: move over, verified, then
                    // the legacy copy goes. Failure keeps it.
                    if (writeNewLocked(context, raw)) {
                        if (legacy.edit().remove(KEY_BRIDGES).commit()) {
                            legacyDrained = true
                        }
                        prefs(context).edit().remove(KEY_BRIDGES).commit()
                    }
                }
                return parseBridges(raw)
            }
            legacyDrained = true
        }

        val plainRaw = prefs(context).getString(KEY_BRIDGES, null)
        if (plainRaw != null && stored == null) {
            // Pre-1.7.28 plaintext: drain into the new store,
            // delete the plaintext only after verified copy.
            if (writeNewLocked(context, plainRaw)) {
                prefs(context).edit().remove(KEY_BRIDGES).commit()
            }
        }
        return parseBridges(plainRaw)
    }

    private fun parseBridges(raw: String?): List<String> {
        if (raw == null) return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).map { array.getString(it) }
                .filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Remember every bridge line in [text]; returns the new list. */
    fun addBridges(context: Context, text: String): List<String> {
        val incoming = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (incoming.isEmpty()) return loadBridges(context)
        val merged = (loadBridges(context) + incoming).distinct().takeLast(MAX_BRIDGES)
        saveBridges(context, merged)
        return merged
    }

    fun removeBridge(context: Context, line: String): List<String> {
        val kept = loadBridges(context).filter { it != line }
        saveBridges(context, kept)
        return kept
    }

    private fun saveBridges(context: Context, bridges: List<String>) {
        val array = JSONArray()
        bridges.forEach { array.put(it) }
        val raw = array.toString()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            prefs(context).edit().putString(KEY_BRIDGES, raw).apply()
            return
        }
        synchronized(lock) {
            if (writeNewLocked(context, raw)) {
                // No plaintext or legacy copy may survive the
                // write, or a later fallback read could serve
                // stale bridges (or resurrect deleted ones).
                prefs(context).edit().remove(KEY_BRIDGES).commit()
                legacyPrefs(context)?.edit()?.remove(KEY_BRIDGES)?.commit()
                return
            }
            Log.w("TorLocalStore", "encrypted bridge write failed, using plain")
            // Plain fallback (pre-existing boundary): the plain
            // copy is now the newest, so the stale new-store
            // entry must go or reads would prefer it.
            if (prefs(context).edit().putString(KEY_BRIDGES, raw).commit()) {
                newPrefs(context).edit().remove(KEY_BRIDGES).commit()
                legacyPrefs(context)?.edit()?.remove(KEY_BRIDGES)?.commit()
            }
        }
    }

    /**
     * Encrypts [raw] into the new store and verifies the read
     * back decrypts identical. False leaves prior state as the
     * caller found it (a bad copy is rolled back).
     */
    @RequiresApi(Build.VERSION_CODES.M)
    private fun writeNewLocked(context: Context, raw: String): Boolean {
        return try {
            val prefs = newPrefs(context)
            if (!prefs.edit().putString(KEY_BRIDGES, encrypt(raw)).commit()) {
                Log.w("TorLocalStore", "bridge write failed")
                return false
            }
            val readBack = prefs.getString(KEY_BRIDGES, null)
            if (readBack == null || decrypt(readBack) != raw) {
                prefs.edit().remove(KEY_BRIDGES).commit()
                Log.w("TorLocalStore", "bridge write readback mismatch")
                return false
            }
            true
        } catch (e: Exception) {
            Log.w("TorLocalStore", "bridge encrypt failed: ${e.message}")
            false
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun newPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(NEW_PREFS, Context.MODE_PRIVATE)

    @RequiresApi(Build.VERSION_CODES.M)
    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        return PREFIX + Base64.encodeToString(iv + body, Base64.NO_WRAP)
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun decrypt(stored: String): String {
        require(stored.startsWith(PREFIX)) { "not ciphertext" }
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
     * The Keystore key, generated on first use. An existing
     * alias is never regenerated over: replacing the key would
     * orphan every ciphertext already stored under it.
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
                // Re-read the alias: if another process generated
                // first, the stored entry is the one future
                // launches will find, so encrypt under that.
                keyStore.getKey(KEY_ALIAS, null) as? SecretKey
                    ?: throw IllegalStateException("bridge key missing after generate")
            }
            cachedKey = key
            key
        }
    }

    /**
     * Opens the pre-1.7.42 EncryptedSharedPreferences file for
     * dual-read, or null when it never existed / already
     * drained / cannot be opened right now. Never throws.
     *
     * Opened reflectively on purpose: androidx.security.crypto
     * is declared by the :service module (AgeKeyStore legacy
     * reader), which puts it on this app's runtime classpath
     * but not its compile classpath. The construction is
     * exactly the pre-1.7.42 one — MasterKey AES256_GCM, key
     * scheme AES256_SIV, value scheme AES256_GCM. This reader
     * and the dependency go away together in the step after
     * this migration has shipped (see design card).
     */
    private fun legacyPrefs(context: Context): SharedPreferences? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        if (legacyDrained) return null
        legacyPrefs?.let { return it }
        if (legacyUnavailable) return null
        val appContext = context.applicationContext
        val legacyFile = File(
            File(appContext.filesDir.parentFile, "shared_prefs"),
            "$ENCRYPTED_PREFS.xml",
        )
        if (!legacyFile.exists()) {
            legacyDrained = true
            return null
        }
        return try {
            val keySchemeClass =
                Class.forName("androidx.security.crypto.MasterKey\$KeyScheme")
            val aes256Gcm = keySchemeClass.enumConstants
                .first { (it as Enum<*>).name == "AES256_GCM" }
            val builderClass =
                Class.forName("androidx.security.crypto.MasterKey\$Builder")
            val builder = builderClass
                .getConstructor(Context::class.java)
                .newInstance(appContext)
            builderClass
                .getMethod("setKeyScheme", keySchemeClass)
                .invoke(builder, aes256Gcm)
            val masterKey = builderClass.getMethod("build").invoke(builder)

            val keyEncryptionClass = Class.forName(
                "androidx.security.crypto.EncryptedSharedPreferences" +
                    "\$PrefKeyEncryptionScheme"
            )
            val valueEncryptionClass = Class.forName(
                "androidx.security.crypto.EncryptedSharedPreferences" +
                    "\$PrefValueEncryptionScheme"
            )
            val aes256Siv = keyEncryptionClass.enumConstants
                .first { (it as Enum<*>).name == "AES256_SIV" }
            val valueAes256Gcm = valueEncryptionClass.enumConstants
                .first { (it as Enum<*>).name == "AES256_GCM" }
            val masterKeyClass =
                Class.forName("androidx.security.crypto.MasterKey")
            val created = Class.forName(
                "androidx.security.crypto.EncryptedSharedPreferences"
            ).getMethod(
                "create",
                Context::class.java,
                String::class.java,
                masterKeyClass,
                keyEncryptionClass,
                valueEncryptionClass
            ).invoke(
                null,
                appContext,
                ENCRYPTED_PREFS,
                masterKey,
                aes256Siv,
                valueAes256Gcm
            ) as SharedPreferences
            legacyPrefs = created
            created
        } catch (e: Exception) {
            // Includes InvocationTargetException wrapping a broken
            // Keystore. Remember for this process so every bridge
            // read does not retry a failing Keystore; the plain
            // fallback keeps the page working and the legacy
            // copy stays for the next launch.
            Log.w("TorLocalStore", "legacy store unavailable: ${e.message}")
            legacyUnavailable = true
            null
        }
    }
}
