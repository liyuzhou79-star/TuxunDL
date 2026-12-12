package com.tuxundl.android.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tuxundl.android.R
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.service.model.AccessControlMode
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.util.DnsAntiLeak
import com.tuxundl.android.util.PrivacyCleanup
import com.tuxundl.android.util.TrafficSampler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.tuxundl.android.design.R as DesignR

/**
 * State for the More Privacy page (1.7.21). Every field mirrors the
 * one storage key behind its row — the same keys the settings home
 * reads — and the activity re-reads them on resume, so the two
 * pages can never disagree.
 */
class MorePrivacyUiState {
    /** True once the persistent override has been read. */
    var overrideLoaded by mutableStateOf(false)

    /** Persistent-override allow-lan. */
    var allowLan by mutableStateOf(false)

    /** Persistent-override ipv6. */
    var ipv6Enabled by mutableStateOf(true)

    /** Persistent-override sniffer switch. */
    var snifferEnabled by mutableStateOf(false)

    /** Whether the app lock is configured. */
    var appLockEnabled by mutableStateOf(false)

    /** App-lock kind: 0 pattern / 1 PIN / 2 password. */
    var appLockType by mutableStateOf(1)

    /** Whether biometric unlock is offered. */
    var appLockBiometric by mutableStateOf(true)

    /** Whether this device has a strong biometric enrolled. */
    var biometricAvailable by mutableStateOf(false)

    /** Minutes before the lock re-engages; 0 = immediately. */
    var appLockRelockMinutes by mutableStateOf(1)

    /** Anti-screenshot switch (UiStore.privacyAntiScreenshot). */
    var antiScreenshot by mutableStateOf(false)

    /** Hide notification details (ServiceStore). */
    var hideNotification by mutableStateOf(false)

    /** Hide the launcher icon. */
    var hideAppIcon by mutableStateOf(false)

    /** Custom dialer recovery code; empty = default. */
    var hideIconRecoveryCode by mutableStateOf("")

    /** Hide the app from the recents list. */
    var hideFromRecents by mutableStateOf(false)

    /** DNS anti-leak switch (1.7.22, mirrors DnsAntiLeak.load). */
    var dnsAntiLeakEnabled by mutableStateOf(false)

    /** Custom DNS owns the server list while anti-leak is on. */
    var dnsAntiLeakCustomDns by mutableStateOf(false)

    /** Current profile's flow-style dns section skips the preset. */
    var dnsAntiLeakNotEffective by mutableStateOf(false)

    /** Override DNS was hand-edited; anti-leak turned itself off. */
    var dnsAntiLeakManual by mutableStateOf(false)

    /** No usable proxy exit to pin DNS to; DNS may go direct (#8). */
    var dnsAntiLeakNoProxyTarget by mutableStateOf(false)

    /** True while a DNS anti-leak toggle is being written. */
    var dnsAntiLeakBusy by mutableStateOf(false)

    /** Fetch profiles via proxy (ServiceStore, 1.7.22). */
    var fetchViaProxy by mutableStateOf(false)

    /** Kill switch (1.7.23, ServiceStore.privacyKillSwitch). */
    var killSwitchEnabled by mutableStateOf(false)

    /** True while the kill switch is holding the blackhole TUN. */
    var killSwitchBlackhole by mutableStateOf(false)

    /** Access control mode, for the kill-switch row note. */
    var killSwitchAccessControlMode by mutableStateOf(
        AccessControlMode.AcceptAll,
    )

    /** VPN mode on/off (UiStore.enableVpn), for the row note. */
    var enableVpn by mutableStateOf(true)

    /** System lockdown recorded by TunService (ServiceStore). */
    var killSwitchSystemLockdown by mutableStateOf(false)

    /** Encrypt exported backups (UiStore, 1.7.24). */
    var backupEncrypt by mutableStateOf(false)

    /** Log retention in days; 0 = automatic cleanup off. */
    var logRetentionDays by mutableStateOf(30)

    /** Clear copied content after 60 seconds (UiStore, 1.7.24). */
    var clipboardClear by mutableStateOf(true)

    /** Do not record traffic history (ServiceStore, 1.7.24). */
    var noTrafficHistory by mutableStateOf(false)
}

/**
 * More Privacy (1.7.21): every privacy setting in one place,
 * grouped by what it protects against. Rows land version by
 * version as their features ship — a row only appears once it
 * really works, never as a dead switch.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MorePrivacyScreen(
    state: MorePrivacyUiState,
    onAllowLanChange: (Boolean) -> Unit,
    onIpv6Change: (Boolean) -> Unit,
    onSnifferChange: (Boolean) -> Unit,
    onAppLockChanged: () -> Unit,
    onAppLockBiometricChange: (Boolean) -> Unit,
    onRelockMinutesChange: (Int) -> Unit,
    onAntiScreenshotChange: (Boolean) -> Unit,
    onHideNotificationChange: (Boolean) -> Unit,
    onHideAppIconChange: (Boolean) -> Unit,
    onHideIconRecoveryCodeChange: (String) -> Unit,
    onHideFromRecentsChange: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    var showAppLockSetup by remember { mutableStateOf(false) }
    var showRelockPicker by remember { mutableStateOf(false) }
    var showHideIconConfirm by remember { mutableStateOf(false) }
    var showRecoveryCodeEditor by remember { mutableStateOf(false) }
    var showClearRecords by remember { mutableStateOf(false) }
    var showLogRetention by remember { mutableStateOf(false) }
    var showNoTrafficConfirm by remember { mutableStateOf(false) }
    val screenContext = LocalContext.current
    val screenScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val dnsOnMessage = stringResource(R.string.privacy_next_connection)
    val dnsOffMessage = stringResource(
        R.string.privacy_dns_anti_leak_restored,
    )
    val fetchMessage = stringResource(
        R.string.privacy_fetch_via_proxy_summary,
    )
    val clearDoneMessage = stringResource(R.string.privacy_clear_done)
    val noTrafficOnMessage = stringResource(
        R.string.privacy_no_traffic_history_empty,
    )
    val retentionOffMessage = stringResource(
        R.string.privacy_log_retention_off,
    )
    val retention7Message = stringResource(
        R.string.privacy_log_retention_days,
        7,
    )
    val retention30Message = stringResource(
        R.string.privacy_log_retention_days,
        30,
    )
    // DNS anti-leak and fetch-via-proxy re-read their one storage
    // key on every resume (1.7.22), like the rest of this page, so
    // this page and the settings home never disagree.
    PrivacyResumeEffect {
        screenScope.launch {
            runCatching { DnsAntiLeak.load(screenContext) }
                .onSuccess { state.applyDnsAntiLeak(it) }
            runCatching {
                ServiceStore(screenContext).privacyFetchViaProxy
            }.onSuccess { state.fetchViaProxy = it }
            // Kill switch (1.7.23) re-reads the same way, so this
            // page and the settings home never disagree.
            runCatching {
                val store = ServiceStore(screenContext)
                state.killSwitchEnabled = store.privacyKillSwitch
                state.killSwitchBlackhole =
                    store.killSwitchBlackhole
                state.killSwitchAccessControlMode =
                    store.accessControlMode
                state.killSwitchSystemLockdown =
                    store.killSwitchSystemLockdown
                state.enableVpn = UiStore(screenContext).enableVpn
            }
            // Trace-clearing group (1.7.24) re-reads its keys the
            // same way: three UiStore keys plus the cross-process
            // ServiceStore one the sampler reads.
            runCatching {
                val uiStore = UiStore(screenContext)
                state.backupEncrypt = uiStore.privacyBackupEncrypt
                state.logRetentionDays =
                    uiStore.privacyLogRetentionDays
                state.clipboardClear = uiStore.privacyClipboardClear
                state.noTrafficHistory =
                    ServiceStore(screenContext).privacyNoTrafficHistory
            }
        }
    }

    Scaffold(
        topBar = {
            SubTopBar(
                title = stringResource(R.string.privacy_more),
                onBack = onBack,
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .tuxunPageEnter()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SettingsSectionTitle(
                text = stringResource(R.string.privacy_group_leak),
                first = true,
            )
            // DNS anti-leak (1.7.22): same row, same state as the
            // settings home; disabled until the override is read,
            // like allow-lan below.
            DnsAntiLeakSwitchRow(
                checked = state.dnsAntiLeakEnabled,
                customDnsActive = state.dnsAntiLeakCustomDns,
                notEffective = state.dnsAntiLeakNotEffective,
                manuallyModified = state.dnsAntiLeakManual,
                noProxyTarget = state.dnsAntiLeakNoProxyTarget,
                enabled = state.overrideLoaded &&
                    !state.dnsAntiLeakBusy,
                onCheckedChange = { enable ->
                    launchDnsAntiLeakToggle(
                        scope = screenScope,
                        context = screenContext,
                        snackbarHostState = snackbarHostState,
                        enable = enable,
                        onMessage = dnsOnMessage,
                        offMessage = dnsOffMessage,
                        onBusy = { state.dnsAntiLeakBusy = it },
                        onState = { state.applyDnsAntiLeak(it) },
                    )
                },
            )
            // Kill switch (1.7.23): same row, same state as the
            // settings home, right after DNS anti-leak.
            KillSwitchSwitchRow(
                checked = state.killSwitchEnabled,
                blackhole = state.killSwitchBlackhole,
                accessControlMode =
                    state.killSwitchAccessControlMode,
                enableVpn = state.enableVpn,
                onCheckedChange = { enable ->
                    state.killSwitchEnabled = enable
                },
            )
            // System-level lockdown is stronger than the app-level
            // kill switch (it survives a reboot); point at the
            // system VPN settings, and say so once it is on.
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_vpn_lock,
                title = stringResource(
                    R.string.privacy_kill_switch_system,
                ),
                summary = if (state.killSwitchSystemLockdown) {
                    stringResource(
                        R.string.privacy_kill_switch_system_on,
                    )
                } else {
                    null
                },
                onClick = {
                    runCatching {
                        screenContext.startActivity(
                            Intent(Settings.ACTION_VPN_SETTINGS),
                        )
                    }
                },
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_cloud_download,
                title = stringResource(R.string.privacy_fetch_via_proxy),
                summary = stringResource(
                    R.string.privacy_fetch_via_proxy_summary,
                ),
                checked = state.fetchViaProxy,
                onCheckedChange = { enable ->
                    val written = runCatching {
                        ServiceStore(screenContext)
                            .privacyFetchViaProxy = enable
                    }.isSuccess
                    if (written) {
                        state.fetchViaProxy = enable
                        screenScope.launch {
                            snackbarHostState.currentSnackbarData
                                ?.dismiss()
                            snackbarHostState.showSnackbar(fetchMessage)
                        }
                    }
                },
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_dns,
                title = stringResource(DesignR.string.allow_lan),
                summary = stringResource(R.string.privacy_allow_lan_summary),
                checked = state.allowLan,
                onCheckedChange = onAllowLanChange,
                enabled = state.overrideLoaded,
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_vpn_lock,
                title = stringResource(DesignR.string.ipv6),
                summary = stringResource(R.string.privacy_ipv6_summary),
                checked = state.ipv6Enabled,
                onCheckedChange = onIpv6Change,
                enabled = state.overrideLoaded,
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_search,
                title = stringResource(R.string.privacy_sniffer),
                summary = stringResource(R.string.privacy_sniffer_summary),
                checked = state.snifferEnabled,
                onCheckedChange = onSnifferChange,
                enabled = state.overrideLoaded,
            )

            SettingsSectionTitle(
                text = stringResource(R.string.privacy_group_peek),
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_key,
                title = stringResource(R.string.app_lock),
                trailing = {
                    Text(
                        text = stringResource(
                            if (state.appLockEnabled) {
                                when (state.appLockType) {
                                    0 -> R.string.app_lock_type_pattern
                                    2 -> R.string.app_lock_type_password
                                    else -> R.string.app_lock_type_pin
                                }
                            } else {
                                R.string.app_lock_off
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                onClick = { showAppLockSetup = true },
            )
            AnimatedVisibility(
                visible = state.appLockEnabled &&
                    state.biometricAvailable,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                SettingsSwitchCard(
                    icon = DesignR.drawable.ic_baseline_fingerprint,
                    title = stringResource(R.string.app_lock_biometric),
                    summary = stringResource(
                        R.string.app_lock_biometric_summary,
                    ),
                    checked = state.appLockBiometric,
                    onCheckedChange = onAppLockBiometricChange,
                )
            }
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_schedule,
                title = stringResource(R.string.app_lock_relock),
                summary = if (state.appLockEnabled) {
                    null
                } else {
                    stringResource(R.string.privacy_relock_need_lock)
                },
                trailing = {
                    if (state.appLockEnabled) {
                        Text(
                            text = if (state.appLockRelockMinutes == 0) {
                                stringResource(
                                    R.string.app_lock_relock_immediate,
                                )
                            } else {
                                stringResource(
                                    R.string.app_lock_relock_minutes,
                                    state.appLockRelockMinutes,
                                )
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme
                                .onSurfaceVariant,
                        )
                    }
                },
                enabled = state.appLockEnabled,
                onClick = { showRelockPicker = true },
            )
            SettingsSwitchCard(
                icon = R.drawable.ic_baseline_fullscreen,
                title = stringResource(R.string.privacy_anti_screenshot),
                summary = if (state.appLockEnabled) {
                    stringResource(R.string.privacy_anti_screenshot_summary) +
                        " " +
                        stringResource(R.string.privacy_anti_screenshot_by_lock)
                } else {
                    stringResource(R.string.privacy_anti_screenshot_summary)
                },
                checked = state.antiScreenshot,
                onCheckedChange = onAntiScreenshotChange,
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_notifications_off,
                title = stringResource(R.string.privacy_hide_notification),
                summary = stringResource(
                    R.string.privacy_hide_notification_summary,
                ),
                checked = state.hideNotification,
                onCheckedChange = onHideNotificationChange,
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_hide,
                title = stringResource(DesignR.string.hide_app_icon_title),
                // #61: the summary used to print the current
                // recovery code in plain text; it now only says
                // whether a custom code is set.
                summary = stringResource(
                    if (state.hideIconRecoveryCode.isEmpty()) {
                        R.string.hide_icon_summary_default
                    } else {
                        R.string.hide_icon_summary_custom
                    },
                ),
                checked = state.hideAppIcon,
                onCheckedChange = { hide ->
                    if (hide) {
                        showHideIconConfirm = true
                    } else {
                        onHideAppIconChange(false)
                    }
                },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_restore,
                title = stringResource(R.string.recovery_code_title),
                summary = stringResource(R.string.recovery_code_summary),
                trailing = {
                    Text(
                        text = stringResource(
                            if (state.hideIconRecoveryCode.isEmpty()) {
                                R.string.recovery_code_default
                            } else {
                                R.string.recovery_code_custom
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                onClick = { showRecoveryCodeEditor = true },
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_stack,
                title = stringResource(DesignR.string.hide_from_recents_title),
                summary = stringResource(DesignR.string.hide_from_recents_desc),
                checked = state.hideFromRecents,
                onCheckedChange = onHideFromRecentsChange,
            )

            SettingsSectionTitle(
                text = stringResource(R.string.privacy_group_trace),
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_key,
                title = stringResource(R.string.privacy_backup_encrypt),
                summary = stringResource(
                    R.string.privacy_backup_encrypt_summary,
                ),
                checked = state.backupEncrypt,
                onCheckedChange = { enable ->
                    val written = runCatching {
                        UiStore(screenContext).privacyBackupEncrypt =
                            enable
                    }.isSuccess
                    if (written) {
                        state.backupEncrypt = enable
                    }
                },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_clear_all,
                title = stringResource(R.string.privacy_clear_records),
                summary = stringResource(
                    R.string.privacy_clear_records_summary,
                ),
                onClick = { showClearRecords = true },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_schedule,
                title = stringResource(R.string.privacy_log_retention),
                trailing = {
                    Text(
                        text = if (state.logRetentionDays == 0) {
                            stringResource(
                                R.string.privacy_log_retention_off,
                            )
                        } else {
                            stringResource(
                                R.string.privacy_log_retention_days,
                                state.logRetentionDays,
                            )
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme
                            .onSurfaceVariant,
                    )
                },
                onClick = { showLogRetention = true },
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_content_copy,
                title = stringResource(R.string.privacy_clipboard_clear),
                summary = stringResource(
                    R.string.privacy_clipboard_clear_summary,
                ),
                checked = state.clipboardClear,
                onCheckedChange = { enable ->
                    val written = runCatching {
                        UiStore(screenContext).privacyClipboardClear =
                            enable
                    }.isSuccess
                    if (written) {
                        state.clipboardClear = enable
                    }
                },
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_hide,
                title = stringResource(
                    R.string.privacy_no_traffic_history,
                ),
                summary = stringResource(
                    R.string.privacy_no_traffic_history_summary,
                ),
                checked = state.noTrafficHistory,
                onCheckedChange = { enable ->
                    if (enable) {
                        // Turning it on deletes the recorded
                        // history, so it asks first; turning it
                        // off just writes the key and recording
                        // restarts from zero.
                        showNoTrafficConfirm = true
                    } else {
                        val written = runCatching {
                            ServiceStore(screenContext)
                                .privacyNoTrafficHistory = false
                        }.isSuccess
                        if (written) {
                            state.noTrafficHistory = false
                        }
                    }
                },
            )

            // #71: the plain-text boundary, stated where the
            // privacy switches live instead of only in an audit.
            Text(
                text = stringResource(
                    R.string.privacy_credential_storage_note,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            Spacer(modifier = Modifier.height(12.dp))
        }
    }

    if (showAppLockSetup) {
        AppLockSetupDialog(
            onDismiss = { showAppLockSetup = false },
            onChanged = onAppLockChanged,
        )
    }

    if (showRelockPicker) {
        RelockPickerDialog(
            currentMinutes = state.appLockRelockMinutes,
            onSelect = { minutes ->
                showRelockPicker = false
                onRelockMinutesChange(minutes)
            },
            onDismiss = { showRelockPicker = false },
        )
    }

    if (showHideIconConfirm) {
        HideIconConfirmDialog(
            recoveryCode = state.hideIconRecoveryCode,
            onConfirm = {
                showHideIconConfirm = false
                onHideAppIconChange(true)
            },
            onDismiss = { showHideIconConfirm = false },
        )
    }

    if (showRecoveryCodeEditor) {
        RecoveryCodeEditorDialog(
            recoveryCode = state.hideIconRecoveryCode,
            onSave = { code ->
                showRecoveryCodeEditor = false
                onHideIconRecoveryCodeChange(code)
            },
            onDismiss = { showRecoveryCodeEditor = false },
        )
    }

    if (showClearRecords) {
        ClearRecordsDialog(
            noTrafficHistory = state.noTrafficHistory,
            onConfirm = { logs, crash, traffic, saved,
                autoBackups, webView, widget, tor ->
                showClearRecords = false
                screenScope.launch {
                    val cleared = runCatching {
                        clearSelectedRecords(
                            context = screenContext,
                            logs = logs,
                            crash = crash,
                            traffic = traffic,
                            saved = saved,
                            autoBackups = autoBackups,
                            webView = webView,
                            widget = widget,
                            tor = tor,
                        )
                    }.getOrDefault(0)
                    if (cleared > 0) {
                        snackbarHostState.currentSnackbarData
                            ?.dismiss()
                        snackbarHostState.showSnackbar(clearDoneMessage)
                    }
                }
            },
            onDismiss = { showClearRecords = false },
        )
    }

    if (showLogRetention) {
        LogRetentionDialog(
            currentDays = state.logRetentionDays,
            onSelect = { days ->
                showLogRetention = false
                val written = runCatching {
                    UiStore(screenContext).privacyLogRetentionDays =
                        days
                }.isSuccess
                if (written) {
                    state.logRetentionDays = days
                    screenScope.launch {
                        snackbarHostState.currentSnackbarData
                            ?.dismiss()
                        snackbarHostState.showSnackbar(
                            when (days) {
                                0 -> retentionOffMessage
                                7 -> retention7Message
                                else -> retention30Message
                            },
                        )
                    }
                }
            },
            onDismiss = { showLogRetention = false },
        )
    }

    if (showNoTrafficConfirm) {
        AlertDialog(
            onDismissRequest = { showNoTrafficConfirm = false },
            title = {
                Text(
                    text = stringResource(
                        R.string.privacy_no_traffic_history,
                    ),
                )
            },
            text = {
                Text(
                    text = stringResource(
                        R.string.privacy_no_traffic_history_confirm,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNoTrafficConfirm = false
                        // Write the key first so the sampler stops
                        // writing the four history files on its
                        // next tick, then delete them; the live
                        // file (current session) is left alone.
                        val written = runCatching {
                            ServiceStore(screenContext)
                                .privacyNoTrafficHistory = true
                        }.isSuccess
                        if (written) {
                            state.noTrafficHistory = true
                            screenScope.launch {
                                withContext(Dispatchers.IO) {
                                    TrafficSampler
                                        .clearTrafficHistory(
                                            screenContext,
                                        )
                                }
                                snackbarHostState
                                    .currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar(
                                    noTrafficOnMessage,
                                )
                            }
                        }
                    },
                ) {
                    Text(text = stringResource(DesignR.string.ok))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showNoTrafficConfirm = false },
                ) {
                    Text(text = stringResource(DesignR.string.cancel))
                }
            },
        )
    }
}

/**
 * Relock timeout picker: the same choices AppLockSetup offers
 * (immediately / 1 / 5 / 10 / 30 minutes), writing the same key.
 */
@Composable
private fun RelockPickerDialog(
    currentMinutes: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.app_lock_relock)) },
        text = {
            Column {
                listOf(0, 1, 5, 10, 30).forEach { minutes ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(minutes) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = currentMinutes == minutes,
                            onClick = { onSelect(minutes) },
                        )
                        Text(
                            text = if (minutes == 0) {
                                stringResource(
                                    R.string.app_lock_relock_immediate,
                                )
                            } else {
                                stringResource(
                                    R.string.app_lock_relock_minutes,
                                    minutes,
                                )
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

/**
 * One-key clear (1.7.24, expanded 1.7.28 #68): category
 * checkboxes — logs, crash records, traffic statistics, browser
 * data, widget cache and Tor cache start checked; saved
 * connections (data the user collected on purpose) and automatic
 * backups (subscription links, but also the safety net) start
 * unchecked. While
 * "do not record traffic history" is on there is no traffic
 * history to clear, so that row is disabled and says so.
 */
@Composable
private fun ClearRecordsDialog(
    noTrafficHistory: Boolean,
    onConfirm: (
        logs: Boolean,
        crash: Boolean,
        traffic: Boolean,
        saved: Boolean,
        autoBackups: Boolean,
        webView: Boolean,
        widget: Boolean,
        tor: Boolean,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    var logs by remember { mutableStateOf(true) }
    var crash by remember { mutableStateOf(true) }
    var traffic by remember { mutableStateOf(true) }
    var saved by remember { mutableStateOf(false) }
    // #68: automatic backups hold subscription links and are the
    // user's safety net, so they start unchecked; the browser /
    // widget / Tor traces are pure residue and start checked.
    var autoBackups by remember { mutableStateOf(false) }
    var webView by remember { mutableStateOf(true) }
    var widget by remember { mutableStateOf(true) }
    var tor by remember { mutableStateOf(true) }
    val effectiveTraffic = traffic && !noTrafficHistory
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = stringResource(R.string.privacy_clear_records))
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(
                    rememberScrollState(),
                ),
            ) {
                ClearCheckRow(
                    label = stringResource(R.string.privacy_clear_logs),
                    checked = logs,
                    enabled = true,
                    onCheckedChange = { logs = it },
                )
                ClearCheckRow(
                    label = stringResource(R.string.privacy_clear_crash),
                    checked = crash,
                    enabled = true,
                    onCheckedChange = { crash = it },
                )
                ClearCheckRow(
                    label = stringResource(
                        R.string.privacy_clear_traffic,
                    ),
                    checked = effectiveTraffic,
                    enabled = !noTrafficHistory,
                    note = if (noTrafficHistory) {
                        stringResource(
                            R.string.privacy_no_traffic_history_empty,
                        )
                    } else {
                        null
                    },
                    onCheckedChange = { traffic = it },
                )
                ClearCheckRow(
                    label = stringResource(R.string.privacy_clear_saved),
                    checked = saved,
                    enabled = true,
                    onCheckedChange = { saved = it },
                )
                ClearCheckRow(
                    label = stringResource(
                        R.string.privacy_clear_auto_backups,
                    ),
                    checked = autoBackups,
                    enabled = true,
                    onCheckedChange = { autoBackups = it },
                )
                ClearCheckRow(
                    label = stringResource(
                        R.string.privacy_clear_webview,
                    ),
                    checked = webView,
                    enabled = true,
                    onCheckedChange = { webView = it },
                )
                ClearCheckRow(
                    label = stringResource(
                        R.string.privacy_clear_widget_cache,
                    ),
                    checked = widget,
                    enabled = true,
                    onCheckedChange = { widget = it },
                )
                ClearCheckRow(
                    label = stringResource(
                        R.string.privacy_clear_tor_cache,
                    ),
                    checked = tor,
                    enabled = true,
                    onCheckedChange = { tor = it },
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = logs || crash || effectiveTraffic || saved ||
                    autoBackups || webView || widget || tor,
                onClick = {
                    onConfirm(
                        logs,
                        crash,
                        effectiveTraffic,
                        saved,
                        autoBackups,
                        webView,
                        widget,
                        tor,
                    )
                },
            ) {
                Text(
                    text = stringResource(
                        R.string.privacy_clear_records,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

@Composable
private fun ClearCheckRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    note: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                onCheckedChange(!checked)
            }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Log retention picker (1.7.24): off / keep 7 days / keep 30 days,
 * writing UiStore.privacyLogRetentionDays (0 = off).
 */
@Composable
private fun LogRetentionDialog(
    currentDays: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = stringResource(R.string.privacy_log_retention))
        },
        text = {
            Column {
                listOf(0, 7, 30).forEach { days ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(days) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = currentDays == days,
                            onClick = { onSelect(days) },
                        )
                        Text(
                            text = if (days == 0) {
                                stringResource(
                                    R.string.privacy_log_retention_off,
                                )
                            } else {
                                stringResource(
                                    R.string.privacy_log_retention_days,
                                    days,
                                )
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

/**
 * Clear the selected record categories through the shared
 * data-layer helper (1.7.24); returns how many categories were
 * cleared. The helper reopens the log writer after deleting log
 * files and leaves a sentinel so the sampler drops its in-memory
 * history instead of writing it back.
 */
private suspend fun clearSelectedRecords(
    context: Context,
    logs: Boolean,
    crash: Boolean,
    traffic: Boolean,
    saved: Boolean,
    autoBackups: Boolean,
    webView: Boolean,
    widget: Boolean,
    tor: Boolean,
): Int = withContext(Dispatchers.IO) {
    val categories = buildSet {
        if (logs) add(PrivacyCleanup.ClearCategory.Logs)
        if (crash) add(PrivacyCleanup.ClearCategory.CrashRecords)
        if (traffic) add(PrivacyCleanup.ClearCategory.Traffic)
        if (saved) add(PrivacyCleanup.ClearCategory.SavedConnections)
        if (autoBackups) {
            add(PrivacyCleanup.ClearCategory.AutoBackups)
        }
        if (webView) add(PrivacyCleanup.ClearCategory.WebViewData)
        if (widget) add(PrivacyCleanup.ClearCategory.WidgetCache)
        if (tor) add(PrivacyCleanup.ClearCategory.TorCache)
    }
    PrivacyCleanup.clear(context, categories)
}
