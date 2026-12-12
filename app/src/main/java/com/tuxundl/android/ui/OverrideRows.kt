package com.tuxundl.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.tuxundl.android.core.model.ConfigurationOverride
import com.tuxundl.android.design.preference.NullableTextAdapter
import com.tuxundl.android.design.R as DesignR

/**
 * Rows binding directly to a mutable field of ConfigurationOverride,
 * mirroring the old preference DSL semantics:
 *
 * - null value -> the row shows the placeholder text ("Don't modify")
 * - empty value -> the row shows the empty text (e.g. "Disabled")
 * - list/map null -> placeholder, empty -> "Empty", else "N elements"
 *
 * The field is read once at first composition (like the old preferences
 * did) and written back on every edit; the owning activity persists
 * only the fields that changed (see applyChangedOverrideFields)
 * through its defer hook, so edits made elsewhere meanwhile are
 * never reverted by this page's snapshot.
 */

@Composable
fun <T> OverrideSelectRow(
    title: String,
    options: List<T>,
    labels: List<String>,
    get: () -> T,
    set: (T) -> Unit,
    enabled: Boolean = true,
) {
    var current by remember { mutableStateOf(get()) }

    SelectRow(
        title = title,
        options = labels,
        selectedIndex = options.indexOf(current),
        enabled = enabled,
        onSelect = { index ->
            val value = options[index]
            current = value
            set(value)
        },
    )
}

/** Tri-state (null / true / false) select used all over the override pages. */
@Composable
fun OverrideBoolSelectRow(
    title: String,
    get: () -> Boolean?,
    set: (Boolean?) -> Unit,
    enabled: Boolean = true,
    labels: List<String>? = null,
) {
    OverrideSelectRow(
        title = title,
        options = listOf(null, true, false),
        labels = labels ?: listOf(
            stringResource(DesignR.string.dont_modify),
            stringResource(DesignR.string.enabled),
            stringResource(DesignR.string.disabled),
        ),
        get = get,
        set = set,
        enabled = enabled,
    )
}

@Composable
fun OverrideTextRow(
    title: String,
    get: () -> String?,
    set: (String?) -> Unit,
    placeholder: String,
    empty: String,
    enabled: Boolean = true,
) {
    var current by remember { mutableStateOf(get()) }
    var editing by remember { mutableStateOf(false) }
    // Snapshot for the row label: a delegated var cannot smart-cast,
    // and reading it once keeps the branches consistent.
    val snapshot = current

    ValueRow(
        title = title,
        value = when {
            snapshot == null -> placeholder
            snapshot.isEmpty() -> empty
            else -> snapshot
        },
        enabled = enabled,
        onClick = { editing = true },
    )

    if (editing) {
        TextInputDialog(
            title = title,
            initial = current ?: "",
            hint = title,
            onDismiss = { editing = false },
            onConfirm = { text ->
                editing = false
                current = text
                set(text)
            },
            onReset = {
                editing = false
                current = null
                set(null)
            },
        )
    }
}

@Composable
fun OverridePortRow(
    title: String,
    get: () -> Int?,
    set: (Int?) -> Unit,
    placeholder: String,
    empty: String,
    enabled: Boolean = true,
) {
    var current by remember { mutableStateOf(get()) }
    var editing by remember { mutableStateOf(false) }

    ValueRow(
        title = title,
        value = when {
            current == null -> placeholder
            current == 0 -> empty
            else -> current.toString()
        },
        enabled = enabled,
        onClick = { editing = true },
    )

    if (editing) {
        TextInputDialog(
            title = title,
            initial = NullableTextAdapter.Port.from(current) ?: "",
            hint = title,
            onDismiss = { editing = false },
            onConfirm = { text ->
                editing = false
                val value = NullableTextAdapter.Port.to(text)
                current = value
                set(value)
            },
            onReset = {
                editing = false
                current = null
                set(null)
            },
        )
    }
}

@Composable
fun OverrideListRow(
    title: String,
    get: () -> List<String>?,
    set: (List<String>?) -> Unit,
    placeholder: String,
    enabled: Boolean = true,
) {
    var current by remember { mutableStateOf(get()) }
    var editing by remember { mutableStateOf(false) }
    // Snapshot for the row label: a delegated var cannot smart-cast,
    // and reading it once keeps the branches consistent.
    val snapshot = current

    ValueRow(
        title = title,
        value = when {
            snapshot == null -> placeholder
            snapshot.isEmpty() -> stringResource(DesignR.string.empty)
            else -> stringResource(DesignR.string.format_elements, snapshot.size)
        },
        enabled = enabled,
        onClick = { editing = true },
    )

    if (editing) {
        ListEditDialog(
            title = title,
            initial = current ?: emptyList(),
            onDismiss = { editing = false },
            onApply = { newList ->
                editing = false
                current = newList
                set(newList)
            },
        )
    }
}

@Composable
fun OverrideMapRow(
    title: String,
    get: () -> Map<String, String>?,
    set: (Map<String, String>?) -> Unit,
    placeholder: String,
    enabled: Boolean = true,
) {
    var current by remember { mutableStateOf(get()) }
    var editing by remember { mutableStateOf(false) }
    // Snapshot for the row label: a delegated var cannot smart-cast,
    // and reading it once keeps the branches consistent.
    val snapshot = current

    ValueRow(
        title = title,
        value = when {
            snapshot == null -> placeholder
            snapshot.isEmpty() -> stringResource(DesignR.string.empty)
            else -> stringResource(DesignR.string.format_elements, snapshot.size)
        },
        enabled = enabled,
        onClick = { editing = true },
    )

    if (editing) {
        MapEditDialog(
            title = title,
            initial = current ?: emptyMap(),
            onDismiss = { editing = false },
            onApply = { newMap ->
                editing = false
                current = newMap
                set(newMap)
            },
        )
    }
}

/**
 * #78 exit-merge helpers for the override pages.
 *
 * The rows above mutate the page's ConfigurationOverride in place,
 * but the page must not write that whole snapshot back on exit:
 * another page (settings IPv6, DNS anti-leak, ...) may have changed
 * the same persist override while this page was open, and a whole
 * -object write would silently revert it. Instead the activity
 * keeps a deep-copy snapshot from entry, re-queries the current
 * override on exit, and applies only the leaf fields whose values
 * actually differ between snapshot and edited copy. Fields this
 * page never touched keep whatever value they have now.
 */
fun ConfigurationOverride.deepCopyOverride(): ConfigurationOverride = copy(
    authentication = authentication?.toList(),
    tor = tor?.copy(),
    externalControllerCors = externalControllerCors.copy(
        allowOrigins = externalControllerCors.allowOrigins?.toList(),
    ),
    hosts = hosts?.toMap(),
    dns = dns.copy(
        nameServer = dns.nameServer?.toList(),
        fallback = dns.fallback?.toList(),
        defaultServer = dns.defaultServer?.toList(),
        fakeIpFilter = dns.fakeIpFilter?.toList(),
        fallbackFilter = dns.fallbackFilter.copy(
            ipcidr = dns.fallbackFilter.ipcidr?.toList(),
            domain = dns.fallbackFilter.domain?.toList(),
        ),
        nameserverPolicy = dns.nameserverPolicy?.toMap(),
        proxyServerNameserver = dns.proxyServerNameserver?.toList(),
    ),
    app = app.copy(),
    sniffer = sniffer.copy(
        sniff = sniffer.sniff.copy(
            http = sniffer.sniff.http.copy(
                ports = sniffer.sniff.http.ports?.toList(),
            ),
            tls = sniffer.sniff.tls.copy(
                ports = sniffer.sniff.tls.ports?.toList(),
            ),
            quic = sniffer.sniff.quic.copy(
                ports = sniffer.sniff.quic.ports?.toList(),
            ),
        ),
        forceDomain = sniffer.forceDomain?.toList(),
        skipDomain = sniffer.skipDomain?.toList(),
        skipSrcAddress = sniffer.skipSrcAddress?.toList(),
        skipDstAddress = sniffer.skipDstAddress?.toList(),
    ),
    geoxurl = geoxurl.copy(),
)

/**
 * Apply every leaf field that changed between [initial] and
 * [edited] onto [target]. Returns true when anything changed, so
 * the caller can skip the patch (and the core reload it causes)
 * when the page was opened and closed without edits.
 */
fun applyChangedOverrideFields(
    initial: ConfigurationOverride,
    edited: ConfigurationOverride,
    target: ConfigurationOverride,
): Boolean {
    var changed = false

    fun <T> apply(initialValue: T, editedValue: T, set: (T) -> Unit) {
        if (initialValue != editedValue) {
            set(editedValue)
            changed = true
        }
    }

    apply(initial.httpPort, edited.httpPort) { target.httpPort = it }
    apply(initial.socksPort, edited.socksPort) { target.socksPort = it }
    apply(initial.redirectPort, edited.redirectPort) {
        target.redirectPort = it
    }
    apply(initial.tproxyPort, edited.tproxyPort) { target.tproxyPort = it }
    apply(initial.mixedPort, edited.mixedPort) { target.mixedPort = it }
    apply(initial.authentication, edited.authentication?.toList()) {
        target.authentication = it
    }
    apply(initial.allowLan, edited.allowLan) { target.allowLan = it }
    apply(initial.bindAddress, edited.bindAddress) {
        target.bindAddress = it
    }
    apply(initial.mode, edited.mode) { target.mode = it }
    apply(initial.tor, edited.tor?.copy()) { target.tor = it }
    apply(initial.logLevel, edited.logLevel) { target.logLevel = it }
    apply(initial.ipv6, edited.ipv6) { target.ipv6 = it }
    apply(initial.externalController, edited.externalController) {
        target.externalController = it
    }
    apply(initial.externalControllerTLS, edited.externalControllerTLS) {
        target.externalControllerTLS = it
    }
    apply(
        initial.externalControllerCors.allowOrigins,
        edited.externalControllerCors.allowOrigins?.toList(),
    ) { target.externalControllerCors.allowOrigins = it }
    apply(
        initial.externalControllerCors.allowPrivateNetwork,
        edited.externalControllerCors.allowPrivateNetwork,
    ) { target.externalControllerCors.allowPrivateNetwork = it }
    apply(initial.secret, edited.secret) { target.secret = it }
    apply(initial.hosts, edited.hosts?.toMap()) { target.hosts = it }
    apply(initial.unifiedDelay, edited.unifiedDelay) {
        target.unifiedDelay = it
    }
    apply(initial.geodataMode, edited.geodataMode) {
        target.geodataMode = it
    }
    apply(initial.tcpConcurrent, edited.tcpConcurrent) {
        target.tcpConcurrent = it
    }
    apply(initial.findProcessMode, edited.findProcessMode) {
        target.findProcessMode = it
    }

    apply(initial.dns.enable, edited.dns.enable) {
        target.dns.enable = it
    }
    apply(initial.dns.preferH3, edited.dns.preferH3) {
        target.dns.preferH3 = it
    }
    apply(initial.dns.listen, edited.dns.listen) {
        target.dns.listen = it
    }
    apply(initial.dns.ipv6, edited.dns.ipv6) { target.dns.ipv6 = it }
    apply(initial.dns.useHosts, edited.dns.useHosts) {
        target.dns.useHosts = it
    }
    apply(initial.dns.enhancedMode, edited.dns.enhancedMode) {
        target.dns.enhancedMode = it
    }
    apply(initial.dns.nameServer, edited.dns.nameServer?.toList()) {
        target.dns.nameServer = it
    }
    apply(initial.dns.fallback, edited.dns.fallback?.toList()) {
        target.dns.fallback = it
    }
    apply(initial.dns.defaultServer, edited.dns.defaultServer?.toList()) {
        target.dns.defaultServer = it
    }
    apply(initial.dns.fakeIpFilter, edited.dns.fakeIpFilter?.toList()) {
        target.dns.fakeIpFilter = it
    }
    apply(initial.dns.fakeIPFilterMode, edited.dns.fakeIPFilterMode) {
        target.dns.fakeIPFilterMode = it
    }
    apply(
        initial.dns.fallbackFilter.geoIp,
        edited.dns.fallbackFilter.geoIp,
    ) { target.dns.fallbackFilter.geoIp = it }
    apply(
        initial.dns.fallbackFilter.geoIpCode,
        edited.dns.fallbackFilter.geoIpCode,
    ) { target.dns.fallbackFilter.geoIpCode = it }
    apply(
        initial.dns.fallbackFilter.ipcidr,
        edited.dns.fallbackFilter.ipcidr?.toList(),
    ) { target.dns.fallbackFilter.ipcidr = it }
    apply(
        initial.dns.fallbackFilter.domain,
        edited.dns.fallbackFilter.domain?.toList(),
    ) { target.dns.fallbackFilter.domain = it }
    apply(
        initial.dns.nameserverPolicy,
        edited.dns.nameserverPolicy?.toMap(),
    ) { target.dns.nameserverPolicy = it }
    apply(initial.dns.respectRules, edited.dns.respectRules) {
        target.dns.respectRules = it
    }
    apply(
        initial.dns.proxyServerNameserver,
        edited.dns.proxyServerNameserver?.toList(),
    ) { target.dns.proxyServerNameserver = it }

    apply(initial.app.appendSystemDns, edited.app.appendSystemDns) {
        target.app.appendSystemDns = it
    }

    apply(initial.sniffer.enable, edited.sniffer.enable) {
        target.sniffer.enable = it
    }
    apply(
        initial.sniffer.sniff.http.ports,
        edited.sniffer.sniff.http.ports?.toList(),
    ) { target.sniffer.sniff.http.ports = it }
    apply(
        initial.sniffer.sniff.http.overrideDestination,
        edited.sniffer.sniff.http.overrideDestination,
    ) { target.sniffer.sniff.http.overrideDestination = it }
    apply(
        initial.sniffer.sniff.tls.ports,
        edited.sniffer.sniff.tls.ports?.toList(),
    ) { target.sniffer.sniff.tls.ports = it }
    apply(
        initial.sniffer.sniff.tls.overrideDestination,
        edited.sniffer.sniff.tls.overrideDestination,
    ) { target.sniffer.sniff.tls.overrideDestination = it }
    apply(
        initial.sniffer.sniff.quic.ports,
        edited.sniffer.sniff.quic.ports?.toList(),
    ) { target.sniffer.sniff.quic.ports = it }
    apply(
        initial.sniffer.sniff.quic.overrideDestination,
        edited.sniffer.sniff.quic.overrideDestination,
    ) { target.sniffer.sniff.quic.overrideDestination = it }
    apply(
        initial.sniffer.forceDnsMapping,
        edited.sniffer.forceDnsMapping,
    ) { target.sniffer.forceDnsMapping = it }
    apply(initial.sniffer.parsePureIp, edited.sniffer.parsePureIp) {
        target.sniffer.parsePureIp = it
    }
    apply(
        initial.sniffer.overrideDestination,
        edited.sniffer.overrideDestination,
    ) { target.sniffer.overrideDestination = it }
    apply(
        initial.sniffer.forceDomain,
        edited.sniffer.forceDomain?.toList(),
    ) { target.sniffer.forceDomain = it }
    apply(
        initial.sniffer.skipDomain,
        edited.sniffer.skipDomain?.toList(),
    ) { target.sniffer.skipDomain = it }
    apply(
        initial.sniffer.skipSrcAddress,
        edited.sniffer.skipSrcAddress?.toList(),
    ) { target.sniffer.skipSrcAddress = it }
    apply(
        initial.sniffer.skipDstAddress,
        edited.sniffer.skipDstAddress?.toList(),
    ) { target.sniffer.skipDstAddress = it }

    apply(initial.geoxurl.geoip, edited.geoxurl.geoip) {
        target.geoxurl.geoip = it
    }
    apply(initial.geoxurl.mmdb, edited.geoxurl.mmdb) {
        target.geoxurl.mmdb = it
    }
    apply(initial.geoxurl.geosite, edited.geoxurl.geosite) {
        target.geoxurl.geosite = it
    }

    return changed
}
