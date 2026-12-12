package com.tuxundl.android.service.store

import android.content.Context
import com.tuxundl.android.common.store.Store
import com.tuxundl.android.common.store.asStoreProvider
import com.tuxundl.android.service.PreferenceProvider
import com.tuxundl.android.service.model.AccessControlMode
import java.util.*

class ServiceStore(context: Context) {
    private val store = Store(
        PreferenceProvider
            .createSharedPreferencesFromContext(context)
            .asStoreProvider()
    )

    var activeProfile: UUID? by store.typedString(
        key = "active_profile",
        from = { if (it.isBlank()) null else UUID.fromString(it) },
        to = { it?.toString() ?: "" }
    )

    var bypassPrivateNetwork: Boolean by store.boolean(
        key = "bypass_private_network",
        defaultValue = true
    )

    var accessControlMode: AccessControlMode by store.enum(
        key = "access_control_mode",
        defaultValue = AccessControlMode.AcceptAll,
        values = AccessControlMode.values()
    )

    var accessControlPackages by store.stringSet(
        key = "access_control_packages",
        defaultValue = emptySet()
    )

    var dnsHijacking by store.boolean(
        key = "dns_hijacking",
        defaultValue = true
    )

    var systemProxy by store.boolean(
        key = "system_proxy",
        defaultValue = true
    )

    var allowBypass by store.boolean(
        key = "allow_bypass",
        defaultValue = true
    )

    var allowIpv6 by store.boolean(
        key = "allow_ipv6",
        defaultValue = false
    )

    var tunStackMode by store.string(
        key = "tun_stack_mode",
        defaultValue = "mips"
    )

    var dynamicNotification by store.boolean(
        key = "dynamic_notification",
        defaultValue = true
    )

    /**
     * Hide connection details in the notification (1.7.21, More
     * Privacy): title only says connected, no profile name, rates
     * or totals, and nothing on the lock screen. Lives here rather
     * than UiStore because the notification modules run in the
     * background process; this store is the cross-process one.
     */
    var privacyHideNotification by store.boolean(
        key = "privacy_hide_notification",
        defaultValue = false
    )

    /**
     * Fetch subscriptions through the running proxy (1.7.22, More
     * Privacy): manual/auto/first-add/backup-restore fetches dial
     * via the local mixed port instead of going direct, so the ISP
     * never sees the subscription server. Lives here rather than
     * UiStore because ProfileWorker/ProfileProcessor run in the
     * background process; this store is the cross-process one
     * (MultiProcessPreference), same as privacyHideNotification.
     */
    var privacyFetchViaProxy by store.boolean(
        key = "privacy_fetch_via_proxy",
        defaultValue = false
    )

    /**
     * One-shot "direct this once" grants (1.7.22): profile uuids the
     * user explicitly allowed to fetch direct while offline. The
     * fetch consumes (removes) its uuid, so a grant can never turn
     * into a permanent direct fetch; the switch itself is untouched.
     */
    var privacyFetchDirectOnceUuids by store.stringSet(
        key = "privacy_fetch_direct_once_uuids",
        defaultValue = emptySet()
    )

    /**
     * Profiles whose scheduled update was deferred because
     * privacyFetchViaProxy is on and the proxy is not connected
     * (1.7.22). Cleared on the next successful fetch; the profiles
     * page shows "waiting for connection" for these uuids.
     */
    var privacyFetchWaitingUuids by store.stringSet(
        key = "privacy_fetch_waiting_uuids",
        defaultValue = emptySet()
    )

    /**
     * Kill switch (1.7.23, More Privacy): when the core dies without
     * the user asking to disconnect, TunService keeps a blackhole TUN
     * up instead of letting traffic go direct. Lives here rather than
     * UiStore because TunService runs in the background process and
     * must read it there; this store is the cross-process one
     * (MultiProcessPreference), same as privacyHideNotification.
     */
    var privacyKillSwitch by store.boolean(
        key = "privacy_kill_switch",
        defaultValue = false
    )

    /**
     * Blackhole state (1.7.23): true while the kill switch is holding
     * the network down after an unexpected death. Persisted so a
     * process restart or reboot re-enters the blackhole instead of
     * leaking direct traffic. Cross-process for the same reason as
     * [privacyKillSwitch]: TunService writes it in the background
     * process, the home banner reads it in the main process.
     */
    var killSwitchBlackhole by store.boolean(
        key = "kill_switch_blackhole",
        defaultValue = false
    )

    /**
     * Why the blackhole was entered (1.7.23): shown in the alert
     * notification and the home banner. Empty when not in blackhole.
     */
    var killSwitchReason by store.string(
        key = "kill_switch_reason",
        defaultValue = ""
    )

    /**
     * Whether the system VPN lockdown ("block connections without
     * VPN") was on the last time TunService started (1.7.23, API 29+
     * VpnService.isLockdownEnabled). Written by TunService in the
     * background process, read-only in the UI; cross-process store
     * for the same reason as [privacyKillSwitch].
     */
    var killSwitchSystemLockdown by store.boolean(
        key = "kill_switch_system_lockdown",
        defaultValue = false
    )

    /**
     * Do not record traffic history (1.7.24, More Privacy): the
     * sampler stops writing the history / daily / monthly / delay
     * files and the chart only shows the current session. Lives
     * here rather than UiStore because the sampler writes in the
     * background process and must read it there every tick; this
     * store is the cross-process one (MultiProcessPreference),
     * same as privacyHideNotification.
     */
    var privacyNoTrafficHistory by store.boolean(
        key = "privacy_no_traffic_history",
        defaultValue = false
    )

    /**
     * Last sampled up/down rates (bytes/s) and sample time for the
     * home-screen widget (moved from UiStore in 1.7.31). The
     * sampler writes these from the :background process every
     * 5 seconds; in UiStore's UI-process file that made the file
     * two-writer, and each process serializes its whole cached
     * map on write — the sampler's stale map kept clobbering
     * settings the UI had just written (custom recovery code and
     * other settings reverting after updates/restarts). Here the
     * write stays in the background process and the widget reads
     * through MultiProcessPreference, so both sides are fresh.
     */
    var widgetUpRate: Long by store.long(
        key = "widget_up_rate",
        defaultValue = 0L
    )

    var widgetDownRate: Long by store.long(
        key = "widget_down_rate",
        defaultValue = 0L
    )

    var widgetUpdatedAt: Long by store.long(
        key = "widget_updated_at",
        defaultValue = 0L
    )
}
