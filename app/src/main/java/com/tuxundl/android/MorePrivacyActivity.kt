package com.tuxundl.android

import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.tuxundl.android.core.Clash
import com.tuxundl.android.core.model.ConfigurationOverride
import com.tuxundl.android.design.AppSettingsDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.design.store.UiStore.Companion.mainActivityAlias
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.service.util.sendPrivacyNotificationChanged
import com.tuxundl.android.ui.MorePrivacyScreen
import com.tuxundl.android.ui.MorePrivacyUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.AppLock
import com.tuxundl.android.util.AppLockManager
import com.tuxundl.android.util.ApplicationObserver
import com.tuxundl.android.util.BiometricUnlock
import com.tuxundl.android.util.withClash
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * Hosts More Privacy (1.7.21): every privacy setting in one place.
 * Each row writes the same storage key the settings home uses, and
 * state is re-read on resume, so the two pages never disagree.
 * Uses AppSettingsDesign as its (never instantiated) design type,
 * like DnsSettingsActivity.
 */
class MorePrivacyActivity : BaseActivity<AppSettingsDesign>() {
    private val uiState = MorePrivacyUiState()

    /** The persistent override behind the leak-group switches. */
    private var persistOverride: ConfigurationOverride? = null

    override suspend fun main() {
        loadOverride()

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
            }
        }
    }

    private suspend fun loadOverride() {
        runCatching {
            val config = withClash { queryOverride(Clash.OverrideSlot.Persist) }
            persistOverride = config
            uiState.allowLan = config.allowLan == true
            uiState.ipv6Enabled = config.ipv6 != false
            uiState.snifferEnabled = config.sniffer.enable == true
            uiState.overrideLoaded = true
        }
    }

    /** Mutate the persistent override and write it back at once. */
    private fun patchPersistOverride(
        transform: (ConfigurationOverride) -> Unit,
    ) {
        val config = persistOverride ?: return
        transform(config)

        launch {
            runCatching {
                withClash { patchOverride(Clash.OverrideSlot.Persist, config) }
            }
        }
    }

    /** Re-read every row's key; called on create and on resume. */
    private fun refreshState() {
        uiState.appLockEnabled = AppLock.isConfigured(uiStore)
        uiState.appLockType = uiStore.appLockType
        uiState.appLockBiometric = uiStore.appLockBiometric
        uiState.biometricAvailable = BiometricUnlock.isAvailable(this)
        uiState.appLockRelockMinutes = uiStore.appLockRelockMinutes
        uiState.antiScreenshot = uiStore.privacyAntiScreenshot
        uiState.hideNotification =
            ServiceStore(this).privacyHideNotification
        uiState.hideAppIcon = uiStore.hideAppIcon
        uiState.hideIconRecoveryCode = uiStore.hideIconRecoveryCode
        uiState.hideFromRecents = uiStore.hideFromRecents
    }

    override fun onResume() {
        super.onResume()

        refreshState()
        launch { loadOverride() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        refreshState()

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        setContent {
            TuxunDLTheme(darkTheme = darkTheme, palette = uiStore.themePalette, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    MorePrivacyScreen(
                        state = uiState,
                        onAllowLanChange = { allow ->
                            uiState.allowLan = allow
                            patchPersistOverride { it.allowLan = allow }
                        },
                        onIpv6Change = { on ->
                            uiState.ipv6Enabled = on
                            patchPersistOverride { it.ipv6 = on }
                        },
                        onSnifferChange = { on ->
                            uiState.snifferEnabled = on
                            patchPersistOverride { it.sniffer.enable = on }
                        },
                        onAppLockChanged = { refreshState() },
                        onAppLockBiometricChange = { enabled ->
                            uiStore.appLockBiometric = enabled
                            uiState.appLockBiometric = enabled
                        },
                        onRelockMinutesChange = { minutes ->
                            uiStore.appLockRelockMinutes = minutes
                            uiState.appLockRelockMinutes = minutes
                        },
                        onAntiScreenshotChange = { on ->
                            uiStore.privacyAntiScreenshot = on
                            uiState.antiScreenshot = on

                            // One FLAG_SECURE decision shared with
                            // the app lock; refresh every live
                            // activity so it applies at once.
                            AppLockManager.refreshSecureFlags()
                        },
                        onHideNotificationChange = { on ->
                            ServiceStore(this@MorePrivacyActivity)
                                .privacyHideNotification = on
                            uiState.hideNotification = on

                            // If the service is running, its
                            // notification re-renders right away.
                            sendPrivacyNotificationChanged()
                        },
                        onHideAppIconChange = { hide ->
                            uiStore.hideAppIcon = hide
                            uiState.hideAppIcon = hide

                            val newState = if (hide) {
                                PackageManager
                                    .COMPONENT_ENABLED_STATE_DISABLED
                            } else {
                                PackageManager
                                    .COMPONENT_ENABLED_STATE_ENABLED
                            }
                            packageManager.setComponentEnabledSetting(
                                mainActivityAlias,
                                newState,
                                PackageManager.DONT_KILL_APP,
                            )
                        },
                        onHideIconRecoveryCodeChange = { code ->
                            uiStore.hideIconRecoveryCode = code
                            uiState.hideIconRecoveryCode = code
                        },
                        onHideFromRecentsChange = { hide ->
                            uiStore.hideFromRecents = hide
                            uiState.hideFromRecents = hide

                            // BaseActivity applies the flag at
                            // create time, so sweep a recreate.
                            ApplicationObserver.createdActivities.forEach {
                                it.recreate()
                            }
                        },
                        onBack = { finish() },
                    )
                }
            }
        }
    }
}
