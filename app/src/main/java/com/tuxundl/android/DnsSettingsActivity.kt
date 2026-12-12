package com.tuxundl.android

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.tuxundl.android.design.AppSettingsDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.service.util.customDnsFile
import com.tuxundl.android.service.util.customDnsStatusFile
import com.tuxundl.android.service.util.loadCustomDns
import com.tuxundl.android.service.util.loadInjectStatus
import com.tuxundl.android.service.util.saveCustomDns
import com.tuxundl.android.service.util.validateCustomDns
import com.tuxundl.android.service.util.sendProfileChanged
import com.tuxundl.android.ui.DnsSettingsScreen
import com.tuxundl.android.ui.DnsSettingsUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import com.tuxundl.android.util.withProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/**
 * Hosts the custom DNS settings.
 *
 * The settings live in one JSON file (see CustomDns.kt in the service
 * module): this activity reads and writes it, and every save nudges the
 * background process with ACTION_PROFILE_CHANGED so the configuration
 * module reloads the active profile with the DNS override spliced in.
 * Uses AppSettingsDesign as its (never instantiated) design type, like
 * RulesActivity.
 */
class DnsSettingsActivity : BaseActivity<AppSettingsDesign>() {
    private val uiState = DnsSettingsUiState()
    private val saveRequests = Channel<Unit>(Channel.UNLIMITED)

    override suspend fun main() {
        val (initial, notEffective) = withContext(Dispatchers.IO) {
            loadCustomDns(customDnsFile()) to
                loadInjectStatus(customDnsStatusFile())?.reason
        }
        // #93: a restored unsaved draft wins over the file values.
        if (!uiState.draftRestored) {
            uiState.load(initial)
        }
        uiState.notEffectiveReason = notEffective

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    if (it == Event.ProfileChanged) {
                        // Our own save reloaded the profile; the
                        // injection round-trip wrote a fresh status
                        // sidecar — re-read it so the red "未生效" line
                        // appears without leaving the page (1.7.11 #13).
                        uiState.notEffectiveReason = withContext(Dispatchers.IO) {
                            loadInjectStatus(customDnsStatusFile())?.reason
                        }
                    }
                }
                saveRequests.onReceive {
                    val settings = uiState.toSettings()

                    // #44 backstop: the screen validates with raw
                    // line numbers before asking to save; never
                    // persist an invalid address even if a future
                    // caller skips that check.
                    val errors = validateCustomDns(settings)
                    if (errors.isNotEmpty()) {
                        val first = errors.first()
                        // #95: never block the select loop on a
                        // snackbar; show it from a child coroutine.
                        launch {
                            uiState.snackbarHostState.showSnackbar(
                                message = getString(
                                    R.string.custom_dns_invalid_line,
                                    first.field,
                                    first.line,
                                    first.value,
                                ),
                            )
                        }
                        return@onReceive
                    }

                    withContext(Dispatchers.IO) {
                        saveCustomDns(customDnsFile(), settings)
                    }

                    // Reload the active profile (if any) so the override
                    // is spliced in by the background process.
                    val active = withProfile { queryActive() }
                    if (active != null) {
                        sendProfileChanged(active.uuid)
                    }

                    launch {
                        uiState.snackbarHostState.showSnackbar(
                            message = getString(R.string.dns_saved),
                        )
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        setContent {
            TuxunDLTheme(darkTheme = darkTheme, palette = uiStore.themePalette, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    DnsSettingsScreen(
                        state = uiState,
                        onSave = { saveRequests.trySend(Unit) },
                        onBack = { finish() },
                    )
                }
            }
        }
    }
}
