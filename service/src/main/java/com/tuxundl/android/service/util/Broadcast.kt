package com.tuxundl.android.service.util

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.common.constants.Permissions
import java.util.*

fun Context.sendBroadcastSelf(intent: Intent) {
    sendBroadcast(
        intent.setPackage(this.packageName),
        Permissions.RECEIVE_SELF_BROADCASTS
    )
}

fun Context.sendProfileChanged(uuid: UUID) {
    val intent = Intent(Intents.ACTION_PROFILE_CHANGED)
        .putExtra(Intents.EXTRA_UUID, uuid.toString())

    sendBroadcastSelf(intent)
}

fun Context.sendProfileLoaded(uuid: UUID) {
    val intent = Intent(Intents.ACTION_PROFILE_LOADED)
        .putExtra(Intents.EXTRA_UUID, uuid.toString())

    sendBroadcastSelf(intent)
    sendWidgetRefresh()
}

fun Context.sendProfileLoadFailed(reason: String) {
    sendBroadcastSelf(
        Intent(Intents.ACTION_PROFILE_LOAD_FAILED).putExtra(
            Intents.EXTRA_FAIL_REASON,
            reason
        )
    )
}

fun Context.sendProfileUpdateCompleted(uuid: UUID, pruneMessage: String? = null) {
    val intent = Intent(Intents.ACTION_PROFILE_UPDATE_COMPLETED)
        .putExtra(Intents.EXTRA_UUID, uuid.toString())
        // 1.7.50: nodes skipped by this update, said out loud in
        // the profiles snackbar instead of swallowed.
        .putExtra(Intents.EXTRA_PRUNE_MESSAGE, pruneMessage)

    sendBroadcastSelf(intent)
}

fun Context.sendProfileUpdateFailed(uuid: UUID, reason: String) {
    val intent = Intent(Intents.ACTION_PROFILE_UPDATE_FAILED)
        .putExtra(Intents.EXTRA_UUID, uuid.toString())
        .putExtra(Intents.EXTRA_FAIL_REASON, reason)

    sendBroadcastSelf(intent)
}

fun Context.sendOverrideChanged() {
    val intent = Intent(Intents.ACTION_OVERRIDE_CHANGED)

    sendBroadcastSelf(intent)
}

fun Context.sendServiceRecreated() {
    sendBroadcastSelf(Intent(Intents.ACTION_SERVICE_RECREATED))
    sendWidgetRefresh()
}

fun Context.sendClashStarting() {
    sendBroadcastSelf(Intent(Intents.ACTION_CLASH_STARTING))
}

fun Context.sendClashStarted() {
    sendBroadcastSelf(Intent(Intents.ACTION_CLASH_STARTED))
    sendWidgetRefresh()
}

fun Context.sendClashStopped(reason: String?) {
    sendBroadcastSelf(
        Intent(Intents.ACTION_CLASH_STOPPED).putExtra(
            Intents.EXTRA_STOP_REASON,
            reason
        )
    )
    sendWidgetRefresh()
}

fun Context.sendPrivacyNotificationChanged() {
    sendBroadcastSelf(
        Intent(Intents.ACTION_PRIVACY_NOTIFICATION_CHANGED)
    )
}

/** Widget provider class in the app module (not visible from here). */
private const val WIDGET_PROVIDER_CLASS =
    "com.tuxundl.android.TuxunWidgetProvider"

/**
 * #187: push a refresh to every placed home-screen widget from the
 * service side. Start/stop/blackhole transitions used to reach the
 * widget only when MainActivity or the sampler happened to be alive,
 * so a tile/shortcut/external toggle — or the core dying into the
 * blackhole — left the widget showing the old state indefinitely
 * (its toggle still acted on the real state, so what the user saw
 * and what a tap did were opposites). An explicit same-app
 * broadcast needs no new permission and reaches the non-exported
 * provider.
 */
fun Context.sendWidgetRefresh() {
    runCatching {
        val component = ComponentName(packageName, WIDGET_PROVIDER_CLASS)
        val ids = AppWidgetManager.getInstance(this)
            .getAppWidgetIds(component)

        if (ids.isEmpty()) return

        sendBroadcast(
            Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                .setComponent(component)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
        )
    }
}
