package com.tuxundl.windows

/**
 * Turns a subscription profile (a mihomo YAML config, the same format
 * the Android edition consumes) into the config the Windows core runs
 * with: this app owns the ports and the controller address, and TUN
 * mode adds its block when the profile does not define one itself.
 *
 * Safety rules (win 1.6.13, audit #9 / #19):
 * - mixed-port outside 1..65535 falls back to 7890 (audit #67);
 * - log-level / mode only ever take values the app itself offers;
 *   anything else (hand-edited settings, a tampered backup, a hostile
 *   profile) falls back to the default instead of being pasted into
 *   the config — a value containing newlines must never smuggle an
 *   extra top-level key (dns:, tun:, ...) into the core config.
 * - Any secret the subscription ships (secret / external-controller-
 *   secret) is deleted here (#19). Since #107 the app then writes
 *   its own per-start random secret when the caller supplies one
 *   ([build]'s controllerSecret), so the loopback controller
 *   answers only this app's client — another local process (or a
 *   leftover core from an earlier session, whose secret has since
 *   rotated) can no longer drive it unauthenticated. With no
 *   secret supplied the old no-auth behaviour is kept.
 * - The TUN switch always wins over whatever tun: block the
 *   subscription ships: on forces enable=true / stack=system, off
 *   forces enable=false.
 *
 * Key matching (win 1.6.15, audit #42): the desktop has no YAML
 * library, so top-level keys are matched with normalization instead
 * of an exact prefix: surrounding whitespace is trimmed, whitespace
 * before the colon is allowed, one pair of quotes is stripped, and
 * case is ignored. Every top-level occurrence of a managed key —
 * including duplicates and each occurrence's indented block value —
 * is removed, then exactly one canonical key is written back, so a
 * subscription can never leave a second mixed-port /
 * external-controller / allow-lan (or a second secret / tun block)
 * behind for the core to pick instead of ours. Indented lines are
 * never top-level keys, so nested content (a dns: mode:, a proxy
 * named like a managed key, block-scalar text) is left untouched,
 * as are all unmanaged top-level keys and their blocks.
 */
object ConfigFactory {

    /** Log levels the app itself ever offers (SettingsPage). */
    private val LOG_LEVELS = setOf("info", "warning", "error", "silent")

    /** Core modes the app itself ever offers (Main). */
    private val CORE_MODES = setOf("rule", "global", "direct")

    fun build(
        profileYaml: String,
        mixedPort: Int = 7890,
        controllerPort: Int = 9090,
        tunMode: Boolean = false,
        logLevel: String = "info",
        mode: String = "rule",
        // #107: this start's random controller secret, generated
        // and held in memory by CoreBridge. Empty keeps the old
        // behaviour (subscription secret stripped, none written).
        // The caller passes a hex token; it is written verbatim as
        // the top-level secret value.
        controllerSecret: String = "",
        // Linux TUN only: the core then runs as root (pkexec, or
        // the app itself is root), so profile-controlled keys
        // that make a root process open extra listeners or read
        // and write arbitrary paths are clamped below. Windows
        // TUN keeps its historical config byte for byte — the
        // caller passes this only for Linux TUN.
        clampRootTun: Boolean = false,
    ): String {
        // Whitelist first: an illegal value falls back to the default
        // and can never carry an injected top-level key into the config.
        val safeLogLevel = if (logLevel in LOG_LEVELS) logLevel else "info"
        val safeMode = if (mode in CORE_MODES) mode else "rule"
        // Audit #67: a hand-edited or damaged settings file must not
        // hand the core an impossible port; 7890 is the app default.
        val safeMixedPort = if (mixedPort in 1..65535) mixedPort else 7890

        // A BOM is only legal at the very start of the stream; once
        // keys are inserted above the first line it would sit in the
        // middle of the document, so drop it up front.
        var out = profileYaml.removePrefix("\uFEFF")
        // #19: strip the subscription's own secrets, then (#107)
        // write this start's own secret in their place. The strip
        // runs first and overrideTopLevel removes every remaining
        // occurrence, so exactly one secret line — ours — survives.
        out = removeTopLevel(out, "secret")
        out = removeTopLevel(out, "external-controller-secret")
        if (controllerSecret.isNotEmpty()) {
            out = overrideTopLevel(out, "secret", controllerSecret)
        }
        out = overrideTopLevel(out, "mixed-port", safeMixedPort.toString())
        out = overrideTopLevel(out, "external-controller", "127.0.0.1:$controllerPort")
        out = overrideTopLevel(out, "allow-lan", "false")
        out = overrideTopLevel(out, "log-level", safeLogLevel)
        out = overrideTopLevel(out, "mode", safeMode)
        if (clampRootTun) out = clampRootTunKeys(out)
        out = forceTun(out, tunMode, clampRootTun)

        return out
    }

    // ---- normalized key matching (audit #42) ----

    /**
     * Normalized key of a column-0 mapping line, or null when the
     * line is not a top-level key line: blank, a comment, indented
     * (a nested sub-key is never a top-level key), a list item, or
     * no key colon at all. Normalization: whitespace around the key
     * and before the colon is trimmed, one pair of single or double
     * quotes is stripped, and the result is lower-cased, so
     * "Mixed-Port : 7890", "'mixed-port': 7890" and "mixed-port: 7890"
     * all read as "mixed-port".
     */
    private fun topLevelKey(line: String): String? {
        if (line.isEmpty()) return null
        val first = line[0]
        if (first == ' ' || first == '\t' || first == '#') return null
        if (first == '"' || first == '\'') return quotedKey(line, first)
        // Plain key: the delimiter colon is the first colon followed
        // by a space, tab, comment start, or end of line. That keeps
        // a value containing colons ("127.0.0.1:9090") from being
        // split, and a key that itself contains a colon
        // ("mode:x: y" — the key is "mode:x") from being mistaken
        // for the managed key "mode".
        var colon = -1
        for (i in line.indices) {
            if (line[i] != ':') continue
            val next = line.getOrNull(i + 1)
            if (next == null || next == ' ' || next == '\t' || next == '#') {
                colon = i
                break
            }
        }
        if (colon < 0) {
            // No delimiter colon: "mode:rule" is not valid YAML
            // mapping syntax, but it is plainly an attempt at the
            // key, so fall back to the first colon. Callers only
            // ever act on an exact managed-key match.
            colon = line.indexOf(':')
            if (colon < 0) return null
        }
        val raw = line.substring(0, colon).trim()
        if (raw.isEmpty()) return null
        // Indicators that cannot start a plain key we manage; in
        // particular a list item ("- mode: rule") or a flow entry
        // ("{mode: rule}") must never read as a top-level key.
        if (raw[0] in "-?[]{},&*!|>%@`") return null
        return raw.lowercase()
    }

    /** Normalized key of a quoted column-0 key line, or null. */
    private fun quotedKey(line: String, quote: Char): String? {
        val sb = StringBuilder()
        var i = 1
        while (i < line.length) {
            val c = line[i]
            if (quote == '"' && c == '\\' && i + 1 < line.length) {
                val next = line[i + 1]
                val unicode = if (next == 'u' && i + 5 < line.length) {
                    line.substring(i + 2, i + 6).toIntOrNull(16)
                } else {
                    null
                }
                if (unicode != null) {
                    sb.append(unicode.toChar())
                    i += 6
                } else {
                    sb.append(next)
                    i += 2
                }
                continue
            }
            if (c == quote) {
                if (quote == '\'' && line.getOrNull(i + 1) == '\'') {
                    sb.append('\'')
                    i += 2
                    continue
                }
                // Closing quote: only whitespace may precede the colon.
                var j = i + 1
                while (j < line.length && (line[j] == ' ' || line[j] == '\t')) j++
                if (j >= line.length || line[j] != ':') return null
                val raw = sb.toString().trim()
                return if (raw.isEmpty()) null else raw.lowercase()
            }
            sb.append(c)
            i++
        }
        return null
    }

    private fun indentOf(line: String): Int {
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        return i
    }

    private fun isListItem(line: String): Boolean {
        val i = indentOf(line)
        if (i >= line.length || line[i] != '-') return false
        val next = line.getOrNull(i + 1)
        return next == null || next == ' ' || next == '\t'
    }

    private fun isBlankOrComment(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.isEmpty() || trimmed.startsWith("#")
    }

    /** Whether [line] can belong to the value block of a key whose
     *  own indent is [parentIndent]: anything more indented (nested
     *  mapping, block-scalar body, plain-scalar continuation), plus
     *  sequence items at the key's own indent or deeper (YAML allows
     *  a block sequence at the same indent as its key). */
    private fun belongsToBlock(line: String, parentIndent: Int): Boolean =
        indentOf(line) > parentIndent ||
            (isListItem(line) && indentOf(line) >= parentIndent)

    /**
     * Exclusive end index of the value block belonging to the key
     * line at [start]. Blank and comment lines are only swallowed
     * when block content follows them, so a comment introducing the
     * next section survives a deletion, while a comment or blank
     * line inside the block does not orphan the lines after it.
     */
    private fun blockEnd(lines: List<String>, start: Int, parentIndent: Int): Int {
        var i = start + 1
        while (i < lines.size) {
            val line = lines[i]
            if (isBlankOrComment(line)) {
                var j = i
                while (j < lines.size && isBlankOrComment(lines[j])) j++
                if (j < lines.size && belongsToBlock(lines[j], parentIndent)) {
                    i = j
                    continue
                }
                break
            }
            if (!belongsToBlock(line, parentIndent)) break
            i++
        }
        return i
    }

    /**
     * Remove every top-level occurrence of [key] (normalized match),
     * including each occurrence's block value. Returns the remaining
     * lines and the index in them where the first removed occurrence
     * sat, or -1 when the key never appeared.
     */
    private fun stripTopLevel(lines: List<String>, key: String): Pair<List<String>, Int> {
        val kept = ArrayList<String>(lines.size)
        var firstPos = -1
        var i = 0
        while (i < lines.size) {
            if (topLevelKey(lines[i]) == key) {
                if (firstPos < 0) firstPos = kept.size
                i = blockEnd(lines, i, parentIndent = 0)
            } else {
                kept.add(lines[i])
                i++
            }
        }
        return kept to firstPos
    }

    /** Delete every top-level occurrence of [key], blocks included. */
    private fun removeTopLevel(yaml: String, key: String): String =
        stripTopLevel(yaml.lines(), key).first.joinToString("\n")

    /**
     * Replace all top-level occurrences of [key] with one canonical
     * "key: value" line, written where the first occurrence sat (or
     * prepended when the profile never had the key). Only column-0
     * keys are touched, so nested profile content is never rewritten.
     */
    private fun overrideTopLevel(yaml: String, key: String, value: String): String {
        val (kept, firstPos) = stripTopLevel(yaml.lines(), key)
        val at = if (firstPos >= 0) firstPos else prependIndex(kept)
        val out = kept.toMutableList()
        out.add(at.coerceIn(0, out.size), "$key: $value")
        return out.joinToString("\n")
    }

    /** Where a brand-new top-level key goes: after a leading
     *  document-start marker ("---", with any directives or comments
     *  before it) so the key stays inside the document, otherwise
     *  at the very top. */
    private fun prependIndex(lines: List<String>): Int {
        var i = 0
        while (i < lines.size) {
            val trimmed = lines[i].trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") ||
                trimmed.startsWith("%")
            ) {
                i++
                continue
            }
            break
        }
        if (i < lines.size) {
            val trimmed = lines[i].trim()
            if (trimmed == "---" || trimmed.startsWith("--- ") ||
                trimmed.startsWith("---\t")
            ) {
                return i + 1
            }
        }
        return 0
    }

    // ---- TUN block (audit #19, same normalization as #42) ----

    /**
     * Force the tun: block to match the TUN switch, even when the
     * subscription ships its own tun: block. On: enable=true and
     * stack=system (added when missing). Off: enable=false, the rest
     * of the block left alone. No tun: block at all and TUN off means
     * nothing to do; TUN on appends the standard block. Duplicate
     * tun: blocks (in any normalized spelling) are removed — the
     * first block's other keys are the ones kept.
     */
    private fun forceTun(
        yaml: String,
        tunMode: Boolean,
        strict: Boolean = false,
    ): String {
        val lines = yaml.lines()
        val first = lines.indexOfFirst { topLevelKey(it) == "tun" }
        if (first < 0) {
            if (!tunMode) return yaml
            // TUN_BLOCK already carries auto-route and the
            // any:53 dns-hijack; strict (Linux root core) also
            // pins the device name so a profile cannot rename
            // the interface out from under the routing setup.
            val block = if (strict) TUN_BLOCK + "  device: Meta\n" else TUN_BLOCK
            return yaml.trimEnd() + "\n\n" + block
        }
        val firstEnd = blockEnd(lines, first, parentIndent = 0)
        // A flow-style "tun: {...}" line cannot hold nested keys: the
        // inline value is dropped so the forced keys below have
        // somewhere to go (the block lines, if any, are kept).
        val block = forceTunBlock(
            lines.subList(first + 1, firstEnd), tunMode, strict,
        )
        val tail = stripTopLevel(lines.subList(firstEnd, lines.size), "tun").first
        return (lines.subList(0, first) + "tun:" + block + tail)
            .joinToString("\n")
    }

    /** The child lines of the kept tun: block with enable (and, when
     *  TUN is on, stack) forced to one canonical occurrence each. */
    private fun forceTunBlock(
        block: List<String>,
        tunMode: Boolean,
        strict: Boolean = false,
    ): List<String> {
        val content = block.filterNot { isBlankOrComment(it) }
        val childIndent = content.minOfOrNull { indentOf(it) }
        val hasMapping = childIndent != null && content.any {
            indentOf(it) == childIndent && !isListItem(it) &&
                topLevelKey(it.substring(childIndent)) != null
        }
        if (childIndent == null || !hasMapping) {
            // Empty block, or a value that is not a mapping at all
            // (a sequence, a bare scalar): nothing worth keeping,
            // and keeping it next to forced mapping keys would make
            // the output invalid YAML. Write just the forced keys.
            val forced = mutableListOf("  enable: $tunMode")
            if (tunMode) forced.add("  stack: system")
            if (tunMode && strict) {
                forced.add("  device: Meta")
                forced.add("  auto-route: true")
                forced.add("  auto-detect-interface: true")
                forced.add("  dns-hijack:")
                forced.add("    - any:53")
            }
            return forced
        }
        var kept = overrideChildKey(block, childIndent, "enable", tunMode.toString())
        if (tunMode) {
            kept = overrideChildKey(kept, childIndent, "stack", "system")
        }
        if (tunMode && strict) {
            // Linux root core: the profile must not be able to
            // turn auto-routing off, point DNS hijack elsewhere,
            // or rename the device — TUN would report connected
            // while traffic (or DNS) bypasses the core.
            kept = overrideChildKey(kept, childIndent, "device", "Meta")
            kept = overrideChildKey(kept, childIndent, "auto-route", "true")
            kept = overrideChildKey(
                kept, childIndent, "auto-detect-interface", "true",
            )
            kept = overrideChildLines(
                kept, childIndent, "dns-hijack",
                listOf("dns-hijack:", "  - any:53"),
            )
        }
        return kept
    }

    /**
     * Linux TUN root-core clamps (see [build]'s clampRootTun):
     * extra inbound listeners and controller transports are
     * removed, the mixed port binds loopback only, provider
     * cache paths are dropped (the core then caches under its
     * own home instead of a profile-chosen path a root process
     * would write), and a profile DNS listener is pinned to
     * loopback. Subscription content that only an unprivileged
     * core would act on is untouched in every other mode.
     */
    private fun clampRootTunKeys(yaml: String): String {
        var out = yaml
        for (key in listOf(
            "external-ui", "external-ui-url", "listeners",
            "external-controller-tls", "external-controller-unix",
            "external-controller-pipe",
            "port", "socks-port", "redir-port", "tproxy-port",
        )) {
            out = removeTopLevel(out, key)
        }
        out = overrideTopLevel(out, "bind-address", "127.0.0.1")
        out = stripProviderPaths(out, "proxy-providers")
        out = stripProviderPaths(out, "rule-providers")
        out = clampDnsListen(out)
        return out
    }

    /** Drop every nested `path:` inside the [topKey] block. */
    private fun stripProviderPaths(yaml: String, topKey: String): String {
        val lines = yaml.lines()
        val kept = ArrayList<String>(lines.size)
        var inBlock = false
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val key = topLevelKey(line)
            if (key != null) {
                inBlock = key == topKey
                if (inBlock) {
                    // Flow-style providers on the key line itself:
                    // drop a path entry rather than keep a root
                    // write target hidden in braces.
                    kept.add(
                        line.replace(
                            Regex("path\\s*:\\s*[^,}]+,?\\s*"),
                            "",
                        ),
                    )
                    i++
                    continue
                }
            }
            if (inBlock) {
                val indent = indentOf(line)
                if (indent > 0 && !isListItem(line) &&
                    topLevelKey(line.substring(indent)) == "path"
                ) {
                    i = blockEnd(lines, i, parentIndent = indent)
                    continue
                }
            }
            kept.add(line)
            i++
        }
        return kept.joinToString("\n")
    }

    /**
     * Pin an existing dns: listen to loopback. A profile with no
     * dns block (or no listen in it) is left alone — inventing a
     * DNS setup is not this clamp's job.
     */
    private fun clampDnsListen(yaml: String): String {
        val lines = yaml.lines()
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            if (topLevelKey(lines[i]) != "dns") {
                out.add(lines[i])
                i++
                continue
            }
            val end = blockEnd(lines, i, parentIndent = 0)
            val inline = lines[i].substringAfter(':', "")
                .substringBefore('#').trim()
            if (inline.isNotEmpty()) {
                // Flow-style dns: {...}: rewrite a listen value
                // in place, keep the rest of the flow mapping.
                out.add(
                    lines[i].replace(
                        Regex("(listen\\s*:\\s*)[^,}]+"),
                        "\$1" + "127.0.0.1:1053",
                    ),
                )
                out.addAll(lines.subList(i + 1, end))
            } else {
                val block = lines.subList(i + 1, end)
                val content = block.filterNot { isBlankOrComment(it) }
                val childIndent = content.minOfOrNull { indentOf(it) }
                val hasListen = childIndent != null && content.any {
                    indentOf(it) == childIndent && !isListItem(it) &&
                        topLevelKey(it.substring(childIndent)) == "listen"
                }
                out.add(lines[i])
                if (hasListen && childIndent != null) {
                    out.addAll(
                        overrideChildKey(
                            block, childIndent, "listen", "127.0.0.1:1053",
                        ),
                    )
                } else {
                    out.addAll(block)
                }
            }
            i = end
        }
        return out.joinToString("\n")
    }

    /**
     * Replace all direct-child occurrences of [key] inside a block
     * (normalized match, at exactly [childIndent] — a deeper nested
     * key of the same name is not a direct child and is left alone)
     * with one canonical line where the first occurrence sat, or
     * appended at the end of the block when there was none.
     */
    private fun overrideChildKey(
        block: List<String>,
        childIndent: Int,
        key: String,
        value: String,
    ): List<String> = overrideChildLines(
        block, childIndent, key, listOf("$key: $value"),
    )

    /**
     * [overrideChildKey] for a value that needs several lines
     * (dns-hijack's list): [valueLines] are unindented, the first
     * is the key line and the rest are indented under it.
     */
    private fun overrideChildLines(
        block: List<String>,
        childIndent: Int,
        key: String,
        valueLines: List<String>,
    ): List<String> {
        val kept = ArrayList<String>(block.size)
        var firstPos = -1
        var i = 0
        while (i < block.size) {
            val line = block[i]
            val isChild = indentOf(line) == childIndent && !isListItem(line) &&
                topLevelKey(line.substring(childIndent)) == key
            if (isChild) {
                if (firstPos < 0) firstPos = kept.size
                i = blockEnd(block, i, parentIndent = childIndent)
            } else {
                kept.add(line)
                i++
            }
        }
        val indent = " ".repeat(childIndent)
        val at = if (firstPos >= 0) firstPos else kept.size
        val rendered = valueLines.mapIndexed { index, line ->
            if (index == 0) "$indent$line" else "$indent  ${line.trimStart()}"
        }
        kept.addAll(at, rendered)
        return kept
    }

    // The core runs with administrator/root rights in TUN mode (see
    // CoreBridge); the system stack uses wintun.dll on Windows and
    // the kernel's /dev/net/tun on Linux.
    private const val TUN_BLOCK = """tun:
  enable: true
  stack: system
  dns-hijack:
    - any:53
  auto-route: true
  auto-detect-interface: true
"""
}
