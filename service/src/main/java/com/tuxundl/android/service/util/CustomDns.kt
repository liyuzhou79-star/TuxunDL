package com.tuxundl.android.service.util

import android.content.Context
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.service.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * User-defined DNS override.
 *
 * Stored as one JSON object in `filesDir/custom-dns.json` (a file, not
 * SharedPreferences, because the settings UI runs in the app process while
 * [injectCustomDns] runs in the :background process — same pattern as the
 * custom rules). When enabled, the nameserver/fallback lists replace the
 * profile's own `dns:` entries right before the core loads the profile.
 */
data class CustomDnsSettings(
    val enabled: Boolean = false,
    val nameservers: List<String> = emptyList(),
    val fallback: List<String> = emptyList(),
)

fun Context.customDnsFile(): File = filesDir.resolve("custom-dns.json")

/** Tolerant read: a missing or broken file simply means "no override". */
fun loadCustomDns(file: File): CustomDnsSettings {
    if (!file.exists()) return CustomDnsSettings()

    return try {
        parseCustomDns(file.readText())
    } catch (e: Exception) {
        Log.w("Read custom DNS ${file.name} failed: $e", e)

        CustomDnsSettings()
    }
}

/**
 * Strict read for the injection path (1.7.11 #13): unlike the tolerant
 * [loadCustomDns] the settings UI keeps using, a settings file that
 * exists but cannot be parsed is a hard failure — silently treating it
 * as "feature off" would run the tunnel without the override the user
 * thinks is on. Throws [IllegalStateException] with a plain-language
 * reason the caller can show as-is.
 */
fun loadCustomDnsStrict(context: Context, file: File): CustomDnsSettings {
    if (!file.exists()) return CustomDnsSettings()

    try {
        return parseCustomDns(file.readText())
    } catch (e: Exception) {
        throw IllegalStateException(context.getString(R.string.custom_dns_file_corrupt))
    }
}

private fun parseCustomDns(text: String): CustomDnsSettings {
    val item = JSONObject(text)

    return CustomDnsSettings(
        enabled = item.optBoolean("enabled", false),
        nameservers = item.optJSONArray("nameserver").toStringList(),
        fallback = item.optJSONArray("fallback").toStringList(),
    )
}

fun saveCustomDns(file: File, settings: CustomDnsSettings) {
    val item = JSONObject()
        .put("enabled", settings.enabled)
        .put("nameserver", JSONArray(settings.nameservers))
        .put("fallback", JSONArray(settings.fallback))

    file.parentFile?.mkdirs()
    file.writeText(item.toString())
}

/**
 * One invalid custom DNS entry (#44): [field] is "nameserver" or
 * "fallback", [line] is the 1-based line in that field's list (the
 * editor validates the raw text first so blank lines keep their
 * numbers; this list-based check is the backstop for saves and
 * injection), [value] is the offending entry as entered.
 */
data class DnsAddressError(val field: String, val line: Int, val value: String)

/** Every invalid entry in [settings], nameserver column first. */
fun validateCustomDns(settings: CustomDnsSettings): List<DnsAddressError> =
    settings.nameservers.mapIndexedNotNull { index, value ->
        if (isValidDnsAddress(value)) null
        else DnsAddressError("nameserver", index + 1, value)
    } + settings.fallback.mapIndexedNotNull { index, value ->
        if (isValidDnsAddress(value)) null
        else DnsAddressError("fallback", index + 1, value)
    }

private val DNS_SCHEMES = setOf(
    "udp", "tcp", "tls", "quic", "https", "http", "system", "dhcp",
)

/**
 * Whether [raw] is a DNS server address mihomo can parse (#44):
 * a plain IPv4/IPv6 address or fully-qualified hostname, optionally
 * with a port, or a scheme URL (udp/tcp/tls/quic/https/http, plus
 * system:// and dhcp://interface), optionally with a `#proxy` /
 * `#interface` fragment. Single labels ("abc"), non-numeric ports
 * ("foo:bar"), braces, quotes, commas and whitespace are rejected
 * here instead of failing the whole profile load in the core with
 * an error that names no line.
 */
fun isValidDnsAddress(raw: String): Boolean {
    val value = raw.trim()
    if (value.isEmpty() || value != raw) return false
    // Brackets are left to the host checks below (legal only around
    // an IPv6 literal); everything here can never appear in a DNS
    // server address.
    if (value.any { it.isWhitespace() || it in ",{}'\"" }) return false

    // Fragment (#proxy group / #interface) and query parameters are
    // mihomo suffixes; validate the address in front of them.
    val base = value.substringBefore('#').substringBefore('?')
    if (base.isEmpty()) return false

    val schemeEnd = base.indexOf("://")
    if (schemeEnd >= 0) {
        val scheme = base.substring(0, schemeEnd).lowercase()
        if (scheme !in DNS_SCHEMES) return false

        val rest = base.substring(schemeEnd + 3)
        if (scheme == "system") return rest.isEmpty()
        if (scheme == "dhcp") {
            return rest.isNotEmpty() && rest.all { it.isLetterOrDigit() || it in "._-" }
        }

        val authority = rest.substringBefore('/')
        val path = rest.substring(authority.length)
        if (scheme != "https" && scheme != "http" && path.isNotEmpty()) return false

        return isValidDnsHostPort(authority, allowLocalhost = true)
    }

    if (base.startsWith("[")) {
        val close = base.indexOf(']')
        if (close < 0) return false
        if (!isValidIpv6(base.substring(1, close))) return false

        val tail = base.substring(close + 1)
        return tail.isEmpty() || (tail.startsWith(":") && isValidPort(tail.substring(1)))
    }

    // A bare IPv6 literal contains several colons and no port.
    if (base.count { it == ':' } >= 2) return isValidIpv6(base)

    return isValidDnsHostPort(base, allowLocalhost = false)
}

private fun isValidPort(text: String): Boolean {
    if (text.isEmpty() || text.any { !it.isDigit() }) return false
    val port = text.toIntOrNull() ?: return false
    return port in 1..65535
}

private fun isValidDnsHostPort(authority: String, allowLocalhost: Boolean): Boolean {
    if (authority.isEmpty() || '@' in authority) return false

    val host: String
    val colon = authority.lastIndexOf(':')
    if (colon >= 0) {
        host = authority.substring(0, colon)
        if (!isValidPort(authority.substring(colon + 1))) return false
    } else {
        host = authority
    }

    if (host.startsWith("[") && host.endsWith("]")) {
        return isValidIpv6(host.substring(1, host.length - 1))
    }
    if (isValidIpv4(host)) return true
    if (allowLocalhost && host == "localhost") return true

    return isValidHostname(host)
}

private fun isValidIpv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() && part.length <= 3 &&
            part.all { it.isDigit() } &&
            (part.toIntOrNull() ?: -1) in 0..255
    }
}

private fun isValidIpv6(host: String): Boolean {
    if (host.isEmpty() || host.count { it == ':' } < 2) return false
    if (host.contains(":::")) return false

    val halves = host.split("::")
    if (halves.size > 2) return false

    var groups = 0
    for (half in halves) {
        if (half.isEmpty()) continue
        for (group in half.split(':')) {
            if (group.isEmpty()) return false
            if (group.contains('.')) {
                // Embedded IPv4 tail counts as two groups.
                if (!isValidIpv4(group)) return false
                groups += 2
            } else {
                if (group.length > 4 || group.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                    return false
                }
                groups += 1
            }
        }
    }

    return if (halves.size == 2) groups < 8 else groups == 8
}

private fun isValidHostname(host: String): Boolean {
    // A DNS server hostname must be fully qualified: a bare label
    // like "abc" resolves through search domains, which is exactly
    // the leak-shaped ambiguity #44 rejects.
    if ('.' !in host || host.length > 253) return false
    if (host.startsWith(".") || host.endsWith(".")) return false

    val labels = host.split('.')
    if (labels.any { label ->
            label.isEmpty() || label.length > 63 ||
                label.startsWith("-") || label.endsWith("-") ||
                label.any { !it.isLetterOrDigit() && it != '-' }
        }
    ) return false

    val tld = labels.last()
    return tld.length >= 2 && tld.any { it.isLetter() }
}

private fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()

    return List(length()) { index -> optString(index, "") }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
}

private const val CUSTOM_DNS_BEGIN = "# TuxunDL-CUSTOM-DNS-BEGIN"
private const val CUSTOM_DNS_END = "# TuxunDL-CUSTOM-DNS-END"
private const val DNS_OVERRIDDEN_PREFIX = "# TuxunDL-DNS-OVERRIDDEN "
private const val DNS_SECTION_MARK = "TuxunDL-DNS-SECTION"
private const val DNS_FLOW_ORIGINAL_PREFIX = "# TuxunDL-DNS-FLOW-ORIGINAL"

private val DNS_KEY = Regex("""^dns\s*:.*$""")
private val DNS_KEY_LINE = Regex("""^dns\s*:\s*(#.*)?$""")

/**
 * Splice the custom DNS settings into `config.yaml` inside [profileDir].
 *
 * The managed keys (enable / nameserver / fallback) are written into the
 * profile's top-level `dns:` section inside a marker-wrapped block placed
 * right under the `dns:` line. Pre-existing entries for those keys are
 * commented out with an OVERRIDDEN marker instead of being deleted, and
 * any earlier injection is stripped (and the originals restored) before a
 * new one is applied, so repeated loads never stack duplicates and turning
 * the feature off restores the profile exactly. A profile without a `dns:`
 * section gets one appended (marked, and removed again when it ends up
 * empty). Flow-style `dns: {...}` sections (#42) are converted to
 * block style for the injection: every original key is preserved
 * as a block child (so nameserver/fallback can be rewritten and
 * the bypass fields cleared exactly like a block section), and
 * the original flow lines are kept verbatim in marker comments
 * so stripping restores the profile byte-for-byte. An inline
 * value that is not a parseable flow mapping (alias, anchor,
 * scalar) is still left untouched.
 *
 * Returns what happened (1.7.11 #13) instead of swallowing failures:
 * [InjectResult.Failed] when the settings file is broken or the profile
 * cannot be read/written — the caller fails the load; [InjectResult.Skipped]
 * when the profile's `dns:` inline value is not a flow mapping that can
 * be converted, or when the feature is on but no address is filled in —
 * the load goes on, and the settings page shows "未生效" from the status
 * sidecar file this writes. [InjectResult.Applied] also covers "off" and
 * "nothing to inject".
 */
fun injectCustomDns(context: Context, profileDir: File): InjectResult {
    val outcome = injectDnsInner(context, profileDir)
    recordInjectStatus(context.customDnsStatusFile(), outcome.result)
    // The anti-leak bypass clearing (#30) gets its own sidecar so
    // the anti-leak row and the custom DNS page never blame each
    // other's skip. Applied (including anti-leak off) deletes it.
    recordInjectStatus(context.dnsAntiLeakStatusFile(), outcome.antiLeakResult)
    return outcome.result
}

private class DnsInjectOutcome(
    val result: InjectResult,
    val antiLeakResult: InjectResult,
)

/**
 * Whether the DNS anti-leak preset is in the persist override
 * (#30): respect-rules=true is written only by the preset (the
 * override page has no row for it), and reading override.json
 * directly is the cross-process-safe signal — the switch itself
 * lives in the app process's preferences.
 */
private fun isDnsAntiLeakPresetActive(context: Context): Boolean = try {
    val file = context.filesDir.resolve("clash/override.json")
    if (!file.exists()) {
        false
    } else {
        JSONObject(file.readText())
            .optJSONObject("dns")
            ?.optBoolean("respect-rules", false) == true
    }
} catch (e: Exception) {
    Log.w("Read override for DNS anti-leak state failed: $e", e)
    false
}

private fun injectDnsInner(context: Context, profileDir: File): DnsInjectOutcome {
    try {
        val configFile = profileDir.resolve("config.yaml")

        if (!configFile.exists()) {
            return DnsInjectOutcome(InjectResult.Applied, InjectResult.Applied)
        }

        val settings = loadCustomDnsStrict(context, context.customDnsFile())
        val antiLeakActive = isDnsAntiLeakPresetActive(context)

        // #44 injection backstop: an invalid address that reached
        // the file without the editor's save check (backup restore,
        // hand-edited JSON) fails the load with the field and line
        // named, instead of the core rejecting the whole profile
        // with an error that points nowhere.
        if (settings.enabled) {
            val errors = validateCustomDns(settings)
            if (errors.isNotEmpty()) {
                val first = errors.first()
                Log.w(
                    "Custom DNS invalid ${first.field} line ${first.line}: ${first.value}",
                )
                val failed = InjectResult.Failed(
                    context.getString(
                        R.string.custom_dns_invalid_address,
                        first.field,
                        first.line,
                    ),
                )
                return DnsInjectOutcome(failed, failed)
            }
        }

        val original = configFile.readText()
        val lines = original.split("\n")
            .map { it.trimEnd('\r') }
            .toMutableList()

        if (lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        stripCustomDns(lines)

        val nameservers = settings.nameservers.sanitized()
        val fallback = settings.fallback.sanitized()

        val customActive = settings.enabled &&
            (nameservers.isNotEmpty() || fallback.isNotEmpty())

        var result: InjectResult = InjectResult.Applied
        var antiLeakResult: InjectResult = InjectResult.Applied
        if (customActive || antiLeakActive) {
            // #30: while either feature owns DNS, the profile's
            // bypass fields (nameserver-policy / default-nameserver
            // / direct-nameserver) are commented out and a plain
            // bootstrap default-nameserver is written, so no
            // resolution path routes around the chosen servers.
            // Anti-leak alone (custom DNS off) still gets this
            // block; the preset lists themselves live in the
            // override and are not duplicated here.
            val inserted = insertDnsBlock(
                lines,
                nameservers = if (customActive) nameservers else emptyList(),
                fallback = if (customActive) fallback else emptyList(),
                manageServerLists = customActive,
            )
            if (!inserted) {
                val skipped = InjectResult.Skipped(
                    context.getString(R.string.custom_dns_streaming_skip),
                )
                if (customActive) result = skipped
                if (antiLeakActive) antiLeakResult = skipped
            }
        } else if (settings.enabled) {
            // On but nothing to write: a soft skip, not a failure —
            // the user may be mid-edit, and blocking the load over an
            // empty list would be too heavy.
            result = InjectResult.Skipped(context.getString(R.string.custom_dns_nothing_entered))
        }

        val updated = lines.joinToString("\n") + "\n"

        if (updated != original) {
            configFile.writeText(updated)
        }

        return DnsInjectOutcome(result, antiLeakResult)
    } catch (e: Exception) {
        Log.w("Inject custom DNS failed: $e", e)
        // The strict loader already phrases its own failure in plain
        // words; anything else is a profile read/write problem.
        val reason = if (e is IllegalStateException) {
            e.message ?: context.getString(R.string.custom_dns_file_corrupt)
        } else {
            context.getString(R.string.custom_dns_inject_failed)
        }
        val failed = InjectResult.Failed(reason)
        return DnsInjectOutcome(failed, failed)
    }
}

/** Entries must stay single YAML scalars: no whitespace, no comment starts. */
private fun List<String>.sanitized(): List<String> =
    map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.none { c -> c.isWhitespace() } }

/** Remove a previously injected block and restore overridden lines. */
private fun stripCustomDns(lines: MutableList<String>) {
    val begin = lines.indexOfFirst { it.trim() == CUSTOM_DNS_BEGIN }

    if (begin >= 0) {
        var end = -1
        for (i in begin until lines.size) {
            if (lines[i].trim() == CUSTOM_DNS_END) {
                end = i
                break
            }
            // Only indented lines may sit between the markers.
            if (i > begin && lines[i].isNotEmpty() && !lines[i].startsWith(" ")) break
        }

        val last = if (end >= 0) end else begin
        lines.subList(begin, last + 1).clear()
    }

    for (i in lines.indices) {
        val line = lines[i]
        val marker = line.indexOf(DNS_OVERRIDDEN_PREFIX)

        if (marker >= 0 && line.trimStart().startsWith("#")) {
            lines[i] = line.substring(marker + DNS_OVERRIDDEN_PREFIX.length)
        }
    }

    // #42: a converted flow-style section carries its original
    // lines in marker comments; put them back verbatim and drop
    // the whole converted section (header, markers, preserved
    // children — the originals already contain every key).
    val flowMarker = lines.indexOfFirst {
        it.trimStart().startsWith(DNS_FLOW_ORIGINAL_PREFIX)
    }
    if (flowMarker >= 0) {
        var header = -1
        for (i in flowMarker downTo 0) {
            if (DNS_KEY.matches(lines[i])) {
                header = i
                break
            }
        }
        if (header >= 0) {
            val end = sectionEnd(lines, header)
            val originals = mutableListOf<String>()
            for (i in header until end) {
                val line = lines[i]
                val markerAt = line.indexOf(DNS_FLOW_ORIGINAL_PREFIX)
                if (markerAt >= 0 && line.trimStart().startsWith("#")) {
                    val after = line.substring(markerAt + DNS_FLOW_ORIGINAL_PREFIX.length)
                    originals += if (after.startsWith(" ")) after.substring(1) else after
                }
            }
            if (originals.isNotEmpty()) {
                lines.subList(header, end).clear()
                lines.addAll(header, originals)
            }
        }
    }

    // If we created the dns: section ourselves and it is empty again,
    // drop its header line as well.
    val header = lines.indexOfFirst { DNS_KEY.matches(it) && it.contains(DNS_SECTION_MARK) }

    if (header >= 0) {
        var hasChild = false
        for (i in header + 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank() || line.startsWith("#")) continue
            if (line.startsWith(" ")) {
                hasChild = true
            }
            break
        }

        if (!hasChild) {
            lines.removeAt(header)
        }
    }
}

/** Index just past the end of the section starting at [start] (the key line). */
private fun sectionEnd(lines: List<String>, start: Int): Int {
    for (i in start + 1 until lines.size) {
        val line = lines[i]
        if (line.isNotBlank() && !line.startsWith(" ") && !line.startsWith("#")) {
            return i
        }
    }

    return lines.size
}

/**
 * Plain direct resolvers written as default-nameserver whenever the
 * bypass fields are cleared (#30): they only bootstrap resolution
 * of the chosen servers' own hostnames (DoH endpoints), the same
 * role the anti-leak preset's proxy-server-nameserver fill plays.
 * Keep in step with DnsAntiLeak's preset direct list.
 */
private val BOOTSTRAP_DEFAULT_NAMESERVER = listOf("223.5.5.5", "119.29.29.29")

private fun insertDnsBlock(
    lines: MutableList<String>,
    nameservers: List<String>,
    fallback: List<String>,
    manageServerLists: Boolean,
): Boolean {
    var dnsIndex = lines.indexOfFirst { DNS_KEY.matches(it) }

    if (dnsIndex >= 0 && !DNS_KEY_LINE.matches(lines[dnsIndex])) {
        // #42: dns: has an inline value. A flow-style mapping is
        // converted to block style (original lines preserved in
        // marker comments, every key kept as a child) and then
        // goes through the exact same block path below; anything
        // else (alias/anchor/scalar) is left alone as before.
        if (!convertFlowDns(lines, dnsIndex)) {
            Log.w("Custom DNS skipped: dns section is not a convertible flow mapping")
            return false
        }
        Log.d("Custom DNS: flow-style dns section converted to block style")
    }

    if (dnsIndex < 0) {
        lines += "dns: # $DNS_SECTION_MARK"
        dnsIndex = lines.lastIndex
    }

    val end = sectionEnd(lines, dnsIndex)

    // Child indent: learn it from the first indented child, default 2.
    var childIndent = 2
    for (i in dnsIndex + 1 until end) {
        if (lines[i].startsWith(" ") && lines[i].isNotBlank()) {
            childIndent = lines[i].length - lines[i].trimStart().length
            break
        }
    }

    val pad = " ".repeat(childIndent)
    // Managed keys are commented out and (where listed below)
    // rewritten inside the block. The bypass fields are always
    // managed here (#30); enable/nameserver/fallback only when
    // custom DNS owns the lists — anti-leak alone must not strip
    // the profile's lists, its preset supersedes them through the
    // override instead.
    val keyName = if (manageServerLists) {
        Regex(
            """(enable|nameserver|fallback|nameserver-policy|""" +
                """default-nameserver|direct-nameserver)\s*:.*""",
        )
    } else {
        Regex("""(nameserver-policy|default-nameserver|direct-nameserver)\s*:.*""")
    }

    fun isManagedKey(line: String): Boolean =
        line.startsWith(pad) &&
            !line.substring(childIndent).startsWith(" ") &&
            keyName.matches(line.substring(childIndent))

    // Comment out the profile's own managed keys (and their list items)
    // so the injected block below is the only definition left.
    var i = dnsIndex + 1
    while (i < end) {
        if (isManagedKey(lines[i])) {
            val keyIndent = lines[i].length - lines[i].trimStart().length
            lines[i] = DNS_OVERRIDDEN_PREFIX + lines[i]
            i++

            // List items / continuation lines of this key sit deeper
            // (or are same-indent sequence entries).
            while (i < end) {
                val item = lines[i]
                if (item.isBlank()) {
                    i++
                    continue
                }
                val itemIndent = item.length - item.trimStart().length
                if (itemIndent > keyIndent || (itemIndent >= keyIndent && item.trimStart().startsWith("-"))) {
                    lines[i] = DNS_OVERRIDDEN_PREFIX + item
                    i++
                } else {
                    break
                }
            }
        } else {
            i++
        }
    }

    val block = mutableListOf(pad + CUSTOM_DNS_BEGIN)
    if (manageServerLists) {
        block += pad + "enable: true"
        if (nameservers.isNotEmpty()) {
            block += pad + "nameserver:"
            nameservers.mapTo(block) { "$pad  - $it" }
        }
        if (fallback.isNotEmpty()) {
            block += pad + "fallback:"
            fallback.mapTo(block) { "$pad  - $it" }
        }
    }
    block += pad + "default-nameserver:"
    BOOTSTRAP_DEFAULT_NAMESERVER.mapTo(block) { "$pad  - $it" }
    block += pad + CUSTOM_DNS_END

    lines.addAll(dnsIndex + 1, block)
    return true
}

/** Keys the injection manages; written unquoted after conversion. */
private val DNS_MANAGED_KEYS = setOf(
    "enable", "nameserver", "fallback",
    "nameserver-policy", "default-nameserver", "direct-nameserver",
)

/**
 * Convert a flow-style `dns: {...}` section (possibly spanning
 * several lines) at [dnsIndex] into block style in place (#42):
 *
 * ```
 * dns: # TuxunDL-DNS-SECTION
 *   # TuxunDL-DNS-FLOW-ORIGINAL dns: {enable: true, listen: 0.0.0.0:53}
 *   enable: true
 *   listen: 0.0.0.0:53
 * ```
 *
 * Every top-level key is preserved with its raw value (nested
 * flow maps/lists stay flow values under the block key, which is
 * valid YAML), so no profile setting is lost; the marker comments
 * let [stripCustomDns] restore the original lines exactly.
 * Returns false — leaving [lines] untouched — when the inline
 * value is not a plain flow mapping we can split safely.
 */
private fun convertFlowDns(lines: MutableList<String>, dnsIndex: Int): Boolean {
    val rest = lines[dnsIndex].substringAfter(':').trimStart()
    if (!rest.startsWith("{")) return false

    var consumed = 0
    var flowText = ""
    var endIndex = -1
    while (dnsIndex + consumed < lines.size && consumed <= 200) {
        flowText += if (consumed == 0) rest else "\n" + lines[dnsIndex + consumed]
        consumed++

        val stripped = stripFlowComments(flowText)
        endIndex = flowMappingEnd(stripped)
        if (endIndex >= 0) {
            // Only a comment may follow the closing brace (comments
            // are already stripped, so anything left is real data
            // we would silently drop).
            if (stripped.substring(endIndex + 1).isNotBlank()) return false
            flowText = stripped
            break
        }
    }
    if (endIndex < 0) return false

    val children = mutableListOf<String>()
    for (entry in splitFlowEntries(flowText.substring(1, endIndex))) {
        if (entry.isBlank()) continue

        val (keyRaw, valueRaw) = parseFlowEntry(entry) ?: return false
        val plainKey = unquoteFlowKey(keyRaw.trim())
        val writeKey = if (plainKey in DNS_MANAGED_KEYS) {
            plainKey
        } else {
            collapseFlowWhitespace(keyRaw)
        }
        val value = valueRaw?.let { collapseFlowWhitespace(it) }
            ?.takeIf { it.isNotEmpty() }

        children += if (value == null) "  $writeKey:" else "  $writeKey: $value"
    }

    val originals = lines.subList(dnsIndex, dnsIndex + consumed).toList()
    val replacement = mutableListOf("dns: # $DNS_SECTION_MARK")
    originals.mapTo(replacement) { "  $DNS_FLOW_ORIGINAL_PREFIX $it" }
    replacement += children

    lines.subList(dnsIndex, dnsIndex + consumed).clear()
    lines.addAll(dnsIndex, replacement)
    return true
}

/** Remove YAML comments (quote-aware) from flow text, keeping newlines. */
private fun stripFlowComments(text: String): String {
    val out = StringBuilder()
    var inSingle = false
    var inDouble = false
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            inDouble -> {
                out.append(c)
                if (c == '\\' && i + 1 < text.length) {
                    out.append(text[i + 1])
                    i++
                } else if (c == '"') {
                    inDouble = false
                }
            }
            inSingle -> {
                out.append(c)
                if (c == '\'') {
                    if (i + 1 < text.length && text[i + 1] == '\'') {
                        out.append('\'')
                        i++
                    } else {
                        inSingle = false
                    }
                }
            }
            c == '"' -> {
                inDouble = true
                out.append(c)
            }
            c == '\'' -> {
                inSingle = true
                out.append(c)
            }
            c == '#' && (i == 0 || text[i - 1].isWhitespace() || text[i - 1] in ",{[") -> {
                while (i < text.length && text[i] != '\n') i++
                continue
            }
            else -> out.append(c)
        }
        i++
    }
    return out.toString()
}

/**
 * Index of the `}` matching the opening `{` of [text] (quote- and
 * nesting-aware), or -1 when the mapping does not close yet.
 */
private fun flowMappingEnd(text: String): Int {
    val stack = mutableListOf<Char>()
    var inSingle = false
    var inDouble = false
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            inDouble -> {
                if (c == '\\') i++
                else if (c == '"') inDouble = false
            }
            inSingle -> {
                if (c == '\'') {
                    if (i + 1 < text.length && text[i + 1] == '\'') i++
                    else inSingle = false
                }
            }
            c == '"' -> inDouble = true
            c == '\'' -> inSingle = true
            c == '{' || c == '[' -> stack.add(c)
            c == '}' || c == ']' -> {
                val open = if (c == '}') '{' else '['
                if (stack.isEmpty() || stack.removeAt(stack.lastIndex) != open) return -1
                if (stack.isEmpty()) return i
            }
        }
        i++
    }
    return -1
}

/** Split flow-mapping inner text on top-level commas. */
private fun splitFlowEntries(inner: String): List<String> {
    val entries = mutableListOf<String>()
    var depth = 0
    var inSingle = false
    var inDouble = false
    var start = 0
    var i = 0
    while (i < inner.length) {
        val c = inner[i]
        when {
            inDouble -> {
                if (c == '\\') i++
                else if (c == '"') inDouble = false
            }
            inSingle -> {
                if (c == '\'') {
                    if (i + 1 < inner.length && inner[i + 1] == '\'') i++
                    else inSingle = false
                }
            }
            c == '"' -> inDouble = true
            c == '\'' -> inSingle = true
            c == '{' || c == '[' -> depth++
            c == '}' || c == ']' -> depth--
            c == ',' && depth == 0 -> {
                entries += inner.substring(start, i)
                start = i + 1
            }
        }
        i++
    }
    entries += inner.substring(start)
    return entries
}

/**
 * Split one flow entry into raw key and raw value (null value =
 * no colon, i.e. a null-valued key). Null return = an entry shape
 * we refuse to guess at (complex `?` keys, anchored/aliased keys,
 * block scalars), which aborts the whole conversion.
 */
private fun parseFlowEntry(entryRaw: String): Pair<String, String?>? {
    val entry = entryRaw.trim()
    if (entry.isEmpty() || entry == "?" || entry.startsWith("? ") ||
        entry.startsWith("&") || entry.startsWith("*")
    ) {
        return null
    }

    var depth = 0
    var inSingle = false
    var inDouble = false
    var i = 0
    while (i < entry.length) {
        val c = entry[i]
        when {
            inDouble -> {
                if (c == '\\') i++
                else if (c == '"') inDouble = false
            }
            inSingle -> {
                if (c == '\'') {
                    if (i + 1 < entry.length && entry[i + 1] == '\'') i++
                    else inSingle = false
                }
            }
            c == '"' -> inDouble = true
            c == '\'' -> inSingle = true
            c == '{' || c == '[' -> depth++
            c == '}' || c == ']' -> depth--
            c == ':' && depth == 0 -> {
                val key = entry.substring(0, i).trim()
                val next = entry.getOrNull(i + 1)
                // A colon only separates key/value when followed by
                // space/end (plain scalars like 0.0.0.0:53 or URLs
                // keep theirs), or right after a quoted key
                // (JSON style {"a":1}).
                if (next == null || next.isWhitespace() ||
                    key.endsWith("\"") || key.endsWith("'")
                ) {
                    if (key.isEmpty()) return null
                    val value = entry.substring(i + 1).trim()
                    if (value.startsWith("|") || value.startsWith(">")) return null
                    return key to value
                }
            }
        }
        i++
    }

    return entry to null
}

private fun unquoteFlowKey(key: String): String = when {
    key.length >= 2 && key.first() == '"' && key.last() == '"' ->
        key.substring(1, key.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
    key.length >= 2 && key.first() == '\'' && key.last() == '\'' ->
        key.substring(1, key.length - 1).replace("''", "'")
    else -> key
}

/** Collapse whitespace runs outside quotes to one space (multi-line flow). */
private fun collapseFlowWhitespace(text: String): String {
    val out = StringBuilder()
    var inSingle = false
    var inDouble = false
    var pendingSpace = false
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            inDouble -> {
                out.append(if (c == '\n') ' ' else c)
                if (c == '\\' && i + 1 < text.length) {
                    out.append(text[i + 1])
                    i++
                } else if (c == '"') {
                    inDouble = false
                }
            }
            inSingle -> {
                out.append(if (c == '\n') ' ' else c)
                if (c == '\'') {
                    if (i + 1 < text.length && text[i + 1] == '\'') {
                        out.append('\'')
                        i++
                    } else {
                        inSingle = false
                    }
                }
            }
            c.isWhitespace() -> pendingSpace = out.isNotEmpty()
            else -> {
                if (pendingSpace) out.append(' ')
                pendingSpace = false
                if (c == '"') inDouble = true
                if (c == '\'') inSingle = true
                out.append(c)
            }
        }
        i++
    }
    return out.toString()
}
