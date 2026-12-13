package com.tuxundl.android.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.Slider
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.tuxundl.android.BuildConfig
import com.tuxundl.android.R
import com.tuxundl.android.design.SettingsDesign
import com.tuxundl.android.design.store.UiStore
import com.tuxundl.android.service.model.AccessControlMode
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.cnDirectStatusFile
import com.tuxundl.android.service.util.loadInjectStatus
import com.tuxundl.android.util.DnsAntiLeak
import com.tuxundl.android.util.DnsAntiLeakState
import com.tuxundl.android.util.UpdateCheckCenter
import com.tuxundl.android.util.copySensitive
import com.tuxundl.android.util.UpdateCheckResult
import com.tuxundl.android.util.UpdateInfo
import com.tuxundl.android.util.WindowsInfo
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.tuxundl.android.design.R as DesignR

/** State for the settings home: the manual update-check flow lives here. */
class SettingsUiState {
    var checkingUpdate by mutableStateOf(false)

    /**
     * One-line shared update state under the "check update" entry
     * (1.6.0): mirrors [UpdateCheckCenter]'s snapshot via
     * SettingsActivity — newest version found, up-to-date plus the
     * last check time, or that the last check failed.
     */
    var updateCheckSummary by mutableStateOf<String?>(null)

    /**
     * One-line crash-record state under the "last crash record"
     * entry (1.7.15): the record's time, or null when there is no
     * record. Refreshed in main() and onResume so a clear on the
     * record page is reflected when coming back here.
     */
    var crashRecordSummary by mutableStateOf<String?>(null)

    /** Non-null while the update-check result dialog is shown. */
    var updateMessage by mutableStateOf<String?>(null)

    /** Download target for the dialog's Download button; null = no update. */
    var updateDownloadUrl by mutableStateOf<String?>(null)

    /** Non-null while the full-screen update page should be shown. */
    var updatePageInfo by mutableStateOf<UpdateInfo?>(null)

    /** Low-traffic subscription alert switch (mirrors UiStore). */
    var trafficAlertEnabled by mutableStateOf(false)

    /** Alert threshold in GiB of remaining traffic (mirrors UiStore). */
    var trafficAlertThresholdGb by mutableStateOf(10)

    /** In-app language tag; "" = follow system (mirrors UiStore). */
    var appLanguage by mutableStateOf("")

    /** True while the Windows-edition lookup is running (1.2.4). */
    var checkingWindows by mutableStateOf(false)

    /** Non-null while the Windows-edition dialog is shown (1.2.4). */
    var windowsInfo by mutableStateOf<WindowsInfo?>(null)

    /**
     * Windows release attached to the latest update-check result
     * (1.2.8): the result dialog offers a button that hands this over
     * to [windowsInfo], opening the usual Windows-edition dialog.
     */
    var updateWindows by mutableStateOf<WindowsInfo?>(null)

    /** Haptic feedback switch (mirrors UiStore, 1.2.5). */
    var hapticsEnabled by mutableStateOf(true)

    /** Haptic strength 0 light / 1 medium / 2 strong / 3 custom (1.2.5). */
    var hapticsStrength by mutableStateOf(1)

    /** Custom haptic amplitude 1..255, used when strength is 3 (1.4.0). */
    var hapticsCustomAmplitude by mutableStateOf(140)

    /** Hide the launcher icon (mirrors UiStore, privacy section 1.5.0). */
    var hideAppIcon by mutableStateOf(false)

    /** Custom dialer recovery code; empty = default (1.7.20). */
    var hideIconRecoveryCode by mutableStateOf("")

    /** True once the persistent override has been read (1.5.0). */
    var privacyOverrideLoaded by mutableStateOf(false)

    /** Persistent-override ipv6 as shown in the privacy section. */
    var ipv6Enabled by mutableStateOf(true)

    /** Whether the app lock is configured (privacy section, 1.5.0). */
    var appLockEnabled by mutableStateOf(false)

    /** App-lock kind: 0 pattern / 1 PIN / 2 password (mirrors UiStore). */
    var appLockType by mutableStateOf(1)

    /** Whether biometric unlock is offered (mirrors UiStore, 1.6.1). */
    var appLockBiometric by mutableStateOf(true)

    /** Whether this device has a strong biometric enrolled (1.6.1). */
    var biometricAvailable by mutableStateOf(false)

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

    /** CN direct rules skipped for the current profile (#43);
     * shown as the routing-rules entry subtitle. */
    var cnDirectNotEffectiveReason by mutableStateOf<String?>(null)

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
}

/**
 * Language choices for the picker: BCP-47 tag to the name shown in the
 * list. Names are written in their own language, as is customary;
 * "" (follow system) is handled separately with a localized label.
 * Only languages with shipped resources are listed.
 */
internal val LANGUAGE_OPTIONS: List<Pair<String, String>> = listOf(
    "en" to "English",
    "zh" to "简体中文",
    "zh-TW" to "繁體中文",
    "ja" to "日本語",
    "ko" to "한국어",
    "ru" to "Русский",
    "vi" to "Tiếng Việt",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    onRequest: (SettingsDesign.Request) -> Unit,
    onTrafficAlertChange: (Boolean) -> Unit,
    onTrafficAlertThresholdChange: (Int) -> Unit,
    onHapticsChange: (Boolean) -> Unit,
    onHapticsStrengthChange: (Int) -> Unit,
    onHapticsCustomChange: (Int) -> Unit,
    onLanguageChange: (String) -> Unit,
    onHideAppIconChange: (Boolean) -> Unit,
    onHideIconRecoveryCodeChange: (String) -> Unit,
    onIpv6Change: (Boolean) -> Unit,
    onAppLockChanged: () -> Unit,
    onAppLockBiometricChange: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showThresholdDialog by remember { mutableStateOf(false) }
    var showHapticsDialog by remember { mutableStateOf(false) }
    var showAppLockSetup by remember { mutableStateOf(false) }
    var showHideIconConfirm by remember { mutableStateOf(false) }
    var showRecoveryCodeEditor by remember { mutableStateOf(false) }
    val screenContext = LocalContext.current
    val screenScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    // TV initial focus: the first entry card (Network) is where
    // the D-pad starts; requested once at entry, TV only.
    val firstEntryFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (BuildConfig.IS_TV) {
            runCatching { firstEntryFocusRequester.requestFocus() }
        }
    }
    val dnsOnMessage = stringResource(R.string.privacy_next_connection)
    val dnsOffMessage = stringResource(
        R.string.privacy_dns_anti_leak_restored,
    )
    // DNS anti-leak state is re-read on every resume (1.7.22), the
    // same way the activity refreshes the rest of the privacy
    // section, so this row and the More Privacy row never disagree.
    PrivacyResumeEffect {
        screenScope.launch {
            runCatching { DnsAntiLeak.load(screenContext) }
                .onSuccess { state.applyDnsAntiLeak(it) }
            // Kill switch (1.7.23) re-reads the same way, so this
            // row and the More Privacy row never disagree.
            // #43: CN direct skip state for the rules entry
            // subtitle, from its status sidecar.
            runCatching {
                state.cnDirectNotEffectiveReason =
                    withContext(Dispatchers.IO) {
                        loadInjectStatus(
                            screenContext.cnDirectStatusFile(),
                        )?.reason
                    }
            }
            runCatching {
                val store = ServiceStore(screenContext)
                state.killSwitchEnabled = store.privacyKillSwitch
                state.killSwitchBlackhole =
                    store.killSwitchBlackhole
                state.killSwitchAccessControlMode =
                    store.accessControlMode
                state.enableVpn = UiStore(screenContext).enableVpn
            }
        }
    }

    Scaffold(
        topBar = {
            SubTopBar(
                title = stringResource(DesignR.string.settings),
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
                .overscrollVerticalScroll()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SettingsSectionTitle(
                text = stringResource(R.string.settings_group_network),
                first = true,
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_dns,
                title = stringResource(DesignR.string.network),
                modifier = Modifier.focusRequester(firstEntryFocusRequester),
                onClick = { onRequest(SettingsDesign.Request.StartNetwork) },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_extension,
                title = stringResource(DesignR.string.override),
                onClick = { onRequest(SettingsDesign.Request.StartOverride) },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_dns,
                title = stringResource(R.string.custom_dns),
                onClick = { onRequest(SettingsDesign.Request.StartCustomDns) },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_view_list,
                title = stringResource(R.string.custom_rules),
                // #43: a skipped CN direct block is visible right
                // here, not only inside the rules page.
                summary = state.cnDirectNotEffectiveReason?.let { reason ->
                    stringResource(R.string.cn_direct_not_effective, reason)
                },
                onClick = { onRequest(SettingsDesign.Request.StartRules) },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_apps,
                title = stringResource(R.string.per_app_proxy),
                onClick = { onRequest(SettingsDesign.Request.StartAccessControl) },
            )

            SettingsSectionTitle(
                text = stringResource(R.string.settings_group_appearance),
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_brightness_4,
                title = stringResource(R.string.appearance),
                onClick = { onRequest(SettingsDesign.Request.StartAppearance) },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_vpn_lock,
                title = stringResource(R.string.settings_language),
                trailing = {
                    Text(
                        text = languageDisplayName(state.appLanguage),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                onClick = { showLanguageDialog = true },
            )

            SettingsSectionTitle(
                text = stringResource(R.string.settings_group_privacy),
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_hide,
                title = stringResource(DesignR.string.hide_app_icon_title),
                summary = stringResource(
                    R.string.hide_icon_summary,
                    state.hideIconRecoveryCode.ifEmpty {
                        UiStore.DEFAULT_RECOVERY_CODE
                    },
                ),
                checked = state.hideAppIcon,
                onCheckedChange = { hide ->
                    // Hiding is the one switch that can lock the user
                    // out of the app, so turning it on first explains
                    // the way back in (1.7.20). Turning it off is
                    // immediate.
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
            // Biometric unlock (1.6.1): only offered when the lock
            // is on AND this device has a strong biometric enrolled;
            // on any other device the row simply does not exist.
            // 1.7.21: expands/collapses instead of jumping the list.
            AnimatedVisibility(
                // TV: no biometric entry at all — televisions
                // have no fingerprint/face hardware to offer,
                // whatever the availability probe reports.
                visible = !BuildConfig.IS_TV &&
                    state.appLockEnabled &&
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
            // DNS anti-leak (1.7.22): shown directly in the privacy
            // section, above IPv6; the More Privacy page carries the
            // same row over the same state.
            DnsAntiLeakSwitchRow(
                checked = state.dnsAntiLeakEnabled,
                customDnsActive = state.dnsAntiLeakCustomDns,
                notEffective = state.dnsAntiLeakNotEffective,
                manuallyModified = state.dnsAntiLeakManual,
                noProxyTarget = state.dnsAntiLeakNoProxyTarget,
                enabled = state.privacyOverrideLoaded &&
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
            // Kill switch (1.7.23): right after DNS anti-leak,
            // above IPv6; More Privacy carries the same row.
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
            // IPv6 stays in the main privacy section (user's call,
            // 2026-12-12); the lower-weight rows moved to More
            // Privacy in 1.7.21.
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_vpn_lock,
                title = stringResource(DesignR.string.ipv6),
                summary = stringResource(R.string.privacy_ipv6_summary),
                checked = state.ipv6Enabled,
                onCheckedChange = onIpv6Change,
                enabled = state.privacyOverrideLoaded,
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_shield,
                title = stringResource(R.string.privacy_more),
                summary = stringResource(R.string.privacy_more_summary),
                onClick = {
                    onRequest(SettingsDesign.Request.StartMorePrivacy)
                },
            )

            SettingsSectionTitle(
                text = stringResource(R.string.settings_group_alerts),
            )
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_swap_vert,
                title = stringResource(R.string.traffic_alert),
                summary = stringResource(R.string.traffic_alert_summary),
                checked = state.trafficAlertEnabled,
                onCheckedChange = onTrafficAlertChange,
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_swap_vert,
                title = stringResource(R.string.traffic_alert_threshold),
                trailing = {
                    Text(
                        text = stringResource(
                            R.string.traffic_alert_threshold_value,
                            state.trafficAlertThresholdGb,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                onClick = { showThresholdDialog = true },
            )
            // TV: no haptics entries — a television has no
            // vibration motor to tune.
            if (!BuildConfig.IS_TV) {
            SettingsSwitchCard(
                icon = DesignR.drawable.ic_baseline_swap_vert,
                title = stringResource(R.string.haptics),
                summary = stringResource(R.string.haptics_summary),
                checked = state.hapticsEnabled,
                onCheckedChange = onHapticsChange,
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_swap_vert,
                title = stringResource(R.string.haptics_strength),
                trailing = {
                    Text(
                        text = stringResource(
                            when (state.hapticsStrength) {
                                0 -> R.string.haptics_light
                                2 -> R.string.haptics_strong
                                3 -> R.string.haptics_custom
                                else -> R.string.haptics_medium
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                onClick = { showHapticsDialog = true },
            )
            }

            SettingsSectionTitle(
                text = stringResource(R.string.settings_group_data),
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_restore,
                title = stringResource(R.string.backup_restore),
                onClick = { onRequest(SettingsDesign.Request.StartBackup) },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_settings,
                title = stringResource(DesignR.string.app),
                onClick = { onRequest(SettingsDesign.Request.StartApp) },
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_meta,
                title = stringResource(DesignR.string.meta_features),
                onClick = { onRequest(SettingsDesign.Request.StartMetaFeature) },
            )
            // 1.7.15 diagnostics: the last crash / startup-guard
            // record. Sits outside the TV gate below so the TV
            // build sees it too — TV needs the diagnosis entry
            // just as much. Always tappable: opening it with no
            // record shows the empty state, which itself confirms
            // the feature is there and nothing was caught.
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_info,
                title = stringResource(R.string.crash_record_title),
                summary = state.crashRecordSummary
                    ?: stringResource(R.string.crash_record_empty_short),
                onClick = { onRequest(SettingsDesign.Request.OpenCrashRecord) },
            )
            // TV Beta: no update entries at all — the checker only
            // knows the phone line's tags, and the Windows-edition
            // lookup rides on the same shared state. TV updates are
            // sideloaded installs of newer Beta APKs.
            if (!BuildConfig.IS_TV) {
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_update,
                title = stringResource(R.string.check_update),
                summary = state.updateCheckSummary,
                trailing = {
                    if (state.checkingUpdate) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                },
                onClick = { onRequest(SettingsDesign.Request.CheckUpdate) },
            )

            SettingsSectionTitle(
                text = stringResource(R.string.windows_section_title),
            )
            SettingsEntryCard(
                icon = DesignR.drawable.ic_baseline_update,
                title = stringResource(R.string.windows_section_title),
                trailing = {
                    if (state.checkingWindows) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                },
                onClick = {
                    // Look up the newest Windows release (1.2.4). The
                    // shared center already collects it alongside the
                    // Android result (1.6.0: this entry no longer runs
                    // a check of its own — it reads the one shared
                    // state, which the throttled automatic path keeps
                    // fresh); here we only surface it.
                    if (!state.checkingWindows) {
                        state.checkingWindows = true
                        screenScope.launch {
                            val current = runCatching {
                                screenContext.packageManager.getPackageInfo(
                                    screenContext.packageName, 0,
                                ).versionName ?: ""
                            }.getOrDefault("")
                            val result = UpdateCheckCenter.check(
                                screenContext,
                                current,
                                manual = false,
                            )
                            state.checkingWindows = false
                            val windows = when (result) {
                                is UpdateCheckResult.UpdateAvailable ->
                                    result.windows
                                is UpdateCheckResult.UpToDate ->
                                    result.windows
                                is UpdateCheckResult.Failed -> null
                            }
                            if (windows != null) {
                                state.windowsInfo = windows
                            } else {
                                state.updateMessage = screenContext.getString(
                                    R.string.windows_check_failed,
                                )
                            }
                        }
                    }
                },
            )
            }
        }
    }

    val windowsInfo = state.windowsInfo
    if (windowsInfo != null) {
        AlertDialog(
            onDismissRequest = { state.windowsInfo = null },
            title = { Text(text = stringResource(R.string.windows_section_title)) },
            text = {
                Text(
                    text = stringResource(
                        R.string.windows_latest,
                        windowsInfo.version,
                    ) + (if (windowsInfo.publishedAt.isNotBlank()) {
                        "\n" + stringResource(
                            R.string.windows_release_date,
                            windowsInfo.publishedAt.take(10),
                        )
                    } else {
                        ""
                    }) + "\n" + stringResource(R.string.windows_entry_summary),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        state.windowsInfo = null
                        windowsInfo.pageUrl?.let { url ->
                            screenContext.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(url)),
                            )
                        }
                    },
                ) {
                    Text(text = stringResource(R.string.windows_open_page))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        windowsInfo.pageUrl?.let { url ->
                            // #125: every copy point goes through
                            // copySensitive, this link included,
                            // so the clipboard auto-clear switch
                            // covers it like everything else.
                            copySensitive(screenContext, url)
                        }
                        state.windowsInfo = null
                        state.updateMessage = screenContext.getString(
                            R.string.windows_copied,
                        )
                    },
                ) {
                    Text(text = stringResource(R.string.windows_copy_link))
                }
            },
        )
    }

    if (showLanguageDialog) {
        LanguageDialog(
            current = state.appLanguage,
            onSelect = { tag ->
                showLanguageDialog = false
                onLanguageChange(tag)
            },
            onDismiss = { showLanguageDialog = false },
        )
    }

    if (showThresholdDialog) {
        ThresholdDialog(
            current = state.trafficAlertThresholdGb,
            onConfirm = { gb ->
                showThresholdDialog = false
                onTrafficAlertThresholdChange(gb)
            },
            onDismiss = { showThresholdDialog = false },
        )
    }

    if (showAppLockSetup) {
        AppLockSetupDialog(
            onDismiss = { showAppLockSetup = false },
            onChanged = onAppLockChanged,
        )
    }

    if (showHapticsDialog) {
        HapticsStrengthDialog(
            current = state.hapticsStrength,
            customAmplitude = state.hapticsCustomAmplitude,
            onSelect = { strength ->
                // Picking "custom" keeps the dialog open so the
                // slider below it can be tuned; presets close at once.
                if (strength != 3) showHapticsDialog = false
                onHapticsStrengthChange(strength)
            },
            onCustomChange = onHapticsCustomChange,
            onDismiss = { showHapticsDialog = false },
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


    // A manual check that finds a release opens the same full-screen
    // update page as the startup check.
    val updatePageInfo = state.updatePageInfo
    if (updatePageInfo != null) {
        UpdateFullScreen(
            info = updatePageInfo,
            onClose = { state.updatePageInfo = null },
        )
    }

    val message = state.updateMessage
    if (message != null) {
        val context = LocalContext.current
        val downloadUrl = state.updateDownloadUrl

        AlertDialog(
            onDismissRequest = {
                state.updateMessage = null
                state.updateDownloadUrl = null
                state.updateWindows = null
            },
            title = { Text(text = stringResource(R.string.check_update)) },
            text = { Text(text = message) },
            confirmButton = {
                if (downloadUrl != null) {
                    TextButton(
                        onClick = {
                            state.updateMessage = null
                            state.updateDownloadUrl = null
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)),
                            )
                        },
                    ) {
                        Text(text = stringResource(R.string.update_download))
                    }
                } else {
                    TextButton(
                        onClick = {
                            state.updateMessage = null
                            state.updateWindows = null
                        },
                    ) {
                        Text(text = stringResource(DesignR.string.ok))
                    }
                }
            },
            dismissButton = {
                if (downloadUrl != null) {
                    TextButton(
                        onClick = {
                            state.updateMessage = null
                            state.updateDownloadUrl = null
                        },
                    ) {
                        Text(text = stringResource(DesignR.string.cancel))
                    }
                } else if (state.updateWindows != null) {
                    // The result mentioned a Windows release (1.2.8):
                    // the hint line is now a door — hand the info to
                    // the Windows-edition dialog with its open/copy
                    // actions instead of leaving it as dead text.
                    TextButton(
                        onClick = {
                            val windows = state.updateWindows
                            state.updateMessage = null
                            state.updateWindows = null
                            state.windowsInfo = windows
                        },
                    ) {
                        Text(text = stringResource(R.string.update_windows_view))
                    }
                }
            },
        )
    }
}

/**
 * Haptic strength picker (1.4.0): light / medium / strong presets
 * plus a custom preset with an amplitude slider. Picking a preset
 * closes the dialog (the caller previews it); picking custom keeps
 * it open so the slider can be tuned, previewing on release.
 */
@Composable
private fun HapticsStrengthDialog(
    current: Int,
    customAmplitude: Int,
    onSelect: (Int) -> Unit,
    onCustomChange: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = listOf(
        0 to R.string.haptics_light,
        1 to R.string.haptics_medium,
        2 to R.string.haptics_strong,
        3 to R.string.haptics_custom,
    )
    var sliderValue by remember(customAmplitude) {
        mutableStateOf(customAmplitude.toFloat())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.haptics_strength)) },
        text = {
            Column {
                options.forEach { (value, label) ->
                    LanguageOptionRow(
                        label = stringResource(label),
                        selected = current == value,
                        onClick = { onSelect(value) },
                    )
                }

                if (current == 3) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.haptics_custom),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "${sliderValue.roundToInt() * 100 / 255}%",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Slider(
                        value = sliderValue,
                        onValueChange = { sliderValue = it },
                        onValueChangeFinished = {
                            onCustomChange(
                                sliderValue.roundToInt().coerceIn(10, 255),
                            )
                        },
                        valueRange = 10f..255f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

/** The current language's list name; "" reads as "follow system". */
@Composable
private fun languageDisplayName(tag: String): String {
    if (tag.isEmpty()) {
        return stringResource(R.string.language_follow_system)
    }

    return LANGUAGE_OPTIONS.firstOrNull { it.first == tag }?.second ?: tag
}

/** Single-choice language picker: follow system + every shipped language. */
@Composable
private fun LanguageDialog(
    current: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.settings_language)) },
        text = {
            Column(modifier = Modifier.overscrollVerticalScroll()) {
                LanguageOptionRow(
                    label = stringResource(R.string.language_follow_system),
                    selected = current.isEmpty(),
                    onClick = { onSelect("") },
                )
                LANGUAGE_OPTIONS.forEach { (tag, name) ->
                    LanguageOptionRow(
                        label = name,
                        selected = current == tag,
                        onClick = { onSelect(tag) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

@Composable
private fun LanguageOptionRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusBorder(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Null handler: the row owns the click (one D-pad stop).
        RadioButton(selected = selected, onClick = null)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** Numeric threshold picker (1–999 GiB of remaining traffic). */
@Composable
private fun ThresholdDialog(
    current: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(current.toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.traffic_alert_threshold_title)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { input ->
                    text = input.filter { it.isDigit() }.take(3)
                },
                singleLine = true,
                suffix = { Text(text = "GB") },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val value = text.toIntOrNull()
                    if (value != null) {
                        onConfirm(value.coerceIn(1, 999))
                    }
                },
                // Empty input cannot confirm (it used to silently
                // dismiss, looking like the change was saved).
                enabled = text.isNotEmpty(),
            ) {
                Text(text = stringResource(DesignR.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(DesignR.string.cancel))
            }
        },
    )
}

/** Copies one [DnsAntiLeakState] snapshot into the settings home. */
internal fun SettingsUiState.applyDnsAntiLeak(state: DnsAntiLeakState) {
    dnsAntiLeakEnabled = state.enabled
    dnsAntiLeakCustomDns = state.customDnsActive
    dnsAntiLeakNotEffective = state.notEffective
    dnsAntiLeakManual = state.manuallyModified
    dnsAntiLeakNoProxyTarget = state.noProxyTarget
}

/** Copies one [DnsAntiLeakState] snapshot into More Privacy. */
internal fun MorePrivacyUiState.applyDnsAntiLeak(state: DnsAntiLeakState) {
    dnsAntiLeakEnabled = state.enabled
    dnsAntiLeakCustomDns = state.customDnsActive
    dnsAntiLeakNotEffective = state.notEffective
    dnsAntiLeakManual = state.manuallyModified
    dnsAntiLeakNoProxyTarget = state.noProxyTarget
}

/**
 * Runs [onResume] now and on every later ON_RESUME (1.7.22): the
 * privacy rows that load their own state re-read it when the user
 * comes back from the other page, matching the activity-driven
 * refresh the rest of the privacy section uses.
 */
@Composable
internal fun PrivacyResumeEffect(onResume: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    if (activity == null) {
        LaunchedEffect(Unit) { onResume() }
        return
    }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) onResume()
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
}

/**
 * Writes one DNS anti-leak toggle and reports the result in one
 * snackbar line (1.7.22). On failure the row re-reads the real
 * state instead of pretending the toggle worked.
 */
internal fun launchDnsAntiLeakToggle(
    scope: CoroutineScope,
    context: Context,
    snackbarHostState: SnackbarHostState,
    enable: Boolean,
    onMessage: String,
    offMessage: String,
    onBusy: (Boolean) -> Unit,
    onState: (DnsAntiLeakState) -> Unit,
) {
    scope.launch {
        onBusy(true)
        val result = runCatching {
            DnsAntiLeak.setEnabled(context, enable)
        }
        onBusy(false)
        result.onSuccess { newState ->
            onState(newState)
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                if (enable) onMessage else offMessage,
            )
        }.onFailure {
            runCatching { DnsAntiLeak.load(context) }
                .onSuccess(onState)
        }
    }
}

/**
 * The DNS anti-leak row (1.7.22), shared by the settings home and
 * More Privacy so both pages render the exact same switch. The
 * conditional notes under the card (custom DNS owns the server
 * list / not effective for this profile / hand-edited in override
 * settings) expand vertically with a fade instead of jumping the
 * list; the warning notes use the error colour.
 */
@Composable
internal fun DnsAntiLeakSwitchRow(
    checked: Boolean,
    customDnsActive: Boolean,
    notEffective: Boolean,
    manuallyModified: Boolean,
    noProxyTarget: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SettingsSwitchCard(
            icon = DesignR.drawable.ic_baseline_dns,
            title = stringResource(R.string.privacy_dns_anti_leak),
            summary = stringResource(
                R.string.privacy_dns_anti_leak_summary,
            ),
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
        AnimatedVisibility(
            visible = customDnsActive || notEffective ||
                manuallyModified || noProxyTarget,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier.padding(start = 56.dp, end = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (customDnsActive) {
                    Text(
                        text = stringResource(
                            R.string.privacy_dns_anti_leak_custom_dns,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme
                            .onSurfaceVariant,
                    )
                }
                if (notEffective) {
                    Text(
                        text = stringResource(
                            R.string.privacy_dns_anti_leak_not_effective,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (noProxyTarget) {
                    Text(
                        text = stringResource(
                            R.string.privacy_dns_antileak_no_proxy_target,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (manuallyModified) {
                    Text(
                        text = stringResource(
                            R.string.privacy_dns_anti_leak_manual,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

/**
 * The kill-switch row (1.7.23), shared by the settings home and
 * More Privacy so both pages render the exact same switch, like
 * [DnsAntiLeakSwitchRow]. Turning it on first asks with an M3
 * AlertDialog spelling out the consequence; confirming writes
 * ServiceStore.privacyKillSwitch and forces allowBypass off (a
 * bypass would let apps walk around the blackhole). Turning it
 * off writes immediately and does not restore allowBypass.
 * While the blackhole is holding, the summary says so; the
 * AcceptSelected and VPN-off notes are appended when they apply
 * so the row never pretends to protect more than it does.
 */
@Composable
internal fun KillSwitchSwitchRow(
    checked: Boolean,
    blackhole: Boolean,
    accessControlMode: AccessControlMode,
    enableVpn: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    var showConfirm by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val summaryParts = mutableListOf(
        stringResource(
            if (blackhole) {
                R.string.privacy_kill_switch_active
            } else {
                R.string.privacy_kill_switch_summary
            },
        ),
    )
    if (accessControlMode == AccessControlMode.AcceptSelected) {
        summaryParts += stringResource(
            R.string.privacy_kill_switch_selected_note,
        )
    }
    if (!enableVpn) {
        summaryParts += stringResource(
            R.string.privacy_kill_switch_vpn_note,
        )
    }
    SettingsSwitchCard(
        icon = DesignR.drawable.ic_baseline_shield,
        title = stringResource(R.string.privacy_kill_switch),
        summary = summaryParts.joinToString(" "),
        checked = checked,
        onCheckedChange = { enable ->
            if (enable) {
                showConfirm = true
            } else {
                val written = runCatching {
                    ServiceStore(context).privacyKillSwitch = false
                }.isSuccess
                if (written) onCheckedChange(false)
            }
        },
    )
    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = {
                Text(
                    text = stringResource(
                        R.string.privacy_kill_switch_confirm_title,
                    ),
                )
            },
            text = {
                Text(
                    text = stringResource(
                        R.string.privacy_kill_switch_confirm_body,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirm = false
                        val written = runCatching {
                            val store = ServiceStore(context)
                            store.privacyKillSwitch = true
                            store.allowBypass = false
                        }.isSuccess
                        if (written) onCheckedChange(true)
                    },
                ) {
                    Text(
                        text = stringResource(
                            R.string.privacy_kill_switch,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) {
                    Text(text = stringResource(DesignR.string.cancel))
                }
            },
        )
    }
}
