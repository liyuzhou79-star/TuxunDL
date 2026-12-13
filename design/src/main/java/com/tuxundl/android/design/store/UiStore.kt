package com.tuxundl.android.design.store

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.edit
import com.tuxundl.android.common.store.Store
import com.tuxundl.android.common.store.asStoreProvider
import com.tuxundl.android.core.model.ProxySort
import com.tuxundl.android.design.model.AnimationStyle
import com.tuxundl.android.design.model.AppInfoSort
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.design.model.ThemePalette

/**
 * UI-process settings (ui.xml). This file must stay single-writer:
 * only the UI process writes it (1.7.31 moved the sampler's widget
 * rates to ServiceStore after cross-process whole-map writes kept
 * reverting settings — theme, home layout, recovery code — to
 * defaults on update/restart). User-edited settings below use
 * commit = true so a change is on disk before the process can be
 * killed; machine-written bookkeeping keys stay on apply().
 */
class UiStore(context: Context) {
    // Held only so the hideAppIcon default can ask PackageManager
    // lazily (see below); applicationContext, never an Activity.
    private val appContext = context.applicationContext
    private val preferences =
        context.getSharedPreferences(PREFERENCE_NAME, Context.MODE_PRIVATE)
    private val store = Store(preferences.asStoreProvider())

    var enableVpn: Boolean by store.boolean(
        key = "enable_vpn",
        defaultValue = true,
        commit = true
    )

    var darkMode: DarkMode by store.enum(
        key = "dark_mode",
        defaultValue = DarkMode.Auto,
        values = DarkMode.values(),
        commit = true
    )

    var themePalette: ThemePalette by store.enum(
        key = "theme_palette",
        defaultValue = ThemePalette.Default,
        values = ThemePalette.values(),
        commit = true
    )

    /**
     * Whole-app animation style (Appearance settings): Spring = full
     * springy motion, Soft = calmer and quicker, Reduced = fades only.
     * Read by every screen through the theme's composition local.
     */
    var animationStyle: AnimationStyle by store.enum(
        key = "animation_style",
        defaultValue = AnimationStyle.Spring,
        values = AnimationStyle.values(),
        commit = true
    )

    /**
     * Custom theme seed colour as an ARGB int; 0 = not set, use [themePalette].
     * Picking a custom colour overrides the preset palette until a preset
     * is picked again (which clears this back to 0).
     */
    var customThemeColor: Int by store.int(
        key = "custom_theme_color",
        defaultValue = 0,
        commit = true
    )

    /** Last-known state for the home-screen widget (written by MainActivity). */
    var widgetRunning: Boolean by store.boolean(
        key = "widget_running",
        defaultValue = false
    )

    /** Current node name for the home-screen widget; "" = none selected. */
    var widgetNodeName: String by store.string(
        key = "widget_node_name",
        defaultValue = ""
    )

    // Widget up/down rates live in ServiceStore since 1.7.31: the
    // sampler writes them from the :background process, and a
    // preferences file written from two processes loses keys —
    // each process serializes its own whole cached map, so the
    // sampler's stale map kept clobbering settings the UI process
    // had just written (recovery code reverting after updates).
    // This file is UI-process-only now; keep it that way.

    var showTrafficCard: Boolean by store.boolean(
        key = "show_traffic_card",
        defaultValue = true,
        commit = true
    )

    var showProxyCard: Boolean by store.boolean(
        key = "show_proxy_card",
        defaultValue = true,
        commit = true
    )

    var showProfileCard: Boolean by store.boolean(
        key = "show_profile_card",
        defaultValue = true,
        commit = true
    )

    var showProvidersCard: Boolean by store.boolean(
        key = "show_providers_card",
        defaultValue = true,
        commit = true
    )

    /**
     * Whether the launcher icon is hidden. The stored value wins;
     * only when the key was never written does the default ask
     * PackageManager for the alias component state (1.7.44 perf:
     * that Binder call used to run in every UiStore constructor,
     * i.e. 10+ times per cold start, for a value almost always
     * already stored). Write stays commit() like the other
     * user-edited settings.
     */
    var hideAppIcon: Boolean
        get() = if (preferences.contains(KEY_HIDE_APP_ICON)) {
            preferences.getBoolean(KEY_HIDE_APP_ICON, false)
        } else {
            appContext.packageManager
                .getComponentEnabledSetting(appContext.mainActivityAlias)
                .let { state ->
                    state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED &&
                        state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                }
        }
        set(value) {
            preferences.edit(commit = true) {
                putBoolean(KEY_HIDE_APP_ICON, value)
            }
        }

    var hideFromRecents: Boolean by store.boolean(
        key = "hide_from_recents",
        defaultValue = false,
        commit = true
    )

    /**
     * User-chosen dialer recovery code for the hidden icon (1.7.20);
     * empty means unset and [DEFAULT_RECOVERY_CODE] applies. Once a
     * custom code is set the default stops working — it is printed in
     * the settings dialog and release notes, so keeping it as a
     * permanent back door would make hiding the icon pointless.
     */
    var hideIconRecoveryCode: String by store.string(
        key = "hide_icon_recovery_code",
        defaultValue = "",
        commit = true
    )

    /** The code DialerReceiver currently answers to. */
    val effectiveRecoveryCode: String
        get() = hideIconRecoveryCode.ifEmpty { DEFAULT_RECOVERY_CODE }

    /**
     * Block screenshots / screen recording and blank the recents
     * thumbnail (1.7.21, More Privacy). Combined with the app lock
     * into one FLAG_SECURE decision in AppLockManager: either one
     * on means the flag is set.
     */
    var privacyAntiScreenshot: Boolean by store.boolean(
        key = "privacy_anti_screenshot",
        defaultValue = false,
        commit = true
    )

    /**
     * DNS anti-leak switch (1.7.22, privacy section + More Privacy).
     * All logic lives in DnsAntiLeak (app util); this is only the
     * stored switch state both pages read and write.
     */
    var privacyDnsAntiLeak: Boolean by store.boolean(
        key = "privacy_dns_anti_leak",
        defaultValue = false,
        commit = true
    )

    /**
     * JSON snapshot of the override DNS fields (plus dnsHijacking)
     * taken before the anti-leak preset overwrote them, so turning
     * the switch off restores the previous values; "" = no snapshot.
     * Written and read only by DnsAntiLeak.
     */
    var privacyDnsAntiLeakSnapshot: String by store.string(
        key = "privacy_dns_anti_leak_snapshot",
        defaultValue = "",
        commit = true
    )

    /**
     * True after the user hand-edited a preset DNS field while
     * anti-leak was on, which turned the switch off automatically
     * (1.7.22); the settings row shows the hint until the next
     * successful enable clears it.
     */
    var privacyDnsAntiLeakManualModified: Boolean by store.boolean(
        key = "privacy_dns_anti_leak_manual_modified",
        defaultValue = false,
        commit = true
    )

    /**
     * Encrypt manually exported backups with a password (1.7.24,
     * More Privacy). Automatic backups in the app-private folder
     * are never encrypted; the password itself is never stored.
     * UI-process only, so it lives here rather than ServiceStore.
     */
    var privacyBackupEncrypt: Boolean by store.boolean(
        key = "privacy_backup_encrypt",
        defaultValue = false,
        commit = true
    )

    /**
     * Days of logs (and crash records) to keep before the startup
     * cleanup deletes older ones (1.7.24, More Privacy); 0 = off.
     * UI-process only, so it lives here rather than ServiceStore.
     */
    var privacyLogRetentionDays: Int by store.int(
        key = "privacy_log_retention_days",
        defaultValue = 30,
        commit = true
    )

    /**
     * Clear sensitive content copied in this app from the
     * clipboard after 60 seconds (1.7.24, More Privacy). On by
     * default. UI-process only, so it lives here rather than
     * ServiceStore.
     */
    var privacyClipboardClear: Boolean by store.boolean(
        key = "privacy_clipboard_clear",
        defaultValue = true,
        commit = true
    )

    var proxyExcludeNotSelectable by store.boolean(
        key = "proxy_exclude_not_selectable",
        defaultValue = false,
        commit = true
    )

    var proxyLine: Int by store.int(
        key = "proxy_line",
        defaultValue = 2,
        commit = true
    )

    var proxySort: ProxySort by store.enum(
        key = "proxy_sort",
        defaultValue = ProxySort.Default,
        values = ProxySort.values(),
        commit = true
    )

    var proxyLastGroup: String by store.string(
        key = "proxy_last_group",
        defaultValue = ""
    )

    /** Epoch millis of the last completed proxy delay test (single-node or whole-group); 0 = never tested. */
    var proxyLastTestAt: Long by store.long(
        key = "proxy_last_test_at",
        defaultValue = 0L
    )

    /**
     * Delay-test source URL chosen on the proxy screen; "" = the
     * built-in default (gstatic generate_204). App-initiated tests
     * use it; group-internal automatic health checks keep the
     * subscription's own URLs.
     */
    var testSourceUrl: String by store.string(
        key = "test_source_url",
        defaultValue = "",
        commit = true
    )

    var accessControlSort: AppInfoSort by store.enum(
        key = "access_control_sort",
        defaultValue = AppInfoSort.Label,
        values = AppInfoSort.values(),
        commit = true
    )

    var accessControlReverse: Boolean by store.boolean(
        key = "access_control_reverse",
        defaultValue = false,
        commit = true
    )

    var accessControlSystemApp: Boolean by store.boolean(
        key = "access_control_system_app",
        defaultValue = false,
        commit = true
    )

    /** Log viewer level filter ("all" / "error" / "warning" / "info"); persists across restarts. */
    var logLevelFilter: String by store.string(
        key = "log_level_filter",
        defaultValue = "all",
        commit = true
    )

    /** Favorite proxy nodes, stored as "group|node" keys; favorites pin to the top of their group. */
    var favoriteProxies: Set<String> by store.stringSet(
        key = "favorite_proxies",
        defaultValue = emptySet(),
        commit = true
    )

    /** Pinned profile uuids (as strings); pinned profiles sort to the top of the profiles list. */
    var pinnedProfiles: Set<String> by store.stringSet(
        key = "pinned_profiles",
        defaultValue = emptySet(),
        commit = true
    )

    /** Epoch millis when the current connection started; 0 = not running. */
    var runningSince: Long by store.long(
        key = "running_since",
        defaultValue = 0L
    )

    /** Release version the user dismissed on the home update card; that version stays hidden. */
    var dismissedUpdate: String by store.string(
        key = "dismissed_update",
        defaultValue = ""
    )

    /** Whether the first-run disclaimer has been accepted; false shows the gate screen. */
    var disclaimerAccepted: Boolean by store.boolean(
        key = "disclaimer_accepted",
        defaultValue = false
    )

    /**
     * Whether the 1.3.0 first-run onboarding flow has been completed.
     * Users who already accepted the disclaimer on an older version
     * count as completed (MainActivity treats them as such), so only
     * genuinely fresh installs see the flow.
     */
    var onboardingCompleted: Boolean by store.boolean(
        key = "onboarding_completed",
        defaultValue = false
    )

    /**
     * Finish onboarding in one synchronous transaction (1.7.6,
     * design card onboarding-1.7.6.md §5): both flags commit()
     * together, so killing the app the instant after "Start using" /
     * "Skip" can no longer lose them — the 1.7.5 bug was two
     * independent async apply() writes racing a process kill. True
     * only when commit() reports the write landed on disk; callers
     * must not enter the main screen on false.
     */
    fun finishOnboarding(): Boolean {
        // NOTE: SharedPreferences.edit(commit = true) { ... } returns
        // Unit, not Boolean — do not use it here; the synchronous
        // commit() result is the whole point of this function.
        val editor = preferences.edit()
        editor.putBoolean("onboarding_completed", true)
        editor.putBoolean("disclaimer_accepted", true)
        return editor.commit()
    }

    /**
     * Whether the subscription traffic trend page's first-visit
     * privacy intro has been seen (1.7.30). A plain boolean, not
     * tied to the app version, so updating never shows it again;
     * clearing records does not reset it either.
     */
    var subscriptionTrafficIntroSeen: Boolean by store.boolean(
        key = "subscription_traffic_intro_seen",
        defaultValue = false
    )

    /**
     * Mark the trend-page intro seen in one synchronous commit
     * (same pattern as [finishOnboarding]): killing the app right
     * after "Got it" must not lose the flag. True only when
     * commit() reports the write landed; callers retry once and
     * let the user through either way.
     */
    fun markSubscriptionTrafficIntroSeen(): Boolean {
        val editor = preferences.edit()
        editor.putBoolean("subscription_traffic_intro_seen", true)
        return editor.commit()
    }

    var showTrafficMonitorCard: Boolean by store.boolean(
        key = "show_traffic_monitor_card",
        defaultValue = true,
        commit = true
    )

    /**
     * Home card order as a comma-separated list of card keys
     * (traffic, proxy, profile, providers, monitor). Empty = default order.
     */
    var homeCardOrder: String by store.string(
        key = "home_card_order",
        defaultValue = "",
        commit = true
    )

    /**
     * Home brick order as a comma-separated list of brick ids, set by
     * long-press drag on the home screen. Empty = the default set
     * (the five core bricks: node, proxy, profile, logs, settings).
     * Stored orders written by older versions list every brick the
     * user had and are honoured as-is.
     */
    var brickOrder: String by store.string(
        key = "brick_order",
        defaultValue = "",
        commit = true
    )

    /**
     * In-app language override as a BCP-47 tag ("" = follow system).
     * Applied by BaseActivity.attachBaseContext; changing it recreates
     * all activities.
     */
    var appLanguage: String by store.string(
        key = "app_language",
        defaultValue = "",
        commit = true
    )

    /** Whether the low-traffic subscription alert is on (off by default). */
    var trafficAlertEnabled: Boolean by store.boolean(
        key = "traffic_alert_enabled",
        defaultValue = false,
        commit = true
    )

    /**
     * Haptic feedback for key actions (connect, disconnect, node
     * select, speed-test finish). On by default (1.2.5).
     */
    var hapticsEnabled: Boolean by store.boolean(
        key = "haptics_enabled",
        defaultValue = true,
        commit = true
    )

    /** Haptic strength: 0 = light, 1 = medium, 2 = strong, 3 = custom (1.2.5, custom added 1.4.0). */
    var hapticsStrength: Int by store.int(
        key = "haptics_strength",
        defaultValue = 1,
        commit = true
    )

    /** Custom haptic amplitude (1..255), used when strength is 3 (1.4.0). */
    var hapticsCustomAmplitude: Int by store.int(
        key = "haptics_custom_amplitude",
        defaultValue = 140,
        commit = true
    )

    /** Remaining-traffic threshold (GiB) at which the alert fires. */
    var trafficAlertThresholdGb: Int by store.int(
        key = "traffic_alert_threshold_gb",
        defaultValue = 10,
        commit = true
    )

    /**
     * True once the traffic alert has fired for the current total;
     * re-armed when the remaining traffic recovers well above the
     * threshold or when the total grows (renewal / profile switch).
     */
    var trafficAlertNotified: Boolean by store.boolean(
        key = "traffic_alert_notified",
        defaultValue = false
    )

    /** Last subscription total the alert check saw (renewal detection). */
    var trafficAlertLastTotal: Long by store.long(
        key = "traffic_alert_last_total",
        defaultValue = 0L
    )

    /**
     * Epoch day (UTC) of the first ever MainActivity launch; 0 = not yet
     * recorded. Drives the "days used" counter in the mascot easter egg.
     */
    var firstLaunchDay: Long by store.long(
        key = "first_launch_day",
        defaultValue = 0L
    )

    /** Whether the home-panel timed on/off rule is on (off by default, 1.5.4). */
    var scheduleEnabled: Boolean by store.boolean(
        key = "schedule_enabled",
        defaultValue = false,
        commit = true
    )

    /** Minutes after midnight at which the schedule turns the proxy on (1.5.4). */
    var scheduleOnMinutes: Int by store.int(
        key = "schedule_on_minutes",
        defaultValue = 8 * 60,
        commit = true
    )

    /** Minutes after midnight at which the schedule turns the proxy off (1.5.4). */
    var scheduleOffMinutes: Int by store.int(
        key = "schedule_off_minutes",
        defaultValue = 23 * 60,
        commit = true
    )

    /** Whether the home-panel night auto-switch rule is on (off by default, 1.5.4). */
    var nightEnabled: Boolean by store.boolean(
        key = "night_enabled",
        defaultValue = false,
        commit = true
    )

    /** Minutes after midnight at which the night window starts (1.5.4). */
    var nightStartMinutes: Int by store.int(
        key = "night_start_minutes",
        defaultValue = 0,
        commit = true
    )

    /** Minutes after midnight at which the night window ends (1.5.4). */
    var nightEndMinutes: Int by store.int(
        key = "night_end_minutes",
        defaultValue = 7 * 60,
        commit = true
    )

    /** Night action: 0 = switch to Global mode, 1 = turn the proxy off (1.5.4). */
    var nightAction: Int by store.int(
        key = "night_action",
        defaultValue = 0,
        commit = true
    )

    /** True while a scheduler-applied night state is in effect (1.5.4). */
    var scheduleNightActive: Boolean by store.boolean(
        key = "schedule_night_active",
        defaultValue = false
    )

    /**
     * Session override mode name recorded when the night Global switch
     * was applied, so the night end can restore it; "" = there was no
     * session mode (the profile default applied) (1.5.4).
     */
    var schedulePrevSessionMode: String by store.string(
        key = "schedule_prev_session_mode",
        defaultValue = ""
    )

    /** True when the scheduler wrote the mode into the Persist override slot (1.5.4). */
    var scheduleNightPersistApplied: Boolean by store.boolean(
        key = "schedule_night_persist_applied",
        defaultValue = false
    )

    /** Whether the weekly automatic backup is on (off by default, 1.3.5). */
    var autoBackupEnabled: Boolean by store.boolean(
        key = "auto_backup_enabled",
        defaultValue = false,
        commit = true
    )

    /** Epoch millis of the last completed automatic backup; 0 = never (1.3.5). */
    var lastAutoBackupAt: Long by store.long(
        key = "last_auto_backup_at",
        defaultValue = 0L
    )

    /** Whether the app lock is armed (1.5.0, privacy section). */
    var appLockEnabled: Boolean by store.boolean(
        key = "app_lock_enabled",
        defaultValue = false,
        commit = true
    )

    /** App-lock kind: 0 = pattern, 1 = numeric PIN, 2 = password (1.5.0). */
    var appLockType: Int by store.int(
        key = "app_lock_type",
        defaultValue = 1,
        commit = true
    )

    /**
     * Random salt (hex) for the app-lock secret hash (1.5.0). Only
     * the salt and the hash are ever stored — never the secret.
     */
    var appLockSalt: String by store.string(
        key = "app_lock_salt",
        defaultValue = "",
        commit = true
    )

    /**
     * App-lock secret hash (1.5.0; PBKDF2 since 1.7.26, stored as
     * "pbkdf2$<iterations>$<hex>"; a bare hex value is a legacy
     * single-round SHA-256, migrated on the next successful unlock).
     */
    var appLockHash: String by store.string(
        key = "app_lock_hash",
        defaultValue = "",
        commit = true
    )

    /**
     * Minutes the app may stay in the background before the lock
     * engages again; 0 = lock immediately (1.5.0).
     */
    var appLockRelockMinutes: Int by store.int(
        key = "app_lock_relock_minutes",
        defaultValue = 1,
        commit = true
    )

    /**
     * Whether biometric unlock (fingerprint / face) is offered on
     * the lock screen when the device has biometrics enrolled
     * (1.6.1). On by default: it is purely an additional door — the
     * pattern / PIN / password always keeps working alongside it.
     */
    var appLockBiometric: Boolean by store.boolean(
        key = "app_lock_biometric",
        defaultValue = true,
        commit = true
    )

    /**
     * Consecutive failed app-lock attempts (1.7.26, audit #15).
     * Persisted so restarting the app does not reset the count;
     * cleared by any successful unlock.
     */
    var appLockFailCount: Int by store.int(
        key = "app_lock_fail_count",
        defaultValue = 0,
        commit = true
    )

    /**
     * Epoch millis until which secret entry is cooling down after
     * repeated failures (1.7.26, audit #15); 0 = not cooling down.
     * Wall-clock so the cooldown survives a restart; biometric
     * unlock is not subject to it.
     */
    var appLockCooldownUntil: Long by store.long(
        key = "app_lock_cooldown_until",
        defaultValue = 0L,
        commit = true
    )

    companion object {
        private const val PREFERENCE_NAME = "ui"
        private const val KEY_HIDE_APP_ICON = "hide_app_icon"

        @Volatile
        private var sharedInstance: UiStore? = null

        /**
         * Process-wide shared instance for the home screen
         * (1.7.44 perf): the home composables each remembered
         * their own UiStore, so one cold start constructed it
         * 5+ times on the home page alone. Safe to share: the
         * store is just delegates over the process-wide
         * SharedPreferences singleton, holds no Activity (the
         * application context only), and this file is
         * UI-process-only by design (see class doc). Other
         * screens keep constructing their own as before.
         */
        fun get(context: Context): UiStore =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: UiStore(context.applicationContext)
                    .also { sharedInstance = it }
            }

        /** 8898635 is the name of TuxunDL in T9. */
        const val DEFAULT_RECOVERY_CODE = "8898635"

        val Context.mainActivityAlias: ComponentName
            get() = ComponentName(this, "$packageName.MainActivityAlias")
    }
}