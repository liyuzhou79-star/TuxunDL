package com.tuxundl.android.service.util

import android.content.Context

/**
 * #12: redacts subscription URLs from user-visible text.
 *
 * Unified rule: anywhere a user can see it (error, notification,
 * snackbar, broadcast reason), a subscription link shows at most
 * `scheme://host/…` — path, query, fragment and userinfo never
 * appear. A URL with no usable host shows only its scheme
 * (`content://…`) — never fall back to the original text.
 *
 * Only `http`/`https` URLs keep a host: those are the ones that
 * carry tokens, and the host is what the user needs to tell
 * subscriptions apart. Other schemes show the scheme alone. The
 * kept host is reduced to its registrable domain
 * (`token.example.com` shows as `example.com`), because a token
 * can hide in a subdomain just as well as in the path.
 *
 * The same reduction applies to the shapes a link takes when it
 * is quoted without a scheme: a bare `host/path?query`, a
 * percent-encoded link, a standalone token-like subdomain, and
 * sensitive `name=value` parameters (`token=…`) standing alone in
 * a message. Ordinary text is left readable: a plain hostname
 * with no path (`dns.alidns.com`), a file name (`config.yaml`)
 * and an email address are not touched.
 */
private val URL_PATTERN = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://[^\s"'<>]*""")

private val ENCODED_URL_PATTERN = Regex("""(?i)\b(https?)%3a%2f%2f[^\s"'<>]+""")

private const val HOST_PATTERN =
    """(?:(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?\.)+[a-zA-Z]{2,}""" +
        """|(?:\d{1,3}\.){3}\d{1,3})"""

/** Bare host (optional userinfo/port) carrying a path, query or fragment. */
private val BARE_URL_PATTERN = Regex(
    """(?<![\w@./-])(?:[^\s"'<>@/]+@)?($HOST_PATTERN)(?::\d{1,5})?""" +
        """(?:/[^\s"'<>]*|\?[^\s"'<>]*|#[^\s"'<>]*)"""
)

/** Standalone hostname; only token-like subdomains are reduced. */
private val BARE_HOST_PATTERN = Regex(
    """(?<![\w@./-])((?:[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?\.)+[a-zA-Z]{2,})(?![\w.-])"""
)

private val SENSITIVE_PARAM_PATTERN = Regex(
    """(?i)\b(access_token|refresh_token|auth_token|api[_-]?key|token|secret|password|passwd|pwd)=([^\s&"'<>]+)"""
)

/** Second-level labels that sit under a country-code TLD. */
private val SECOND_LEVEL_LABELS = setOf(
    "co", "com", "org", "net", "ac", "gov", "edu", "sch", "nhs", "police"
)

private val IPV4_PATTERN = Regex("""(?:\d{1,3}\.){3}\d{1,3}""")

/**
 * The registrable domain of [host]: the last two labels, or three
 * under a known second-level label (`example.co.uk`). IP literals
 * and single-label hosts are returned unchanged.
 */
private fun registrableDomain(host: String): String {
    val lower = host.lowercase()

    if (lower.startsWith("[") || IPV4_PATTERN.matches(lower)) return lower

    val labels = lower.split(".")

    if (labels.size <= 2) return lower

    val keep = if (labels.last().length == 2 && labels[labels.size - 2] in SECOND_LEVEL_LABELS) 3
    else 2

    return labels.takeLast(keep).joinToString(".")
}

/** Splits sentence punctuation glued to the end of a match back off. */
private fun splitTrailingPunctuation(text: String): Pair<String, String> {
    var end = text.length

    while (end > 0 && text[end - 1] in ".,;:!?)]}") end--

    return text.substring(0, end) to text.substring(end)
}

/** Host part of an authority (`[user@]host[:port]`), or "" if none. */
private fun authorityHost(authority: String): String {
    val hostPort = authority.substringAfterLast('@')

    return if (hostPort.startsWith("[")) {
        val close = hostPort.indexOf(']')

        if (close > 0) hostPort.substring(0, close + 1) else ""
    } else {
        hostPort.substringBefore(':')
    }
}

private fun isTokenLikeLabel(label: String): Boolean =
    label.length >= 20 ||
        (label.length >= 12 && label.any { it.isDigit() } && label.any { it.isLetter() })

// The Context stays in the signature for call-site compatibility;
// every shape above now redacts without needing a localized string.
@Suppress("UNUSED_PARAMETER")
fun scrubUrl(context: Context, message: String): String {
    var result = URL_PATTERN.replace(message) { match ->
        val (core, tail) = splitTrailingPunctuation(match.value)
        val scheme = core.substringBefore("://").lowercase()

        if (scheme != "http" && scheme != "https") {
            "$scheme://…$tail"
        } else {
            val authority = core.substringAfter("://")
                .substringBefore('/').substringBefore('?').substringBefore('#')
            val host = authorityHost(authority)

            if (host.isEmpty()) "$scheme://…$tail"
            else "$scheme://${registrableDomain(host)}/…$tail"
        }
    }

    result = ENCODED_URL_PATTERN.replace(result) { match ->
        val (core, tail) = splitTrailingPunctuation(match.value)
        val scheme = match.groupValues[1].lowercase()
        val afterScheme = core.replace(Regex("""(?i)^https?%3a%2f%2f"""), "")
        val encodedAuthority = afterScheme
            .split(Regex("""(?i)%2f|%3f|%23|[/?#]"""), limit = 2).first()
        val host = authorityHost(
            encodedAuthority
                .replace(Regex("""(?i)%40"""), "@")
                .replace(Regex("""(?i)%2e"""), ".")
                .replace(Regex("""(?i)%3a.*$"""), "")
        )

        if (host.isEmpty()) "$scheme://…$tail"
        else "$scheme://${registrableDomain(host)}/…$tail"
    }

    result = BARE_URL_PATTERN.replace(result) { match ->
        val (_, tail) = splitTrailingPunctuation(match.value)

        "${registrableDomain(match.groupValues[1])}/…$tail"
    }

    result = SENSITIVE_PARAM_PATTERN.replace(result) { match ->
        "${match.groupValues[1]}=…"
    }

    result = BARE_HOST_PATTERN.replace(result) { match ->
        val host = match.groupValues[1]
        val registrable = registrableDomain(host)

        if (host.lowercase() == registrable) {
            host
        } else {
            val subdomains = host.lowercase()
                .removeSuffix(".$registrable").split(".")

            if (subdomains.any { isTokenLikeLabel(it) }) registrable else host
        }
    }

    return result
}
