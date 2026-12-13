package com.tuxundl.android

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import androidx.core.content.edit
import com.tuxundl.android.common.constants.Intents
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.remote.StatusClient
import com.tuxundl.android.service.PreferenceProvider
import com.tuxundl.android.service.store.ServiceStore

/**
 * Home-screen widget: TuxunDL logo, running state, current node, and live
 * up/down rates. Tapping the toggle button starts/stops the proxy through
 * the same [ExternalControlActivity] intent the launcher shortcuts use;
 * tapping anywhere else opens the app.
 *
 * State comes from [StatusClient] (authoritative running state, works while
 * the app is closed) plus the last-known node/rates MainActivity persists
 * into [UiStore] while it is open. The widget never talks to the Binder
 * directly: the service is only bound while the app is visible, so a
 * Binder call from here could wait forever.
 */
class TuxunWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        appWidgetIds.forEach { updateWidget(context, appWidgetManager, it) }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        updateWidget(context, appWidgetManager, appWidgetId)
    }

    companion object {
        /** True when at least one widget is placed (B5 gate). */
        fun hasWidgets(context: Context): Boolean {
            val manager = AppWidgetManager.getInstance(context)
            return manager.getAppWidgetIds(
                ComponentName(context, TuxunWidgetProvider::class.java),
            ).isNotEmpty()
        }

        /**
         * Persist the sampler's latest rates for the widget in
         * ONE edit (1.7.44 perf B5; the three ServiceStore
         * property writes were three separate cross-process
         * edits every 5 seconds). Same store and keys as
         * [ServiceStore.widgetUpRate] / widgetDownRate /
         * widgetUpdatedAt — keep the literals in step with it.
         */
        // Cached so the 5-second persist does not rebuild the
        // multi-process preferences handle every time (the old
        // ServiceStore delegate held one from sampler init).
        @Volatile
        private var cachedPrefs: android.content.SharedPreferences? = null

        fun persistRates(
            context: Context,
            upRate: Long,
            downRate: Long,
            updatedAt: Long,
        ) {
            val prefs = cachedPrefs ?: synchronized(this) {
                cachedPrefs ?: PreferenceProvider
                    .createSharedPreferencesFromContext(
                        context.applicationContext,
                    )
                    .also { cachedPrefs = it }
            }
            prefs.edit {
                putLong("widget_up_rate", upRate)
                putLong("widget_down_rate", downRate)
                putLong("widget_updated_at", updatedAt)
            }
        }

        /** Refresh every placed widget (safe to call from any thread). */
        fun requestUpdate(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, TuxunWidgetProvider::class.java),
            )
            ids.forEach { updateWidget(context, manager, it) }
        }

        private fun updateWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int,
        ) {
            val uiStore = UiStore(context)
            // Rates are written by the sampler in the :background
            // process and live in ServiceStore since 1.7.31 (see
            // there); reading them through the multi-process store
            // is also fresher than this process's UiStore cache.
            val serviceStore = ServiceStore(context)
            val running = StatusClient(context).currentProfile() != null
            val options = manager.getAppWidgetOptions(appWidgetId)
            val minWidth = options.getInt(
                AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250,
            )
            val minHeight = options.getInt(
                AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110,
            )
            // Narrow (2-cell) placements get the compact layout
            // without rates; so do short ones (#220): the full
            // layout needs ~74dp, the compact one ~64dp, so a
            // placement under 74dp tall (e.g. an old 1-cell
            // placement from before the minHeight fix) must not
            // use the full layout and crop its three lines.
            val compact = minWidth < 220 || minHeight < 74
            val views = RemoteViews(
                context.packageName,
                if (compact) R.layout.widget_tuxun_small else R.layout.widget_tuxun,
            )

            val toggleIntent = Intent(Intents.ACTION_TOGGLE_CLASH)
                .setClassName(context, ExternalControlActivity::class.java.name)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
            val togglePending = PendingIntent.getActivity(
                context, 0, toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_toggle, togglePending)

            val openIntent = Intent(context, MainActivity::class.java)
            val openPending = PendingIntent.getActivity(
                context, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPending)

            views.setTextViewText(
                R.id.widget_status,
                context.getString(
                    if (running) R.string.widget_running else R.string.widget_stopped,
                ),
            )
            // #67: hide-notification-details covers the widget too:
            // the node line shows the app name and the rates are
            // blanked, so a glance at the home screen reveals
            // neither the node nor the traffic.
            val hideDetails = runCatching {
                serviceStore.privacyHideNotification
            }.getOrDefault(false)
            views.setTextViewText(
                R.id.widget_node,
                if (hideDetails) {
                    context.getString(R.string.launch_name)
                } else {
                    uiStore.widgetNodeName.ifEmpty {
                        context.getString(R.string.widget_no_node)
                    }
                },
            )
            views.setImageViewResource(
                R.id.widget_dot,
                if (running) R.drawable.widget_dot_running
                else R.drawable.widget_dot_stopped,
            )

            if (!compact) {
                // Rates are only meaningful while running and freshly sampled.
                val fresh = running && !hideDetails &&
                    System.currentTimeMillis() - serviceStore.widgetUpdatedAt < 30_000L
                val up = if (fresh) formatRate(serviceStore.widgetUpRate) else "—"
                val down = if (fresh) formatRate(serviceStore.widgetDownRate) else "—"
                views.setTextViewText(R.id.widget_rates, "↑ $up  ↓ $down")
            }

            manager.updateAppWidget(appWidgetId, views)
        }

        private fun formatRate(bytesPerSecond: Long): String = when {
            bytesPerSecond >= 1024L * 1024 * 1024 ->
                String.format("%.2f GiB/s", bytesPerSecond / (1024.0 * 1024 * 1024))
            bytesPerSecond >= 1024L * 1024 ->
                String.format("%.2f MiB/s", bytesPerSecond / (1024.0 * 1024))
            bytesPerSecond >= 1024L ->
                String.format("%.2f KiB/s", bytesPerSecond / 1024.0)
            else -> "$bytesPerSecond B/s"
        }
    }
}
