package com.tuxundl.android.util

import android.content.Context
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.ConfigurationOverride
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.CustomDnsSettings
import com.tuxundl.android.service.util.customDnsFile
import com.tuxundl.android.service.util.customDnsStatusFile
import com.tuxundl.android.service.util.importedDir
import com.tuxundl.android.service.util.loadCustomDns
import com.tuxundl.android.service.util.loadInjectStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Snapshot of the DNS anti-leak switch for the settings UI (1.7.22).
 *
 * [customDnsActive] means the custom DNS feature currently owns the
 * server lists, so the preset deliberately did not write them.
 * [notEffective] means the switch is on but the server lists are not
 * actually in effect (the custom DNS injection was skipped/failed,
 * e.g. a flow-style `dns: {...}` profile section) — read from the
 * CustomDns status sidecar, never guessed. [manuallyModified] means
 * the user changed a preset field by hand, which turned the switch
 * off automatically; it clears on the next successful enable.
 * [noProxyTarget] means the switch is on but the active profile
 * gives the core no usable proxy exit to pin DNS dials to (audit
 * #8: MATCH missing, pointing at DIRECT/GLOBAL, or naming nothing
 * the profile defines), so DNS may still go direct — the switch
 * row says so instead of claiming protection it cannot provide.
 */
data class DnsAntiLeakState(
    val enabled: Boolean,
    val customDnsActive: Boolean,
    val notEffective: Boolean,
    val manuallyModified: Boolean,
    val noProxyTarget: Boolean,
)

/**
 * DNS anti-leak (1.7.22, design cards privacy-expansion.md §1 and
 * privacy-1.7.22.md §1): the single decision/operation entry point.
 *
 * Enabling writes a preset into the persist override's DNS section
 * (same store the override settings page edits — no second storage)
 * and turns on TUN DNS hijacking. The fields the preset overwrites
 * are snapshotted first (JSON in UiStore) so disabling restores the
 * exact previous values, including "was unset" (null) and the
 * previous dnsHijacking value.
 *
 * Preset: dns.enable=true, enhanced-mode=fake-ip, respect-rules=true
 * (DNS follows the routing rules through the proxy), nameserver and
 * fallback become DoH lists. proxy-server-nameserver is left alone
 * when the user already set one (node domains must resolve directly,
 * never through the proxy — that would deadlock); when it is unset
 * or empty the preset fills in plain direct resolvers so node domains
 * still resolve outside the tunnel under respect-rules. IPv6 fields
 * are never touched; fake-ip IPv6 follows the existing IPv6 switch.
 *
 * When custom DNS is active it owns nameserver/fallback (it splices
 * them into the profile at load), so the preset does not write those
 * two fields. If custom DNS is later turned off while anti-leak is
 * on, the preset server lists are written then (extending the
 * snapshot with the values they replace) instead of silently leaving
 * the old lists in effect under an "on" switch.
 */
object DnsAntiLeak {
    private val PRESET_NAMESERVER = listOf(
        "https://dns.alidns.com/dns-query",
        "https://doh.pub/dns-query",
    )
    private val PRESET_FALLBACK = listOf(
        "https://dns.alidns.com/dns-query",
        "https://doh.pub/dns-query",
        "https://dns.google/dns-query",
    )

    /** Direct plain resolvers for proxy-server-nameserver when unset. */
    private val PRESET_PROXY_SERVER_NAMESERVER = listOf(
        "223.5.5.5",
        "119.29.29.29",
    )

    private const val FIELD_ENABLE = "enable"
    private const val FIELD_ENHANCED_MODE = "enhancedMode"
    private const val FIELD_RESPECT_RULES = "respectRules"
    private const val FIELD_NAMESERVER = "nameServer"
    private const val FIELD_FALLBACK = "fallback"
    private const val FIELD_PROXY_SERVER_NAMESERVER = "proxyServerNameserver"

    /** Serializes load/setEnabled/checks so they cannot interleave. */
    private val mutex = Mutex()

    /**
     * Previous values of the fields the preset may overwrite.
     * [written] records which fields the preset actually wrote (the
     * server lists are absent while custom DNS owns them, and
     * proxy-server-nameserver is absent when the user's own value was
     * kept); only written fields are restored and manual-checked.
     * A null value means the field was unset before enabling.
     */
    private class Snapshot(
        var dnsHijacking: Boolean,
        val written: MutableSet<String> = mutableSetOf(),
        var enable: Boolean? = null,
        var enhancedMode: String? = null,
        var respectRules: Boolean? = null,
        var nameServer: List<String>? = null,
        var fallback: List<String>? = null,
        var proxyServerNameserver: List<String>? = null,
    )

    suspend fun load(context: Context): DnsAntiLeakState = mutex.withLock {
        reconcileLocked(context, customDnsActiveOverride = null)
        stateLocked(context)
    }

    suspend fun setEnabled(context: Context, enabled: Boolean): DnsAntiLeakState =
        mutex.withLock {
            if (enabled) enableLocked(context) else disableLocked(context)
            stateLocked(context)
        }

    /**
     * Manual-modification check for the override settings page: call
     * after a preset DNS field was edited in [configuration] (the
     * page's in-memory object, persisted by its activity on exit).
     * If anti-leak is on and a written preset field no longer matches
     * the preset, the switch turns itself off, the snapshot is
     * voided and [DnsAntiLeakState.manuallyModified] is set. The
     * user's edited values and the current dnsHijacking value are
     * left exactly as they are — manual control means manual control.
     */
    suspend fun checkManualModification(
        context: Context,
        configuration: ConfigurationOverride,
    ) {
        mutex.withLock {
            val uiStore = UiStore(context)
            if (!uiStore.privacyDnsAntiLeak) return@withLock

            val snapshot = decodeSnapshot(uiStore.privacyDnsAntiLeakSnapshot)
            if (snapshot == null || !matchesPreset(configuration, snapshot.written)) {
                markManuallyModifiedLocked(uiStore)
            }
        }
    }

    /**
     * Hook for the custom DNS page's save path, called with the
     * settings about to be saved. Turning custom DNS on never changes
     * the anti-leak switch (it just takes over the server lists);
     * turning it off while anti-leak is on writes the preset server
     * lists into the override (extending the snapshot) so the switch
     * never claims protection the values no longer provide. A preset
     * field that was changed behind our back is caught the same way
     * as on the override page.
     */
    suspend fun onCustomDnsSaved(context: Context, settings: CustomDnsSettings) {
        mutex.withLock {
            reconcileLocked(context, customDnsActiveOverride = settings.isActive())
        }
    }

    private suspend fun enableLocked(context: Context) {
        val uiStore = UiStore(context)
        val customActive = readCustomDnsActive(context)
        val configuration = withClash { queryOverride(Clash.OverrideSlot.Persist) }

        // Re-enabling while already on (e.g. re-applying the preset)
        // keeps the original snapshot: capturing the current values
        // would snapshot the preset itself and "restore" it later.
        val snapshot = if (uiStore.privacyDnsAntiLeak) {
            decodeSnapshot(uiStore.privacyDnsAntiLeakSnapshot)
        } else {
            null
        } ?: captureSnapshot(context, configuration)

        applyPreset(configuration, customActive, snapshot)
        withClash { patchOverride(Clash.OverrideSlot.Persist, configuration) }
        ServiceStore(context).dnsHijacking = true

        uiStore.privacyDnsAntiLeakSnapshot = encodeSnapshot(snapshot)
        uiStore.privacyDnsAntiLeak = true
        uiStore.privacyDnsAntiLeakManualModified = false
    }

    private suspend fun disableLocked(context: Context) {
        val uiStore = UiStore(context)
        if (!uiStore.privacyDnsAntiLeak) return

        val snapshot = decodeSnapshot(uiStore.privacyDnsAntiLeakSnapshot)
        if (snapshot != null) {
            val configuration = withClash { queryOverride(Clash.OverrideSlot.Persist) }
            restoreSnapshot(configuration, snapshot)
            withClash { patchOverride(Clash.OverrideSlot.Persist, configuration) }
            ServiceStore(context).dnsHijacking = snapshot.dnsHijacking
        }
        // A missing/corrupt snapshot leaves the current values and
        // dnsHijacking untouched; the switch still turns off rather
        // than staying on with nothing to restore from.

        uiStore.privacyDnsAntiLeak = false
        uiStore.privacyDnsAntiLeakSnapshot = ""
    }

    /**
     * Bring the stored switch in line with reality before reporting
     * it: a written preset field that no longer matches (edited on
     * some path that did not call [checkManualModification], override
     * reset, backup restore) turns the switch off as manually
     * modified; custom DNS having been turned off since enabling
     * gets the preset server lists written (snapshot extended).
     */
    private suspend fun reconcileLocked(
        context: Context,
        customDnsActiveOverride: Boolean?,
    ) {
        val uiStore = UiStore(context)
        if (!uiStore.privacyDnsAntiLeak) return

        val snapshot = decodeSnapshot(uiStore.privacyDnsAntiLeakSnapshot)
        if (snapshot == null) {
            markManuallyModifiedLocked(uiStore)
            return
        }

        val customActive = customDnsActiveOverride ?: readCustomDnsActive(context)
        val configuration = withClash { queryOverride(Clash.OverrideSlot.Persist) }

        if (!matchesPreset(configuration, snapshot.written)) {
            markManuallyModifiedLocked(uiStore)
            return
        }

        val serversMissing = FIELD_NAMESERVER !in snapshot.written ||
            FIELD_FALLBACK !in snapshot.written
        if (!customActive && serversMissing) {
            // Custom DNS owned the lists at enable time and no longer
            // does: snapshot what is there now, then write the preset.
            if (FIELD_NAMESERVER !in snapshot.written) {
                snapshot.nameServer = configuration.dns.nameServer
            }
            if (FIELD_FALLBACK !in snapshot.written) {
                snapshot.fallback = configuration.dns.fallback
            }
            applyPreset(configuration, customDnsActive = false, snapshot)
            withClash { patchOverride(Clash.OverrideSlot.Persist, configuration) }
            uiStore.privacyDnsAntiLeakSnapshot = encodeSnapshot(snapshot)
        }
    }

    private fun markManuallyModifiedLocked(uiStore: UiStore) {
        uiStore.privacyDnsAntiLeak = false
        uiStore.privacyDnsAntiLeakSnapshot = ""
        uiStore.privacyDnsAntiLeakManualModified = true
    }

    private suspend fun stateLocked(context: Context): DnsAntiLeakState {
        val uiStore = UiStore(context)
        val enabled = uiStore.privacyDnsAntiLeak
        val customActive = readCustomDnsActive(context)

        // The sidecar only describes the custom DNS injection, so it
        // only makes anti-leak "not effective" while custom DNS owns
        // the server lists. No sidecar (never injected, or last
        // injection applied) means nothing to flag — not a guess.
        val notEffective = enabled && customActive && withContext(Dispatchers.IO) {
            loadInjectStatus(context.customDnsStatusFile()) != null
        }

        val noProxyTarget = enabled && withContext(Dispatchers.IO) {
            !hasUsableProxyTarget(context)
        }

        return DnsAntiLeakState(
            enabled = enabled,
            customDnsActive = customActive,
            notEffective = notEffective,
            manuallyModified = !enabled && uiStore.privacyDnsAntiLeakManualModified,
            noProxyTarget = noProxyTarget,
        )
    }

    /**
     * Audit #8, app-side mirror of the core's pin decision: the
     * core pins DNS dials to the profile's MATCH target only when
     * that target is a real proxy/group the profile defines.
     * Anything else (no active profile, no MATCH, DIRECT/GLOBAL/
     * REJECT, a name the profile never defines — e.g. a provider
     * node) means DNS may still go direct and the UI must say so.
     * Text scan only; an unreadable config counts as unusable
     * rather than guessing protection.
     */
    private fun hasUsableProxyTarget(context: Context): Boolean {
        val uuid = ServiceStore(context).activeProfile ?: return false
        val config = context.importedDir.resolve(uuid.toString())
            .resolve("config.yaml")
        val text = runCatching { config.readText() }.getOrNull()
            ?: return false

        val matchTarget = Regex(
            """(?m)^\s*-\s*['"]?MATCH\s*,\s*([^,'"\s]+)""",
        ).find(text)?.groupValues?.get(1) ?: return false

        if (matchTarget in setOf("DIRECT", "GLOBAL", "REJECT") ||
            '#' in matchTarget
        ) {
            return false
        }

        val definedNames = Regex(
            """(?m)^\s*-?\s*name:\s*['"]?([^'"\n]+?)['"]?\s*$""",
        ).findAll(text).map { it.groupValues[1].trim() }.toSet()

        return matchTarget in definedNames
    }

    private suspend fun readCustomDnsActive(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            loadCustomDns(context.customDnsFile()).isActive()
        }

    /**
     * Custom DNS only owns the server lists when it would actually
     * inject something: on, with at least one list filled in. On but
     * empty injects nothing, so the preset writes its lists instead.
     */
    private fun CustomDnsSettings.isActive(): Boolean =
        enabled && (nameservers.isNotEmpty() || fallback.isNotEmpty())

    private fun captureSnapshot(
        context: Context,
        configuration: ConfigurationOverride,
    ): Snapshot = Snapshot(
        dnsHijacking = ServiceStore(context).dnsHijacking,
        enable = configuration.dns.enable,
        enhancedMode = configuration.dns.enhancedMode?.serialName(),
        respectRules = configuration.dns.respectRules,
        nameServer = configuration.dns.nameServer,
        fallback = configuration.dns.fallback,
        proxyServerNameserver = configuration.dns.proxyServerNameserver,
    )

    /** Write the preset into [configuration], recording written fields. */
    private fun applyPreset(
        configuration: ConfigurationOverride,
        customDnsActive: Boolean,
        snapshot: Snapshot,
    ) {
        val dns = configuration.dns

        dns.enable = true
        snapshot.written += FIELD_ENABLE

        dns.enhancedMode = ConfigurationOverride.DnsEnhancedMode.FakeIp
        snapshot.written += FIELD_ENHANCED_MODE

        dns.respectRules = true
        snapshot.written += FIELD_RESPECT_RULES

        if (!customDnsActive) {
            dns.nameServer = PRESET_NAMESERVER
            snapshot.written += FIELD_NAMESERVER

            dns.fallback = PRESET_FALLBACK
            snapshot.written += FIELD_FALLBACK
        }

        // Keep the user's own proxy-server-nameserver (direct node
        // resolution); only fill in direct resolvers when unset, so
        // respect-rules cannot pull node domains into the tunnel.
        if (dns.proxyServerNameserver.isNullOrEmpty()) {
            dns.proxyServerNameserver = PRESET_PROXY_SERVER_NAMESERVER
            snapshot.written += FIELD_PROXY_SERVER_NAMESERVER
        }
    }

    private fun restoreSnapshot(
        configuration: ConfigurationOverride,
        snapshot: Snapshot,
    ) {
        val dns = configuration.dns

        if (FIELD_ENABLE in snapshot.written) dns.enable = snapshot.enable
        if (FIELD_ENHANCED_MODE in snapshot.written) {
            dns.enhancedMode = snapshot.enhancedMode?.toEnhancedMode()
        }
        if (FIELD_RESPECT_RULES in snapshot.written) {
            dns.respectRules = snapshot.respectRules
        }
        if (FIELD_NAMESERVER in snapshot.written) dns.nameServer = snapshot.nameServer
        if (FIELD_FALLBACK in snapshot.written) dns.fallback = snapshot.fallback
        if (FIELD_PROXY_SERVER_NAMESERVER in snapshot.written) {
            dns.proxyServerNameserver = snapshot.proxyServerNameserver
        }
    }

    /** True when every field the preset wrote still holds its preset value. */
    private fun matchesPreset(
        configuration: ConfigurationOverride,
        written: Set<String>,
    ): Boolean {
        val dns = configuration.dns

        if (FIELD_ENABLE in written && dns.enable != true) return false
        if (FIELD_ENHANCED_MODE in written &&
            dns.enhancedMode != ConfigurationOverride.DnsEnhancedMode.FakeIp
        ) return false
        if (FIELD_RESPECT_RULES in written && dns.respectRules != true) return false
        if (FIELD_NAMESERVER in written && dns.nameServer != PRESET_NAMESERVER) return false
        if (FIELD_FALLBACK in written && dns.fallback != PRESET_FALLBACK) return false
        if (FIELD_PROXY_SERVER_NAMESERVER in written &&
            dns.proxyServerNameserver != PRESET_PROXY_SERVER_NAMESERVER
        ) return false

        return true
    }

    private fun ConfigurationOverride.DnsEnhancedMode.serialName(): String = when (this) {
        ConfigurationOverride.DnsEnhancedMode.None -> "normal"
        ConfigurationOverride.DnsEnhancedMode.Mapping -> "redir-host"
        ConfigurationOverride.DnsEnhancedMode.FakeIp -> "fake-ip"
    }

    private fun String.toEnhancedMode(): ConfigurationOverride.DnsEnhancedMode? = when (this) {
        "normal" -> ConfigurationOverride.DnsEnhancedMode.None
        "redir-host" -> ConfigurationOverride.DnsEnhancedMode.Mapping
        "fake-ip" -> ConfigurationOverride.DnsEnhancedMode.FakeIp
        else -> null
    }

    private fun encodeSnapshot(snapshot: Snapshot): String {
        val item = JSONObject()
            .put("dnsHijacking", snapshot.dnsHijacking)
            .put("written", JSONArray(snapshot.written.toList()))

        fun putNullable(key: String, value: Any?) {
            item.put(key, value ?: JSONObject.NULL)
        }

        putNullable(FIELD_ENABLE, snapshot.enable)
        putNullable(FIELD_ENHANCED_MODE, snapshot.enhancedMode)
        putNullable(FIELD_RESPECT_RULES, snapshot.respectRules)
        putNullable(FIELD_NAMESERVER, snapshot.nameServer?.let { JSONArray(it) })
        putNullable(FIELD_FALLBACK, snapshot.fallback?.let { JSONArray(it) })
        putNullable(
            FIELD_PROXY_SERVER_NAMESERVER,
            snapshot.proxyServerNameserver?.let { JSONArray(it) },
        )

        return item.toString()
    }

    /** Null when there is no snapshot or it cannot be parsed. */
    private fun decodeSnapshot(text: String): Snapshot? {
        if (text.isBlank()) return null

        return try {
            val item = JSONObject(text)

            fun nullableBoolean(key: String): Boolean? =
                if (item.isNull(key)) null else item.getBoolean(key)

            fun nullableString(key: String): String? =
                if (item.isNull(key)) null else item.getString(key)

            fun nullableList(key: String): List<String>? {
                if (item.isNull(key)) return null
                val array = item.getJSONArray(key)
                return List(array.length()) { index -> array.getString(index) }
            }

            val writtenArray = item.getJSONArray("written")
            val written = MutableList(writtenArray.length()) { index ->
                writtenArray.getString(index)
            }.toMutableSet()

            Snapshot(
                dnsHijacking = item.getBoolean("dnsHijacking"),
                written = written,
                enable = nullableBoolean(FIELD_ENABLE),
                enhancedMode = nullableString(FIELD_ENHANCED_MODE),
                respectRules = nullableBoolean(FIELD_RESPECT_RULES),
                nameServer = nullableList(FIELD_NAMESERVER),
                fallback = nullableList(FIELD_FALLBACK),
                proxyServerNameserver = nullableList(FIELD_PROXY_SERVER_NAMESERVER),
            )
        } catch (e: Exception) {
            null
        }
    }
}
