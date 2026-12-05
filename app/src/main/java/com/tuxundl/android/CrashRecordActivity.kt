package com.tuxundl.android

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.tuxundl.android.design.AppSettingsDesign
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.log.CrashLog
import com.tuxundl.android.ui.CrashRecordScreen
import com.tuxundl.android.ui.CrashRecordUiState
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

/**
 * Hosts the last-crash record page (1.7.15 diagnostics).
 *
 * Reads last-crash.txt once at create; viewing never deletes it.
 * Uses AppSettingsDesign as its (never instantiated) design type,
 * like the other Compose activities reuse their Design class for
 * the base type.
 */
class CrashRecordActivity : BaseActivity<AppSettingsDesign>() {
    private val uiState = CrashRecordUiState()

    override suspend fun main() {
        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val record = CrashLog.peek(this)
        uiState.recordText = record
        // No text but a file exists: the file is damaged and cannot
        // be read. It is left in place, never deleted here.
        uiState.readFailed = record == null && CrashLog.hasRecord(this)

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        setContent {
            TuxunDLTheme(darkTheme = darkTheme, palette = uiStore.themePalette, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    CrashRecordScreen(
                        state = uiState,
                        onClear = {
                            CrashLog.clear(this@CrashRecordActivity)
                            uiState.recordText = null
                            uiState.readFailed = false
                        },
                        onBack = { finish() },
                    )
                }
            }
        }
    }
}
