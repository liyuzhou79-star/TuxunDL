package com.tuxundl.android

import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tuxundl.android.common.util.componentName
import com.tuxundl.android.design.AppSettingsDesign
import com.tuxundl.android.design.model.Behavior
import com.tuxundl.android.design.model.DarkMode
import com.tuxundl.android.service.store.ServiceStore
import com.tuxundl.android.ui.AppSettingsScreen
import com.tuxundl.android.ui.theme.TuxunDLTheme
import com.tuxundl.android.ui.theme.customSeedColor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class AppSettingsActivity : BaseActivity<AppSettingsDesign>(), Behavior {
    private val uiRequests = Channel<AppSettingsDesign.Request>(Channel.UNLIMITED)

    /** #94: observable running state; start/stop no longer recreates the page. */
    private var running by mutableStateOf(false)

    override suspend fun main() {
        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ClashStart -> running = true
                        Event.ClashStop, Event.ServiceRecreated ->
                            running = false
                        else -> Unit
                    }
                }
                uiRequests.onReceive {
                    // #86: dark-mode change recreates only this
                    // visible page. Background pages refresh
                    // themselves in onResume (BaseActivity
                    // appearance signature), keeping their state.
                    recreate()
                }
            }
        }
    }

    override var autoRestart: Boolean
        get() {
            val status = packageManager.getComponentEnabledSetting(
                RestartReceiver::class.componentName
            )

            return status == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        set(value) {
            val status = if (value)
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED

            packageManager.setComponentEnabledSetting(
                RestartReceiver::class.componentName,
                status,
                PackageManager.DONT_KILL_APP,
            )
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val darkTheme = when (uiStore.darkMode) {
            DarkMode.Auto -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            DarkMode.ForceLight -> false
            DarkMode.ForceDark -> true
        }

        running = clashRunning

        setContent {
            TuxunDLTheme(darkTheme = darkTheme, palette = uiStore.themePalette, customSeed = customSeedColor(uiStore), animStyle = uiStore.animationStyle) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    AppSettingsScreen(
                        uiStore = uiStore,
                        srvStore = ServiceStore(this),
                        behavior = this,
                        running = running,
                        onRecreateAll = {
                            uiRequests.trySend(AppSettingsDesign.Request.ReCreateAllActivities)
                        },
                        onBack = { finish() },
                    )
                }
            }
        }
    }
}
