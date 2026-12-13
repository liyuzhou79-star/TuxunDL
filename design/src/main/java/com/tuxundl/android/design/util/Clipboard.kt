package com.tuxundl.android.design.util

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.core.content.getSystemService
import com.tuxundl.android.design.store.UiStore
import java.util.concurrent.atomic.AtomicLong

/**
 * Sensitive-copy helper (1.7.24, More Privacy "clipboard auto-clear").
 *
 * Every copy point that can carry something private — subscription /
 * node links, share text, log lines, crash records, age keys, the
 * access-control package list — goes through here instead of touching
 * [ClipboardManager] directly, so the privacy switch has exactly one
 * implementation to honour.
 *
 * The implementation lives in the design module because [UiStore] does
 * and the legacy design screens cannot depend on the app module; the
 * app module's `util/Clipboard.kt` is a same-signature forwarder.
 *
 * When the switch (`privacy_clipboard_clear`, default on) is on:
 *  - the clip is marked [ClipDescription.EXTRA_IS_SENSITIVE] on
 *    API 33+, so the system clipboard preview masks it;
 *  - a clear is scheduled 60 seconds out. When it fires, the
 *    clipboard is emptied only if it still holds exactly this copy —
 *    if the user copied something else in the meantime, that newer
 *    content is left alone. Android 10+ restricts reading the
 *    clipboard from the background, so when the current content
 *    cannot be read back the clip is NOT cleared either (#99):
 *    an unreadable clipboard might hold something the user copied
 *    afterwards in another app, and eating that is the worse
 *    failure. The settings subtitle states this boundary.
 *
 * When the switch is off this degrades to a plain copy: no sensitive
 * mark, no scheduled clear.
 *
 * Honest limits: the scheduled clear is an in-process delayed task,
 * so if the app process dies inside the 60 seconds the clip stays
 * until something else replaces it. Re-copying the same sensitive
 * text restarts the window (the generation counter below makes the
 * earlier timer stand down).
 *
 * @return true when an auto-clear was scheduled, so the caller can
 * pick the "copied, clears in 60 seconds" wording over plain
 * "copied".
 */
fun copySensitive(context: Context, text: String, label: String = "text"): Boolean {
    val clipboard = context.getSystemService<ClipboardManager>() ?: return false
    val autoClear = runCatching { UiStore(context).privacyClipboardClear }
        .getOrDefault(true)

    val clip = ClipData.newPlainText(label, text)
    if (autoClear && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    clipboard.setPrimaryClip(clip)

    // The newest copy governs: cancel any pending clear from an
    // earlier copy instead of letting its timer fire and stand
    // down on the generation check. This also covers a plain
    // (switch-off) copy replacing a sensitive one — the old timer
    // must not clear the new clip just because the text matches.
    synchronized(clearLock) {
        pendingClear?.let { (handler, runnable) ->
            handler.removeCallbacks(runnable)
        }
        pendingClear = null
    }

    if (!autoClear) return false

    val generation = copyGeneration.incrementAndGet()
    val appContext = context.applicationContext
    val handler = Handler(Looper.getMainLooper())
    val runnable = Runnable { clearIfUnchanged(appContext, text, generation) }
    synchronized(clearLock) {
        pendingClear = handler to runnable
    }
    handler.postDelayed(runnable, CLEAR_DELAY_MS)
    return true
}

/** Guards [pendingClear]; copies can arrive from any thread. */
private val clearLock = Any()

/** The one scheduled auto-clear, so the next copy can cancel it. */
private var pendingClear: Pair<Handler, Runnable>? = null

/** Fixed window (1.7.24): 60 seconds, deliberately not a setting. */
private const val CLEAR_DELAY_MS = 60_000L

/**
 * Bumped on every sensitive copy, so only the newest copy's timer is
 * allowed to clear — an older timer for the same text must not cut
 * the newer copy's window short.
 */
private val copyGeneration = AtomicLong(0L)

private fun clearIfUnchanged(context: Context, copiedText: String, generation: Long) {
    if (generation != copyGeneration.get()) return

    val clipboard = context.getSystemService<ClipboardManager>() ?: return

    val current = runCatching {
        clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.text
            ?.toString()
    }.getOrNull()

    // Only an exact read-back match is cleared (#99). Different:
    // the user copied something else since — never eat their newer
    // content. Unreadable or empty (current == null, e.g. the
    // Android 10+ background read restriction): also leave it
    // alone, because what is in there cannot be verified to still
    // be this copy.
    if (current != copiedText) return

    runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            clipboard.clearPrimaryClip()
        } else {
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }
}
