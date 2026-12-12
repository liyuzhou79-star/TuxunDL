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
}