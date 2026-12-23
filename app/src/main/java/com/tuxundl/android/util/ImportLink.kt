package com.tuxundl.android.util

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.tuxundl.android.R
import com.tuxundl.android.remote.FilesClient
import com.tuxundl.android.service.model.Profile
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID
import com.tuxundl.android.design.R as DesignR

/**
 * What a scanned / pasted import text actually is (1.7.50,
 * subscription-import compatibility).
 *
 * Airports hand out more shapes than a plain http(s) subscription
 * URL: `clash://install-config?url=...` deep links (also
 * `clashmeta://` / `tuxundl://`), single node links (`ss://`,
 * `vmess://`, ...), a whole list of node links, and base64 node
 * strings. Every entry point used to feed the raw text to a Url
 * profile, where the scheme check rejected everything but
 * http(s)/content. [parseImportLink] classifies the text first so
 * each shape lands where it can actually be imported:
 *
 * - [Subscription]: an http(s)/content address to fetch, possibly
 *   unpacked from a deep link (with its `name`).
 * - [Nodes]: node link(s) or a base64 node string. These become a
 *   File profile whose config.yaml holds the text verbatim; the
 *   core sniffs and converts it on save. A Url profile cannot hold
 *   them — its source is fetched as an address, and a node link is
 *   not one.
 * - [Invalid]: recognized as not importable, with a reason the UI
 *   can say out loud instead of creating a doomed profile.
 */
sealed interface ImportLink {
    data class Subscription(val url: String, val name: String?) : ImportLink

    data class Nodes(val text: String, val name: String?) : ImportLink

    data class Invalid(val reason: Reason, val scheme: String? = null) : ImportLink

    enum class Reason {
        Empty,
        NotALink,
        UnsupportedScheme,
        DeepLinkMissingUrl,
    }
}

/**
 * Node-link schemes the core converts (mihomo ConvertsV2Ray).
 * http/https proxy links are deliberately absent: a lone http(s)
 * link is a subscription address until proven otherwise, so it is
 * only treated as a node inside a multi-link list that already
 * contains real node links.
 */
private val NODE_SCHEMES = setOf(
    "ss", "ssr", "vmess", "vless", "trojan",
    "hysteria", "hysteria2", "hy2", "tuic", "anytls",
    "socks", "socks5",
)

private val DEEP_LINK_SCHEMES = setOf("clash", "clashmeta", "tuxundl")

private val SCHEME_PATTERN = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*)://""")

fun parseImportLink(raw: String): ImportLink {
    val text = raw.trim()
    if (text.isEmpty()) {
        return ImportLink.Invalid(ImportLink.Reason.Empty)
    }

    val tokens = text.split(Regex("""\s+""")).filter { it.isNotEmpty() }
    if (tokens.size > 1) {
        // A pasted list of node links. Whitespace is the only
        // separator node links allow (names inside them are
        // percent-encoded), and the single-line paste field turns
        // newlines into spaces anyway, so both shapes arrive here.
        val schemes = tokens.map { schemeOf(it) }
        if (schemes.all { it in NODE_SCHEMES || it == "http" || it == "https" } &&
            schemes.any { it in NODE_SCHEMES }
        ) {
            return ImportLink.Nodes(tokens.joinToString("\n"), null)
        }

        // A base64 node string wrapped across lines: rejoin and
        // judge the whole blob.
        val joined = tokens.joinToString("")
        if (looksLikeBase64NodeList(joined)) {
            return ImportLink.Nodes(joined, null)
        }

        // "机场名 https://..." and friends: exactly one link-like
        // token among plain words — import that token.
        val linkTokens = tokens.filter { schemeOf(it) != null }
        if (linkTokens.size == 1) {
            return parseSingleToken(linkTokens[0], depth = 0)
        }

        return ImportLink.Invalid(ImportLink.Reason.NotALink)
    }

    return parseSingleToken(tokens[0], depth = 0)
}

private fun schemeOf(token: String): String? =
    SCHEME_PATTERN.find(token)?.groupValues?.get(1)?.lowercase()

private fun parseSingleToken(token: String, depth: Int): ImportLink {
    val scheme = schemeOf(token)
        ?: return if (looksLikeBase64NodeList(token)) {
            ImportLink.Nodes(token, null)
        } else {
            ImportLink.Invalid(ImportLink.Reason.NotALink)
        }

    return when {
        scheme in DEEP_LINK_SCHEMES -> parseDeepLink(token, scheme, depth)
        scheme == "http" || scheme == "https" || scheme == "content" ->
            ImportLink.Subscription(token, null)
        scheme in NODE_SCHEMES ->
            ImportLink.Nodes(token, fragmentName(token))
        else -> ImportLink.Invalid(
            ImportLink.Reason.UnsupportedScheme,
            scheme,
        )
    }
}

/**
 * `clash://install-config?url=<address>&name=<name>` and its
 * clashmeta/tuxundl spellings — the same links InstallConfigActivity
 * opens from a browser, recognized here for scan/paste. The inner
 * address is classified again: it is normally a subscription URL,
 * but a node link inside is imported as nodes instead of dying on
 * the scheme check.
 */
private fun parseDeepLink(token: String, scheme: String, depth: Int): ImportLink {
    val uri = Uri.parse(token)
    if (!uri.host.equals("install-config", ignoreCase = true) || depth >= 2) {
        return ImportLink.Invalid(ImportLink.Reason.UnsupportedScheme, scheme)
    }

    val inner = uri.getQueryParameter("url")?.trim().orEmpty()
    if (inner.isEmpty()) {
        return ImportLink.Invalid(ImportLink.Reason.DeepLinkMissingUrl)
    }

    val name = uri.getQueryParameter("name")?.let { sanitizeName(it) }
    return when (val parsed = parseSingleToken(inner, depth + 1)) {
        is ImportLink.Subscription ->
            parsed.copy(name = name ?: parsed.name)
        is ImportLink.Nodes ->
            parsed.copy(name = name ?: parsed.name)
        is ImportLink.Invalid -> parsed
    }
}

/** The `#name` fragment most node links carry, decoded. */
private fun fragmentName(token: String): String? {
    val fragment = token.substringAfter('#', "")
    if (fragment.isEmpty()) return null

    return sanitizeName(Uri.decode(fragment))
}

private fun sanitizeName(name: String): String? =
    name.replace(Regex("""\s+"""), " ").trim()
        .take(64)
        .takeIf { it.isNotEmpty() }

/**
 * A bare base64 node string (the body many panels serve at a
 * subscription address, pasted without the address). Only claimed
 * when it actually decodes to text containing a node link, so a
 * random token is still reported as not-a-link.
 */
private fun looksLikeBase64NodeList(text: String): Boolean {
    if (text.length < 24) return false
    if (!text.all { it.isLetterOrDigit() || it in "+/=_-" }) return false

    val normalized = text.replace('-', '+').replace('_', '/')
    val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
    val decoded = runCatching {
        Base64.decode(padded, Base64.DEFAULT)
    }.getOrNull() ?: return false
    val plain = runCatching {
        String(decoded, Charsets.UTF_8)
    }.getOrNull() ?: return false

    return NODE_SCHEMES.any { plain.contains("$it://", ignoreCase = true) }
}

/** The user-visible sentence for an [ImportLink.Invalid]. */
fun Context.importLinkErrorMessage(link: ImportLink.Invalid): String =
    when (link.reason) {
        ImportLink.Reason.Empty,
        ImportLink.Reason.NotALink ->
            getString(R.string.import_link_invalid)
        ImportLink.Reason.UnsupportedScheme ->
            getString(
                R.string.import_link_unsupported_scheme,
                link.scheme ?: "",
            )
        ImportLink.Reason.DeepLinkMissingUrl ->
            getString(R.string.import_link_deep_missing_url)
    }

/**
 * Create the pending profile for a parsed import link.
 * [preferredName] is what the user typed (blank counts as absent);
 * the link's own name is next, then the default profile name.
 *
 * Nodes land as a File profile with the node text written into its
 * config.yaml verbatim — the core's format sniffing converts it on
 * save, exactly as it does for a downloaded node list. If writing
 * the file fails, the half-created profile is released again so a
 * retry does not pile up empty entries.
 */
suspend fun Context.createProfileFromImportLink(
    link: ImportLink,
    preferredName: String?,
): UUID {
    val name = preferredName?.let { sanitizeName(it) }
        ?: when (link) {
            is ImportLink.Subscription -> link.name
            is ImportLink.Nodes -> link.name
            is ImportLink.Invalid -> null
        }
        ?: getString(DesignR.string.new_profile)

    return when (link) {
        is ImportLink.Subscription -> withProfile {
            create(Profile.Type.Url, name, link.url)
        }

        is ImportLink.Nodes -> {
            val uuid = withProfile { create(Profile.Type.File, name) }
            try {
                FilesClient(this).writeDocumentText(
                    "$uuid/config.yaml",
                    link.text + "\n",
                )
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    runCatching { withProfile { release(uuid) } }
                }
                throw e
            }
            uuid
        }

        is ImportLink.Invalid ->
            throw IllegalArgumentException(importLinkErrorMessage(link))
    }
}
