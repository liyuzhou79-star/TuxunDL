package com.tuxundl.windows

/**
 * Turns a subscription profile (a mihomo YAML config, the same format
 * the Android edition consumes) into the config the Windows core runs
 * with: this app owns the ports and the controller address, and TUN
 * mode adds its block when the profile does not define one itself.
 *
 * Safety rules (win 1.6.13, audit #9 / #19):
 * - log-level / mode only ever take values the app itself offers;
 *   anything else (hand-edited settings, a tampered backup, a hostile
 *   profile) falls back to the default instead of being pasted into
 *   the config — a value containing newlines must never smuggle an
 *   extra top-level key (dns:, tun:, ...) into the core config.
 * - Any secret the subscription ships (secret / external-controller-
 *   secret) is deleted here, so the loopback API needs no
 *   Authorization header at all (option 1 of audit #19: strip the
 *   secret in build(), rather than threading it into MihomoApi —
 *   MihomoApi is built in CoreBridge, and the API only ever talks to
 *   127.0.0.1, so running the core without a secret is safe).
 * - The TUN switch always wins over whatever tun: block the
 *   subscription ships: on forces enable=true / stack=system, off
 *   forces enable=false.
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
    ): String {
        // Whitelist first: an illegal value falls back to the default
        // and can never carry an injected top-level key into the config.
        val safeLogLevel = if (logLevel in LOG_LEVELS) logLevel else "info"
        val safeMode = if (mode in CORE_MODES) mode else "rule"

        var out = profileYaml
        // #19 (option 1): strip the subscription's own secrets.
        out = removeTopLevel(out, "secret")
        out = removeTopLevel(out, "external-controller-secret")
        out = overrideTopLevel(out, "mixed-port", mixedPort.toString())
        out = overrideTopLevel(out, "external-controller", "127.0.0.1:$controllerPort")
        out = overrideTopLevel(out, "allow-lan", "false")
        out = overrideTopLevel(out, "log-level", safeLogLevel)
        out = overrideTopLevel(out, "mode", safeMode)
        out = forceTun(out, tunMode)

        return out
    }

    private fun hasTopLevel(yaml: String, key: String): Boolean =
        yaml.lineSequence().any { it.startsWith("$key:") }

    /** Delete every column-0 `key:` line (all occurrences). */
    private fun removeTopLevel(yaml: String, key: String): String =
        yaml.lines().filterNot { it.startsWith("$key:") }.joinToString("\n")

    /**
     * Replace a top-level `key:` line when present, otherwise prepend
     * the key. Only column-0 keys are touched, so nested profile
     * content is never rewritten.
     */
    private fun overrideTopLevel(yaml: String, key: String, value: String): String {
        val lines = yaml.lines()
        val index = lines.indexOfFirst { it.startsWith("$key:") }
        return if (index >= 0) {
            lines.toMutableList()
                .also { it[index] = "$key: $value" }
                .joinToString("\n")
        } else {
            "$key: $value\n$yaml"
        }
    }

    /**
     * Force the tun: block to match the TUN switch, even when the
     * subscription ships its own tun: block. On: enable=true and
     * stack=system (added when missing). Off: enable=false, the rest
     * of the block left alone. No tun: block at all and TUN off means
     * nothing to do; TUN on appends the standard block.
     */
    private fun forceTun(yaml: String, tunMode: Boolean): String {
        val lines = yaml.lines()
        val tunIndex = lines.indexOfFirst { it.startsWith("tun:") }
        if (tunIndex < 0) {
            return if (tunMode) yaml.trimEnd() + "\n\n" + TUN_BLOCK else yaml
        }
        // The block runs until the next column-0 line (blank lines and
        // comments inside do not end it; a column-0 comment does).
        val end = (tunIndex + 1 until lines.size).firstOrNull { i ->
            val line = lines[i]
            line.isNotBlank() && !line.startsWith(" ") && !line.startsWith("\t")
        } ?: lines.size
        val block = lines.subList(tunIndex + 1, end).toMutableList()
        // A flow-style `tun: {...}` line cannot hold nested keys: drop
        // the inline value so the forced keys below have somewhere to go.
        val tunLine = "tun:"
        fun setBlockKey(key: String, value: String) {
            val i = block.indexOfFirst { it.trimStart().startsWith("$key:") }
            if (i >= 0) {
                val indent = block[i].takeWhile { it == ' ' || it == '\t' }
                    .ifEmpty { "  " }
                block[i] = "$indent$key: $value"
            } else {
                block.add("  $key: $value")
            }
        }
        setBlockKey("enable", tunMode.toString())
        if (tunMode) setBlockKey("stack", "system")
        return (lines.subList(0, tunIndex) + tunLine + block + lines.subList(end, lines.size))
            .joinToString("\n")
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
