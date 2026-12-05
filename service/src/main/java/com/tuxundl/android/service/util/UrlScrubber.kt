package com.tuxundl.android.service.util

import android.content.Context
import android.net.Uri
import com.tuxundl.android.service.R

/**
 * #12: redacts subscription URLs from user-visible text.
 *
 * Unified rule: anywhere a user can see it (error, notification,
 * snackbar, broadcast reason), a subscription link shows at most
 * `scheme://host/…` — path, query, fragment and userinfo never
 * appear. A URL with no usable host shows only its scheme
 * (`content://…`); a match with no scheme at all becomes the
 * localized `url_hidden` string — never fall back to the original text.
 *
 * Only `http`/`https` URLs keep their host: those are the ones that
 * carry tokens, and the host is what the user needs to tell
 * subscriptions apart. Other schemes show the scheme alone.
 */
private val URL_PATTERN = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://[^\s"'<>]*""")

fun scrubUrl(context: Context, message: String): String {
    if (!message.contains("://")) return message

    return URL_PATTERN.replace(message) { match ->
        val uri = runCatching { Uri.parse(match.value) }.getOrNull()
        val scheme = uri?.scheme

        when {
            scheme.isNullOrEmpty() -> context.getString(R.string.url_hidden)
            scheme == "http" || scheme == "https" -> {
                val host = uri.host
                if (host.isNullOrEmpty()) "$scheme://…" else "$scheme://$host/…"
            }
            else -> "$scheme://…"
        }
    }
}
