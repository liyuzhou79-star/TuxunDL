package com.tuxundl.android.util

import android.content.Context

/**
 * Copy [text] through the sensitive-copy helper (1.7.24, More
 * Privacy "clipboard auto-clear"): when the switch is on the clip is
 * marked sensitive on API 33+ and cleared after 60 seconds if it
 * still holds this copy; when off it is a plain copy.
 *
 * The implementation lives in the design module
 * (`design/util/Clipboard.kt`) next to UiStore, because the legacy
 * design screens cannot depend on the app module; this is the
 * app-module entry point every app copy point calls.
 *
 * @return true when an auto-clear was scheduled, so the caller can
 * show the "copied, clears in 60 seconds" wording
 * (`R.string.privacy_clipboard_copied`) instead of plain "copied".
 */
fun copySensitive(context: Context, text: String, label: String = "text"): Boolean =
    com.tuxundl.android.design.util.copySensitive(context, text, label)
