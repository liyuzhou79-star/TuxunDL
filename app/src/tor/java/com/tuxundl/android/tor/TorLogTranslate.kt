package com.tuxundl.android.tor

import android.content.Context
import com.tuxundl.android.R

/**
 * Plain-language view of the Tor log: a small local rule table
 * that rewrites the lines we know how to explain (bootstrap
 * stages, listeners, common warnings) into everyday words, in
 * order. Purely offline string matching — nothing is sent
 * anywhere, and nothing is invented: a line no rule recognises
 * is dropped from this view (warnings/errors collapse to one
 * generic note), never paraphrased into a guess. The app's own
 * log lines are already written in plain language (in the app
 * language, via string resources) and pass through untouched;
 * they are recognised by their leading bracket tag, which the
 * tor daemon's own timestamped lines never start with.
 */
object TorLogTranslate {

    // ---- log redaction (#117) --------------------------------------
    // Raw tor/PT lines can carry bridge endpoints, relay
    // fingerprints, cert= values and the exit IP; the app's own
    // plain lines embed some of the same (exit test, PT errors).
    // Every line is masked before it is shown or copied, in both
    // the raw and the plain view. Loopback listeners and version
    // numbers are not secrets and stay readable.

    /** Bridge key=value pairs whose value must never leave the device. */
    private val bridgeKv = Regex(
        """(?i)\b(cert|pubkey|fingerprint|url|fronts?|ice|doh|domain)=\S+"""
    )

    /** $FINGERPRINT~nickname circuit entries, and bare fingerprints. */
    private val circuitEntry = Regex("""\$[0-9A-Fa-f]{40}(~\S*)?""")
    private val hexFingerprint = Regex("""\b[0-9A-Fa-f]{40}\b""")
    private val hexPubkey = Regex("""\b[0-9A-Fa-f]{64}\b""")

    /** Bracketed or bare IPv6, with an optional port. */
    private val ipv6Bracket = Regex("""\[[0-9A-Fa-f:]+\](:\d{1,5})?""")
    private val ipv6Bare = Regex(
        """\b[0-9A-Fa-f]{1,4}(:[0-9A-Fa-f]{1,4}){5,}\b""" +
            """|\b(?:[0-9A-Fa-f]{1,4}:)+:[0-9A-Fa-f:]*\b""" +
            """|(?<![0-9A-Fa-f:])::[0-9A-Fa-f:]+\b"""
    )

    /** IPv4 with an optional port; validated in the replacement. */
    private val ipv4 = Regex(
        """\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(:\d{1,5})?\b"""
    )

    /** Hostname:port endpoints (bridge / relay addresses). */
    private val hostPort = Regex(
        """\b(?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,}:\d{1,5}\b"""
    )

    private val onionAddress = Regex("""\b[a-z2-7]{16,56}\.onion\b""")

    /** Mask secrets in one log line; ordinary lines pass through. */
    fun redact(line: String): String {
        var out = bridgeKv.replace(line) { match ->
            match.groupValues[1] + "=***"
        }
        out = circuitEntry.replace(out, "***")
        out = hexPubkey.replace(out, "***")
        out = hexFingerprint.replace(out, "***")
        out = ipv6Bracket.replace(out, "***")
        out = ipv6Bare.replace(out, "***")
        out = ipv4.replace(out) { match ->
            val octets = (1..4).map { match.groupValues[it].toInt() }
            when {
                // Not an address at all (e.g. a version fragment).
                octets.any { it > 255 } -> match.value
                // 0.x.y.z is a version number here, never an exit.
                octets[0] == 0 -> match.value
                // The local listeners are the user's own ports.
                octets == listOf(127, 0, 0, 1) -> match.value
                else -> "***"
            }
        }
        out = hostPort.replace(out, "***")
        out = onionAddress.replace(out, "***")
        return out
    }

    private val torPrefix = Regex("""^\w{3} \d+ [\d:.]+ """)
    private val severity = Regex("""^\[(notice|warn|err)\] (.*)$""")
    private val bootstrapped = Regex("""Bootstrapped (\d+)% \(([^)]+)\): (.*)""")
    private val stuckAt = Regex("""Problem bootstrapping\. Stuck at (\d+)%""")
    private val listenerPort = Regex("""127\.0\.0\.1:(\d+)""")
    private val torVersion = Regex("""Tor (\S+) running on""")

    /** Bootstrap stage tag → string resource for what it means. */
    private fun stageRes(tag: String): Int? = when (tag) {
        "starting" -> R.string.tor_log_stage_starting
        "conn" -> R.string.tor_log_stage_conn
        "conn_done" -> R.string.tor_log_stage_conn_done
        "handshake", "handshaking" -> R.string.tor_log_stage_handshake
        "handshaking_done" -> R.string.tor_log_stage_handshaking_done
        "onehop_create" -> R.string.tor_log_stage_onehop_create
        "requesting_status" -> R.string.tor_log_stage_requesting_status
        "loading_status" -> R.string.tor_log_stage_loading_status
        "loading_keys" -> R.string.tor_log_stage_loading_keys
        "requesting_descriptors" -> R.string.tor_log_stage_requesting_descriptors
        "loading_descriptors" -> R.string.tor_log_stage_loading_descriptors
        "enough_dirinfo" -> R.string.tor_log_stage_enough_dirinfo
        "ap_conn" -> R.string.tor_log_stage_ap_conn
        "ap_handshake" -> R.string.tor_log_stage_ap_handshake
        "ap_handshake_done" -> R.string.tor_log_stage_ap_handshake_done
        "done" -> R.string.tor_log_stage_done
        else -> null
    }

    fun translate(context: Context, lines: List<String>): List<String> {
        fun str(resId: Int, vararg args: Any): String =
            context.getString(resId, *args)

        // Bootstrap stages repeat a lot while the percent climbs;
        // keep one entry per stage run, at its latest percent.
        var pendingStage: Pair<String, String>? = null // tag -> text
        val out = mutableListOf<String>()

        fun flushStage() {
            pendingStage?.let { out += it.second }
            pendingStage = null
        }

        fun emit(text: String) {
            flushStage()
            if (out.lastOrNull() != text) out += text
        }

        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            // The app's own lines are already plain language.
            // They start with a bracket tag ([PT], [Tor], the
            // localised [error]/[circuit]/… tags); the daemon's
            // lines start with a timestamp, and a bare daemon
            // severity line is the only other bracket-led form.
            if (line.startsWith("[") && severity.find(line) == null) {
                // #117: the app's own lines can embed the exit IP
                // or a PT error naming a bridge; mask before show.
                emit(redact(line))
                continue
            }
            val body = torPrefix.replace(line, "")
            val match = severity.find(body)
            val level = match?.groupValues?.get(1)
            val message = match?.groupValues?.get(2) ?: body

            val boot = bootstrapped.find(message)
            if (boot != null) {
                val percent = boot.groupValues[1].toInt()
                val tag = boot.groupValues[2]
                val stage = stageRes(tag)
                val text = when {
                    tag == "done" -> str(stage!!)
                    stage != null ->
                        str(R.string.tor_log_stage_progress, str(stage), percent)
                    else -> str(R.string.tor_log_progress, percent)
                }
                val previous = pendingStage
                if (previous != null && previous.first == tag) {
                    pendingStage = tag to text
                } else {
                    flushStage()
                    pendingStage = tag to text
                }
                continue
            }

            translateLine(context, level, message)?.let { emit(it) }
        }
        flushStage()
        return out
    }

    /** One non-bootstrap line → its plain version, or null to skip. */
    private fun translateLine(
        context: Context,
        level: String?,
        message: String
    ): String? {
        fun str(resId: Int, vararg args: Any): String =
            context.getString(resId, *args)

        stuckAt.find(message)?.let { stuck ->
            val percent = stuck.groupValues[1].toInt()
            val reasonRes = when {
                message.contains("Connection refused") ->
                    R.string.tor_log_stuck_refused

                message.contains("timed out", true) || message.contains("Timeout") ->
                    R.string.tor_log_stuck_timeout

                message.contains("Network unreachable") || message.contains("No route") ->
                    R.string.tor_log_stuck_unreachable

                message.contains("handshake", true) ->
                    R.string.tor_log_stuck_handshake

                else -> R.string.tor_log_stuck_unknown
            }
            return str(R.string.tor_log_stuck, percent, str(reasonRes))
        }

        torVersion.find(message)?.let {
            return str(R.string.tor_log_started_version, it.groupValues[1])
        }

        return when {
            message.contains("Opened Socks listener") -> {
                val port = listenerPort.find(message)?.groupValues?.get(1)
                if (port != null) {
                    str(R.string.tor_log_socks_open_port, port)
                } else {
                    str(R.string.tor_log_socks_open)
                }
            }

            message.contains("Opened HTTP tunnel listener") ->
                str(R.string.tor_log_http_open)

            message.contains("Opened Control listener") ->
                str(R.string.tor_log_control_open)

            message.contains("successfully opened a circuit") ->
                str(R.string.tor_log_circuit_ready)

            message.contains("Delaying directory fetches") ->
                str(R.string.tor_log_delaying_dir)

            message.contains("directory information is no longer up-to-date") ->
                str(R.string.tor_log_dir_outdated)

            message.contains("I learned some more directory information") ->
                str(R.string.tor_log_dir_more)

            message.contains("Your Guard") && message.contains("down") ->
                str(R.string.tor_log_guard_down)

            message.contains("Catching signal TERM") ->
                str(R.string.tor_log_sigterm)

            level == "warn" -> when {
                message.contains("connections have failed") ->
                    str(R.string.tor_log_many_failures)

                message.contains("unable to connect", true) ->
                    str(R.string.tor_log_unable_connect)

                message.contains("SOCKS") ->
                    str(R.string.tor_log_bridge_conn_failed)

                message.contains("handshake", true) ->
                    str(R.string.tor_log_handshake_failed)

                else -> str(R.string.tor_log_warning_generic)
            }

            level == "err" -> str(R.string.tor_log_error_generic)

            else -> null
        }
    }
}
