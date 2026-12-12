package com.tuxundl.android.tor

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.tuxundl.android.R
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
 * since 1.7.28 (#59) they live in EncryptedSharedPreferences —
 * the same MasterKey AES256_GCM setup AgeKeyStore uses — and a
 * plaintext copy left by older versions is migrated over and
 * then deleted. The region choice is not sensitive and stays in
 * the plain preferences.
 *
 * Boundaries, stated plainly:
 * - API 21/22: EncryptedSharedPreferences needs API 23+, so
 *   bridges fall back to the plain preferences there (the old
 *   behaviour), exactly like AgeKeyStore's boundary.
 * - If the Keystore is unavailable on a supported device, reads
 *   fall back to any plaintext copy still present and writes go
 *   to the plain preferences rather than crashing the page or
 *   silently dropping the user's bridges; the next successful
 *   encrypted open migrates and deletes that copy again.
 */
object TorLocalStore {

    private const val PREFS = "tor_local_store"
    private const val ENCRYPTED_PREFS = "tor_bridges_encrypted"
    private const val KEY_REGION = "region"
    private const val KEY_BRIDGES = "bridges"
    private const val MAX_BRIDGES = 50

    @Volatile
    private var encryptedPrefs: SharedPreferences? = null

    @Volatile
    private var encryptedUnavailable = false

    fun loadRegion(context: Context): TorRegion? {
        val name = prefs(context).getString(KEY_REGION, null) ?: return null
        return TorRegion.entries.firstOrNull { it.name == name }
    }

    fun saveRegion(context: Context, region: TorRegion) {
        prefs(context).edit().putString(KEY_REGION, region.name).apply()
    }

    fun loadBridges(context: Context): List<String> {
        val encrypted = encryptedPrefs(context)
        if (encrypted != null) {
            migratePlaintextBridges(context, encrypted)
            return parseBridges(encrypted.getString(KEY_BRIDGES, null))
        }
        return parseBridges(prefs(context).getString(KEY_BRIDGES, null))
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

    /**
     * One-time move of pre-1.7.28 plaintext bridges into the
     * encrypted store. The plaintext key is removed only after
     * the encrypted write commits and reads back identical, so a
     * failed migration loses nothing and retries next open.
     */
    private fun migratePlaintextBridges(
        context: Context,
        encrypted: SharedPreferences
    ) {
        val plain = prefs(context)
        val raw = plain.getString(KEY_BRIDGES, null) ?: return
        val existing = encrypted.getString(KEY_BRIDGES, null)
        if (existing == null) {
            if (!encrypted.edit().putString(KEY_BRIDGES, raw).commit()) {
                Log.w("TorLocalStore", "bridge migration write failed")
                return
            }
            if (encrypted.getString(KEY_BRIDGES, null) != raw) {
                Log.w("TorLocalStore", "bridge migration readback mismatch")
                return
            }
        }
        // Encrypted copy is in place (just migrated, or already
        // there from an earlier run): the plaintext must go.
        plain.edit().remove(KEY_BRIDGES).commit()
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
        val encrypted = encryptedPrefs(context)
        if (encrypted != null) {
            if (encrypted.edit().putString(KEY_BRIDGES, raw).commit()) {
                // Make sure no plaintext copy survives the write.
                prefs(context).edit().remove(KEY_BRIDGES).apply()
                return
            }
            Log.w("TorLocalStore", "encrypted bridge write failed, using plain")
        }
        prefs(context).edit().putString(KEY_BRIDGES, raw).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Opens the encrypted bridge store, or null on API 21/22 /
     * when the Keystore cannot be used right now. Never throws.
     *
     * Opened reflectively on purpose: androidx.security.crypto is
     * declared by the :service module (AgeKeyStore), which puts
     * it on this app's runtime classpath but not its compile
     * classpath, and the app module does not declare it itself.
     * The construction below is exactly AgeKeyStore's —
     * MasterKey AES256_GCM, key scheme AES256_SIV, value scheme
     * AES256_GCM. If the app module ever declares the dependency
     * directly, replace this with the plain constructor calls.
     */
    private fun encryptedPrefs(context: Context): SharedPreferences? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        encryptedPrefs?.let { return it }
        if (encryptedUnavailable) return null
        return try {
            val appContext = context.applicationContext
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
            encryptedPrefs = created
            created
        } catch (e: Exception) {
            // Includes InvocationTargetException wrapping a broken
            // Keystore. Remember for this process so every bridge
            // read does not retry a failing Keystore; the plain
            // fallback keeps the page working.
            Log.w("TorLocalStore", "encrypted store unavailable: ${e.message}")
            encryptedUnavailable = true
            null
        }
    }
}
