package com.tuxundl.android.util

import android.content.Context
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.ConfigurationOverride
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.CustomDnsSettings
import com.tuxundl.android.service.util.customDnsFile
import com.tuxundl.android.service.util.customDnsStatusFile
import com.tuxundl.android.service.util.dnsAntiLeakStatusFile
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
 * When custom DNS is active it owns the server column(s) it filled
 * in (it splices them into the profile at load, per column #30), so
 * the preset writes only the column custom DNS does not own. If
 * custom DNS later stops owning a column while anti-leak is on, the
 * preset list is written then (extending the snapshot with the
 * values it replaces) instead of silently leaving the old list in
 * effect under an "on" switch. The bypass fields
 * (nameserver-policy in the override, plus the profile's policy /
 * default-nameserver / direct-nameserver at injection time) are
 * cleared while the switch is on so no resolution path routes
 * around the preset (#30).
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
    private const val FIELD_NAMESERVER_POLICY = "nameserverPolicy"
    private const val FIELD_DEFAULT_NAMESERVER = "defaultNameserver"

    /** Snapshot pending markers (#20), see [Snapshot.pending]. */
    private const val PENDING_ENABLE = "enable"
    private const val PENDING_DISABLE = "disable"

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
        var nameserverPolicy: Map<String, String>? = null,
        var defaultNameserver: List<String>? = null,
        /**
         * Half-finished enable/disable marker (#20): the snapshot
         * (with this set) is persisted BEFORE the override is
         * touched and cleared only after the switch itself is
         * written, so a process death in between is recognised by
         * reconcile and completed instead of losing the snapshot
         * or inverting the state. Null = settled.
         */
        var pending: String? = null,
    )

    suspend fun load(context: Context): DnsAntiLeakState = mutex.withLock {
        reconcileLocked(context, customDnsOverride = null)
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
            // A pending enable/disable is completed by reconcile,
            // not judged as a manual edit (#20).
            if (snapshot?.pending != null) return@withLock
            if (snapshot == null ||
                !matchesPreset(context, configuration, snapshot.written)
            ) {
                markManuallyModifiedLocked(uiStore)
            }
        }
    }

    /**
     * Hook for the network settings page's DNS hijacking switch
     * (#21/#66): turning hijacking off by hand while anti-leak is
     * on is a manual modification — the switch turns itself off
     * and the snapshot is voided, so a later disable cannot write
     * the snapshotted hijacking value back over the user's choice.
     * Turning it on changes nothing (the preset wants it on).
     */
    suspend fun onDnsHijackingChanged(context: Context, enabled: Boolean) {
        if (enabled) return
        mutex.withLock {
            val uiStore = UiStore(context)
            if (!uiStore.privacyDnsAntiLeak) return@withLock
            val snapshot = decodeSnapshot(uiStore.privacyDnsAntiLeakSnapshot)
            if (snapshot?.pending != null) return@withLock
            markManuallyModifiedLocked(uiStore)
        }
    }

    /**
     * Hook for the override reset paths (#21): clearing the persist
     * override removes the preset, so an anti-leak switch that is
     * still on would be claiming protection that no longer exists.
     * Turn it off as manually modified; the user's reset values
     * (none) and dnsHijacking are left exactly as they are.
     */
    suspend fun onOverrideReset(context: Context) {
        mutex.withLock {
            val uiStore = UiStore(context)
            if (!uiStore.privacyDnsAntiLeak &&
                decodeSnapshot(uiStore.privacyDnsAntiLeakSnapshot)?.pending == null
            ) {
                return@withLock
            }
            markManuallyModifiedLocked(uiStore)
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
            reconcileLocked(context, customDnsOverride = settings)
        }
    }

    private suspend fun enableLocked(context: Context) {
        val uiStore = UiStore(context)
        val custom = readCustomDns(context)
        val configuration = withClash { queryOverride(Clash.OverrideSlot.Persist) }

        // Re-enabling while already on (e.g. re-applying the preset)
        // keeps the original snapshot: capturing the current values
        // would snapshot the preset itself and "restore" it later.
        // A pending snapshot is kept for the same reason. A settled
        // snapshot left behind with the switch off is stale and is
        // captured over.
        val existing = decodeSnapshot(uiStore.privacyDnsAntiLeakSnapshot)
        val snapshot = if (uiStore.privacyDnsAntiLeak || existing?.pending != null) {
            existing
        } else {
            null
        } ?: captureSnapshot(context, configuration)

        applyPreset(
            configuration,
            customNameserverActive = custom.nameserverActive(),
            customFallbackActive = custom.fallbackActive(),
            snapshot = snapshot,
        )

        // #20 ordering: snapshot + pending marker first, then the
        // override, then dnsHijacking, and only then the switch.
        // Death anywhere in between leaves a pending snapshot that
        // reconcile completes; the old order (override first,
        // snapshot last) lost the original values for good.
        snapshot.pending = PENDING_ENABLE
        uiStore.privacyDnsAntiLeakSnapshot = encodeSnapshot(snapshot)

        withClash { patchOverride(Clash.OverrideSlot.Persist, configuration) }
        ServiceStore(context).dnsHijacking = true

        snapshot.pending = null
        uiStore.privacyDnsAntiLeakSnapshot = encodeSnapshot(snapshot)
        uiStore.privacyDnsAntiLeak = true
        uiStore.privacyDnsAntiLeakManualModified = false
    }

    private suspend fun disableLocked(context: Context) {
        val uiStore = UiStore(context)
        val snapshot = decodeSnapshot(uiStore.privacyDnsAntiLeakSnapshot)
        if (!uiStore.privacyDnsAntiLeak && snapshot?.pending == null) return

        if (snapshot != null) {
            // #20 ordering, mirrored: pending marker first, then
            // restore, then the switch. Death after the restore
            // used to leave the switch on over restored values,
            // which reconcile then misjudged as a manual edit.
            snapshot.pending = PENDING_DISABLE
            uiStore.privacyDnsAntiLeakSnapshot = encodeSnapshot(snapshot)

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
     * it: a half-finished enable/disable (pending snapshot, #20) is
     * completed first; a written preset field that no longer
     * matches — including dnsHijacking turned off elsewhere
     * (#66) — turns the switch off as manually modified; a server
     * column custom DNS no longer owns (#30, per column), or a
     * bypass field an older snapshot never covered, gets the
     * preset written with the snapshot extended.
     */
    private suspend fun reconcileLocked(
        context: Context,
        customDnsOverride: CustomDnsSettings?,
    ) {
        val uiStore = UiStore(context)
        val snapshot = decodeSnapshot(uiStore.privacyDnsAntiLeakSnapshot)

        when (snapshot?.pending) {
            PENDING_ENABLE -> {
                // The user pressed enable and the process died
                // mid-write: finish it rather than rolling back a
                // choice that was already made.
                enableLocked(context)
                return
            }
            PENDING_DISABLE -> {
                disableLocked(context)
                return
            }
        }

        if (!uiStore.privacyDnsAntiLeak) return

        if (snapshot == null) {
            markManuallyModifiedLocked(uiStore)
            return
        }

        val custom = customDnsOverride ?: readCustomDns(context)
        val configuration = withClash { queryOverride(Clash.OverrideSlot.Persist) }

        if (!matchesPreset(context, configuration, snapshot.written)) {
            markManuallyModifiedLocked(uiStore)
            return
        }

        // What the preset still owes: a column custom DNS owned at
        // enable time and no longer does (#30), the bypass policy
        // an older snapshot never wrote, or a bootstrap list that
        // is still unset. Snapshot whatever is there now before
        // overwriting it, under the same pending ordering (#20).
        val nameserverMissing = FIELD_NAMESERVER !in snapshot.written &&
            !custom.nameserverActive()
        val fallbackMissing = FIELD_FALLBACK !in snapshot.written &&
            !custom.fallbackActive()
        val policyMissing = FIELD_NAMESERVER_POLICY !in snapshot.written
        val defaultMissing = FIELD_DEFAULT_NAMESERVER !in snapshot.written &&
            configuration.dns.defaultServer.isNullOrEmpty()
        val proxyServerMissing =
            FIELD_PROXY_SERVER_NAMESERVER !in snapshot.written &&
                configuration.dns.proxyServerNameserver.isNullOrEmpty()

        if (nameserverMissing || fallbackMissing || policyMissing ||
            defaultMissing || proxyServerMissing
        ) {
            if (nameserverMissing) snapshot.nameServer = configuration.dns.nameServer
            if (fallbackMissing) snapshot.fallback = configuration.dns.fallback
            if (policyMissing) {
                snapshot.nameserverPolicy = configuration.dns.nameserverPolicy
            }
            if (defaultMissing) {
                snapshot.defaultNameserver = configuration.dns.defaultServer
            }
            if (proxyServerMissing) {
                snapshot.proxyServerNameserver =
                    configuration.dns.proxyServerNameserver
            }

            applyPreset(
                configuration,
                customNameserverActive = custom.nameserverActive(),
                customFallbackActive = custom.fallbackActive(),
                snapshot = snapshot,
            )

            snapshot.pending = PENDING_ENABLE
            uiStore.privacyDnsAntiLeakSnapshot = encodeSnapshot(snapshot)
            withClash { patchOverride(Clash.OverrideSlot.Persist, configuration) }
            snapshot.pending = null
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
        val customActive = readCustomDns(context).isActive()

        // Two sidecars can flag "not effective": the custom DNS
        // injection (only while custom DNS owns a server column)
        // and the anti-leak bypass-field clearing (#30, flow-style
        // dns: section). No sidecar (never injected, or last
        // injection applied) means nothing to flag — not a guess.
        // A direct-nameserver sitting in override.json is a third
        // case: it is unknown to the override model, so the preset
        // cannot clear it (#22 carries it over); flag it instead
        // of claiming protection it bypasses.
        val notEffective = enabled && withContext(Dispatchers.IO) {
            (customActive &&
                loadInjectStatus(context.customDnsStatusFile()) != null) ||
                loadInjectStatus(context.dnsAntiLeakStatusFile()) != null ||
                overrideHasDirectNameserver(context)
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

    private suspend fun readCustomDns(context: Context): CustomDnsSettings =
        withContext(Dispatchers.IO) {
            loadCustomDns(context.customDnsFile())
        }

    /**
     * Custom DNS owns a server column only when it would actually
     * inject that column (#30, per column): on, with that list
     * filled in. A column it does not own is filled by the preset
     * instead of silently keeping the subscription's servers.
     */
    private fun CustomDnsSettings.nameserverActive(): Boolean =
        enabled && nameservers.isNotEmpty()

    private fun CustomDnsSettings.fallbackActive(): Boolean =
        enabled && fallback.isNotEmpty()

    private fun CustomDnsSettings.isActive(): Boolean =
        nameserverActive() || fallbackActive()

    /** See the notEffective note in [stateLocked]. */
    private fun overrideHasDirectNameserver(context: Context): Boolean = try {
        val file = context.filesDir.resolve("clash/override.json")
        file.exists() && JSONObject(file.readText())
            .optJSONObject("dns")
            ?.optJSONArray("direct-nameserver")
            ?.let { it.length() > 0 } == true
    } catch (e: Exception) {
        false
    }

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
        nameserverPolicy = configuration.dns.nameserverPolicy,
        defaultNameserver = configuration.dns.defaultServer,
    )

    /**
     * Write the preset into [configuration], recording written
     * fields. Server columns are decided per column (#30): a
     * column custom DNS owns is left to the injection, the other
     * is preset-filled here instead of keeping the subscription's
     * servers under an "on" switch.
     */
    private fun applyPreset(
        configuration: ConfigurationOverride,
        customNameserverActive: Boolean,
        customFallbackActive: Boolean,
        snapshot: Snapshot,
    ) {
        val dns = configuration.dns

        dns.enable = true
        snapshot.written += FIELD_ENABLE

        dns.enhancedMode = ConfigurationOverride.DnsEnhancedMode.FakeIp
        snapshot.written += FIELD_ENHANCED_MODE

        dns.respectRules = true
        snapshot.written += FIELD_RESPECT_RULES

        if (!customNameserverActive) {
            dns.nameServer = PRESET_NAMESERVER
            snapshot.written += FIELD_NAMESERVER
        }

        if (!customFallbackActive) {
            dns.fallback = PRESET_FALLBACK
            snapshot.written += FIELD_FALLBACK
        }

        // Bypass field (#30): a nameserver-policy in the override
        // would route chosen domains to chosen servers around the
        // preset. Clear it (snapshotted, restored on disable); the
        // profile's own policy is commented out at injection time.
        dns.nameserverPolicy = emptyMap()
        snapshot.written += FIELD_NAMESERVER_POLICY

        // Keep the user's own default-nameserver / proxy-server-
        // nameserver (plain bootstrap + direct node resolution);
        // only fill in direct resolvers when unset, so DoH
        // hostnames and node domains still resolve outside the
        // tunnel under respect-rules.
        if (dns.defaultServer.isNullOrEmpty()) {
            dns.defaultServer = PRESET_PROXY_SERVER_NAMESERVER
            snapshot.written += FIELD_DEFAULT_NAMESERVER
        }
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
        if (FIELD_NAMESERVER_POLICY in snapshot.written) {
            dns.nameserverPolicy = snapshot.nameserverPolicy
        }
        if (FIELD_DEFAULT_NAMESERVER in snapshot.written) {
            dns.defaultServer = snapshot.defaultNameserver
        }
    }

    /**
     * True when every field the preset wrote still holds its preset
     * value, and DNS hijacking is still on (#66: hijacking turned
     * off on the network page used to leave this switch showing
     * "on" over a DNS path that no longer entered the tunnel).
     */
    private fun matchesPreset(
        context: Context,
        configuration: ConfigurationOverride,
        written: Set<String>,
    ): Boolean {
        if (!ServiceStore(context).dnsHijacking) return false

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
        if (FIELD_NAMESERVER_POLICY in written &&
            !dns.nameserverPolicy.isNullOrEmpty()
        ) return false
        if (FIELD_DEFAULT_NAMESERVER in written &&
            dns.defaultServer != PRESET_PROXY_SERVER_NAMESERVER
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
        putNullable(
            FIELD_NAMESERVER_POLICY,
            snapshot.nameserverPolicy?.let { JSONObject(it) },
        )
        putNullable(
            FIELD_DEFAULT_NAMESERVER,
            snapshot.defaultNameserver?.let { JSONArray(it) },
        )
        putNullable("pending", snapshot.pending)

        return item.toString()
    }

    /** Null when there is no snapshot or it cannot be parsed. */
    private fun decodeSnapshot(text: String): Snapshot? {
        if (text.isBlank()) return null

        return try {
            val item = JSONObject(text)

            // has() guards keep snapshots written by older builds
            // (without the #20 pending marker or the #30 bypass
            // fields) decodable instead of voiding them.
            fun nullableBoolean(key: String): Boolean? =
                if (!item.has(key) || item.isNull(key)) null
                else item.getBoolean(key)

            fun nullableString(key: String): String? =
                if (!item.has(key) || item.isNull(key)) null
                else item.getString(key)

            fun nullableList(key: String): List<String>? {
                if (!item.has(key) || item.isNull(key)) return null
                val array = item.getJSONArray(key)
                return List(array.length()) { index -> array.getString(index) }
            }

            fun nullableMap(key: String): Map<String, String>? {
                if (!item.has(key) || item.isNull(key)) return null
                val map = item.getJSONObject(key)
                return map.keys().asSequence()
                    .associateWith { name -> map.getString(name) }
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
                nameserverPolicy = nullableMap(FIELD_NAMESERVER_POLICY),
                defaultNameserver = nullableList(FIELD_DEFAULT_NAMESERVER),
                pending = nullableString("pending"),
            )
        } catch (e: Exception) {
            null
        }
    }
}
