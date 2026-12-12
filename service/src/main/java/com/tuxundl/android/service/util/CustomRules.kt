package com.tuxundl.android.service.util

import android.content.Context
import com.tuxundl.android.common.log.Log
import com.tuxundl.android.service.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * One user-defined routing rule from the visual rule editor.
 *
 * Rules are stored per profile as a JSON array in
 * `filesDir/custom-rules/<uuid>.json`. The editor (app process) writes the
 * file; [injectCustomRules] (background process, see ConfigurationModule)
 * reads it right before the core loads the profile and splices the enabled
 * rules into the top of the profile's `rules:` section. A file is used
 * instead of SharedPreferences because the two processes cannot reliably
 * share preferences.
 */
data class CustomRule(
    val type: String,
    val payload: String,
    val target: String,
    val noResolve: Boolean = false,
    val enabled: Boolean = true,
) {
    /** One mihomo rule line, without the leading "- ". */
    fun toRuleText(): String {
        // \r as well as \n (#45): a CR smuggled in through a
        // backup file or hand-edited JSON used to survive into
        // config.yaml and split the rule line.
        val cleanPayload = payload.trim().replace("\n", "").replace("\r", "")
        val cleanTarget = target.trim().replace("\n", "").replace("\r", "")

        return if (type == "MATCH") {
            "MATCH,$cleanTarget"
        } else {
            val base = "$type,$cleanPayload,$cleanTarget"

            if (noResolve) "$base,no-resolve" else base
        }
    }

    companion object {
        /** Rule types offered by the editor, in display order. */
        val TYPES = listOf(
            "DOMAIN",
            "DOMAIN-SUFFIX",
            "DOMAIN-KEYWORD",
            "IP-CIDR",
            "IP-CIDR6",
            "GEOIP",
            "GEOSITE",
            "DST-PORT",
            "PROCESS-NAME",
            "MATCH",
        )

        /** Types where the no-resolve flag is meaningful. */
        val NO_RESOLVE_TYPES = setOf("IP-CIDR", "IP-CIDR6", "GEOIP")
    }
}

fun Context.customRulesDir(): File = filesDir.resolve("custom-rules")

fun Context.customRulesFile(uuid: UUID): File =
    customRulesDir().resolve("$uuid.json")

/** Tolerant read: a missing or broken file simply means "no rules". */
fun loadCustomRules(file: File): List<CustomRule> {
    if (!file.exists()) return emptyList()

    return try {
        parseCustomRules(file.readText())
    } catch (e: Exception) {
        Log.w("Read custom rules ${file.name} failed: $e", e)

        emptyList()
    }
}

/**
 * Strict read for the injection path (1.7.11 #13): unlike the tolerant
 * [loadCustomRules] the settings UI keeps using, a rules file that
 * exists but cannot be parsed is a hard failure — silently treating it
 * as "no rules" would run the tunnel without the rules the user thinks
 * are on. Throws [IllegalStateException] with a plain-language reason
 * the caller can show as-is.
 */
fun loadCustomRulesStrict(context: Context, file: File): List<CustomRule> {
    if (!file.exists()) return emptyList()

    try {
        return parseCustomRules(file.readText())
    } catch (e: Exception) {
        throw IllegalStateException(context.getString(R.string.custom_rules_file_corrupt))
    }
}

private fun parseCustomRules(text: String): List<CustomRule> {
    val array = JSONArray(text)

    return List(array.length()) { index ->
        val item = array.getJSONObject(index)

        CustomRule(
            type = item.optString("type", "DOMAIN"),
            payload = item.optString("payload", ""),
            target = item.optString("target", "DIRECT"),
            noResolve = item.optBoolean("noResolve", false),
            enabled = item.optBoolean("enabled", true),
        )
    }
}

fun saveCustomRules(file: File, rules: List<CustomRule>) {
    val array = JSONArray()

    rules.forEach { rule ->
        array.put(
            JSONObject()
                .put("type", rule.type)
                .put("payload", rule.payload)
                .put("target", rule.target)
                .put("noResolve", rule.noResolve)
                .put("enabled", rule.enabled)
        )
    }

    file.parentFile?.mkdirs()
    file.writeText(array.toString())
}

/**
 * Why a custom rule cannot be written into config.yaml (#45), or
 * null when it can. Checked at save time in the editor/activity
 * and again at injection, because backup restore and hand-edited
 * JSON reach the file without passing the editor: an unknown
 * type, a comma in payload/target (which would split the rule
 * into extra fields), CR/LF, an empty target, or a malformed
 * CIDR/port payload used to fail the whole profile load in the
 * core, or silently route somewhere unintended. The reason is a
 * short English diagnostic for logs; the UI phrases its own
 * message. Target existence (a real group/node name) is not
 * checked: groups only exist once a profile is loaded, and a
 * target naming nothing is the core's load error to report.
 */
fun CustomRule.validationError(): String? {
    if (type !in CustomRule.TYPES) return "unknown type \"$type\""
    if (target.isBlank()) return "empty target"
    if (target.any { it == ',' || it == '\n' || it == '\r' }) {
        return "target contains a comma or line break"
    }
    if (type == "MATCH") return null

    if (payload.isBlank()) return "empty payload"
    if (payload.any { it == ',' || it == '\n' || it == '\r' }) {
        return "payload contains a comma or line break"
    }

    val noWhitespaceTypes = setOf(
        "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD",
        "IP-CIDR", "IP-CIDR6", "GEOIP", "GEOSITE", "DST-PORT",
    )
    if (type in noWhitespaceTypes && payload.any { it.isWhitespace() }) {
        return "payload contains whitespace"
    }

    when (type) {
        "IP-CIDR" -> {
            val parts = payload.trim().split('/')
            val prefix = parts.getOrNull(1)?.toIntOrNull()
            if (parts.size != 2 || prefix == null || prefix !in 0..32 ||
                !isValidIpv4ForRule(parts[0])
            ) return "payload is not an IPv4 CIDR"
        }
        "IP-CIDR6" -> {
            val parts = payload.trim().split('/')
            val prefix = parts.getOrNull(1)?.toIntOrNull()
            if (parts.size != 2 || prefix == null || prefix !in 0..128 ||
                ':' !in parts[0]
            ) return "payload is not an IPv6 CIDR"
        }
        "DST-PORT" -> {
            // Single ports, ranges (80-443) and slash lists.
            val segments = payload.trim().split('/')
            val valid = segments.all { segment ->
                val bounds = segment.split('-')
                bounds.size in 1..2 && bounds.all { bound ->
                    bound.toIntOrNull()?.let { it in 1..65535 } == true
                }
            }
            if (!valid) return "payload is not a port or port range"
        }
    }

    return null
}

private fun isValidIpv4ForRule(host: String): Boolean {
    val parts = host.split('.')
    return parts.size == 4 && parts.all { part ->
        part.isNotEmpty() && part.length <= 3 &&
            part.all { it.isDigit() } &&
            (part.toIntOrNull() ?: -1) in 0..255
    }
}

/**
 * First invalid enabled rule as (1-based index, reason), or null.
 * Disabled rules are skipped: a broken rule the user already
 * turned off must not block saving or loading the rest.
 */
fun firstInvalidCustomRule(rules: List<CustomRule>): Pair<Int, String>? {
    rules.forEachIndexed { index, rule ->
        if (rule.enabled) {
            rule.validationError()?.let { return (index + 1) to it }
        }
    }
    return null
}

private const val CUSTOM_RULES_BEGIN = "# TuxunDL-CUSTOM-RULES-BEGIN"
private const val CUSTOM_RULES_END = "# TuxunDL-CUSTOM-RULES-END"

/**
 * Splice the enabled custom rules of [uuid] into `config.yaml` inside
 * [profileDir], right under the top-level `rules:` key so they win over the
 * profile's own rules. The injected block is wrapped in marker comments and
 * any previously injected block is removed first, so repeated loads never
 * stack duplicates.
 *
 * Returns what happened (1.7.11 #13) instead of swallowing failures:
 * [InjectResult.Failed] when the rules file is broken or the profile
 * cannot be read/written — the caller fails the load; [InjectResult.Skipped]
 * when the profile uses a flow-style `rules:` list the block cannot be
 * spliced into — the load goes on, and the settings page shows "未生效"
 * from the status sidecar file this writes. [InjectResult.Applied] also
 * covers "no (enabled) rules".
 */
fun injectCustomRules(context: Context, profileDir: File, uuid: UUID): InjectResult {
    val result = injectRulesInner(context, profileDir, uuid)
    recordInjectStatus(context.customRulesStatusFile(uuid), result)
    return result
}

private fun injectRulesInner(context: Context, profileDir: File, uuid: UUID): InjectResult {
    try {
        val configFile = profileDir.resolve("config.yaml")

        if (!configFile.exists()) return InjectResult.Applied

        val allRules = loadCustomRulesStrict(context, context.customRulesFile(uuid))

        // #45 injection backstop (see validationError): fail the
        // load naming the rule instead of splicing a line the core
        // will reject without saying which rule it was.
        firstInvalidCustomRule(allRules)?.let { (index, reason) ->
            Log.w("Custom rule #$index invalid: $reason")
            // TODO(i18n): new key custom_rules_invalid_rule
            // (service, %1$d index) replaces this placeholder in
            // the wrap; see leg C report.
            return InjectResult.Failed(
                context.getString(R.string.custom_rules_inject_failed),
            )
        }

        val rules = allRules.filter { it.enabled }

        val original = configFile.readText()
        val lines = original.split("\n")
            .map { it.trimEnd('\r') }
            .toMutableList()

        // Drop the trailing empty entry produced by a final newline; the
        // file is re-terminated when written back.
        if (lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        stripInjectedBlock(lines)

        var result: InjectResult = InjectResult.Applied
        if (rules.isNotEmpty()) {
            // Match the profile's own rules indentation (#1), same
            // as the CN direct block: hardcoded two spaces corrupt
            // 0-indent profiles and swallow rules in 4-indent ones.
            val pad = " ".repeat(detectRulesIndent(lines))
            val block = mutableListOf(CUSTOM_RULES_BEGIN)
            rules.mapTo(block) { pad + "- " + it.toRuleText() }
            block += CUSTOM_RULES_END

            if (!insertRulesBlock(lines, block)) {
                result = InjectResult.Skipped(context.getString(R.string.custom_rules_streaming_skip))
            }
        }

        val updated = lines.joinToString("\n") + "\n"

        if (updated != original) {
            configFile.writeText(updated)
        }

        return result
    } catch (e: Exception) {
        Log.w("Inject custom rules for $uuid failed: $e", e)
        // The strict loader already phrases its own failure in plain
        // words; anything else is a profile read/write problem.
        val reason = if (e is IllegalStateException) {
            e.message ?: context.getString(R.string.custom_rules_file_corrupt)
        } else {
            context.getString(R.string.custom_rules_inject_failed)
        }
        return InjectResult.Failed(reason)
    }
}

/**
 * Remove a previously injected block (markers inclusive), if present.
 * Entries may sit at any indentation (#1: older builds always wrote
 * two spaces, current ones follow the profile), so rule lines at
 * any indent are accepted between the markers — that is also what
 * lets a config an older build already broke heal on the next load.
 * Only rule/comment/blank lines may sit between the markers;
 * anything else means the block is malformed, and only the BEGIN
 * marker itself is removed rather than guessing.
 */
private fun stripInjectedBlock(lines: MutableList<String>) {
    val begin = lines.indexOfFirst { it.trim() == CUSTOM_RULES_BEGIN }

    if (begin < 0) return

    var end = -1
    for (i in begin + 1 until lines.size) {
        val line = lines[i]
        if (line.trim() == CUSTOM_RULES_END) {
            end = i
            break
        }
        if (line.isNotBlank() && !line.trimStart().startsWith("#") &&
            !RULE_ENTRY.matches(line)
        ) break
    }

    val last = if (end >= 0) end else begin
    lines.subList(begin, last + 1).clear()
}

private val RULES_KEY = Regex("""^rules\s*:.*$""")
private val RULES_EMPTY_FLOW = Regex("""^rules\s*:\s*\[\s*]\s*$""")
private val RULES_FLOW = Regex("""^rules\s*:\s*\[.*$""")

/** Insert [block] at the top of the top-level `rules:` section.
 * Returns false when the profile uses a non-empty flow-style list the
 * block cannot be spliced into (the caller reports a soft skip). */
private fun insertRulesBlock(lines: MutableList<String>, block: List<String>): Boolean {
    val index = lines.indexOfFirst { RULES_KEY.matches(it) }

    when {
        index < 0 -> {
            // No rules section at all: append one at the end of the file.
            lines += "rules:"
            lines += block
            return true
        }
        RULES_EMPTY_FLOW.matches(lines[index]) -> {
            lines[index] = "rules:"
            lines.addAll(index + 1, block)
            return true
        }
        RULES_FLOW.matches(lines[index]) -> {
            // A non-empty flow-style list cannot take block entries;
            // leave the profile untouched rather than corrupting it.
            Log.w("Custom rules skipped: profile uses a flow-style rules list")
            return false
        }
        else -> {
            lines.addAll(index + 1, block)
            return true
        }
    }
}
